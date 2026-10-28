package restudio.resync.player;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.entity.Player;
import restudio.resync.Log;
import restudio.resync.ReSync;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.server.ReSyncServer;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

public class PlayerTrackingManager implements PlayerTrackingService {
    private static final int MAX_RECENT_EVENTS = 250;
    private static final int MAX_SESSIONS = 100;
    private volatile Path dossierDirectory;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Map<UUID, PlayerDossier> dossiers = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerHistoryArchive.Document> pendingHistory = new ConcurrentHashMap<>();
    private final PlayerHistoryArchive historyArchive;
    private final Executor historyExecutor;
    private final ScheduledExecutorService historyScheduler;
    private final AtomicBoolean historyScheduled = new AtomicBoolean();
    private final AtomicLong historyVersion = new AtomicLong();
    private final Object historyBarrierLock = new Object();
    private HistoryBarrier historyBarrier;
    private HistoryBarrier nextHistoryBarrier;
    private final List<PlayerTrackingListener> listeners = new CopyOnWriteArrayList<>();
    private final ReentrantReadWriteLock persistenceFence = new ReentrantReadWriteLock(true);
    private volatile PersistenceState persistenceState = PersistenceState.OPEN;

    private enum PersistenceState {
        OPEN,
        QUIESCED
    }

    public PlayerTrackingManager(ReSync plugin) {
        this(resolveDataRoot(plugin), Path.of("").toAbsolutePath().resolve("Remotely/player-history/resync"));
    }

    public PlayerTrackingManager(Path dataRoot) {
        this(dataRoot, dataRoot.resolve("Remotely/player-history/resync"));
    }

    public PlayerTrackingManager(Path dataRoot, Path historyDirectory) {
        this(dataRoot, historyDirectory, Runnable::run);
    }

    public PlayerTrackingManager(Path dataRoot, Path historyDirectory, Executor historyExecutor) {
        Path scope = MigrationPaths.requirePath(dataRoot, "dataRoot");
        this.dossierDirectory = scope.resolve("player-dossiers").toAbsolutePath().normalize();
        this.historyArchive = new PlayerHistoryArchive(historyDirectory);
        this.historyExecutor = Objects.requireNonNull(historyExecutor);
        this.historyScheduler = historyExecutor instanceof ScheduledExecutorService scheduler ? scheduler : null;
        ensureDirectory();
        recoverPersistence();
        loadAll();
        scheduleHistory();
    }

    public Path getDossierDirectory() {
        return dossierDirectory;
    }

    private static Path resolveDataRoot(ReSync plugin) {
        if (plugin == null) {
            throw new IllegalArgumentException("Plugin is required");
        }
        ReSyncServer server = plugin.getReSyncServer();
        return server == null ? plugin.getDataFolder().toPath() : server.getDataRoot();
    }

    public synchronized void flushPersistence() throws IOException {
        persistenceFence.writeLock().lock();
        try {
            requireDossierDirectory();
            flushHistory();
            StorageSafety.forceDirectory(dossierDirectory);
        } finally {
            persistenceFence.writeLock().unlock();
        }
    }

    public void quiescePersistence() {
        persistenceFence.writeLock().lock();
        try {
            flushHistory();
            persistenceState = PersistenceState.QUIESCED;
        } catch (IOException failure) {
            throw new IllegalStateException("Player History Archive Could Not Be Flushed", failure);
        } finally {
            persistenceFence.writeLock().unlock();
        }
    }

    public void resumePersistence() throws IOException {
        persistenceFence.writeLock().lock();
        try {
            healthCheckPersistenceLocked();
            flushHistory();
            persistenceState = PersistenceState.OPEN;
        } finally {
            persistenceFence.writeLock().unlock();
        }
    }

    public void rebindPersistence(Path candidateDossierRoot) throws IOException {
        persistenceFence.writeLock().lock();
        try {
            if (persistenceState != PersistenceState.QUIESCED) {
                throw new IOException("Player dossier persistence must be quiesced before rebind");
            }
            flushHistory();
            Path candidate = requireDossierDirectory(candidateDossierRoot, "player dossier rebind root");
            Loaded loaded = readDossiers(candidate);
            dossierDirectory = candidate;
            dossiers.clear();
            dossiers.putAll(loaded.dossiers());
            pendingHistory.clear();
            pendingHistory.putAll(loaded.pending());
        } finally {
            persistenceFence.writeLock().unlock();
        }
    }

    public void healthCheckPersistence() throws IOException {
        persistenceFence.writeLock().lock();
        try {
            healthCheckPersistenceLocked();
        } finally {
            persistenceFence.writeLock().unlock();
        }
    }

    @Override
    public Collection<PlayerDossier> getDossiers() {
        persistenceFence.readLock().lock();
        try {
            List<PlayerDossier> copies = new ArrayList<>();
            for (PlayerDossier dossier : dossiers.values()) {
                synchronized (dossier) {
                    copies.add(dossier.copy());
                }
            }
            copies.sort(Comparator.comparing(PlayerDossier::getPlayerName, String.CASE_INSENSITIVE_ORDER));
            return copies;
        } finally {
            persistenceFence.readLock().unlock();
        }
    }

    @Override
    public PlayerDossier getDossier(UUID playerId) {
        persistenceFence.readLock().lock();
        try {
            PlayerDossier dossier = dossiers.get(playerId);
            if (dossier == null) {
                return null;
            }
            synchronized (dossier) {
                return dossier.copy();
            }
        } finally {
            persistenceFence.readLock().unlock();
        }
    }

    @Override
    public void markOnline(Player player, String source) {
        if (player == null) {
            return;
        }
        update(player.getUniqueId(), player.getName(), dossier -> {
            long now = System.currentTimeMillis();
            dossier.setOnline(true);
            dossier.setLastSeenAt(now);
            if (dossier.getFirstSeenAt() <= 0) {
                dossier.setFirstSeenAt(now);
            }
            PlayerSessionRecord current = dossier.getActiveSession();
            if (current == null || current.getEndedAt() > 0) {
                PlayerSessionRecord session = new PlayerSessionRecord();
                session.setSessionId(UUID.randomUUID().toString());
                session.setSource(source);
                session.setStartedAt(now);
                dossier.setActiveSession(session);
            }
        }, "playerOnline", true);
    }

    @Override
    public void markOffline(UUID playerId, String playerName, String source) {
        if (playerId == null) {
            return;
        }
        update(playerId, playerName, dossier -> {
            long now = System.currentTimeMillis();
            dossier.setOnline(false);
            dossier.setLastSeenAt(now);
            PlayerSessionRecord session = dossier.getActiveSession();
            if (session != null && session.getEndedAt() <= 0) {
                session.setEndedAt(now);
                session.setDurationMs(Math.max(0L, now - session.getStartedAt()));
                if (source != null && !source.isBlank()) {
                    session.setSource(source);
                }
                dossier.setTotalPlayTimeMs(dossier.getTotalPlayTimeMs() + session.getDurationMs());
                dossier.getSessions().add(0, session.copy());
                trimSessions(dossier);
            }
            dossier.setActiveSession(null);
        }, "playerOffline", true);
    }

    @Override
    public void recordEvent(UUID playerId, String playerName, String moduleId, String category, String type, Map<String, Object> data) {
        if (playerId == null) {
            return;
        }
        update(playerId, playerName, dossier -> {
            long now = System.currentTimeMillis();
            dossier.setLastSeenAt(now);
            if (dossier.getFirstSeenAt() <= 0) {
                dossier.setFirstSeenAt(now);
            }
            PlayerEventRecord event = new PlayerEventRecord();
            event.setEventId(UUID.randomUUID().toString());
            event.setTimestamp(now);
            event.setModuleId(moduleId);
            event.setCategory(category);
            event.setType(type);
            event.setData(data == null ? Map.of() : data);
            dossier.getRecentEvents().add(0, event);
            while (dossier.getRecentEvents().size() > MAX_RECENT_EVENTS) {
                dossier.getRecentEvents().remove(dossier.getRecentEvents().size() - 1);
            }
        }, category + ':' + type, true);
    }

    @Override
    public void upsertFacet(UUID playerId, String playerName, String facetId, String moduleId, Map<String, Object> data) {
        upsertFacet(playerId, playerName, facetId, moduleId, null, data);
    }

    @Override
    public void upsertFacet(UUID playerId, String playerName, String facetId, String moduleId, PlayerFacetMetadata metadata, Map<String, Object> data) {
        if (playerId == null || facetId == null || facetId.isBlank()) {
            return;
        }
        update(playerId, playerName, dossier -> {
            PlayerFacetState facet = new PlayerFacetState();
            facet.setFacetId(facetId);
            facet.setModuleId(moduleId);
            facet.setUpdatedAt(System.currentTimeMillis());
            facet.setMetadata(metadata);
            facet.setData(data == null ? Map.of() : data);
            dossier.getFacets().put(facetId, facet);
        }, "facet:" + facetId, false);
    }

    @Override
    public void removeFacet(UUID playerId, String facetId) {
        if (playerId == null || facetId == null || facetId.isBlank()) {
            return;
        }
        update(playerId, null, dossier -> dossier.getFacets().remove(facetId), "facetRemoved:" + facetId, false);
    }

    @Override
    public void addListener(PlayerTrackingListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    @Override
    public void removeListener(PlayerTrackingListener listener) {
        listeners.remove(listener);
    }

    private void update(UUID playerId, String playerName, Consumer<PlayerDossier> mutator, String reason, boolean historical) {
        PlayerDossier snapshot;
        persistenceFence.readLock().lock();
        try {
            requirePersistenceOpen();
            snapshot = dossiers.compute(playerId, (id, current) -> {
                PlayerDossier candidate = current == null ? createDossier(id) : current.copy();
                if (playerName != null && !playerName.isBlank()) {
                    candidate.setPlayerName(playerName);
                }
                mutator.accept(candidate);
                PlayerHistoryArchive.Document pending = historical ? PlayerHistoryArchive.pending(candidate, pendingHistory.get(id)) : pendingHistory.get(id);
                save(candidate, pending);
                if (pending != null) {
                    pendingHistory.put(id, pending);
                    if (historical) historyVersion.incrementAndGet();
                }
                return candidate;
            }).copy();
        } finally {
            persistenceFence.readLock().unlock();
        }
        if (historical) scheduleHistory();
        notifyListeners(PlayerTrackingUpdate.delta(reason, snapshot));
    }

    private PlayerDossier createDossier(UUID playerId) {
        PlayerDossier dossier = new PlayerDossier();
        dossier.setPlayerId(playerId.toString());
        dossier.setPlayerName(playerId.toString());
        dossier.setFirstSeenAt(System.currentTimeMillis());
        dossier.setLastSeenAt(System.currentTimeMillis());
        dossier.setSessions(new ArrayList<>());
        dossier.setRecentEvents(new ArrayList<>());
        dossier.setFacets(new LinkedHashMap<>());
        return dossier;
    }

    private void trimSessions(PlayerDossier dossier) {
        while (dossier.getSessions().size() > MAX_SESSIONS) {
            dossier.getSessions().remove(dossier.getSessions().size() - 1);
        }
    }

    private void ensureDirectory() {
        try {
            Files.createDirectories(dossierDirectory);
            requireDossierDirectory();
        } catch (IOException e) {
            Log.warn("Failed to create dossier directory: " + e.getMessage());
        }
    }

    private void loadAll() {
        try (var stream = Files.list(dossierDirectory)) {
            stream.filter(path -> path.getFileName().toString().endsWith(".json"))
                .toList().forEach(this::load);
        } catch (IOException e) {
            Log.warn("Failed to load player dossiers: " + e.getMessage());
        }
    }

    private void load(Path path) {
        try {
            String fileName = path.getFileName().toString();
            if (!fileName.endsWith(".json")) {
                return;
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Player dossier is not a regular file: " + fileName);
            }
            String fileId = StorageSafety.validateId(fileName.substring(0, fileName.length() - 5));
            String json = StorageSafety.readUtf8(path);
            JsonObject encoded = JsonParser.parseString(json).getAsJsonObject();
            PlayerDossier dossier = gson.fromJson(encoded, PlayerDossier.class);
            if (dossier == null || dossier.getPlayerId() == null || dossier.getPlayerId().isBlank()) {
                return;
            }
            StorageSafety.validateId(dossier.getPlayerId());
            if (!fileId.equals(dossier.getPlayerId())) {
                throw new IOException("Player dossier file id does not match its player id: " + fileName);
            }
            PlayerHistoryArchive.Document pending = PlayerHistoryArchive.readPending(encoded.get("_historyPending"), fileId);
            normalizeLoadedDossier(dossier);
            if (dossier.isOnline()) {
                dossier.setOnline(false);
            }
            closeStaleSession(dossier);
            UUID playerId = UUID.fromString(dossier.getPlayerId());
            pending = PlayerHistoryArchive.pending(dossier, pending);
            save(dossier, pending);
            pendingHistory.put(playerId, pending);
            dossiers.put(playerId, dossier);
        } catch (Exception e) {
            Log.warn("Failed to load dossier " + path.getFileName() + ": " + e.getMessage());
        }
    }

    private boolean normalizeLoadedDossier(PlayerDossier dossier) {
        boolean changed = false;
        if (dossier.getPlayerName() == null || dossier.getPlayerName().isBlank()) {
            dossier.setPlayerName(dossier.getPlayerId());
            changed = true;
        }
        if (dossier.getSessions() == null) {
            dossier.setSessions(new ArrayList<>());
            changed = true;
        }
        if (dossier.getRecentEvents() == null) {
            dossier.setRecentEvents(new ArrayList<>());
            changed = true;
        }
        if (dossier.getFacets() == null) {
            dossier.setFacets(new LinkedHashMap<>());
            changed = true;
        }
        return changed;
    }

    private void recoverPersistence() {
        try {
            Path root = requireDossierDirectory();
            int recovered = StorageSafety.recoverAtomicWrites(root);
            if (recovered > 0) {
                Log.warn("Preserved " + recovered + " interrupted player history writes in "
                    + root.resolve(".quarantine/atomic-writes"));
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to recover player history persistence", exception);
        }
    }

    private boolean closeStaleSession(PlayerDossier dossier) {
        PlayerSessionRecord session = dossier.getActiveSession();
        if (session == null || session.getEndedAt() > 0) {
            dossier.setActiveSession(null);
            return session != null;
        }
        long now = Math.max(session.getStartedAt(), dossier.getLastSeenAt());
        session.setEndedAt(now);
        session.setDurationMs(Math.max(0L, now - session.getStartedAt()));
        session.setSource("startupRecovery");
        dossier.setLastSeenAt(now);
        dossier.setTotalPlayTimeMs(dossier.getTotalPlayTimeMs() + session.getDurationMs());
        dossier.getSessions().add(0, session.copy());
        trimSessions(dossier);
        dossier.setActiveSession(null);
        return true;
    }

    private void save(PlayerDossier dossier, PlayerHistoryArchive.Document pending) {
        try {
            Path path = StorageSafety.jsonFile(dossierDirectory, dossier.getPlayerId());
            JsonObject encoded = gson.toJsonTree(dossier).getAsJsonObject();
            if (pending != null) encoded.add("_historyPending", gson.toJsonTree(pending));
            StorageSafety.writeUtf8AtomicStrict(path, gson.toJson(encoded));
        } catch (IOException | IllegalArgumentException exception) {
            throw new IllegalStateException("Failed to save player history: " + dossier.getPlayerId(), exception);
        }
    }

    private void publishHistory(UUID playerId, PlayerHistoryArchive.Document pending) {
        if (pending == null) return;
        try {
            historyArchive.apply(pending);
            pendingHistory.remove(playerId, pending);
        } catch (IOException | RuntimeException failure) {
            Log.warn("Player history archive is pending for " + playerId + ": " + failure.getMessage());
        }
    }

    private void scheduleHistory() {
        if (pendingHistory.isEmpty() || !historyScheduled.compareAndSet(false, true)) return;
        try {
            historyExecutor.execute(this::writeHistory);
        } catch (RuntimeException failure) {
            historyScheduled.set(false);
            Log.warn("Player history archive is pending: " + failure.getMessage());
        }
    }

    @Override
    public CompletionStage<Void> historyReady() {
        HistoryBarrier selected;
        boolean schedule = false;
        long version = historyVersion.get();
        synchronized (historyBarrierLock) {
            if (historyBarrier == null) {
                selected = new HistoryBarrier(version);
                historyBarrier = selected;
                schedule = true;
            } else if (!historyBarrier.started) {
                selected = historyBarrier;
                selected.version = Math.max(selected.version, version);
            } else {
                if (nextHistoryBarrier == null) nextHistoryBarrier = new HistoryBarrier(version);
                selected = nextHistoryBarrier;
                selected.version = Math.max(selected.version, version);
            }
        }
        if (schedule) scheduleHistoryBarrier(selected);
        return selected.result.copy();
    }

    private void scheduleHistoryBarrier(HistoryBarrier barrier) {
        try { historyExecutor.execute(() -> writeHistoryBarrier(barrier)); }
        catch (RuntimeException failure) { finishHistoryBarrier(barrier, failure); }
    }

    private void writeHistoryBarrier(HistoryBarrier barrier) {
        synchronized (historyBarrierLock) {
            if (historyBarrier != barrier) return;
            barrier.started = true;
        }
        Throwable failure = null;
        boolean writeLocked = false;
        boolean readLocked = false;
        try {
            writeLocked = persistenceFence.writeLock().tryLock();
            if (!writeLocked) {
                if (historyScheduler != null && System.nanoTime() < barrier.deadline) {
                    historyScheduler.schedule(() -> writeHistoryBarrier(barrier), 10, TimeUnit.MILLISECONDS);
                    return;
                }
                throw new IOException("History Archive Is Busy");
            }
            requirePersistenceOpen();
            if (historyVersion.get() < barrier.version) throw new IOException("History Archive Changed");
            List<Map.Entry<UUID, PlayerHistoryArchive.Document>> cut = pendingHistory.entrySet().stream()
                .map(entry -> Map.entry(entry.getKey(), entry.getValue())).toList();
            persistenceFence.readLock().lock();
            readLocked = true;
            persistenceFence.writeLock().unlock();
            writeLocked = false;
            for (Map.Entry<UUID, PlayerHistoryArchive.Document> item : cut) {
                historyArchive.apply(item.getValue());
                pendingHistory.remove(item.getKey(), item.getValue());
            }
            if (!cut.isEmpty()) historyArchive.flush();
        } catch (IOException | RuntimeException error) {
            failure = error;
        } finally {
            if (writeLocked) persistenceFence.writeLock().unlock();
            if (readLocked) persistenceFence.readLock().unlock();
        }
        finishHistoryBarrier(barrier, failure);
    }

    private void finishHistoryBarrier(HistoryBarrier barrier, Throwable failure) {
        HistoryBarrier next;
        synchronized (historyBarrierLock) {
            if (historyBarrier != barrier) return;
            next = nextHistoryBarrier;
            historyBarrier = next;
            nextHistoryBarrier = null;
        }
        if (failure == null) barrier.result.complete(null);
        else barrier.result.completeExceptionally(failure);
        if (next != null) scheduleHistoryBarrier(next);
    }

    private static final class HistoryBarrier {
        private long version;
        private boolean started;
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        private final CompletableFuture<Void> result = new CompletableFuture<>();

        private HistoryBarrier(long version) { this.version = version; }
    }

    private void writeHistory() {
        long version = historyVersion.get();
        persistenceFence.readLock().lock();
        try {
            if (persistenceState != PersistenceState.OPEN) return;
            List<Map.Entry<UUID, PlayerHistoryArchive.Document>> work = pendingHistory.entrySet().stream()
                .map(entry -> Map.entry(entry.getKey(), entry.getValue())).toList();
            for (Map.Entry<UUID, PlayerHistoryArchive.Document> item : work) publishHistory(item.getKey(), item.getValue());
        } finally {
            persistenceFence.readLock().unlock();
            historyScheduled.set(false);
            if (historyVersion.get() != version) scheduleHistory();
        }
    }

    private void flushHistory() throws IOException {
        for (Map.Entry<UUID, PlayerHistoryArchive.Document> item : pendingHistory.entrySet()) {
            historyArchive.apply(item.getValue());
            pendingHistory.remove(item.getKey(), item.getValue());
        }
        historyArchive.flush();
    }

    private void requirePersistenceOpen() {
        if (persistenceState != PersistenceState.OPEN) {
            throw new IllegalStateException("Player dossier persistence is quiesced; mutation rejected");
        }
    }

    private void healthCheckPersistenceLocked() throws IOException {
        Path root = requireDossierDirectory();
        readDossiers(root);
        StorageSafety.forceDirectory(root);
    }

    private Path requireDossierDirectory() throws IOException {
        return requireDossierDirectory(dossierDirectory, "player dossier root");
    }

    private Path requireDossierDirectory(Path root, String name) throws IOException {
        Path normalized = MigrationPaths.requireDirectory(root, name);
        MigrationPaths.requireNoSymlinkTree(normalized);
        return normalized;
    }

    private Loaded readDossiers(Path root) throws IOException {
        StorageSafety.validateAtomicWriteRecovery(root);
        Map<UUID, PlayerDossier> loaded = new LinkedHashMap<>();
        Map<UUID, PlayerHistoryArchive.Document> pending = new LinkedHashMap<>();
        try (var stream = Files.list(root)) {
            for (Path path : stream.sorted().toList()) {
                if (path.getFileName().toString().equals(".quarantine")) {
                    continue;
                }
                if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) {
                    throw new IOException("Player dossier root contains a non-regular file: " + path.getFileName());
                }
                String fileName = path.getFileName().toString();
                if (!fileName.endsWith(".json")) {
                    throw new IOException("Player dossier root contains an unexpected file: " + fileName);
                }
                String fileId;
                try {
                    fileId = StorageSafety.validateId(fileName.substring(0, fileName.length() - 5));
                } catch (IllegalArgumentException exception) {
                    throw new IOException("Player dossier has an unsafe file name: " + fileName, exception);
                }
                PlayerDossier dossier;
                JsonObject encoded;
                try {
                    encoded = JsonParser.parseString(StorageSafety.readUtf8(path)).getAsJsonObject();
                    dossier = gson.fromJson(encoded, PlayerDossier.class);
                } catch (RuntimeException exception) {
                    throw new IOException("Failed to parse player dossier: " + fileName, exception);
                }
                if (dossier == null || dossier.getPlayerId() == null || dossier.getPlayerId().isBlank()) {
                    throw new IOException("Player dossier is missing its player id: " + fileName);
                }
                try {
                    StorageSafety.validateId(dossier.getPlayerId());
                } catch (IllegalArgumentException exception) {
                    throw new IOException("Player dossier has an unsafe player id: " + fileName, exception);
                }
                UUID playerId;
                try {
                    playerId = UUID.fromString(dossier.getPlayerId());
                } catch (IllegalArgumentException exception) {
                    throw new IOException("Player dossier has an invalid player id: " + fileName, exception);
                }
                if (!fileId.equals(dossier.getPlayerId())) {
                    throw new IOException("Player dossier file id does not match its player id: " + fileName);
                }
                normalizeLoadedDossier(dossier);
                try {
                    PlayerHistoryArchive.Document checkpoint = PlayerHistoryArchive.readPending(encoded.get("_historyPending"), fileId);
                    pending.put(playerId, PlayerHistoryArchive.pending(dossier, checkpoint));
                } catch (RuntimeException failure) {
                    throw new IOException("Invalid Pending Player History: " + fileName, failure);
                }
                if (loaded.put(playerId, dossier) != null) {
                    throw new IOException("Duplicate player dossier id: " + dossier.getPlayerId());
                }
            }
        }
        return new Loaded(loaded, pending);
    }

    private record Loaded(Map<UUID, PlayerDossier> dossiers, Map<UUID, PlayerHistoryArchive.Document> pending) {}

    private void notifyListeners(PlayerTrackingUpdate update) {
        for (PlayerTrackingListener listener : listeners) {
            listener.onUpdate(update);
        }
    }
}
