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

import static restudio.resync.modules.RetraceActivity.UNKNOWN_CONTAINER;
import static restudio.resync.protocol.Retrace.*;

final class RetraceHistory implements AutoCloseable {
    private static final int SECTION = -1, SURFACE = -2, FENCE = -3, LIGHT = -5, LIGHT_PENDING = -7, LIGHT_CHECK = -8;
    private static final Content EMPTY = new Content(new byte[0]);
    private static final byte[] NO_SURFACE = new byte[0];
    private final UUID authority;
    private final RetraceStore store;
    private final Content.Pool payloads = new Content.Pool();
    private final RetraceWorlds directory;
    private final LinkedHashMap<Column, Digest> surfaces = new LinkedHashMap<>(128, 0.75f, true);
    private record Sample(RetraceSection current, Anchor blocks, Anchor light) {}
    private final LinkedHashMap<Cell, Sample> resident = new LinkedHashMap<>(128, 0.75f, true);
    private long sequence;
    private long floor;
    private volatile Thread maintenance;
    private volatile boolean pressure;
    private volatile boolean online, backlog;
    private final Map<String, TreeMap<Long, Cut>> clocks = new HashMap<>();
    private final Map<Long, TreeMap<Long, Cut>> incarnations = new HashMap<>();
    private record ProjectionKey(boolean surface, Digest block, Digest light) {}
    private record Encoded(byte[] bytes, long generation, Map<Long, RetraceReader.Stamp> proof) {
        int weight() { return bytes.length + proof.size() * 96; }
    }
    private final LinkedHashMap<ProjectionKey, Encoded> encoded = new LinkedHashMap<>(32, 0.75f, true);
    private int encodedBytes;
    private final Map<String, Space> active = new HashMap<>();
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
    record Evidence(int index, String before, String after, UUID actor, int cause, UUID operation, long group, String restriction) {}

    RetraceHistory(Path path, UUID authority) throws IOException {
        this.authority = authority;
        store = new RetraceStore(path.resolve(authority.toString()), RetraceStore.Codec.MIXED, null);
        try (View view = store.view()) {
            directory = new RetraceWorlds(path.resolve(authority.toString()));
            sequence = view.sequence();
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
                if (store.cool(budget, usage.first(), this::cooperate)) pressure = store.usage(cutoff, bytes).bytes() >= bytes;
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

    static Change change(Edit edit) {
        var in = new ReBit.Reader(edit.data(), 17000);
        long tick = in.number();
        String before = text(in), after = text(in);
        ItemTransfer item = null;
        if (edit.action() == ITEM_TRANSFER) {
            item = new ItemTransfer(text(in), Math.toIntExact(in.signed()), text(in), Math.toIntExact(in.signed()), text(in), text(in), in.size(Integer.MAX_VALUE));
        }
        UUID id = in.remaining() == 0 ? null : new UUID(in.fixed64(), in.fixed64());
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
                0, COVERAGE_GAP, null, null, null)) != null;
        }
    }

    private static boolean custom(RetraceSection section, int index) {
        for (var entry : section.providers()) if (entry.index() == index) return true;
        return false;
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
            if (custom(section, i) || prior != null && custom(prior, i)) restriction = "Custom Content Requires Its Provider";
            Content content = audit(tick, item.before, item.after, item.actor, item.operation, restriction);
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
                        Content payload = changes.computeIfAbsent(new Transition(before, after), change -> audit(tick, change.before(), change.after(), null));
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
        try {
            if (prior == null) {
                Edit old = revision(cell, SECTION);
                if (old != null && old.seq() >= floor) {
                    Edit light = revision(cell, LIGHT);
                    try (View view = store.view()) {
                        prior = section(expand(view, old), expand(view, light));
                    }
                    missed |= old.transfer() < epoch || light != null && light.seq() < floor || lost(cell, old.seq());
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
        Trace trace = evidence(batch, frame, prior, time, tick, missed);
        if (prior != null && prior != section) {
            var diff = compare(batch, frame, prior, trace, time, tick);
            changed = diff.changed;
            consistent = diff.consistent;
            different = diff.different;
            relit = diff.relit;
        }
        if (changed && consistent) lighting(batch, cell, LIGHT_PENDING, 0, time, tick);
        boolean reset = missed || trace.invalid;
        if (different || reset) blocks = storeBlocks(batch, frame, time, tick, reset ? null : blocks);
        if (relit || reset) lightBase = storeLight(batch, frame, time, tick, reset ? null : lightBase);
        boolean projected = surface != null && surface(batch, parts, new Column(cell), surface, time, tick, missed, false);
        if (consistent && (frame.checkLight || changed) && (!different && !relit || surface != null && !projected))
            lighting(batch, cell, LIGHT_CHECK, surface != null ? 1 : 0, time, tick);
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
            if (!page.edits().isEmpty()) first = page.edits().getFirst().seq();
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

    boolean consecutive(Cut cut, Change prior, long next) throws IOException {
        if (next == prior.sequence() + 1) return true;
        try (View view = store.view()) {
            return view.latest(new Query(prior.sequence() + 1, next - 1, Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
                prior.x(), prior.y(), prior.z(), prior.x(), prior.y(), prior.z(), 0, null, null, null, null)) == null;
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

    Edit latest(Cut cut, int x, int y, int z) throws IOException { return latest(cut, x, y, z, false); }

    Edit latest(Cut cut, int x, int y, int z, boolean audit) throws IOException {
        try (View view = store.view()) {
            Query point = new Query(1, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
                x, y, z, x, y, z, 0, null, null, null, null);
            Edit last = view.latest(point);
            if (audit) return last;
            if (last == null || last.seq() < view.threshold() || last.action() != BLOCK_CHANGE && last.action() != ITEM_TRANSFER) return null;
            Query stale = new Query(last.seq() + 1, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), cut.dimension(),
                x & ~15, y & ~15, z & ~15, x | 15, y | 15, z | 15, 0, COVERAGE_GAP, null, null, null);
            Query global = new Query(last.seq() + 1, view.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, cut.incarnation(), "\0" + cut.dimension(),
                0, 0, 0, 0, 0, 0, 0, COVERAGE_GAP, null, null, null);
            return view.latest(stale) == null && view.latest(global) == null ? last : null;
        }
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
                Edit fence = view.latest(point(world, FENCE, 0, 0, 0, 1, sequence, Long.MAX_VALUE));
                cut = new Cut(authority, world.id, world.name, fence == null ? 0 : fence.transfer(), fence == null ? 0 : fence.seq());
            }
            var bounds = new Bounds(site.x(), site.y(), site.z(), site.x(), site.y(), site.z());
            Integer action = transfers ? Integer.valueOf(ITEM_TRANSFER) : containers ? null : Integer.valueOf(BLOCK_CHANGE);
            var filter = new Filter(0, Long.MIN_VALUE, Long.MAX_VALUE, 0, action, null, null);
            var request = new Request(Action.ACTIVITY, cut, bounds, cursor, limit, filter);
            if (!valid(view, world, cut)) return refuse(request, Status.STALE, "History Changed. Inspect This Position Again.");
            if (transfers && !containers) return refuse(request, Status.DENIED, "Container Access Required");
            if (cut.sequence() == 0) return success(request, Coverage.UNSEEN, 0, List.of());
            return inspect(request, view, world, containers);
        }
    }

    Reply read(Request request, List<Space> worlds, List<Action> actions, boolean containers) throws IOException {
        try (View view = store.view()) {
            worlds = directory.available(worlds);
            List<Entry> entries = new ArrayList<>();
            if (request.action() == Action.DISCOVER) {
                int start = (int) Math.min(request.after(), worlds.size());
                int remaining = MAX_BYTES - 256;
                for (int i = start; i < worlds.size(); i++) {
                    remaining -= 128 + worlds.get(i).name.getBytes(StandardCharsets.UTF_8).length;
                    if (entries.size() == request.limit() || remaining < 0) return success(request, Coverage.COMPLETE, i, entries);
                    Space space = worlds.get(i);
                    entries.add(dimension(view, space, view.latest(point(space, FENCE, 0, 0, 0, 1, sequence, Long.MAX_VALUE))));
                }
                return success(request, Coverage.COMPLETE, 0, entries);
            }
            Cut cut = request.cut();
            Space space = worlds.stream().filter(s -> s.id == cut.incarnation() && s.name.equals(cut.dimension())).findFirst().orElse(null);
            if (space == null || !valid(view, space, cut)) return refuse(request, Status.STALE, "Unknown Committed Cut");
            switch (request.action()) {
                case CAPABILITIES -> {
                    var legacyActions = actions.stream().filter(action -> switch (action) {
                        case ACTIVITY, HEATMAP, HEATMAP_FINE, PLAYER_ACTIVITY, PLAYER_HEATMAP, SURFACES -> false;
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
                case RESOLVE -> {
                    Filter filter = (Filter) request.params();
                    Edit fence;
                    if (filter.first() == 0) fence = view.latest(point(space, FENCE, 0, 0, 0, 1, cut.sequence(), filter.until()));
                    else {
                        var result = view.page(point(space, FENCE, 0, 0, 0, filter.first(), cut.sequence(), Long.MAX_VALUE), 1, 8192);
                        if (result.gap()) return refuse(request, Status.MISSING, "Missing Committed Cut");
                        fence = result.edits().isEmpty() ? null : result.edits().getFirst();
                    }
                    if (fence == null) return refuse(request, Status.MISSING, "No Cut Recorded");
                    return success(request, Coverage.COMPLETE, 0, List.of(dimension(view, space, fence)));
                }
                case SECTION, SURFACE -> { return projection(request, view, space); }
                case SURFACES -> { return surfaces(request, view, space); }
                case INSPECT, COMPARE, TRANSFERS, PREVIEW, ACTIVITY -> { return inspect(request, view, space, containers); }
                case PLAYER_ACTIVITY -> { return playerActivity(request, view, space, containers); }
                case HEATMAP, HEATMAP_FINE, PLAYER_HEATMAP -> { return heatmap(request, view, space, containers); }
                default -> { return refuse(request, Status.UNSUPPORTED, "Action Unavailable"); }
            }
        }
    }

    private Reply inspect(Request request, View view, Space space, boolean containers) throws IOException {
        long first = 1, last = request.cut().sequence();
        Filter f;
        if (request.params() instanceof Compare compare) {
            if (!valid(view, space, compare.other())) return refuse(request, Status.STALE, "Unknown Comparison Cut");
            first = Math.min(last, compare.other().sequence()) + 1;
            last = Math.max(last, compare.other().sequence());
            f = new Filter(0, Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null);
        } else f = (Filter) request.params();
        Bounds b = request.bounds();
        if (request.after() >= last) return success(request, Coverage.EMPTY, 0, List.of());
        long scope = Math.max(first, f.first());
        if (f.first() == 0 && request.action() != Action.COMPARE && request.action() != Action.PREVIEW
                && last >= view.threshold() && f.from() == Long.MIN_VALUE) scope = Math.max(scope, view.threshold());
        boolean recent = request.action() == Action.ACTIVITY;
        first = recent ? scope : Math.max(scope, request.after() + 1);
        long end = recent ? last - request.after() : last;
        if (first > end) return success(request, Coverage.EMPTY, 0, List.of());
        if (f.actor() != 0 && f.actorId() == null && request.action() == Action.PREVIEW)
            return refuse(request, Status.INVALID, "Select An Exact Actor");
        Integer action = f.action();
        if (request.action() == Action.TRANSFERS) action = ITEM_TRANSFER;
        if (!containers && (Integer.valueOf(ITEM_TRANSFER).equals(action) || f.transfer() != null))
            return refuse(request, Status.DENIED, "Container Access Required");
        Query query = new Query(first, end, f.from(), f.until(), space.id, space.name, b.minX(), b.minY(), b.minZ(),
            b.maxX(), b.maxY(), b.maxZ(), f.actor(), action, f.cause(), f.transfer(), null);
        var page = recent ? view.recent(query, request.limit(), 96 << 10) : view.page(query, request.limit(), 96 << 10);
        List<Entry> entries = new ArrayList<>();
        Query coverage = new Query(scope, last, f.from(), f.until(), space.id, space.name,
            b.minX() & ~15, b.minY() & ~15, b.minZ() & ~15, b.maxX() | 15, b.maxY() | 15, b.maxZ() | 15, 0, COVERAGE_GAP, null, null, null);
        var gaps = view.page(coverage, 1, 32768);
        Edit lost = view.latest(point(space, COVERAGE_GAP, 0, 0, 0, scope, last, f.until()));
        boolean gap = !view.retained(scope, last) || page.gap() || gaps.gap() || !gaps.edits().isEmpty() || lost != null && lost.time() >= f.from();
        if (containers && (action == null || action == ITEM_TRANSFER)) {
            var unsupported = view.latest(point(space, UNKNOWN_CONTAINER, 0, 0, 0, scope, last, f.until()));
            gap |= unsupported != null && unsupported.time() >= f.from();
        }
        boolean hidden = false;
        for (Edit edit : page.edits()) {
            gap |= edit.action() == COVERAGE_GAP;
            if (edit.action() == ITEM_TRANSFER && !containers) {
                if (request.action() == Action.PREVIEW) return refuse(request, Status.DENIED, "Container Access Required");
                hidden = true;
                continue;
            }
            Change value = change(edit);
            if (f.actorId() == null || f.actorId().equals(value.actorId())) entries.add(value);
        }
        Coverage status = gap ? Coverage.GAP : hidden ? Coverage.HIDDEN : entries.isEmpty() ? Coverage.EMPTY : Coverage.COMPLETE;
        if (status == Coverage.EMPTY && page.next() == 0 && request.after() == 0 && b.minX() >> 4 == b.maxX() >> 4
                && b.minY() >> 4 == b.maxY() >> 4 && b.minZ() >> 4 == b.maxZ() >> 4) {
            var cell = new Cell(space, b.minX() >> 4, b.minY() >> 4, b.minZ() >> 4);
            if (view.latest(position(cell, SECTION, last)) == null) status = Coverage.UNSEEN;
        }
        long next = recent && page.next() != 0 ? last - page.next() + 1 : page.next();
        return success(request, status, next, entries);
    }

    private Reply playerActivity(Request request, View view, Space space, boolean containers) throws IOException {
        Filter filter = (Filter) request.params();
        Integer action = filter.action();
        if (!containers && (Integer.valueOf(ITEM_TRANSFER).equals(action) || filter.transfer() != null))
            return refuse(request, Status.DENIED, "Container Access Required");
        long sequence = request.cut().sequence();
        long first = browseFirst(view, filter, sequence), last = sequence - request.after();
        if (last < first) return success(request, Coverage.EMPTY, 0, List.of());

        boolean hidden = !containers && action == null;
        var queries = browseQueries(request.bounds(), space, filter, hidden ? Integer.valueOf(BLOCK_CHANGE) : action, containers, first, last);
        var page = view.players(queries, request.cut().tick(), authority, filter.actorId(), request.limit(), 96 << 10);
        List<Entry> entries = new ArrayList<>();
        boolean gap = page.gap();
        for (Edit edit : page.edits()) {
            try {
                entries.add(change(edit));
            } catch (IllegalArgumentException | ArithmeticException damaged) {
                gap = true;
            }
        }
        long next = page.next() == 0 ? 0 : sequence - page.next() + 1;
        Coverage coverage = browseCoverage(request, view, space, first, next, gap, hidden, entries.isEmpty());
        return success(request, coverage, next, entries);
    }

    private Reply heatmap(Request request, View view, Space space, boolean containers) throws IOException {
        Heatmap heatmap = (Heatmap) request.params();
        Filter filter = heatmap.filter();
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
        var density = new HeatmapPage(b, heatmap.size(), tick, filter.actorId(), request.action() == Action.PLAYER_HEATMAP ? authority : null);
        var scan = view.aggregate(queries, tick, density::accept);
        long next = scan.next() == 0 ? 0 : sequence - scan.next() + 1;
        Coverage coverage = browseCoverage(request, view, space, first, next, density.gap || scan.gap(), hidden, density.empty);
        return success(request, coverage, next, density.empty ? List.of() : List.of(density.entry(request.action())));
    }

    private static long browseFirst(View view, Filter filter, long sequence) {
        long first = Math.max(1, filter.first());
        if (filter.first() == 0 && sequence >= view.threshold() && filter.from() == Long.MIN_VALUE) return Math.max(first, view.threshold());
        return first;
    }

    private static List<Query> browseQueries(Bounds b, Space space, Filter filter, Integer action, boolean containers, long first, long last) {
        var queries = new ArrayList<Query>(4);
        if (action == null || action == BLOCK_CHANGE || action == ITEM_TRANSFER) {
            queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.name, b.minX(), b.minY(), b.minZ(),
                b.maxX(), b.maxY(), b.maxZ(), filter.actor(), action, filter.cause(), filter.transfer(), null));
        }
        queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.name, b.minX() & ~15, b.minY() & ~15, b.minZ() & ~15,
            b.maxX() | 15, b.maxY() | 15, b.maxZ() | 15, 0, COVERAGE_GAP, containers ? null : 0, null, null));
        queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.metadata(), 0, 0, 0, 0, 0, 0,
            0, COVERAGE_GAP, null, null, null));
        if (containers && (action == null || action == ITEM_TRANSFER)) {
            queries.add(new Query(first, last, filter.from(), filter.until(), space.id, space.metadata(), 0, 0, 0, 0, 0, 0,
                0, UNKNOWN_CONTAINER, null, null, null));
        }
        return queries;
    }

    private static Coverage browseCoverage(Request request, View view, Space space, long first, long next, boolean gap,
                                           boolean hidden, boolean empty) throws IOException {
        long sequence = request.cut().sequence();
        if (gap || !view.retained(first, sequence)) return Coverage.GAP;
        if (hidden) return Coverage.HIDDEN;
        if (!empty) return Coverage.COMPLETE;
        Bounds b = request.bounds();
        if (next == 0 && request.after() == 0 && b.minX() >> 4 == b.maxX() >> 4
                && b.minY() >> 4 == b.maxY() >> 4 && b.minZ() >> 4 == b.maxZ() >> 4) {
            var cell = new Cell(space, b.minX() >> 4, b.minY() >> 4, b.minZ() >> 4);
            var observed = view.probe(position(cell, SECTION, sequence));
            if (observed.gap()) return Coverage.GAP;
            if (observed.next() == 0 && observed.edits().isEmpty()) return Coverage.UNSEEN;
        }
        return Coverage.EMPTY;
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

        void accept(RetraceActivity.Site site, int blockX, int blockZ, long activityTick) {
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
        var key = new ProjectionKey(false, sample.digest(), light == null ? null : light.digest());
        Encoded known = encoded.get(key);
        if (known != null) return known.bytes;
        byte[] bytes = section(sample, light).encode();
        remember(key, new Encoded(bytes, 0, Map.of()));
        return bytes;
    }

    private record SurfaceRead(RetraceTerrain source, Map<Long, RetraceReader.Stamp> stamps) {
        SurfaceRead() { this(new RetraceTerrain(), new HashMap<>()); }
    }

    private byte[] surfaceBytes(View view, Edit sample, SurfaceRead read) throws IOException {
        var key = new ProjectionKey(true, sample.digest(), null);
        Encoded known = encoded.get(key);
        if (known != null && view.verifies(known.generation, known.proof, read.stamps)) return known.bytes;
        var root = read.source.resolve(view, sample.content(), read.stamps);
        byte[] data = known != null ? known.bytes : root.restore().bytes();
        if (data == null || data.length == 0) throw new IOException("Invalid Historical Surface");
        remember(key, new Encoded(data, view.generation(), Map.copyOf(read.stamps)));
        return data;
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
            x << 4, map ? Integer.MIN_VALUE : y << 4, z << 4, x << 4, map ? Integer.MAX_VALUE : y << 4, z << 4, 0, COVERAGE_GAP, null, null, null);
        if (lost != null || view.latest(gap, stamps) != null) return ProjectionSource.GAP;
        Edit light = map ? null : view.latest(position(cell, LIGHT, sequence), stamps);
        if (light != null && !view.retained(light.seq(), sequence)) return ProjectionSource.GAP;
        long confirmed = light == null ? sample.seq() : Math.max(sample.seq(), light.seq());
        if (confirmed < sequence) {
            Edit pending = view.latest(new Query(confirmed + 1, sequence, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.metadata(),
                x - 1, map ? Integer.MIN_VALUE : y - 1, z - 1, x + 1, Integer.MAX_VALUE, z + 1, 0, LIGHT_PENDING, null, null, null), stamps);
            if (pending != null && view.latest(new Query(pending.seq() + 1, sequence, Long.MIN_VALUE, Long.MAX_VALUE, space.id, space.metadata(),
                    x, map ? Integer.MIN_VALUE : y, z, x, map ? Integer.MAX_VALUE : y, z, 0, LIGHT_CHECK, map ? 1 : null, null, null), stamps) == null)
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
            data = map ? surfaceBytes(view, source.sample, read) : portable(expand(view, source.sample), expand(view, source.light));
        } catch (IOException | IllegalArgumentException damaged) {
            return success(request, Coverage.GAP, 0, List.of());
        }
        Edit sample = source.revision();
        if (request.after() > (data.length - 1) / MAX_PART) return refuse(request, Status.INVALID, "Unknown Projection Part");
        int part = (int) request.after(), start = part * MAX_PART, end = Math.min(start + MAX_PART, data.length);
        var entry = new Projection(sample.transfer(), sample.seq(), x, map ? 0 : y, z, Coverage.COMPLETE, part, end == data.length, Arrays.copyOfRange(data, start, end));
        return success(request, Coverage.COMPLETE, entry.last() ? 0 : part + 1, List.of(entry));
    }

    private Reply surfaces(Request request, View view, Space space) {
        List<SurfaceCell> cells = ((Surfaces) request.params()).cells();
        int position = (int) request.after();
        int end = Math.min(cells.size(), position + request.limit());
        int remaining = MAX_SURFACE_BYTES;
        List<Entry> entries = new ArrayList<>(end - position);
        var read = new SurfaceRead();
        for (; position < end; position++) {
            SurfaceCell cell = cells.get(position);
            Projection entry;
            try {
                var source = projectionSource(view, space, cell.x(), 0, cell.z(), request.cut().sequence(), true, read.stamps);
                if (source.coverage != Coverage.COMPLETE) entry = missingSurface(cell, source.coverage);
                else {
                    Edit sample = source.sample;
                    byte[] data = surfaceBytes(view, sample, read);
                    boolean reuse = sample.seq() == cell.knownSequence();
                    boolean fits = data.length <= MAX_SURFACE_BYTES;
                    if (!reuse && fits && data.length > remaining) break;
                    entry = new Projection(sample.transfer(), sample.seq(), cell.x(), 0, cell.z(), Coverage.COMPLETE, 0,
                        reuse || fits, reuse || !fits ? NO_SURFACE : data);
                }
            } catch (IOException | IllegalArgumentException damaged) {
                entry = missingSurface(cell, Coverage.GAP);
            }
            entries.add(entry);
            remaining -= entry.size();
        }
        return success(request, Coverage.COMPLETE, position == cells.size() ? 0 : position, entries);
    }

    private static Projection missingSurface(SurfaceCell cell, Coverage coverage) {
        return new Projection(0, 0, cell.x(), 0, cell.z(), coverage, 0, true, NO_SURFACE);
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
