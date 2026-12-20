package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceBlocks.Block;
import restudio.resync.modules.RetraceIndex.Summary;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static restudio.resync.modules.RetraceBlocks.*;

record RetraceManifest(long generation, long tail, long next, long sealed, long threshold,
                       List<Pin> pins, List<Range> gaps, List<Pack> packs, long coldThrough, Chain chain) {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_DELTAS = 4 << 20;
    private static final int CHECKPOINT = 3;
    private static final int DELTA = 5;

    record Chain(long first, long bytes, int deltas, int owners) {}
    record Saved(RetraceManifest manifest, byte[] bytes, Digest identity) {}
    private record Parent(Digest digest, int packs, int owners, int prefix, int suffix) {}
    private record Layer(Parent parent, long tail, long next, long sealed, long threshold, long coldThrough,
                         List<Pin> pins, List<Range> gaps, List<Pack> packs, int bytes) {}

    RetraceManifest(long generation, long tail, long next, long sealed, long threshold, List<Pin> pins, List<Range> gaps,
                    List<Pack> packs, long coldThrough) {
        this(generation, tail, next, sealed, threshold, pins, gaps, packs, coldThrough, null);
    }

    private static final int LIMIT = 64 << 20;
    private static final int HEADER = 16;
    private static final ThreadLocal<ReBit.Writer> ROOT = ThreadLocal.withInitial(() -> new ReBit.Writer(LIMIT));
    private static final ThreadLocal<ReBit.Writer> CORE = ThreadLocal.withInitial(() -> new ReBit.Writer(LIMIT));
    private static final ThreadLocal<ReBit.Writer> HINTS = ThreadLocal.withInitial(() -> new ReBit.Writer(LIMIT));

    RetraceManifest(long generation, long tail, long next, long sealed, long threshold, List<Pin> pins, List<Range> gaps, List<Pack> packs) {
        this(generation, tail, next, sealed, threshold, pins, gaps, packs, 0);
    }

    RetraceManifest {
        require(coldThrough >= 0 && coldThrough <= sealed);
        require(generation > 0 && tail > 0 && next > tail && sealed >= 0 && threshold >= 0);
        pins = List.copyOf(pins);
        gaps = union(gaps);
        require(pins.size() <= 1_000_000 && gaps.size() <= 1_000_000 && packs.size() <= 1_000_000);
        packs = List.copyOf(packs);
    }

    enum Kind { EXTERNAL, RECORDING, TERRAIN, GAMEPLAY, REPAIR;
        boolean recording() { return this == RECORDING || this == TERRAIN || this == GAMEPLAY; }
    }
    record Pin(UUID owner, Range range, Kind kind) {
        Pin(UUID owner, Range range) { this(owner, range, Kind.EXTERNAL); }
    }

    static List<Range> union(List<Range> ranges) {
        if (ranges.size() < 2) return List.copyOf(ranges);
        var sorted = new ArrayList<>(ranges);
        sorted.sort((a, b) -> Long.compare(a.first(), b.first()));
        var merged = new ArrayList<Range>(sorted.size());
        for (Range range : sorted) {
            if (merged.isEmpty() || range.first() - 1 > merged.getLast().last()) merged.add(range);
            else if (range.last() > merged.getLast().last()) merged.add(new Range(merged.removeLast().first(), range.last()));
        }
        return List.copyOf(merged);
    }

    record Range(long first, long last) {
        Range { require(first >= 0 && last >= first); }
        boolean overlaps(long start, long end) { return first <= end && last >= start; }
    }

    record Pack(long id, int indexLength, Digest indexDigest, List<Block> blocks, Summary summary) {
        Pack {
            require(id > 0 && indexLength > RetraceIndex.HEADER_SIZE && indexLength <= RetraceIndex.LIMIT && !blocks.isEmpty());
            blocks = List.copyOf(blocks);
        }

        long first() { return blocks.getFirst().first(); }
        long last() { return blocks.getLast().last(); }
        int count() { return blocks.stream().mapToInt(Block::count).sum(); }
        Pack summarized(Summary value) { return new Pack(id, indexLength, indexDigest, blocks, value); }
        String file() { return id + ".pack"; }
        String index() { return id + ".idx"; }
    }

    record RecordingPins(UUID owner, Range page, List<Range> gameplay, List<Range> terrain) {
        byte[] append(byte[] prefix) {
            var out = new ReBit.Writer(LIMIT);
            out.bytes(prefix);
            out.fixed64(owner.getMostSignificantBits());
            out.fixed64(owner.getLeastSignificantBits());
            out.number(page.first());
            out.number(page.last());
            writeRanges(out, gameplay);
            writeRanges(out, terrain);
            return out.toByteArray();
        }

        void collect(List<Pin> pins) {
            pins.add(new Pin(owner, page, Kind.RECORDING));
            for (Range range : gameplay) pins.add(new Pin(owner, range, Kind.GAMEPLAY));
            for (Range range : terrain) pins.add(new Pin(owner, range, Kind.TERRAIN));
        }

        static RecordingPins read(ReBit.Reader in) {
            UUID owner = new UUID(in.fixed64(), in.fixed64());
            Range page = new Range(in.number(), in.number());
            return new RecordingPins(owner, page, ranges(in), ranges(in));
        }
    }

    RetraceManifest recording(RecordingPins recording) {
        var nextPins = new ArrayList<>(pins);
        recording.collect(nextPins);
        return new RetraceManifest(generation, tail, next, sealed, threshold, nextPins, gaps, packs, coldThrough, chain);
    }

    record Root(long generation, long sequence, int length, Digest manifest, List<Block> blocks, byte[] additions) {
        private static final int LIMIT = 1 << 20;
        static final int MAX_ADDITIONS = 8192;
        Root {
            require(generation > 0 && sequence >= 0 && length >= 0 && length <= RetraceStore.MAX_TAIL);
            require(additions.length <= MAX_ADDITIONS);
            blocks = List.copyOf(blocks);
            int offset = 0;
            long previous = 0;
            for (Block block : blocks) {
                require(block.offset() == offset && (offset == 0 || block.first() == previous + 1));
                offset = Math.addExact(offset, block.length());
                previous = block.last();
            }
            require(offset == length && (offset == 0 || previous == sequence));
        }

        byte[] encode() {
            var out = ROOT.get();
            out.reset();
            out.number(generation);
            out.number(sequence);
            out.number(length);
            manifest.write(out);
            writeBlocks(out, blocks);
            if (additions.length > 0) {
                out.number(1);
                out.bytes(additions);
            }
            return envelope(4, out, null, 0);
        }

        static Root load(Path path) throws IOException {
            byte[] data = fileBytes(path, 2 * (LIMIT + HEADER));
            for (int offset : new int[]{0, data.length / 2}) {
                try {
                    byte[] copy = primary(data, offset, 4);
                    var in = new ReBit.Reader(copy, LIMIT);
                    long generation = in.number(), sequence = in.number();
                    int length = in.size(RetraceStore.MAX_TAIL);
                    Digest manifest = Digest.read(in);
                    List<Block> blocks = readBlocks(in);
                    if (in.remaining() != 0) require(in.number() == 1 && in.remaining() != 0);
                    return new Root(generation, sequence, length, manifest, blocks, in.bytes(in.remaining()));
                } catch (IllegalArgumentException | ArithmeticException ignored) {
                }
            }
            throw new IOException("Damaged Retrace Root");
        }
    }

    private static byte[] envelope(int kind, ReBit.Writer core, ReBit.Writer hints, int digestOffset) {
        int end = HEADER + core.size();
        int length = hints == null ? end : end + hints.size() + 4;
        require(length <= LIMIT + (hints == null ? HEADER : 0));
        byte[] bytes = new byte[2 * length];
        core.copyTo(bytes, HEADER);
        var out = ByteBuffer.wrap(bytes);
        if (hints != null) {
            hints.copyTo(bytes, end);
            Digest digest = Digest.of(bytes, end, hints.size());
            out.position(HEADER + digestOffset).order(ByteOrder.LITTLE_ENDIAN);
            out.putLong(digest.a()).putLong(digest.b()).putLong(digest.c()).putLong(digest.d());
            out.order(ByteOrder.BIG_ENDIAN).putInt(length - 4, crc(bytes, end, hints.size()));
            out.position(0);
        }
        out.putInt(MAGIC).putShort((short) VERSION).putShort((short) kind).putInt(core.size()).putInt(crc(bytes, HEADER, core.size()));
        System.arraycopy(bytes, 0, bytes, length, length);
        return bytes;
    }

    private static int checkedLength(byte[] data, int offset, int kind) {
        require(data.length - offset >= HEADER);
        var prefix = ByteBuffer.wrap(data, offset, HEADER);
        require(prefix.getInt() == MAGIC && prefix.getShort() == VERSION && prefix.getShort() == kind);
        int length = prefix.getInt();
        require(length > 0 && length <= data.length - offset - HEADER && prefix.getInt() == crc(data, offset + HEADER, length));
        return length;
    }

    private static byte[] primary(byte[] data, int offset, int kind) {
        int length = checkedLength(data, offset, kind);
        return Arrays.copyOfRange(data, offset + HEADER, offset + HEADER + length);
    }

    private static void writeBlocks(ReBit.Writer out, List<Block> blocks) {
        require(blocks.size() <= RetraceStore.MAX_EDITS);
        out.number(blocks.size());
        for (Block block : blocks) {
            out.number(block.offset());
            out.number(block.length());
            out.number(block.first());
            out.number(block.last());
            block.digest().write(out);
        }
    }

    private static List<Block> readBlocks(ReBit.Reader in) {
        int count = in.size(Math.min(RetraceStore.MAX_EDITS, in.remaining() / 36));
        List<Block> blocks = new ArrayList<>(count);
        int offset = 0;
        for (int i = 0; i < count; i++) {
            Block block = new Block(in.size(RetraceStore.MAX_TAIL), in.size(MAX_FRAME), in.number(), in.number(), Digest.read(in));
            require(block.offset() == offset);
            offset += block.length();
            require(offset <= RetraceStore.MAX_TAIL);
            blocks.add(block);
        }
        return blocks;
    }

    static byte[] fileBytes(Path path, int limit) throws IOException {
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long length = file.size();
            require(length <= limit);
            return read(file, 0, (int) length, null);
        }
    }

    String file() { return generation + ".manifest"; }
    void files(Collection<String> names) {
        for (long id = chain.first(); id < generation; id++) names.add(id + ".manifest");
        names.add(file());
    }

    String tailFile() { return tail + ".tail"; }

    long memory() {
        long bytes = 160L + pins.size() * 88L + gaps.size() * 40L;
        for (Pack pack : packs) bytes += 80L + 112L * pack.blocks().size() + (pack.summary() == null ? 0 : pack.summary().memory());
        return bytes;
    }

    private static void writeRanges(ReBit.Writer out, List<Range> ranges) {
        out.number(ranges.size());
        for (Range range : ranges) {
            out.number(range.first());
            out.number(range.last());
        }
    }

    private static List<Range> ranges(ReBit.Reader in) {
        int count = in.size(Math.min(1_000_000, in.remaining() / 2));
        List<Range> ranges = new ArrayList<>(count);
        for (int i = 0; i < count; i++) ranges.add(new Range(in.number(), in.number()));
        return ranges;
    }

    Saved save(RetraceManifest previous, Digest identity) {
        if (previous != null && generation == previous.generation + 1 && generation - previous.chain.first() <= MAX_DEPTH
            && gaps.equals(previous.gaps) && packs.size() >= previous.packs.size()
            && packs.subList(0, previous.packs.size()).equals(previous.packs)) {
            int owners = previous.chain.owners();
            int common = Math.min(owners, pins.size());
            int prefix = 0, suffix = 0;
            while (prefix < common && pins.get(prefix).equals(previous.pins.get(prefix))) prefix++;
            while (suffix < common - prefix && pins.get(pins.size() - suffix - 1).equals(previous.pins.get(owners - suffix - 1))) suffix++;
            var parent = new Parent(identity, previous.packs.size(), owners, prefix, suffix);
            byte[] delta = encode(parent);
            Chain old = previous.chain;
            if (old.deltas() + delta.length <= MAX_DELTAS && old.bytes() + delta.length <= 2L * LIMIT) {
                return saved(delta, new Chain(old.first(), old.bytes() + delta.length, old.deltas() + delta.length, pins.size()));
            }
        }
        byte[] full = encode(null);
        return saved(full, new Chain(generation, full.length, 0, pins.size()));
    }

    private Saved saved(byte[] data, Chain lineage) {
        var manifest = new RetraceManifest(generation, tail, next, sealed, threshold, pins, gaps, packs, coldThrough, lineage);
        return new Saved(manifest, data, identity(data));
    }

    byte[] encode() { return encode(null); }

    private byte[] encode(Parent parent) {
        var core = CORE.get();
        core.reset();
        if (parent != null) core.number(0);
        core.number(generation);
        if (parent != null) {
            parent.digest().write(core);
            core.number(parent.packs());
            core.number(parent.owners());
            core.number(parent.prefix());
            core.number(parent.suffix());
        }
        var changes = parent == null ? pins : pins.subList(parent.prefix(), pins.size() - parent.suffix());
        var appended = parent == null ? packs : packs.subList(parent.packs(), packs.size());
        core.number(tail);
        core.number(next);
        core.number(sealed);
        core.number(threshold);
        core.number(changes.size());
        for (Pin pin : changes) {
            core.fixed64(pin.owner().getMostSignificantBits());
            core.fixed64(pin.owner().getLeastSignificantBits());
            core.number(pin.range().first());
            core.number(pin.range().last());
        }
        if (parent == null) writeRanges(core, gaps);
        core.number(appended.size());
        var summaries = HINTS.get();
        summaries.reset();
        for (Pack pack : appended) {
            core.number(pack.id());
            core.number(pack.indexLength());
            pack.indexDigest().write(core);
            writeBlocks(core, pack.blocks());
            summaries.octet(pack.summary() == null ? 0 : 2);
            if (pack.summary() != null) pack.summary().write(summaries, true);
        }
        int digestOffset = core.size();
        for (int i = 0; i < 4; i++) core.fixed64(0);
        for (Pin pin : changes) core.octet(pin.kind().ordinal());
        core.number(coldThrough);
        if (core.size() > 2 << 20) CORE.remove();
        if (summaries.size() > 2 << 20) HINTS.remove();
        return envelope(parent == null ? CHECKPOINT : DELTA, core, summaries, digestOffset);
    }

    static Digest identity(byte[] bytes) {
        int kind = ByteBuffer.wrap(bytes).getShort(6);
        require(kind == CHECKPOINT || kind == DELTA);
        return Digest.of(bytes, HEADER, checkedLength(bytes, 0, kind));
    }

    static RetraceManifest load(Path path, Root root) throws IOException {
        var layers = new ArrayDeque<Layer>();
        long first = root.generation();
        Digest expected = root.manifest();
        int deltas = 0;
        try {
            while (true) {
                Layer layer = readLayer(path, first, expected);
                layers.addFirst(layer);
                if (layer.parent() == null) break;
                deltas = Math.addExact(deltas, layer.bytes());
                require(first > 1 && layers.size() <= MAX_DEPTH && deltas <= MAX_DELTAS);
                expected = layer.parent().digest();
                path = path.resolveSibling(--first + ".manifest");
            }
            Layer full = layers.removeFirst();
            var pins = new ArrayList<>(full.pins());
            var packs = new ArrayList<>(full.packs());
            Layer current = full;
            for (Layer layer : layers) {
                Parent parent = layer.parent();
                require(parent.owners() == pins.size() && parent.packs() == packs.size());
                require(layer.next() >= current.next() && layer.sealed() >= current.sealed());
                require(layer.tail() == current.tail() || layer.tail() >= current.next());
                require(layer.packs().isEmpty() || layer.packs().getFirst().first() > current.sealed());
                require(parent.prefix() + parent.suffix() + layer.pins().size() <= 1_000_000);
                require(packs.size() + layer.packs().size() <= 1_000_000);
                pins.subList(parent.prefix(), pins.size() - parent.suffix()).clear();
                pins.addAll(parent.prefix(), layer.pins());
                packs.addAll(layer.packs());
                current = layer;
            }
            require(current.sealed() <= root.sequence());
            var chain = new Chain(first, full.bytes() + (long) deltas, deltas, pins.size());
            var additions = new ReBit.Reader(root.additions(), Root.MAX_ADDITIONS);
            long previous = current.sealed();
            while (additions.remaining() > 0) {
                RecordingPins recording = RecordingPins.read(additions);
                require(recording.page().last() > previous && recording.page().last() <= root.sequence());
                previous = recording.page().last();
                recording.collect(pins);
            }
            return new RetraceManifest(root.generation(), current.tail(), current.next(), current.sealed(), current.threshold(),
                pins, full.gaps(), packs, current.coldThrough(), chain);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw new IOException("Damaged Retrace Manifest Chain", invalid);
        }
    }

    private static Layer readLayer(Path path, long generation, Digest expected) throws IOException {
        byte[] data = fileBytes(path, LIMIT * 2);
        for (int offset : new int[]{0, data.length / 2}) {
            try {
                require(data.length - offset >= HEADER);
                int kind = ByteBuffer.wrap(data).getShort(offset + 6);
                require(kind == CHECKPOINT || kind == DELTA);
                byte[] core = primary(data, offset, kind);
                require(expected.equals(Digest.of(core)));
                return decodeManifest(data, offset, core, generation, kind);
            } catch (IllegalArgumentException | ArithmeticException ignored) {
            }
        }
        throw new IOException("Damaged Retrace Manifest " + generation);
    }

    private static Layer decodeManifest(byte[] data, int offset, byte[] core, long generation, int kind) {
        var in = new ReBit.Reader(core, LIMIT);
        Parent parent = null;
        if (kind == DELTA) require(in.number() == 0);
        require(in.number() == generation);
        if (kind == DELTA) {
            Digest digest = Digest.read(in);
            int inherited = in.size(1_000_000), old = in.size(1_000_000), prefix = in.size(old);
            parent = new Parent(digest, inherited, old, prefix, in.size(old - prefix));
        }
        long tail = in.number(), next = in.number(), sealed = in.number(), threshold = in.number();
        require(tail > 0 && next > tail);
        int owners = in.size(Math.min(1_000_000, in.remaining() / 18));
        var pins = new ArrayList<Pin>(owners);
        for (int i = 0; i < owners; i++) pins.add(new Pin(new UUID(in.fixed64(), in.fixed64()), new Range(in.number(), in.number())));
        List<Range> gaps = parent == null ? ranges(in) : List.of();
        int count = in.size(Math.min(1_000_000, in.remaining()));
        List<Pack> packs = new ArrayList<>(count);
        long last = 0;
        for (int i = 0; i < count; i++) {
            long id = in.number();
            require(id < next && id != tail);
            int indexLength = in.size(RetraceIndex.LIMIT);
            Digest indexDigest = Digest.read(in);
            List<Block> blocks = readBlocks(in);
            for (Block block : blocks) {
                require(block.first() > last && block.last() <= sealed);
                last = block.last();
            }
            packs.add(new Pack(id, indexLength, indexDigest, blocks, null));
        }
        Digest expected = Digest.read(in);
        if (in.remaining() != 0) {
            require(in.remaining() >= owners);
            Kind[] kinds = Kind.values();
            for (int i = 0; i < owners; i++) {
                Pin pin = pins.get(i);
                pins.set(i, new Pin(pin.owner(), pin.range(), kinds[in.size(kinds.length - 1)]));
            }
        }
        long coldThrough = in.remaining() == 0 ? 0 : in.number();
        require(in.remaining() == 0);
        require(coldThrough <= sealed);
        int start = offset + HEADER + core.length;
        int end = offset + data.length / 2 - 4;
        if (end >= start && !expected.equals(Digest.of(data, start, end - start))) {
            int shift = offset == 0 ? data.length / 2 : -offset;
            start += shift;
            end += shift;
            if (!expected.equals(Digest.of(data, start, end - start))) return new Layer(parent, tail, next, sealed, threshold, coldThrough, pins, gaps, packs, data.length);
        }
        if (end >= start) {
            var hints = new ReBit.Reader(Arrays.copyOfRange(data, start, end), LIMIT);
            List<Pack> verified = new ArrayList<>(count);
            try {
                for (Pack pack : packs) {
                    int present = hints.size(2);
                    verified.add(present == 0 ? pack : pack.summarized(Summary.readFrom(hints, pack.count(), present == 2)));
                }
                require(hints.remaining() == 0);
                packs = verified;
            } catch (IllegalArgumentException | ArithmeticException ignored) {
                verified.clear();
            }
        }
        return new Layer(parent, tail, next, sealed, threshold, coldThrough, pins, gaps, packs, data.length);
    }
}
