package restudio.resync.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import static restudio.resync.protocol.ReSyncProtocolException.Reason.DECOMPRESSION_FAILED;
import static restudio.resync.protocol.ReSyncProtocolException.Reason.PAYLOAD_TOO_LARGE;

public final class PlayerRecording {
    public static final int VERSION = 1;
    public static final int PAGE_TICKS = 100;
    public static final int MAX_BYTES = 12 * 1024 * 1024;
    public static final int BLOCK_SIZE = 64 * 1024;
    private static final int TERRAIN_BLOCK = 1024 * 1024;
    private static final int ARCHIVE_BLOCK = 2 * TERRAIN_BLOCK;
    private static final int ARCHIVE = Integer.MIN_VALUE;
    public static final int MAX_HEADER = Integer.BYTES * (1 + MAX_BYTES / BLOCK_SIZE);
    public static final int MAX_PACKED = MAX_BYTES + MAX_HEADER;
    public static final int MAX_ENCODED = (MAX_PACKED + 2) / 3 * 4;
    private static final int MAX_EVENTS = 8192;
    private static final int MAX_SYMBOLS = 8192;
    private static final int MAX_VALUES = 500_000;
    private static final int EVENT = 0, POSE = 1, DATA = 2, TERRAIN = 3;
    private static final int NIL = 0, FALSE = 1, TRUE = 2, INTEGER = 3, FLOAT = 4, DOUBLE = 5, STRING = 6, ARRAY = 7, OBJECT = 8;

    private static final byte[] BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".getBytes(StandardCharsets.US_ASCII);

    private PlayerRecording() {}

    public record Frame(int tick, JsonObject event, ByteBuffer terrain) {}

    public static final class Packed {
        private final byte[][] blocks;
        private final int length;
        private final int blockSize;

        private Packed(byte[][] blocks, int length, int blockSize) {
            this.blocks = blocks;
            this.length = length;
            this.blockSize = blockSize;
        }

        public static Packed wrap(byte[] data) {
            return new Packed(new byte[][]{data}, data.length, Math.max(1, data.length));
        }

        public int length() { return length; }

        public byte get(int index) {
            if (index < 0 || index >= length) throw invalid();
            return blocks.length == 1 ? blocks[0][index] : blocks[index / blockSize][index % blockSize];
        }

        public byte[] toByteArray() {
            if (blocks.length == 1 && blocks[0].length == length) return blocks[0];
            byte[] out = new byte[length];
            int pos = 0;
            for (byte[] block : blocks) {
                int n = Math.min(block.length, length - pos);
                System.arraycopy(block, 0, out, pos, n);
                pos += n;
            }
            return out;
        }

        public void encodeBase64(int start, int end, byte[] dst, int dstOffset) {
            int encodedLength = (length + 2) / 3 * 4;
            if (start < 0 || end < start || end > encodedLength || dstOffset < 0 || end - start > dst.length - dstOffset) throw invalid();
            if (start == end) return;
            int out = dstOffset;
            int pos = (start / 4) * 3;
            int b64 = (start / 4) * 4;
            if (b64 < start) {
                int avail = Math.min(3, length - pos);
                int b0 = get(pos) & 0xFF;
                int b1 = avail > 1 ? get(pos + 1) & 0xFF : 0;
                int b2 = avail > 2 ? get(pos + 2) & 0xFF : 0;
                int skip = start - b64;
                int limit = Math.min(4, end - b64);
                if (skip <= 0 && limit > 0) dst[out++] = BASE64[b0 >>> 2];
                if (skip <= 1 && limit > 1) dst[out++] = BASE64[((b0 & 3) << 4) | (b1 >>> 4)];
                if (skip <= 2 && limit > 2) dst[out++] = avail > 1 ? BASE64[((b1 & 15) << 2) | (b2 >>> 6)] : (byte) '=';
                if (skip <= 3 && limit > 3) dst[out++] = avail > 2 ? BASE64[b2 & 63] : (byte) '=';
                pos += 3;
                b64 += 4;
            }
            while (b64 + 4 <= end && pos + 3 <= length) {
                int bi = blocks.length == 1 ? 0 : pos / blockSize;
                int off = blocks.length == 1 ? pos : pos % blockSize;
                byte[] block = blocks[bi];
                int availBytes = Math.min(block.length - off, length - pos);
                int triplets = Math.min(availBytes / 3, (end - b64) / 4);
                if (triplets > 0) {
                    int stop = off + triplets * 3;
                    for (int p = off; p < stop; p += 3) {
                        int v = ((block[p] & 0xFF) << 16) | ((block[p + 1] & 0xFF) << 8) | (block[p + 2] & 0xFF);
                        dst[out] = BASE64[(v >>> 18) & 63];
                        dst[out + 1] = BASE64[(v >>> 12) & 63];
                        dst[out + 2] = BASE64[(v >>> 6) & 63];
                        dst[out + 3] = BASE64[v & 63];
                        out += 4;
                    }
                    pos += triplets * 3;
                    b64 += triplets * 4;
                } else {
                    int v = ((get(pos) & 0xFF) << 16) | ((get(pos + 1) & 0xFF) << 8) | (get(pos + 2) & 0xFF);
                    dst[out] = BASE64[(v >>> 18) & 63];
                    dst[out + 1] = BASE64[(v >>> 12) & 63];
                    dst[out + 2] = BASE64[(v >>> 6) & 63];
                    dst[out + 3] = BASE64[v & 63];
                    out += 4;
                    pos += 3;
                    b64 += 4;
                }
            }
            if (b64 < end) {
                int avail = Math.min(3, length - pos);
                int b0 = get(pos) & 0xFF;
                int b1 = avail > 1 ? get(pos + 1) & 0xFF : 0;
                int b2 = avail > 2 ? get(pos + 2) & 0xFF : 0;
                int limit = end - b64;
                if (limit > 0) dst[out++] = BASE64[b0 >>> 2];
                if (limit > 1) dst[out++] = BASE64[((b0 & 3) << 4) | (b1 >>> 4)];
                if (limit > 2) dst[out++] = avail > 1 ? BASE64[((b1 & 15) << 2) | (b2 >>> 6)] : (byte) '=';
                if (limit > 3) dst[out++] = avail > 2 ? BASE64[b2 & 63] : (byte) '=';
            }
        }
    }

    public static List<Frame> decode(String data) {
        if (data.length() > MAX_ENCODED) throw invalid();
        return decodePage(Base64.getDecoder().decode(data));
    }

    public static List<Frame> decodeRaw(byte[] raw) {
        return decodeRaw(raw, 0, raw.length);
    }

    public static List<Frame> decodeRaw(byte[] raw, int offset, int length) {
        if (offset < 0 || length < 3 || length > MAX_BYTES || offset > raw.length - length) throw invalid();
        return new Reader(raw, offset, length).read();
    }

    public static Map<Integer, String> terrainPointers(byte[] raw, int offset, int length, int terrainLength) {
        if (offset < 0 || length < 3 || length > MAX_BYTES || offset > raw.length - length || terrainLength < 0) throw invalid();
        return new Reader(raw, offset, length).terrainPointers(terrainLength);
    }

    public static List<Frame> decodePage(byte[] packed) {
        byte[] raw = unpack(packed, 0, packed.length, null, null);
        return new Reader(raw, 0, raw.length).read();
    }

    public static ByteBuffer transfer(byte[] file, int offset, int length, boolean packedTerrain) {
        return transfer(file, offset, length, packedTerrain, null);
    }

    public static ByteBuffer transfer(byte[] file, int offset, int length, boolean packedTerrain, ReSyncCompression archive) {
        ByteBuffer data = ByteBuffer.wrap(file, offset, length);
        int marker = data.getInt(offset);
        if (marker >= 0 || packedTerrain && marker >= -MAX_BYTES) return data;
        List<RecordingTerrain.Span> spans = packedTerrain ? new ArrayList<>() : null;
        byte[] raw = unpack(file, offset, length, archive, spans);
        return ByteBuffer.wrap(pack(raw, spans == null ? List.of() : spans));
    }

    private static byte[] unpack(byte[] packed, int start, int length, ReSyncCompression archive, List<RecordingTerrain.Span> spans) {
        Directory directory = new Directory(ByteBuffer.wrap(packed, start, length), length, archive);
        byte[] page = new byte[directory.size];
        byte[] scratch = null;
        Inflater inflater = null;
        try {
            for (int i = 0; i < directory.count(); i++) {
                int from = start + directory.offset(i);
                int stored = directory.offset(i + 1) - directory.offset(i);
                int target = i * directory.blockSize;
                int raw = directory.rawSize(i);
                if (stored == raw) {
                    System.arraycopy(packed, from, page, target, raw);
                } else if (directory.blockSize == ARCHIVE_BLOCK) {
                    byte[] data = directory.expand(i, Arrays.copyOfRange(packed, from, from + stored), spans);
                    System.arraycopy(data, 0, page, target, raw);
                } else {
                    if (inflater == null) inflater = new Inflater();
                    else inflater.reset();
                    inflater.setInput(packed, from, stored);
                    if (directory.split[i]) {
                        int limit = RecordingTerrain.limit(raw);
                        if (scratch == null || scratch.length < limit) scratch = new byte[limit];
                        int used = inflate(inflater, scratch, 0, limit);
                        RecordingTerrain.join(ByteBuffer.wrap(scratch, 0, used), page, target, raw, spans, target, false);
                    } else if (inflate(inflater, page, target, raw) != raw) throw invalid();
                }
            }
            return page;
        } finally {
            if (inflater != null) inflater.end();
        }
    }

    private static int inflate(Inflater inflater, byte[] output, int offset, int limit) {
        try {
            int written = 0;
            while (!inflater.finished()) {
                int count = written < limit ? inflater.inflate(output, offset + written, limit - written) : inflater.inflate(new byte[1]);
                if (count > limit - written)
                    throw new ReSyncProtocolException(PAYLOAD_TOO_LARGE, "Decompressed ReSync payload exceeds the configured limit");
                if (count == 0 && !inflater.finished()) {
                    if (inflater.needsInput()) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is incomplete");
                    if (inflater.needsDictionary()) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload requires a dictionary");
                    throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync decompression made no progress");
                }
                written += count;
            }
            if (inflater.getRemaining() != 0) throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload contains trailing bytes");
            return written;
        } catch (DataFormatException exception) {
            throw new ReSyncProtocolException(DECOMPRESSION_FAILED, "ReSync compressed payload is malformed", exception);
        }
    }

    static final class Buffer {
        private byte[][] parts = new byte[1][];
        private byte[] current;
        private int size;

        Buffer() {
            current = parts[0] = new byte[128];
        }

        Buffer(byte[] data) {
            current = parts[0] = data;
            size = data.length;
        }

        int size() { return size; }

        private void grow() {
            if (size < BLOCK_SIZE) {
                current = parts[0] = Arrays.copyOf(current, Math.min(BLOCK_SIZE, current.length * 2));
            } else {
                int index = size / BLOCK_SIZE;
                if (index == parts.length) parts = Arrays.copyOf(parts, index * 2);
                current = parts[index] = new byte[BLOCK_SIZE];
            }
        }

        void writeInt(int value) {
            write(value >>> 24);
            write(value >>> 16);
            write(value >>> 8);
            write(value);
        }

        void prefix() { ByteBuffer.wrap(parts[0]).putInt(size - 4); }

        void write(int value) {
            int offset = size & (BLOCK_SIZE - 1);
            if (offset == current.length || offset == 0 && size != 0) grow();
            current[offset] = (byte) value;
            size++;
        }

        void write(byte[] data, int start, int count) {
            while (count != 0) {
                int offset = size & (BLOCK_SIZE - 1);
                if (offset == 0 && size != 0) grow();
                if (current.length < BLOCK_SIZE && count > current.length - offset) {
                    int capacity = Math.min(BLOCK_SIZE, Math.max(current.length * 2, offset + count));
                    current = parts[0] = Arrays.copyOf(current, capacity);
                }
                int n = Math.min(count, current.length - offset);
                System.arraycopy(data, start, current, offset, n);
                size += n;
                start += n;
                count -= n;
            }
        }

        byte get(int index) {
            if (index < 0 || index >= size) throw invalid();
            return parts.length == 1 ? current[index] : parts[index / BLOCK_SIZE][index & (BLOCK_SIZE - 1)];
        }

        void copy(int start, int count, Buffer target) {
            while (count > 0) {
                int offset = parts.length == 1 ? start : start & (BLOCK_SIZE - 1);
                int n = parts.length == 1 ? count : Math.min(count, BLOCK_SIZE - offset);
                target.write(parts.length == 1 ? current : parts[start / BLOCK_SIZE], offset, n);
                start += n;
                count -= n;
            }
        }

        void append(ByteBuffer target, int start, int count) {
            if (parts.length == 1) {
                target.put(current, start, count);
                return;
            }
            while (count > 0) {
                int offset = start & (BLOCK_SIZE - 1);
                int n = Math.min(count, BLOCK_SIZE - offset);
                target.put(parts[start / BLOCK_SIZE], offset, n);
                start += n;
                count -= n;
            }
        }

        byte[] bytes(int start, int count) {
            ByteBuffer data = ByteBuffer.allocate(count);
            append(data, start, count);
            return data.array();
        }

        void writeTo(OutputStream target, int start, int count) throws IOException {
            if (start < 0 || count < 0 || start > size - count) throw invalid();
            if (parts.length == 1) {
                target.write(current, start, count);
                return;
            }
            while (count > 0) {
                int offset = start & (BLOCK_SIZE - 1);
                int n = Math.min(count, BLOCK_SIZE - offset);
                target.write(parts[start / BLOCK_SIZE], offset, n);
                start += n;
                count -= n;
            }
        }

        Packed toPacked() {
            if (size == 0) return new Packed(new byte[][]{new byte[0]}, 0, BLOCK_SIZE);
            int count = (size + BLOCK_SIZE - 1) / BLOCK_SIZE;
            byte[][] out = new byte[count][];
            for (int i = 0; i < count - 1; i++) out[i] = parts[i];
            int last = count - 1;
            int rem = size - last * BLOCK_SIZE;
            out[last] = parts[last].length == rem ? parts[last] : Arrays.copyOf(parts[last], rem);
            return new Packed(out, size, BLOCK_SIZE);
        }

        void feed(Deflater codec, int start, int count, byte[] scratch, Buffer result) {
            while (count > 0) {
                int offset = parts.length == 1 ? start : start & (BLOCK_SIZE - 1);
                int n = parts.length == 1 ? count : Math.min(count, BLOCK_SIZE - offset);
                codec.setInput(parts.length == 1 ? current : parts[start / BLOCK_SIZE], offset, n);
                while (!codec.needsInput()) {
                    int written = codec.deflate(scratch);
                    if (written == 0 && !codec.needsInput()) throw invalid();
                    result.write(scratch, 0, written);
                }
                start += n;
                count -= n;
            }
        }
    }

    private record Compressed(Buffer[] blocks, int[] sizes, int blockSize, int marker, int size) {}

    private static Compressed compressBlocks(Buffer page, List<RecordingTerrain.Span> spans, ReSyncCompression archive, Deflater sharedDeflater, byte[] sharedScratch) {
        int blockSize = archive != null ? ARCHIVE_BLOCK : spans.isEmpty() ? BLOCK_SIZE : TERRAIN_BLOCK;
        int count = (page.size() + blockSize - 1) / blockSize;
        int size = (count + 1) * 4;
        Buffer[] blocks = new Buffer[count];
        int[] sizes = new int[count];
        int first = 0;
        byte[] scratch = archive == null ? (sharedScratch != null && sharedScratch.length >= 1024 ? sharedScratch : new byte[8192]) : null;
        boolean owned = archive == null && sharedDeflater == null;
        Deflater codec = archive == null ? (owned ? new Deflater() : sharedDeflater) : null;
        try {
            for (int i = 0; i < count; i++) {
                int start = i * blockSize;
                int length = Math.min(blockSize, page.size() - start);
                while (first < spans.size() && spans.get(first).start() < start) first++;
                var split = first == spans.size() ? null : RecordingTerrain.split(page, start, length, spans, first, archive != null);
                Buffer compressed;
                if (archive != null) {
                    byte[] data = split == null ? page.bytes(start, length) : split.bytes();
                    compressed = new Buffer(archive.compress(data));
                } else {
                    if (i != 0 || !owned) codec.reset();
                    compressed = new Buffer();
                    if (split == null) page.feed(codec, start, length, scratch, compressed);
                    else split.feed(codec, scratch, compressed);
                    codec.finish();
                    while (!codec.finished()) {
                        int written = codec.deflate(scratch);
                        if (written == 0 && !codec.finished()) throw invalid();
                        compressed.write(scratch, 0, written);
                    }
                }
                if (compressed.size() >= length) {
                    sizes[i] = length;
                } else {
                    blocks[i] = compressed;
                    sizes[i] = split == null ? compressed.size() : -compressed.size();
                }
                size += Math.abs(sizes[i]);
            }
        } finally {
            if (codec != null) {
                if (owned) codec.end();
                else codec.reset();
            }
        }
        int marker = archive != null ? ARCHIVE | page.size() : spans.isEmpty() ? page.size() : -page.size();
        return new Compressed(blocks, sizes, blockSize, marker, size);
    }

    private static byte[] pack(byte[] page, List<RecordingTerrain.Span> spans) {
        return pack(new Buffer(page), spans, null, null, null);
    }

    private static byte[] pack(Buffer page, List<RecordingTerrain.Span> spans, ReSyncCompression archive, Deflater deflater, byte[] scratch) {
        Compressed result = compressBlocks(page, spans, archive, deflater, scratch);
        ByteBuffer packed = ByteBuffer.allocate(result.size);
        packed.putInt(result.marker);
        for (int length : result.sizes) packed.putInt(length);
        for (int i = 0; i < result.blocks.length; i++) {
            if (result.blocks[i] == null) page.append(packed, i * result.blockSize, result.sizes[i]);
            else result.blocks[i].append(packed, 0, result.blocks[i].size());
        }
        return packed.array();
    }

    private static Packed packPacked(Buffer page, List<RecordingTerrain.Span> spans, ReSyncCompression archive, Deflater deflater, byte[] scratch) {
        Compressed result = compressBlocks(page, spans, archive, deflater, scratch);
        Buffer packed = new Buffer();
        packed.writeInt(result.marker);
        for (int length : result.sizes) packed.writeInt(length);
        for (int i = 0; i < result.blocks.length; i++) {
            if (result.blocks[i] == null) page.copy(i * result.blockSize, result.sizes[i], packed);
            else result.blocks[i].copy(0, result.blocks[i].size(), packed);
        }
        return packed.toPacked();
    }

    public static final class Directory {
        private final int size, blockSize;
        private final int[] offsets;
        private final boolean[] split;
        private final ReSyncCompression codec;

        public Directory(ByteBuffer header, int packed) {
            this(header, packed, null);
        }

        public Directory(ByteBuffer header, int packed, ReSyncCompression archive) {
            if (header.remaining() < 4 || packed > MAX_PACKED) throw invalid();
            int marker = header.getInt();
            boolean archived = marker < -MAX_BYTES;
            if (archived && archive == null) throw invalid();
            codec = archived ? archive : ReSyncCompression.deflate();
            size = archived ? marker & ~ARCHIVE : Math.abs(marker);
            blockSize = archived ? ARCHIVE_BLOCK : marker < 0 ? TERRAIN_BLOCK : BLOCK_SIZE;
            if (size < 3 || size > MAX_BYTES) throw invalid();
            int count = (size + blockSize - 1) / blockSize;
            if (header.remaining() < count * 4) throw invalid();
            offsets = new int[count + 1];
            split = new boolean[count];
            offsets[0] = (count + 1) * 4;
            for (int i = 0; i < count; i++) {
                int entry = header.getInt();
                int length = Math.abs(entry);
                split[i] = entry < 0;
                if (length <= 0 || length > rawSize(i) || split[i] && (marker >= 0 || length == rawSize(i))) throw invalid();
                offsets[i + 1] = offsets[i] + length;
            }
            if (offsets[count] != packed) throw invalid();
        }

        public int size() { return size; }
        public int count() { return offsets.length - 1; }
        public int offset(int block) { return offsets[block]; }
        public int blockSize() { return blockSize; }
        private int rawSize(int block) { return Math.min(blockSize, size - block * blockSize); }

        public byte[] expand(int block, byte[] data) {
            return expand(block, data, null);
        }

        private byte[] expand(int block, byte[] data, List<RecordingTerrain.Span> spans) {
            int length = rawSize(block);
            if (data.length != offsets[block + 1] - offsets[block]) throw invalid();
            if (data.length == length) return data;
            if (split[block]) return RecordingTerrain.join(codec.decompress(data, RecordingTerrain.limit(length)), length, spans, block * blockSize, blockSize == ARCHIVE_BLOCK);
            byte[] value = codec.decompress(data, length);
            if (value.length != length) throw invalid();
            return value;
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Player Recording Page");
    }

    public static byte[] portable(byte[] raw, int[] offsets, int[] lengths, boolean packedTerrain) {
        return portable(raw, offsets, lengths, packedTerrain, null, null);
    }

    public static byte[] portable(byte[] raw, int[] offsets, int[] lengths, boolean packedTerrain, Deflater deflater, byte[] scratch) {
        List<RecordingTerrain.Span> spans = portableSpans(raw, offsets, lengths, packedTerrain);
        return pack(new Buffer(raw), spans, null, deflater, scratch);
    }

    public static Packed portablePacked(byte[] raw, int[] offsets, int[] lengths, boolean packedTerrain, Deflater deflater, byte[] scratch) {
        List<RecordingTerrain.Span> spans = portableSpans(raw, offsets, lengths, packedTerrain);
        return packPacked(new Buffer(raw), spans, null, deflater, scratch);
    }

    private static List<RecordingTerrain.Span> portableSpans(byte[] raw, int[] offsets, int[] lengths, boolean packedTerrain) {
        if (raw.length < 3 || raw.length > MAX_BYTES || offsets.length != lengths.length || offsets.length > MAX_EVENTS) throw invalid();
        List<RecordingTerrain.Span> spans = packedTerrain ? new ArrayList<>(offsets.length) : List.of();
        int end = 3;
        for (int i = 0; i < offsets.length; i++) {
            if (offsets[i] < end || lengths[i] < 8 || lengths[i] > raw.length - offsets[i]) throw invalid();
            end = offsets[i] + lengths[i];
            if (packedTerrain) spans.add(new RecordingTerrain.Span(offsets[i], lengths[i]));
        }
        return spans;
    }

    private static final int SPARSE = 2;
    private static final String[] SCENE = {"p", "a", "q", "r", "c", "s", "b", "j", "hit", "die", "fx", "d", "cycle", "i",
        "e", "w", "g", "l", "m", "k", "u", "h"};
    private static final String[] VISUAL = {"sequence", "timestamp", "serverTick", "yaw", "pitch", "bodyYaw", "walkPosition",
        "walkSpeed", "speedValue", "hurtTicks", "deathTicks", "useTicks", "action", "hand", "playerId", "version", "type", "motionEpoch"};
    private static final Set<String> SCENE_RESERVED = Set.of(SCENE);
    private static final Set<String> VISUAL_RESERVED = Set.of(VISUAL);

    private static final class Motion {
        private final long[][] actors = new long[PlayerSceneView.MAX_ACTORS][];
        private final long[] root = new long[3];
        private final long[] times = new long[3];
        private long tick;

        void reset() {
            Arrays.fill(root, 0);
            Arrays.fill(actors, null);
        }

        void position(int axis, long delta) {
            root[axis] = Math.addExact(root[axis], delta);
            if (root[axis] < -8000000000L || root[axis] > 8000000000L) throw invalid();
        }

        void remove(int removed) {
            for (int i = 0; i < actors.length; i++) if ((removed & 1 << i) != 0) actors[i] = null;
        }

        void write(Writer out, JsonObject fields, boolean scene) {
            String[] keys = scene ? SCENE : VISUAL;
            if (scene) {
                if (fields.has("e")) reset();
                if (fields.has("r")) remove(fields.get("r").getAsInt());
                long time = fields.get("t").getAsLong();
                out.signed(time - tick);
                tick = time;
                out.symbol(fields.get("v").getAsString());
            }
            int mask = 0, known = scene ? 3 : 0;
            for (int i = 0; i < keys.length; i++) if (fields.has(keys[i])) {
                mask |= 1 << i;
                known++;
            }
            int extra = fields.size() - known;
            out.varint((mask << 1) | (extra == 0 ? 0 : 1));
            for (int i = 0; i < keys.length; i++) {
                if ((mask & 1 << i) == 0) continue;
                JsonElement value = fields.get(keys[i]);
                if (scene && i == 0) {
                    var p = value.getAsJsonArray();
                    if (p.size() != 3) throw invalid();
                    for (int axis = 0; axis < 3; axis++) {
                        long d = p.get(axis).getAsLong();
                        position(axis, d);
                        out.signed(d);
                    }
                } else if (scene && i == 1) writeActors(out, value.getAsJsonArray());
                else if (!scene && i < 3) {
                    long next = value.getAsLong();
                    out.signed(next - times[i]);
                    times[i] = next;
                } else out.value(value, 1);
            }
            if (extra != 0) {
                if (extra < 0 || extra > 1024) throw invalid();
                Set<String> reserved = scene ? SCENE_RESERVED : VISUAL_RESERVED;
                out.varint(extra);
                for (var entry : fields.entrySet()) {
                    String key = entry.getKey();
                    if (scene && ("type".equals(key) || "v".equals(key) || "t".equals(key))) continue;
                    if (reserved.contains(key)) continue;
                    out.symbol(key);
                    out.value(entry.getValue(), 1);
                }
            }
        }

        void writeMap(Writer out, Map<?, ?> fields, boolean scene, Function<Object, JsonElement> fallback) {
            String[] keys = scene ? SCENE : VISUAL;
            if (scene) {
                if (fields.get("e") != null) reset();
                Object removed = fields.get("r");
                if (removed != null) remove(asInt(removed));
                long time = asLong(fields.get("t"));
                out.signed(time - tick);
                tick = time;
                Object version = fields.get("v");
                if (!(version instanceof String text)) throw invalid();
                out.symbol(text);
            }
            int mask = 0, known = scene ? 3 : 0;
            for (int i = 0; i < keys.length; i++) if (fields.get(keys[i]) != null) {
                mask |= 1 << i;
                known++;
            }
            int total = 0;
            for (var entry : fields.entrySet()) if (entry.getValue() != null) total++;
            int extra = total - known;
            out.varint((mask << 1) | (extra == 0 ? 0 : 1));
            for (int i = 0; i < keys.length; i++) {
                if ((mask & 1 << i) == 0) continue;
                Object value = fields.get(keys[i]);
                if (scene && i == 0) writePosition(out, value);
                else if (scene && i == 1) writeActorsObject(out, value, fallback);
                else if (!scene && i < 3) {
                    long next = asLong(value);
                    out.signed(next - times[i]);
                    times[i] = next;
                } else out.valueObject(value, 1, fallback);
            }
            if (extra != 0) {
                if (extra < 0 || extra > 1024) throw invalid();
                Set<String> reserved = scene ? SCENE_RESERVED : VISUAL_RESERVED;
                out.varint(extra);
                for (var entry : fields.entrySet()) {
                    if (entry.getValue() == null) continue;
                    String key = String.valueOf(entry.getKey());
                    if (scene && ("type".equals(key) || "v".equals(key) || "t".equals(key))) continue;
                    if (reserved.contains(key)) continue;
                    out.symbol(key);
                    out.valueObject(entry.getValue(), 1, fallback);
                }
            }
        }

        private void writePosition(Writer out, Object value) {
            if (value instanceof long[] p) {
                if (p.length != 3) throw invalid();
                for (int axis = 0; axis < 3; axis++) {
                    long d = p[axis];
                    position(axis, d);
                    out.signed(d);
                }
            } else if (value instanceof int[] p) {
                if (p.length != 3) throw invalid();
                for (int axis = 0; axis < 3; axis++) {
                    long d = p[axis];
                    position(axis, d);
                    out.signed(d);
                }
            } else if (value instanceof List<?> p) {
                if (p.size() != 3) throw invalid();
                for (int axis = 0; axis < 3; axis++) {
                    long d = asLong(p.get(axis));
                    position(axis, d);
                    out.signed(d);
                }
            } else if (value instanceof JsonArray p) {
                if (p.size() != 3) throw invalid();
                for (int axis = 0; axis < 3; axis++) {
                    long d = p.get(axis).getAsLong();
                    position(axis, d);
                    out.signed(d);
                }
            } else throw invalid();
        }

        private void writeActorsObject(Writer out, Object value, Function<Object, JsonElement> fallback) {
            if (value instanceof JsonArray rows) {
                writeActors(out, rows);
                return;
            }
            if (!(value instanceof List<?> rows)) throw invalid();
            if (rows.size() > actors.length) throw invalid();
            out.varint(rows.size());
            for (int r = 0, count = rows.size(); r < count; r++) {
                Object element = rows.get(r);
                if (element instanceof Object[] row) writeActorArray(out, row, fallback);
                else if (element instanceof List<?> row) writeActorList(out, row, fallback);
                else if (element instanceof JsonArray row) writeActorJson(out, row);
                else throw invalid();
            }
        }

        private void writeActorArray(Writer out, Object[] row, Function<Object, JsonElement> fallback) {
            int slot = asInt(row[0]);
            if (slot < 0 || slot >= actors.length) throw invalid();
            boolean spawn = row.length >= 9;
            int base = spawn ? 9 : 5;
            if (row.length < base || row.length > base + 1) throw invalid();
            long[] before = spawn ? null : actors[slot];
            if (!spawn && before == null) throw invalid();
            int flags = slot | (spawn ? 32 : 0) | (row.length > base ? 64 : 0);
            long[] next = spawn ? new long[4] : before;
            long d0 = 0, d1 = 0, d2 = 0, d3 = 0;
            for (int i = 0; i < 4; i++) {
                long n = asLong(row[i + 1]);
                long target;
                if (i < 3) target = Math.addExact(root[i], n);
                else {
                    if (n < 0 || n > 0xffffff) throw invalid();
                    target = n;
                }
                long prev = spawn ? 0 : before[i];
                long delta = spawn ? n : target - prev;
                if (delta != 0) flags |= 128 << i;
                if (i == 0) d0 = target;
                else if (i == 1) d1 = target;
                else if (i == 2) d2 = target;
                else d3 = target;
            }
            out.varint(flags);
            if ((flags & 128) != 0) out.signed(d0 - (spawn ? root[0] : before[0]));
            if ((flags & 256) != 0) out.signed(d1 - (spawn ? root[1] : before[1]));
            if ((flags & 512) != 0) out.signed(d2 - (spawn ? root[2] : before[2]));
            if ((flags & 1024) != 0) out.varint(d3 ^ (spawn ? 0 : before[3]));
            next[0] = d0;
            next[1] = d1;
            next[2] = d2;
            next[3] = d3;
            actors[slot] = next;
            for (int i = 5; i < row.length; i++) out.valueObject(row[i], 2, fallback);
        }

        private void writeActorList(Writer out, List<?> row, Function<Object, JsonElement> fallback) {
            int slot = asInt(row.get(0));
            if (slot < 0 || slot >= actors.length) throw invalid();
            boolean spawn = row.size() >= 9;
            int base = spawn ? 9 : 5;
            if (row.size() < base || row.size() > base + 1) throw invalid();
            long[] before = spawn ? null : actors[slot];
            if (!spawn && before == null) throw invalid();
            int flags = slot | (spawn ? 32 : 0) | (row.size() > base ? 64 : 0);
            long[] next = spawn ? new long[4] : before;
            long d0 = 0, d1 = 0, d2 = 0, d3 = 0;
            for (int i = 0; i < 4; i++) {
                long n = asLong(row.get(i + 1));
                long target;
                if (i < 3) target = Math.addExact(root[i], n);
                else {
                    if (n < 0 || n > 0xffffff) throw invalid();
                    target = n;
                }
                long prev = spawn ? 0 : before[i];
                long delta = spawn ? n : target - prev;
                if (delta != 0) flags |= 128 << i;
                if (i == 0) d0 = target;
                else if (i == 1) d1 = target;
                else if (i == 2) d2 = target;
                else d3 = target;
            }
            out.varint(flags);
            if ((flags & 128) != 0) out.signed(d0 - (spawn ? root[0] : before[0]));
            if ((flags & 256) != 0) out.signed(d1 - (spawn ? root[1] : before[1]));
            if ((flags & 512) != 0) out.signed(d2 - (spawn ? root[2] : before[2]));
            if ((flags & 1024) != 0) out.varint(d3 ^ (spawn ? 0 : before[3]));
            next[0] = d0;
            next[1] = d1;
            next[2] = d2;
            next[3] = d3;
            actors[slot] = next;
            for (int i = 5; i < row.size(); i++) out.valueObject(row.get(i), 2, fallback);
        }

        private void writeActors(Writer out, JsonArray rows) {
            if (rows.size() > actors.length) throw invalid();
            out.varint(rows.size());
            for (JsonElement element : rows) writeActorJson(out, element.getAsJsonArray());
        }

        private void writeActorJson(Writer out, JsonArray row) {
            int slot = row.get(0).getAsInt();
            if (slot < 0 || slot >= actors.length) throw invalid();
            boolean spawn = row.size() >= 9;
            int base = spawn ? 9 : 5;
            if (row.size() < base || row.size() > base + 1) throw invalid();
            long[] before = spawn ? new long[4] : actors[slot];
            if (before == null) throw invalid();
            int flags = slot | (spawn ? 32 : 0) | (row.size() > base ? 64 : 0);
            long[] next = new long[4];
            for (int i = 0; i < 4; i++) {
                long n = row.get(i + 1).getAsLong();
                if (i < 3) next[i] = Math.addExact(root[i], n);
                else {
                    if (n < 0 || n > 0xffffff) throw invalid();
                    next[i] = n;
                }
                if ((spawn ? n : next[i] - before[i]) != 0) flags |= 128 << i;
            }
            out.varint(flags);
            for (int i = 0; i < 4; i++) if ((flags & 128 << i) != 0) {
                if (i == 3) out.varint(next[i] ^ before[i]);
                else out.signed(next[i] - (spawn ? root[i] : before[i]));
            }
            actors[slot] = next;
            for (int i = 5; i < row.size(); i++) out.value(row.get(i), 2);
        }

        private static long asLong(Object value) {
            if (value instanceof Number number) return number.longValue();
            if (value instanceof JsonElement element) return element.getAsLong();
            throw invalid();
        }

        private static int asInt(Object value) {
            if (value instanceof Number number) return number.intValue();
            if (value instanceof JsonElement element) return element.getAsInt();
            throw invalid();
        }

        JsonObject read(Reader in, boolean scene) {
            String[] keys = scene ? SCENE : VISUAL;
            var fields = new JsonObject();
            if (scene) {
                fields.addProperty("type", "player_scene");
                fields.addProperty("t", tick += in.signed());
                fields.addProperty("v", in.symbol());
            }
            int bits = in.size((2 << keys.length) - 1), mask = bits >>> 1;
            if (scene && (mask & 1 << 14) != 0) reset();
            int updated = 0;
            for (int i = 0; i < keys.length; i++) {
                if ((mask & 1 << i) == 0) continue;
                if (scene && i == 0) {
                    var p = new JsonArray();
                    for (int axis = 0; axis < 3; axis++) {
                        long d = in.signed();
                        position(axis, d);
                        p.add(d);
                    }
                    fields.add("p", p);
                } else if (scene && i == 1) {
                    var rows = new JsonArray();
                    int count = in.size(actors.length);
                    for (int j = 0; j < count; j++) {
                        int flags = in.size(2047), slot = flags & 31;
                        if ((updated & 1 << slot) != 0) throw invalid();
                        updated |= 1 << slot;
                        boolean spawn = (flags & 32) != 0;
                        long[] state = spawn ? new long[4] : actors[slot];
                        if (state == null) throw invalid();
                        var row = new JsonArray();
                        row.add(slot);
                        for (int n = 0; n < 4; n++) {
                            boolean changed = (flags & 128 << n) != 0;
                            if (n == 3) {
                                if (changed) state[n] ^= in.size(0xffffff);
                                row.add(state[n]);
                            } else {
                                state[n] = Math.addExact(spawn ? root[n] : state[n], changed ? in.signed() : 0);
                                row.add(Math.subtractExact(state[n], root[n]));
                            }
                        }
                        actors[slot] = state;
                        int extra = (spawn ? 4 : 0) + ((flags & 64) == 0 ? 0 : 1);
                        for (int k = 0; k < extra; k++) row.add(in.value(2));
                        rows.add(row);
                    }
                    fields.add("a", rows);
                } else if (!scene && i < 3) fields.addProperty(keys[i], times[i] += in.signed());
                else fields.add(keys[i], in.value(1));
            }
            if (scene && fields.has("e") && (!fields.has("w") || !fields.has("p"))) throw invalid();
            if (scene && fields.has("r")) {
                int removed = fields.get("r").getAsInt();
                if ((removed & updated) != 0) throw invalid();
                remove(removed);
            }
            if ((bits & 1) != 0) {
                int count = in.size(1024);
                Set<String> reserved = scene ? SCENE_RESERVED : VISUAL_RESERVED;
                for (int i = 0; i < count; i++) {
                    String key = in.symbol();
                    if (fields.has(key) || reserved.contains(key)) throw invalid();
                    fields.add(key, in.value(1));
                }
            }
            return fields;
        }

        void skip(Reader in, boolean scene) {
            String[] keys = scene ? SCENE : VISUAL;
            if (scene) {
                tick += in.signed();
                in.symbol();
            }
            int bits = in.size((2 << keys.length) - 1), mask = bits >>> 1;
            if (scene && (mask & 1 << 14) != 0) reset();
            int updated = 0, removed = 0;
            boolean hasRemoved = false;
            for (int i = 0; i < keys.length; i++) {
                if ((mask & 1 << i) == 0) continue;
                if (scene && i == 0) {
                    for (int axis = 0; axis < 3; axis++) position(axis, in.signed());
                } else if (scene && i == 1) {
                    int count = in.size(actors.length);
                    for (int j = 0; j < count; j++) {
                        int flags = in.size(2047), slot = flags & 31;
                        if ((updated & 1 << slot) != 0) throw invalid();
                        updated |= 1 << slot;
                        boolean spawn = (flags & 32) != 0;
                        long[] state = spawn ? new long[4] : actors[slot];
                        if (state == null) throw invalid();
                        for (int n = 0; n < 4; n++) {
                            boolean changed = (flags & 128 << n) != 0;
                            if (n == 3) {
                                if (changed) state[n] ^= in.size(0xffffff);
                            } else {
                                state[n] = Math.addExact(spawn ? root[n] : state[n], changed ? in.signed() : 0);
                                Math.subtractExact(state[n], root[n]);
                            }
                        }
                        actors[slot] = state;
                        int extra = (spawn ? 4 : 0) + ((flags & 64) == 0 ? 0 : 1);
                        for (int k = 0; k < extra; k++) in.skipValue(2);
                    }
                } else if (!scene && i < 3) {
                    times[i] += in.signed();
                } else if (scene && i == 3) {
                    removed = in.value(1).getAsInt();
                    hasRemoved = true;
                } else {
                    in.skipValue(1);
                }
            }
            if (scene && (mask & 1 << 14) != 0 && ((mask & 1 << 15) == 0 || (mask & 1) == 0)) throw invalid();
            if (hasRemoved) {
                if ((removed & updated) != 0) throw invalid();
                remove(removed);
            }
            if ((bits & 1) != 0) {
                int count = in.size(1024);
                Set<String> reserved = scene ? SCENE_RESERVED : VISUAL_RESERVED;
                Set<String> seen = count > 1 ? new HashSet<>(count * 2) : null;
                for (int i = 0; i < count; i++) {
                    String key = in.symbol();
                    if (reserved.contains(key) || scene && ("type".equals(key) || "t".equals(key) || "v".equals(key))
                        || seen != null && !seen.add(key)) throw invalid();
                    in.skipValue(1);
                }
            }
        }
    }

    public static final class Writer {
        private final Buffer out = new Buffer();
        private final Map<String, Integer> symbols = new HashMap<>();
        private final List<RecordingTerrain.Span> terrain = new ArrayList<>();
        private final JsonObject[] previous = new JsonObject[3];
        private final Map<?, ?>[] previousMap = new Map<?, ?>[3];
        private int tick, events, values;

        private final Motion motion;

        public Writer() { this(false); }

        public Writer(boolean sparse) {
            motion = sparse ? new Motion() : null;
            out.write('R');
            out.write('P');
            out.write(sparse ? SPARSE : VERSION);
        }

        public void event(int time, JsonObject event) {
            String type = event.get("type").getAsString();
            int kind = switch (type) {
                case "player_visual" -> "pose".equals(event.get("action").getAsString()) ? POSE : EVENT;
                case "playerData" -> DATA;
                case "player_scene" -> EVENT;
                default -> throw invalid();
            };
            JsonObject fields = kind == DATA ? event.getAsJsonObject("data") : event;
            JsonObject last = previous[kind];
            if (kind != EVENT && last != null) {
                JsonObject delta = new JsonObject();
                for (var entry : fields.entrySet()) {
                    if (!entry.getValue().equals(last.get(entry.getKey()))) delta.add(entry.getKey(), entry.getValue());
                }
                for (String key : last.keySet()) if (!fields.has(key)) delta.add(key, JsonNull.INSTANCE);
                if (delta.size() == 0) return;
                previous[kind] = fields;
                fields = delta;
            } else if (kind != EVENT) previous[kind] = fields;
            begin(time, kind);
            if (motion != null && kind != DATA) {
                if (kind == EVENT) out.write("player_scene".equals(type) ? 1 : 0);
                motion.write(this, fields, "player_scene".equals(type));
            } else value(fields, 0);
        }

        public void event(int time, Map<String, ?> event) {
            event(time, event, null);
        }

        public void event(int time, Map<String, ?> event, Function<Object, JsonElement> fallback) {
            Object typeObj = event.get("type");
            if (!(typeObj instanceof String type)) throw invalid();
            int kind = switch (type) {
                case "player_visual" -> "pose".equals(event.get("action")) ? POSE : EVENT;
                case "playerData" -> DATA;
                case "player_scene" -> EVENT;
                default -> throw invalid();
            };
            Map<?, ?> fields;
            if (kind == DATA) {
                Object data = event.get("data");
                if (!(data instanceof Map<?, ?> map)) throw invalid();
                fields = map;
            } else fields = event;
            if (kind != EVENT) {
                Map<?, ?> last = previousMap[kind];
                if (last != null) {
                    LinkedHashMap<String, Object> delta = null;
                    for (var entry : fields.entrySet()) {
                        Object v = entry.getValue();
                        if (v == null) continue;
                        String key = String.valueOf(entry.getKey());
                        if (!sameValue(v, last.get(key))) {
                            if (delta == null) delta = new LinkedHashMap<>();
                            delta.put(key, v);
                        }
                    }
                    for (var entry : last.entrySet()) {
                        if (entry.getValue() == null) continue;
                        String key = String.valueOf(entry.getKey());
                        if (fields.get(key) == null) {
                            if (delta == null) delta = new LinkedHashMap<>();
                            delta.put(key, JsonNull.INSTANCE);
                        }
                    }
                    if (delta == null) return;
                    previousMap[kind] = fields;
                    fields = delta;
                } else previousMap[kind] = fields;
            }
            begin(time, kind);
            if (motion != null && kind != DATA) {
                if (kind == EVENT) out.write("player_scene".equals(type) ? 1 : 0);
                motion.writeMap(this, fields, "player_scene".equals(type), fallback);
            } else valueObject(fields, 0, fallback);
        }

        public void beginScene(int time, long frameTick, String version, int extraFields) {
            if (motion == null || extraFields < 1 || extraFields > 1024) throw invalid();
            begin(time, EVENT);
            out.write(1);
            signed(frameTick - motion.tick);
            motion.tick = frameTick;
            symbol(version);
            varint(1);
            varint(extraFields);
        }

        public void writeKey(String key) { symbol(key); }

        public void writeObjectStart(int count, int depth) {
            checkValue(depth);
            out.write(OBJECT);
            varint(count);
        }

        public void writeArrayStart(int count, int depth) {
            checkValue(depth);
            out.write(ARRAY);
            varint(count);
        }

        public void writeString(String text, int depth) {
            checkValue(depth);
            out.write(STRING);
            symbol(text);
        }

        public void writeLong(long n, int depth) {
            checkValue(depth);
            out.write(INTEGER);
            signed(n);
        }

        public void writeDouble(double d, int depth) {
            checkValue(depth);
            writeDoubleRaw(d);
        }

        public void writeBoolean(boolean b, int depth) {
            checkValue(depth);
            out.write(b ? TRUE : FALSE);
        }

        public void writeAny(Object value, int depth, Function<Object, JsonElement> fallback) {
            valueObject(value, depth, fallback);
        }

        private static boolean isIntegral(Number number) {
            return number instanceof Integer || number instanceof Long || number instanceof Short || number instanceof Byte;
        }

        private static boolean sameValue(Object a, Object b) {
            if (a == b) return true;
            if (a == null || b == null) return false;
            if (a instanceof Number na && b instanceof Number nb) {
                if (isIntegral(na) && isIntegral(nb)) return na.longValue() == nb.longValue();
                return Double.compare(na.doubleValue(), nb.doubleValue()) == 0;
            }
            return a.equals(b);
        }

        private int external;

        public int size() { return out.size() + external; }

        public int rawLength() { return out.size(); }

        public void writeRawTo(OutputStream target) throws IOException {
            out.writeTo(target, 0, out.size());
        }

        public void writeRawTo(OutputStream target, int start, int count) throws IOException {
            out.writeTo(target, start, count);
        }

        private int terrainHeader(int time, String world, int length) {
            begin(time, TERRAIN);
            symbol(world);
            varint(length);
            int offset = size();
            if (length < 0 || length > MAX_BYTES - offset) throw invalid();
            return offset;
        }

        public int reference(int time, String world, int length) {
            if (motion == null || length < 8) throw invalid();
            int offset = terrainHeader(time, world, length);
            external += length;
            return offset;
        }

        public int terrain(int time, String world, byte[] chunk) {
            return terrain(time, world, chunk, chunk.length);
        }

        public int terrain(int time, String world, byte[] chunk, int length) {
            if (length < 0 || length > chunk.length) throw invalid();
            int offset = terrainHeader(time, world, length);
            out.write(chunk, 0, length);
            if (external == 0) terrain.add(new RecordingTerrain.Span(offset, length));
            return offset;
        }

        public byte[] raw() { return out.bytes(0, out.size()); }

        public byte[] finish() { return finish(true); }

        public byte[] archive(ReSyncCompression codec) {
            if (external != 0) throw invalid();
            return pack(out, terrain, out.size() < 8192 ? null : codec, null, null);
        }

        public byte[] finish(boolean packedTerrain) {
            return finish(packedTerrain, null, null);
        }

        public byte[] finish(boolean packedTerrain, Deflater deflater, byte[] scratch) {
            if (external != 0) throw invalid();
            return pack(out, packedTerrain ? terrain : List.of(), null, deflater, scratch);
        }

        public Packed finishPacked(boolean packedTerrain) {
            return finishPacked(packedTerrain, null, null);
        }

        public Packed finishPacked(boolean packedTerrain, Deflater deflater, byte[] scratch) {
            if (external != 0) throw invalid();
            return packPacked(out, packedTerrain ? terrain : List.of(), null, deflater, scratch);
        }

        private void begin(int time, int kind) {
            if (++events > MAX_EVENTS || time < tick || time >= 72_000) throw invalid();
            varint(((time - tick) << 2) | kind);
            tick = time;
        }

        private void checkValue(int depth) {
            if (++values > MAX_VALUES || depth > 48 || size() > MAX_BYTES - 16) throw invalid();
        }

        private void writeDoubleRaw(double d) {
            if (!Double.isFinite(d)) throw invalid();
            long n = (long) d;
            if (d == n) {
                out.write(INTEGER);
                signed(n);
            } else if ((float) d == d) {
                out.write(FLOAT);
                fixed(Float.floatToIntBits((float) d), 4);
            } else {
                out.write(DOUBLE);
                fixed(Double.doubleToLongBits(d), 8);
            }
        }

        private void valueObject(Object value, int depth, Function<Object, JsonElement> fallback) {
            if (value instanceof JsonElement element) {
                value(element, depth);
                return;
            }
            checkValue(depth);
            if (value == null) {
                out.write(NIL);
            } else if (value instanceof String text) {
                out.write(STRING);
                symbol(text);
            } else if (value instanceof Boolean bool) {
                out.write(bool ? TRUE : FALSE);
            } else if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
                out.write(INTEGER);
                signed(((Number) value).longValue());
            } else if (value instanceof Number number) {
                double d = number.doubleValue();
                if (!Double.isFinite(d)) throw invalid();
                if (d == number.longValue()) {
                    out.write(INTEGER);
                    signed(number.longValue());
                } else if ((float) d == d) {
                    out.write(FLOAT);
                    fixed(Float.floatToIntBits((float) d), 4);
                } else {
                    out.write(DOUBLE);
                    fixed(Double.doubleToLongBits(d), 8);
                }
            } else if (value instanceof List<?> list) {
                out.write(ARRAY);
                int n = list.size();
                varint(n);
                for (int i = 0; i < n; i++) valueObject(list.get(i), depth + 1, fallback);
            } else if (value instanceof Map<?, ?> map) {
                out.write(OBJECT);
                int count = 0;
                for (var entry : map.entrySet()) if (entry.getValue() != null) count++;
                varint(count);
                for (var entry : map.entrySet()) {
                    Object item = entry.getValue();
                    if (item == null) continue;
                    symbol(String.valueOf(entry.getKey()));
                    valueObject(item, depth + 1, fallback);
                }
            } else if (value instanceof Object[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (Object item : array) valueObject(item, depth + 1, fallback);
            } else if (value instanceof int[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (int item : array) {
                    checkValue(depth + 1);
                    out.write(INTEGER);
                    signed(item);
                }
            } else if (value instanceof long[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (long item : array) {
                    checkValue(depth + 1);
                    out.write(INTEGER);
                    signed(item);
                }
            } else if (value instanceof double[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (double item : array) {
                    checkValue(depth + 1);
                    writeDoubleRaw(item);
                }
            } else if (value instanceof float[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (float item : array) {
                    checkValue(depth + 1);
                    writeDoubleRaw(item);
                }
            } else if (value instanceof boolean[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (boolean item : array) {
                    checkValue(depth + 1);
                    out.write(item ? TRUE : FALSE);
                }
            } else if (value instanceof byte[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (byte item : array) {
                    checkValue(depth + 1);
                    out.write(INTEGER);
                    signed(item);
                }
            } else if (value instanceof short[] array) {
                out.write(ARRAY);
                varint(array.length);
                for (short item : array) {
                    checkValue(depth + 1);
                    out.write(INTEGER);
                    signed(item);
                }
            } else if (value instanceof Collection<?> items) {
                out.write(ARRAY);
                varint(items.size());
                for (Object item : items) valueObject(item, depth + 1, fallback);
            } else if (value instanceof UUID id) {
                out.write(STRING);
                symbol(id.toString());
            } else if (value instanceof Character ch) {
                out.write(STRING);
                symbol(ch.toString());
            } else if (value instanceof Enum<?> constant) {
                out.write(STRING);
                symbol(constant.name());
            } else if (fallback != null) {
                values--;
                value(fallback.apply(value), depth);
            } else throw invalid();
        }

        private void value(JsonElement element, int depth) {
            if (++values > MAX_VALUES || depth > 48 || size() > MAX_BYTES - 16) throw invalid();
            if (element.isJsonNull()) {
                out.write(NIL);
            } else if (element.isJsonArray()) {
                out.write(ARRAY);
                varint(element.getAsJsonArray().size());
                for (JsonElement child : element.getAsJsonArray()) value(child, depth + 1);
            } else if (element.isJsonObject()) {
                out.write(OBJECT);
                varint(element.getAsJsonObject().size());
                for (var entry : element.getAsJsonObject().entrySet()) {
                    symbol(entry.getKey());
                    value(entry.getValue(), depth + 1);
                }
            } else {
                JsonPrimitive p = element.getAsJsonPrimitive();
                if (p.isBoolean()) out.write(p.getAsBoolean() ? TRUE : FALSE);
                else if (p.isString()) {
                    out.write(STRING);
                    symbol(p.getAsString());
                } else {
                    Number number = p.getAsNumber();
                    double d = number.doubleValue();
                    if (!Double.isFinite(d)) throw invalid();
                    if (d == number.longValue()) {
                        out.write(INTEGER);
                        long n = number.longValue();
                        varint((n << 1) ^ (n >> 63));
                    } else if ((float) d == d) {
                        out.write(FLOAT);
                        fixed(Float.floatToIntBits((float) d), 4);
                    } else {
                        out.write(DOUBLE);
                        fixed(Double.doubleToLongBits(d), 8);
                    }
                }
            }
        }

        private void symbol(String text) {
            Integer id = symbols.get(text);
            if (id != null) {
                varint((id << 1) | 1);
                return;
            }
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            varint(data.length << 1);
            bytes(data);
            if (symbols.size() < MAX_SYMBOLS && data.length <= 256) symbols.put(text, symbols.size());
        }

        private void bytes(byte[] data) {
            if (data.length > MAX_BYTES - size()) throw invalid();
            out.write(data, 0, data.length);
        }

        private void signed(long n) { varint((n << 1) ^ (n >> 63)); }

        private void varint(long n) {
            while ((n & ~127L) != 0) {
                out.write((int) n | 128);
                n >>>= 7;
            }
            out.write((int) n);
        }

        private void fixed(long n, int size) {
            for (int i = 0; i < size; i++) out.write((int) (n >>> (i * 8)));
        }
    }

    private static final class Reader {
        private final byte[] bytes;
        private final int start, end;
        private final List<String> symbols = new ArrayList<>();
        private final JsonObject[] previous = new JsonObject[3];
        private int pos, values;

        Reader(byte[] bytes, int start, int length) {
            this.bytes = bytes;
            this.start = start;
            this.end = start + length;
            this.pos = start;
        }

        List<Frame> read() {
            if (next() != 'R' || next() != 'P') throw invalid();
            int version = next();
            if (version != VERSION && version != SPARSE) throw invalid();
            Motion motion = version == SPARSE ? new Motion() : null;
            List<Frame> events = new ArrayList<>();
            int tick = 0;
            while (pos < end) {
                int header = size(72_000 << 2);
                tick += header >>> 2;
                if (tick >= 72_000 || events.size() == MAX_EVENTS) throw invalid();
                int kind = header & 3;
                JsonObject event;
                ByteBuffer terrain = null;
                if (kind == TERRAIN) {
                    event = new JsonObject();
                    event.addProperty("type", "terrain");
                    event.addProperty("world", symbol());
                    int length = size(end - start);
                    if (length > end - pos) throw invalid();
                    terrain = ByteBuffer.wrap(bytes, pos, length).slice();
                    pos += length;
                } else {
                    JsonObject fields = motion == null || kind == DATA ? value(0).getAsJsonObject()
                        : motion.read(this, kind == EVENT && size(1) != 0);
                    if (kind != EVENT) {
                        if (previous[kind] != null) {
                            JsonObject updated = new JsonObject();
                            for (var entry : previous[kind].entrySet()) updated.add(entry.getKey(), entry.getValue());
                            for (var entry : fields.entrySet()) {
                                if (entry.getValue().isJsonNull()) updated.remove(entry.getKey());
                                else updated.add(entry.getKey(), entry.getValue());
                            }
                            fields = updated;
                        }
                        previous[kind] = fields;
                    }
                    if (kind == DATA) {
                        event = new JsonObject();
                        event.addProperty("type", "playerData");
                        event.add("data", fields);
                    } else event = fields;
                }
                events.add(new Frame(tick, event, terrain));
            }
            return List.copyOf(events);
        }

        Map<Integer, String> terrainPointers(int terrainLength) {
            if (next() != 'R' || next() != 'P') throw invalid();
            int version = next();
            if (version != VERSION && version != SPARSE) throw invalid();
            Motion motion = version == SPARSE ? new Motion() : null;
            Map<Integer, String> found = new HashMap<>();
            int tick = 0, count = 0;
            while (pos < end) {
                int header = size(72_000 << 2);
                tick += header >>> 2;
                if (tick >= 72_000 || count++ == MAX_EVENTS) throw invalid();
                int kind = header & 3;
                if (kind == TERRAIN) {
                    String world = symbol();
                    int length = size(end - start);
                    if (length > end - pos) throw invalid();
                    if (length == terrainLength) found.put(pos - start, world);
                    pos += length;
                } else if (motion == null || kind == DATA) {
                    skipObject(0);
                } else {
                    motion.skip(this, kind == EVENT && size(1) != 0);
                }
            }
            return found;
        }

        private void skipObject(int depth) {
            if (++values > MAX_VALUES || depth > 48 || next() != OBJECT) throw invalid();
            int count = size(MAX_VALUES - values);
            for (int i = 0; i < count; i++) {
                symbol();
                skipValue(depth + 1);
            }
        }

        private void skipValue(int depth) {
            if (++values > MAX_VALUES || depth > 48) throw invalid();
            switch (next()) {
                case NIL, FALSE, TRUE -> {}
                case INTEGER -> varint();
                case FLOAT -> skip(4);
                case DOUBLE -> skip(8);
                case STRING -> symbol();
                case ARRAY -> {
                    int count = size(MAX_VALUES - values);
                    for (int i = 0; i < count; i++) skipValue(depth + 1);
                }
                case OBJECT -> {
                    int count = size(MAX_VALUES - values);
                    for (int i = 0; i < count; i++) {
                        symbol();
                        skipValue(depth + 1);
                    }
                }
                default -> throw invalid();
            }
        }

        private void skip(int n) {
            if (n > end - pos) throw invalid();
            pos += n;
        }

        private JsonElement value(int depth) {
            if (++values > MAX_VALUES || depth > 48) throw invalid();
            return switch (next()) {
                case NIL -> JsonNull.INSTANCE;
                case FALSE -> new JsonPrimitive(false);
                case TRUE -> new JsonPrimitive(true);
                case INTEGER -> {
                    long n = varint();
                    yield new JsonPrimitive((n >>> 1) ^ -(n & 1));
                }
                case FLOAT -> new JsonPrimitive(Float.intBitsToFloat((int) fixed(4)));
                case DOUBLE -> new JsonPrimitive(Double.longBitsToDouble(fixed(8)));
                case STRING -> new JsonPrimitive(symbol());
                case ARRAY -> {
                    int count = size(MAX_VALUES - values);
                    JsonArray array = new JsonArray();
                    for (int i = 0; i < count; i++) array.add(value(depth + 1));
                    yield array;
                }
                case OBJECT -> {
                    int count = size(MAX_VALUES - values);
                    JsonObject object = new JsonObject();
                    for (int i = 0; i < count; i++) object.add(symbol(), value(depth + 1));
                    yield object;
                }
                default -> throw invalid();
            };
        }

        private String symbol() {
            int header = size(MAX_BYTES * 2);
            int n = header >>> 1;
            if ((header & 1) != 0) {
                if (n >= symbols.size()) throw invalid();
                return symbols.get(n);
            }
            if (n > end - pos) throw invalid();
            String text = new String(bytes, pos, n, StandardCharsets.UTF_8);
            pos += n;
            if (symbols.size() < MAX_SYMBOLS && n <= 256) symbols.add(text);
            return text;
        }

        private int next() {
            if (pos == end) throw invalid();
            return bytes[pos++] & 255;
        }

        private long fixed(int size) {
            long n = 0;
            for (int i = 0; i < size; i++) n |= (long) next() << (8 * i);
            return n;
        }

        private int size(int max) {
            long n = varint();
            if (n < 0 || n > max) throw invalid();
            return (int) n;
        }

        private long signed() { long n = varint(); return (n >>> 1) ^ -(n & 1); }

        private long varint() {
            long n = 0;
            for (int i = 0; i < 64; i += 7) {
                int b = next();
                if (i == 63 && b > 1) throw invalid();
                n |= (long) (b & 127) << i;
                if (b < 128) return n;
            }
            throw invalid();
        }
    }
}
