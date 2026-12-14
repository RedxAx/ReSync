package restudio.resync.protocol;

import restudio.rescreen.rebit.ReBit;
import restudio.rescreen.rebit.References;
import restudio.resync.contract.canonical.CanonicalDigests;
import restudio.resync.contract.canonical.CanonicalDigests.Sha256Accumulator;
import restudio.resync.contract.canonical.CanonicalUuids;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

public final class ReplayBundle {
    public static final int MAX_BYTES = 512 << 20;
    private static final int MAGIC = 0x52504c59;
    private static final int VERSION = 1;
    private static final int INDEX = 16384;
    private static final int DIGEST = 32;

    private ReplayBundle() {}

    public record Header(UUID recording, UUID player, String name, long startedAt, int durationTicks, int pages) {
        public Header {
            require(recording != null && player != null && startedAt >= 0 && durationTicks > 0 && durationTicks <= 72_000);
            require(pages == (durationTicks + PlayerRecording.PAGE_TICKS - 1) / PlayerRecording.PAGE_TICKS);
            References.check(name, 1024);
        }
    }

    public record Ref(int page, int offset, int length, int checksum) {
        public Ref { require(page >= 0 && offset >= 3 && length >= 8 && length <= PlayerRecording.MAX_BYTES - offset); }
    }

    @FunctionalInterface
    public interface Source extends AutoCloseable {
        @Override default void close() {}
        byte[] read(long offset, int length) throws IOException;
    }

    public static final class Writer {
        private final OutputStream destination;
        private final Header header;
        private final Sha256Accumulator digest = new Sha256Accumulator();
        private int pages;
        private long written;
        private boolean ended;

        public Writer(Header header, OutputStream destination) throws IOException {
            this.header = header;
            this.destination = destination;
            var out = new ReBit.Writer(INDEX);
            out.octet(VERSION);
            id(out, header.recording);
            id(out, header.player);
            text(out, header.name);
            out.number(header.startedAt);
            out.number(header.durationTicks);
            out.number(header.pages);
            append(ByteBuffer.allocate(8).putInt(MAGIC).putInt(out.size()).array());
            append(out.toByteArray());
        }

        public void page(byte[] packed, String world, List<Ref> refs) throws IOException {
            require(!ended && pages < header.pages && refs.size() <= 441);
            new PlayerRecording.Directory(ByteBuffer.wrap(packed), packed.length);
            var out = new ReBit.Writer(INDEX);
            text(out, world);
            out.number(refs.size());
            long total = 0;
            for (Ref ref : refs) {
                total += ref.length;
                require(ref.page < pages && total <= PlayerRecording.MAX_BYTES);
                out.number(ref.page);
                out.number(ref.offset);
                out.number(ref.length);
                out.signed(ref.checksum);
            }
            append(ByteBuffer.allocate(8).putInt(out.size()).putInt(packed.length).array());
            append(out.toByteArray());
            append(packed);
            pages++;
        }

        private void append(byte[] bytes) throws IOException {
            require(written + bytes.length <= MAX_BYTES - DIGEST);
            digest.update(bytes);
            destination.write(bytes);
            written += bytes.length;
        }

        public long finish() throws IOException {
            require(!ended && pages == header.pages);
            ended = true;
            destination.write(digest.finish());
            return written + DIGEST;
        }
    }

    private record Page(long offset, int size, String world, List<Ref> refs, PlayerRecording.Directory directory) {}

    public static final class Reader implements AutoCloseable {
        @Override public void close() { source.close(); }
        private final Source source;
        private final long size;
        private final Header header;
        private final List<Page> pages;

        public Reader(long size, Source source) throws IOException {
            require(size >= 8 + DIGEST && size <= MAX_BYTES);
            this.size = size;
            this.source = source;
            var digest = new Sha256Accumulator();
            ByteBuffer start = ByteBuffer.wrap(take(0, 8, digest));
            require(start.getInt() == MAGIC);
            int length = start.getInt();
            require(length > 0 && length <= INDEX);
            var in = new ReBit.Reader(take(8, length, digest), INDEX);
            require(in.next() == VERSION);
            header = new Header(id(in), id(in), text(in), in.number(), in.size(72_000), in.size(720));
            require(in.remaining() == 0);
            pages = new ArrayList<>(header.pages);
            long cursor = 8L + length;
            for (int i = 0; i < header.pages; i++) {
                ByteBuffer prefix = ByteBuffer.wrap(take(cursor, 8, digest));
                int index = prefix.getInt(), packed = prefix.getInt();
                require(index > 0 && index <= INDEX && packed >= 8 && packed <= PlayerRecording.MAX_PACKED);
                cursor += 8;
                var directory = new ReBit.Reader(take(cursor, index, digest), INDEX);
                cursor += index;
                String world = text(directory);
                int count = directory.size(441);
                List<Ref> refs = new ArrayList<>(count);
                long total = 0;
                for (int n = 0; n < count; n++) {
                    int page = directory.size(i - 1), offset = directory.size(PlayerRecording.MAX_BYTES), bytes = directory.size(PlayerRecording.MAX_BYTES);
                    long checksum = directory.signed();
                    total += bytes;
                    require(total <= PlayerRecording.MAX_BYTES && (int) checksum == checksum && offset <= pages.get(page).directory.size() - bytes);
                    refs.add(new Ref(page, offset, bytes, (int) checksum));
                }
                require(directory.remaining() == 0);
                int first = Math.min(Retrace.MAX_PART, packed);
                var blocks = new PlayerRecording.Directory(ByteBuffer.wrap(take(cursor, first, digest)), packed);
                for (int pos = first; pos < packed; pos += Retrace.MAX_PART) take(cursor + pos, Math.min(packed - pos, Retrace.MAX_PART), digest);
                pages.add(new Page(cursor, packed, world, List.copyOf(refs), blocks));
                cursor += packed;
            }
            require(cursor == size - DIGEST && CanonicalDigests.equal(digest.finish(), read(cursor, DIGEST)));
        }

        private record Cell(String world, long coordinates) {}

        public void validate() throws IOException {
            Map<Cell, Ref> prior = new HashMap<>();
            for (int i = 0; i < pages.size(); i++) {
                Page current = pages.get(i);
                var remaining = new HashSet<>(current.refs);
                require(remaining.size() == current.refs.size());
                prior.entrySet().removeIf(entry -> !entry.getKey().world.equals(current.world) || !remaining.remove(entry.getValue()));
                require(remaining.isEmpty());
                int start = i * PlayerRecording.PAGE_TICKS;
                int end = Math.min(header.durationTicks, start + PlayerRecording.PAGE_TICKS);
                boolean data = false, pose = false, scene = false;
                String dimension = current.world;
                for (PlayerRecording.Frame frame : PlayerRecording.decodePage(page(i))) {
                    require(frame.tick() >= start && frame.tick() < end);
                    var event = frame.event();
                    boolean checkpoint = frame.tick() == start;
                    switch (event.get("type").getAsString()) {
                        case "terrain" -> {
                            ByteBuffer bytes = frame.terrain();
                            require(bytes != null && bytes.remaining() >= 10);
                            String world = event.get("world").getAsString();
                            require(!world.isBlank() && world.equals(dimension));
                            if (bytes.remaining() == 10 && bytes.getShort(bytes.position() + 8) == 0) {
                                prior.remove(new Cell(world, bytes.getLong(bytes.position())));
                                continue;
                            }
                            SurfaceDecoder.validate(bytes);
                            int offset = bytes.arrayOffset() + bytes.position();
                            var crc = new CRC32();
                            crc.update(bytes.array(), offset, bytes.remaining());
                            prior.put(new Cell(world, bytes.getLong(bytes.position())), new Ref(i, offset, bytes.remaining(), (int) crc.getValue()));
                        }
                        case "playerData" -> {
                            require(event.get("data").isJsonObject());
                            data |= checkpoint;
                        }
                        case "player_visual" -> {
                            require(header.player.toString().equals(event.get("playerId").getAsString()));
                            pose |= checkpoint && "pose".equals(event.get("action").getAsString());
                        }
                        case "player_scene" -> {
                            if (event.has("e")) {
                                require(event.get("e").getAsLong() >= 0 && event.getAsJsonArray("p").size() >= 3);
                                String world = event.get("w").getAsString();
                                require(!world.isBlank() && (!checkpoint || world.equals(current.world)));
                                if (!world.equals(dimension) || event.has("resetTerrain") && event.get("resetTerrain").getAsBoolean()) prior.clear();
                                dimension = world;
                                scene |= checkpoint;
                            }
                            require(scene);
                        }
                        default -> throw new IllegalArgumentException("Invalid Replay Event");
                    }
                }
                require(data && pose && scene);
            }
        }

        public Header header() { return header; }
        public long size() { return size; }
        public long offset(int index) { return pages.get(index).offset; }
        public String world(int index) { return pages.get(index).world; }
        public List<Ref> refs(int index) { return pages.get(index).refs; }

        public byte[] page(int index) throws IOException {
            Page page = pages.get(index);
            return read(page.offset, page.size);
        }

        public byte[] part(int index) throws IOException {
            long start = (long) index * Retrace.MAX_PART;
            require(start >= 0 && start < size);
            return read(start, (int) Math.min(size - start, Retrace.MAX_PART));
        }

        public byte[] baseline(int index) throws IOException {
            Page current = pages.get(index);
            var writer = new PlayerRecording.Writer();
            Map<Integer, List<Ref>> groups = new LinkedHashMap<>();
            for (Ref ref : current.refs) groups.computeIfAbsent(ref.page, ignored -> new ArrayList<>()).add(ref);
            List<Ref> sorted = new ArrayList<>(current.refs.size());
            for (List<Ref> group : groups.values()) {
                group.sort(Comparator.comparingInt(Ref::offset));
                sorted.addAll(group);
            }
            int previousPage = -1, previousBlock = -1;
            byte[] data = null;
            for (Ref ref : sorted) {
                Page page = pages.get(ref.page);
                PlayerRecording.Directory directory = page.directory;
                byte[] chunk = new byte[ref.length];
                int copied = 0;
                while (copied < chunk.length) {
                    int position = ref.offset + copied, block = position / directory.blockSize();
                    if (ref.page != previousPage || block != previousBlock) {
                        int start = directory.offset(block);
                        data = directory.expand(block, read(page.offset + start, directory.offset(block + 1) - start));
                        previousPage = ref.page;
                        previousBlock = block;
                    }
                    int offset = position % directory.blockSize();
                    int count = Math.min(chunk.length - copied, data.length - offset);
                    require(count > 0);
                    System.arraycopy(data, offset, chunk, copied, count);
                    copied += count;
                }
                var checksum = new CRC32();
                checksum.update(chunk);
                require((int) checksum.getValue() == ref.checksum);
                writer.terrain(index * PlayerRecording.PAGE_TICKS, current.world, chunk);
            }
            return writer.finish();
        }

        private byte[] take(long start, int count, Sha256Accumulator digest) throws IOException {
            require(start + count <= size - DIGEST);
            byte[] bytes = read(start, count);
            digest.update(bytes);
            return bytes;
        }

        private byte[] read(long start, int count) throws IOException {
            require(start >= 0 && count >= 0 && start <= size - count);
            byte[] bytes = source.read(start, count);
            require(bytes != null && bytes.length == count);
            return bytes;
        }
    }

    private static void id(ReBit.Writer out, UUID id) {
        var bits = CanonicalUuids.bits(id);
        out.fixed64(bits.most());
        out.fixed64(bits.least());
    }

    private static UUID id(ReBit.Reader in) { return CanonicalUuids.fromBits(in.fixed64(), in.fixed64()); }

    private static void text(ReBit.Writer out, String value) {
        References.check(value, 1024);
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.number(bytes.length);
        out.bytes(bytes);
    }

    private static String text(ReBit.Reader in) {
        byte[] bytes = in.bytes(in.size(1024));
        String value = new String(bytes, StandardCharsets.UTF_8);
        require(!value.isEmpty() && Arrays.equals(value.getBytes(StandardCharsets.UTF_8), bytes));
        return value;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Replay Bundle");
    }
}
