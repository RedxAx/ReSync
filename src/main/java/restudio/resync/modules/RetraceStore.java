package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.Log;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.modules.RetraceBlocks.Batch;
import restudio.resync.modules.RetraceBlocks.Block;
import restudio.resync.modules.RetraceBlocks.Decoded;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceBlocks.Encoded;
import restudio.resync.modules.RetraceManifest.Pack;
import restudio.resync.modules.RetraceManifest.Range;
import restudio.resync.modules.RetraceManifest.Pin;
import restudio.resync.modules.RetraceManifest.Kind;
import restudio.resync.modules.RetraceManifest.RecordingPins;
import restudio.resync.modules.RetraceManifest.Root;

import java.io.IOException;
import java.io.EOFException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static restudio.resync.modules.RetraceBlocks.*;

public final class RetraceStore implements AutoCloseable {
    static final int MAX_TAIL = 32 << 20;
    static final int MAX_EDITS = 16384;
    private static final int BATCH_BYTES = 12 << 20;
    private static final int SEAL_WEIGHT = 8 << 20;
    private static final int BATCH_ROWS = MAX_EDITS / 2;
    private static final Comparator<Pin> PIN_ORDER = (a, b) -> {
        int order = Long.compare(a.range().first(), b.range().first());
        return order != 0 ? order : a.owner().compareTo(b.owner());
    };
    private static final Pattern OWNED = Pattern.compile("[1-9][0-9]*\\.(tail|manifest|pack|idx)|\\.resync-[a-f0-9-]{36}\\.tmp");

    public enum Codec { FAST, DENSE, MIXED }

    public static final class Content {
        private final byte[] bytes;
        private final Digest digest;

        public Content(byte[] payload) {
            this(payload, false);
        }

        static Content owned(byte[] payload) { return new Content(payload, true); }

        private Content(byte[] payload, boolean owned) {
            require(payload.length <= MAX_RAW - 2048);
            bytes = owned ? payload : payload.clone();
            digest = Digest.of(bytes);
        }

        private Content(byte[] payload, Digest identity) {
            bytes = payload;
            digest = identity;
        }

        static final class Handle extends WeakReference<byte[]> {
            private final Digest digest;

            Handle(Content value) {
                super(value.bytes);
                digest = value.digest;
            }

            Content content() {
                byte[] payload = get();
                return payload == null ? null : new Content(payload, digest);
            }

            boolean matches(Content value) {
                if (refersTo(value.bytes)) return true;
                byte[] live = get();
                return live != null && Arrays.equals(live, value.bytes);
            }
        }

        static final class Pool {
            private final WeakHashMap<byte[], Digest> known = new WeakHashMap<>();

            Content shared(byte[] payload) {
                require(payload.length <= MAX_RAW - 2048);
                if (known.size() >= 8192) known.clear();
                return new Content(payload, known.computeIfAbsent(payload, Digest::of));
            }
        }

        int common(int from, byte[] other, int start) {
            int length = Math.min(bytes.length - from, other.length - start);
            if (from < 0 || length <= 0) return 0;
            int mismatch = Arrays.mismatch(bytes, from, from + length, other, start, start + length);
            return mismatch < 0 ? length : mismatch;
        }

        void copyInto(int from, byte[] target, int offset, int length) {
            System.arraycopy(bytes, from, target, offset, length);
        }

        Content extend(int prefix, byte[] suffix) {
            byte[] result = new byte[prefix + suffix.length];
            System.arraycopy(bytes, 0, result, 0, prefix);
            System.arraycopy(suffix, 0, result, prefix, suffix.length);
            return owned(result);
        }

        static Content decoded(byte[] bytes, Digest verified) {
            return verified == null ? owned(bytes) : new Content(bytes, verified);
        }

        ReBit.Reader reader(int limit) { return new ReBit.Reader(bytes, limit); }
        public byte[] bytes() { return bytes.clone(); }
        void copyInto(byte[] target, int offset) { System.arraycopy(bytes, 0, target, offset, bytes.length); }
        int length() { return bytes.length; }
        Digest digest() { return digest; }
        public byte[] id() {
            return ByteBuffer.allocate(32).putLong(digest.a()).putLong(digest.b()).putLong(digest.c()).putLong(digest.d()).array();
        }

        @Override public int hashCode() { return digest.hashCode(); }
        @Override public boolean equals(Object other) {
            return other == this || other instanceof Content value && value.digest.equals(digest) && Arrays.equals(bytes, value.bytes);
        }
    }

    private static boolean validDimension(String text) {
        int len = text.length();
        if (len > MAX_DIMENSION) return false;
        int utf8 = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                utf8++;
            } else if (c < 0x800) {
                utf8 += 2;
            } else if (Character.isHighSurrogate(c)) {
                if (++i >= len || !Character.isLowSurrogate(text.charAt(i))) return false;
                utf8 += 4;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            } else {
                utf8 += 3;
            }
            if (utf8 > MAX_DIMENSION) return false;
        }
        return true;
    }

    public record Edit(long seq, long time, long world, String dimension, int x, int y, int z, long actor,
                       int action, int cause, long transfer, Content content) {
        public Edit {
            require(seq > 0 && dimension != null && validDimension(dimension) && content != null);
        }

        byte[] data() { return content.bytes; }
        Digest digest() { return content.digest; }
        int weight() { return data().length + 112 + dimension.length() * 3; }
    }

    public record Query(long first, long last, long from, long until, long world, String dimension,
                        int minX, int minY, int minZ, int maxX, int maxY, int maxZ, long actor,
                        Integer action, Integer cause, Long transfer, Content content) {
        boolean valid() {
            return first <= last && from <= until && minX <= maxX && minY <= maxY && minZ <= maxZ && dimension != null;
        }

        boolean matches(Edit e) {
            return first <= e.seq() && e.seq() <= last && from <= e.time() && e.time() <= until
                && matchesSite(e.world(), e.dimension(), e.x(), e.y(), e.z(), e.actor(), e.action(), e.cause())
                && (transfer == null || transfer == e.transfer()) && (content == null || content.equals(e.content()));
        }

        boolean matches(RetraceActivity.Site site, int x, int y, int z) {
            return matchesSite(site.world(), site.dimension(), x, y, z, site.actorKey(), site.action(), site.cause());
        }

        private boolean matchesSite(long world, String dimension, int x, int y, int z, long actor, int action, int cause) {
            return this.world == world && this.dimension.equals(dimension) && (this.actor == 0 || this.actor == actor)
                && minX <= x && x <= maxX && minY <= y && y <= maxY && minZ <= z && z <= maxZ
                && (this.action == null || this.action == action) && (this.cause == null || this.cause == cause);
        }

        Query allSequences() {
            return new Query(1, Long.MAX_VALUE, from, until, world, dimension, minX, minY, minZ, maxX, maxY, maxZ, actor, action, cause, transfer, content);
        }
    }

    public record Result(List<Edit> edits, boolean gap, long indexesOpened, long bytesRead, long next, Edit gapAt) {
        public Result(List<Edit> edits, boolean gap, long indexesOpened, long bytesRead, long next) {
            this(edits, gap, indexesOpened, bytesRead, next, null);
        }
    }

    static final class Meter {
        final List<Edit> hits = new ArrayList<>();
        final RetraceActivity.Sink collector;
        final long tick;
        List<Query> activityScope;
        long indexes, bytes;
        boolean gap;
        Edit gapAt;
        boolean browsing, reverse, hideSpread;
        Predicate<Edit> matches, excludeGap, visitor;
        int limit = Integer.MAX_VALUE;
        long remaining = Long.MAX_VALUE;
        long next;
        private int reverseProbes;
        private int activityVisits = 8192;
        private int activityWork = 262144;
        private int activityReads = 1536;
        private UUID authority, player;

        Meter() { this(null, 0); }

        Meter(RetraceActivity.Sink collector, long tick) {
            this.collector = collector;
            this.tick = tick;
            reverseProbes = 64;
        }

        boolean collecting() { return collector != null; }

        void accept(Edit edit) {
            if (next != 0) return;
            if (visitor != null) {
                if (--limit < 0 || (remaining -= edit.weight()) < 0 || !visitor.test(edit)) next = edit.seq();
                return;
            }
            if (browsing) {
                RetraceActivity activity = RetraceActivity.read(edit);
                if (activity == null) return;
                var site = activity.site();
                if (site.gap() || activity.tick() > tick) {
                    if (site.gap() && excludeGap != null && excludeGap.test(edit)) return;
                    gap = true;
                    if (gapAt == null) gapAt = edit;
                    return;
                }
                if (hideSpread && site.spread()) return;
                if (authority != null && !RetraceActivity.player(site.actor(), authority) || player != null && !player.equals(site.actor())) return;
                if (matches != null && !matches.test(edit)) return;
            }
            if (hits.size() == limit || edit.weight() > remaining) {
                if (hits.isEmpty()) throw new IllegalArgumentException("Retrace Row Exceeds Page Budget");
                next = reverse ? edit.seq() + 1 : hits.getLast().seq();
                return;
            }
            remaining -= edit.weight();
            hits.add(edit);
        }

        boolean visitActivity(long last) {
            if (activityVisits-- > 0) return true;
            next = last + 1;
            return false;
        }

        boolean countActivity(long last, int units) {
            if (activityWork >= units) {
                activityWork -= units;
                return true;
            }
            next = last + 1;
            return false;
        }

        boolean readActivity(long last) {
            if (activityReads-- > 0 && bytes < (12 << 20)) return true;
            next = last + 1;
            return false;
        }

        boolean visit(boolean backwards, long last, long start, long first) {
            if (activityVisits-- > 0 && bytes < (16 << 20)) return true;
            next = backwards ? last + 1 : Math.max(first, start) - 1;
            return false;
        }

        boolean probe(boolean backwards, long last, long start, long first) {
            if (reverseProbes-- > 0) return true;
            next = backwards ? last + 1 : Math.max(first, start) - 1;
            return false;
        }
    }

    record Cut(RetraceManifest manifest, Digest identity, long sequence, int length, int weight, List<Batch> tail, byte[] additions) {
        Cut { tail = List.copyOf(tail); }

        Cut(RetraceManifest manifest, Digest identity, long sequence, int length, int weight, List<Batch> tail) {
            this(manifest, identity, sequence, length, weight, tail, new byte[0]);
        }

        Root root() { return new Root(manifest.generation(), sequence, length, identity, tail.stream().map(Batch::block).toList(), additions); }
    }

    private record Lease(RetraceManifest manifest, int count) {}
    private final Path folder;
    private final Codec codec;
    private final RetraceReader reader;
    private final Anchors anchors = new Anchors();
    private final FileChannel lockFile;
    private final FileLock lock;
    private final Map<Long, Lease> readers = new HashMap<>();
    private final HashSet<String> retired = new HashSet<>();
    private Consumer<String> hook = point -> {};
    private volatile Cut current;
    private volatile boolean closed;
    private volatile boolean uncertain;
    private long reservedUntil;
    private int rewriting;
    private long pruningFloor;
    private boolean releasedPins;
    private Map<UUID, Long> charges;
    private List<Pin> sortedPins = List.of();
    private List<Pin> pinSource = List.of();
    private FileChannel tailChannel;
    private Path tailFile;
    private Object tailKey;

    public RetraceStore(Path path, Codec codec, Consumer<String> hook) throws IOException {
        this.codec = Objects.requireNonNull(codec);
        folder = MigrationPaths.requirePath(path, "history");
        Files.createDirectories(folder);
        MigrationPaths.requireDirectory(folder, "history");
        reader = new RetraceReader(folder, this::repairIndex);
        lockFile = FileChannel.open(folder.resolve("writer.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            try {
                lock = lockFile.tryLock();
            } catch (OverlappingFileLockException busy) {
                throw new IOException("Retrace Writer Already Open", busy);
            }
            if (lock == null) throw new IOException("Retrace Writer Already Open");
            recover();
            if (hook != null) this.hook = hook;
        } catch (Throwable failure) {
            lockFile.close();
            throw failure;
        }
    }

    private final Set<Long> repairing = ConcurrentHashMap.newKeySet();
    private Executor repairs = Runnable::run;

    void repairs(Executor writer) { repairs = writer; }

    private void repairIndex(Pack pack) {
        if (!repairing.add(pack.id())) return;
        try {
            repairs.execute(() -> {
                try {
                    if (closed || uncertain) return;
                    List<Pack> packs = active().manifest().packs();
                    int index = RetraceReader.findPack(packs, pack.first());
                    if (index < packs.size() && packs.get(index).id() == pack.id()) reader.rebuild(packs, pack);
                } catch (IOException | RuntimeException damaged) {
                    Log.error("History Index Repair Failed", damaged);
                } finally {
                    repairing.remove(pack.id());
                }
            });
        } catch (RejectedExecutionException busy) {
            repairing.remove(pack.id());
        }
    }

    private void recover() throws IOException {
        Path root = folder.resolve("root");
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
            try (var files = Files.list(folder)) {
                if (files.anyMatch(p -> {
                    String name = p.getFileName().toString();
                    return OWNED.matcher(name).matches() && !name.startsWith(".") && !name.equals("1.manifest") && !name.equals("1.tail");
                })) throw new IOException("Missing Retrace Root");
            }
            Path initial = folder.resolve("1.tail");
            if (Files.exists(initial) && Files.size(initial) != 0) throw new IOException("Missing Retrace Root");
            var manifest = new RetraceManifest(1, 1, 2, 0, 1, List.of(), List.of(), List.of());
            AtomicFiles.write(initial, new byte[0]);
            var initialManifest = manifest.save(null, null);
            manifest = initialManifest.manifest();
            AtomicFiles.write(folder.resolve(manifest.file()), initialManifest.bytes());
            current = new Cut(manifest, initialManifest.identity(), 0, 0, 0, List.of());
            AtomicFiles.writeRetryingReplace(root, current.root().encode());
            sweep(manifest);
            return;
        }
        Root published = Root.load(root);
        RetraceManifest manifest = RetraceManifest.load(folder.resolve(published.generation() + ".manifest"), published);
        sweep(manifest);

        Path path = folder.resolve(manifest.tailFile());
        byte[] bytes;
        try (FileChannel tail = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (tail.size() > published.length()) {
                tail.truncate(published.length());
                tail.force(true);
            }
            bytes = read(tail, 0, (int) tail.size(), null);
        } catch (NoSuchFileException missing) {
            bytes = new byte[0];
            if (published.length() == 0) AtomicFiles.writeNew(path, bytes);
        }
        var batches = new ArrayList<Batch>();
        List<Range> gaps = new ArrayList<>(manifest.gaps());
        int weight = 0;
        long last = manifest.sealed();
        require(published.sequence() - last <= MAX_EDITS);
        for (Block block : published.blocks()) {
            require(block.first() == last + 1);
            last = block.last();
            int end = block.offset() + block.length();
            try {
                require(end <= bytes.length);
                Batch batch = decode(Arrays.copyOfRange(bytes, block.offset(), end), block,
                    (seq, digest) -> reader.resolve(manifest.packs(), batches, seq, digest, null)).indexed();
                for (Edit edit : batch.rows()) weight = Math.addExact(weight, edit.weight());
                require(weight <= BATCH_BYTES * 2);
                batches.add(batch);
            } catch (IllegalArgumentException | ArithmeticException | NoSuchFileException | EOFException damaged) {
                gaps.add(new Range(block.first(), block.last()));
            }
        }
        require(last == published.sequence());
        current = new Cut(manifest, published.manifest(), published.sequence(), published.length(), weight, batches, published.additions());
        if (gaps.size() != manifest.gaps().size()) {
            quarantine(path);
            try (Stage stage = new Stage(Long.MAX_VALUE)) {
                stage.packs.addAll(manifest.packs());
                stage.gaps.addAll(gaps);
                for (Batch batch : batches) stage.add(batch.rows());
                stage.finish(false);
            }
        }
    }

    private void sweep(RetraceManifest manifest) throws IOException {
        var live = new HashSet<String>();
        include(live, manifest);
        try (var files = Files.list(folder)) {
            for (Path path : files.toList()) {
                String name = path.getFileName().toString();
                if (OWNED.matcher(name).matches() && !live.contains(name)) Files.deleteIfExists(path);
            }
        }
    }

    private static void include(HashSet<String> live, RetraceManifest manifest) {
        manifest.files(live);
        live.add(manifest.tailFile());
        for (Pack pack : manifest.packs()) {
            live.add(pack.file());
            live.add(pack.index());
        }
    }

    private void quarantine(Path path) throws IOException {
        Path evidence = folder.resolve(path.getFileName() + ".bad");
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.notExists(evidence, LinkOption.NOFOLLOW_LINKS)) Files.createLink(evidence, path);
    }

    private Cut active() {
        if (closed || uncertain) throw new IllegalStateException("Retrace Store Closed Or Requires Recovery");
        return current;
    }

    public synchronized void append(List<Edit> batch) throws IOException {
        append(batch, null);
    }

    synchronized void record(List<Edit> batch, UUID owner, long first, List<Range> dependencies, List<Range> terrain) throws IOException {
        require(!batch.isEmpty() && pinned(owner) == null);
        Range page = new Range(first, batch.getLast().seq());
        append(batch, new RecordingPins(owner, page, RetraceManifest.union(dependencies), RetraceManifest.union(terrain)));
    }

    private void append(List<Edit> batch, RecordingPins recording) throws IOException {
        Cut old = active();
        List<Edit> edits = List.copyOf(batch);
        if (edits.isEmpty()) return;
        require(edits.size() <= BATCH_ROWS);
        long seq = old.sequence();
        int weight = 0;
        for (Edit edit : edits) {
            require(seq < Long.MAX_VALUE && edit.seq() == ++seq);
            weight += edit.weight();
            require(weight <= BATCH_BYTES);
        }
        List<Pack> packs = old.manifest().packs();
        var available = packs.subList(rewriting, packs.size());
        var origins = reader.references(available, old.tail(), edits);
        List<Encoded> frames = encode(edits, old.length(), codec == Codec.DENSE, origins, anchors,
            reader.bases(available, old.tail()), null);
        var tail = new ArrayList<>(old.tail());
        int length = old.length();
        for (Encoded frame : frames) {
            tail.add(frame.batch());
            length += frame.bytes().length;
        }
        RetraceManifest manifest = old.manifest();
        byte[] additions = old.additions();
        if (recording != null) {
            manifest = manifest.recording(recording);
            additions = recording.append(additions);
        }
        Cut next = new Cut(manifest, old.identity(), seq, length, old.weight() + weight, tail, additions);
        require(length <= MAX_TAIL);
        try {
            writeTail(old, frames, length);
            if (tail.size() >= 128 || next.weight() >= SEAL_WEIGHT || seq - manifest.sealed() >= BATCH_ROWS || additions.length > Root.MAX_ADDITIONS) seal(next);
            else publish(next, List.of(), next.root().encode());
        } catch (Throwable failure) {
            closeTail();
            uncertain = true;
            throw failure;
        }
    }

    private FileChannel tailChannel(String name) throws IOException {
        Path path = folder.resolve(name);
        if (tailChannel != null && tailChannel.isOpen() && path.equals(tailFile)) return tailChannel;
        closeTail();
        Object key = RetraceReader.Stamp.of(path).file();
        FileChannel opened = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        tailChannel = opened;
        tailFile = path;
        tailKey = key;
        return opened;
    }

    private void closeTail() {
        FileChannel channel = tailChannel;
        tailChannel = null;
        tailFile = null;
        tailKey = null;
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void writeTail(Cut old, List<Encoded> frames, int length) throws IOException {
        FileChannel file = tailChannel(old.manifest().tailFile());
        if (file.size() != old.length()) {
            closeTail();
            throw new IOException("Retrace Tail Changed");
        }
        file.position(old.length());
        for (Encoded frame : frames) {
            ByteBuffer buffer = ByteBuffer.wrap(frame.bytes());
            while (buffer.hasRemaining()) if (file.write(buffer) <= 0) throw new IOException("Retrace Append Stalled");
        }
        hook.accept("append");
        file.force(true);
        hook.accept("force");
        var stamp = RetraceReader.Stamp.of(tailFile);
        if (stamp.size() != length || !Objects.equals(stamp.file(), tailKey)) throw new IOException("Retrace Tail Changed");
        if (tailKey == null) closeTail();
    }

    public synchronized void seal() throws IOException {
        Cut old = active();
        if (!old.tail().isEmpty()) seal(old);
    }

    private void seal(Cut cut) throws IOException {
        closeTail();
        try (Stage stage = new Stage(Long.MAX_VALUE)) {
            stage.packs.addAll(cut.manifest().packs());
            stage.gaps.addAll(cut.manifest().gaps());
            stage.seal(cut);
            stage.finish(false, cut.sequence(), cut.manifest().pins());
        }
    }

    public synchronized void pin(long first, long last) throws IOException {
        pin(UUID.randomUUID(), first, last);
    }

    public synchronized void pin(UUID owner, long first, long last) throws IOException {
        RetraceManifest manifest = active().manifest();
        var pins = new ArrayList<>(manifest.pins());
        Pin added = new Pin(Objects.requireNonNull(owner), new Range(first, last));
        for (Pin pin : pins) {
            if (owner.equals(pin.owner())) {
                require(pin.equals(added));
                return;
            }
        }
        pins.add(added);
        retain(pins, manifest.threshold());
    }

    synchronized Set<UUID> repairs() {
        var ids = new HashSet<UUID>();
        for (Pin pin : active().manifest().pins()) if (pin.kind() == Kind.REPAIR) ids.add(pin.owner());
        return ids;
    }

    synchronized void repair(UUID owner, List<Range> ranges) throws IOException {
        var manifest = active().manifest();
        var pins = new ArrayList<>(manifest.pins());
        boolean removed = pins.removeIf(pin -> pin.kind() == Kind.REPAIR && pin.owner().equals(owner));
        if (ranges.isEmpty() && !removed) return;
        for (Range range : RetraceManifest.union(ranges)) pins.add(new Pin(owner, range, Kind.REPAIR));
        retain(pins, manifest.threshold());
    }

    synchronized void reconcile(Set<UUID> owners) throws IOException {
        RetraceManifest manifest = active().manifest();
        var pins = new ArrayList<>(manifest.pins());
        if (pins.removeIf(pin -> pin.kind().recording() && !owners.contains(pin.owner()))) {
            retain(pins, manifest.threshold());
        }
    }

    synchronized Range pinned(UUID owner) {
        for (Pin pin : active().manifest().pins()) if (pin.kind() == Kind.RECORDING && pin.owner().equals(owner)) return pin.range();
        return null;
    }

    synchronized void releaseRecordings(Set<UUID> owners) throws IOException {
        RetraceManifest manifest = active().manifest();
        var pins = new ArrayList<>(manifest.pins());
        if (pins.removeIf(pin -> pin.kind().recording() && owners.contains(pin.owner()))) {
            retain(pins, manifest.threshold());
        }
    }

    private List<Pin> orderedPins(List<Pin> currentPins) {
        if (currentPins == pinSource) return sortedPins;
        int prev = pinSource.size();
        if (prev > 0 && currentPins.size() >= prev) {
            var added = new ArrayList<Pin>(currentPins.size() - prev);
            for (int i = prev; i < currentPins.size(); i++) {
                Pin pin = currentPins.get(i);
                if (pin.kind() == Kind.RECORDING || pin.kind() == Kind.TERRAIN) added.add(pin);
            }
            if (added.isEmpty()) {
                pinSource = currentPins;
                return sortedPins;
            }
            added.sort(PIN_ORDER);
            var merged = new ArrayList<Pin>(sortedPins.size() + added.size());
            int a = 0, b = 0;
            while (a < sortedPins.size() && b < added.size()) {
                if (PIN_ORDER.compare(sortedPins.get(a), added.get(b)) <= 0) merged.add(sortedPins.get(a++));
                else merged.add(added.get(b++));
            }
            while (a < sortedPins.size()) merged.add(sortedPins.get(a++));
            while (b < added.size()) merged.add(added.get(b++));
            sortedPins = merged;
            pinSource = currentPins;
            return sortedPins;
        }
        var ordered = new ArrayList<Pin>(currentPins.size());
        for (Pin pin : currentPins) {
            if (pin.kind() == Kind.RECORDING || pin.kind() == Kind.TERRAIN) ordered.add(pin);
        }
        ordered.sort(PIN_ORDER);
        sortedPins = ordered;
        pinSource = currentPins;
        return sortedPins;
    }

    synchronized Map<UUID, Long> charges() {
        Cut cut = active();
        if (charges != null) return charges;
        List<Pin> ordered = orderedPins(cut.manifest().pins());
        if (ordered.isEmpty()) return charges = Map.of();
        var totals = new HashMap<UUID, long[]>();
        for (Pin pin : ordered) totals.computeIfAbsent(pin.owner(), ignored -> new long[1]);
        int index = 0;
        for (Pack pack : cut.manifest().packs()) {
            if (index == ordered.size()) break;
            if (pack.last() < ordered.get(index).range().first()) continue;
            List<Block> blocks = pack.blocks();
            int b = 0;
            if (blocks.size() > 8 && blocks.get(0).last() < ordered.get(index).range().first()) {
                long target = ordered.get(index).range().first();
                int lo = 0, hi = blocks.size();
                while (lo < hi) {
                    int mid = (lo + hi) >>> 1;
                    if (blocks.get(mid).last() < target) lo = mid + 1;
                    else hi = mid;
                }
                b = lo;
            }
            for (; b < blocks.size() && index < ordered.size(); b++) {
                Block block = blocks.get(b);
                if (block.last() < ordered.get(index).range().first()) continue;
                index = charge(block, ordered, index, totals);
            }
        }
        for (Batch batch : cut.tail()) {
            if (index == ordered.size()) break;
            index = charge(batch.block(), ordered, index, totals);
        }
        var result = new HashMap<UUID, Long>(totals.size() * 2);
        totals.forEach((owner, sum) -> result.put(owner, sum[0]));
        charges = Map.copyOf(result);
        return charges;
    }

    private static int charge(Block block, List<Pin> ordered, int index, Map<UUID, long[]> totals) {
        long cursor = block.first();
        while (cursor <= block.last() && index < ordered.size()) {
            Pin pin = ordered.get(index);
            if (pin.range().last() < cursor) {
                index++;
                continue;
            }
            if (pin.range().first() > block.last()) break;
            long start = Math.max(pin.range().first(), cursor) - block.first();
            long end = Math.min(pin.range().last(), block.last()) - block.first() + 1;
            long bytes = end * block.length() / block.count() - start * block.length() / block.count();
            totals.get(pin.owner())[0] += bytes;
            if (end == block.count()) break;
            cursor = block.first() + end;
            index++;
        }
        return index;
    }

    public synchronized void unpin(long first, long last) throws IOException {
        Range range = new Range(first, last);
        for (Pin pin : active().manifest().pins()) {
            if (pin.kind() == Kind.EXTERNAL && pin.range().equals(range)) {
                unpin(pin.owner());
                return;
            }
        }
    }

    public synchronized void unpin(UUID owner) throws IOException {
        RetraceManifest manifest = active().manifest();
        var pins = new ArrayList<>(manifest.pins());
        if (pins.removeIf(pin -> pin.kind() == Kind.EXTERNAL && pin.owner().equals(owner))) {
            retain(pins, manifest.threshold());
        }
    }

    public synchronized void expireBefore(long first) throws IOException {
        RetraceManifest manifest = active().manifest();
        require(first >= 0);
        if (first > manifest.threshold()) retain(manifest.pins(), first);
    }

    private void retain(List<Pin> pins, long first) throws IOException {
        Cut old = active();
        RetraceManifest m = old.manifest();
        if (first > 1 && !m.pins().isEmpty()) {
            var retained = new HashSet<>(pins);
            if (m.pins().stream().anyMatch(pin -> pin.range().first() < first && !retained.contains(pin))) releasedPins = true;
        }
        var manifest = new RetraceManifest(m.generation() + 1, m.tail(), m.next(), m.sealed(), first, pins, m.gaps(), m.packs(),
            first > m.threshold() || releasedPins ? 0 : m.coldThrough());
        try (Stage stage = new Stage(Long.MAX_VALUE)) {
            var obsolete = new ArrayList<String>();
            var saved = stage.metadata(manifest, old, false, obsolete);
            pinSource = List.of();
            sortedPins = List.of();
            stage.commit(new Cut(saved.manifest(), saved.identity(), old.sequence(), old.length(), old.weight(), old.tail()), obsolete);
        }
    }

    record Usage(long bytes, long hot, long first) {}

    synchronized Usage usage(long cutoff, long maxBytes) throws IOException {
        Cut source = active();
        var manifest = source.manifest();
        long bytes = manifest.chain().bytes() + Files.size(folder.resolve("root")) + source.length();
        long hot = source.length();
        long first = manifest.threshold();
        for (Pack pack : manifest.packs().reversed()) {
            var end = pack.blocks().getLast();
            long size = (long) end.offset() + end.length() + pack.indexLength();
            bytes += size;
            if (pack.last() > manifest.coldThrough()) hot += size;
            if (bytes > maxBytes || pack.summary() != null && pack.summary().until() < cutoff) first = Math.max(first, pack.last() + 1);
        }
        return new Usage(bytes, hot, first);
    }

    synchronized long threshold() { return active().manifest().threshold(); }

    synchronized long writeFloor() { return Math.max(threshold(), pruningFloor); }

    synchronized boolean needsPrune() { return releasedPins; }

    boolean cool(long temporaryBytes, long first) throws IOException {
        return cool(temporaryBytes, first, null);
    }

    boolean cool(long temporaryBytes, long first, Runnable cooperate) throws IOException {
        Stage stage;
        View lease;
        long reuse;
        boolean pruning;
        synchronized (this) {
            if (reservedUntil != 0 || temporaryBytes < 32) return false;
            seal();
            Cut cut = active();
            var before = cut.manifest();
            if (before.packs().isEmpty()) return false;
            first = Math.max(before.threshold(), Math.min(first, cut.sequence() + 1));
            reuse = first == before.threshold() && !releasedPins ? before.coldThrough() : 0;
            stage = new Stage(temporaryBytes, first);
            stage.cooperate = cooperate;
            lease = view();
            reservedUntil = Math.addExact(before.next(), cut.sequence() + 1);
            rewriting = before.packs().size();
            pruningFloor = first;
            pruning = releasedPins;
            releasedPins = false;
        }
        try (lease; stage) {
            rewrite(stage, reuse);
            stage.flush();
            synchronized (this) {
                Cut live = active();
                var latest = live.manifest();
                var before = stage.before;
                if (latest.threshold() != before.threshold() || latest.packs().size() < rewriting
                        || !latest.packs().subList(0, rewriting).equals(before.packs())) return false;
                for (Pin pin : latest.pins()) {
                    if (pin.range().first() >= first) continue;
                    if (!stage.covers(pin.range().first(), Math.min(pin.range().last(), first - 1))) return false;
                }
                if (first > before.threshold() && !latest.pins().equals(before.pins())) {
                    var retained = new HashSet<>(latest.pins());
                    for (Pin pin : before.pins()) {
                        if (pin.range().first() < first && !retained.contains(pin)) {
                            releasedPins = true;
                            break;
                        }
                    }
                }
                stage.packs.addAll(latest.packs().subList(rewriting, latest.packs().size()));
                var manifest = new RetraceManifest(latest.generation() + 1, latest.tail(), Math.max(latest.next(), stage.next),
                    latest.sealed(), first, latest.pins(), stage.gaps, stage.packs, releasedPins && first > 1 ? 0 : before.sealed());
                var obsolete = new ArrayList<String>();
                var saved = stage.metadata(manifest, live, true, obsolete);
                var cut = new Cut(saved.manifest(), saved.identity(), live.sequence(), live.length(), live.weight(), live.tail());
                byte[] root = cut.root().encode();
                if (stage.remaining < root.length) throw new Quota();
                for (Pack pack : before.packs()) if (pack.last() > reuse) {
                    obsolete.add(pack.file());
                    obsolete.add(pack.index());
                }
                stage.publishing = true;
                pinSource = List.of();
                sortedPins = List.of();
                publish(cut, obsolete, root);
                rewriting = 0;
                return true;
            }
        } catch (Quota exhausted) {
            if (exhausted.getSuppressed().length != 0) throw exhausted;
            return false;
        } finally {
            synchronized (this) {
                rewriting = 0;
                reservedUntil = 0;
                pruningFloor = 0;
                if (!stage.publishing && (pruning || first > stage.before.threshold())) releasedPins = true;
            }
        }
    }

    public synchronized boolean compact(long temporaryBytes) throws IOException {
        if (temporaryBytes < 32 || reservedUntil != 0) return false;
        try (Stage stage = new Stage(temporaryBytes)) {
            rewrite(stage, 0);
            stage.finish(true);
            return true;
        } catch (Quota exhausted) {
            if (exhausted.getSuppressed().length != 0) throw exhausted;
            return false;
        }
    }

    private void rewrite(Stage stage, long reuseThrough) throws IOException {
        Cut source = stage.source;
        stage.pinnedRanges = RetraceManifest.union(source.manifest().pins().stream().map(Pin::range).toList());
        if (stage.threshold > 1 && reuseThrough < stage.threshold - 1) {
            stage.pinnedRanges = RetraceRetention.retained(stage.pinnedRanges, stage.threshold, source, reader, folder, stage.cooperate);
        }
        for (Range gap : source.manifest().gaps()) stage.retainGap(gap);
        for (Pack pack : source.manifest().packs()) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Retrace Maintenance Interrupted");
            if (pack.last() <= reuseThrough) {
                stage.packs.add(pack);
                continue;
            }
            if (!stage.intersects(pack.first(), pack.last())) continue;
            Path path = folder.resolve(pack.file());
            boolean damaged = false;
            FileChannel input;
            try {
                input = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                for (Block block : pack.blocks()) stage.retainGap(new Range(block.first(), block.last()));
                continue;
            }
            try (input) {
                for (Block block : pack.blocks()) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Retrace Maintenance Interrupted");
                    if (!stage.intersects(block.first(), block.last())) continue;
                    if (stage.cooperate != null) stage.cooperate.run();
                    Decoded batch = reader.load(source.manifest().packs(), input, block, null);
                    if (batch == null) {
                        damaged = true;
                        stage.retainGap(new Range(block.first(), block.last()));
                    } else stage.retainRows(batch.rows());
                }
            }
            if (damaged) quarantine(path);
        }
        for (Batch batch : source.tail()) {
            if (batch.references().isEmpty()) stage.retainRows(batch.rows());
            else for (Edit row : batch.rows()) {
                if (reader.available(source, batch, row)) stage.retainRows(List.of(row));
                else stage.retainGap(new Range(row.seq(), row.seq()));
            }
        }
    }

    private static final class Quota extends IOException {}

    private final class Stage implements AutoCloseable {
        private final Cut source = current;
        private final RetraceManifest before = source.manifest();
        private final List<String> staged = new ArrayList<>();
        private final List<Edit> buffer = new ArrayList<>();
        private final List<Pack> packs = new ArrayList<>();
        private final List<Range> gaps = new ArrayList<>();
        private List<Range> pinnedRanges;
        private long remaining;
        private long next = Math.max(before.next(), reservedUntil);
        private final long threshold;
        private int weight;
        private boolean publishing;
        private Runnable cooperate;
        private final Anchors retained = new Anchors();

        Stage(long quota) { this(quota, current.manifest().threshold()); }

        Stage(long quota, long first) {
            remaining = quota;
            threshold = first;
        }

        private int candidate(long first) {
            int low = 0, high = pinnedRanges.size();
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (pinnedRanges.get(mid).last() < first) low = mid + 1;
                else high = mid;
            }
            return low;
        }

        boolean intersects(long first, long last) {
            if (last >= threshold) return true;
            int low = candidate(first);
            return low < pinnedRanges.size() && pinnedRanges.get(low).first() <= last;
        }

        boolean covers(long first, long last) {
            int low = candidate(first);
            return low < pinnedRanges.size() && pinnedRanges.get(low).first() <= first && pinnedRanges.get(low).last() >= last;
        }

        void retainGap(Range range) {
            if (range.last() >= threshold) gaps.add(new Range(Math.max(range.first(), threshold), range.last()));
            for (Range pin : pinnedRanges) {
                if (pin.first() > range.last() || pin.first() >= threshold) break;
                long first = Math.max(range.first(), pin.first());
                long last = Math.min(threshold - 1, Math.min(range.last(), pin.last()));
                if (first <= last) gaps.add(new Range(first, last));
            }
        }

        void retainRows(List<Edit> rows) throws IOException {
            for (Edit edit : rows) {
                if (edit.seq() < threshold && !covers(edit.seq(), edit.seq())) continue;
                if (RetraceDelta.patch(edit) && edit.actor() < threshold) {
                    Edit base = reader.at(source, edit.actor());
                    try {
                        edit = RetraceDelta.expand(edit, base);
                    } catch (IOException damaged) {
                        retainGap(new Range(edit.seq(), edit.seq()));
                        continue;
                    }
                }
                add(edit);
            }
        }

        void add(List<Edit> rows) throws IOException {
            for (Edit edit : rows) add(edit);
        }

        private void add(Edit edit) throws IOException {
            if (buffer.size() >= BATCH_ROWS || weight + edit.weight() > BATCH_BYTES) flush();
            buffer.add(edit);
            weight += edit.weight();
        }

        private void flush() throws IOException {
            if (buffer.isEmpty()) return;
            List<Encoded> frames = encode(buffer, 0, codec != Codec.FAST, reader.references(packs, List.of(), buffer),
                retained, reader.bases(packs, List.of()), cooperate);
            Block last = frames.getLast().batch().block();
            int length = Math.addExact(last.offset(), last.length());
            if (length > remaining) throw new Quota();
            var bytes = new byte[length];
            var batches = new ArrayList<Batch>(frames.size());
            for (Encoded frame : frames) {
                System.arraycopy(frame.bytes(), 0, bytes, frame.batch().block().offset(), frame.bytes().length);
                batches.add(frame.batch());
            }
            Pack pack = index(batches);
            write(pack.file(), bytes);
            reader.stage(batches);
            reader.rebind(pack, batches);
            buffer.clear();
            weight = 0;
        }

        void seal(Cut cut) throws IOException {
            Pack pack = index(cut.tail());
            Path tail = folder.resolve(before.tailFile());
            Path target = folder.resolve(pack.file());
            boolean linked;
            try {
                Files.createLink(target, tail);
                staged.add(pack.file());
                linked = true;
            } catch (IOException | UnsupportedOperationException unavailable) {
                linked = false;
            }
            Path sourceFile = linked ? target : tail;
            var stamp = RetraceReader.Stamp.of(sourceFile);
            require(stamp.size() == cut.length());
            if (!linked && cut.length() > remaining) throw new Quota();
            try (FileChannel file = FileChannel.open(sourceFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 FileChannel copy = linked ? null : FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 Input input = input()) {
                if (copy != null) {
                    staged.add(pack.file());
                    remaining -= cut.length();
                }
                int offset = 0;
                for (Block block : pack.blocks()) {
                    require(offset == block.offset());
                    byte[] bytes = input.read(file, block, null);
                    require(Digest.of(bytes, 0, block.length()).equals(block.digest()));
                    if (copy != null) {
                        var buffer = ByteBuffer.wrap(bytes, 0, block.length());
                        while (buffer.hasRemaining()) if (copy.write(buffer) <= 0) throw new IOException("Incomplete Retrace Pack");
                    }
                    offset = Math.addExact(offset, block.length());
                }
                require(offset == cut.length() && stamp.matches(sourceFile));
                if (copy != null) copy.force(true);
            }
            if (linked) reader.verified(pack, stamp, cut.tail());
            else reader.stage(cut.tail());
        }

        private Pack index(List<Batch> batches) throws IOException {
            var built = RetraceIndex.build(batches);
            Pack pack = new Pack(next++, built.bytes().length, RetraceReader.directoryDigest(built.bytes()), batches.stream().map(Batch::block).toList(), built.summary());
            write(pack.index(), built.bytes());
            packs.add(pack);
            return pack;
        }

        void write(String name, byte[] bytes) throws IOException {
            if (remaining < bytes.length) throw new Quota();
            remaining -= bytes.length;
            AtomicFiles.writeNew(folder.resolve(name), bytes);
            staged.add(name);
        }

        RetraceManifest.Saved metadata(RetraceManifest manifest, Cut parent, boolean replace, List<String> obsolete) throws IOException {
            var saved = manifest.save(replace ? null : parent.manifest(), parent.identity());
            write(manifest.file(), saved.bytes());
            if (saved.manifest().chain().first() == manifest.generation()) parent.manifest().files(obsolete);
            return saved;
        }

        void finish(boolean replace) throws IOException { finish(replace, source.sequence(), before.pins()); }

        void finish(boolean replace, long sequence, List<Pin> pins) throws IOException {
            closeTail();
            flush();
            var manifest = new RetraceManifest(before.generation() + 1, next, next + 1, sequence, before.threshold(), pins, gaps, packs, replace ? sequence : before.coldThrough());
            write(manifest.tailFile(), new byte[0]);
            List<String> obsolete = new ArrayList<>();
            var saved = metadata(manifest, source, replace, obsolete);
            obsolete.add(before.tailFile());
            if (replace) {
                for (Pack pack : before.packs()) {
                    obsolete.add(pack.file());
                    obsolete.add(pack.index());
                }
            }
            commit(new Cut(saved.manifest(), saved.identity(), sequence, 0, 0, List.of()), obsolete);
        }

        void commit(Cut cut, List<String> obsolete) throws IOException {
            byte[] root = cut.root().encode();
            if (remaining < root.length) throw new Quota();
            if (current != source) throw new IOException("Retrace Roots Changed");
            publishing = true;
            publish(cut, obsolete, root);
        }

        @Override public void close() throws IOException {
            if (!publishing) for (String file : staged) Files.deleteIfExists(folder.resolve(file));
        }
    }

    private void publish(Cut next, List<String> obsolete, byte[] root) throws IOException {
        try {
            AtomicFiles.writeRetryingReplace(folder.resolve("root"), root);
            synchronized (readers) {
                if (current.manifest() != next.manifest()) charges = null;
                current = next;
                hook.accept("publish");
                if (!obsolete.isEmpty()) {
                    retired.addAll(obsolete);
                    reclaim();
                }
            }
        } catch (Throwable failure) {
            uncertain = true;
            throw failure;
        }
    }

    private void reclaim() throws IOException {
        if (retired.isEmpty()) return;
        var live = new HashSet<String>();
        for (Lease lease : readers.values()) include(live, lease.manifest());
        var iterator = retired.iterator();
        while (iterator.hasNext()) {
            String name = iterator.next();
            if (live.contains(name)) continue;
            hook.accept("reclaim");
            Files.deleteIfExists(folder.resolve(name));
            iterator.remove();
        }
    }

    public View view() {
        synchronized (readers) {
            Cut cut = active();
            readers.merge(cut.manifest().generation(), new Lease(cut.manifest(), 1), (a, b) -> new Lease(a.manifest(), a.count() + 1));
            return new View(cut);
        }
    }

    public final class View implements AutoCloseable {
        private Cut cut;
        private View(Cut cut) { this.cut = cut; }

        private Cut snapshot() {
            if (cut == null) throw new IllegalStateException("Retrace View Closed");
            return cut;
        }

        synchronized RetraceReader.Address origin(Content content) throws IOException {
            return origin(content, null);
        }

        synchronized RetraceReader.Address origin(Content content, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
            Cut state = snapshot();
            return reader.address(state.manifest().packs(), state.tail(), content, stamps);
        }

        public synchronized Content content(byte[] id) throws IOException {
            return content(id, null);
        }

        synchronized Content content(byte[] id, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
            require(id.length == 32);
            ByteBuffer data = ByteBuffer.wrap(id);
            return content(new Digest(data.getLong(), data.getLong(), data.getLong(), data.getLong()), stamps);
        }

        synchronized Content content(Digest key) throws IOException {
            return content(key, null);
        }

        synchronized Content content(Digest key, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
            Cut state = snapshot();
            return reader.content(state.manifest().packs(), state.tail(), key, stamps);
        }

        public synchronized Edit at(long sequence) throws IOException { return reader.at(snapshot(), sequence); }

        synchronized Edit at(long sequence, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
            return reader.at(snapshot(), sequence, stamps);
        }

        public synchronized Edit latest(Query query) throws IOException {
            return latest(query, null);
        }

        synchronized Edit latest(Query query, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
            Edit edit = reader.latest(snapshot(), query, stamps);
            long start = edit == null ? query.first() : edit.seq();
            for (Range gap : snapshot().manifest().gaps()) {
                if (gap.overlaps(start, query.last())) throw new IOException("Missing Retrace Revision");
            }
            return edit;
        }

        synchronized long threshold() { return snapshot().manifest().threshold(); }

        synchronized long generation() { return snapshot().manifest().generation(); }

        synchronized boolean verifies(long generation, Map<Long, RetraceReader.Stamp> proof, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
            return generation() == generation && reader.verifies(proof, stamps);
        }

        synchronized boolean retained(long first, long last) {
            var manifest = snapshot().manifest();
            if (first >= manifest.threshold()) return true;
            long end = Math.min(last, manifest.threshold() - 1);
            for (Pin pin : manifest.pins()) {
                if (pin.kind() == Kind.GAMEPLAY && pin.range().first() <= first && pin.range().last() >= end) return true;
            }
            return false;
        }

        public synchronized long sequence() { return snapshot().sequence(); }
        public synchronized Result query(Query query) throws IOException { return reader.query(snapshot(), query, new Meter()); }

        public synchronized Result page(Query query, int rows, int bytes) throws IOException {
            return page(query, rows, bytes, false);
        }

        synchronized Result recent(Query query, int rows, int bytes) throws IOException {
            return page(query, rows, bytes, true);
        }

        synchronized Result browse(List<Query> queries, long tick, UUID authority, UUID player, int rows, int bytes, boolean reverse, boolean hideSpread, Predicate<Edit> matches, Predicate<Edit> excludeGap) throws IOException {
            require(rows > 0 && rows <= MAX_EDITS && bytes > 0 && bytes <= MAX_TAIL);
            Meter budget = new Meter(null, tick);
            budget.authority = authority;
            budget.player = player;
            budget.limit = rows;
            budget.remaining = bytes;
            budget.browsing = true;
            budget.reverse = reverse;
            budget.hideSpread = hideSpread;
            budget.matches = matches;
            budget.excludeGap = excludeGap;
            budget.reverseProbes = 512;
            return reader.browse(snapshot(), queries, budget, reverse);
        }

        synchronized Result aggregate(List<Query> queries, long tick, RetraceActivity.Sink collector) throws IOException {
            Meter budget = new Meter(collector, tick);
            return reader.aggregate(snapshot(), queries, budget);
        }

        synchronized boolean visit(Query query, int rows, int bytes, Predicate<Edit> visitor) throws IOException {
            require(rows > 0 && rows <= MAX_EDITS && bytes > 0 && bytes <= MAX_TAIL);
            Meter budget = new Meter();
            budget.limit = rows;
            budget.remaining = bytes;
            budget.visitor = visitor;
            var result = reader.query(snapshot(), query, budget);
            return !result.gap() && result.next() == 0;
        }

        synchronized Result probe(Query query) throws IOException {
            Meter budget = new Meter();
            budget.limit = 1;
            budget.reverse = true;
            return reader.recent(snapshot(), query, budget);
        }

        private Result page(Query query, int rows, int bytes, boolean reverse) throws IOException {
            require(rows > 0 && rows <= MAX_EDITS && bytes > 0 && bytes <= MAX_TAIL);
            Meter budget = new Meter();
            budget.limit = rows;
            budget.remaining = bytes;
            budget.reverse = reverse;
            return reverse ? reader.recent(snapshot(), query, budget) : reader.query(snapshot(), query, budget);
        }

        @Override public synchronized void close() throws IOException {
            if (cut == null) return;
            long generation = cut.manifest().generation();
            cut = null;
            synchronized (readers) {
                readers.compute(generation, (key, lease) -> lease.count() == 1 ? null : new Lease(lease.manifest(), lease.count() - 1));
                try {
                    if (!uncertain) reclaim();
                } finally {
                    if (closed && readers.isEmpty()) release();
                }
            }
        }
    }

    public long manifestBytes() { return active().manifest().memory(); }

    public Path sealedFile(long seq, boolean index) {
        for (Pack pack : active().manifest().packs()) {
            if (seq < pack.first() || seq > pack.last()) continue;
            for (Block block : pack.blocks()) {
                if (block.first() <= seq && seq <= block.last()) return folder.resolve(index ? pack.index() : pack.file());
            }
        }
        return null;
    }

    private void release() throws IOException {
        try {
            lock.release();
        } finally {
            lockFile.close();
        }
    }

    @Override public synchronized void close() throws IOException {
        closeTail();
        synchronized (readers) {
            if (closed) return;
            closed = true;
            if (readers.isEmpty()) release();
        }
    }
}
