package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.modules.RetraceStore.Content;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.zip.CRC32C;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

final class RetraceBlocks {
    static final int MAGIC = 0x52545243;
    static final int VERSION = 1;
    static final int HEADER = 44;
    static final int MAX_ROWS = 256;
    private static final int PAGE_BYTES = 128 << 10;
    private static final ThreadLocal<ReBit.Writer> SCRATCH = ThreadLocal.withInitial(() -> new ReBit.Writer(PAGE_BYTES));
    static final int MAX_RAW = 4 << 20;
    static final int MAX_FRAME = MAX_RAW + (64 << 10);
    static final int MAX_DIMENSION = 1024;
    private static final ThreadLocal<byte[]> RAW = ThreadLocal.withInitial(() -> new byte[PAGE_BYTES]);
    private static final ThreadLocal<Deflater> DEFLATER = ThreadLocal.withInitial(() -> new Deflater(Deflater.BEST_SPEED));
    private static final ThreadLocal<byte[]> PACKED = ThreadLocal.withInitial(() -> new byte[PAGE_BYTES + 8192]);
    private static final class Hasher {
        final MessageDigest digest;
        final byte[] out = new byte[32];

        Hasher() {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final ThreadLocal<Hasher> HASH = ThreadLocal.withInitial(Hasher::new);
    private static final ThreadLocal<CRC32C> CHECKSUM = ThreadLocal.withInitial(CRC32C::new);

    private static long bigEndianLong(byte[] b, int o) {
        return ((long) b[o] & 0xff) << 56
            | ((long) b[o + 1] & 0xff) << 48
            | ((long) b[o + 2] & 0xff) << 40
            | ((long) b[o + 3] & 0xff) << 32
            | ((long) b[o + 4] & 0xff) << 24
            | ((long) b[o + 5] & 0xff) << 16
            | ((long) b[o + 6] & 0xff) << 8
            | ((long) b[o + 7] & 0xff);
    }

    record Digest(long a, long b, long c, long d) implements Comparable<Digest> {
        static Digest of(byte[] bytes) {
            return of(bytes, 0, bytes.length);
        }

        static Digest of(byte[] bytes, int offset, int length) {
            Hasher hasher = HASH.get();
            hasher.digest.update(bytes, offset, length);
            try {
                hasher.digest.digest(hasher.out, 0, 32);
            } catch (DigestException e) {
                throw new IllegalStateException(e);
            }
            byte[] h = hasher.out;
            return new Digest(bigEndianLong(h, 0), bigEndianLong(h, 8), bigEndianLong(h, 16), bigEndianLong(h, 24));
        }

        static Digest read(ReBit.Reader in) {
            return new Digest(in.fixed64(), in.fixed64(), in.fixed64(), in.fixed64());
        }

        void write(ReBit.Writer out) {
            out.fixed64(a);
            out.fixed64(b);
            out.fixed64(c);
            out.fixed64(d);
        }

        @Override public int compareTo(Digest other) {
            int order = Long.compareUnsigned(a, other.a);
            if (order == 0) order = Long.compareUnsigned(b, other.b);
            if (order == 0) order = Long.compareUnsigned(c, other.c);
            if (order == 0) order = Long.compareUnsigned(d, other.d);
            return order;
        }
    }

    record Block(int offset, int length, long first, long last, Digest digest) {
        Block {
            require(offset >= 0 && length > HEADER && length <= MAX_FRAME && first > 0 && last >= first && last - first < MAX_ROWS);
        }

        int count() { return (int) (last - first + 1); }
    }

    record Dependency(long sequence, Digest digest) {}
    record Verified(Block block, long sequence, int length, Digest digest, Dependency base) {
        boolean matches(Block frame, long row, int size) {
            return sequence == row && length == size && block.equals(frame);
        }
    }
    private record Column(long world, String dimension, int x, int z) {
        Column(Edit edit) {
            this(edit.action() == -4 ? ByteBuffer.wrap(edit.data()).getLong() : edit.world(), edit.dimension(), edit.x(), edit.z());
        }
    }

    static final class Anchors {
        private final LinkedHashMap<Column, Dependency> columns = new LinkedHashMap<>(128, 0.75f, true);

        private boolean terrain(Edit edit) {
            return edit.data().length >= 8192 && (edit.action() == -2 || edit.action() == -4 && edit.dimension().equals("\0replay"));
        }

        private void remember(Edit edit) {
            if (!terrain(edit)) return;
            columns.put(new Column(edit), new Dependency(edit.seq(), edit.digest()));
            if (columns.size() > 2048) columns.pollFirstEntry();
        }

        private Dependency previous(Edit edit) {
            return terrain(edit) ? columns.get(new Column(edit)) : null;
        }
    }

    record Batch(Block block, List<Edit> rows, RetraceIndex.Page index, Map<Digest, Dependency> references) {
        Batch(Block block, List<Edit> rows, Map<Digest, Dependency> references) {
            this(block, List.copyOf(rows), new RetraceIndex.Page(rows), Map.copyOf(references));
        }
    }

    record Decoded(Block block, List<Edit> rows, Map<Digest, Dependency> references) {
        Batch indexed() { return new Batch(block, rows, references); }
    }

    record Encoded(Batch batch, byte[] bytes) {}

    interface Resolver {
        RetraceStore.Content resolve(long sequence, Digest digest) throws IOException;
    }

    static List<Encoded> encode(List<Edit> rows, int offset, boolean dense, Map<Digest, Long> origins,
                                Anchors anchors, Resolver resolver, Runnable cooperate) throws IOException {
        List<Encoded> frames = new ArrayList<>();
        Resolver available = (sequence, digest) -> {
            if (sequence < rows.getFirst().seq()) return resolver.resolve(sequence, digest);
            int low = 0, high = rows.size();
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (rows.get(mid).seq() < sequence) low = mid + 1;
                else high = mid;
            }
            if (low >= rows.size()) return null;
            Edit row = rows.get(low);
            return row.seq() == sequence && digest.equals(row.digest()) ? row.content() : null;
        };
        for (int i = 0; i < rows.size();) {
            if (cooperate != null) cooperate.run();
            int start = i;
            int size = 0;
            do {
                Edit edit = rows.get(i);
                if (i > start && (edit.seq() != rows.get(i - 1).seq() + 1 || size + edit.weight() > PAGE_BYTES)) break;
                size += edit.weight();
                i++;
            } while (i < rows.size() && i - start < MAX_ROWS);
            List<Edit> page = rows.subList(start, i);
            var references = new HashMap<Digest, Dependency>();
            var writer = records(page, origins, references, size, anchors, available);
            int rawSize = writer.size();
            byte[] raw;
            if (dense || rawSize > PAGE_BYTES) raw = writer.toByteArray();
            else {
                raw = RAW.get();
                writer.copyTo(raw, 0);
            }
            for (Edit edit : page) if (edit.data().length >= 8192 && origins.getOrDefault(edit.digest(), 0L) == edit.seq()) anchors.remember(edit);
            byte[] compressed = dense ? RecordingArchive.HISTORY.compress(raw) : raw.length <= PAGE_BYTES ? PACKED.get() : new byte[raw.length + 32768];
            int length = dense ? compressed.length : deflate(raw, rawSize, compressed);
            ByteBuffer out = ByteBuffer.allocate(HEADER + length);
            long first = page.getFirst().seq();
            long last = page.getLast().seq();
            out.putInt(MAGIC).putShort((short) VERSION).put((byte) 1).put((byte) (dense ? 2 : 1));
            out.putInt(rawSize).putInt(length).putLong(first).putLong(last).putInt(crc(raw, 0, rawSize)).putInt(crc(compressed, 0, length));
            out.putInt(crc(out.array(), 0, HEADER - 4)).put(compressed, 0, length);
            Block block = new Block(offset, out.capacity(), first, last, Digest.of(out.array()));
            frames.add(new Encoded(new Batch(block, page, references), out.array()));
            offset += block.length();
        }
        return frames;
    }

    private static ReBit.Writer records(List<Edit> rows, Map<Digest, Long> origins, Map<Digest, Dependency> references,
                                  int weight, Anchors anchors, Resolver resolver) throws IOException {
        var out = weight <= PAGE_BYTES ? SCRATCH.get() : new ReBit.Writer(MAX_RAW);
        out.reset();
        var dictionary = new HashMap<Digest, Integer>();
        long time = 0;
        int slot = 0;
        for (Edit edit : rows) {
            out.signed(edit.time() - time);
            time = edit.time();
            out.signed(edit.world());
            string(out, edit.dimension());
            out.signed(edit.x());
            out.signed(edit.y());
            out.signed(edit.z());
            out.signed(edit.actor());
            out.signed(edit.action());
            out.signed(edit.cause());
            out.signed(edit.transfer());
            Integer ref = dictionary.putIfAbsent(edit.digest(), slot++);
            if (ref != null) {
                require(Arrays.equals(rows.get(ref).data(), edit.data()));
                out.number(ref + 1);
            } else if (origins.containsKey(edit.digest())) {
                out.number(MAX_ROWS);
                out.number(origins.get(edit.digest()));
                references.put(edit.digest(), new Dependency(origins.get(edit.digest()), edit.digest()));
                edit.digest().write(out);
            } else {
                Dependency base = anchors.previous(edit);
                if (base != null && base.sequence() < rows.getFirst().seq()) {
                    var previous = resolver.resolve(base.sequence(), base.digest());
                    if (previous != null && !base.digest().equals(edit.digest()) && RetraceRuns.write(out, base, previous, edit)) {
                        references.put(edit.digest(), base);
                        continue;
                    }
                }
                if (shareable(edit)) origins.put(edit.digest(), edit.seq());
                out.number(0);
                out.number(edit.data().length);
                out.bytes(edit.data());
            }
        }
        return out;
    }

    static boolean shareable(Edit edit) {
        return edit.data().length > 64;
    }

    static int frameLength(byte[] bytes, int offset) {
        if (offset > bytes.length - HEADER) return -1;
        ByteBuffer in = ByteBuffer.wrap(bytes, offset, HEADER);
        if (in.getInt() != MAGIC || in.getShort() != VERSION || in.get() != 1) return -1;
        int length = in.getInt(offset + 12);
        if (length <= 0 || length > MAX_FRAME - HEADER || length > bytes.length - offset - HEADER) return -1;
        if (in.getInt(offset + HEADER - 4) != crc(bytes, offset, HEADER - 4)) return -1;
        return HEADER + length;
    }

    private static int deflate(byte[] raw, int rawSize, byte[] output) {
        var codec = DEFLATER.get();
        try {
            codec.setInput(raw, 0, rawSize);
            codec.finish();
            int size = 0;
            while (!codec.finished()) {
                int count = codec.deflate(output, size, output.length - size);
                require(count > 0);
                size += count;
            }
            return size;
        } finally {
            codec.reset();
        }
    }

    private static final ThreadLocal<Input[]> INPUTS = ThreadLocal.withInitial(() -> new Input[]{new Input(), new Input()});

    static Input input() {
        for (Input input : INPUTS.get()) {
            if (input.busy) continue;
            input.busy = true;
            return input;
        }
        throw new IllegalStateException("Nested Retrace Dependency");
    }

    static final class Input implements AutoCloseable {
        private boolean busy;
        private byte[] packed;
        private byte[] raw;
        private Inflater inflater;

        private Input() {}

        @Override public void close() { busy = false; }

        byte[] read(FileChannel file, Block block, RetraceStore.Meter meter) throws IOException {
            int length = block.length();
            if (length > PAGE_BYTES + 8192) return RetraceBlocks.read(file, block.offset(), length, meter);
            if (packed == null) packed = new byte[PAGE_BYTES + 8192];
            fill(file, block.offset(), ByteBuffer.wrap(packed, 0, length), meter);
            return packed;
        }

        private void inflate(byte[] frame, int length, byte[] target, int size) {
            if (inflater == null) inflater = new Inflater();
            try {
                inflater.setInput(frame, HEADER, length - HEADER);
                int offset = 0;
                while (offset < size) {
                    int count = inflater.inflate(target, offset, size - offset);
                    require(count > 0);
                    offset += count;
                }
                if (!inflater.finished()) require(inflater.inflate(new byte[1]) == 0);
                require(inflater.finished() && inflater.getRemaining() == 0);
            } catch (DataFormatException malformed) {
                throw new IllegalArgumentException("Invalid Retrace Compression", malformed);
            } finally {
                inflater.reset();
            }
        }

        private ReBit.Reader payload(byte[] frame, Block expected) {
            int length = expected.length();
            require(frameLength(frame, 0) == length);
            ByteBuffer header = ByteBuffer.wrap(frame, 0, length);
            int codec = header.get(7);
            int size = header.getInt(8);
            require(size > 0 && size <= MAX_RAW && (codec == 1 || codec == 2));
            require(header.getLong(16) == expected.first() && header.getLong(24) == expected.last());
            require(expected.digest().equals(Digest.of(frame, 0, length)));
            require(crc(frame, HEADER, length - HEADER) == header.getInt(36));
            if (size <= PAGE_BYTES && raw == null) raw = new byte[PAGE_BYTES];
            byte[] target = size <= PAGE_BYTES ? raw : new byte[size];
            if (codec == 1) inflate(frame, length, target, size);
            else RecordingArchive.block(frame, HEADER, length - HEADER, size, target);
            require(crc(target, 0, size) == header.getInt(32));
            return new ReBit.Reader(target, MAX_RAW, size);
        }

        Edit[] origins(byte[] frame, Block block, Verified proof) throws IOException {
            return rows(payload(frame, block), block, null, null, proof);
        }

        Decoded decode(byte[] frame, Block block, Resolver resolver, Verified proof) throws IOException {
            var references = new HashMap<Digest, Dependency>();
            Edit[] rows = rows(payload(frame, block), block, resolver, references, proof);
            return new Decoded(block, List.of(rows), Map.copyOf(references));
        }
    }

    static Decoded decode(byte[] frame, Block block, Resolver resolver) throws IOException {
        require(frame.length == block.length());
        try (Input input = input()) {
            return input.decode(frame, block, resolver, null);
        }
    }

    private static Edit[] rows(ReBit.Reader in, Block block, Resolver resolver, Map<Digest, Dependency> references, Verified proof) throws IOException {
        Edit[] rows = new Edit[block.count()];
        long time = 0;
        int expanded = 0;
        for (int i = 0; i < block.count(); i++) {
            time += in.signed();
            long world = in.signed();
            String dimension = string(in);
            int x = integer(in), y = integer(in), z = integer(in);
            long actor = in.signed();
            int action = integer(in), cause = integer(in);
            long transfer = in.signed();
            int ref = in.size(RetraceRuns.MODE);
            RetraceStore.Content data;
            if (ref >= MAX_ROWS) {
                long sequence = in.number();
                require(sequence > 0 && sequence < block.first());
                Digest digest = Digest.read(in);
                if (ref == RetraceRuns.MODE) {
                    Digest target = Digest.read(in);
                    require((action == -2 || action == -4 && dimension.equals("\0replay")) && !target.equals(digest));
                    int size = in.size(MAX_RAW - 2048);
                    expanded += size;
                    require(expanded <= MAX_RAW);
                    boolean verified = proof != null && proof.matches(block, block.first() + i, size) && proof.digest().equals(target)
                        && proof.base() != null && proof.base().sequence() == sequence && proof.base().digest().equals(digest);
                    data = RetraceRuns.read(in, resolver == null ? null : resolver.resolve(sequence, digest), size, verified ? target : null);
                    if (resolver == null) continue;
                    require(data != null && target.equals(data.digest()));
                    references.put(target, new Dependency(sequence, digest));
                } else if (ref == MAX_ROWS + 1) {
                    Digest target = Digest.read(in);
                    int prefix = in.size(MAX_RAW - 2048);
                    require(action == -2 && prefix >= 8192 && !target.equals(digest));
                    byte[] suffix = in.bytes(in.size(MAX_RAW - 2048 - prefix));
                    if (resolver == null) continue;
                    var base = resolver.resolve(sequence, digest);
                    require(prefix <= base.length());
                    expanded += prefix + suffix.length;
                    require(expanded <= MAX_RAW);
                    data = base.extend(prefix, suffix);
                    require(target.equals(data.digest()));
                    references.put(target, new Dependency(sequence, digest));
                } else {
                    if (resolver == null) continue;
                    references.put(digest, new Dependency(sequence, digest));
                    data = resolver.resolve(sequence, digest);
                }
            } else {
                require(ref <= i);
                if (ref != 0 && resolver == null) continue;
                if (ref == 0) {
                    int size = in.size(MAX_RAW - 2048);
                    boolean verified = proof != null && proof.base() == null && proof.matches(block, block.first() + i, size);
                    data = Content.decoded(in.bytes(size), verified ? proof.digest() : null);
                } else data = rows[ref - 1].content();
            }
            rows[i] = new Edit(block.first() + i, time, world, dimension, x, y, z, actor, action, cause, transfer, data);
        }
        require(in.remaining() == 0);
        return rows;
    }

    static void string(ReBit.Writer out, String text) {
        int len = text.length();
        boolean ascii = true;
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) >= 128) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            require(len <= MAX_DIMENSION);
            out.number(len);
            for (int i = 0; i < len; i++) out.octet(text.charAt(i));
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        require(bytes.length <= MAX_DIMENSION);
        out.number(bytes.length);
        out.bytes(bytes);
    }

    static String string(ReBit.Reader in) {
        int len = in.size(MAX_DIMENSION);
        byte[] bytes = in.bytes(len);
        boolean ascii = true;
        for (int i = 0; i < len; i++) {
            if (bytes[i] < 0) {
                ascii = false;
                break;
            }
        }
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (!ascii) require(Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8)));
        return switch (value) {
            case "\0replay" -> "\0replay";
            case "\0terrain" -> "\0terrain";
            case "\0world" -> "\0world";
            case "world" -> "world";
            case "world_nether" -> "world_nether";
            case "world_the_end" -> "world_the_end";
            default -> value;
        };
    }

    static int integer(ReBit.Reader in) { return Math.toIntExact(in.signed()); }

    static int crc(byte[] data) { return crc(data, 0, data.length); }

    static int crc(byte[] data, int offset, int length) {
        CRC32C crc = CHECKSUM.get();
        crc.reset();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    static byte[] read(FileChannel channel, long offset, int length, RetraceStore.Meter meter) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        fill(channel, offset, bytes, meter);
        return bytes.array();
    }

    private static void fill(FileChannel channel, long offset, ByteBuffer bytes, RetraceStore.Meter meter) throws IOException {
        while (bytes.hasRemaining()) {
            int count = channel.read(bytes, offset + bytes.position());
            if (count <= 0) throw new EOFException("Incomplete Retrace File");
            if (meter != null) meter.bytes += count;
        }
    }

    static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Retrace Record Or Limit");
    }
}
