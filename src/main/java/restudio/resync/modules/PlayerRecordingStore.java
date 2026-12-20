package restudio.resync.modules;

import com.google.gson.Gson;
import restudio.rescreen.rebit.ReBit;
import restudio.resync.Log;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.modules.RecordingIncidents.Incident;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReplayBundle;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

final class PlayerRecordingStore {
    static final int CAPTURES = 5;
    private static final int PAGES = 64;
    private static final long TOTAL_LIMIT = 2L << 30;
    private static final long RECORDING_LIMIT = 256L << 20;
    private static final int HEADER = 12;
    private static final int MAX_FILE = PlayerRecording.MAX_BYTES + 65536;
    private final Path folder;
    private final RecordingTransfer transfer;
    private final RetraceRuntime history;
    private final int maxPayload;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(PAGES + CAPTURES),
            Thread.ofPlatform().name("ReSync-Recording").factory());
    private final ThreadPoolExecutor validator = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
        Thread.ofPlatform().name("ReSync-Recording-Validation").factory());
    private volatile long reserved;
    private final Gson gson = new Gson();
    private final Map<UUID, Entry> catalog = new ConcurrentHashMap<>();
    private volatile boolean ready;
    private boolean damaged;
    private final HashSet<UUID> gaps = new HashSet<>();
    private long bytes, sharedBytes;
    private final Map<UUID, UUID> owners = new HashMap<>();
    private final Map<UUID, Long> charges = new HashMap<>();

    private void refreshCharges() throws IOException {
        if (history == null) return;
        var current = RecordingTrack.await(history.charges());
        sharedBytes = automaticShared = 0;
        charges.clear();
        for (var item : current.entrySet()) {
            UUID id = owners.get(item.getKey());
            if (id != null) charges.merge(id, item.getValue(), Long::sum);
            sharedBytes += item.getValue();
            if (id != null && rolling.contains(id)) automaticShared += item.getValue();
        }
    }
    private record PageId(UUID id, int index) {}
    private record Resident(BasicFileAttributes stamp, RecordingTrack track) {}
    private final Map<PageId, Resident> tracks = new LinkedHashMap<>(16, .75f, true);
    private int trackBytes;
    private final RecordingFacts.Cache terrain = new RecordingFacts.Cache();
    private Deflater deflater;
    private Inflater inflater;
    private byte[] scratch;

    private Deflater deflater() {
        if (deflater == null) deflater = new Deflater();
        return deflater;
    }

    private Inflater inflater() {
        if (inflater == null) inflater = new Inflater();
        return inflater;
    }

    private byte[] scratch() {
        if (scratch == null) scratch = new byte[16384];
        return scratch;
    }

    private record Page(UUID id, int index, boolean baseline, boolean packed, boolean visibility, boolean sparse) {}
    private record Source(Path path, BasicFileAttributes stamp) {}
    private static final class Delivery {
        private final List<Source> sources;
        private final List<RecordingTrack.Fence> fences;
        private final int length;
        private final PlayerRecording.Packed data;

        Delivery(PlayerRecording.Packed data, List<Source> sources, List<RecordingTrack.Fence> fences) {
            this.data = data;
            this.sources = sources;
            this.fences = fences;
            length = (data.length() + 2) / 3 * 4;
        }

        int weight() {
            return data.length() + sources.size() * 512 + (fences == null ? 0 : fences.size() * 128);
        }

        String part(int start, int end) {
            byte[] encoded = new byte[end - start];
            data.encodeBase64(start, end, encoded, 0);
            return new String(encoded, StandardCharsets.ISO_8859_1);
        }

        void writePart(int start, int end, byte[] destination, int destOffset) {
            data.encodeBase64(start, end, destination, destOffset);
        }

        boolean current() throws IOException {
            boolean reusable = true;
            for (Source source : sources) {
                if (source.stamp.fileKey() == null) reusable = false;
                else if (!same(source.stamp, stamp(source.path))) throw new IOException("Recording Page Changed");
            }
            return reusable;
        }
    }

    private final LinkedHashMap<Page, Delivery> cache = new LinkedHashMap<>(16, 0.75f, true);
    private int cachedBytes;

    PlayerRecordingStore(Path folder, int maxPayload) {
        this(folder, maxPayload, null);
    }

    PlayerRecordingStore(Path folder, int maxPayload, RetraceRuntime history) {
        this.folder = folder;
        this.history = history;
        incidents = new RecordingIncidents(folder);
        if (history != null && history.settings() != null) configure(history.settings());
        transfer = new RecordingTransfer(this, folder);
        this.maxPayload = maxPayload;
        worker.allowCoreThreadTimeOut(true);
    }

    private record Header(UUID id, UUID playerId, String name, long startedAt, boolean timed, int pending) {}
    record Metadata(UUID id, UUID playerId, String name, long startedAt, int durationTicks, boolean active, int pages, long bytes) {}
    record Start(Metadata recording, boolean created) {}
    record Sample(int tick, Map<String, Object> event, String world, byte[] chunk, int serverTick, long incarnation, boolean reset, long capturedAt,
                  RecordedScene.Frame frame, TerrainRevision revision) {
        static Sample terrain(int tick, String world, TerrainRevision revision) {
            return new Sample(tick, null, world, null, 0, 0, false, 0, null, revision);
        }
        static Sample scene(int tick, RecordedScene.Frame frame) {
            return new Sample(tick, null, frame.input().world(), null, 0, 0, false, 0, frame, null);
        }
        boolean moment() { return event == null && chunk == null && frame == null && revision == null; }
        Sample(int tick, Map<String, Object> event, String world, byte[] chunk, int serverTick, long incarnation, boolean reset, long capturedAt) {
            this(tick, event, world, chunk, serverTick, incarnation, reset, capturedAt, null, null);
        }
        Sample(int tick, Map<String, Object> event, String world, byte[] chunk, int serverTick, long incarnation, boolean reset) {
            this(tick, event, world, chunk, serverTick, incarnation, reset, System.currentTimeMillis());
        }
        Sample(int tick, Map<String, Object> event, String world, byte[] chunk) { this(tick, event, world, chunk, 0, 0, false, 0); }
    }
    private record Tombstone(UUID id, UUID playerId, String mutationId, int pages) {}
    private record Reference(int page, int offset, int length, int checksum) {}
    private record Chunk(String world, int x, int z) {}

    private static final class Entry {
        volatile Metadata info;
        final Map<Chunk, Reference> terrain = new LinkedHashMap<>();
        long lastCapture;
        boolean finalizing;
        Entry(Metadata info) { this.info = info; }
    }

    <T> void submit(boolean write, Callable<T> operation, BiConsumer<T, String> callback) {
        enqueue(write ? 48 : 16, operation, callback);
    }

    boolean full() { return worker.getQueue().size() >= PAGES; }

    void save(boolean last, Callable<Metadata> operation, BiConsumer<Metadata, String> callback) {
        enqueue(last ? PAGES + CAPTURES : PAGES, operation, callback);
    }

    private static <T> void complete(BiConsumer<T, String> callback, T value, String error) {
        try {
            callback.accept(value, error);
        } catch (RuntimeException failure) {
            Log.error("Player Recording Callback Failed", failure);
        }
    }

    private <T> void enqueue(int limit, Callable<T> operation, BiConsumer<T, String> callback) {
        synchronized (worker) {
            if (!worker.isShutdown() && worker.getQueue().size() < limit) {
                worker.execute(() -> {
                    T value;
                    try {
                        initialize();
                        value = operation.call();
                    } catch (Exception e) {
                        if (!(e instanceof IllegalArgumentException)) Log.warn("Player Recording Failed: " + e.getMessage());
                        complete(callback, null, e instanceof IllegalArgumentException && e.getMessage() != null ? e.getMessage() : "Recording Storage Failed");
                        return;
                    }
                    complete(callback, value, null);
                });
                return;
            }
        }
        complete(callback, null, "Recording Server Busy");
    }

    void beginDrain() {
        synchronized (worker) {
            worker.shutdown();
        }
        validator.shutdownNow();
    }

    void shutdown() {
        beginDrain();
        boolean interrupted = false;
        try {
            for (var executor : List.of(worker, validator)) {
                while (!executor.isTerminated()) {
                    try {
                        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) Log.warn("Recording Writes Are Still Draining");
                    } catch (InterruptedException stopped) {
                        interrupted = true;
                    }
                }
            }
            if (ready) saveGap();
            transfer.expire(true);
        } catch (IOException failure) {
            Log.error("Cannot Finalize Recording Storage", failure);
        } finally {
            clearPages();
            if (deflater != null) {
                deflater.end();
                deflater = null;
            }
            if (inflater != null) {
                inflater.end();
                inflater = null;
            }
            scratch = null;
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private final RecordingCatalog index = new RecordingCatalog();
    private final RecordingIncidents incidents;
    private final Map<UUID, String> labels = new HashMap<>();
    private final Map<UUID, Integer> expiry = new HashMap<>();
    private final TreeSet<Metadata> expired = new TreeSet<>(Comparator.comparingLong(this::expires).thenComparing(Metadata::id));
    private final TreeSet<Metadata> oldest = new TreeSet<>(Comparator.comparingLong(Metadata::startedAt).thenComparing(Metadata::id));
    private final Map<UUID, Metadata> indexed = new HashMap<>();
    private final Set<UUID> incomplete = new HashSet<>();
    private volatile long automaticBytes, automaticShared;
    private long firstUsage, firstRead;
    private volatile long nextMaintenance = Long.MAX_VALUE;
    private volatile boolean pendingIncidents;
    private record Scope(CaptureSettings settings, Set<UUID> included, Set<UUID> excluded, Set<String> worlds) {
        boolean allows(UUID player) {
            return settings != null && settings.replay().enabled() && (settings.everyone() || included.contains(player)) && !excluded.contains(player);
        }
    }

    private volatile Scope scope = new Scope(null, Set.of(), Set.of(), Set.of());
    private static final Retrace.Policy OFF = new Retrace.Policy(false, 6, 60, 128L << 20);

    void configure(CaptureSettings next) {
        scope = new Scope(next, Set.copyOf(next.replay().players()), Set.copyOf(next.replay().excluded()), Set.copyOf(next.worlds()));
        nextMaintenance = 0;
    }

    Retrace.Policy policy() { return scope.settings == null ? OFF : scope.settings.replay(); }
    boolean includes(String world) { return scope.settings != null && (scope.worlds.isEmpty() || scope.worlds.contains(world)); }
    boolean excluded(UUID player) { return scope.settings == null || scope.excluded.contains(player); }
    boolean allows(UUID player) { return scope.allows(player); }
    int slots() { return scope.settings == null ? CAPTURES : scope.settings.slots(); }
    int window() { return scope.settings == null ? 60 : scope.settings.replay().seconds(); }

    RecordingCatalog.Delta changes() { return index.drain(); }

    Map<String, Object> summary(long historyBytes) {
        var result = new LinkedHashMap<String, Object>();
        long protectedBytes = 0;
        long now = System.currentTimeMillis();
        for (var item : indexed.values()) if (pinned.contains(item.id) || clips.getOrDefault(item.id, 0L) > now)
            protectedBytes += item.bytes + charges.getOrDefault(item.id, 0L);
        result.put("settings", scope.settings.encode());
        result.put("recordingBytes", bytes);
        result.put("historyBytes", historyBytes);
        result.put("sharedBytes", sharedBytes);
        result.put("protectedBytes", protectedBytes);
        result.put("pressure", pressure);
        result.put("gap", lastGap);
        result.put("oldest", oldest.isEmpty() ? 0 : oldest.first().startedAt);
        result.put("incidents", incidents.recent());
        if (firstRead == 0) {
            firstRead = now;
            firstUsage = bytes + historyBytes;
        }
        result.put("elapsed", now - firstRead);
        result.put("growth", bytes + historyBytes - firstUsage);
        return result;
    }

    private long expires(Metadata item) {
        return capturedUntil(item) + 1000L * expiry.getOrDefault(item.id, window());
    }

    private void changed(UUID id) {
        Metadata previous = indexed.remove(id);
        if (previous != null) {
            oldest.remove(previous);
            if (rolling.contains(id)) {
                if (!previous.active && catalog.containsKey(id)) expired.remove(previous);
                automaticBytes -= previous.bytes;
            }
        }
        Entry entry = catalog.get(id);
        if (entry == null) {
            index.update(id, null);
            return;
        }
        Metadata info = entry.info;
        indexed.put(id, info);
        oldest.add(info);
        boolean automatic = rolling.contains(id);
        boolean evidence = pinned.contains(id);
        long now = System.currentTimeMillis();
        long protect = clips.getOrDefault(id, 0L);
        if (protect <= now) protect = 0;
        long until = 0;
        if (automatic) {
            automaticBytes += info.bytes;
            if (!info.active && !evidence) {
                expired.add(info);
                until = Math.max(protect, expires(info));
                nextMaintenance = Math.min(nextMaintenance, until);
            }
        }
        if (protect > 0) nextMaintenance = Math.min(nextMaintenance, protect);
        String state = incomplete.contains(id) || !info.active && info.pages == 0 ? "Incomplete"
            : entry.finalizing ? "Finalizing" : info.active ? "Active" : "Saved";
        index.update(id, new RecordingCatalog.Row(info, new RecordingCatalog.Retention(automatic, evidence, protect, until,
            labels.getOrDefault(id, ""), state)));
    }

    volatile String pressure = "";
    private volatile String lastGap = "";
    private volatile String savedGap = "";
    private final Map<UUID, Long> clips = new HashMap<>();
    private final HashSet<UUID> pinned = new HashSet<>();

    void gap(String reason) {
        lastGap = System.currentTimeMillis() + " • " + reason;
    }

    private void saveGap() throws IOException {
        String gap = lastGap;
        if (!savedGap.equals(gap)) {
            AtomicFiles.write(folder.resolve("capture.gap"), gap.getBytes(StandardCharsets.UTF_8));
            savedGap = gap;
        }
    }
    final ArrayBlockingQueue<Incident> markers = new ArrayBlockingQueue<>(64);
    private final Map<UUID, Retrace.Policy> automatic = new ConcurrentHashMap<>();
    private final HashSet<UUID> rolling = new HashSet<>();
    private final Map<UUID, Long> leases = new HashMap<>();

    int radius(UUID id) {
        Retrace.Policy selected = automatic.get(id);
        return selected == null ? scope.settings == null ? 10 : scope.settings.replay().radius() : selected.radius();
    }

    boolean isAutomatic(UUID recording) { return automatic.containsKey(recording); }

    boolean capturing(UUID recording, Retrace.Policy current) {
        var started = automatic.get(recording);
        return started != null && current.radius() == started.radius();
    }

    void trigger(Retrace.Marker marker) {
        submit(true, () -> accept(marker), (item, error) -> { if (error != null) gap(error); });
    }

    private Incident accept(Retrace.Marker marker) throws IOException {
        var current = scope;
        if (!current.allows(marker.player())) throw new IllegalArgumentException("Capture Outside Policy");
        var incident = incidents.accept(marker, System.currentTimeMillis(), current.settings);
        pendingIncidents = true;
        if (!markers.offer(incident)) gap("Too Many Pending Incidents");
        incidents.update(incident, System.currentTimeMillis(), index.player(marker.player()), this);
        return incident;
    }

    void reason(UUID player, String detail) {
        if (!pendingIncidents) return;
        submit(true, () -> { incidents.reason(player, detail); return true; }, (v, error) -> { if (error != null) gap(error); });
    }

    private Reply policy(Request request) throws IOException {
        var policy = policy();
        if (history != null && !history.authority().equals(request.cut().authority())) return Retrace.refuse(request, Status.STALE, "Recording Authority Changed");
        if (request.params() instanceof Retrace.Policy) {
            return Retrace.refuse(request, Status.UNSUPPORTED, "Update Remotely To Edit Capture Settings");
        } else if (request.params() instanceof Retrace.Marker marker) {
            boolean report = marker.label().startsWith("Report:");
            if (!allows(marker.player()) || !(report ? policy.reports() : policy.markers())) {
                return Retrace.refuse(request, Status.DENIED, "Capture Outside Policy");
            }
            Incident incident = accept(marker);
            return new Reply(request.action(), request.cut(), Status.OK, Coverage.COMPLETE, 0, "Marker Accepted · " + incident.id(),
                List.of(new Retrace.Mark(request.cut().tick(), marker)));
        }
        String detail = pressure.isEmpty() ? "Automatic Recordings • " + rolling.size() + " • " + used() + " Bytes" : pressure;
        if (!lastGap.isEmpty()) detail += " • Last Gap " + lastGap;
        return new Reply(request.action(), request.cut(), Status.OK, pressure.isEmpty() && lastGap.isEmpty() ? Coverage.COMPLETE : Coverage.GAP, 0, detail,
            List.of(new Retrace.Setting(request.cut().tick(), policy)));
    }

    private long used() { return automaticBytes + automaticShared; }

    boolean automatic(UUID id, UUID player, String name, Retrace.Policy selected) throws IOException {
        var current = scope;
        if (!current.allows(player) || !current.settings.replay().equals(selected)) throw new IllegalArgumentException("Capture Scope Changed");
        if (used() >= selected.bytes()) throw new IllegalArgumentException("Capture Storage Full");
        create(id, player, name);
        try {
            int lifetime = Math.max(current.settings.expiry(), selected.rolling() ? selected.seconds() : 0);
            AtomicFiles.writeNew(folder.resolve(id.toString()).resolve("automatic"), ByteBuffer.allocate(4).putInt(lifetime).array());
            expiry.put(id, lifetime);
            indexed.remove(id);
            oldest.remove(catalog.get(id).info);
            rolling.add(id);
            automatic.put(id, selected);
            changed(id);
            for (var incident : incidents.pending()) if (incident.overlaps(player, catalog.get(id).info.startedAt, Long.MAX_VALUE)) clip(id, incident);
            return true;
        } catch (IOException failure) {
            append(id, 0, true, "", 0, 0, List.of());
            throw failure;
        }
    }

    void clip(UUID id, Incident incident) throws IOException {
        long until = incident.protect();
        if (clips.getOrDefault(id, 0L) < until) {
            Path path = folder.resolve(id.toString()).resolve("clip.until");
            AtomicFiles.write(path, ByteBuffer.allocate(8).putLong(until).array());
            clips.put(id, until);
            labels.put(id, incident.label());
            changed(id);
        } else if (!labels.containsKey(id)) {
            labels.put(id, incident.label());
            changed(id);
        }
    }

    long capturedFrom(Metadata info) throws IOException {
        long[] times = times(info, 0);
        return times.length == 0 ? info.startedAt : times[0];
    }

    long capturedUntil(Metadata info) {
        long captured = catalog.get(info.id).lastCapture;
        return captured > 0 ? captured : info.startedAt + 50L * info.durationTicks;
    }

    boolean needsMaintenance() {
        var policy = policy();
        return !ready || pendingIncidents || transfer.active() || !lastGap.equals(savedGap)
            || System.currentTimeMillis() >= nextMaintenance || policy.enabled() && used() >= policy.bytes();
    }

    boolean maintain() throws IOException {
        var policy = policy();
        transfer.expire(false);
        saveGap();
        long now = System.currentTimeMillis();
        for (var item : incidents.pending()) incidents.update(item, now, index.player(item.player()), this);
        pendingIncidents = !incidents.pending().isEmpty();
        leases.values().removeIf(t -> t <= now);
        if (history != null && scope.settings == null) return true;
        nextMaintenance = Long.MAX_VALUE;
        for (var entry : List.copyOf(clips.entrySet())) {
            if (entry.getValue() <= now) {
                clips.remove(entry.getKey());
                changed(entry.getKey());
            } else nextMaintenance = Math.min(nextMaintenance, entry.getValue());
        }
        int count = 0;
        var removing = new ArrayList<Metadata>();
        for (Metadata info : expired) {
            long until = expires(info);
            if (info.pages > 0 && (!policy.enabled() || used() < policy.bytes()) && now < until) {
                nextMaintenance = Math.min(nextMaintenance, until);
                break;
            }
            if (leases.containsKey(info.id) || transfer.exporting(info.id) || clips.getOrDefault(info.id, 0L) > now) {
                nextMaintenance = Math.min(nextMaintenance, now + 1000);
                continue;
            }
            removing.add(info);
            if (++count == 8) { nextMaintenance = now; break; }
        }
        for (Metadata info : removing) {
            if (info.pages > 0 && now < expires(info) && (!policy.enabled() || used() < policy.bytes())) {
                nextMaintenance = Math.min(nextMaintenance, expires(info));
                break;
            }
            delete(info.id, info.playerId, "expiry");
        }
        pressure = policy.enabled() && used() >= policy.bytes() || available() <= 0 ? "Capture Storage Full" : "";
        return true;
    }

    long available() { return TOTAL_LIMIT - bytes - sharedBytes - transfer.staged() - reserved; }

    private void pin(Retrace.Pin pin, Metadata info) throws IOException {
        Path marker = folder.resolve(pin.recording().toString()).resolve("evidence.pin");
        var ranges = new LinkedHashMap<Long, Boolean>();
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 32768) throw new IOException("Invalid Evidence Pin");
            byte[] data = Files.readAllBytes(marker);
            if (data.length == 1 && data[0] == 1) ranges.put(info.durationTicks - 1L, true);
            else {
                if (data.length == 0 || data.length % 8 != 0) throw new IOException("Invalid Evidence Pin");
                ByteBuffer input = ByteBuffer.wrap(data);
                while (input.hasRemaining()) ranges.put(input.getLong(), true);
            }
        }
        long key = (pin.first() << 32) | pin.last();
        if (pin.pinned()) ranges.put(key, true);
        else ranges.remove(key);
        if (ranges.size() > 4096) throw new IllegalArgumentException("Too Many Evidence Pins");
        if (ranges.isEmpty()) {
            Files.deleteIfExists(marker);
            pinned.remove(info.id);
        }
        else {
            var data = ByteBuffer.allocate(8 * ranges.size());
            ranges.keySet().forEach(data::putLong);
            AtomicFiles.write(marker, data.array());
            pinned.add(info.id);
        }
    }

    void submitTransfer(Request request, String session, Supplier<CompletableFuture<Boolean>> authorized, BiConsumer<Reply, String> callback) {
        submit(false, () -> {
            if (!(request.params() instanceof Retrace.Bundle part)) return control(request);
            if (request.action() == Action.RESTORE && part.last() && reserved > 0) return Retrace.refuse(request, Status.BUSY, "Another Recording Is Being Verified");
            var pending = new ArrayList<RecordingTransfer.Upload>(1);
            Reply reply = transfer.transfer(request, session, pending::add);
            if (pending.isEmpty()) return reply;
            var upload = pending.getFirst();
            long limit = Math.min(RECORDING_LIMIT, available() - upload.length());
            if (limit <= 0) {
                Files.deleteIfExists(upload.path());
                throw new IllegalArgumentException("Recording Storage Full");
            }
            reserved = upload.length() + limit;
            try {
                validator.execute(() -> verify(upload, limit, authorized, callback));
            } catch (RejectedExecutionException full) {
                reserved = 0;
                Files.deleteIfExists(upload.path());
                throw new IllegalArgumentException("Recording Server Busy");
            }
            return null;
        }, (value, error) -> {
            if (value != null || error != null) callback.accept(value, error);
        });
    }

    private void verify(RecordingTransfer.Upload upload, long limit, Supplier<CompletableFuture<Boolean>> authorized, BiConsumer<Reply, String> callback) {
        Staged staged;
        try {
            staged = stage(upload, limit);
        } catch (Exception failure) {
            reserved = 0;
            callback.accept(null, "Recording Verification Failed");
            return;
        }
        try {
            if (!Boolean.TRUE.equals(authorized.get().get(5, TimeUnit.SECONDS))) throw new IllegalArgumentException();
        } catch (Exception denied) {
            discard(staged);
            callback.accept(null, "Recording Access Changed");
            return;
        }
        submit(true, () -> {
            reserved = 0;
            return publish(staged, upload.reply());
        }, (reply, error) -> {
            if (error != null) discard(staged);
            callback.accept(reply, error);
        });
    }

    private void discard(Staged staged) {
        try { discardRestore(staged.path()); }
        catch (IOException failure) { Log.warn("Cannot Clean Recording Restore"); }
        finally { reserved = 0; }
    }

    boolean verifying() { return reserved != 0; }

    private Reply control(Request request) throws IOException {
        if (request.action() == Action.POLICY || request.action() == Action.GET_POLICY || request.action() == Action.MARK) return policy(request);
        if (request.params() instanceof Retrace.Pin pin) {
            Metadata info = exportInfo(pin.recording());
            if (pin.last() >= info.durationTicks()) return Retrace.refuse(request, Status.INVALID, "Invalid Recording Range");
            pin(pin, info);
            changed(info.id);
            return new Reply(Action.PIN, request.cut(), Status.OK, Coverage.COMPLETE, 0, "",
                List.of(new Retrace.Pinned(request.cut().tick(), pin)));
        }
        return Retrace.refuse(request, Status.UNSUPPORTED, "Recording Action Unavailable");
    }

    Metadata exportInfo(UUID id) {
        if (gaps.contains(id)) throw new IllegalArgumentException("Recording Coverage Gap");
        Entry entry = catalog.get(id);
        if (entry == null || entry.info.active || entry.info.pages < 1) throw new IllegalArgumentException("Recording Unavailable");
        return entry.info;
    }

    void requireAbsent(UUID id) {
        if (catalog.containsKey(id) || Files.exists(folder.resolve(id.toString()), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Recording Already Exists");
        }
        if (catalog.size() >= 16384 || available() <= 0) throw new IllegalArgumentException("Recording Storage Full");
    }

    private record Staged(Path path, Metadata info) {}

    private Staged stage(RecordingTransfer.Upload upload, long limit) throws IOException {
        Path stage = null;
        boolean complete = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        try (FileChannel file = FileChannel.open(upload.path(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (file.size() != upload.length()) throw new IOException("Upload Changed");
            var reader = new ReplayBundle.Reader(upload.length(), (offset, size) -> {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) throw new IOException("Recording Verification Interrupted");
                ByteBuffer data = ByteBuffer.allocate(size);
                while (data.hasRemaining()) if (file.read(data, offset + data.position()) <= 0) throw new IOException("Truncated Upload");
                return data.array();
            });
            var item = reader.header();
            UUID id = item.recording();
            if (!id.equals(upload.id())) throw new IllegalArgumentException("Incorrect Recording");
            reader.validate();
            stage = Files.createTempDirectory(folder, ".replay-restore-");
            byte[] header = gson.toJson(new Header(id, item.player(), item.name(), item.startedAt(), false, 0)).getBytes(StandardCharsets.UTF_8);
            long length = header.length + RecordingTransfer.restorePages(reader, stage, limit - header.length);
            AtomicFiles.writeNew(stage.resolve("player.json"), header);
            complete = true;
            return new Staged(stage, new Metadata(id, item.player(), item.name(), item.startedAt(), item.durationTicks(), false, item.pages(), length));
        } finally {
            if (!complete && stage != null) discardRestore(stage);
            Files.deleteIfExists(upload.path());
        }
    }

    private Reply publish(Staged staged, Reply reply) throws IOException {
        Metadata item = staged.info();
        requireAbsent(item.id);
        if (item.bytes > available()) throw new IllegalArgumentException("Recording Storage Full");
        Files.move(staged.path(), folder.resolve(item.id.toString()), StandardCopyOption.ATOMIC_MOVE);
        bytes += item.bytes;
        Entry restored = new Entry(item);
        restored.lastCapture = -1;
        catalog.put(item.id, restored);
        changed(item.id);
        return reply;
    }

    private static void discardRestore(Path stage) throws IOException {
        try (var files = Files.newDirectoryStream(stage)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.equals("player.json") || name.matches("[0-9]+[.]bin")) Files.deleteIfExists(file);
            }
        }
        Files.delete(stage);
    }

    private void clearPages() {
        terrain.clear();
        tracks.clear();
        trackBytes = 0;
        cache.clear();
        cachedBytes = 0;
    }

    private void initialize() throws IOException {
        if (ready) return;
        Files.createDirectories(folder);
        MigrationPaths.requireDirectory(folder, "Recordings");
        transfer.cleanup();
        Path last = folder.resolve("capture.gap");
        if (Files.isRegularFile(last, LinkOption.NOFOLLOW_LINKS) && Files.size(last) <= 1024) lastGap = savedGap = Files.readString(last);
        incidents.open();
        clearPages();
        catalog.clear();
        bytes = 0;
        try (var dirs = Files.newDirectoryStream(folder)) {
            for (Path dir : dirs) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                if (dir.getFileName().toString().startsWith(".replay-restore-")) {
                    discardRestore(dir);
                    continue;
                }
                Path header = dir.resolve("player.json");
                Path tombstone = dir.resolve("deleted.json");
                try {
                    if (Files.exists(tombstone, LinkOption.NOFOLLOW_LINKS)) {
                        Tombstone deleted = readTombstone(tombstone);
                        if (Files.exists(dir.resolve("evidence.pin"), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Conflicting Evidence Pin");
                        removeFiles(deleted, false);
                        if (!reclaimExpired(deleted, dir)) bytes += Files.size(tombstone);
                        continue;
                    }
                    if (!Files.isRegularFile(header, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing Recording Header");
                    if (Files.size(header) > 4096) throw new IOException("Invalid Recording Header");
                    Header stored = gson.fromJson(Files.readString(header), Header.class);
                    if (!stored.id.toString().equals(dir.getFileName().toString()) || stored.playerId == null) throw new IOException("Invalid Recording Identity");
                    long length = Files.size(header);
                    int pages = 0;
                    try (var files = Files.newDirectoryStream(dir, "*.bin")) {
                        for (Path file : files) {
                            if (++pages > 720) throw new IOException("Too Many Recording Pages");
                        }
                    }
                    for (int i = 0; i < pages; i++) {
                        Path file = page(stored.id, i);
                        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing Recording Page " + i);
                        long size = Files.size(file);
                        if (size < HEADER + 4 || size > MAX_FILE) throw new IOException("Invalid Recording Page " + i);
                        length += size;
                    }
                    int duration = 0;
                    if (pages > 0) {
                        try (var input = new DataInputStream(Files.newInputStream(page(stored.id, pages - 1)))) {
                            duration = input.readInt();
                        }
                        if ((duration - 1) / PlayerRecording.PAGE_TICKS != pages - 1 || duration <= 0) throw new IOException("Invalid Recording Length");
                    }
                    Entry entry = new Entry(new Metadata(stored.id, stored.playerId, stored.name, stored.startedAt, duration, false, pages, length));
                    entry.lastCapture = -1;
                    if (stored.timed && pages > 0) {
                        var timestamps = times(entry.info, pages - 1);
                        if (timestamps.length != 0) entry.lastCapture = timestamps[timestamps.length - 1];
                    }
                    if (Files.exists(dir.resolve("evidence.pin"), LinkOption.NOFOLLOW_LINKS)) pinned.add(stored.id);
                    Path clip = dir.resolve("clip.until");
                    if (Files.exists(clip, LinkOption.NOFOLLOW_LINKS)) {
                        if (!Files.isRegularFile(clip, LinkOption.NOFOLLOW_LINKS) || Files.size(clip) != 8) throw new IOException("Invalid Clip Expiry");
                        clips.put(stored.id, ByteBuffer.wrap(Files.readAllBytes(clip)).getLong());
                    }
                    Path automatic = dir.resolve("automatic");
                    if (Files.isRegularFile(automatic, LinkOption.NOFOLLOW_LINKS)) {
                        int seconds;
                        if (Files.size(automatic) == 1) {
                            if (Files.readAllBytes(automatic)[0] != 1) throw new IOException("Invalid Automatic Recording");
                            int lifetime = scope.settings == null ? 60 : Math.max(scope.settings.expiry(), window());
                            long lastCapture = entry.lastCapture > 0 ? entry.lastCapture : stored.startedAt + duration * 50L;
                            long age = Math.max(0, System.currentTimeMillis() - lastCapture) / 1000;
                            seconds = Math.toIntExact(Math.min(Integer.MAX_VALUE, lifetime + age));
                            if (scope.settings != null) AtomicFiles.write(automatic, ByteBuffer.allocate(4).putInt(seconds).array());
                        } else {
                            if (Files.size(automatic) != 4) throw new IOException("Invalid Recording Expiry");
                            seconds = ByteBuffer.wrap(Files.readAllBytes(automatic)).getInt();
                        }
                        if (seconds <= 0) throw new IOException("Invalid Recording Expiry");
                        rolling.add(stored.id);
                        expiry.put(stored.id, seconds);
                    }
                    if (stored.pending != 0) incomplete.add(stored.id);
                    bytes += length;
                    catalog.put(stored.id, entry);
                    changed(stored.id);
                } catch (Exception invalid) {
                    damaged = true;
                    try (var files = Files.newDirectoryStream(dir)) {
                        for (Path file : files) {
                            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) bytes += Files.size(file);
                        }
                    } catch (IOException unreadable) {
                        bytes = TOTAL_LIMIT;
                    }
                    try { gaps.add(UUID.fromString(dir.getFileName().toString())); } catch (IllegalArgumentException ignored) {}
                    Log.warn("Recording Coverage Gap: " + dir.getFileName() + ": " + invalid.getMessage());
                }
            }
        }
        if (history != null) {
            for (Entry entry : catalog.values()) {
                for (int i = 0; i < entry.info.pages; i++) owners.put(RecordingTrack.owner(entry.info.id, i), entry.info.id);
            }
            if (!damaged) history.reconcile(owners.keySet()).exceptionally(failure -> {
                Log.warn("Cannot Reconcile Recording Pins: " + failure.getMessage());
                return null;
            });
            try { refreshCharges(); }
            catch (IOException unavailable) { pressure = "Recording Storage Unavailable"; }
        }
        for (var item : incidents.all()) for (var row : index.player(item.player())) {
            var info = row.item();
            if (item.overlaps(info.playerId, info.startedAt, capturedUntil(info)) && labels.putIfAbsent(info.id, item.label()) == null) changed(info.id);
        }
        pendingIncidents = !incidents.pending().isEmpty();
        long now = System.currentTimeMillis();
        for (var item : incidents.pending()) if (item.last() > now) markers.offer(item);
        index.drain();
        ready = true;
    }

    Start create(UUID id, UUID playerId, String name) throws IOException {
        Entry previous = catalog.get(id);
        if (previous != null) return new Start(require(id, playerId).info, false);
        if (Files.exists(folder.resolve(id.toString()).resolve("deleted.json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Recording Deleted");
        }
        if (catalog.size() >= 16384 || available() <= 0) throw new IllegalArgumentException("Recording Storage Full");
        long startedAt = System.currentTimeMillis();
        byte[] header = gson.toJson(new Header(id, playerId, name, startedAt, true, 1)).getBytes(StandardCharsets.UTF_8);
        Metadata info = new Metadata(id, playerId, name, startedAt, 0, true, 0, header.length);
        try (var scope = MigrationPaths.residentScope()) {
            AtomicFiles.writeNew(folder.resolve(id.toString()).resolve("player.json"), header);
        }
        Entry entry = new Entry(info);
        bytes += header.length;
        catalog.put(id, entry);
        changed(id);
        return new Start(info, true);
    }

    private void changedBeforeDelete(UUID id) {
        Entry previous = catalog.get(id);
        if (previous != null) expired.remove(previous.info);
        catalog.remove(id);
        changed(id);
    }

    Map<String, Object> delete(UUID id, UUID playerId, String mutationId) throws IOException {
        Path dir = folder.resolve(id.toString());
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Recording Not Found");
        MigrationPaths.requireDirectory(dir, "Recording");
        if (Files.exists(dir.resolve("evidence.pin"), LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Recording Is Pinned");
        if (clips.getOrDefault(id, 0L) > System.currentTimeMillis()) throw new IllegalArgumentException("Clip Is Protected");
        if (leases.getOrDefault(id, 0L) > System.currentTimeMillis() || transfer.exporting(id))
            throw new IllegalArgumentException("Recording Is In Use");
        Path path = dir.resolve("deleted.json");
        Tombstone deletion;
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            deletion = readTombstone(path);
            if (!playerId.equals(deletion.playerId)) throw new IllegalArgumentException("Recording Not Found");
        } else {
            Entry entry = require(id, playerId);
            if (entry.info.active) throw new IllegalArgumentException("Stop Recording First");
            deletion = new Tombstone(id, playerId, mutationId, entry.info.pages);
            byte[] marker = gson.toJson(deletion).getBytes(StandardCharsets.UTF_8);
            AtomicFiles.writeNew(path, marker);
            bytes += marker.length;
        }
        terrain.clear();
        changedBeforeDelete(id);
        rolling.remove(id);
        expiry.remove(id);
        labels.remove(id);
        incomplete.remove(id);
        clips.remove(id);
        pinned.remove(id);
        automatic.remove(id);
        leases.remove(id);
        clocks.keySet().removeIf(key -> key.id.equals(id));
        tracks.entrySet().removeIf(item -> {
            if (!id.equals(item.getKey().id)) return false;
            trackBytes -= item.getValue().track.weight();
            return true;
        });
        cache.entrySet().removeIf(item -> {
            if (!id.equals(item.getKey().id)) return false;
            cachedBytes -= item.getValue().weight();
            return true;
        });
        removeFiles(deletion, true);
        if (history != null) {
            var released = new HashSet<UUID>();
            for (int i = 0; i < deletion.pages; i++) released.add(RecordingTrack.owner(id, i));
            if (!released.isEmpty()) {
                RecordingTrack.await(history.release(released));
                owners.keySet().removeAll(released);
            }
            refreshCharges();
        }
        long markerBytes = Files.size(path);
        if (reclaimExpired(deletion, dir)) bytes -= markerBytes;
        return Map.of("recordingId", id.toString());
    }

    private boolean reclaimExpired(Tombstone deletion, Path dir) throws IOException {
        if (!"expiry".equals(deletion.mutationId) || !Files.isRegularFile(dir.resolve("automatic"), LinkOption.NOFOLLOW_LINKS)) return false;
        try (var files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!name.equals("automatic") && !name.equals("clip.until") && !name.equals("deleted.json")) return false;
            }
        }
        Files.deleteIfExists(dir.resolve("clip.until"));
        Files.delete(dir.resolve("automatic"));
        Files.delete(dir.resolve("deleted.json"));
        Files.delete(dir);
        return true;
    }

    private Tombstone readTombstone(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 4096) throw new IOException("Invalid Recording Deletion");
        Tombstone deletion = gson.fromJson(Files.readString(path), Tombstone.class);
        if (deletion == null || deletion.id == null || !deletion.id.toString().equals(path.getParent().getFileName().toString())
                || deletion.playerId == null || deletion.mutationId == null || deletion.pages < 0
                || deletion.pages > PlayerRecordingCapture.LIMIT / PlayerRecording.PAGE_TICKS) throw new IOException("Invalid Recording Deletion");
        return deletion;
    }

    private void removeFiles(Tombstone deletion, boolean account) throws IOException {
        Path header = folder.resolve(deletion.id.toString()).resolve("player.json");
        if (Files.notExists(header, LinkOption.NOFOLLOW_LINKS)) return;
        for (int i = 0; i <= deletion.pages; i++) {
            Path path = i == deletion.pages ? header : page(deletion.id, i);
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid Recording File");
            long length = Files.size(path);
            Files.delete(path);
            if (account) bytes -= length;
        }
    }

    Map<String, Object> list(UUID playerId, int page, long since, String order) {
        return list(playerId, page, since, order, null, null);
    }

    Map<String, Object> list(UUID playerId, int page, long since, String order, String search, String protection) {
        return index.list(playerId, page, since, order, search, protection, damaged);
    }

    Metadata info(UUID id, UUID playerId) { return info(id, playerId, false); }

    Metadata activeStatus(UUID id, UUID playerId) {
        Entry entry = catalog.get(id);
        if (entry == null) return null;
        Metadata current = entry.info;
        return current.active && current.playerId.equals(playerId) ? current : null;
    }

    Metadata info(UUID id, UUID playerId, boolean playback) {
        Metadata item = require(id, playerId).info;
        if (playback && rolling.contains(id)) leases.put(id, System.currentTimeMillis() + 120000);
        return item;
    }

    private final Map<PageId, long[]> clocks = new LinkedHashMap<>(16, .75f, true);

    static long[] readTimes(DataInputStream input) throws IOException {
        if (input.available() == 0) return new long[0];
        if (input.readUnsignedByte() != 1 || input.available() > 1028) throw new IOException("Invalid Recording Times");
        int expected = input.readInt();
        byte[] data = input.readAllBytes();
        if (expected != checksum(data, 0, data.length)) throw new IOException("Damaged Recording Times");
        var in = new ReBit.Reader(data, 1024);
        long[] times = new long[in.size(PlayerRecording.PAGE_TICKS)];
        if (times.length == 0) throw new IOException("Missing Recording Times");
        for (int i = 0; i < times.length; i++) {
            times[i] = Math.addExact(i == 0 ? 0 : times[i - 1], in.number());
            if (times[i] <= 0) throw new IOException("Invalid Recording Time");
        }
        if (in.remaining() != 0) throw new IOException("Invalid Recording Times");
        return times;
    }

    private long[] times(Metadata item, int index) throws IOException {
        var key = new PageId(item.id, index);
        var cached = clocks.get(key);
        if (cached != null) return cached;
        byte[] directory;
        try (FileChannel file = FileChannel.open(page(item.id, index), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int length = read(file, 4, 4).getInt();
            long size = file.size() - HEADER - length;
            if (length < 3 || length > MAX_FILE || size < 1 || size > 65536) throw new IOException("Invalid Recording Directory");
            byte[] compressed = read(file, HEADER + length, (int) size).array();
            directory = RecordingTrack.inflate(compressed, 0, compressed.length, 65536, inflater(), scratch());
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(directory))) {
            input.readUTF();
            int refs = input.readInt();
            if (refs < 0 || refs > 441) throw new IOException("Invalid Recording Index");
            input.skipNBytes(refs * 16L);
            long[] times = readTimes(input);
            if (times.length > 0 && times.length != Math.min(PlayerRecording.PAGE_TICKS, item.durationTicks - index * PlayerRecording.PAGE_TICKS)) {
                throw new IOException("Invalid Recording Time Range");
            }
            if (clocks.size() >= 256) clocks.remove(clocks.keySet().iterator().next());
            clocks.put(key, times);
            return times;
        }
    }

    Map<String, Object> find(UUID player, long millis, UUID recording) throws IOException {
        return find(player, millis, recording, null);
    }

    Map<String, Object> find(UUID player, long millis, UUID recording, Retrace.Cut cut) throws IOException {
        if (millis <= 0) throw new IllegalArgumentException("Invalid Recording Time");
        if (cut != null && (history == null || !cut.authority().equals(history.authority())))
            throw new IllegalArgumentException("Recording Authority Changed");
        boolean unpublished = false;
        Metadata selected = null;
        int tick = -1;
        long distance = Long.MAX_VALUE;
        for (var candidate : index.player(player)) {
            Metadata item = candidate.item();
            if (recording != null && !item.id.equals(recording) || item.startedAt > millis) continue;
            Entry entry = require(item.id, player);
            if (millis > entry.lastCapture || item.pages == 0) {
                unpublished |= item.active;
                continue;
            }
            int lo = 0, hi = item.pages - 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                long[] page = times(item, mid);
                if (page.length == 0) throw new IllegalArgumentException("Missing Recording Times");
                if (page[page.length - 1] < millis) lo = mid + 1;
                else hi = mid;
            }
            int first = Math.max(0, lo - 1);
            for (int page = first; page <= lo; page++) {
                long[] times = times(item, page);
                if (times.length == 0) continue;
                List<RecordingTrack.Fence> fences = cut == null ? List.of() : fences(item, page);
                int fence = 0;
                Retrace.Cut moment = null;
                for (int i = 0; i < times.length; i++) {
                    int frame = page * PlayerRecording.PAGE_TICKS + i;
                    while (fence < fences.size() && fences.get(fence).time() <= frame) moment = fences.get(fence++).cut();
                    if (cut != null && (!cut.sameWorld(moment) || moment.tick() != cut.tick() || moment.sequence() < cut.sequence())) continue;
                    if (cut == null && times[i] > millis) continue;
                    long delta = Math.abs(millis - times[i]);
                    if (delta < distance || delta == distance && (selected == null || item.id.compareTo(selected.id) < 0)) {
                        selected = item;
                        distance = delta;
                        tick = frame;
                    }
                }
            }
        }
        if (selected == null) throw new IllegalArgumentException(unpublished ? "Recording Tail Is Still Being Saved" : "No Compatible Recording At This Time");
        return Map.of("recording", info(selected.id, player, true), "tick", tick);
    }

    private List<RecordingTrack.Fence> fences(Metadata item, int page) throws IOException {
        var path = page(item.id, page);
        var key = new PageId(item.id, page);
        var stamp = stamp(path);
        var track = resident(key, stamp);
        if (track == null) {
            byte[] data = recordingPage(path, page, stamp);
            if (RecordingTrack.intAt(data, HEADER) != RecordingTrack.MAGIC) return List.of();
            track = track(key, stamp, data, RecordingTrack.intAt(data, 4));
        }
        return track.fences();
    }

    private Entry require(UUID id, UUID playerId) {
        if (gaps.contains(id)) throw new IllegalArgumentException("Recording Coverage Gap");
        Entry entry = catalog.get(id);
        if (entry == null || !entry.info.playerId.equals(playerId)) throw new IllegalArgumentException("Recording Not Found");
        return entry;
    }

    private Path page(UUID id, int index) { return folder.resolve(id.toString()).resolve(index + ".bin"); }

    private static int checksum(byte[] bytes, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(bytes, offset, length);
        return (int) crc.getValue();
    }

    Metadata append(UUID id, int duration, boolean last, String world, int cx, int cz, List<Sample> samples) throws IOException {
        if (gaps.contains(id)) throw new IllegalArgumentException("Recording Coverage Gap");
        Entry entry = catalog.get(id);
        Metadata info = entry.info;
        if (!info.active) throw new IllegalArgumentException("Recording Stopped");
        if (last) {
            entry.finalizing = true;
            changed(id);
        }
        try {
            if (duration > info.durationTicks) {
                if ((duration - 1) / PlayerRecording.PAGE_TICKS != info.pages) throw new IOException("Recording Page Out Of Order");
                PageIndex index = pageIndex(entry, info, duration, world, cx, cz, samples);
                byte[] data = encodePage(entry, info, index.timed && history != null && history.enabled(), samples);
                if (ByteBuffer.wrap(data).getInt() == RecordingTrack.MAGIC) {
                    owners.put(RecordingTrack.owner(id, info.pages), id);
                    refreshCharges();
                }
                byte[] directory = index.directory;
                int size = HEADER + data.length + directory.length;
                var policy = policy();
                if (size > MAX_FILE || size > available() || policy.enabled() && rolling.contains(id) && used() + size > policy.bytes() || info.bytes + size + charges.getOrDefault(id, 0L) > RECORDING_LIMIT) {
                    throw new IllegalArgumentException("Recording Storage Full");
                }
                ByteBuffer file = ByteBuffer.allocate(size);
                file.putInt(duration).putInt(data.length).putInt(0).put(data).put(directory);
                file.putInt(8, checksum(file.array(), HEADER, size - HEADER));
                try (var scope = MigrationPaths.residentScope()) {
                    AtomicFiles.writeNew(page(id, info.pages), file.array());
                }
                bytes += size;
                entry.lastCapture = index.captured;
                info = new Metadata(id, info.playerId, info.name, info.startedAt, duration, true, info.pages + 1, info.bytes + size);
            }
            if (last) {
                var header = new Header(info.id, info.playerId, info.name, info.startedAt, true, 0);
                AtomicFiles.write(folder.resolve(id.toString()).resolve("player.json"), gson.toJson(header).getBytes(StandardCharsets.UTF_8));
            }
            return entry.info = last ? stopped(info) : info;
        } catch (RuntimeException | IOException failure) {
            if (history != null && !Files.exists(page(id, info.pages))) {
                UUID owner = RecordingTrack.owner(id, info.pages);
                owners.remove(owner);
                try {
                    RecordingTrack.await(history.release(Set.of(owner)));
                    refreshCharges();
                } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            }
            incomplete.add(id);
            gap("Recording Write Failed");
            entry.info = stopped(info);
            throw failure;
        } finally {
            entry.finalizing = false;
            changed(id);
            if (!entry.info.active) {
                entry.terrain.clear();
                automatic.remove(id);
            }
        }
    }

    private record PageIndex(byte[] directory, boolean timed, long captured) {}

    private PageIndex pageIndex(Entry entry, Metadata info, int duration, String world, int cx, int cz, List<Sample> samples) throws IOException {
        long captured = -1;
        boolean hasMoments = false;
        for (Sample sample : samples) {
            if (sample.tick != info.pages * PlayerRecording.PAGE_TICKS) break;
            if (sample.reset) entry.terrain.clear();
        }
        entry.terrain.keySet().removeIf(key -> !key.world.equals(world) || Math.abs(key.x - cx) > 10 || Math.abs(key.z - cz) > 10);
        RecordingTrack.RawBuffer index = new RecordingTrack.RawBuffer(256 + entry.terrain.size() * 16);
        try (DataOutputStream out = new DataOutputStream(index)) {
            out.writeUTF(world);
            out.writeInt(entry.terrain.size());
            for (Reference ref : entry.terrain.values()) {
                out.writeInt(ref.page);
                out.writeInt(ref.offset);
                out.writeInt(ref.length);
                out.writeInt(ref.checksum);
            }
            int startTick = info.pages * PlayerRecording.PAGE_TICKS;
            var clock = new ReBit.Writer(1024);
            clock.number(duration - startTick);
            int next = startTick;
            long previous = 0;
            for (Sample sample : samples) {
                if (!sample.moment()) continue;
                hasMoments = true;
                if (sample.tick != next || sample.capturedAt < Math.max(previous, entry.lastCapture)) break;
                clock.number(sample.capturedAt - previous);
                previous = sample.capturedAt;
                next++;
            }
            if (next == duration && entry.lastCapture >= 0) {
                out.writeByte(1);
                byte[] encoded = clock.toByteArray();
                out.writeInt(checksum(encoded, 0, encoded.length));
                out.write(encoded);
                captured = previous;
            }
        }
        return new PageIndex(RecordingTrack.deflate(index.array(), 0, index.size(), deflater(), scratch()), hasMoments, captured);
    }

    private byte[] encodePage(Entry entry, Metadata info, boolean shared, List<Sample> samples) throws IOException {
        PlayerRecording.Writer writer = new PlayerRecording.Writer(shared);
        var moments = new ArrayList<RetraceRuntime.Moment>(shared ? PlayerRecording.PAGE_TICKS : 0);
        var times = new ArrayList<Integer>(shared ? PlayerRecording.PAGE_TICKS : 0);
        boolean temporal = false;
        for (int i = 0, n = samples.size(); i < n; i++) {
            Sample sample = samples.get(i);
            if (sample.frame != null || sample.revision != null) {
                temporal = true;
                break;
            }
        }
        RecordingFacts facts = temporal && shared ? new RecordingFacts() : null;
        RecordedScene projection = temporal && !shared ? new RecordedScene() : null;
        var offsets = new ArrayList<Integer>();
        var chunks = new ArrayList<byte[]>();
        String previous = null;
        for (Sample sample : samples) {
            if (sample.moment()) {
                if (sample.reset || previous != null && !previous.equals(sample.world)) entry.terrain.clear();
                previous = sample.world;
                if (shared) {
                    moments.add(new RetraceRuntime.Moment(sample.world, sample.serverTick, sample.incarnation));
                    times.add(sample.tick);
                }
                continue;
            }
            if (sample.frame != null) {
                if (shared) {
                    sample.frame.writeTo(writer, sample.tick, facts);
                } else {
                    var projected = projection.projectMap(sample.frame);
                    if (projected != null) writer.event(sample.tick, projected, RecordedScene.FALLBACK);
                }
                continue;
            }
            if (sample.event != null) {
                writer.event(sample.tick, sample.event, gson::toJsonTree);
                continue;
            }
            byte[] bytes = sample.revision == null ? sample.chunk : shared ? facts.pointer(sample.revision) : sample.revision.bytes();
            Chunk key = new Chunk(sample.world, RecordingTrack.intAt(bytes, 0), RecordingTrack.intAt(bytes, 4));
            if (bytes.length == 10 && bytes[8] == 0 && bytes[9] == 0) {
                writer.terrain(sample.tick, sample.world, bytes);
                entry.terrain.remove(key);
                continue;
            }
            int offset;
            if (facts != null && sample.revision == null) throw new IOException("Missing Recording Revision");
            if (shared && !temporal) {
                offset = writer.reference(sample.tick, sample.world, bytes.length);
                offsets.add(offset);
                chunks.add(bytes);
            } else offset = writer.terrain(sample.tick, sample.world, bytes);
            entry.terrain.put(key, new Reference(info.pages, offset, bytes.length, checksum(bytes, 0, bytes.length)));
        }
        return shared
            ? RecordingTrack.write(history, RecordingTrack.owner(info.id, info.pages), moments, times, temporal ? null : offsets,
                chunks, facts, writer, deflater(), scratch())
            : writer.archive(RecordingArchive.INSTANCE);
    }

    private static Metadata stopped(Metadata info) {
        return new Metadata(info.id, info.playerId, info.name, info.startedAt, info.durationTicks, false, info.pages, info.bytes);
    }

    private static BasicFileAttributes stamp(Path path) throws IOException {
        var stamp = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!stamp.isRegularFile() || stamp.size() > MAX_FILE || stamp.size() < HEADER) throw new IOException("Invalid Recording Page Size");
        return stamp;
    }

    private static boolean same(BasicFileAttributes a, BasicFileAttributes b) {
        return a.fileKey() != null && a.fileKey().equals(b.fileKey()) && a.size() == b.size() && a.lastModifiedTime().equals(b.lastModifiedTime());
    }

    private RecordingTrack resident(PageId key, BasicFileAttributes stamp) throws IOException {
        Resident item = tracks.get(key);
        if (item == null) return null;
        if (!same(item.stamp, stamp)) {
            trackBytes -= tracks.remove(key).track.weight();
            return null;
        }
        item.track.verify(history);
        return item.track;
    }

    private RecordingTrack track(PageId key, BasicFileAttributes before, byte[] file, int length) throws IOException {
        var track = new RecordingTrack(file, length, inflater(), scratch());
        track.verify(history);
        if (before.fileKey() != null && track.weight() <= 4 << 20) {
            if (!same(before, stamp(page(key.id, key.index)))) throw new IOException("Recording Page Changed");
            Resident old = tracks.put(key, new Resident(before, track));
            trackBytes += track.weight() - (old == null ? 0 : old.track.weight());
            while (tracks.size() > 32 || trackBytes > 4 << 20) trackBytes -= tracks.remove(tracks.keySet().iterator().next()).track.weight();
        }
        return track;
    }

    byte[] recordingPage(UUID id, int index) throws IOException {
        Path path = page(id, index);
        return recordingPage(path, index, stamp(path));
    }

    private static byte[] recordingPage(Path path, int index, BasicFileAttributes stamp) throws IOException {
        try (FileChannel source = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return checked(read(source, 0, (int) stamp.size()).array(), index);
        }
    }

    private static byte[] checked(byte[] file, int index) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(file);
        int duration = data.getInt(), length = data.getInt(), checksum = data.getInt();
        if ((duration - 1) / PlayerRecording.PAGE_TICKS != index || length < 3 || length > data.remaining()
                || checksum != checksum(file, HEADER, file.length - HEADER)) throw new IOException("Invalid Recording Page");
        return file;
    }

    ByteBuffer exportPage(byte[] file, int length, int index, Map<ReplayBundle.Ref, ReplayBundle.Ref> translated) throws IOException {
        if (RecordingTrack.intAt(file, HEADER) != RecordingTrack.MAGIC) return portable(file, length, true);
        return ByteBuffer.wrap(new RecordingTrack(file, length, inflater(), scratch()).materialize(history, true, index, translated, terrain, deflater(), scratch()));
    }

    ByteBuffer portable(byte[] file, int length, boolean packed) throws IOException {
        if (RecordingTrack.intAt(file, HEADER) == RecordingTrack.MAGIC) {
            return ByteBuffer.wrap(new RecordingTrack(file, length, inflater(), scratch()).materialize(history, packed, -1, null, terrain, deflater(), scratch()));
        }
        return PlayerRecording.transfer(file, HEADER, length, packed, RecordingArchive.INSTANCE);
    }

    Map<String, Object> read(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain) throws IOException {
        return read(id, playerId, index, part, baseline, packedTerrain, false);
    }

    Map<String, Object> read(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain, boolean includeCuts) throws IOException {
        return read(id, playerId, index, part, baseline, packedTerrain, includeCuts, true);
    }

    private PlayerRecording.Packed compatible(PlayerRecording.Packed portable, boolean packed, boolean visibility, boolean sparse) {
        var frames = PlayerRecording.decodePage(portable.toByteArray());
        if (sparse && frames.stream().noneMatch(frame -> frame.terrain() != null && frame.terrain().remaining() == 10)) return portable;
        var writer = new PlayerRecording.Writer();
        for (var frame : frames) {
            if (frame.terrain() == null) writer.event(frame.tick(), frame.event());
            else {
                ByteBuffer chunk = frame.terrain();
                byte[] data;
                if (!visibility && chunk.remaining() == 10 && chunk.getShort(chunk.position() + 8) == 0) {
                    byte[] air = "minecraft:air".getBytes(StandardCharsets.UTF_8);
                    data = ByteBuffer.allocate(12 + air.length + 1024).putLong(chunk.getLong()).putShort((short) 1)
                        .putShort((short) air.length).put(air).array();
                } else {
                    data = new byte[chunk.remaining()];
                    chunk.get(data);
                }
                writer.terrain(frame.tick(), frame.event().get("world").getAsString(), data);
            }
        }
        return writer.finishPacked(packed, deflater(), scratch());
    }

    Map<String, Object> read(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain, boolean includeCuts, boolean visibility) throws IOException {
        return read(id, playerId, index, part, baseline, packedTerrain, includeCuts, visibility, true);
    }

    Map<String, Object> read(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain, boolean includeCuts, boolean visibility, boolean sparse) throws IOException {
        return read(id, playerId, index, part, baseline, packedTerrain, includeCuts, visibility, sparse, maxPayload);
    }

    private record ResolvedPage(Delivery delivery, boolean rolling, int start, int end) {}

    private ResolvedPage resolvePage(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain, boolean visibility, boolean sparse, int frameLimit) throws IOException {
        Metadata info = require(id, playerId).info;
        int limit = Math.min(maxPayload, frameLimit);
        int partSize = limit >= 1024 * 1024 ? 448 * 1024 : Math.min(160 * 1024, limit - 2048);
        if (index < 0 || index >= info.pages || part < 0 || part >= 128 || partSize < 1024) throw new IllegalArgumentException("Recording Page Unavailable");
        boolean rollingTrack = rolling.contains(id);
        if (rollingTrack) leases.put(id, System.currentTimeMillis() + 120000);
        Page key = new Page(id, index, baseline, packedTerrain, visibility, sparse);
        Delivery delivery = cache.get(key);
        if (delivery != null) {
            try {
                delivery.current();
            } catch (IOException changed) {
                cachedBytes -= cache.remove(key).weight();
                throw changed;
            }
        } else {
            Path path = page(id, index);
            var stamp = stamp(path);
            var sources = new ArrayList<Source>(baseline ? 8 : 1);
            sources.add(new Source(path, stamp));
            PageId source = new PageId(id, index);
            RecordingTrack track = baseline ? null : resident(source, stamp);
            PlayerRecording.Packed data;
            if (baseline) {
                byte[] file = recordingPage(path, index, stamp);
                data = baseline(id, index, file, HEADER + RecordingTrack.intAt(file, 4), packedTerrain, sources);
            } else {
                ByteBuffer page = null;
                if (track == null) {
                    byte[] file = recordingPage(path, index, stamp);
                    int length = RecordingTrack.intAt(file, 4);
                    if (RecordingTrack.intAt(file, HEADER) == RecordingTrack.MAGIC) track = track(source, stamp, file, length);
                    else page = portable(file, length, packedTerrain);
                }
                if (track != null) {
                    data = track.materializePacked(history, packedTerrain, terrain, deflater(), scratch());
                } else {
                    byte[] raw = page.remaining() == page.array().length ? page.array()
                        : Arrays.copyOfRange(page.array(), page.arrayOffset() + page.position(), page.arrayOffset() + page.limit());
                    data = PlayerRecording.Packed.wrap(raw);
                }
                if (!visibility || !sparse) data = compatible(data, packedTerrain, visibility, sparse);
            }
            delivery = new Delivery(data, sources, track == null ? null : track.fences());
            if (delivery.current()) {
                cache.put(key, delivery);
                cachedBytes += delivery.weight();
                trimDeliveries();
            }
        }
        if (delivery.length > 128L * partSize) throw new IOException("Recording Page Too Large");
        int start = part * partSize;
        if (start >= delivery.length) throw new IllegalArgumentException("Recording Part Unavailable");
        int end = Math.min(start + partSize, delivery.length);
        return new ResolvedPage(delivery, rollingTrack, start, end);
    }

    Map<String, Object> read(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain, boolean includeCuts, boolean visibility, boolean sparse, int frameLimit) throws IOException {
        ResolvedPage resolved = resolvePage(id, playerId, index, part, baseline, packedTerrain, visibility, sparse, frameLimit);
        Delivery delivery = resolved.delivery;
        String value = delivery.part(resolved.start, resolved.end);
        if (includeCuts && part == 0 && delivery.fences != null) {
            return Map.of("cuts", delivery.fences.stream().map(RecordingTrack.Fence::wire).toList(), "rolling", resolved.rolling, "data", value, "page", index, "part", part, "more", resolved.end < delivery.length);
        }
        return Map.of("rolling", resolved.rolling, "data", value, "page", index, "part", part, "more", resolved.end < delivery.length);
    }

    byte[] readPagePayload(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain, boolean includeCuts,
                           boolean visibility, boolean sparse, int frameLimit, String action, String requestId, String rawPlayerId) throws IOException {
        ResolvedPage resolved = resolvePage(id, playerId, index, part, baseline, packedTerrain, visibility, sparse, frameLimit);
        Delivery delivery = resolved.delivery;
        boolean cuts = includeCuts && part == 0 && delivery.fences != null;
        var prefix = new StringBuilder(cuts ? 1024 : 256);
        prefix.append("{\"type\":\"player_recording\",\"action\":");
        gson.toJson(action, prefix);
        prefix.append(",\"requestId\":");
        gson.toJson(requestId, prefix);
        prefix.append(",\"playerId\":");
        gson.toJson(rawPlayerId, prefix);
        prefix.append(",\"success\":true");
        if (cuts) {
            prefix.append(",\"cuts\":");
            gson.toJson(delivery.fences.stream().map(RecordingTrack.Fence::wire).toList(), prefix);
        }
        prefix.append(",\"rolling\":").append(resolved.rolling)
            .append(",\"page\":").append(index)
            .append(",\"part\":").append(part)
            .append(",\"more\":").append(resolved.end < delivery.length)
            .append(",\"data\":\"");
        byte[] head = prefix.toString().getBytes(StandardCharsets.UTF_8);
        int dataLen = resolved.end - resolved.start;
        byte[] payload = new byte[head.length + dataLen + 2];
        System.arraycopy(head, 0, payload, 0, head.length);
        delivery.writePart(resolved.start, resolved.end, payload, head.length);
        payload[head.length + dataLen] = '"';
        payload[head.length + dataLen + 1] = '}';
        return payload;
    }

    private static ByteBuffer read(FileChannel source, int offset, int length) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        source.position(offset);
        while (bytes.hasRemaining()) if (source.read(bytes) <= 0) throw new IOException("Truncated Recording Terrain");
        return bytes.flip();
    }

    private void trimDeliveries() {
        while (cache.size() > 64 || cachedBytes > 16 << 20) cachedBytes -= cache.pollFirstEntry().getValue().weight();
    }

    private final class TemporalBatch {
        private RetraceTerrain source;
        private final List<byte[]> digests = new ArrayList<>(32);
        private final long[] coords = new long[32];

        void add(PlayerRecording.Writer writer, int index, String world, byte[] digest, long coordinates) throws IOException {
            coords[digests.size()] = coordinates;
            digests.add(digest);
            if (digests.size() == 32) flush(writer, index, world);
        }

        void flush(PlayerRecording.Writer writer, int index, String world) throws IOException {
            if (digests.isEmpty()) return;
            if (source == null) source = new RetraceTerrain();
            var data = RecordingTrack.await(history.readTerrain(source, digests));
            for (int i = 0; i < data.size(); i++) {
                byte[] chunk = terrain.project(data.get(i));
                if (coords[i] != RecordingFacts.longAt(chunk, 0)) {
                    throw new IOException("Mismatched Recording Terrain");
                }
                writer.terrain(index * PlayerRecording.PAGE_TICKS, world, chunk);
            }
            digests.clear();
        }
    }

    private PlayerRecording.Packed baseline(UUID id, int index, byte[] file, int offset, boolean packedTerrain, List<Source> sources) throws IOException {
        PlayerRecording.Writer writer = new PlayerRecording.Writer();
        byte[] indexData = RecordingTrack.inflate(file, offset, file.length - offset, 65536, inflater(), scratch());
        try (var input = new DataInputStream(new ByteArrayInputStream(indexData))) {
            String world = input.readUTF();
            int count = input.readInt();
            if (count < 0 || count > 441) throw new IOException("Invalid Recording Terrain Index");
            Map<Integer, List<Reference>> reads = new LinkedHashMap<>();
            int remaining = PlayerRecording.MAX_BYTES;
            for (int i = 0; i < count; i++) {
                Reference ref = new Reference(input.readInt(), input.readInt(), input.readInt(), input.readInt());
                if (ref.page < 0 || ref.page >= index || ref.offset < 3 || ref.length < 8 || ref.length > remaining || ref.length > PlayerRecording.MAX_BYTES - ref.offset) {
                    throw new IOException("Invalid Recording Terrain Pointer");
                }
                remaining -= ref.length;
                reads.computeIfAbsent(ref.page, ignored -> new ArrayList<>()).add(ref);
            }
            var pending = new ArrayList<Reference>(count);
            var ids = new ArrayList<byte[]>(count);
            var temporal = new TemporalBatch();
            for (var group : reads.entrySet()) {
                var key = new PageId(id, group.getKey());
                Path path = page(id, key.index);
                var stamp = stamp(path);
                sources.add(new Source(path, stamp));
                group.getValue().sort(Comparator.comparingInt(Reference::offset));
                var track = resident(key, stamp);
                if (track != null) {
                    queueTerrain(writer, index, world, pending, ids, temporal, track, group.getValue());
                    continue;
                }
                try (FileChannel source = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    var prefix = read(source, 0, HEADER + 4);
                    int packed = prefix.getInt(4);
                    if (packed < 8 || packed > PlayerRecording.MAX_PACKED) throw new IOException("Invalid Recording Size");
                    if (prefix.getInt(HEADER) == RecordingTrack.MAGIC) {
                        var sourceFile = checked(read(source, 0, (int) stamp.size()).array(), key.index);
                        track = track(key, stamp, sourceFile, packed);
                        queueTerrain(writer, index, world, pending, ids, temporal, track, group.getValue());
                        continue;
                    }
                    temporal.flush(writer, index, world);
                    flushTerrain(writer, index, world, pending, ids);
                    var directory = new PlayerRecording.Directory(read(source, HEADER, Math.min(packed, PlayerRecording.MAX_HEADER)), packed, RecordingArchive.INSTANCE);
                    int previous = -1;
                    byte[] segment = null;
                    for (Reference ref : group.getValue()) {
                        if (ref.offset + ref.length > directory.size()) throw new IOException("Invalid Recording Terrain Range");
                        byte[] chunk = new byte[ref.length];
                        for (int copied = 0; copied < ref.length;) {
                            int position = ref.offset + copied;
                            int block = position / directory.blockSize();
                            if (block != previous) {
                                int start = directory.offset(block);
                                byte[] bytes = read(source, HEADER + start, directory.offset(block + 1) - start).array();
                                segment = directory.expand(block, bytes);
                                previous = block;
                            }
                            int start = position % directory.blockSize();
                            int length = Math.min(ref.length - copied, segment.length - start);
                            System.arraycopy(segment, start, chunk, copied, length);
                            copied += length;
                        }
                        if (checksum(chunk, 0, ref.length) != ref.checksum) throw new IOException("Invalid Recording Terrain");
                        writer.terrain(index * PlayerRecording.PAGE_TICKS, world, chunk);
                    }
                }
            }
            temporal.flush(writer, index, world);
            flushTerrain(writer, index, world, pending, ids);
        }
        return writer.finishPacked(packedTerrain, deflater(), scratch());
    }

    private void queueTerrain(PlayerRecording.Writer writer, int index, String world, List<Reference> pending, List<byte[]> ids,
                              TemporalBatch temporal, RecordingTrack track, List<Reference> group) throws IOException {
        if (!track.temporal()) {
            temporal.flush(writer, index, world);
            for (Reference ref : group) ids.add(track.digest(ref.offset, ref.length));
            pending.addAll(group);
            return;
        }
        flushTerrain(writer, index, world, pending, ids);
        for (Reference ref : group) {
            temporal.add(writer, index, world, track.pointer(world, ref.offset, ref.length, ref.checksum), track.coordinates(ref.offset));
        }
    }

    private void flushTerrain(PlayerRecording.Writer writer, int index, String world, List<Reference> pending, List<byte[]> ids) throws IOException {
        if (ids.isEmpty()) return;
        var chunks = RecordingTrack.await(history.readContent(ids));
        int max = 0;
        for (int i = 0; i < ids.size(); i++) {
            int length = chunks.get(i).length();
            if (length != pending.get(i).length) throw new IOException("Invalid Recording Terrain");
            max = Math.max(max, length);
        }
        byte[] scratch = new byte[max];
        for (int i = 0; i < ids.size(); i++) {
            Reference ref = pending.get(i);
            chunks.get(i).copyInto(scratch, 0);
            if (checksum(scratch, 0, ref.length) != ref.checksum) throw new IOException("Invalid Recording Terrain");
            writer.terrain(index * PlayerRecording.PAGE_TICKS, world, scratch, ref.length);
        }
        pending.clear();
        ids.clear();
    }
}
