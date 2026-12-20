package restudio.resync.modules;

import restudio.resync.migration.AtomicFiles;
import restudio.resync.modules.RetraceBlocks.Batch;
import restudio.resync.modules.RetraceBlocks.Block;
import restudio.resync.modules.RetraceBlocks.Decoded;
import restudio.resync.modules.RetraceIndex.Entry;
import restudio.resync.modules.RetraceIndex.Slots;
import restudio.resync.modules.RetraceIndex.Scope;
import restudio.resync.modules.RetraceIndex.Summary;
import restudio.resync.modules.RetraceManifest.Pack;
import restudio.resync.modules.RetraceManifest.Range;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.modules.RetraceStore.Cut;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.modules.RetraceStore.Meter;
import restudio.resync.modules.RetraceStore.Query;
import restudio.resync.modules.RetraceStore.Result;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

import static restudio.resync.modules.RetraceBlocks.*;
import static restudio.resync.modules.RetraceIndex.HEADER_SIZE;
import static restudio.resync.modules.RetraceIndex.MAX_DIRECTORY;

final class RetraceReader {
    private static final int UNIT = (int) (Math.clamp(Runtime.getRuntime().maxMemory() / 64, 4L << 20, 32L << 20) / 32);
    private final Path folder;
    private final Cache<Key, List<Entry>> directories = new Cache<>(4 * UNIT);
    private final Cache<Key, Slots> pages = new Cache<>(4 * UNIT);
    private final Cache<Digest, Origin> origins = new Cache<>(10 * UNIT);
    private final Cache<Digest, Location> locations = new Cache<>(3 * UNIT);
    private final Cache<Key, Receipt> proofs = new Cache<>(UNIT);
    private final Cache<Long, Fence> fences = new Cache<>(UNIT);
    private final Cache<Block, Frame> records = new Cache<>(6 * UNIT);
    private final Cache<Key, Edit[]> inline = new Cache<>(3 * UNIT);
    private final Cache<Long, PackPaths> packPaths = new Cache<>(256);
    private final Cache<ActivityKey, ActivityFrame> activities = new Cache<>((int) Math.clamp(Runtime.getRuntime().maxMemory() / 128, 2L << 20, 16L << 20));
    private final Cache<ActivityMiss, Boolean> activityMisses = new Cache<>(768 << 10);

    private final Consumer<Pack> repairs;

    RetraceReader(Path folder, Consumer<Pack> repairs) {
        this.folder = folder;
        this.repairs = repairs;
    }

    private record PackPaths(Path file, Path index) {}

    private PackPaths paths(long id) {
        PackPaths cached = packPaths.get(id);
        if (cached == null) {
            cached = new PackPaths(folder.resolve(id + ".pack"), folder.resolve(id + ".idx"));
            packPaths.put(id, cached, 1);
        }
        return cached;
    }

    private Path packFile(Pack pack) { return paths(pack.id()).file(); }

    private Path indexFile(Pack pack) { return paths(pack.id()).index(); }

    private Stamp packStamp(Pack pack, Map<Long, Stamp> stamps) throws IOException {
        return stamp(pack.id(), packFile(pack), stamps);
    }

    private static Stamp stamp(long key, Path path, Map<Long, Stamp> stamps) throws IOException {
        if (stamps != null) {
            Stamp cached = stamps.get(key);
            if (cached != null) return cached;
        }
        Stamp fresh = Stamp.of(path);
        if (stamps != null) stamps.put(key, fresh);
        return fresh;
    }

    private boolean matches(Pack pack, Stamp expected, Map<Long, Stamp> stamps) throws IOException {
        if (stamps != null) {
            Stamp cached = stamps.get(pack.id());
            if (cached != null) return expected.equals(cached);
        }
        try {
            Stamp fresh = Stamp.of(packFile(pack));
            if (stamps != null) stamps.put(pack.id(), fresh);
            return expected.equals(fresh);
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    boolean verifies(Map<Long, Stamp> proof, Map<Long, Stamp> stamps) throws IOException {
        for (var entry : proof.entrySet()) {
            long key = entry.getKey();
            Stamp current = stamps.get(key);
            if (entry.getValue().equals(current)) continue;
            try {
                PackPaths paths = paths(Math.abs(key));
                Path path = key > 0 ? paths.file() : paths.index();
                if (current != null || !entry.getValue().equals(stamp(key, path, stamps))) return false;
            } catch (NoSuchFileException missing) {
                return false;
            }
        }
        return true;
    }

    record Stamp(Object file, FileTime modified, long size) {
        boolean matches(Path path) throws IOException {
            try {
                return equals(of(path));
            } catch (NoSuchFileException missing) {
                return false;
            }
        }

        static Stamp of(Path path) throws IOException {
            var info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!info.isRegularFile()) throw new IOException("Expected A Regular Retrace File");
            return new Stamp(info.fileKey(), info.lastModifiedTime(), info.size());
        }
    }

    private record Key(long pack, Digest identity, Stamp stamp, long page) {
        Key(Pack pack, Stamp stamp, long page) { this(pack.id(), pack.indexDigest(), stamp, page); }
    }

    private record ActivityKey(long first, long last, Digest digest) {
        ActivityKey(Block block) { this(block.first(), block.last(), block.digest()); }
    }

    private record ActivityMiss(Block block, Digest index, List<Query> scope) {}

    private record ActivityFrame(Key source, RetraceActivity.Summary summary, List<Dependency> references, int bytes) {}

    private ActivityFrame activity(Block block, Key source, List<Edit> rows, Map<Digest, Dependency> references) {
        ActivityKey key = new ActivityKey(block);
        ActivityFrame prior = activities.get(key);
        if (prior != null && (source == null || source.equals(prior.source()))) return prior;
        RetraceActivity.Summary summary = prior == null ? RetraceActivity.Summary.of(rows) : prior.summary();
        int bytes = 320 + references.size() * 88 + summary.bytes();
        var frame = new ActivityFrame(source, summary, List.copyOf(references.values()), bytes);
        activities.put(key, frame, frame.bytes());
        return frame;
    }

    private record Origin(Key source, Edit row, Key previous) {
        Origin(Key source, Edit row) { this(source, row, null); }

        boolean matches(Key key) { return source.equals(key) || key.equals(previous); }

        Key source(Pack pack) {
            if (source.pack == pack.id() && source.identity.equals(pack.indexDigest())) return source;
            if (previous != null && previous.pack == pack.id() && previous.identity.equals(pack.indexDigest())) return previous;
            return null;
        }
    }
    private record Frame(Key source, Decoded data) {
        int memory() {
            int bytes = 384 + data.references().size() * 112;
            for (Edit edit : data.rows()) bytes += edit.weight() + 128;
            return bytes;
        }

        Edit[] inline() {
            var rows = data.rows();
            Edit[] result = new Edit[rows.size()];
            var seen = new HashSet<Digest>();
            for (int i = 0; i < rows.size(); i++) {
                Edit row = rows.get(i);
                if (!data.references().containsKey(row.digest()) && seen.add(row.digest())) result[i] = row;
            }
            return result;
        }
    }
    private record Resident<V>(V value, int bytes) {}

    private static final class Cache<K, V> {
        private final LinkedHashMap<K, Resident<V>> values = new LinkedHashMap<>(16, 0.75f, true);
        private final int limit;
        private int size;

        Cache(int limit) { this.limit = limit; }

        synchronized V get(K key) {
            var item = values.get(key);
            return item == null ? null : item.value();
        }

        synchronized void put(K key, V value, int bytes) {
            if (bytes <= 0 || bytes > limit) return;
            var old = values.put(key, new Resident<>(value, bytes));
            size += bytes - (old == null ? 0 : old.bytes());
            while (size > limit) size -= values.pollFirstEntry().getValue().bytes();
        }
    }

    private static FileChannel open(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    static Digest directoryDigest(byte[] index) {
        return Digest.of(index, 0, HEADER_SIZE + ByteBuffer.wrap(index).getInt(12));
    }

    void rebuild(List<Pack> packs, Pack pack) throws IOException {
        Path path = folder.resolve(pack.index());
        List<Batch> batches = new ArrayList<>();
        try (FileChannel file = open(folder.resolve(pack.file()))) {
            for (Block block : pack.blocks()) {
                Decoded batch = load(packs, file, block, null);
                if (batch == null) return;
                batches.add(batch.indexed());
            }
        } catch (NoSuchFileException missing) {
            return;
        }
        byte[] replacement = RetraceIndex.build(batches).bytes();
        if (replacement.length != pack.indexLength() || !directoryDigest(replacement).equals(pack.indexDigest())) {
            replacement = RetraceIndex.build(batches, false, false).bytes();
            if (replacement.length != pack.indexLength() || !directoryDigest(replacement).equals(pack.indexDigest()))
                replacement = RetraceIndex.build(batches, true, false).bytes();
            require(replacement.length == pack.indexLength() && directoryDigest(replacement).equals(pack.indexDigest()));
        }
        AtomicFiles.write(path, replacement);
    }

    record Address(long seq, String dimension, int action, int cause) {
        Address(Edit row) { this(row.seq(), row.dimension(), row.action(), row.cause()); }
    }

    private record Location(Key key, Address address, Content.Handle data, Dependency base) {}
    private record Fence(Key key, Edit row, List<Dependency> dependencies) {}
    private record Receipt(Verified row, Key origin) {}

    private void attest(Key key, Block block, Edit row, Dependency base) {
        if (row.content().length() < 8192) return;
        Location source = base == null ? null : locations.get(base.digest());
        if (base != null && (source == null || source.base() != null || source.address().seq() != base.sequence())) return;
        var proof = new Verified(block, row.seq(), row.content().length(), row.digest(), base);
        proofs.put(key, new Receipt(proof, source == null ? null : source.key()), 512);
    }

    private Verified verified(List<Pack> packs, Key key) throws IOException {
        Receipt receipt = proofs.get(key);
        if (receipt == null) return null;
        Dependency base = receipt.row().base();
        if (base == null) return receipt.row();
        Location source = locations.get(base.digest());
        if (source == null || source.base() != null || source.address().seq() != base.sequence()
            || !receipt.origin().equals(source.key()) || !stamped(packs, source, null)) return null;
        return receipt.row();
    }

    private void fence(Key key, Edit row, Map<Digest, Dependency> references) {
        if (row.action() != -3 || row.content().length() != 0) return;
        var fence = new Fence(key, row, List.copyOf(references.values()));
        fences.put(row.seq(), fence, 448 + row.dimension().length() * 2 + references.size() * 112);
    }

    void verified(Pack pack, Stamp stamp, List<Batch> batches) {
        for (Batch batch : batches) {
            Block block = batch.block();
            Key key = new Key(pack, stamp, block.first());
            Frame frame = new Frame(key, new Decoded(block, batch.rows(), batch.references()));
            records.put(block, frame, frame.memory());
            for (Edit row : batch.rows()) {
                fence(key, row, batch.references());
                if (!shareable(row) || batch.index().slot(row.digest()) != row.seq() - block.first()) continue;
                Dependency base = batch.references().get(row.digest());
                if (base != null && base.digest().equals(row.digest())) continue;
                Key source = new Key(pack, stamp, row.seq());
                remember(source, row, base);
                attest(key, block, row, base);
                if (base == null) origins.put(row.digest(), new Origin(source, row), row.weight() + 320);
            }
        }
    }

    private void remember(Key key, Edit row, Dependency base) {
        if (!shareable(row)) return;
        var location = new Location(key, new Address(row), new Content.Handle(row.content()), base);
        locations.put(row.digest(), location, 480 + row.dimension().length() * 2);
    }

    private boolean stamped(List<Pack> packs, Location hint, Map<Long, Stamp> stamps) throws IOException {
        int index = findPack(packs, hint.address().seq());
        if (index >= packs.size()) return false;
        Pack pack = packs.get(index);
        Key key = hint.key();
        return key.pack() == pack.id() && key.identity().equals(pack.indexDigest()) && matches(pack, key.stamp(), stamps);
    }

    private boolean available(List<Pack> packs, List<Batch> tail, Dependency base, Meter meter, Map<Long, Stamp> stamps) throws IOException {
        if (base == null) return true;
        Location source = locations.get(base.digest());
        if (source != null && source.base() == null && source.address().seq() == base.sequence() && stamped(packs, source, stamps)) return true;
        try {
            resolve(packs, tail, base.sequence(), base.digest(), meter, stamps);
            return true;
        } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
            return false;
        }
    }

    private boolean valid(List<Pack> packs, List<Batch> tail, Location hint, Map<Long, Stamp> stamps) throws IOException {
        return stamped(packs, hint, stamps) && available(packs, tail, hint.base(), null, stamps);
    }

    Content content(List<Pack> packs, List<Batch> tail, Digest digest) throws IOException {
        return content(packs, tail, digest, null);
    }

    Content content(List<Pack> packs, List<Batch> tail, Digest digest, Map<Long, Stamp> stamps) throws IOException {
        Location hint = locations.get(digest);
        if (hint != null) {
            Content value = hint.data().content();
            if (value != null && valid(packs, tail, hint, stamps)) return value;
        }
        Edit row = find(packs, tail, digest, true, stamps);
        return row == null ? null : row.content();
    }

    Address address(List<Pack> packs, List<Batch> tail, Content content) throws IOException {
        return address(packs, tail, content, null);
    }

    Address address(List<Pack> packs, List<Batch> tail, Content content, Map<Long, Stamp> stamps) throws IOException {
        Location hint = locations.get(content.digest());
        if (hint != null && hint.data().matches(content) && valid(packs, tail, hint, stamps)) return hint.address();
        Edit row = find(packs, tail, content.digest(), true, stamps);
        if (row != null && !row.content().equals(content)) throw new IOException("Recording Digest Collision");
        return row == null ? null : new Address(row);
    }

    void stage(List<Batch> batches) {
        for (Batch batch : batches) {
            Frame frame = new Frame(null, new Decoded(batch.block(), batch.rows(), batch.references()));
            records.put(batch.block(), frame, frame.memory());
        }
    }

    void rebind(Pack pack, List<Batch> batches) throws IOException {
        Path path = packFile(pack);
        Stamp stamp = Stamp.of(path);
        try (FileChannel file = open(path)) {
            for (Batch batch : batches) {
                Block block = batch.block();
                boolean verified = false;
                for (Edit row : batch.rows()) {
                    if (!shareable(row) || batch.references().containsKey(row.digest())) continue;
                    Origin old = origins.get(row.digest());
                    if (old == null || !old.row().equals(row) || batch.index().slot(row.digest()) != row.seq() - block.first()) continue;
                    if (!verified) {
                        require(block.digest().equals(Digest.of(read(file, block.offset(), block.length(), null))));
                        verified = true;
                    }
                    var source = new Key(pack, stamp, row.seq());
                    origins.put(row.digest(), new Origin(source, old.row(), old.source()), row.weight() + 448);
                }
            }
        }
        require(stamp.matches(path));
    }

    private Decoded checked(List<Pack> packs, Decoded data, Meter meter, Map<Long, Stamp> stamps) throws IOException {
        for (var dependency : data.references().values()) require(available(packs, List.of(), dependency, meter, stamps));
        return data;
    }

    Decoded load(List<Pack> packs, FileChannel file, Block block, Meter meter) throws IOException {
        return load(packs, file, block, meter, null, null);
    }

    private Decoded load(List<Pack> packs, FileChannel file, Block block, Meter meter, Key key, Map<Long, Stamp> stamps) throws IOException {
        try (Input input = input()) {
            byte[] bytes = input.read(file, block, meter);
            Frame cached = records.get(block);
            if (cached != null) {
                require(block.digest().equals(Digest.of(bytes, 0, block.length())));
                return checked(packs, cached.data(), meter, stamps);
            }
            Verified proof = key == null ? null : verified(packs, key);
            return input.decode(bytes, block, (seq, digest) -> resolve(packs, List.of(), seq, digest, meter, stamps), proof);
        } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
            return null;
        }
    }

    static int findPack(List<Pack> packs, long seq) {
        int lo = 0, hi = packs.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (packs.get(mid).last() < seq) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private static int findBlock(Pack pack, long sequence) {
        List<Block> blocks = pack.blocks();
        int left = 0, right = blocks.size();
        while (left < right) {
            int mid = (left + right) >>> 1;
            if (blocks.get(mid).last() < sequence) left = mid + 1;
            else right = mid;
        }
        return left;
    }

    private Edit sealed(List<Pack> packs, Pack pack, long sequence, Map<Long, Stamp> stamps) throws IOException {
        int index = findBlock(pack, sequence);
        if (index >= pack.blocks().size()) return null;
        Block block = pack.blocks().get(index);
        if (sequence < block.first()) return null;
        try (Lookup lookup = new Lookup(packs, pack, new Meter(), stamps)) {
            List<Edit> values = lookup.rows(index, block);
            return values == null ? null : values.get((int) (sequence - block.first()));
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private Edit inlineOrigin(Pack pack, Stamp stamp, long sequence, Digest digest) throws IOException {
        int index = findBlock(pack, sequence);
        if (index >= pack.blocks().size()) return null;
        Block block = pack.blocks().get(index);
        if (sequence < block.first()) return null;
        try {
            Edit row = inline(packFile(pack), stamp, pack, block, null)[(int) (sequence - block.first())];
            return row != null && digest.equals(row.digest()) ? row : null;
        } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
            return null;
        }
    }

    private Edit resolveOrigin(List<Pack> packs, long sequence, Digest digest, Map<Long, Stamp> stamps) throws IOException {
        int lo = findPack(packs, sequence);
        if (lo >= packs.size()) return null;
        Pack pack = packs.get(lo);
        Stamp stamp;
        try {
            stamp = packStamp(pack, stamps);
        } catch (NoSuchFileException missing) {
            return null;
        }
        Edit row = inlineOrigin(pack, stamp, sequence, digest);
        if (row != null) {
            Key source = new Key(pack, stamp, row.seq());
            remember(source, row, null);
            origins.put(digest, new Origin(source, row), row.weight() + 320);
        }
        return row;
    }

    private Edit[] inline(Path path, Stamp stamp, Pack pack, Block block, Meter meter) throws IOException {
        Key key = new Key(pack.id(), block.digest(), stamp, block.first());
        Edit[] rows = inline.get(key);
        if (rows == null) {
            Frame cached = records.get(block);
            Key source = new Key(pack, stamp, block.first());
            if (cached != null && source.equals(cached.source())) rows = cached.inline();
            else try (FileChannel file = open(path); Input input = input()) {
                byte[] bytes = input.read(file, block, meter);
                if (cached == null) {
                    Receipt receipt = proofs.get(source);
                    rows = input.origins(bytes, block, receipt == null ? null : receipt.row());
                    for (Edit row : rows) if (row != null) attest(source, block, row, null);
                } else {
                    require(block.digest().equals(Digest.of(bytes, 0, block.length())));
                    Frame verified = new Frame(source, cached.data());
                    records.put(block, verified, verified.memory());
                    rows = verified.inline();
                }
            }
            int bytes = 320 + rows.length * 4;
            for (Edit row : rows) if (row != null) bytes += row.weight() + 128;
            inline.put(key, rows, bytes);
        }
        return rows;
    }

    Content resolve(List<Pack> packs, List<Batch> tail, long seq, Digest digest, Meter meter) throws IOException {
        return resolve(packs, tail, seq, digest, meter, null);
    }

    Content resolve(List<Pack> packs, List<Batch> tail, long seq, Digest digest, Meter meter, Map<Long, Stamp> stamps) throws IOException {
        int lo = findPack(packs, seq);
        if (lo == packs.size()) {
            for (Batch batch : tail) {
                if (seq < batch.block().first()) break;
                if (seq <= batch.block().last()) {
                    require(!batch.references().containsKey(digest) && batch.index().slot(digest) == seq - batch.block().first());
                    Content content = batch.rows().get((int) (seq - batch.block().first())).content();
                    require(digest.equals(content.digest()));
                    return content;
                }
            }
        } else {
            Pack pack = packs.get(lo);
            Path path = packFile(pack);
            Key key = new Key(pack, packStamp(pack, stamps), seq);
            Origin known = origins.get(digest);
            Content value = known != null && known.matches(key) ? known.row().content() : null;
            if (value == null) {
                Location hint = locations.get(digest);
                if (hint != null && hint.base() == null && hint.address().seq() == seq && hint.key().pack() == pack.id()
                    && hint.key().identity().equals(pack.indexDigest()) && hint.key().stamp().equals(key.stamp())) value = hint.data().content();
            }
            if (value == null) {
                int index = findBlock(pack, seq);
                require(index < pack.blocks().size());
                Block block = pack.blocks().get(index);
                require(seq >= block.first());
                Edit row = inline(path, key.stamp(), pack, block, meter)[(int) (seq - block.first())];
                require(row != null && digest.equals(row.digest()));
                value = row.content();
                remember(key, row, null);
                origins.put(digest, new Origin(key, row), row.weight() + 320);
            }
            require(digest.equals(value.digest()));
            return value;
        }
        throw new IllegalArgumentException("Missing Retrace Content");
    }

    Resolver bases(List<Pack> packs, List<Batch> tail) {
        return (sequence, digest) -> candidate(packs, tail, sequence, digest);
    }

    private Content candidate(List<Pack> packs, List<Batch> tail, long sequence, Digest digest) throws IOException {
        try {
            return resolve(packs, tail, sequence, digest, null, null);
        } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
            return null;
        }
    }

    Map<Digest, Long> references(List<Pack> packs, List<Batch> tail, List<Edit> edits) throws IOException {
        var found = new HashMap<Digest, Long>();
        var candidates = new HashMap<Digest, Content>();
        var stamps = new HashMap<Long, Stamp>();
        for (Edit edit : edits) {
            if (!shareable(edit)) continue;
            Content previous = candidates.putIfAbsent(edit.digest(), edit.content());
            if (previous != null) {
                require(previous.equals(edit.content()));
                continue;
            }
            Location hint = locations.get(edit.digest());
            if (hint != null && hint.base() == null && hint.data().matches(edit.content()) && valid(packs, tail, hint, stamps)) {
                found.put(edit.digest(), hint.address().seq());
                continue;
            }
            Edit origin = find(packs, tail, edit.digest(), false, stamps);
            if (origin != null) {
                require(origin.content().equals(edit.content()));
                found.put(edit.digest(), origin.seq());
            }
        }
        return found;
    }

    Edit find(List<Pack> packs, List<Batch> tail, Digest digest) throws IOException {
        return find(packs, tail, digest, true, null);
    }

    private Edit find(List<Pack> packs, List<Batch> tail, Digest digest, boolean segments, Map<Long, Stamp> stamps) throws IOException {
        Edit known = resident(packs, digest, segments, stamps);
        if (known != null) return known;
        for (Batch batch : tail) {
            int slot = batch.index().slot(digest);
            if (slot < 0) continue;
            Dependency base = batch.references().get(digest);
            if (base == null) return batch.rows().get(slot);
            if (segments && !base.digest().equals(digest)
                && available(packs, tail, base, null, stamps)) return batch.rows().get(slot);
            if (base.digest().equals(digest)) {
                Edit origin = resolveOrigin(packs, base.sequence(), digest, stamps);
                if (origin != null) return origin;
            }
        }
        return search(packs, digest, segments, stamps);
    }

    private Edit resident(List<Pack> packs, Digest digest, boolean segments, Map<Long, Stamp> stamps) throws IOException {
        Origin known = origins.get(digest);
        if (known != null) {
            int i = findPack(packs, known.row().seq());
            if (i < packs.size()) {
                Pack pack = packs.get(i);
                Key source = known.source(pack);
                if (source != null && matches(pack, source.stamp(), stamps)) return known.row();
            }
        }
        Location hint = locations.get(digest);
        if (hint != null && (segments || hint.base() == null) && stamped(packs, hint, stamps)) {
            long sequence = hint.address().seq();
            Pack pack = packs.get(findPack(packs, sequence));
            Edit row = hint.base() == null ? inlineOrigin(pack, hint.key().stamp(), sequence, digest) : sealed(packs, pack, sequence, stamps);
            if (row != null && row.digest().equals(digest)) {
                Key source = new Key(pack, hint.key().stamp(), row.seq());
                remember(source, row, hint.base());
                if (hint.base() == null) origins.put(digest, new Origin(source, row), row.weight() + 320);
                return row;
            }
        }
        return null;
    }

    private Edit search(List<Pack> packs, Digest digest, boolean segments, Map<Long, Stamp> stamps) throws IOException {
        for (Pack pack : packs) {
            if (pack.summary() != null && !pack.summary().contains(digest)) continue;
            try (Lookup lookup = new Lookup(packs, pack, new Meter(), stamps)) {
                Edit found = lookup.find(digest, segments);
                if (found != null) return found;
            }
        }
        return null;
    }

    boolean available(Cut cut, Batch batch, Edit edit) throws IOException {
        return available(cut, batch, edit, null);
    }

    private boolean available(Cut cut, Batch batch, Edit edit, Map<Long, Stamp> stamps) throws IOException {
        Dependency base = batch.references().get(edit.digest());
        return available(cut.manifest().packs(), cut.tail(), base, null, stamps);
    }

    Edit at(Cut cut, long sequence) throws IOException {
        return at(cut, sequence, null);
    }

    Edit at(Cut cut, long sequence, Map<Long, Stamp> stamps) throws IOException {
        if (sequence <= 0 || sequence > cut.sequence()) return null;
        for (Batch batch : cut.tail().reversed()) {
            if (sequence >= batch.block().first() && sequence <= batch.block().last()) {
                Edit row = batch.rows().get((int) (sequence - batch.block().first()));
                return available(cut, batch, row, stamps) ? row : null;
            }
        }
        var packs = cut.manifest().packs();
        int low = findPack(packs, sequence);
        if (low >= packs.size()) return null;
        Pack pack = packs.get(low);
        Fence fence = fences.get(sequence);
        if (fence != null && fence.key().pack() == pack.id() && fence.key().identity().equals(pack.indexDigest())
            && matches(pack, fence.key().stamp(), stamps)) {
            for (Dependency base : fence.dependencies()) if (!available(packs, List.of(), base, null, stamps)) return null;
            return fence.row();
        }
        return sealed(packs, pack, sequence, stamps);
    }

    Edit latest(Cut cut, Query query) throws IOException {
        return latest(cut, query, null);
    }

    Edit latest(Cut cut, Query query, Map<Long, Stamp> stamps) throws IOException {
        for (Batch batch : cut.tail().reversed()) {
            if (batch.block().last() < query.first()) break;
            if (batch.block().first() > query.last()) continue;
            BitSet slots = batch.index().select(query, batch.block());
            for (int i = slots.previousSetBit(slots.length()); i >= 0; i = slots.previousSetBit(i - 1)) {
                Edit edit = batch.rows().get(i);
                if (!query.matches(edit)) continue;
                if (!available(cut, batch, edit, stamps)) throw new IOException("Missing Retrace Revision");
                return edit;
            }
        }
        var packs = cut.manifest().packs();
        Scope scope = new Scope(query.world(), query.dimension());
        Meter meter = new Meter();
        for (Pack pack : packs.reversed()) {
            if (pack.last() < query.first()) break;
            if (pack.first() > query.last() || !possible(pack.summary(), query, scope, null)) continue;
            try (Lookup lookup = new Lookup(packs, pack, meter, stamps)) {
                lookup.scan(query, scope, Scan.LATEST, null);
            }
            if (meter.gap) throw new IOException("Missing Retrace Revision");
            if (!meter.hits.isEmpty()) return meter.hits.getFirst();
        }
        return null;
    }

    Result query(Cut cut, Query query, Meter meter) throws IOException {
        return query(cut, query, meter, false);
    }

    Result recent(Cut cut, Query query, Meter meter) throws IOException {
        return query(cut, query, meter, true);
    }

    Result aggregate(Cut cut, List<Query> queries, Meter meter) throws IOException {
        meter.activityScope = queries.stream().map(Query::allSequences).toList();
        return browse(cut, queries, meter, true);
    }

    Result browse(Cut cut, List<Query> queries, Meter meter, boolean reverse) throws IOException {
        var additional = queries.subList(1, queries.size()).stream().map(Region::new).toList();
        return query(cut, queries.getFirst(), meter, reverse, additional.isEmpty() ? null : new Selection(additional));
    }

    private Result query(Cut cut, Query query, Meter meter, boolean reverse) throws IOException {
        return query(cut, query, meter, reverse, null);
    }

    private Result query(Cut cut, Query query, Meter meter, boolean reverse, Selection additional) throws IOException {
        if (query.valid()) {
            Scope scope = new Scope(query.world(), query.dimension());
            for (Range gap : cut.manifest().gaps()) {
                if (gap.overlaps(query.first(), query.last())) meter.gap = true;
            }
            Map<Long, Stamp> stamps = meter.collecting() || meter.browsing ? new HashMap<>() : null;
            if (reverse) scanTail(cut, query, meter, stamps, true, additional);
            List<Pack> packs = cut.manifest().packs();
            int low = findPack(packs, query.first());
            int high = Math.min(findPack(packs, query.last()), packs.size() - 1);
            for (int i = reverse ? high : low; meter.next == 0 && i >= low && i <= high; i += reverse ? -1 : 1) {
                Pack pack = packs.get(i);
                if (pack.first() > query.last()) continue;
                boolean possible = possible(pack.summary(), query, scope, additional);
                long resume = Math.min(query.last(), pack.last());
                if (meter.collecting()) {
                    if (!meter.visitActivity(resume)) break;
                } else if ((reverse || meter.browsing) && !meter.visit(reverse, resume, pack.first(), query.first())) break;
                if (!possible) continue;
                try (Lookup lookup = new Lookup(packs, pack, meter, stamps)) {
                    lookup.scan(query, scope, reverse ? Scan.REVERSE : Scan.FORWARD, additional);
                }
            }
            if (!reverse) scanTail(cut, query, meter, stamps, false, additional);
        }
        return new Result(List.copyOf(meter.hits), meter.gap, meter.indexes, meter.bytes, meter.next, meter.gapAt);
    }

    private void scanTail(Cut cut, Query query, Meter meter, Map<Long, Stamp> stamps, boolean reverse, Selection additional) throws IOException {
        for (Batch batch : reverse ? cut.tail().reversed() : cut.tail()) {
            if (meter.next != 0) return;
            Block block = batch.block();
            if (block.first() > query.last() || block.last() < query.first()) continue;
            long resume = Math.min(query.last(), block.last());
            if (meter.collecting()) {
                if (!meter.visitActivity(resume)) return;
                ActivityFrame resident = activities.get(new ActivityKey(block));
                if (resident != null && collectSummary(resident, block, query, additional, meter, cut.manifest().packs(), cut.tail(), stamps)) continue;
            } else if (meter.browsing && !meter.visit(reverse, resume, block.first(), query.first())) return;
            var index = batch.index();
            BitSet slots = index.select(query, block);
            if (additional != null) additional.include(slots, q -> index.select(q, block));
            if (meter.collecting()) {
                if (slots.isEmpty()) continue;
                ActivityFrame frame = activity(block, null, batch.rows(), batch.references());
                if (!collectSummary(frame, block, query, additional, meter, cut.manifest().packs(), cut.tail(), stamps))
                    collectRows(batch.rows(), slots, block, query, additional, meter, cut, batch.references(), stamps);
                continue;
            }
            for (int i = reverse ? slots.previousSetBit(slots.length() - 1) : slots.nextSetBit(0);
                    i >= 0; i = reverse ? slots.previousSetBit(i - 1) : slots.nextSetBit(i + 1)) {
                Edit row = batch.rows().get(i);
                if (!matches(row, query, additional)) continue;
                if (available(cut, batch, row, stamps)) meter.accept(row);
                else meter.gap = true;
                if (meter.next != 0) return;
            }
        }
    }

    private boolean collectSummary(ActivityFrame activity, Block block, Query query, Selection additional, Meter meter,
                                   List<Pack> packs, List<Batch> tail, Map<Long, Stamp> stamps) throws IOException {
        var summary = activity.summary();
        if (summary.runs().isEmpty() || summary.until() < query.from() || summary.from() > query.until()) return true;
        if (!meter.countActivity(Math.min(query.last(), block.last()), summary.positions().length / 3)) return true;
        boolean whole = query.first() <= block.first() && block.last() <= query.last() && query.from() <= summary.from()
            && summary.until() <= query.until() && summary.tick() <= meter.tick && query.transfer() == null;
        boolean verify = packs != null && !activity.references().isEmpty();
        int[] positions = summary.positions();
        int end = positions.length;
        for (int n = summary.runs().size() - 1; n >= 0; n--) {
            var run = summary.runs().get(n);
            var site = run.site();
            for (int i = end - 3; i >= run.start(); i -= 3) {
                int x = positions[i], y = positions[i + 1], z = positions[i + 2];
                if (!query.matches(site, x, y, z) && (additional == null || !additional.matches(site, x, y, z))) continue;
                if (!whole) return false;
                if (verify) {
                    for (Dependency base : activity.references()) {
                        if (available(packs, tail, base, meter, stamps)) continue;
                        if (!tail.isEmpty()) return false;
                        meter.gap = true;
                        return true;
                    }
                    verify = false;
                }
                long sequence = summary.sequences()[i / 3];
                if (meter.collector.full()) {
                    meter.next = sequence + 1;
                    return true;
                }
                meter.collector.accept(site, x, z, summary.tick(), summary.times()[i / 3], sequence);
            }
            end = run.start();
        }
        return true;
    }

    private void collectRows(List<Edit> rows, BitSet slots, Block block, Query query, Selection additional, Meter meter,
                             Cut tail, Map<Digest, Dependency> references, Map<Long, Stamp> stamps) throws IOException {
        if (!meter.countActivity(Math.min(query.last(), block.last()), block.count())) return;
        for (int i = slots == null ? rows.size() - 1 : slots.length() - 1; i >= 0;
                i = slots == null ? i - 1 : slots.previousSetBit(i - 1)) {
            Edit edit = rows.get(i);
            if (!matches(edit, query, additional)) continue;
            RetraceActivity fact = RetraceActivity.read(edit);
            if (fact == null) continue;
            if (meter.collector.full()) {
                meter.next = edit.seq() + 1;
                return;
            }
            if (tail == null || available(tail.manifest().packs(), tail.tail(), references.get(edit.digest()), meter, stamps))
                meter.collector.accept(fact.site(), edit.x(), edit.z(), fact.tick(), edit.time(), edit.seq());
            else meter.gap = true;
        }
    }

    private record Region(Query query, Scope scope) {
        Region(Query query) { this(query, new Scope(query.world(), query.dimension())); }
    }

    private record Selection(List<Region> regions) {
        boolean possible(Summary summary) {
            for (Region region : regions) if (summary.possible(region.query(), region.scope())) return true;
            return false;
        }

        void include(BitSet slots, Function<Query, BitSet> select) {
            for (Region region : regions) slots.or(select.apply(region.query()));
        }

        boolean matches(Edit edit) {
            for (Region region : regions) if (region.query().matches(edit)) return true;
            return false;
        }

        boolean matches(RetraceActivity.Site site, int x, int y, int z) {
            for (Region region : regions) if (region.query().matches(site, x, y, z)) return true;
            return false;
        }
    }

    private static boolean possible(Summary summary, Query query, Scope scope, Selection additional) {
        return summary == null || summary.possible(query, scope) || additional != null && additional.possible(summary);
    }

    private static boolean matches(Edit edit, Query query, Selection additional) {
        return query.matches(edit) || additional != null && additional.matches(edit);
    }

    private enum Scan { FORWARD, REVERSE, LATEST }

    private final class Lookup implements AutoCloseable {
        private final List<Pack> packs;
        private final Pack pack;
        private final Meter meter;
        private final Map<Long, Stamp> stamps;
        private Stamp indexStamp;
        private Stamp packStamp;
        private FileChannel index;
        private FileChannel data;

        Lookup(List<Pack> packs, Pack pack, Meter meter, Map<Long, Stamp> stamps) {
            this.packs = packs;
            this.pack = pack;
            this.meter = meter;
            this.stamps = stamps;
        }

        private byte[] indexBytes(int offset, int length) throws IOException {
            if (index == null) {
                index = open(indexFile(pack));
                meter.indexes++;
            }
            return read(index, offset, length, meter);
        }

        private List<Entry> directory() throws IOException {
            indexStamp = stamp(-pack.id(), indexFile(pack), stamps);
            require(indexStamp.size() == pack.indexLength());
            Key key = new Key(pack, indexStamp, -1);
            List<Entry> entries = directories.get(key);
            if (entries != null) return entries;
            byte[] header = indexBytes(0, HEADER_SIZE);
            int length = ByteBuffer.wrap(header).getInt(12);
            require(length > 0 && length <= MAX_DIRECTORY && length <= pack.indexLength() - HEADER_SIZE);
            byte[] directory = indexBytes(HEADER_SIZE, length);
            require(pack.indexDigest().equals(Digest.of(ByteBuffer.allocate(HEADER_SIZE + length).put(header).put(directory).array())));
            entries = RetraceIndex.directory(header, directory, pack.blocks(), pack.indexLength());
            long cost = 192L;
            for (Entry entry : entries) cost += 48 + entry.summary().memory();
            directories.put(key, entries, Math.toIntExact(cost));
            return entries;
        }

        private Slots page(int i, Block block, Entry entry) throws IOException {
            Key key = new Key(pack, indexStamp, i);
            Slots page = pages.get(key);
            if (page == null) {
                byte[] bytes = indexBytes(entry.offset(), entry.length());
                require(Digest.of(bytes).equals(entry.digest()));
                page = new Slots(bytes, block.count(), entry.summary());
                pages.put(key, page, page.memory());
            }
            return page;
        }

        private List<Edit> rows(int i, Block block) throws IOException {
            Decoded batch = decoded(i, block);
            return batch == null ? null : batch.rows();
        }

        private Decoded decoded(int i, Block block) throws IOException {
            Key key = blockKey(block);
            Frame cached = records.get(block);
            if (cached != null && key.equals(cached.source())) {
                try {
                    return checked(packs, cached.data(), meter, stamps);
                } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
                    return null;
                }
            }
            if (data == null) data = open(packFile(pack));
            Decoded batch = load(packs, data, block, meter, key, stamps);
            if (batch == null) return null;
            Frame verified = new Frame(key, batch);
            records.put(block, verified, verified.memory());
            for (Edit row : batch.rows()) {
                fence(key, row, batch.references());
                attest(key, block, row, batch.references().get(row.digest()));
            }
            return batch;
        }

        private Key blockKey(Block block) throws IOException {
            if (packStamp == null) packStamp = packStamp(pack, stamps);
            return new Key(pack, packStamp, block.first());
        }

        private List<Entry> checkedDirectory() throws IOException {
            try {
                return directory();
            } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
                repair();
                return null;
            }
        }

        private void repair() throws IOException {
            if (index != null) {
                index.close();
                index = null;
            }
            if (stamps != null) stamps.remove(-pack.id());
            repairs.accept(pack);
        }

        private Edit origin(int i, Digest digest) throws IOException {
            try {
                Path path = packFile(pack);
                if (packStamp == null) packStamp = packStamp(pack, stamps);
                for (Edit row : inline(path, packStamp, pack, pack.blocks().get(i), meter)) {
                    if (row != null && digest.equals(row.digest())) return row;
                }
            } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
                return null;
            }
            return null;
        }

        Edit find(Digest digest, boolean segments) throws IOException {
            var entries = checkedDirectory();
            for (int i = 0; i < pack.blocks().size(); i++) {
                Block block = pack.blocks().get(i);
                if (entries != null) {
                    Entry entry = entries.get(i);
                    if (!entry.summary().contains(digest)) continue;
                    try {
                        if (page(i, block, entry).slot(digest) < 0) continue;
                    } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
                        repair();
                        entries = null;
                    }
                }
                Edit edit = origin(i, digest);
                if (edit != null) {
                    Key source = new Key(pack, packStamp, edit.seq());
                    remember(source, edit, null);
                    origins.put(digest, new Origin(source, edit), edit.weight() + 320);
                    return edit;
                }
                if (segments) {
                    Decoded frame;
                    try {
                        frame = decoded(i, block);
                    } catch (NoSuchFileException missing) {
                        continue;
                    }
                    if (frame != null) {
                        Dependency base = frame.references().get(digest);
                        if (base != null && base.digest().equals(digest)) continue;
                        for (Edit row : frame.rows()) {
                            if (!row.digest().equals(digest)) continue;
                            if (base != null) {
                                remember(new Key(pack, packStamp, row.seq()), row, base);
                                return row;
                            }
                            Key source = new Key(pack, packStamp, row.seq());
                            remember(source, row, null);
                            origins.put(digest, new Origin(source, row), row.weight() + 320);
                            return row;
                        }
                    }
                }
            }
            return null;
        }

        void scan(Query query, Scope scope, Scan scan, Selection additional) throws IOException {
            boolean collecting = meter.collecting();
            boolean checked = !collecting;
            List<Entry> entries = checked ? checkedDirectory() : null;
            List<Block> blocks = pack.blocks();
            boolean reverse = scan != Scan.FORWARD;
            int low = findBlock(pack, query.first());
            int high = Math.min(findBlock(pack, query.last()), blocks.size() - 1);
            for (int i = reverse ? high : low; meter.next == 0 && i >= low && i <= high; i += reverse ? -1 : 1) {
                Block block = blocks.get(i);
                if (block.first() > query.last()) continue;
                long resume = Math.min(query.last(), block.last());
                ActivityMiss miss = null;
                if (collecting) {
                    if (!meter.visitActivity(resume)) return;
                    if (query.first() <= block.first() && block.last() <= query.last()) {
                        miss = new ActivityMiss(block, pack.indexDigest(), meter.activityScope);
                        if (activityMisses.get(miss) != null) continue;
                    }
                    if (collectResident(block, query, additional)) continue;
                    if (!checked) {
                        if (!meter.readActivity(resume)) return;
                        entries = checkedDirectory();
                        checked = true;
                    }
                }
                Entry entry = entries == null ? null : entries.get(i);
                boolean possible = entry == null || possible(entry.summary(), query, scope, additional);
                if (!collecting && (scan == Scan.REVERSE || meter.browsing)
                        && !meter.visit(reverse, resume, block.first(), query.first())) return;
                if (!possible) {
                    if (miss != null) activityMisses.put(miss, true, 144);
                    continue;
                }
                BitSet slots = null;
                if (entry != null) {
                    try {
                        Slots indexed = collecting ? pages.get(new Key(pack, indexStamp, i)) : null;
                        if (indexed == null) {
                            if (collecting && !meter.readActivity(resume)) return;
                            indexed = page(i, block, entry);
                        }
                        slots = indexed.select(query, block);
                        if (additional != null) {
                            Slots selected = indexed;
                            additional.include(slots, q -> selected.select(q, block));
                        }
                        if (slots.isEmpty()) {
                            if (miss != null) activityMisses.put(miss, true, 144);
                            continue;
                        }
                    } catch (IllegalArgumentException | ArithmeticException | EOFException | NoSuchFileException damaged) {
                        repair();
                        entries = null;
                    }
                }
                if (!collecting && (scan == Scan.REVERSE || meter.browsing)
                        && !meter.probe(reverse, resume, block.first(), query.first())) return;
                Decoded decoded;
                try {
                    if (collecting && !meter.readActivity(resume)) return;
                    decoded = decoded(i, block);
                } catch (NoSuchFileException missing) {
                    decoded = null;
                }
                if (decoded == null) {
                    meter.gap = true;
                    continue;
                }
                List<Edit> rows = decoded.rows();
                if (collecting) {
                    ActivityFrame frame = activity(block, blockKey(block), rows, decoded.references());
                    if (!collectSummary(frame, block, query, additional, meter, null, List.of(), stamps))
                        collectRows(rows, slots, block, query, additional, meter, null, decoded.references(), stamps);
                    continue;
                }
                for (int s = reverse ? rows.size() - 1 : 0; s >= 0 && s < rows.size() && meter.next == 0; s += reverse ? -1 : 1) {
                    if (slots != null) {
                        s = reverse ? slots.previousSetBit(s) : slots.nextSetBit(s);
                        if (s < 0) break;
                    }
                    Edit edit = rows.get(s);
                    if (!matches(edit, query, additional)) continue;
                    meter.accept(edit);
                    if (scan == Scan.LATEST) return;
                }
            }
            if (entries != null && pack.summary() != null) pack.summary().learn(entries);
        }

        private boolean collectResident(Block block, Query query, Selection additional) throws IOException {
            ActivityFrame resident = activities.get(new ActivityKey(block));
            if (resident == null) return false;
            try {
                if (!blockKey(block).equals(resident.source())) return false;
                return collectSummary(resident, block, query, additional, meter, packs, List.of(), stamps);
            } catch (NoSuchFileException missing) {
                meter.gap = true;
                return true;
            }
        }

        @Override public void close() throws IOException {
            try {
                if (index != null) index.close();
            } finally {
                if (data != null) data.close();
            }
        }
    }
}
