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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.Set;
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
    private static final int MAX_PENDING = 1024;
    private static final int MAX_PENDING_FACETS = 64;
    private final Object workLock = new Object();
    private final Map<UUID, PendingFacets> pendingFacets = new LinkedHashMap<>();
    private final Deque<PendingChange> pendingChanges = new ArrayDeque<>();
    private final Map<UUID, Integer> queuedPlayers = new LinkedHashMap<>();
    private final Set<CompletableFuture<Void>> historyAdmissions = new LinkedHashSet<>();
    private final AtomicBoolean writesScheduled = new AtomicBoolean();
    private long persistenceGeneration;
    private boolean writesClosed;
    private volatile Path dossierDirectory;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Map<UUID, Stored> dossiers = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerHistoryArchive.Document> pendingHistory = new ConcurrentHashMap<>();
    private final PlayerHistoryArchive historyArchive;
    private final Executor persistenceExecutor;
    private final ScheduledExecutorService persistenceScheduler;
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

    public PlayerTrackingManager(Path dataRoot, Path historyDirectory, Executor persistenceExecutor) {
        Path scope = MigrationPaths.requirePath(dataRoot, "dataRoot");
        this.dossierDirectory = scope.resolve("player-dossiers").toAbsolutePath().normalize();
        this.historyArchive = new PlayerHistoryArchive(historyDirectory);
        this.persistenceExecutor = Objects.requireNonNull(persistenceExecutor);
        this.persistenceScheduler = persistenceExecutor instanceof ScheduledExecutorService scheduler ? scheduler : null;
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
            closeWrites();
            flushPending();
            requireDossierDirectory();
            flushHistory();
            StorageSafety.forceDirectory(dossierDirectory);
        } finally {
            openWrites();
            persistenceFence.writeLock().unlock();
        }
    }

    public void quiescePersistence() {
        persistenceFence.writeLock().lock();
        try {
            closeWrites();
            flushPending();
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
            flushPending();
            flushHistory();
            persistenceState = PersistenceState.OPEN;
            openWrites();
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
            synchronized (workLock) {
                if (!pendingFacets.isEmpty() || !pendingChanges.isEmpty()) throw new IOException("Player Writes Must Drain Before Rebind");
            }
            flushHistory();
            Path candidate = requireDossierDirectory(candidateDossierRoot, "player dossier rebind root");
            Loaded loaded = readDossiers(candidate);
            dossierDirectory = candidate;
            dossiers.clear();
            loaded.dossiers().forEach((id, dossier) -> dossiers.put(id, new Stored(dossier, Map.of(), 0)));
            pendingHistory.clear();
            pendingHistory.putAll(loaded.pending());
            persistenceGeneration++;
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
            for (Stored stored : dossiers.values()) {
                copies.add(stored.dossier().copy());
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
            Stored stored = dossiers.get(playerId);
            if (stored == null) {
                return null;
            }
            return stored.dossier().copy();
        } finally {
            persistenceFence.readLock().unlock();
        }
    }

    @Override
    public void markOnline(Player player, String source) {
        if (player == null) {
            return;
        }
        update(player.getUniqueId(), player.getName(), online(source, System.currentTimeMillis()), "playerOnline", true);
    }

    @Override
    public CompletionStage<Void> markOnlineAsync(Player player, String source) {
        if (player == null) return CompletableFuture.completedFuture(null);
        return enqueue(player.getUniqueId(), player.getName(), online(source, System.currentTimeMillis()), "playerOnline", true);
    }

    private Consumer<PlayerDossier> online(String source, long now) {
        return dossier -> {
            dossier.setOnline(true);
            dossier.setLastSeenAt(now);
            if (dossier.getFirstSeenAt() <= 0 || dossier.getFirstSeenAt() > now) {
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
        };
    }

    @Override
    public void markOffline(UUID playerId, String playerName, String source) {
        if (playerId == null) {
            return;
        }
        update(playerId, playerName, offline(source, System.currentTimeMillis()), "playerOffline", true);
    }

    @Override
    public CompletionStage<Void> markOfflineAsync(UUID playerId, String playerName, String source) {
        return enqueue(playerId, playerName, offline(source, System.currentTimeMillis()), "playerOffline", true);
    }

    private Consumer<PlayerDossier> offline(String source, long now) {
        return dossier -> {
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
        };
    }

    @Override
    public void recordEvent(UUID playerId, String playerName, String moduleId, String category, String type, Map<String, Object> data) {
        if (playerId == null) {
            return;
        }
        update(playerId, playerName, event(moduleId, category, type, data), category + ':' + type, true);
    }

    @Override
    public CompletionStage<Void> recordEventAsync(UUID playerId, String playerName, String moduleId, String category,
                                                 String type, Map<String, Object> data) {
        if (playerId == null) return CompletableFuture.completedFuture(null);
        return enqueue(playerId, playerName, event(moduleId, category, type, data), category + ':' + type, true);
    }

    private Consumer<PlayerDossier> event(String moduleId, String category, String type, Map<String, Object> data) {
        long now = System.currentTimeMillis();
        PlayerEventRecord event = new PlayerEventRecord();
        event.setEventId(UUID.randomUUID().toString());
        event.setTimestamp(now);
        event.setModuleId(moduleId);
        event.setCategory(category);
        event.setType(type);
        event.setData(data == null ? Map.of() : data);
        return dossier -> {
            dossier.setLastSeenAt(now);
            if (dossier.getFirstSeenAt() <= 0 || dossier.getFirstSeenAt() > now) {
                dossier.setFirstSeenAt(now);
            }
            dossier.getRecentEvents().add(0, event);
            while (dossier.getRecentEvents().size() > MAX_RECENT_EVENTS) {
                dossier.getRecentEvents().remove(dossier.getRecentEvents().size() - 1);
            }
        };
    }

    @Override
    public void upsertFacet(UUID playerId, String playerName, String facetId, String moduleId, Map<String, Object> data) {
        upsertFacet(playerId, playerName, facetId, moduleId, null, data);
    }

    @Override
    public CompletionStage<Void> upsertFacetAsync(UUID playerId, String playerName, String facetId, String moduleId,
                                                 Map<String, Object> data) {
        if (playerId == null || facetId == null || facetId.isBlank()) return CompletableFuture.completedFuture(null);
        PlayerFacetState facet = new PlayerFacetState();
        facet.setFacetId(facetId);
        facet.setModuleId(moduleId);
        facet.setUpdatedAt(System.currentTimeMillis());
        facet.setData(data == null ? Map.of() : data);
        PendingFacets pending;
        try {
            synchronized (workLock) {
                requirePersistenceOpen();
                if (writesClosed) throw new IllegalStateException("Player Facet Persistence Is Draining");
                pending = pendingFacets.get(playerId);
                if (pending == null) {
                    if (pendingFacets.size() >= MAX_PENDING) throw new IllegalStateException("Player Facet Queue Is Full");
                    pending = new PendingFacets(dossierDirectory, persistenceGeneration);
                    pendingFacets.put(playerId, pending);
                }
                if (!pending.facets.containsKey(facetId) && pending.facets.size() >= MAX_PENDING_FACETS) {
                    throw new IllegalStateException("Player Facet Queue Is Full");
                }
                pending.playerName = playerName;
                pending.reason = "facet:" + facetId;
                pending.facets.put(facetId, facet);
            }
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        scheduleWrites();
        return pending.result.copy();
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
    public CompletionStage<Void> removeFacetAsync(UUID playerId, String facetId) {
        if (facetId == null || facetId.isBlank()) return CompletableFuture.completedFuture(null);
        return enqueue(playerId, null, dossier -> dossier.getFacets().remove(facetId), "facetRemoved:" + facetId, false);
    }

    private CompletionStage<Void> enqueue(UUID playerId, String playerName, Consumer<PlayerDossier> mutator,
                                          String reason, boolean historical) {
        if (playerId == null) return CompletableFuture.completedFuture(null);
        PendingChange change;
        try {
            synchronized (workLock) {
                requirePersistenceOpen();
                if (writesClosed) throw new IllegalStateException("Player Persistence Is Draining");
                if (pendingChanges.size() >= MAX_PENDING) throw new IllegalStateException("Player Write Queue Is Full");
                change = new PendingChange(playerId, playerName, mutator, reason, historical, dossierDirectory,
                    persistenceGeneration, pendingFacets.remove(playerId), new CompletableFuture<>());
                pendingChanges.addLast(change);
                queuedPlayers.merge(playerId, 1, Integer::sum);
                if (historical) {
                    historyAdmissions.add(change.result());
                    change.result().whenComplete((ignored, failure) -> {
                        synchronized (workLock) {
                            historyAdmissions.remove(change.result());
                        }
                    });
                }
            }
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        scheduleWrites();
        return change.result().copy();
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
        update(playerId, playerName, mutator, reason, historical, false);
    }

    private void update(UUID playerId, String playerName, Consumer<PlayerDossier> mutator, String reason,
                        boolean historical, boolean facetsOnly) {
        update(playerId, playerName, mutator, reason, historical, facetsOnly, null);
    }

    private void update(UUID playerId, String playerName, Consumer<PlayerDossier> mutator, String reason,
                        boolean historical, boolean facetsOnly, PendingChange change) {
        PlayerDossier snapshot;
        PendingFacets[] admitted = new PendingFacets[1];
        persistenceFence.readLock().lock();
        boolean locked = true;
        try {
            if (!persistenceFence.isWriteLockedByCurrentThread() || !facetsOnly && change == null) requirePersistenceOpen();
            if (change != null) {
                synchronized (workLock) {
                    if (pendingChanges.peekFirst() != change) return;
                    pendingChanges.removeFirst();
                    queuedPlayers.computeIfPresent(playerId, (id, count) -> count == 1 ? null : count - 1);
                }
                if (change.generation() != persistenceGeneration || !change.root().equals(dossierDirectory)) {
                    throw new IllegalStateException("Player Persistence Root Changed");
                }
            }
            Stored committed = dossiers.compute(playerId, (id, current) -> {
                PendingFacets facets;
                synchronized (workLock) {
                    if (facetsOnly && queuedPlayers.containsKey(id)) return current;
                    facets = change == null ? pendingFacets.remove(id) : change.facets();
                }
                admitted[0] = facets;
                if (facetsOnly && facets == null) return current;
                if (facets != null && (facets.generation != persistenceGeneration || !facets.root.equals(dossierDirectory))) {
                    throw new IllegalStateException("Player Facet Persistence Root Changed");
                }
                PlayerDossier candidate = current == null ? createDossier(id)
                    : historical ? current.dossier().copy() : current.dossier().copyForFacets();
                if (facets != null) {
                    candidate.getFacets().putAll(facets.facets);
                    if (facets.playerName != null && !facets.playerName.isBlank()) candidate.setPlayerName(facets.playerName);
                }
                if (playerName != null && !playerName.isBlank()) {
                    candidate.setPlayerName(playerName);
                }
                mutator.accept(candidate);
                PlayerHistoryArchive.Document pending = historical ? PlayerHistoryArchive.pending(candidate, pendingHistory.get(id)) : pendingHistory.get(id);
                long revision = current == null ? 1 : Math.incrementExact(current.revision());
                Map<String, String> encoded = save(candidate, pending, historical ? null : current);
                if (pending != null) {
                    pendingHistory.put(id, pending);
                    if (historical) historyVersion.incrementAndGet();
                }
                return new Stored(candidate, encoded, revision);
            });
            snapshot = committed == null || facetsOnly && admitted[0] == null || listeners.isEmpty() ? null : committed.dossier().copy();
        } catch (RuntimeException | Error failure) {
            persistenceFence.readLock().unlock();
            locked = false;
            if (admitted[0] != null) admitted[0].result.completeExceptionally(failure);
            else if (change != null && change.facets() != null) change.facets().result.completeExceptionally(failure);
            if (change != null) change.result().completeExceptionally(failure);
            throw failure;
        } finally {
            if (locked) persistenceFence.readLock().unlock();
        }
        if (admitted[0] != null) admitted[0].result.complete(null);
        if (change != null) change.result().complete(null);
        if (historical) scheduleHistory();
        if (snapshot != null) notifyListeners(PlayerTrackingUpdate.delta(facetsOnly ? admitted[0].reason : reason, snapshot));
    }

    private void scheduleWrites() {
        synchronized (workLock) {
            if (writesClosed || pendingFacets.isEmpty() && pendingChanges.isEmpty() || !writesScheduled.compareAndSet(false, true)) return;
        }
        try {
            persistenceExecutor.execute(() -> writePending(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        } catch (RuntimeException failure) {
            writesScheduled.set(false);
            failWrites(failure);
        }
    }

    private void writePending(long deadline) {
        if (!persistenceFence.readLock().tryLock()) {
            try {
                if (persistenceScheduler == null || System.nanoTime() >= deadline) throw new IllegalStateException("Player Persistence Is Busy");
                persistenceScheduler.schedule(() -> writePending(deadline), 10, TimeUnit.MILLISECONDS);
            } catch (RuntimeException failure) {
                writesScheduled.set(false);
                failWrites(failure);
            }
            return;
        }
        persistenceFence.readLock().unlock();
        try {
            if (persistenceState != PersistenceState.OPEN) return;
            for (int count = 0; count < 64; count++) {
                PendingChange change = nextChange();
                if (change != null && (count % 8 != 7 || nextFacetPlayer() == null)) {
                    try {
                        update(change.playerId(), change.playerName(), change.mutator(), change.reason(), change.historical(), false, change);
                    } catch (RuntimeException failure) {
                        Log.warn("Player Save Failed For " + change.playerId() + ": " + failure.getMessage());
                    }
                    continue;
                }
                UUID playerId = nextFacetPlayer();
                if (playerId == null) return;
                try {
                    update(playerId, null, dossier -> {}, "facets", false, true);
                } catch (RuntimeException failure) {
                    Log.warn("Player Facet Save Failed For " + playerId + ": " + failure.getMessage());
                }
            }
        } finally {
            writesScheduled.set(false);
            scheduleWrites();
        }
    }

    private UUID nextFacetPlayer() {
        synchronized (workLock) {
            return pendingFacets.keySet().stream().filter(id -> !queuedPlayers.containsKey(id)).findFirst().orElse(null);
        }
    }

    private void flushPending() {
        PendingChange change;
        while ((change = nextChange()) != null) {
            update(change.playerId(), change.playerName(), change.mutator(), change.reason(), change.historical(), false, change);
        }
        UUID playerId;
        while ((playerId = nextFacetPlayer()) != null) update(playerId, null, dossier -> {}, "facets", false, true);
    }

    private PendingChange nextChange() {
        synchronized (workLock) {
            return pendingChanges.peekFirst();
        }
    }

    private void closeWrites() {
        synchronized (workLock) {
            writesClosed = true;
        }
    }

    private void openWrites() {
        synchronized (workLock) {
            writesClosed = persistenceState != PersistenceState.OPEN;
        }
        scheduleWrites();
    }

    private void failWrites(Throwable failure) {
        List<PendingFacets> failed;
        List<PendingChange> changes;
        synchronized (workLock) {
            failed = List.copyOf(pendingFacets.values());
            pendingFacets.clear();
            changes = List.copyOf(pendingChanges);
            pendingChanges.clear();
            queuedPlayers.clear();
        }
        failed.forEach(pending -> pending.result.completeExceptionally(failure));
        changes.forEach(change -> {
            if (change.facets() != null) change.facets().result.completeExceptionally(failure);
            change.result().completeExceptionally(failure);
        });
    }

    private record PendingChange(UUID playerId, String playerName, Consumer<PlayerDossier> mutator, String reason,
                                  boolean historical, Path root, long generation, PendingFacets facets, CompletableFuture<Void> result) {
    }

    private static final class PendingFacets {
        private final Path root;
        private final long generation;
        private final Map<String, PlayerFacetState> facets = new LinkedHashMap<>();
        private final CompletableFuture<Void> result = new CompletableFuture<>();
        private String playerName;
        private String reason;

        private PendingFacets(Path root, long generation) {
            this.root = root;
            this.generation = generation;
        }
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
            boolean changed = normalizeLoadedDossier(dossier);
            if (dossier.isOnline()) {
                dossier.setOnline(false);
                changed = true;
            }
            changed |= closeStaleSession(dossier);
            UUID playerId = UUID.fromString(dossier.getPlayerId());
            pending = PlayerHistoryArchive.pending(dossier, pending);
            Map<String, String> fields = changed ? save(dossier, pending, null) : Map.of();
            pendingHistory.put(playerId, pending);
            dossiers.put(playerId, new Stored(dossier, fields, 0));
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

    private Map<String, String> save(PlayerDossier dossier, PlayerHistoryArchive.Document pending, Stored previous) {
        try {
            Path path = StorageSafety.jsonFile(dossierDirectory, dossier.getPlayerId());
            Map<String, String> fields;
            if (previous == null || previous.fields().isEmpty()) {
                fields = encode(dossier, pending);
            } else {
                Map<String, String> changed = new LinkedHashMap<>(previous.fields());
                changed.put("playerName", gson.toJson(dossier.getPlayerName()));
                changed.put("facets", gson.toJson(dossier.getFacets()).replace("\n", "\n  "));
                if (pending == null) changed.remove("_historyPending");
                else if (!changed.containsKey("_historyPending")) changed.put("_historyPending", gson.toJson(pending).replace("\n", "\n  "));
                fields = Collections.unmodifiableMap(changed);
            }
            StringBuilder json = new StringBuilder("{\n");
            boolean first = true;
            for (Map.Entry<String, String> field : fields.entrySet()) {
                if (!first) json.append(",\n");
                json.append("  ").append(gson.toJson(field.getKey())).append(": ")
                    .append(field.getValue());
                first = false;
            }
            json.append("\n}");
            StorageSafety.writeUtf8AtomicStrict(path, json.toString());
            return fields;
        } catch (IOException | IllegalArgumentException exception) {
            throw new IllegalStateException("Failed to save player history: " + dossier.getPlayerId(), exception);
        }
    }

    private Map<String, String> encode(PlayerDossier dossier, PlayerHistoryArchive.Document pending) {
        JsonObject encoded = gson.toJsonTree(dossier).getAsJsonObject();
        if (pending != null) encoded.add("_historyPending", gson.toJsonTree(pending));
        Map<String, String> fields = new LinkedHashMap<>();
        encoded.entrySet().forEach(field -> fields.put(field.getKey(), gson.toJson(field.getValue()).replace("\n", "\n  ")));
        return Collections.unmodifiableMap(fields);
    }

    private record Stored(PlayerDossier dossier, Map<String, String> fields, long revision) {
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
            persistenceExecutor.execute(this::writeHistory);
        } catch (RuntimeException failure) {
            historyScheduled.set(false);
            Log.warn("Player history archive is pending: " + failure.getMessage());
        }
    }

    @Override
    public CompletionStage<Void> historyReady() {
        CompletableFuture<?>[] admitted;
        synchronized (workLock) {
            admitted = historyAdmissions.toArray(CompletableFuture[]::new);
        }
        if (admitted.length == 0) return historyReadyCommitted();
        return CompletableFuture.allOf(admitted).thenCompose(ignored -> historyReadyCommitted());
    }

    private CompletionStage<Void> historyReadyCommitted() {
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
        try { persistenceExecutor.execute(() -> writeHistoryBarrier(barrier)); }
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
                if (persistenceScheduler != null && System.nanoTime() < barrier.deadline) {
                    persistenceScheduler.schedule(() -> writeHistoryBarrier(barrier), 10, TimeUnit.MILLISECONDS);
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
