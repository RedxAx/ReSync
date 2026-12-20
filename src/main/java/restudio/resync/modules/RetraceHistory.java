package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.Log;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceDelta.Anchor;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.modules.RetraceStore.Query;
import restudio.resync.modules.RetraceStore.View;
import restudio.resync.protocol.RetraceSection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntPredicate;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static restudio.resync.modules.RetraceActivity.UNKNOWN_CONTAINER;
import static restudio.resync.protocol.Retrace.*;

final class RetraceHistory implements AutoCloseable {
    private static final int SECTION = -1, SURFACE = -2, FENCE = -3, LIGHT = -5, LIGHT_PENDING = -7, LIGHT_CHECK = -8;
    private static final Content EMPTY = new Content(new byte[0]);
    private static final byte[] NO_SURFACE = new byte[0];
    private static final DateTimeFormatter GAP_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    private final UUID authority;
    private final RetraceStore store;
    private final Content.Pool payloads = new Content.Pool();
    private final RetraceWorlds directory;
    private final LinkedHashMap<Column, Digest> surfaces = new LinkedHashMap<>(128, 0.75f, true);
    private record Sample(RetraceSection current, Anchor blocks, Anchor light) {}
    private final LinkedHashMap<Cell, Sample> resident = new LinkedHashMap<>(128, 0.75f, true);
    private long sequence;
    private final AtomicLong revision = new AtomicLong();

    void repairs(Executor writer) { store.repairs(writer); }
    long revision() { return revision.get(); }
    View snapshot() { return store.view(); }
    private long floor;
    private volatile Thread maintenance;
    private volatile boolean pressure;
    private volatile boolean online, backlog;
    private final Map<String, TreeMap<Long, Cut>> clocks = new HashMap<>();
    private final Map<Long, TreeMap<Long, Cut>> incarnations = new HashMap<>();
    private record ProjectionKey(boolean surface, Digest block, Digest light, int ceiling) {}
    private record Encoded(byte[] bytes, long generation, Map<Long, RetraceReader.Stamp> proof) {
        int weight() { return bytes.length + proof.size() * 96; }
    }
    private final LinkedHashMap<ProjectionKey, Encoded> encoded = new LinkedHashMap<>(32, 0.75f, true);
    private int encodedBytes;
    private record Volume(TerrainRevision terrain, long generation, Map<Long, RetraceReader.Stamp> proof, long weight) {}
    private final LinkedHashMap<Digest, Volume> volumes = new LinkedHashMap<>(32, .75f, true);
    private long volumeBytes;
    private final Map<String, Space> active = new HashMap<>();
    private final LinkedHashMap<Cell, Long> repairBoundaries = new LinkedHashMap<>();
    private long epoch;
    private long lastTick;

    record Space(UUID uid, long id, String name, Bounds bounds) {
        String metadata() { return "\0" + name; }
        @Override public int hashCode() { return Long.hashCode(id); }
        @Override public boolean equals(Object other) {
            return other == this || other instanceof Space s && id == s.id && name.equals(s.name) && uid.equals(s.uid) && bounds.equals(s.bounds);
        }
    }

    record Cell(Space space, int x, int y, int z) {
        @Override public int hashCode() {
            long h = space.id ^ (x * 0x9e3779b97f4a7c15L) ^ (y * 0xbf58476d1ce4e5b9L) ^ (z * 0x94d049bb133111ebL);
            return Long.hashCode(h ^ (h >>> 32));
        }

        @Override public boolean equals(Object other) {
            return other == this || other instanceof Cell c && x == c.x && y == c.y && z == c.z && space.equals(c.space);
        }
    }
    record Surface(TerrainRevision revision, boolean replay) {}
    record Column(Space space, int x, int z) {
        Column(Cell cell) { this(cell.space, cell.x, cell.z); }
    }
    record Evidence(int index, String before, String after, UUID actor, int cause, UUID operation, long group, String restriction,
                    String tile, String provider) {}

    RetraceHistory(Path path, UUID authority) throws IOException {
        this.authority = authority;
        store = new RetraceStore(path.resolve(authority.toString()), RetraceStore.Codec.MIXED, null);
        try (View view = store.view()) {
            directory = new RetraceWorlds(path.resolve(authority.toString()));
            sequence = view.sequence();
            revision.set(sequence);
            floor = view.threshold();
            Edit last = view.at(sequence);
            epoch = Math.max(System.currentTimeMillis() / 50, last == null ? 0 : last.transfer() + 1);
            lastTick = epoch;
        } catch (Throwable failure) {
            store.close();
            throw failure;
        }
    }

    Cut at(String name, long elapsed) { return at(name, elapsed, 0); }

    Cut at(String name, long elapsed, long hint) {
        var clock = hint == 0 ? clocks.get(name) : incarnations.get(hint);
        var found = clock == null ? null : clock.floorEntry(elapsed);
        if (found != null && found.getValue().dimension().equals(name)) return found.getValue();
        return new Cut(authority, hint, name, 0, 0);
    }

    void blind(long elapsed) {
        for (Space space : active.values()) remember(elapsed, new Cut(authority, space.id, space.name, 0, 0));
    }

    void switchWorld(Space space, long elapsed, boolean loaded) {
        resident.keySet().removeIf(cell -> cell.space.name.equals(space.name));
        surfaces.keySet().removeIf(column -> column.space.name.equals(space.name));
        if (loaded) active.put(space.name, space);
        else active.remove(space.name, space);
        if (loaded) remember(elapsed, new Cut(authority, space.id, space.name, 0, 0));
        else clocks.computeIfAbsent(space.name, ignored -> new TreeMap<>()).put(elapsed, new Cut(authority, 0, space.name, 0, 0));
        revision.incrementAndGet();
    }

    private void remember(long elapsed, Cut cut) {
        var timeline = clocks.computeIfAbsent(cut.dimension(), ignored -> new TreeMap<>());
        var scoped = incarnations.computeIfAbsent(cut.incarnation(), ignored -> new TreeMap<>());
        timeline.put(elapsed, cut);
        scoped.put(elapsed, cut);
        if (timeline.size() > 4096) timeline.pollFirstEntry();
        if (scoped.size() > 4096) scoped.pollFirstEntry();
        if (incarnations.size() > 32) incarnations.values().removeIf(clock -> clock.lastKey() < elapsed - 4096);
    }

    private void fence(List<Edit> batch, Space space, long elapsed, long time, long tick) {
        batch.add(new Edit(sequence + batch.size() + 1, time, space.id, space.metadata(), 0, 0, 0, sequence + 1, FENCE, 0, tick, EMPTY));
    }

    private void commit(List<Edit> batch, long elapsed) throws IOException {
        if (batch.isEmpty()) return;
        store.append(batch);
        sequence += batch.size();
        revision.incrementAndGet();
        for (Edit edit : batch) {
            if (edit.action() != FENCE) continue;
            lastTick = edit.transfer();
            String name = edit.dimension().substring(1);
            if (active.get(name) != null && active.get(name).id == edit.world())
                remember(elapsed, new Cut(authority, edit.world(), name, lastTick, edit.seq()));
        }
    }

    boolean pressured() { return pressure; }

    void activity(boolean online, boolean backlog) {
        this.online = online;
        this.backlog = backlog;
    }

    private void cooperate() {
        if (backlog) LockSupport.parkNanos(8_000_000L);
        else if (online) LockSupport.parkNanos(1_000_000L);
    }

    long storageBytes() throws IOException { return store.usage(0, Long.MAX_VALUE).bytes(); }

    void maintain(long bytes, long seconds) throws IOException {
        long cutoff = System.currentTimeMillis() - seconds * 1000;
        var usage = store.usage(cutoff, bytes);
        pressure = usage.bytes() >= bytes;
        if (maintenance != null) return;
        boolean prune = store.needsPrune() || usage.first() > store.threshold();
        if (!prune && (usage.hot() < (pressure ? 1 : Math.min(bytes / 2, 8L << 20))
                || (online || backlog) && usage.bytes() < bytes - bytes / 5)) return;
        var task = Thread.ofPlatform().daemon().name("ReSync-History-Cold").unstarted(() -> {
            try {
                long budget = Math.min(bytes, Math.max(8L << 20, usage.bytes() + usage.bytes() / 2));
                if (store.cool(budget, usage.first(), this::cooperate)) {
                    pressure = store.usage(cutoff, bytes).bytes() >= bytes;
                    revision.incrementAndGet();
                }
            } catch (Exception failure) {
                if (!Thread.currentThread().isInterrupted()) Log.error("Retrace Maintenance Interrupted", failure);
            } finally {
                maintenance = null;
            }
        });
        task.setPriority(Thread.MIN_PRIORITY);
        maintenance = task;
        task.start();
    }

    Map<UUID, Long> charges() { return store.charges(); }

    void reconcile(Set<UUID> owners) throws IOException { store.reconcile(owners); }

    RetraceRuntime.Admission admit(UUID recording, List<byte[]> blobs, List<Cut> cuts) throws IOException {
        return admitOwned(recording, blobs.stream().map(byte[]::clone).toList(), cuts);
    }

    RetraceRuntime.Admission admitOwned(UUID recording, List<byte[]> blobs, List<Cut> cuts) throws IOException {
        synchronized (store) {
            if (pressure && store.pinned(recording) == null) throw new IOException("History Storage Full");
            return admitPage(recording, blobs.stream().map(payloads::shared).toList(), List.of(), cuts);
        }
    }

    RetraceRuntime.Admission admitTerrain(UUID recording, RecordingFacts facts, List<Cut> cuts) throws IOException {
        synchronized (store) {
            if (pressure && store.pinned(recording) == null) throw new IOException("History Storage Full");
            return admitPage(recording, facts.roots(), facts.parts().contents(), cuts);
        }
    }

    private RetraceRuntime.Admission admitPage(UUID recording, List<Content> blobs, Collection<Content> parts, List<Cut> cuts) throws IOException {
        List<byte[]> ids = new ArrayList<>();
        var roots = new ArrayList<RetraceManifest.Range>();
        var dependencies = new ReBit.Writer(1 << 20);
        var terrain = new ArrayList<RetraceManifest.Range>();
        var missing = new LinkedHashMap<Digest, Content>();
        var verified = new HashSet<Digest>();
        var stamps = new HashMap<Long, RetraceReader.Stamp>();
        try (View view = store.view()) {
            for (Cut cut : cuts) {
                if (!authority.equals(cut.authority())) throw new IOException("Unknown Recording Authority");
                dependencies.signed(cut.incarnation());
                text(dependencies, cut.dimension());
                dependencies.number(cut.tick());
                dependencies.number(cut.sequence());
                if (cut.sequence() == 0) continue;
                Edit edit = view.at(cut.sequence(), stamps);
                if (edit == null || edit.action() != FENCE || edit.world() != cut.incarnation()
                    || !edit.dimension().equals("\0" + cut.dimension()) || edit.transfer() != cut.tick()) throw new IOException("Unknown Recording Cut");
                long from = edit.actor() == 0 ? cut.sequence() : edit.actor();
                if (from <= 0 || from > cut.sequence() || cut.sequence() - from >= 8192) throw new IOException("Invalid Recording Cut Range");
                while (edit.actor() == 0 && from > 1) {
                    Edit previous = view.at(from - 1, stamps);
                    if (previous == null || previous.action() == FENCE || previous.action() == -4) break;
                    if (cut.sequence() - from >= 8192) throw new IOException("Oversized Recording Cut");
                    from--;
                }
                roots.add(new RetraceManifest.Range(from, cut.sequence()));
            }
            dependencies.number(blobs.size());
            for (Content content : blobs) {
                ids.add(content.id());
                content.digest().write(dependencies);
            }
            for (var group : List.of(parts, blobs)) for (Content content : group) {
                if (!verified.add(content.digest())) continue;
                var origin = view.origin(content, stamps);
                if (origin == null) missing.put(content.digest(), content);
                else {
                    var range = new RetraceManifest.Range(origin.seq(), origin.seq());
                    if (origin.dimension().equals("\0replay") || origin.action() == SURFACE && origin.cause() == -4) terrain.add(range);
                    else roots.add(range);
                }
            }
        }
        var fingerprint = new ReBit.Writer(32);
        Digest.of(dependencies.toByteArray()).write(fingerprint);
        var marker = new Content(fingerprint.toByteArray());
        var existing = store.pinned(recording);
        if (existing != null) {
            try (View view = store.view()) {
                Edit header = view.at(existing.first());
                if (header == null || !header.content().equals(marker) || !missing.isEmpty()) throw new IOException("Recording Admission Changed");
                return new RetraceRuntime.Admission(authority, header.transfer(), existing.last(), List.copyOf(ids));
            }
        }
        var batch = new ArrayList<Edit>();
        long first = sequence + 1;
        int weight = 0;
        long time = System.currentTimeMillis();
        batch.add(new Edit(first, time, 0, "\0replay", 0, 0, 0, 0, -4, 0, lastTick, marker));
        weight = batch.getFirst().weight();
        for (Content content : missing.values()) {
            Edit edit = new Edit(sequence + batch.size() + 1, time, 0, "\0replay", 0, 0, 0, 0, -4, 0, lastTick, content);
            if (weight + edit.weight() > 8 << 20 || batch.size() >= 4096) {
                store.append(batch);
                sequence += batch.size();
                batch.clear();
                weight = 0;
            }
            batch.add(edit);
            weight += edit.weight();
        }
        if (!batch.isEmpty()) {
            store.record(batch, recording, first, roots, terrain);
            sequence += batch.size();
        }
        return new RetraceRuntime.Admission(authority, lastTick, sequence, List.copyOf(ids));
    }

    List<byte[]> read(List<byte[]> ids) throws IOException {
        return readContent(ids).stream().map(Content::bytes).toList();
    }

    List<Content> readContent(List<byte[]> ids) throws IOException {
        try (View view = store.view()) {
            if (ids.size() > 16384) throw new IOException("Too Many Recording References");
            long total = 0;
            List<Content> data = new ArrayList<>(ids.size());
            for (byte[] id : ids) {
                Content content = view.content(id);
                if (content == null) throw new IOException("Recording Terrain Missing");
                if ((total += content.length()) > 128L << 20) throw new IOException("Recording History Page Too Large");
                data.add(content);
            }
            return List.copyOf(data);
        }
    }

    List<RetraceTerrain.Root> readTerrain(RetraceTerrain source, List<byte[]> ids) throws IOException {
        try (View view = store.view()) {
            return source.read(view, ids);
        }
    }

    void release(UUID recording) throws IOException { release(Set.of(recording)); }

    void release(Set<UUID> recordings) throws IOException { store.releaseRecordings(recordings); }

    private static Query point(Space space, int action, int x, int y, int z, long first, long last, long until) {
        return new Query(first, last, Long.MIN_VALUE, until, space.id, space.metadata(), x, y, z, x, y, z, 0, action, null, null, null);
    }

    private static Query position(Cell cell, int action, long last) {
        return point(cell.space, action, cell.x, action == SURFACE ? 0 : cell.y, cell.z, 1, last, Long.MAX_VALUE);
    }

    private Edit revision(Cell cell, int kind) throws IOException {
        try (View view = store.view()) {
            return view.latest(position(cell, kind, sequence));
        }
    }

    private static void text(ReBit.Writer writer, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writer.number(bytes.length);
        writer.bytes(bytes);
    }

    private static String text(ReBit.Reader reader) {
        return new String(reader.bytes(reader.size(8192)), StandardCharsets.UTF_8);
    }

    private static Content audit(long tick, String before, String after, UUID actor) {
        return audit(tick, before, after, actor, null, "");
    }

    private static Content audit(long tick, String before, String after, UUID actor, UUID mutation, String restriction) {
        var out = new ReBit.Writer(17000);
        out.number(tick);
        text(out, before);
        text(out, after);
        if (actor != null) {
            out.fixed64(actor.getMostSignificantBits());
            out.fixed64(actor.getLeastSignificantBits());
        }
        if (mutation != null) {
            out.fixed64(mutation.getMostSignificantBits());
            out.fixed64(mutation.getLeastSignificantBits());
        }
        if (!restriction.isEmpty()) text(out, restriction);
        return Content.owned(out.toByteArray());
    }

    static boolean matches(Edit edit, UUID mutation) {
        if (edit == null || edit.cause() != 10 || edit.transfer() != mutation.getLeastSignificantBits()) return false;
        var in = new ReBit.Reader(edit.data(), 17000);
        in.number();
        text(in);
        text(in);
        if (edit.action() == ITEM_TRANSFER) {
            text(in);
            in.signed();
            text(in);
            in.signed();
            text(in);
            text(in);
            in.number();
        }
        if (in.remaining() != 32) return false;
        in.fixed64();
        in.fixed64();
        return mutation.equals(new UUID(in.fixed64(), in.fixed64()));
    }

    private static String publicState(String data) {
        int end = data.indexOf('\t');
        return end < 0 ? data : data.substring(0, end);
    }

    static RepairBlock target(Edit edit) {
        var in = new ReBit.Reader(edit.data(), 17000);
        in.number();
        return RepairBlock.read(text(in));
    }

    static String placedProvider(Edit edit) {
        var in = new ReBit.Reader(edit.data(), 17000);
        in.number();
        in.skip(in.size(8192));
        return RepairBlock.read(text(in)).provider();
    }

    private static String provider(RetraceSection section, int index) {
        if (section != null) for (var entry : section.providers()) {
            if (entry.index() == index) return entry.kind().equals("block") ? entry.provider() + ":" + entry.externalId() : "unsupported";
        }
        return "";
    }

    RepairBlock customTarget(View view, Edit edit, RepairBlock target) throws IOException {
        Space world = active.get(edit.dimension());
        if (world == null || world.id != edit.world() || edit.seq() <= 1) return null;
        Cell cell = new Cell(world, edit.x() >> 4, edit.y() >> 4, edit.z() >> 4);
        var previous = view.latest(position(cell, SECTION, edit.seq() - 1));
        if (previous == null) return null;
        var section = RetraceSection.decode(expand(view, previous).data());
        int index = (edit.y() & 15) << 8 | (edit.z() & 15) << 4 | edit.x() & 15;
        if (!section.block(index).equals(target.data())) return null;
        String id = provider(section, index);
        return id.isEmpty() ? null : new RepairBlock(target.data(), target.tile(), id);
    }

    static Change change(Edit edit) {
        var in = new ReBit.Reader(edit.data(), 17000);
        long tick = in.number();
        String before = text(in), after = text(in);
        ItemTransfer item = null;
        if (edit.action() == ITEM_TRANSFER) {
            item = new ItemTransfer(text(in), Math.toIntExact(in.signed()), text(in), Math.toIntExact(in.signed()), text(in), text(in), in.size(Integer.MAX_VALUE));
        }
        if (edit.action() == BLOCK_CHANGE) {
            before = publicState(before);
            after = publicState(after);
        }
        boolean mutationOnly = edit.cause() == 10 && in.remaining() == 16 && edit.actor() == 0;
        UUID id = in.remaining() == 0 || mutationOnly ? null : new UUID(in.fixed64(), in.fixed64());
        boolean gap = edit.action() == COVERAGE_GAP;
        Impact impact = null;
        if (edit.action() == BLOCK_CHANGE && edit.cause() != 10 && id != null) {
            String restriction = in.remaining() == 0 ? "" : text(in);
            if (in.remaining() != 0) throw new IllegalArgumentException("Invalid Change Details");
            if (edit.transfer() != 0 || !restriction.isEmpty()) impact = new Impact(edit.transfer(), 1, restriction.isEmpty(), restriction);
        }
        return new Change(tick, edit.seq(), edit.time(), edit.x(), edit.y(), edit.z(), edit.actor(), edit.action(), edit.cause(),
            edit.transfer(), before, after, id == null ? "Observed" : "Verified", gap ? Coverage.GAP : Coverage.COMPLETE, id, item, impact);
    }

    record Observation(Cell cell, RetraceSection section, TerrainRevision surface, List<Evidence> evidence, boolean missed,
                       boolean checkLight, IntPredicate consistent) {
        Observation(Cell cell, RetraceSection section, TerrainRevision surface, List<Evidence> evidence, boolean missed) {
            this(cell, section, surface, evidence, missed, false, index -> true);
        }
    }

    private void lighting(List<Edit> batch, Cell cell, int action, int cause, long time, long tick) {
        batch.add(new Edit(sequence + batch.size() + 1, time, cell.space.id, cell.space.metadata(),
            cell.x, cell.y, cell.z, 0, action, cause, tick, EMPTY));
    }

    void publish(List<Observation> frames, Map<Column, Surface> distant, List<RetraceContainers.Move> moves, Set<Space> unknown, long elapsed, long time, boolean overflow) throws IOException {
        synchronized (store) {
            publishLocked(frames, distant, moves, unknown, elapsed, time, overflow);
        }
    }

    private void publishLocked(List<Observation> frames, Map<Column, Surface> distant, List<RetraceContainers.Move> moves,
                               Set<Space> unknown, long elapsed, long time, boolean overflow) throws IOException {
        if (floor != store.threshold()) {
            resident.clear();
            surfaces.clear();
            floor = store.threshold();
        }
        var batch = new ArrayList<Edit>();
        long tick = Math.max(lastTick, epoch + elapsed);
        Map<Long, Space> spaces = new LinkedHashMap<>();
        if (overflow) {
            for (Space space : active.values()) {
                batch.add(new Edit(sequence + batch.size() + 1, time, space.id, space.metadata(), 0, 0, 0, 0, COVERAGE_GAP, 0, tick, EMPTY));
                spaces.put(space.id, space);
            }
            resident.clear();
            surfaces.clear();
        }
        var parts = new RetraceTerrain();
        var replay = new RetraceTerrain();
        var unsettled = new ArrayList<Cell>();
        for (Observation frame : frames) {
            int before = batch.size();
            Space space = frame.cell.space;
            boolean incomplete = frame.section == null;
            if (!incomplete) {
                try {
                    if (!observe(batch, parts, frame, time, tick, frame.missed || overflow)) unsettled.add(frame.cell);
                } catch (IllegalArgumentException oversized) {
                    batch.subList(before, batch.size()).clear();
                    incomplete = true;
                }
            }
            if (incomplete) {
                var cell = frame.cell;
                resident.remove(cell);
                surfaces.remove(new Column(cell));
                batch.add(new Edit(sequence + batch.size() + 1, time, space.id, space.name, cell.x << 4, cell.y << 4, cell.z << 4,
                    0, COVERAGE_GAP, 0, 0, audit(tick, "", "", null)));
            }
            if (batch.size() > before) spaces.put(space.id, space);
        }
        for (var entry : distant.entrySet()) {
            Column column = entry.getKey();
            Space space = column.space;
            Surface value = entry.getValue();
            if (surface(batch, value.replay() ? replay : parts, column, value.revision(), time, tick, overflow, value.replay()))
                spaces.put(space.id, space);
        }
        for (Cell cell : unsettled) lighting(batch, cell, LIGHT_PENDING, 0, time, tick);
        for (Space space : unknown) {
            batch.add(new Edit(sequence + batch.size() + 1, time, space.id, space.metadata(), 0, 0, 0, 0, UNKNOWN_CONTAINER, 9, tick, EMPTY));
            spaces.put(space.id, space);
        }
        Map<RetraceContainers.Site, Integer> lastGaps = lastContainerGaps(moves);
        for (int moveIndex = 0; moveIndex < moves.size(); moveIndex++) {
            var move = moves.get(moveIndex);
            long transfer = move.mutation() == null ? sequence + batch.size() + 1 : move.mutation().getLeastSignificantBits();
            var out = new ReBit.Writer(17000);
            out.number(tick);
            text(out, move.before());
            text(out, move.after());
            ItemTransfer item = move.item();
            if (item != null) {
                text(out, item.source());
                out.signed(item.sourceSlot());
                text(out, item.destination());
                out.signed(item.destinationSlot());
                text(out, item.identity());
                text(out, item.components());
                out.number(item.amount());
            }
            UUID id = move.player();
            if (id != null) {
                out.fixed64(id.getMostSignificantBits());
                out.fixed64(id.getLeastSignificantBits());
            }
            if (move.mutation() != null) {
                out.fixed64(move.mutation().getMostSignificantBits());
                out.fixed64(move.mutation().getLeastSignificantBits());
            }
            long actor = id == null ? 0 : id.getMostSignificantBits() ^ id.getLeastSignificantBits();
            Content content = Content.owned(out.toByteArray());
            for (var site : move.other() == null || move.other().equals(move.site()) ? List.of(move.site()) : List.of(move.site(), move.other())) {
                if (item == null && lastGaps.get(site) != moveIndex) continue;
                Space space = site.space();
                active.putIfAbsent(space.name, space);
                spaces.put(space.id, space);
                batch.add(new Edit(sequence + batch.size() + 1, time, space.id, space.name, site.x(), site.y(), site.z(), actor,
                    item == null ? COVERAGE_GAP : ITEM_TRANSFER, move.mutation() == null ? 9 : 10, transfer, content));
            }
        }
        if (!parts.contents().isEmpty() || !replay.contents().isEmpty()) {
            var known = new HashSet<Digest>();
            for (Edit edit : batch) if (edit.action() == SURFACE) known.add(edit.digest());
            long minimum = store.writeFloor();
            var stamps = new HashMap<Long, RetraceReader.Stamp>();
            try (View view = store.view()) {
                for (RetraceTerrain group : List.of(parts, replay)) {
                    String dimension = group == replay ? "\0replay" : "\0terrain";
                    for (Content value : group.contents()) {
                        if (!known.add(value.digest())) continue;
                        var location = view.origin(value, stamps);
                        if (location != null && location.seq() >= minimum) continue;
                        batch.add(new Edit(sequence + batch.size() + 1, time, 0, dimension, 0, 0, 0, 0, -9, 0, tick, value));
                    }
                }
            }
        }
        if (batch.size() + spaces.size() > 8192 || batch.stream().mapToLong(Edit::weight).sum() > 11 << 20) {
            batch.clear();
            resident.clear();
            surfaces.clear();
            for (Space space : spaces.values()) {
                batch.add(new Edit(sequence + batch.size() + 1, time, space.id, space.metadata(), 0, 0, 0, 0, COVERAGE_GAP, 0, tick, EMPTY));
            }
        }
        for (Space space : spaces.values()) {
            directory.include(space);
            fence(batch, space, elapsed, time, tick);
        }
        commit(batch, elapsed);
    }

    private static Map<RetraceContainers.Site, Integer> lastContainerGaps(List<RetraceContainers.Move> moves) {
        Map<RetraceContainers.Site, Integer> last = null;
        for (int i = 0; i < moves.size(); i++) {
            var move = moves.get(i);
            if (move.item() != null) continue;
            if (last == null) last = new HashMap<>();
            last.put(move.site(), i);
            if (move.other() != null) last.put(move.other(), i);
        }
        return last == null ? Map.of() : last;
    }

    private boolean lost(Cell cell, long since) throws IOException {
        Space space = cell.space;
        int x = cell.x << 4, y = cell.y << 4, z = cell.z << 4;
        try (View view = store.view()) {
            if (view.latest(point(space, COVERAGE_GAP, 0, 0, 0, since + 1, sequence, Long.MAX_VALUE)) != null) return true;
            return view.latest(new Query(since + 1, sequence, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.name, x, y, z, x, y, z,
                0, COVERAGE_GAP, 0, null, null)) != null;
        }
    }

    private static Map<Integer, String> appearance(RetraceSection section) {
        var result = new TreeMap<Integer, String>();
        for (var tile : section.tiles()) {
            if (!tile.kind().equals("chest") && !tile.kind().equals("furnace")) result.put(tile.index(), tile.kind() + " " + tile.state());
        }
        for (var entry : section.providers()) {
            String state = entry.provider() + " " + entry.kind() + " " + entry.externalId() + " " + entry.variant();
            result.merge(entry.index(), state, (tile, model) -> model + " " + tile);
        }
        result.replaceAll((index, state) -> {
            byte[] data = state.getBytes(StandardCharsets.UTF_8);
            return data.length <= 8192 ? state : "Visible State " + Digest.of(data);
        });
        return result;
    }

    RetraceSection resident(Cell cell) {
        Sample sample = resident.get(cell);
        return sample == null ? null : sample.current;
    }

    private static Edit expand(View view, Edit edit) throws IOException {
        return RetraceDelta.patch(edit) ? RetraceDelta.expand(edit, view.at(edit.actor())) : edit;
    }

    private record Trace(Set<Integer> verified, boolean invalid) {
        static final Trace EMPTY = new Trace(Set.of(), false);
    }

    private record Transition(String before, String after) {}

    private Trace evidence(List<Edit> batch, Observation frame, RetraceSection prior, long time, long tick, boolean missed) {
        List<Evidence> evidence = frame.evidence;
        if (evidence.isEmpty()) return Trace.EMPTY;
        Cell cell = frame.cell;
        Space world = cell.space;
        RetraceSection section = frame.section;
        int x = cell.x << 4, y = cell.y << 4, z = cell.z << 4;
        var streamed = new HashMap<Integer, String>();
        var invalid = new HashSet<Integer>();
        for (Evidence item : evidence) {
            String expected = streamed.getOrDefault(item.index, prior == null ? item.before : prior.block(item.index));
            if (!item.before.equals(expected)) invalid.add(item.index);
            streamed.put(item.index, item.after);
        }
        for (Evidence item : evidence) {
            int i = item.index;
            if (invalid.contains(i) || !streamed.get(i).equals(section.block(i))) {
                invalid.add(i);
                continue;
            }
            String restriction = item.restriction;
            String identity = item.provider.isEmpty() ? provider(prior, i) : item.provider;
            String placed = provider(section, i);
            if (item.operation == null && (!placed.isEmpty() || !identity.isEmpty()) && restriction.isEmpty()) restriction = "Custom Content Requires Its Provider";
            String before = item.tile.isEmpty() && identity.isEmpty() ? item.before : new RepairBlock(item.before, item.tile, identity).packed();
            String after = placed.isEmpty() ? item.after : new RepairBlock(item.after, "", placed).packed();
            Content content = audit(tick, before, after, item.actor, item.operation, restriction);
            long key = item.actor == null ? 0 : item.actor.getMostSignificantBits() ^ item.actor.getLeastSignificantBits();
            batch.add(new Edit(sequence + batch.size() + 1, time, world.id, world.name, x + (i & 15), y + (i >> 8), z + (i >> 4 & 15),
                key, BLOCK_CHANGE, item.cause, item.operation == null ? item.group : item.operation.getLeastSignificantBits(), content));
        }
        if (!invalid.isEmpty() && !missed) batch.add(new Edit(sequence + batch.size() + 1, time, world.id, world.name,
            x, y, z, 0, COVERAGE_GAP, 0, 0, audit(tick, "", "", null)));
        for (int index : invalid) streamed.remove(index);
        return new Trace(streamed.keySet(), !invalid.isEmpty());
    }

    private record Difference(boolean changed, boolean consistent, boolean different, boolean relit) {}

    private Difference compare(List<Edit> batch, Observation frame, RetraceSection previous, Trace trace, long time, long tick) {
        Cell cell = frame.cell;
        Space world = cell.space;
        RetraceSection section = frame.section;
        int x = cell.x << 4, y = cell.y << 4, z = cell.z << 4;
        boolean changed = false, consistent = true, different = false;
        boolean relit = !previous.sameLight(section);
        boolean sameBiomes = previous.sameBiomes(section);
        if (!previous.sameBlocks(section)) {
            boolean samePalette = previous.blocks().equals(section.blocks());
            HashMap<Transition, Content> changes = null;
            for (int i = 0; i < RetraceSection.CELLS; i++) {
                if (samePalette && previous.blockIndex(i) == section.blockIndex(i)) continue;
                String before = previous.block(i), after = section.block(i);
                if (!before.equals(after)) {
                    changed = true;
                    consistent = consistent && frame.consistent.test(i);
                    different = true;
                    if (trace == Trace.EMPTY || !trace.verified.contains(i)) {
                        if (changes == null) changes = new HashMap<>();
                        String identity = provider(previous, i);
                        String recorded = identity.isEmpty() ? before : new RepairBlock(before, "", identity).packed();
                        String placed = provider(section, i);
                        String result = placed.isEmpty() ? after : new RepairBlock(after, "", placed).packed();
                        Content payload = changes.computeIfAbsent(new Transition(recorded, result), change -> audit(tick, change.before(), change.after(), null));
                        batch.add(new Edit(sequence + batch.size() + 1, time, world.id, world.name, x + (i & 15), y + (i >> 8), z + (i >> 4 & 15),
                            0, BLOCK_CHANGE, 0, 0, payload));
                    }
                }
            }
        }
        if (!different && !sameBiomes) {
            for (int i = 0; i < RetraceSection.CELLS; i++) {
                if (!previous.biome(i).equals(section.biome(i))) {
                    different = true;
                    break;
                }
            }
        }
        if (!previous.providers().equals(section.providers()) || !previous.tiles().equals(section.tiles())) {
            different = true;
            appearance(batch, frame, previous, time, tick);
        }
        return new Difference(changed, consistent, different, relit);
    }

    private void appearance(List<Edit> batch, Observation frame, RetraceSection previous, long time, long tick) {
        Cell cell = frame.cell;
        Space world = cell.space;
        RetraceSection section = frame.section;
        int x = cell.x << 4, y = cell.y << 4, z = cell.z << 4;
        var before = appearance(previous);
        var after = appearance(section);
        after.forEach((index, value) -> before.putIfAbsent(index, previous.block(index)));
        for (var entry : before.entrySet()) {
            int i = entry.getKey();
            String next = after.getOrDefault(i, section.block(i));
            if (!previous.block(i).equals(section.block(i)) || entry.getValue().equals(next)) continue;
            batch.add(new Edit(sequence + batch.size() + 1, time, world.id, world.name, x + (i & 15), y + (i >> 8), z + (i >> 4 & 15),
                0, BLOCK_CHANGE, 0, 0, audit(tick, entry.getValue(), next, null)));
        }
    }

    private Anchor storeBlocks(List<Edit> batch, Observation frame, long time, long tick, Anchor blocks) {
        Cell cell = frame.cell;
        Space world = cell.space;
        if (blocks != null && !blocks.usable(store.writeFloor())) blocks = null;
        Edit row = new Edit(sequence + batch.size() + 1, time, world.id, world.metadata(), cell.x, cell.y, cell.z, 0, SECTION, 0, tick, EMPTY);
        Edit patch = RetraceDelta.encode(row, blocks, frame.section);
        if (patch != null) {
            batch.add(patch);
            return blocks.next();
        }
        byte[] data = frame.section.rawWithoutLight();
        if (data.length > RetraceSection.MAX_BYTES - 8192) throw new IllegalArgumentException("Section Exceeds Projection Limit");
        Edit full = new Edit(row.seq(), time, world.id, row.dimension(), cell.x, cell.y, cell.z, 0, SECTION, 0, tick, Content.owned(data));
        batch.add(full);
        return data.length <= 65536 ? new Anchor(full, frame.section, 0) : null;
    }

    private Anchor storeLight(List<Edit> batch, Observation frame, long time, long tick, Anchor base) {
        Cell cell = frame.cell;
        Space world = cell.space;
        if (base != null && !base.usable(store.writeFloor())) base = null;
        byte[] light = new byte[RetraceSection.CELLS];
        frame.section.packLight(light);
        Edit full = new Edit(sequence + batch.size() + 1, time, world.id, world.metadata(), cell.x, cell.y, cell.z, 0, LIGHT, 0, tick, Content.owned(light));
        Edit patch = RetraceDelta.encode(full, base, frame.section);
        batch.add(patch == null ? full : patch);
        return patch == null ? new Anchor(full, null, 0) : base.next();
    }

    private boolean observe(List<Edit> batch, RetraceTerrain parts, Observation frame, long time, long tick, boolean missed) throws IOException {
        Cell cell = frame.cell;
        RetraceSection section = frame.section;
        TerrainRevision surface = frame.surface;
        Space world = cell.space;
        active.putIfAbsent(world.name, world);
        Sample previousSample = resident.get(cell);
        RetraceSection prior = previousSample == null ? null : previousSample.current;
        Anchor blocks = previousSample == null ? null : previousSample.blocks;
        Anchor lightBase = previousSample == null ? null : previousSample.light;
        boolean restart = false;
        try {
            if (prior == null) {
                Edit old = revision(cell, SECTION);
                if (old != null && old.seq() >= floor) {
                    Edit light = revision(cell, LIGHT);
                    try (View view = store.view()) {
                        prior = section(expand(view, old), expand(view, light));
                    }
                    boolean priorGap = light != null && light.seq() < floor || lost(cell, old.seq());
                    restart = !missed && !priorGap && old.transfer() < epoch && !frame.evidence.isEmpty()
                        && frame.evidence.stream().allMatch(item -> item.operation != null);
                    missed |= old.transfer() < epoch || priorGap;
                } else if (floor > 1) missed = true;
            }
        } catch (IOException damaged) {
            missed = true;
        }
        boolean changed = false;
        boolean consistent = true;
        boolean different = prior == null;
        boolean relit = prior == null;
        int x = cell.x << 4, y = cell.y << 4, z = cell.z << 4;
        if (missed) batch.add(new Edit(sequence + batch.size() + 1, time, world.id, world.name, x, y, z, 0, COVERAGE_GAP, 0, 0, audit(tick, "", "", null)));
        long boundary = restart ? batch.getLast().seq() : 0;
        Trace trace = evidence(batch, frame, prior, time, tick, missed);
        if (prior != null && prior != section) {
            var diff = compare(batch, frame, prior, trace, time, tick);
            changed = diff.changed;
            consistent = diff.consistent;
            different = diff.different;
            relit = diff.relit;
        }
        if (restart && consistent && !trace.invalid && batch.getLast().seq() == boundary + frame.evidence.size()
                && frame.evidence.stream().allMatch(item -> item.operation.equals(frame.evidence.getFirst().operation))
                && prior.sameBiomes(section) && prior.providers().equals(section.providers()) && prior.tiles().equals(section.tiles())) {
            int index = batch.size() - frame.evidence.size() - 1;
            var marker = batch.get(index);
            batch.set(index, new Edit(boundary, time, world.id, world.name, x, y, z, 0, COVERAGE_GAP, 0, boundary + 1, marker.content()));
        }
        if (changed && consistent) lighting(batch, cell, LIGHT_PENDING, 0, time, tick);
        boolean reset = missed || trace.invalid;
        if (different || reset) blocks = storeBlocks(batch, frame, time, tick, reset ? null : blocks);
        if (relit || reset) lightBase = storeLight(batch, frame, time, tick, reset ? null : lightBase);
        boolean projected = surface != null && surface(batch, parts, new Column(cell), surface, time, tick, reset, false);
        if (consistent && (frame.checkLight || changed) && (!different && !relit || surface != null && !projected))
            lighting(batch, cell, LIGHT_CHECK, surface != null ? 1 : 0, time, tick);
        if (restart && !trace.invalid) {
            repairBoundaries.put(cell, boundary);
            if (repairBoundaries.size() > 256) repairBoundaries.pollFirstEntry();
        }
        resident.put(cell, new Sample(section, blocks, lightBase));
        if (resident.size() > 128) resident.pollFirstEntry();
        return consistent;
    }

    private boolean surface(List<Edit> batch, RetraceTerrain parts, Column column, TerrainRevision revision, long time, long tick,
                            boolean missed, boolean replay) throws IOException {
        var bundle = revision.bundle();
        Content content = bundle.root();
        Digest prior = surfaces.put(column, content.digest());
        if (surfaces.size() > 4096) surfaces.pollFirstEntry();
        if (!missed && content.digest().equals(prior)) return false;
        bundle.store(parts);
        Space world = column.space;
        batch.add(new Edit(sequence + batch.size() + 1, time, world.id, world.metadata(), column.x, 0, column.z, 0, SURFACE, replay ? -4 : 0, tick, content));
        return true;
    }

    private static RetraceSection section(Edit sample, Edit light) throws IOException {
        var base = RetraceSection.decode(sample.data());
        if (base.blockLight(0) >= 0 && (light == null || light.seq() < sample.seq())) return base;
        if (light == null || light.data().length != RetraceSection.CELLS) throw new IOException("Missing Light Revision");
        byte[] block = new byte[RetraceSection.CELLS], sky = new byte[RetraceSection.CELLS];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (light.data()[i] & 15);
            sky[i] = (byte) ((light.data()[i] & 255) >>> 4);
        }
        return base.withLight(block, sky);
    }

    private Dimension dimension(View view, Space world, Edit fence) throws IOException {
        long first = 0;
        if (fence != null) {
            var page = view.page(point(world, FENCE, 0, 0, 0, 1, fence.seq(), Long.MAX_VALUE), 1, 8192);
            if (!page.edits().isEmpty()) {
                Edit start = page.edits().getFirst();
                first = start.actor() > 0 && start.actor() <= start.seq() ? start.actor() : Math.min(start.seq(), view.threshold());
            }
        }
        return new Dimension(new Cut(authority, world.id, world.name, fence == null ? 0 : fence.transfer(), fence == null ? 0 : fence.seq()), first, world.bounds);
    }

    private boolean valid(View view, Space space, Cut cut) throws IOException {
        if (!authority.equals(cut.authority()) || space.id != cut.incarnation() || !space.name.equals(cut.dimension())) return false;
        if (cut.sequence() == 0) return cut.tick() == 0;
        Edit fence = view.at(cut.sequence());
        return fence != null && fence.action() == FENCE && fence.world() == space.id && fence.dimension().equals(space.metadata()) && fence.transfer() == cut.tick();
    }

    static Reply success(Request request, Coverage coverage, long next, List<Entry> entries) {
        return new Reply(request.action(), request.cut(), Status.OK, coverage, next, "", entries).checked(request);
    }

    boolean consecutive(Cut cut, Change prior, long next, LongPredicate previous) throws IOException {
        if (next == prior.sequence() + 1) return true;
        try (View view = store.view()) {
            while (next > prior.sequence() + 1) {
                Edit edit = view.latest(new Query(prior.sequence() + 1, next - 1, Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
                    prior.x(), prior.y(), prior.z(), prior.x(), prior.y(), prior.z(), 0, null, null, null, null));
                if (edit == null) return true;
                if (edit.action() != COVERAGE_GAP || !previous.test(edit.seq())) return false;
                next = edit.seq();
            }
            return true;
        }
    }

    Set<UUID> repairs() { return store.repairs(); }

    void protect(UUID owner, List<Long> revisions, boolean active) throws IOException {
        var ranges = new ArrayList<RetraceManifest.Range>();
        for (long revision : revisions) ranges.add(new RetraceManifest.Range(revision, revision));
        if (active) ranges.add(new RetraceManifest.Range(sequence + 1, Long.MAX_VALUE));
        store.repair(owner, ranges);
    }

    long audit(Cut cut, int x, int y, int z, long previous, UUID mutation) throws IOException {
        try (View view = store.view()) {
            long last = view.sequence();
            while (last > previous) {
                var query = new Query(previous + 1, last, Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
                    x, y, z, x, y, z, 0, null, 10, mutation.getLeastSignificantBits(), null);
                Edit edit = view.latest(query);
                if (edit == null) break;
                if (matches(edit, mutation)) return edit.seq();
                last = edit.seq() - 1;
            }
            return 0;
        }
    }

    static Edit latest(View view, Map<Long, RetraceReader.Stamp> stamps, Cut cut, int x, int y, int z, long first, boolean audit) throws IOException {
        return latest(view, stamps, cut, x, y, z, first, audit, ignored -> false);
    }

    Edit planned(View view, Map<Long, RetraceReader.Stamp> stamps, Cut cut, int x, int y, int z, long first) throws IOException {
        Space space = active.get(cut.dimension());
        long boundary = space == null || space.id != cut.incarnation() || repairBoundaries.isEmpty() ? 0
            : repairBoundaries.getOrDefault(new Cell(space, x >> 4, y >> 4, z >> 4), 0L);
        return latest(view, stamps, cut, x, y, z, first, false, seq -> seq == boundary);
    }

    static Edit latest(View view, Map<Long, RetraceReader.Stamp> stamps, Cut cut, int x, int y, int z, long first, boolean audit, LongPredicate previous) throws IOException {
        if (first > view.sequence()) return null;
        Query point = new Query(first, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
            x, y, z, x, y, z, 0, null, null, null, null);
        Edit last = view.latest(point, stamps);
        if (audit) return last;
        while (last != null && last.action() == COVERAGE_GAP && first < last.seq() && previous.test(last.seq()))
            last = view.latest(new Query(first, last.seq() - 1, Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
                x, y, z, x, y, z, 0, null, null, null, null), stamps);
        if (last == null || last.seq() < view.threshold() || last.action() != BLOCK_CHANGE && last.action() != ITEM_TRANSFER) return null;
        if (last.seq() == view.sequence()) return last;
        Query stale = new Query(last.seq() + 1, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
            x & ~15, y & ~15, z & ~15, x | 15, y | 15, z | 15, 0, COVERAGE_GAP, 0, null, null);
        Query global = new Query(last.seq() + 1, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), "\0" + cut.dimension(),
            0, 0, 0, 0, 0, 0, 0, COVERAGE_GAP, null, null, null);
        Edit gap = view.latest(stale, stamps);
        while (gap != null && previous.test(gap.seq())) {
            gap = last.seq() + 1 == gap.seq() ? null : view.latest(new Query(last.seq() + 1, gap.seq() - 1, Long.MIN_VALUE, Long.MAX_VALUE,
                cut.incarnation(), cut.dimension(), x & ~15, y & ~15, z & ~15, x | 15, y | 15, z | 15, 0, COVERAGE_GAP, 0, null, null), stamps);
        }
        if (last.action() == ITEM_TRANSFER && view.latest(new Query(last.seq() + 1, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE,
            cut.incarnation(), "\0" + cut.dimension(), 0, 0, 0, 0, 0, 0, 0, UNKNOWN_CONTAINER, null, null, null), stamps) != null) return null;
        return gap == null && view.latest(global, stamps) == null ? last : null;
    }

    boolean valid(Cut cut, List<Space> worlds) throws IOException {
        try (View view = store.view()) {
            for (Space space : worlds) if (valid(view, space, cut)) return true;
            return false;
        }
    }

    Reply inspectBlock(RetraceContainers.Site site, Cut cut, long cursor, int limit, boolean transfers, boolean containers) throws IOException {
        Space world = site.space();
        try (View view = store.view()) {
            if (cut == null) {
                Edit fence = view.latest(point(world, FENCE, 0, 0, 0, 1, view.sequence(), Long.MAX_VALUE));
                cut = new Cut(authority, world.id, world.name, fence == null ? 0 : fence.transfer(), fence == null ? 0 : fence.seq());
            }
            var bounds = new Bounds(site.x(), site.y(), site.z(), site.x(), site.y(), site.z());
            Integer action = transfers ? Integer.valueOf(ITEM_TRANSFER) : containers ? null : Integer.valueOf(BLOCK_CHANGE);
            var filter = new Filter(0, Long.MIN_VALUE, Long.MAX_VALUE, 0, action, null, null);
            var request = new Request(Action.ACTIVITY, cut, bounds, cursor, limit, filter);
            if (!valid(view, world, cut)) return refuse(request, Status.STALE, "History Changed. Inspect This Position Again.");
            if (transfers && !containers) return refuse(request, Status.DENIED, "Container Access Required");
            if (cut.sequence() == 0) return success(request, Coverage.UNSEEN, 0, List.of());
            return observed(view, request, browse(request, view, world, containers, null, null));
        }
    }

    Reply read(Request request, List<Space> worlds, List<Action> actions, boolean containers) throws IOException {
        try (View view = store.view()) {
            return observed(view, request, read(view, request, worlds, actions, containers, null));
        }
    }

    Reply read(View view, Request request, List<Space> worlds, List<Action> actions, boolean containers, Predicate<Edit> matches) throws IOException {
        return read(view, request, worlds, actions, containers, matches, null);
    }

    Reply read(View view, Request request, List<Space> worlds, List<Action> actions, boolean containers, Predicate<Edit> matches, Predicate<Edit> excludeGap) throws IOException {
        worlds = directory.available(worlds);
        List<Entry> entries = new ArrayList<>();
        if (request.action() == Action.DISCOVER) {
            int start = (int) Math.min(request.after(), worlds.size());
            int remaining = MAX_BYTES - 256;
            for (int i = start; i < worlds.size(); i++) {
                remaining -= 128 + worlds.get(i).name.getBytes(StandardCharsets.UTF_8).length;
                if (entries.size() == request.limit() || remaining < 0) return success(request, Coverage.COMPLETE, i, entries);
                Space space = worlds.get(i);
                entries.add(dimension(view, space, view.latest(point(space, FENCE, 0, 0, 0, 1, view.sequence(), Long.MAX_VALUE))));
            }
            return success(request, Coverage.COMPLETE, 0, entries);
        }
        Cut cut = request.cut();
        Space space = worlds.stream().filter(s -> s.id == cut.incarnation() && s.name.equals(cut.dimension())).findFirst().orElse(null);
        if (space == null || !valid(view, space, cut)) return refuse(request, Status.STALE, "Unknown Committed Cut");
        switch (request.action()) {
            case CAPABILITIES -> {
                var legacyActions = actions.stream().filter(action -> !action.repairJob() && switch (action) {
                    case ACTIVITY, HEATMAP, HEATMAP_FINE, PLAYER_ACTIVITY, PLAYER_HEATMAP, SURFACES, SURFACE_PATCH, SURFACE_SEEK, SECTIONS, SLICES, TIMELINE, PLAYER_TIMELINE, TICKS, PLAYER_TICKS -> false;
                    default -> true;
                }).toList();
                for (int i = (int) Math.min(legacyActions.size(), request.after()); i < legacyActions.size(); i++) {
                    if (entries.size() == request.limit()) return success(request, Coverage.COMPLETE, i, entries);
                    Action action = legacyActions.get(i);
                    boolean blocked = pressure && (action == Action.EXECUTE || action == Action.UNDO || action == Action.REDO);
                    entries.add(new Capability(cut.tick(), action, !blocked, blocked ? "History Storage Full" : ""));
                }
                return success(request, Coverage.COMPLETE, 0, entries);
            }
            case RESOLVE, SURFACE_SEEK -> {
                Seek seek = request.params() instanceof Seek value ? value : null;
                long first = seek != null ? seek.first() : ((Filter) request.params()).first();
                long until = seek != null ? seek.time() : ((Filter) request.params()).until();
                Edit fence;
                if (first == 0) fence = view.latest(point(space, FENCE, 0, 0, 0, 1, cut.sequence(), until));
                else {
                    var result = view.page(point(space, FENCE, 0, 0, 0, first, cut.sequence(), Long.MAX_VALUE), 1, 8192);
                    if (result.gap()) return refuse(request, Status.MISSING, "Missing Committed Cut");
                    fence = result.edits().isEmpty() ? null : result.edits().getFirst();
                }
                if (fence == null) return refuse(request, Status.MISSING, "No Cut Recorded");
                var result = dimension(view, space, fence);
                if (seek != null) return seek(request, view, space, seek, result);
                return success(request, Coverage.COMPLETE, 0, List.of(result));
            }
            case SECTION, SURFACE -> { return projection(request, view, space); }
            case SURFACES, SECTIONS, SLICES -> { return surfaces(request, view, space); }
            case SURFACE_PATCH -> { return patch(request, view, space); }
            case COMPARE -> {
                Cut other = ((Compare) request.params()).other();
                if (!valid(view, space, other)) return refuse(request, Status.STALE, "Unknown Comparison Cut");
                if (cut.sequence() == other.sequence()) return success(request, Coverage.EMPTY, 0, List.of());
                Cut end = cut.sequence() > other.sequence() ? cut : other;
                long first = Math.min(cut.sequence(), other.sequence()) + 1;
                Filter scope = new Filter(first, Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null);
                Request changes = new Request(Action.INSPECT, end, request.bounds(), request.after(), request.limit(), scope);
                Reply page = browse(changes, view, space, containers, null, null);
                return success(request, page.coverage(), page.next(), page.entries());
            }
            case PREVIEW -> { return preview(request, view, space, containers); }
            case ACTIVITY, PLAYER_ACTIVITY, INSPECT, TRANSFERS -> { return browse(request, view, space, containers, matches, excludeGap); }
            case HEATMAP, HEATMAP_FINE, PLAYER_HEATMAP, TIMELINE, PLAYER_TIMELINE, TICKS, PLAYER_TICKS -> { return aggregate(request, view, space, containers); }
            default -> { return refuse(request, Status.UNSUPPORTED, "Action Unavailable"); }
        }
    }

    private Reply preview(Request request, View view, Space space, boolean containers) throws IOException {
        Filter f = (Filter) request.params();
        Bounds b = request.bounds();
        long last = request.cut().sequence();
        if (request.after() >= last) return success(request, Coverage.EMPTY, 0, List.of());
        long scope = Math.max(1, f.first());
        long first = Math.max(scope, request.after() + 1);
        if (f.actor() != 0 && f.actorId() == null) return refuse(request, Status.INVALID, "Select An Exact Actor");
        Integer action = f.action();
        if (!containers && (Integer.valueOf(ITEM_TRANSFER).equals(action) || f.transfer() != null))
            return refuse(request, Status.DENIED, "Container Access Required");
        Query query = new Query(first, last, f.from(), f.until(), space.id, space.name, b.minX(), b.minY(), b.minZ(),
            b.maxX(), b.maxY(), b.maxZ(), f.actor(), action, f.cause(), f.transfer(), null);
        var page = view.page(query, request.limit(), 96 << 10);
        List<Entry> entries = new ArrayList<>();
        var coverage = new ArrayList<Query>(4);
        coverageQueries(coverage, b, space, f, action, containers, scope, last);
        boolean gap = !view.retained(scope, last) || page.gap();
        for (Query check : coverage) if (view.latest(check) != null) gap = true;
        for (Edit edit : page.edits()) {
            gap |= edit.action() == COVERAGE_GAP;
            if (edit.action() == ITEM_TRANSFER && !containers) return refuse(request, Status.DENIED, "Container Access Required");
            Change value = change(edit);
            if (f.actorId() == null || f.actorId().equals(value.actorId())) entries.add(value);
        }
        Coverage status = gap ? Coverage.GAP : entries.isEmpty() ? Coverage.EMPTY : Coverage.COMPLETE;
        if (status == Coverage.EMPTY && page.next() == 0 && request.after() == 0 && b.minX() >> 4 == b.maxX() >> 4
                && b.minY() >> 4 == b.maxY() >> 4 && b.minZ() >> 4 == b.maxZ() >> 4) {
            var cell = new Cell(space, b.minX() >> 4, b.minY() >> 4, b.minZ() >> 4);
            if (view.latest(position(cell, SECTION, last)) == null) status = Coverage.UNSEEN;
        }
        long next = page.next();
        return success(request, status, next, entries);
    }

    private Reply browse(Request request, View view, Space space, boolean containers, Predicate<Edit> matches, Predicate<Edit> excludeGap) throws IOException {
        Filter filter = (Filter) request.params();
        boolean reverse = request.action() == Action.ACTIVITY || request.action() == Action.PLAYER_ACTIVITY;
        Integer action = request.action() == Action.TRANSFERS ? Integer.valueOf(ITEM_TRANSFER) : filter.action();
        if (!containers && (Integer.valueOf(ITEM_TRANSFER).equals(action) || filter.transfer() != null))
            return refuse(request, Status.DENIED, "Container Access Required");
        long sequence = request.cut().sequence();
        if (request.after() >= sequence) return success(request, sequence == 0 ? Coverage.UNSEEN : Coverage.EMPTY, 0, List.of());
        long first = browseFirst(view, filter, sequence), last = reverse ? sequence - request.after() : sequence;
        if (!reverse) first = Math.max(first, request.after() + 1);
        if (last < first) return success(request, Coverage.EMPTY, 0, List.of());

        boolean hidden = !containers && action == null;
        var queries = browseQueries(request.bounds(), space, filter, hidden ? Integer.valueOf(BLOCK_CHANGE) : action, containers, first, last);
        var page = view.browse(queries, request.cut().tick(), request.action() == Action.PLAYER_ACTIVITY ? authority : null,
            filter.actorId(), request.limit(), 96 << 10, reverse, filter.hideSpread(), matches, excludeGap);
        List<Entry> entries = new ArrayList<>();
        boolean gap = page.gap();
        for (Edit edit : page.edits()) {
            try {
                entries.add(change(edit));
            } catch (IllegalArgumentException | ArithmeticException damaged) {
                gap = true;
            }
        }
        long next = !reverse || page.next() == 0 ? page.next() : sequence - page.next() + 1;
        Coverage coverage = browseCoverage(request, view, first, gap, hidden, entries.isEmpty());
        if (request.action() == Action.INSPECT && coverage == Coverage.GAP) {
            String reason = view.retained(first, sequence) ? gapReason(page.gapAt()) : "Older Changes Have Expired. Select A More Recent Time";
            return new Reply(request.action(), request.cut(), Status.OK, coverage, next, reason, entries).checked(request);
        }
        return success(request, coverage, next, entries);
    }

    static String gapReason(Edit marker) {
        if (marker == null) return "Part Of The Saved History Could Not Be Read";
        String when = GAP_TIME.format(Instant.ofEpochMilli(marker.time()));
        if (marker.action() == UNKNOWN_CONTAINER) return "An Inventory Change Could Not Be Located At " + when;
        if (marker.action() != COVERAGE_GAP) return "A Change Could Not Be Verified At " + when;
        if (marker.dimension().startsWith("\0")) return "World Capture Was Interrupted At " + when + ". Select A Later Time";
        String position = marker.x() + ", " + marker.y() + ", " + marker.z();
        if (marker.cause() != 0) return "Inventory History Is Missing At " + position + " On " + when;
        return "Capture Was Interrupted At " + when + " In The 16 × 16 × 16 Section Starting At " + position + ". Select A Later Time Or Exclude This Section";
    }

    private Reply aggregate(Request request, View view, Space space, boolean containers) throws IOException {
        Filter filter = request.params() instanceof Heatmap grid ? grid.filter() : (Filter) request.params();
        Integer action = filter.action();
        if (!containers && (Integer.valueOf(ITEM_TRANSFER).equals(action) || filter.transfer() != null))
            return refuse(request, Status.DENIED, "Container Access Required");
        long sequence = request.cut().sequence();
        long first = browseFirst(view, filter, sequence), last = sequence - request.after();
        if (last < first) return success(request, Coverage.EMPTY, 0, List.of());

        Bounds b = request.bounds();
        boolean hidden = !containers && action == null;
        var queries = browseQueries(b, space, filter, hidden ? Integer.valueOf(BLOCK_CHANGE) : action, containers, first, last);
        long tick = request.cut().tick();
        if (request.action() == Action.TICKS || request.action() == Action.PLAYER_TICKS) {
            var points = new ArrayList<Moment>();
            var index = new RetraceActivity.Sink() {
                boolean gap;
                public boolean full() { return points.size() >= MAX_BUCKETS; }
                public void accept(RetraceActivity.Site site, int x, int z, long activityTick, long time, long sequence) {
                    if (site.gap() || activityTick > tick) {
                        gap = true;
                        return;
                    }
                    if (filter.hideSpread() && site.spread() || filter.actorId() != null && !filter.actorId().equals(site.actor())
                            || request.action() == Action.PLAYER_TICKS && !RetraceActivity.player(site.actor(), authority)) return;
                    if (!points.isEmpty() && points.getLast().time() == time) {
                        Moment last = points.getLast();
                        points.set(points.size() - 1, new Moment(last.sequence(), time, last.cause(), last.count() + 1));
                    } else points.add(new Moment(sequence, time, site.cause(), 1));
                }
            };
            var scan = view.aggregate(queries, tick, index);
            long next = scan.next() == 0 ? 0 : sequence - scan.next() + 1;
            return success(request, browseCoverage(request, view, first, index.gap || scan.gap(), hidden, points.isEmpty()), next,
                points.isEmpty() ? List.of() : List.of(new Ticks(tick, points)));
        }
        if (request.params() instanceof Filter) {
            Edit start = view.at(first);
            long end = view.at(sequence).time();
            long from = Math.max(0, filter.from() == Long.MIN_VALUE ? start == null ? 0 : start.time() : filter.from());
            long until = Math.max(from, filter.until() == Long.MAX_VALUE ? end : filter.until());
            var timeline = new Timeline(from, until, request.limit(), tick, filter.actorId(), request.action() == Action.PLAYER_TIMELINE ? authority : null);
            var scan = view.aggregate(queries, tick, filtered(filter, timeline::accept));
            long next = scan.next() == 0 ? 0 : sequence - scan.next() + 1;
            var entries = timeline.entries();
            return success(request, browseCoverage(request, view, first, timeline.gap || scan.gap(), hidden, entries.isEmpty()), next, entries);
        }
        var density = new HeatmapPage(b, ((Heatmap) request.params()).size(), tick, filter.actorId(), request.action() == Action.PLAYER_HEATMAP ? authority : null);
        var scan = view.aggregate(queries, tick, filtered(filter, density::accept));
        long next = scan.next() == 0 ? 0 : sequence - scan.next() + 1;
        Coverage coverage = browseCoverage(request, view, first, density.gap || scan.gap(), hidden, density.empty);
        return success(request, coverage, next, density.empty ? List.of() : List.of(density.entry(request.action())));
    }

    private static RetraceActivity.Sink filtered(Filter filter, RetraceActivity.Sink sink) {
        if (!filter.hideSpread()) return sink;
        return (site, x, z, tick, time, sequence) -> {
            if (!site.spread()) sink.accept(site, x, z, tick, time, sequence);
        };
    }

    private static long browseFirst(View view, Filter filter, long sequence) {
        long first = Math.max(1, filter.first());
        if (filter.first() == 0 && sequence >= view.threshold() && filter.from() == Long.MIN_VALUE) return Math.max(first, view.threshold());
        return first;
    }

    private static List<Query> browseQueries(Bounds b, Space space, Filter filter, Integer action, boolean containers, long first, long last) {
        var queries = new ArrayList<Query>(5);
        if (action == null || action == BLOCK_CHANGE || action == ITEM_TRANSFER) {
            queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.name, b.minX(), b.minY(), b.minZ(),
                b.maxX(), b.maxY(), b.maxZ(), filter.actor(), action, filter.hideSpread() ? null : filter.cause(), filter.transfer(), null));
        }
        coverageQueries(queries, b, space, filter, action, containers, first, last);
        return queries;
    }

    private static void coverageQueries(List<Query> queries, Bounds b, Space space, Filter filter, Integer action, boolean containers, long first, long last) {
        queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.name, b.minX() & ~15, b.minY() & ~15, b.minZ() & ~15,
            b.maxX() | 15, b.maxY() | 15, b.maxZ() | 15, 0, COVERAGE_GAP, 0, null, null));
        queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.metadata(), 0, 0, 0, 0, 0, 0,
            0, COVERAGE_GAP, null, null, null));
        if (containers && (action == null || action == ITEM_TRANSFER || action == COVERAGE_GAP)) {
            queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.name, b.minX(), b.minY(), b.minZ(),
                b.maxX(), b.maxY(), b.maxZ(), 0, COVERAGE_GAP, null, null, null));
            queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.metadata(), 0, 0, 0, 0, 0, 0,
                0, UNKNOWN_CONTAINER, null, null, null));
        }
    }

    private static Coverage browseCoverage(Request request, View view, long first, boolean gap, boolean hidden, boolean empty) {
        if (gap || !view.retained(first, request.cut().sequence())) return Coverage.GAP;
        if (hidden) return Coverage.HIDDEN;
        return empty ? Coverage.EMPTY : Coverage.COMPLETE;
    }

    private static Reply observed(View view, Request request, Reply reply) throws IOException {
        if (!request.action().search() || reply.status() != Status.OK || reply.coverage() != Coverage.EMPTY || reply.next() != 0) return reply;
        var observation = probeCoverage(view, request, 0);
        return success(request, observation.coverage(), 0, List.of());
    }

    record CoverageProbe(Coverage coverage, long next) {}

    static CoverageProbe probeCoverage(View view, Request request, long cursor) throws IOException {
        Bounds b = request.bounds();
        int x = b.minX() >> 4, y = b.minY() >> 4, z = b.minZ() >> 4;
        if (request.after() != 0 || x != b.maxX() >> 4 || y != b.maxY() >> 4 || z != b.maxZ() >> 4)
            return new CoverageProbe(Coverage.EMPTY, 0);
        Cut cut = request.cut();
        if (request.params() instanceof Compare compare && compare.other().sequence() > cut.sequence()) cut = compare.other();
        long last = cursor == 0 ? cut.sequence() : cursor - 1;
        var observed = view.probe(new Query(1, last, Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), "\0" + cut.dimension(),
            x, y, z, x, y, z, 0, SECTION, null, null, null));
        if (observed.gap()) return new CoverageProbe(Coverage.GAP, 0);
        if (!observed.edits().isEmpty()) return new CoverageProbe(Coverage.EMPTY, 0);
        if (observed.next() != 0) return new CoverageProbe(Coverage.GAP, observed.next());
        return new CoverageProbe(Coverage.UNSEEN, 0);
    }

    private static final class Timeline {
        private final long from, until, width, tick;
        private final UUID actor, authority;
        private final int[] blocks, transfers, repairs;
        private final boolean[] gaps;
        private boolean gap;

        Timeline(long from, long until, int size, long tick, UUID actor, UUID authority) {
            this.from = from;
            this.until = until;
            this.width = (until - from) / size + 1;
            this.tick = tick;
            this.actor = actor;
            this.authority = authority;
            blocks = new int[size];
            transfers = new int[size];
            repairs = new int[size];
            gaps = new boolean[size];
        }

        void accept(RetraceActivity.Site site, int x, int z, long activityTick, long time, long sequence) {
            int index = (int) ((Math.clamp(time, from, until) - from) / width);
            if (site.gap() || activityTick > tick) gap = gaps[index] = true;
            else if ((authority == null || RetraceActivity.player(site.actor(), authority)) && (actor == null || actor.equals(site.actor()))) {
                if (site.action() == ITEM_TRANSFER) transfers[index]++;
                else blocks[index]++;
                if (site.cause() == 10) repairs[index]++;
            }
        }

        List<Entry> entries() {
            List<Entry> result = new ArrayList<>();
            for (int i = 0; i < blocks.length; i++) {
                if (blocks[i] == 0 && transfers[i] == 0 && !gaps[i]) continue;
                long start = from + i * width;
                result.add(new Interval(tick, start, start + Math.min(until - start, width - 1), blocks[i], transfers[i], repairs[i], gaps[i]));
            }
            return result;
        }
    }

    private static final class HeatmapPage {
        private final int size, x, z, width, height;
        private final int[] counts;
        private final long tick;
        private final UUID actor, authority;
        private boolean gap;
        private boolean empty = true;

        HeatmapPage(Bounds bounds, int size, long tick, UUID actor, UUID authority) {
            this.size = size;
            x = Math.floorDiv(bounds.minX(), size);
            z = Math.floorDiv(bounds.minZ(), size);
            width = Math.floorDiv(bounds.maxX(), size) - x + 1;
            height = Math.floorDiv(bounds.maxZ(), size) - z + 1;
            counts = new int[width * height];
            this.tick = tick;
            this.actor = actor;
            this.authority = authority;
        }

        void accept(RetraceActivity.Site site, int blockX, int blockZ, long activityTick, long time, long sequence) {
            if (site.gap() || activityTick > tick) gap = true;
            else if ((authority == null || RetraceActivity.player(site.actor(), authority)) && (actor == null || actor.equals(site.actor()))) {
                int column = Math.floorDiv(blockX, size) - x;
                int row = Math.floorDiv(blockZ, size) - z;
                counts[column + row * width]++;
                empty = false;
            }
        }

        Entry entry(Action action) {
            if (action != Action.HEATMAP) return new DensityGrid(tick, x * size, z * size, width, height, counts);
            var result = new ArrayList<Bucket>();
            for (int column = 0; column < width; column++) {
                for (int row = 0; row < height; row++) {
                    int count = counts[column + row * width];
                    if (count != 0) result.add(new Bucket((x + column) * size, (z + row) * size, count));
                }
            }
            return new Density(tick, result);
        }
    }

    private byte[] portable(Edit sample, Edit light) throws IOException {
        var key = new ProjectionKey(false, sample.digest(), light == null ? null : light.digest(), 0);
        Encoded known = encoded.get(key);
        if (known != null) return known.bytes;
        byte[] bytes = section(sample, light).encode();
        remember(key, new Encoded(bytes, 0, Map.of()));
        return bytes;
    }

    private record SurfaceRead(RetraceTerrain source, Map<Long, RetraceReader.Stamp> stamps) {
        SurfaceRead() { this(new RetraceTerrain(), new HashMap<>()); }
    }

    private byte[] surfaceBytes(View view, Edit sample, SurfaceRead read, boolean reuse, int ceiling) throws IOException {
        var key = new ProjectionKey(true, sample.digest(), null, ceiling);
        Encoded known = encoded.get(key);
        if (known != null && view.verifies(known.generation, known.proof, read.stamps)) return reuse ? NO_SURFACE : known.bytes;
        Volume volume = volumes.get(sample.digest());
        boolean resident = volume != null && view.verifies(volume.generation, volume.proof, read.stamps);
        var root = resident ? null : read.source.resolve(view, sample.content(), read.stamps);
        if (reuse && known == null) return NO_SURFACE;
        byte[] data;
        if (known != null) data = known.bytes;
        else {
            var terrain = resident ? volume.terrain : root.restore();
            if (ceiling != Integer.MAX_VALUE && (terrain.center() == null || ceiling < terrain.minY() || ceiling >= terrain.maxY())) return null;
            data = ceiling == Integer.MAX_VALUE ? terrain.bytes() : ChunkModule.project(terrain, ceiling);
            if (!resident && terrain.center() != null) {
                long weight = terrain.account(new Object()) + read.stamps.size() * 96L + data.length;
                var entry = new Volume(terrain, view.generation(), Map.copyOf(read.stamps), weight);
                Volume old = volumes.put(sample.digest(), entry);
                volumeBytes += weight - (old == null ? 0 : old.weight);
                while (volumes.size() > 96 || volumeBytes > 12 << 20) volumeBytes -= volumes.pollFirstEntry().getValue().weight;
            }
        }
        if (data == null || data.length == 0) throw new IOException("Invalid Historical Surface");
        remember(key, new Encoded(data, view.generation(), Map.copyOf(read.stamps)));
        return reuse ? NO_SURFACE : data;
    }

    private void remember(ProjectionKey key, Encoded value) {
        Encoded previous = encoded.put(key, value);
        encodedBytes += value.weight() - (previous == null ? 0 : previous.weight());
        while (encoded.size() > 128 || encodedBytes > 4 << 20) encodedBytes -= encoded.pollFirstEntry().getValue().weight();
    }

    private record ProjectionSource(Edit sample, Edit light, Coverage coverage, boolean relighting) {
        static final ProjectionSource GAP = new ProjectionSource(null, null, Coverage.GAP, false);
        static final ProjectionSource UNSEEN = new ProjectionSource(null, null, Coverage.UNSEEN, false);
        static final ProjectionSource RELIGHTING = new ProjectionSource(null, null, Coverage.GAP, true);

        Edit revision() { return light != null && light.seq() > sample.seq() ? light : sample; }
    }

    private ProjectionSource projectionSource(View view, Space space, int x, int y, int z, long sequence, boolean map,
                                               Map<Long, RetraceReader.Stamp> stamps) throws IOException {
        Cell cell = new Cell(space, x, y, z);
        Edit sample = view.latest(position(cell, map ? SURFACE : SECTION, sequence), stamps);
        if (sample == null) return ProjectionSource.UNSEEN;
        if (!view.retained(sample.seq(), sequence)) return ProjectionSource.GAP;
        Edit lost = view.latest(point(space, COVERAGE_GAP, 0, 0, 0, sample.seq() + 1, sequence, Long.MAX_VALUE), stamps);
        Query gap = new Query(sample.seq() + 1, sequence, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.name,
            x << 4, map ? Integer.MIN_VALUE : y << 4, z << 4, x << 4, map ? Integer.MAX_VALUE : y << 4, z << 4, 0, COVERAGE_GAP, 0, null, null);
        if (lost != null || view.latest(gap, stamps) != null) return ProjectionSource.GAP;
        if (map) return new ProjectionSource(sample, null, Coverage.COMPLETE, false);
        Edit light = view.latest(position(cell, LIGHT, sequence), stamps);
        if (light != null && !view.retained(light.seq(), sequence)) return ProjectionSource.GAP;
        long confirmed = light == null ? sample.seq() : Math.max(sample.seq(), light.seq());
        if (confirmed < sequence) {
            Edit pending = view.latest(new Query(confirmed + 1, sequence, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.metadata(),
                x - 1, y - 1, z - 1, x + 1, Integer.MAX_VALUE, z + 1, 0, LIGHT_PENDING, null, null, null), stamps);
            if (pending != null && view.latest(point(space, LIGHT_CHECK, x, y, z, pending.seq() + 1, sequence, Long.MAX_VALUE), stamps) == null)
                return ProjectionSource.RELIGHTING;
        }
        return new ProjectionSource(sample, light, Coverage.COMPLETE, false);
    }

    private Reply projection(Request request, View view, Space space) throws IOException {
        Bounds b = request.bounds();
        int x = b.minX() >> 4, y = b.minY() >> 4, z = b.minZ() >> 4;
        boolean map = request.action() == Action.SURFACE;
        if (x != b.maxX() >> 4 || z != b.maxZ() >> 4 || !map && y != b.maxY() >> 4) return refuse(request, Status.INVALID, "Select One Section Or Chunk");
        SurfaceRead read = map ? new SurfaceRead() : null;
        var source = projectionSource(view, space, x, y, z, request.cut().sequence(), map, read == null ? null : read.stamps);
        if (source.relighting) return new Reply(request.action(), request.cut(), Status.OK, Coverage.GAP, 0, "Light Update Pending", List.of());
        if (source.coverage != Coverage.COMPLETE) return success(request, source.coverage, 0, List.of());
        byte[] data;
        try {
            data = map ? surfaceBytes(view, source.sample, read, false, Integer.MAX_VALUE) : portable(expand(view, source.sample), expand(view, source.light));
        } catch (IOException | IllegalArgumentException damaged) {
            return success(request, Coverage.GAP, 0, List.of());
        }
        Edit sample = source.revision();
        if (request.after() > (data.length - 1) / MAX_PART) return refuse(request, Status.INVALID, "Unknown Projection Part");
        int part = (int) request.after(), start = part * MAX_PART, end = Math.min(start + MAX_PART, data.length);
        var entry = new Projection(sample.transfer(), sample.seq(), x, map ? 0 : y, z, Coverage.COMPLETE, part, end == data.length, Arrays.copyOfRange(data, start, end));
        return success(request, Coverage.COMPLETE, entry.last() ? 0 : part + 1, List.of(entry));
    }

    private Reply seek(Request request, View view, Space space, Seek seek, Dimension target) throws IOException {
        Bounds bounds = request.bounds();
        int limit = request.limit() - 1;
        List<Entry> entries = new ArrayList<>();
        entries.add(target);
        if (seek.base() != null) {
            var delta = patch(new Request(Action.SURFACE_PATCH, target.cut(), bounds, 0, limit, new Compare(seek.base())), view, space);
            if (delta.status() != Status.OK || delta.coverage() != Coverage.COMPLETE)
                return success(request, Coverage.GAP, 0, entries);
            entries.addAll(delta.entries());
        } else {
            int x = (int) (((long) bounds.minX() + bounds.maxX()) >> 5);
            int z = (int) (((long) bounds.minZ() + bounds.maxZ()) >> 5);
            List<SurfaceCell> cells = new ArrayList<>();
            for (int radius = 0; radius <= 4 && cells.size() < limit; radius++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    for (int dx = -radius; dx <= radius && cells.size() < limit; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                        if (x + dx < bounds.minX() >> 4 || x + dx > bounds.maxX() >> 4
                                || z + dz < bounds.minZ() >> 4 || z + dz > bounds.maxZ() >> 4) continue;
                        cells.add(new SurfaceCell(x + dx, z + dz, 0));
                    }
                }
            }
            var initial = surfaces(new Request(Action.SURFACES, target.cut(), bounds, 0, cells.size(), new Surfaces(cells)), view, space);
            for (Entry entry : initial.entries()) if (((Projection) entry).last()) entries.add(entry);
        }
        return success(request, Coverage.COMPLETE, 0, entries);
    }

    private Reply patch(Request request, View view, Space space) throws IOException {
        Cut base = ((Compare) request.params()).other();
        if (!valid(view, space, base)) return refuse(request, Status.STALE, "Recorded Map Changed");
        long first = Math.min(base.sequence(), request.cut().sequence()) + 1;
        long last = Math.max(base.sequence(), request.cut().sequence());
        if (first > last) return success(request, Coverage.COMPLETE, 0, List.of());
        if (!view.retained(Math.max(1, first - 1), last) || view.latest(point(space, COVERAGE_GAP, 0, 0, 0, first, last, Long.MAX_VALUE)) != null)
            return success(request, Coverage.GAP, 0, List.of());
        Bounds b = request.bounds();
        var surfaces = new Query(first, last, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.metadata(),
            b.minX() >> 4, 0, b.minZ() >> 4, b.maxX() >> 4, 0, b.maxZ() >> 4, 0, SURFACE, null, null, null);
        var gaps = new Query(first, last, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.name,
            b.minX() & ~15, Integer.MIN_VALUE, b.minZ() & ~15, b.maxX() | 15, Integer.MAX_VALUE, b.maxZ() | 15, 0, COVERAGE_GAP, 0, null, null);
        var dirty = new HashSet<SurfaceCell>();
        Predicate<Edit> collect = edit -> {
            int shift = edit.action() == SURFACE ? 0 : 4;
            dirty.add(new SurfaceCell(edit.x() >> shift, edit.z() >> shift, 0));
            return dirty.size() <= request.limit();
        };
        if (!view.visit(surfaces, 4096, 8 << 20, collect) || !view.visit(gaps, 512, 512 << 10, collect))
            return success(request, Coverage.GAP, 0, List.of());
        if (dirty.isEmpty()) return success(request, Coverage.COMPLETE, 0, List.of());
        var cells = new Surfaces(List.copyOf(dirty));
        var page = surfaces(new Request(Action.SURFACES, request.cut(), b, 0, dirty.size(), cells), view, space);
        if (page.next() != 0 || page.entries().stream().anyMatch(entry -> !((Projection) entry).last()))
            return success(request, Coverage.GAP, 0, List.of());
        return success(request, Coverage.COMPLETE, 0, page.entries());
    }

    private Reply surfaces(Request request, View view, Space space) {
        List<SurfaceCell> cells = ((Surfaces) request.params()).cells();
        boolean map = request.action() != Action.SECTIONS;
        int ceiling = request.action() == Action.SLICES ? request.bounds().minY() : Integer.MAX_VALUE;
        int y = map ? 0 : request.bounds().minY() >> 4;
        int position = (int) request.after();
        int end = Math.min(cells.size(), position + request.limit());
        int remaining = MAX_SURFACE_BYTES - 2048;
        List<Entry> entries = new ArrayList<>(end - position);
        var read = new SurfaceRead();
        for (; position < end; position++) {
            SurfaceCell cell = cells.get(position);
            Projection entry;
            try {
                var source = projectionSource(view, space, cell.x(), y, cell.z(), request.cut().sequence(), map, read.stamps);
                if (source.coverage != Coverage.COMPLETE) entry = missingSurface(cell, y, source.coverage);
                else {
                    Edit sample = source.revision();
                    boolean reuse = sample.seq() == cell.knownSequence();
                    byte[] data = map ? surfaceBytes(view, sample, read, reuse, ceiling)
                        : reuse ? NO_SURFACE : portable(expand(view, source.sample), expand(view, source.light));
                    if (data == null) {
                        entries.add(missingSurface(cell, y, Coverage.UNSEEN));
                        continue;
                    }
                    boolean fits = data.length <= MAX_SURFACE_BYTES - 2048;
                    if (fits && data.length > remaining) break;
                    entry = new Projection(sample.transfer(), sample.seq(), cell.x(), y, cell.z(), Coverage.COMPLETE, 0,
                        fits, fits ? data : NO_SURFACE);
                }
            } catch (IOException | IllegalArgumentException damaged) {
                entry = missingSurface(cell, y, Coverage.GAP);
            }
            entries.add(entry);
            remaining -= entry.size();
        }
        return success(request, Coverage.COMPLETE, position == cells.size() ? 0 : position, entries);
    }

    private static Projection missingSurface(SurfaceCell cell, int y, Coverage coverage) {
        return new Projection(0, 0, cell.x(), y, cell.z(), coverage, 0, true, NO_SURFACE);
    }

    @Override public void close() throws IOException {
        Thread task = maintenance;
        if (task != null) {
            task.interrupt();
            try {
                task.join(3000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
        store.close();
    }
}
