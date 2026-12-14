package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReSyncProtocolContract;
import restudio.resync.protocol.ReSyncProtocolException;
import restudio.resync.protocol.ReplayBundle;
import restudio.resync.protocol.Retrace.Cut;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import static restudio.resync.protocol.ReSyncProtocolException.Reason.COMPRESSION_FAILED;
import static restudio.resync.protocol.ReSyncProtocolException.Reason.DECOMPRESSION_FAILED;
import static restudio.resync.protocol.ReSyncProtocolException.Reason.PAYLOAD_TOO_LARGE;

final class RecordingTrack {
    static final int MAGIC = 0x52545201;
    private static final int BLOCK = ReSyncProtocolContract.MAX_DECOMPRESSED_PAYLOAD_BYTES;
    private static final int REFERENCE = 40;
    private static final int LIMIT = PlayerRecording.MAX_BYTES + 524288;
    private final int[] offsets, lengths;
    private final int[] aliases;
    private final List<byte[]> ids = new ArrayList<>();
    private final byte[] body;
    private final int size, start;
    private final boolean temporal;
    private final UUID authority;
    record Fence(int time, Cut cut) {
        Map<String, Object> wire() {
            return Map.of("time", time, "cut", Map.of("authority", cut.authority().toString(), "dimension", cut.dimension(),
                "incarnation", ReBit.jsonInteger(cut.incarnation()), "sequence", ReBit.jsonInteger(cut.sequence()), "tick", ReBit.jsonInteger(cut.tick())));
        }
    }
    private final List<Fence> fences = new ArrayList<>();
    List<Fence> fences() { return List.copyOf(fences); }

    int weight() { return body.length + ids.size() * 64 + fences.size() * 128 + (aliases == null ? 0 : aliases.length * 4); }

    void verify(RetraceRuntime history) throws IOException {
        if (history == null || !authority.equals(history.authority())) throw new IOException("Recording Authority Changed");
    }

    static UUID owner(UUID id, int page) {
        return UUID.nameUUIDFromBytes(ByteBuffer.allocate(24).putInt(MAGIC).putLong(id.getMostSignificantBits())
            .putLong(id.getLeastSignificantBits()).putInt(page).array());
    }

    static <T> T await(CompletableFuture<T> task) throws IOException {
        try {
            return task.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Recording Interrupted", stopped);
        } catch (ExecutionException | TimeoutException failed) {
            throw new IOException("Recording History Unavailable", failed);
        }
    }

    static final class RawBuffer extends ByteArrayOutputStream {
        RawBuffer(int capacity) { super(capacity); }
        byte[] array() { return buf; }
    }

    static int intAt(byte[] bytes, int offset) {
        return ((bytes[offset] & 255) << 24)
            | ((bytes[offset + 1] & 255) << 16)
            | ((bytes[offset + 2] & 255) << 8)
            | (bytes[offset + 3] & 255);
    }

    static byte[] write(RetraceRuntime history, UUID owner, List<RetraceRuntime.Moment> moments, List<Integer> times,
                        List<Integer> offsets, List<byte[]> chunks, RecordingFacts facts, PlayerRecording.Writer writer) throws IOException {
        return write(history, owner, moments, times, offsets, chunks, facts, writer, null, null);
    }

    static byte[] write(RetraceRuntime history, UUID owner, List<RetraceRuntime.Moment> moments, List<Integer> times,
                        List<Integer> offsets, List<byte[]> chunks, RecordingFacts facts, PlayerRecording.Writer writer,
                        Deflater deflater, byte[] scratch) throws IOException {
        if (writer.size() > PlayerRecording.MAX_BYTES) throw new IOException("Recording Track Too Large");
        var cuts = await(history.cuts(moments));
        var admission = await(facts == null ? history.admitOwned(owner, chunks, cuts) : history.admitTerrain(owner, facts, cuts));
        return encode(admission, cuts, times, offsets, chunks, writer, deflater, scratch);
    }

    private static byte[] encode(RetraceRuntime.Admission admission, List<Cut> cuts, List<Integer> times,
                                 List<Integer> offsets, List<byte[]> chunks, PlayerRecording.Writer writer,
                                 Deflater deflater, byte[] scratch) throws IOException {
        int rawLen = writer.rawLength();
        var bytes = new RawBuffer(rawLen + admission.digests().size() * REFERENCE + cuts.size() * 48 + 36);
        try (var out = new DataOutputStream(bytes)) {
            out.writeLong(admission.authority().getMostSignificantBits());
            out.writeLong(admission.authority().getLeastSignificantBits());
            out.writeLong(admission.sequence());
            Cut previous = null;
            for (int i = 0; i < cuts.size(); i++) {
                Cut cut = cuts.get(i);
                if (!cut.authority().equals(admission.authority())) throw new IOException("Recording Authority Changed");
                if (cut.equals(previous)) continue;
                out.writeInt(times.get(i));
                out.writeUTF(cut.dimension());
                out.writeLong(cut.incarnation());
                out.writeLong(cut.tick());
                out.writeLong(cut.sequence());
                previous = cut;
            }
            out.writeInt(-1);
            if (offsets == null) {
                out.writeInt(-rawLen);
                out.writeInt(admission.digests().size());
                for (byte[] digest : admission.digests()) out.write(digest);
                writer.writeRawTo(out);
            } else {
                out.writeInt(writer.size());
                out.writeInt(chunks.size());
                int start = 0, cursor = 0;
                for (int i = 0; i < chunks.size(); i++) {
                    int offset = offsets.get(i);
                    out.writeInt(offset);
                    out.writeInt(chunks.get(i).length);
                    out.write(admission.digests().get(i));
                    writer.writeRawTo(out, cursor, offset - start);
                    cursor += offset - start;
                    start = offset + chunks.get(i).length;
                }
                writer.writeRawTo(out, cursor, writer.size() - start);
            }
        }
        return pack(bytes.array(), 0, bytes.size(), true, deflater, scratch);
    }

    static byte[] deflate(byte[] raw, int offset, int length, Deflater sharedDeflater, byte[] sharedScratch) {
        if (length > BLOCK) throw new ReSyncProtocolException(PAYLOAD_TOO_LARGE, "ReSync compression payload exceeds the protocol limit");
        var out = new RawBuffer(Math.min(Math.max(length / 2, 64), 65536));
        boolean owned = sharedDeflater == null;
        Deflater deflater = owned ? new Deflater() : sharedDeflater;
        byte[] scratch = sharedScratch != null && sharedScratch.length >= 1024 ? sharedScratch : new byte[8192];
        try {
            deflateInto(raw, offset, length, deflater, scratch, out);
            return out.toByteArray();
        } finally {
            if (owned) deflater.end();
            else deflater.reset();
        }
    }

    private static void deflateInto(byte[] raw, int offset, int length, Deflater deflater, byte[] scratch, ByteArrayOutputStream out) {
        deflater.reset();
        deflater.setInput(raw, offset, length);
        deflater.finish();
        while (!deflater.finished()) {
            int count = deflater.deflate(scratch);
            if (count == 0 && !deflater.finished()) throw new ReSyncProtocolException(COMPRESSION_FAILED, "ReSync compression made no progress");
            if (count > 0) out.write(scratch, 0, count);
        }
    }

    static byte[] inflate(byte[] data, int offset, int length, int maximumOutputBytes, Inflater sharedInflater, byte[] sharedScratch) {
        if (length <= 0) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is required");
        boolean owned = sharedInflater == null;
        Inflater inflater = owned ? new Inflater() : sharedInflater;
        byte[] scratch = sharedScratch != null && sharedScratch.length >= 1024 ? sharedScratch : new byte[8192];
        try {
            inflater.reset();
            inflater.setInput(data, offset, length);
            int initial = (int) Math.min(maximumOutputBytes, Math.max(32L, Math.min((long) length * 2, 65536L)));
            var output = new ByteArrayOutputStream(initial);
            while (!inflater.finished()) {
                int count;
                try {
                    count = inflater.inflate(scratch);
                } catch (DataFormatException exception) {
                    throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is malformed", exception);
                }
                if (count > 0) {
                    if ((long) output.size() + count > maximumOutputBytes) {
                        throw new ReSyncProtocolException(PAYLOAD_TOO_LARGE, "Decompressed ReSync payload exceeds the configured limit");
                    }
                    output.write(scratch, 0, count);
                    continue;
                }
                if (inflater.finished()) continue;
                if (inflater.needsInput()) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is incomplete");
                if (inflater.needsDictionary()) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload requires a dictionary");
                throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync decompression made no progress");
            }
            if (inflater.getRemaining() != 0) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload contains trailing bytes");
            return output.toByteArray();
        } finally {
            if (owned) inflater.end();
            else inflater.reset();
        }
    }

    private static int inflateExact(Inflater inflater, byte[] input, int inputOffset, int inputLength, byte[] output, int outputOffset, int limit) {
        inflater.reset();
        inflater.setInput(input, inputOffset, inputLength);
        int written = 0;
        try {
            while (!inflater.finished()) {
                int count = written < limit
                    ? inflater.inflate(output, outputOffset + written, limit - written)
                    : inflater.inflate(new byte[1]);
                if (count > 0) {
                    if (written + count > limit) {
                        throw new ReSyncProtocolException(PAYLOAD_TOO_LARGE, "Decompressed ReSync payload exceeds the configured limit");
                    }
                    written += count;
                    continue;
                }
                if (inflater.finished()) continue;
                if (inflater.needsInput()) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is incomplete");
                if (inflater.needsDictionary()) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload requires a dictionary");
                throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync decompression made no progress");
            }
            if (inflater.getRemaining() != 0) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload contains trailing bytes");
            return written;
        } catch (DataFormatException exception) {
            throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is malformed", exception);
        }
    }

    static byte[] pack(byte[] raw) throws IOException {
        return pack(raw, 0, raw.length, false, null, null);
    }

    private static byte[] pack(byte[] raw, int offset, int length, boolean magic, Deflater sharedDeflater, byte[] sharedScratch) throws IOException {
        if (length > LIMIT) throw new IOException("Recording Track Too Large");
        boolean owned = sharedDeflater == null;
        Deflater deflater = owned ? new Deflater() : sharedDeflater;
        byte[] scratch = sharedScratch != null && sharedScratch.length >= 1024 ? sharedScratch : new byte[8192];
        try {
            if (length <= BLOCK) {
                var bytes = new RawBuffer(Math.min(Math.max(length / 2, 64), 65536) + (magic ? 4 : 0));
                if (magic) {
                    bytes.write(MAGIC >>> 24);
                    bytes.write(MAGIC >>> 16);
                    bytes.write(MAGIC >>> 8);
                    bytes.write(MAGIC);
                }
                deflateInto(raw, offset, length, deflater, scratch, bytes);
                return bytes.toByteArray();
            }
            var bytes = new RawBuffer(Math.min(length / 2, 131072) + (magic ? 8 : 4));
            var blockOut = new RawBuffer(65536);
            try (var out = new DataOutputStream(bytes)) {
                if (magic) out.writeInt(MAGIC);
                out.writeInt(-length);
                for (int i = 0; i < length; i += BLOCK) {
                    blockOut.reset();
                    deflateInto(raw, offset + i, Math.min(BLOCK, length - i), deflater, scratch, blockOut);
                    out.writeInt(blockOut.size());
                    out.write(blockOut.array(), 0, blockOut.size());
                }
            }
            return bytes.toByteArray();
        } finally {
            if (owned) deflater.end();
            else deflater.reset();
        }
    }

    static byte[] unpack(byte[] body) throws IOException {
        return unpack(body, 0, body.length, null, null);
    }

    private static byte[] unpack(byte[] file, int offset, int length, Inflater sharedInflater, byte[] sharedScratch) throws IOException {
        if (length < 4) throw new IOException("Truncated Recording Track");
        int marker = intAt(file, offset);
        if (marker >= 0) return inflate(file, offset, length, BLOCK, sharedInflater, sharedScratch);
        if (marker < -LIMIT || marker >= -BLOCK) throw new IOException("Invalid Recording Track Size");
        byte[] raw = new byte[-marker];
        boolean owned = sharedInflater == null;
        Inflater inflater = owned ? new Inflater() : sharedInflater;
        int pos = offset + 4, end = offset + length;
        try {
            for (int i = 0; i < raw.length; i += BLOCK) {
                if (end - pos < 4) throw new IOException("Truncated Recording Block");
                int size = intAt(file, pos);
                pos += 4;
                if (size <= 0 || size > end - pos || size > BLOCK + 65536) throw new IOException("Invalid Recording Block");
                int blockLen = Math.min(BLOCK, raw.length - i);
                if (inflateExact(inflater, file, pos, size, raw, i, blockLen) != blockLen) throw new IOException("Truncated Recording Block");
                pos += size;
            }
            if (pos != end) throw new IOException("Trailing Recording Blocks");
            return raw;
        } finally {
            if (owned) inflater.end();
            else inflater.reset();
        }
    }

    RecordingTrack(byte[] file, int length) throws IOException {
        this(file, length, null, null);
    }

    RecordingTrack(byte[] file, int length, Inflater inflater, byte[] scratch) throws IOException {
        if (length < 4 || 12 + length > file.length) throw new IOException("Truncated Recording Track");
        body = unpack(file, 16, length - 4, inflater, scratch);
        try (var in = new DataInputStream(new ByteArrayInputStream(body))) {
            authority = new UUID(in.readLong(), in.readLong());
            int end = intAt(file, 0), first = (end - 1) / PlayerRecording.PAGE_TICKS * PlayerRecording.PAGE_TICKS;
            long admitted = in.readLong();
            int previous = -1;
            for (int t = in.readInt(); t != -1; t = in.readInt()) {
                String world = in.readUTF();
                Cut cut = new Cut(authority, in.readLong(), world, in.readLong(), in.readLong());
                if (t <= previous || t >= end || t < first || t >= 72000 || cut.sequence() > admitted || (cut.sequence() == 0) != (cut.tick() == 0)) throw new IOException("Invalid Recording Cut");
                fences.add(new Fence(t, cut));
                previous = t;
            }
            int marker = in.readInt();
            temporal = marker < 0;
            size = Math.abs(marker);
            int count = in.readInt();
            if (size < 3 || size > PlayerRecording.MAX_BYTES || count < 0 || count > 8192) throw new IOException("Invalid Recording Track");
            if (temporal) {
                if (in.available() != size + count * 32) throw new IOException("Invalid Recording Facts");
                var unique = new HashMap<ByteBuffer, Integer>(count);
                int[] mapping = null;
                for (int i = 0; i < count; i++) {
                    byte[] digest = in.readNBytes(32);
                    Integer previousId = unique.putIfAbsent(ByteBuffer.wrap(digest), ids.size());
                    if (previousId != null && mapping == null) {
                        mapping = new int[count];
                        for (int j = 0; j < i; j++) mapping[j] = j;
                    }
                    if (mapping != null) mapping[i] = previousId == null ? ids.size() : previousId;
                    if (previousId == null) ids.add(digest);
                }
                aliases = mapping;
                offsets = lengths = new int[0];
                start = body.length - in.available();
                return;
            }
            start = body.length - in.available();
            aliases = null;
            offsets = new int[count];
            lengths = new int[count];
            int endOffset = 0;
            for (int i = 0; i < count; i++) {
                int offset = offsets[i] = in.readInt(), n = lengths[i] = in.readInt();
                if (offset < Math.max(3, endOffset) || n < 8 || n > size - offset) throw new IOException("Invalid Recording Span");
                byte[] digest = new byte[32];
                in.readFully(digest);
                ids.add(digest);
                in.skipNBytes(offset - endOffset);
                endOffset = offset + n;
            }
            if (in.available() != size - endOffset) throw new IOException("Trailing Recording Data");
        }
    }

    boolean temporal() { return temporal; }

    private Map<Integer, String> pointers;

    long coordinates(int offset) { return RecordingFacts.longAt(body, start + offset); }

    byte[] pointer(String world, int offset, int length, int checksum) throws IOException {
        if (pointers == null) {
            pointers = PlayerRecording.terrainPointers(body, start, body.length - start, RecordingFacts.POINTER);
        }
        if (!world.equals(pointers.get(offset)) || length != RecordingFacts.POINTER || RecordingFacts.checksum(body, start + offset, length) != checksum) {
            throw new IOException("Invalid Recording Terrain Pointer");
        }
        return digest(offset, length);
    }

    byte[] digest(int offset, int length) throws IOException {
        if (temporal) {
            if (offset < 3 || offset > size - RecordingFacts.POINTER || length != RecordingFacts.POINTER) throw new IOException("Invalid Recording Pointer");
            int index = intAt(body, start + offset + 8);
            if (index < 0 || index >= (aliases == null ? ids.size() : aliases.length)) throw new IOException("Invalid Recording Revision");
            return ids.get(aliases == null ? index : aliases[index]);
        }
        int i = Arrays.binarySearch(offsets, offset);
        if (i < 0 || lengths[i] != length) throw new IOException("Unknown Recording Terrain");
        return ids.get(i);
    }

    byte[] materialize(RetraceRuntime history, boolean packed) throws IOException {
        return materialize(history, packed, -1, null, temporal ? new RecordingFacts.Cache() : null, null, null);
    }

    byte[] materialize(RetraceRuntime history, boolean packed, int page, Map<ReplayBundle.Ref, ReplayBundle.Ref> translated, RecordingFacts.Cache cache) throws IOException {
        return materialize(history, packed, page, translated, cache, null, null);
    }

    byte[] materialize(RetraceRuntime history, boolean packed, int page, Map<ReplayBundle.Ref, ReplayBundle.Ref> translated,
                       RecordingFacts.Cache cache, Deflater deflater, byte[] scratch) throws IOException {
        verify(history);
        if (temporal) return new RecordingFacts.Reader(history, ids, aliases, cache).project(body, start, body.length - start, packed, page, translated, deflater, scratch);
        return PlayerRecording.portable(assembleRaw(history), offsets, lengths, packed, deflater, scratch);
    }

    PlayerRecording.Packed materializePacked(RetraceRuntime history, boolean packed, RecordingFacts.Cache cache, Deflater deflater, byte[] scratch) throws IOException {
        verify(history);
        if (temporal) return new RecordingFacts.Reader(history, ids, aliases, cache).projectPacked(body, start, body.length - start, packed, deflater, scratch);
        return PlayerRecording.portablePacked(assembleRaw(history), offsets, lengths, packed, deflater, scratch);
    }

    private byte[] assembleRaw(RetraceRuntime history) throws IOException {
        byte[] raw = new byte[size];
        int cursor = start, position = 0;
        if (!ids.isEmpty()) {
            var chunks = await(history.readContent(ids));
            for (int i = 0; i < ids.size(); i++) {
                var chunk = chunks.get(i);
                if (chunk.length() != lengths[i]) throw new IOException("Invalid Recording Terrain");
                int events = offsets[i] - position;
                cursor += REFERENCE;
                System.arraycopy(body, cursor, raw, position, events);
                cursor += events;
                chunk.copyInto(raw, offsets[i]);
                position = offsets[i] + chunk.length();
            }
        }
        System.arraycopy(body, cursor, raw, position, size - position);
        return raw;
    }
}
