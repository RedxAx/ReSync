package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceBlocks.Batch;
import restudio.resync.modules.RetraceBlocks.Block;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.modules.RetraceStore.Query;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static restudio.resync.modules.RetraceBlocks.*;

final class RetraceIndex {
    static final int LIMIT = 64 << 20;
    static final int MAX_DIRECTORY = 8 << 20;
    static final int HEADER_SIZE = 20;

    record Scope(long world, String dimension) {}

    private static final class Bounds {
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
        int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;

        void include(Edit e) {
            x0 = Math.min(e.x(), x0);
            y0 = Math.min(e.y(), y0);
            z0 = Math.min(e.z(), z0);
            x1 = Math.max(e.x(), x1);
            y1 = Math.max(e.y(), y1);
            z1 = Math.max(e.z(), z1);
        }

        boolean overlaps(Query q) {
            return q.minX() <= x1 && q.minY() <= y1 && q.minZ() <= z1 && q.maxX() >= x0 && q.maxY() >= y0 && q.maxZ() >= z0;
        }
    }

    static final class Summary {
        private long from = Long.MAX_VALUE;
        private long until = Long.MIN_VALUE;
        private final Map<Scope, Bounds> areas = new LinkedHashMap<>();
        private final long[] bloom;
        private final long[] digests;
        private volatile long actions;

        Summary(int count) {
            bloom = new long[Math.clamp((count + 5) / 6, 2, 1024)];
            digests = new long[bloom.length];
        }

        long until() { return until; }

        void learn(List<Entry> directory) {
            if (actions != -1L) return;
            long combined = 0;
            for (Entry entry : directory) {
                long mask = entry.summary().actions;
                if (mask == -1L) return;
                combined |= mask;
            }
            actions = combined;
        }

        boolean contains(Digest digest) { return test(digests, digest.a(), false); }

        private static boolean test(long[] bloom, long actor, boolean add) {
            long hash = (actor ^ (actor >>> 33)) * 0xff51afd7ed558ccdL;
            hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
            hash ^= hash >>> 33;
            int step = (int) (hash >>> 32) | 1;
            for (int i = 0, pos = (int) hash; i < 5; i++, pos += step) {
                int word = (pos >>> 6) % bloom.length;
                long bit = 1L << pos;
                if (add) bloom[word] |= bit;
                else if ((bloom[word] & bit) == 0) return false;
            }
            return true;
        }

        void include(Edit e) {
            actions |= 1L << e.action();
            from = Math.min(from, e.time());
            until = Math.max(until, e.time());
            areas.computeIfAbsent(new Scope(e.world(), e.dimension()), ignored -> new Bounds()).include(e);
            test(bloom, e.actor(), true);
            test(digests, e.digest().a(), true);
        }

        boolean possible(Query q, Scope scope) {
            if (from > q.until() || until < q.from() || q.actor() != 0 && !test(bloom, q.actor(), false)) return false;
            if (q.action() != null && (actions & (1L << q.action())) == 0) return false;
            Bounds bounds = areas.get(scope);
            return bounds != null && bounds.overlaps(q);
        }

        long memory() {
            long bytes = 144L + bloom.length * 16L;
            for (Scope scope : areas.keySet()) bytes += 168L + scope.dimension().length() * 2L;
            return bytes;
        }

        void write(ReBit.Writer out, boolean mask) {
            if (mask) out.fixed64(actions);
            out.signed(from);
            out.signed(until);
            out.number(bloom.length);
            for (long bits : bloom) out.fixed64(bits);
            for (long bits : digests) out.fixed64(bits);
            out.number(areas.size());
            areas.forEach((key, box) -> {
                out.signed(key.world());
                string(out, key.dimension());
                out.signed(box.x0);
                out.signed(box.y0);
                out.signed(box.z0);
                out.signed(box.x1);
                out.signed(box.y1);
                out.signed(box.z1);
            });
        }

        static Summary readFrom(ReBit.Reader in, int count, boolean mask) {
            Summary summary = new Summary(count);
            summary.actions = mask ? in.fixed64() : -1L;
            summary.from = in.signed();
            summary.until = in.signed();
            require(summary.from <= summary.until && in.number() == summary.bloom.length);
            for (int i = 0; i < summary.bloom.length; i++) summary.bloom[i] = in.fixed64();
            for (int i = 0; i < summary.digests.length; i++) summary.digests[i] = in.fixed64();
            int size = in.size(count);
            require(size > 0);
            for (int i = 0; i < size; i++) {
                Scope scope = new Scope(in.signed(), string(in));
                Bounds box = new Bounds();
                box.x0 = integer(in);
                box.y0 = integer(in);
                box.z0 = integer(in);
                box.x1 = integer(in);
                box.y1 = integer(in);
                box.z1 = integer(in);
                require(box.x0 <= box.x1 && box.y0 <= box.y1 && box.z0 <= box.z1 && summary.areas.put(scope, box) == null);
            }
            return summary;
        }
    }

    private record Section(long world, String dimension, int x, int y, int z) implements Comparable<Section> {
        Section(Edit edit, int shift) { this(edit.world(), edit.dimension(), edit.x() >> shift, edit.y() >> shift, edit.z() >> shift); }

        @Override public int compareTo(Section other) {
            int order = Long.compare(world, other.world);
            if (order == 0) order = dimension.compareTo(other.dimension);
            if (order == 0) order = Integer.compare(x, other.x);
            if (order == 0) order = Integer.compare(y, other.y);
            if (order == 0) order = Integer.compare(z, other.z);
            return order;
        }

        void write(ReBit.Writer out) {
            out.signed(world);
            string(out, dimension);
            out.signed(x);
            out.signed(y);
            out.signed(z);
        }
    }

    static final class Page {
        private final boolean exactMetadata;
        private final TreeMap<Section, BitSet> sections = new TreeMap<>();
        private final TreeMap<Long, BitSet> times = new TreeMap<>();
        private final HashMap<Long, BitSet> actors = new HashMap<>(4);
        private final HashMap<Long, BitSet> actions = new HashMap<>(4);
        private final HashMap<Long, BitSet> causes = new HashMap<>(4);
        private final HashMap<Long, BitSet> transfers = new HashMap<>(4);
        private final HashMap<Digest, BitSet> content = new HashMap<>(8);

        Page(List<Edit> rows) {
            this(rows, true);
        }

        private Page(List<Edit> rows, boolean exact) {
            boolean metadata = false;
            int slot = 0;
            for (Edit edit : rows) {
                int shift = shift(exact, edit.dimension());
                metadata |= shift == 0;
                add(sections, new Section(edit, shift), slot);
                add(times, edit.time(), slot);
                add(actors, edit.actor(), slot);
                add(actions, (long) edit.action(), slot);
                add(causes, (long) edit.cause(), slot);
                add(transfers, edit.transfer(), slot);
                add(content, edit.digest(), slot++);
            }
            exactMetadata = metadata;
        }

        private static int shift(boolean exact, String dimension) {
            return exact && dimension.startsWith("\0") ? 0 : 4;
        }

        private static <K> void add(Map<K, BitSet> index, K key, int slot) {
            index.computeIfAbsent(key, ignored -> new BitSet()).set(slot);
        }

        private static void intersect(BitSet slots, BitSet values) {
            if (values == null) slots.clear();
            else slots.and(values);
        }

        int slot(Digest key) {
            var slots = content.get(key);
            return slots == null ? -1 : slots.nextSetBit(0);
        }

        BitSet select(Query q, Block block) {
            BitSet slots = new BitSet();
            if (block.first() > q.last() || block.last() < q.first() || !q.valid()) return slots;
            slots.set((int) (Math.max(q.first(), block.first()) - block.first()), (int) (Math.min(q.last(), block.last()) - block.first()) + 1);
            if (q.actor() != 0) intersect(slots, actors.get(q.actor()));
            if (q.action() != null) intersect(slots, actions.get(q.action().longValue()));
            if (q.cause() != null) intersect(slots, causes.get(q.cause().longValue()));
            if (q.transfer() != null) intersect(slots, transfers.get(q.transfer()));
            if (q.content() != null) intersect(slots, content.get(q.content().digest()));
            if (slots.isEmpty()) return slots;
            if (times.firstKey() < q.from() || times.lastKey() > q.until()) {
                BitSet clock = new BitSet();
                times.subMap(q.from(), true, q.until(), true).values().forEach(clock::or);
                slots.and(clock);
            }
            int shift = shift(exactMetadata, q.dimension());
            Section start = new Section(q.world(), q.dimension(), q.minX() >> shift, q.minY() >> shift, q.minZ() >> shift);
            Section end = new Section(q.world(), q.dimension(), q.maxX() >> shift, q.maxY() >> shift, q.maxZ() >> shift);
            if (start.equals(end)) intersect(slots, sections.get(start));
            else {
                BitSet region = new BitSet();
                sections.subMap(start, true, end, true).forEach((section, list) -> {
                    if (section.y >= start.y && section.y <= end.y && section.z >= start.z && section.z <= end.z) region.or(list);
                });
                slots.and(region);
            }
            return slots;
        }

        byte[] encode() {
            var out = new ReBit.Writer(MAX_RAW);
            if (exactMetadata) out.number(0);
            out.number(sections.size());
            sections.forEach((key, slots) -> {
                key.write(out);
                postings(out, slots);
            });
            writeLongMap(out, times, false);
            writeLongMap(out, actors, true);
            writeLongMap(out, actions, true);
            writeLongMap(out, causes, true);
            writeLongMap(out, transfers, true);
            var ordered = new ArrayList<>(content.entrySet());
            ordered.sort(Map.Entry.comparingByKey());
            out.number(ordered.size());
            for (var entry : ordered) {
                entry.getKey().write(out);
                postings(out, entry.getValue());
            }
            return out.toByteArray();
        }

        private static void writeLongMap(ReBit.Writer out, Map<Long, BitSet> map, boolean sort) {
            out.number(map.size());
            if (!sort) {
                map.forEach((key, slots) -> {
                    out.signed(key);
                    postings(out, slots);
                });
                return;
            }
            var ordered = new ArrayList<>(map.entrySet());
            ordered.sort(Map.Entry.comparingByKey());
            for (var entry : ordered) {
                out.signed(entry.getKey());
                postings(out, entry.getValue());
            }
        }

        private static void postings(ReBit.Writer out, BitSet slots) {
            out.number(slots.cardinality());
            int prev = -1;
            for (int i = slots.nextSetBit(0); i >= 0; i = slots.nextSetBit(i + 1)) {
                out.number(i - prev);
                prev = i;
            }
        }
    }

    static final class Slots {
        private final Section[] sections;
        private final long[] values;
        private final Digest[] content;
        private final boolean exact;
        private int bytes;

        Slots(byte[] data, int count, Summary summary) {
            var in = new ReBit.Reader(data, MAX_RAW);
            exact = data.length > 0 && data[0] == 0;
            if (exact) in.next();
            sections = new Section[count];
            values = new long[5 * count];
            content = new Digest[count];
            bytes = 320 + count * 48;
            long actions = 0;
            BitSet seen = new BitSet(count);
            for (int field = 0; field < 7; field++) {
                seen.clear();
                int n = in.size(count);
                Section section = null;
                Digest digest = null;
                long value = 0;
                for (int i = 0; i < n; i++) {
                    if (field == 0) {
                        var key = new Section(in.signed(), string(in), integer(in), integer(in), integer(in));
                        require(section == null || section.compareTo(key) < 0);
                        section = key;
                        bytes += 96 + 2 * key.dimension.length();
                    } else if (field == 6) {
                        Digest key = Digest.read(in);
                        require(digest == null || digest.compareTo(key) < 0);
                        digest = key;
                        bytes += 48;
                    } else {
                        long key = in.signed();
                        require(i == 0 || value < key);
                        value = key;
                        if (field == 3) actions |= 1L << key;
                    }
                    int size = in.size(count);
                    require(size > 0);
                    int slot = -1;
                    for (int j = 0; j < size; j++) {
                        int delta = in.size(count);
                        slot += delta;
                        require(delta > 0 && slot < count && !seen.get(slot));
                        seen.set(slot);
                        if (field == 0) sections[slot] = section;
                        else if (field == 6) content[slot] = digest;
                        else values[slot * 5 + field - 1] = value;
                    }
                }
                require(seen.cardinality() == count);
            }
            require(in.remaining() == 0);
            summary.actions = actions;
        }

        int memory() { return bytes; }

        int slot(Digest key) {
            for (int i = 0; i < content.length; i++) if (key.equals(content[i])) return i;
            return -1;
        }

        BitSet select(Query q, Block block) {
            BitSet result = new BitSet();
            int shift = Page.shift(exact, q.dimension());
            int start = (int) (Math.max(q.first(), block.first()) - block.first());
            int end = (int) (Math.min(q.last(), block.last()) - block.first());
            for (int i = start; i <= end; i++) {
                int k = i * 5;
                if (values[k] < q.from() || values[k] > q.until()
                        || q.actor() != 0 && values[k + 1] != q.actor()
                        || q.action() != null && values[k + 2] != q.action()
                        || q.cause() != null && values[k + 3] != q.cause()
                        || q.transfer() != null && values[k + 4] != q.transfer()
                        || q.content() != null && !q.content().digest().equals(content[i])) continue;
                Section s = sections[i];
                if (s.world == q.world() && s.x >= q.minX() >> shift && s.x <= q.maxX() >> shift
                        && s.y >= q.minY() >> shift && s.y <= q.maxY() >> shift && s.z >= q.minZ() >> shift
                        && s.z <= q.maxZ() >> shift && s.dimension.equals(q.dimension())) result.set(i);
            }
            return result;
        }
    }

    record Entry(int offset, int length, Digest digest, Summary summary) {}
    record Built(byte[] bytes, Summary summary) {}

    static Built build(List<Batch> batches) {
        return build(batches, false, true);
    }

    static Built build(List<Batch> batches, boolean legacy, boolean mask) {
        int count = batches.stream().mapToInt(b -> b.rows().size()).sum();
        Summary summary = new Summary(count);
        var directory = new ReBit.Writer(MAX_DIRECTORY);
        var pages = new ReBit.Writer(LIMIT);
        for (Batch batch : batches) {
            Block block = batch.block();
            Page index = batch.index();
            if (legacy && index.exactMetadata) index = new Page(batch.rows(), false);
            byte[] data = index.encode();
            Summary page = new Summary(block.count());
            for (Edit e : batch.rows()) {
                page.include(e);
                summary.include(e);
            }
            directory.number(block.first());
            directory.number(block.last());
            directory.number(block.offset());
            directory.number(block.length());
            directory.number(data.length);
            Digest.of(data).write(directory);
            page.write(directory, mask);
            pages.bytes(data);
        }
        byte[] header = directory.toByteArray();
        int length = HEADER_SIZE + header.length + pages.size();
        require(length <= LIMIT);
        ByteBuffer out = ByteBuffer.allocate(length);
        out.putInt(MAGIC).putShort((short) VERSION).putShort((short) (mask ? 3 : 2)).putInt(batches.size()).putInt(header.length).putInt(crc(header));
        out.put(header).put(pages.toByteArray());
        return new Built(out.array(), summary);
    }

    static List<Entry> directory(byte[] header, byte[] data, List<Block> blocks, int fileLength) {
        ByteBuffer prefix = ByteBuffer.wrap(header);
        require(prefix.getInt() == MAGIC && prefix.getShort() == VERSION);
        int format = prefix.getShort();
        require(format == 2 || format == 3);
        require(prefix.getInt() == blocks.size() && prefix.getInt() == data.length && prefix.getInt() == crc(data));
        var in = new ReBit.Reader(data, MAX_DIRECTORY);
        var entries = new ArrayList<Entry>(blocks.size());
        int offset = HEADER_SIZE + data.length;
        for (Block block : blocks) {
            require(in.number() == block.first() && in.number() == block.last());
            require(in.number() == block.offset() && in.number() == block.length());
            int length = in.size(MAX_RAW);
            require(length > 0 && length <= fileLength - offset);
            entries.add(new Entry(offset, length, Digest.read(in), Summary.readFrom(in, block.count(), format == 3)));
            offset += length;
        }
        require(offset == fileLength && in.remaining() == 0);
        return List.copyOf(entries);
    }
}
