package restudio.resync.modules;

import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Orientable;
import org.bukkit.block.data.Snowable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.event.world.ChunkPopulateEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.scheduler.BukkitTask;
import restudio.resync.cache.LRUCache;
import restudio.resync.core.Session;
import restudio.resync.protocol.Codec;
import restudio.resync.protocol.messages.DataMessage;
import restudio.resync.protocol.messages.ErrorMessage;
import restudio.resync.protocol.messages.SubscribeRequest;
import restudio.resync.protocol.messages.UnsubscribeRequest;
import restudio.resync.queue.Priority;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

public class ChunkModule implements Module, Listener {
    private static final String CHANNEL_ID = "chunks";
    private static final ModuleMetadata METADATA = ModuleMetadata.of("chunksLegacyHandler", "ChunksLegacyHandler", CHANNEL_ID);
    private static final int CHUNK_CHANNEL = 1000;
    private static final int REQUEST_BATCH_MAGIC = 0x52435131;
    private static final int RESPONSE_BATCH_MAGIC = 0x52435031;
    private static final int REQUEST_WORLD_BATCH_MAGIC = 0x52435132;
    private static final int REQUEST_LANDSCAPE_MAGIC = 0x52435133;
    private static final int REQUEST_LAYERS_MAGIC = 0x52435134;
    private static final int REQUEST_LIGHT_MAGIC = 0x52435135;
    private static final int LANDSCAPE_VIEW_MAGIC = 0x52435634;
    private static final int LANDSCAPE_DIRTY_MAGIC = 0x52434434;
    private static final int RESPONSE_WORLD_BATCH_MAGIC = 0x52435032;
    private static final int VIEW_MAGIC = 0x52435632;
    private static final int COLUMN_MAGIC = 0x52434432;
    private static final int MAX_COLUMNS_PER_TICK = 256;
    private static final int MAX_DIRTY_COLUMNS = 65536;
    private static final int MAX_WORLD_NAME_LENGTH = 256;
    private static final int MAX_REQUESTS_PER_MESSAGE = 1024;
    private static final int MAX_LOADS_PER_TICK = 4;
    private static final int MAX_PREVIEW_LOADS = 12;
    private static final long PREVIEW_BUDGET = 2_500_000L;
    private static final int MAX_ACTIVE_LOADS = 16;
    private static final int MAX_PENDING_LOADS = 2048;
    private static final int MAX_TICKETS_PER_SESSION = 512;
    private static final int MAX_REQUESTS_PER_TICK = 96;
    private static final int MAX_BATCHED_CHUNKS = 96;
    private static final int MAX_BATCHED_BYTES = 131072;

    private volatile boolean stopped;
    private final AtomicLong generation = new AtomicLong();
    private final Codec codec;
    private final LRUCache<ChunkKey, CachedChunk> chunkCache;
    private final LRUCache<ColumnKey, Surface> surfaceCache;
    private volatile Consumer<Block> previewChanges;
    private final Map<Session, Map<Long, LandscapeView>> landscapes = new HashMap<>();
    private final Set<ChunkKey> dirtyLandscapes = new LinkedHashSet<>();
    private final Map<Session, Map<Long, View>> views = new HashMap<>();
    private final ArrayDeque<View> baselineViews = new ArrayDeque<>();
    private final Map<ColumnKey, Surface> dirtyColumns = new LinkedHashMap<>();
    private long surfaceRevision;
    private final ConcurrentHashMap<String, Session> subscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Session, SessionBatch> batches = new ConcurrentHashMap<>();
    private final Object loadLock = new Object();
    private final Map<LoadKey, ChunkRequest> pendingLoads = new HashMap<>();
    private final Map<Session, Integer> pendingCounts = new HashMap<>();
    private final Set<ChunkRequest> activeLoads = new LinkedHashSet<>();
    private final EnumMap<Priority, LinkedHashSet<LoadKey>> loadQueues = new EnumMap<>(Priority.class);
    private final ConcurrentLinkedQueue<ChunkResult> completedLoads = new ConcurrentLinkedQueue<>();
    private BukkitTask loadTask;

    public ChunkModule(Codec codec, int maxCacheSize, long cacheTtlMinutes) {
        this.codec = codec;
        this.chunkCache = new LRUCache<>(maxCacheSize, cacheTtlMinutes * 60 * 1000);
        this.surfaceCache = new LRUCache<>(262144, cacheTtlMinutes * 60 * 1000);
        for (Priority priority : Priority.values()) {
            this.loadQueues.put(priority, new LinkedHashSet<>());
        }
    }

    @Override
    public ModuleMetadata getMetadata() {
        return METADATA;
    }

    @Override
    public String getChannelId() {
        return CHANNEL_ID;
    }

    @Override
    public void start(ModuleContext context) {
        synchronized (loadLock) {
            long current = generation.incrementAndGet();
            stopped = false;
            loadTask = Bukkit.getScheduler().runTaskTimer(context.getPlugin(), () -> tickChunkLoads(current), 1L, 1L);
            Bukkit.getPluginManager().registerEvents(this, context.getPlugin());
        }
    }

    @Override
    public void stop(ModuleContext context) {
        synchronized (loadLock) {
            stopped = true;
            generation.incrementAndGet();
            if (loadTask != null) {
                loadTask.cancel();
                loadTask = null;
            }
            subscribers.clear();
            pendingLoads.clear();
            pendingCounts.clear();
            batches.clear();
            activeLoads.clear();
            completedLoads.clear();
            loadQueues.values().forEach(Set::clear);
            chunkCache.clear();
            surfaceCache.clear();
            views.clear();
            landscapes.clear();
            dirtyLandscapes.clear();
            previewChanges = null;
            baselineViews.clear();
            dirtyColumns.clear();
            HandlerList.unregisterAll(this);
        }
    }

    @Override
    public void onSubscribe(Session session, SubscribeRequest req) {
        synchronized (loadLock) {
            if (!stopped) {
                subscribers.put(session.getSessionId(), session);
            }
        }
    }

    @Override
    public void onUnsubscribe(Session session, UnsubscribeRequest req) {
        cleanup(session);
    }

    @Override
    public void onData(Session session, DataMessage req) {
        if (!isSubscribed(session)) {
            return;
        }
        byte[] payload = req.getPayload();
        if (payload == null || payload.length < 4) {
            return;
        }

        ByteBuffer buffer = ByteBuffer.wrap(payload);
        int marker = buffer.getInt();
        if (marker == VIEW_MAGIC) {
            updateView(session, buffer);
            return;
        }
        if (marker == LANDSCAPE_VIEW_MAGIC) {
            landscapeView(session, buffer);
            return;
        }
        Projection projection = switch (marker) {
            case REQUEST_BATCH_MAGIC, REQUEST_WORLD_BATCH_MAGIC -> Projection.MAP;
            case REQUEST_LANDSCAPE_MAGIC -> Projection.LANDSCAPE;
            case REQUEST_LAYERS_MAGIC -> Projection.LAYERS;
            case REQUEST_LIGHT_MAGIC -> Projection.LIGHT;
            default -> null;
        };
        if (projection != null) {
            handleBatchRequest(session, buffer, marker != REQUEST_BATCH_MAGIC, projection);
            return;
        }

        buffer.position(0);
        handleLegacyRequest(session, buffer);
    }

    private record LandscapeView(long ticket, Set<ChunkKey> visible) {}

    private void landscapeView(Session session, ByteBuffer buffer) {
        if (buffer.remaining() < 12) return;
        long ticket = buffer.getLong();
        int length = buffer.getInt();
        if (length <= 0 || length > MAX_WORLD_NAME_LENGTH || buffer.remaining() < length + 2) return;
        String world = readSizedString(buffer, length);
        int size = Short.toUnsignedInt(buffer.getShort());
        if (size > 1024 || buffer.remaining() != (size == 0 ? 0 : 8 + size * 2)) return;
        Set<ChunkKey> visible = new LinkedHashSet<>();
        if (size > 0) {
            int x = buffer.getInt(), z = buffer.getInt();
            for (int i = 0; i < size; i++) {
                int cx = x + buffer.get(), cz = z + buffer.get();
                if (cx < -1875000 || cx >= 1875000 || cz < -1875000 || cz >= 1875000) return;
                visible.add(new ChunkKey(world, cx, cz));
            }
        }
        synchronized (loadLock) {
            if (!isSubscribed(session)) return;
            Map<Long, LandscapeView> watches = landscapes.computeIfAbsent(session, ignored -> new HashMap<>());
            if (size == 0) {
                watches.remove(ticket);
                if (watches.isEmpty()) landscapes.remove(session);
            } else if (watches.containsKey(ticket) || watches.size() < 8) {
                watches.put(ticket, new LandscapeView(ticket, visible));
            }
        }
    }

    private void invalidateLandscape(ChunkKey key) {
        synchronized (loadLock) {
            chunkCache.remove(key);
            if (!landscapes.isEmpty() && dirtyLandscapes.size() < MAX_DIRTY_COLUMNS) dirtyLandscapes.add(key);
        }
    }

    private void invalidateBorder(ChunkKey key, boolean west, boolean east, boolean north, boolean south) {
        invalidateLandscape(key);
        if (west) invalidateLandscape(new ChunkKey(key.world(), key.x() - 1, key.z()));
        if (east) invalidateLandscape(new ChunkKey(key.world(), key.x() + 1, key.z()));
        if (north) invalidateLandscape(new ChunkKey(key.world(), key.x(), key.z() - 1));
        if (south) invalidateLandscape(new ChunkKey(key.world(), key.x(), key.z() + 1));
    }

    private void flushLandscapes(long current) {
        Map<Session, List<LandscapeView>> targets = new HashMap<>();
        Set<ChunkKey> changes;
        synchronized (loadLock) {
            if (dirtyLandscapes.isEmpty()) return;
            changes = Set.copyOf(dirtyLandscapes);
            dirtyLandscapes.clear();
            landscapes.forEach((session, watches) -> targets.put(session, List.copyOf(watches.values())));
        }
        for (var entry : targets.entrySet()) {
            Session session = entry.getKey();
            for (LandscapeView view : entry.getValue()) {
                if (stopped || current != generation.get()) return;
                if (!isSubscribed(session)) break;
                Set<ChunkKey> smaller = view.visible.size() < changes.size() ? view.visible : changes;
                ByteBuffer buffer = null;
                int count = 0;
                for (ChunkKey key : smaller) {
                    if (!view.visible.contains(key) || !changes.contains(key)) continue;
                    if (buffer == null) {
                        buffer = ByteBuffer.allocate(14 + smaller.size() * 8);
                        buffer.putInt(LANDSCAPE_DIRTY_MAGIC).putLong(view.ticket()).putShort((short) 0);
                    }
                    buffer.putInt(key.x()).putInt(key.z());
                    count++;
                }
                if (buffer == null) continue;
                buffer.putShort(12, (short) count);
                DataMessage message = new DataMessage();
                message.setPayload(Arrays.copyOf(buffer.array(), buffer.position()));
                message.setChannel(CHUNK_CHANNEL);
                byte[] frame = codec.encodeFrame(message, CHUNK_CHANNEL, true, true);
                session.getConnection().getFrameSender().send(frame);
                session.getConnection().addBytesSent(frame.length);
            }
        }
    }

    private void updateView(Session session, ByteBuffer buffer) {
        if (buffer.remaining() < Long.BYTES + Integer.BYTES) return;
        long ticket = buffer.getLong();
        int length = buffer.getInt();
        if (length <= 0 || length > MAX_WORLD_NAME_LENGTH || buffer.remaining() != length + Integer.BYTES * 4) return;
        String world = readSizedString(buffer, length);
        int minX = buffer.getInt();
        int minZ = buffer.getInt();
        int maxX = buffer.getInt();
        int maxZ = buffer.getInt();
        synchronized (loadLock) {
            if (!isSubscribed(session)) return;
            Map<Long, View> watches = views.computeIfAbsent(session, ignored -> new HashMap<>());
            if (maxX < minX || maxZ < minZ) {
                View previous = watches.remove(ticket);
                if (previous != null) baselineViews.remove(previous);
                if (watches.isEmpty()) views.remove(session);
                return;
            }
            if (minX < -1875000 || minZ < -1875000 || maxX >= 1875000 || maxZ >= 1875000
                    || (long) maxX - minX >= 42 || (long) maxZ - minZ >= 42 || !watches.containsKey(ticket) && watches.size() >= 8) return;
            View previous = watches.get(ticket);
            if (previous != null) baselineViews.remove(previous);
            View next = new View(session, ticket, world, minX, minZ, maxX, maxZ, previous);
            watches.put(ticket, next);
            if (!next.baseline.isEmpty()) baselineViews.addLast(next);
        }
    }

    private void handleBatchRequest(Session session, ByteBuffer buffer, boolean scoped, Projection projection) {
        if (buffer.remaining() < 8) {
            return;
        }

        int worldLength = buffer.getInt();
        if (worldLength <= 0 || worldLength > MAX_WORLD_NAME_LENGTH || buffer.remaining() < worldLength + 4) {
            return;
        }

        String world = readSizedString(buffer, worldLength);
        int requestCount = buffer.getInt();
        int entryBytes = Integer.BYTES * 3 + (scoped ? Long.BYTES : 0);
        if (requestCount <= 0 || requestCount > MAX_REQUESTS_PER_MESSAGE || buffer.remaining() != requestCount * entryBytes) {
            return;
        }

        for (int i = 0; i < requestCount; i++) {
            int chunkX = buffer.getInt();
            int chunkZ = buffer.getInt();
            Priority priority = Priority.fromValue(buffer.getInt());
            long ticket = scoped ? buffer.getLong() : 0L;
            handleChunkRequest(session, world, chunkX, chunkZ, priority, new RequestTicket(scoped, ticket, projection));
        }
    }

    private void handleLegacyRequest(Session session, ByteBuffer buffer) {
        if (buffer.remaining() < 4) {
            return;
        }

        int worldLength = buffer.getInt();
        if (worldLength <= 0 || worldLength > MAX_WORLD_NAME_LENGTH || buffer.remaining() < worldLength + 12) {
            return;
        }

        String world = readSizedString(buffer, worldLength);
        int chunkX = buffer.getInt();
        int chunkZ = buffer.getInt();
        Priority priority = Priority.fromValue(buffer.getInt());
        handleChunkRequest(session, world, chunkX, chunkZ, priority, new RequestTicket(false, 0L, Projection.MAP));
    }

    private void handleChunkRequest(Session session, String world, int chunkX, int chunkZ, Priority priority, RequestTicket ticket) {
        synchronized (loadLock) {
            if (!isSubscribed(session)) {
                return;
            }
            LoadKey key = new LoadKey(new ChunkKey(world, chunkX, chunkZ), ticket.projection());
            ChunkRequest request = pendingLoads.get(key);
            Set<RequestTicket> tickets = request == null ? null : request.sessions.get(session);
            boolean existing = tickets != null && tickets.contains(ticket);
            if (!existing && pendingCounts.getOrDefault(session, 0) >= MAX_TICKETS_PER_SESSION) {
                return;
            }
            if (request == null) {
                if (pendingLoads.size() >= MAX_PENDING_LOADS) {
                    return;
                }
                request = new ChunkRequest(key, priority, generation.get());
                pendingLoads.put(key, request);
                loadQueues.get(priority).add(key);
            } else if (priority.getValue() < request.priority.getValue() && !activeLoads.contains(request)) {
                loadQueues.get(request.priority).remove(key);
                request.priority = priority;
                loadQueues.get(priority).add(key);
            }
            if (!existing) {
                request.sessions.computeIfAbsent(session, ignored -> new LinkedHashSet<>()).add(ticket);
                pendingCounts.merge(session, 1, Integer::sum);
            }
        }
    }

    private void tickChunkLoads(long current) {
        if (stopped || current != generation.get()) {
            return;
        }
        flushColumns(current);
        flushLandscapes(current);
        flushBaselines(current);
        long deadline = System.nanoTime() + PREVIEW_BUDGET;
        int dispatched = 0;
        for (int i = 0; i < MAX_REQUESTS_PER_TICK; i++) {
            ChunkRequest request;
            synchronized (loadLock) {
                if (stopped || current != generation.get()) return;
                if (activeLoads.size() >= MAX_ACTIVE_LOADS || dispatched >= MAX_PREVIEW_LOADS) break;
                boolean extra = dispatched >= MAX_LOADS_PER_TICK;
                if (extra && (!completedLoads.isEmpty() || System.nanoTime() >= deadline)) break;
                request = pollNextRequest(extra);
                if (request == null) break;
                request.sessions.keySet().removeIf(session -> !isSubscribed(session));
                if (request.sessions.isEmpty()) {
                    pendingLoads.remove(request.load, request);
                    continue;
                }
                activeLoads.add(request);
            }
            if (request.key.x() < -1875000 || request.key.x() >= 1875000 || request.key.z() < -1875000 || request.key.z() >= 1875000) {
                completeEmpty(request);
                continue;
            }
            World world = Bukkit.getWorld(request.key.world());
            if (world == null) {
                completeRequest(request, null, "World not found: " + request.key.world());
                continue;
            }
            boolean loaded = world.isChunkLoaded(request.key.x(), request.key.z());
            if (!loaded && request.load.projection() != Projection.MAP) {
                completeEmpty(request);
                continue;
            }
            CachedChunk cached;
            synchronized (loadLock) {
                cached = chunkCache.get(request.key);
            }
            ChunkData resident = cached == null ? null : cached.find(world, request.load.projection());
            if (resident != null) {
                completeRequest(request, resident, null);
                continue;
            }
            try {
                if (loaded && request.load.projection() != Projection.MAP && completedLoads.isEmpty()) {
                    finishChunkLoad(new ChunkResult(request, world, true, null));
                } else if (loaded) {
                    queueResult(request, world, true, null);
                } else {
                    world.getChunkAtAsync(request.key.x(), request.key.z(), false)
                        .whenComplete((chunk, error) -> queueResult(request, world, chunk != null, error));
                }
                dispatched++;
            } catch (RuntimeException e) {
                completeRequest(request, null, "Failed to load chunk: " + e.getMessage());
            }
        }
        for (int i = 0; i < MAX_LOADS_PER_TICK; i++) {
            ChunkResult result = completedLoads.poll();
            if (result == null) {
                break;
            }
            finishChunkLoad(result);
        }
    }

    private void queueResult(ChunkRequest request, World world, boolean available, Throwable error) {
        synchronized (loadLock) {
            if (!stopped && request.generation == generation.get() && activeLoads.contains(request)) {
                completedLoads.offer(new ChunkResult(request, world, available, error));
            }
        }
    }

    private ChunkRequest pollNextRequest(boolean previewOnly) {
        for (Priority priority : Priority.values()) {
            Set<LoadKey> queue = loadQueues.get(priority);
            if (!queue.isEmpty()) {
                LoadKey key = queue.iterator().next();
                if (previewOnly && key.projection() == Projection.MAP) return null;
                queue.remove(key);
                return pendingLoads.get(key);
            }
        }
        return null;
    }

    private void completeEmpty(ChunkRequest request) {
        byte[] empty = ByteBuffer.allocate(10).putInt(request.key.x()).putInt(request.key.z()).putShort((short) 0).array();
        completeRequest(request, new ChunkData(request.key.world().getBytes(StandardCharsets.UTF_8), empty, true, empty.length, empty.length), null);
    }

    private void finishChunkLoad(ChunkResult result) {
        ChunkRequest request = result.request();
        synchronized (loadLock) {
            if (stopped || request.generation != generation.get() || !activeLoads.contains(request)) {
                return;
            }
        }
        if (result.error() != null) {
            completeRequest(request, null, "Failed to load chunk: " + result.error().getMessage());
            return;
        }
        if (Bukkit.getWorld(request.key.world()) != result.world()) {
            completeRequest(request, null, null);
            return;
        }
        CachedChunk cached;
        synchronized (loadLock) {
            cached = chunkCache.get(request.key);
            if (request.sessions.keySet().stream().noneMatch(this::isSubscribed)) {
                completeRequest(request, null, null);
                return;
            }
        }
        if (request.load.projection() != Projection.MAP && !result.world().isChunkLoaded(request.key.x(), request.key.z())) {
            completeEmpty(request);
            return;
        }
        try {
            ChunkData data = captureLoaded(result.world(), request.key, request.load.projection(), cached, result.available(), request.generation);
            if (data == null) completeEmpty(request);
            else completeRequest(request, data, null);
        } catch (RuntimeException e) {
            completeRequest(request, null, "Failed to encode chunk: " + e.getMessage());
        }
    }

    byte[] recordingChunk(World world, int x, int z) {
        if (!world.isChunkLoaded(x, z)) return null;
        ChunkKey key = new ChunkKey(world.getName(), x, z);
        CachedChunk cached;
        synchronized (loadLock) {
            if (stopped) return null;
            cached = chunkCache.get(key);
        }
        ChunkData data = captureLoaded(world, key, Projection.LIGHT, cached, true, generation.get());
        return data == null ? null : data.data;
    }

    private ChunkData captureLoaded(World world, ChunkKey key, Projection projection, CachedChunk cached, boolean available, long expected) {
        ChunkData resident = cached == null ? null : cached.find(world, projection);
        if (resident != null) return resident;
        if (!available || !world.isChunkLoaded(key.x(), key.z())) return null;
        ChunkData data = encodeChunk(world, key, projection);
        synchronized (loadLock) {
            if (stopped || generation.get() != expected) return null;
            if (cached == null || cached.world().get() != world) cached = new CachedChunk(new WeakReference<>(world), null, null, false);
            chunkCache.put(key, cached.with(projection, data));
            if (data.edges != null) refreshEdges(world, key, data.edges);
        }
        return data;
    }

    private void completeRequest(ChunkRequest request, ChunkData data, String error) {
        Map<Session, List<RequestTicket>> sessions = new HashMap<>();
        synchronized (loadLock) {
            if (stopped || request.generation != generation.get() || !activeLoads.remove(request)) {
                return;
            }
            pendingLoads.remove(request.load, request);
            for (Map.Entry<Session, Set<RequestTicket>> entry : request.sessions.entrySet()) {
                sessions.put(entry.getKey(), List.copyOf(entry.getValue()));
                int completed = entry.getValue().size();
                pendingCounts.computeIfPresent(entry.getKey(), (ignored, count) -> count > completed ? count - completed : null);
            }
        }
        for (Map.Entry<Session, List<RequestTicket>> entry : sessions.entrySet()) {
            for (RequestTicket ticket : entry.getValue()) {
                if (request.generation != generation.get()) {
                    return;
                }
                if (data != null && data.empty() && !ticket.scoped()) {
                    sendError(entry.getKey(), "Chunk has not been generated");
                } else if (data != null) {
                    sendChunkData(entry.getKey(), data, ticket, request.generation);
                } else if (error != null) {
                    sendError(entry.getKey(), error);
                }
            }
        }
    }

    private boolean isSubscribed(Session session) {
        return !stopped && subscribers.get(session.getSessionId()) == session && session.getConnection().isOpen();
    }

    private static final class Palette {
        final Map<Material, BlockEntry> blocks = new HashMap<>();
        final List<String> names = new ArrayList<>();
        final Map<BlockData, Integer> variants = new HashMap<>();
        final List<Material> materials = new ArrayList<>();
        final List<Integer> emission = new ArrayList<>();

        BlockEntry block(Material material) {
            BlockEntry entry = blocks.get(material);
            if (entry == null) {
                entry = new BlockEntry((short) names.size(), material.getKey().toString(), Tag.LEAVES.isTagged(material));
                names.add(entry.name());
                materials.add(material);
                emission.add(-1);
                blocks.put(material, entry);
            }
            return entry;
        }

        int state(BlockData state) {
            return variants.computeIfAbsent(state, data -> {
                names.add(data.getAsString(true));
                materials.add(data.getMaterial());
                emission.add(data.getLightEmission());
                return names.size() - 1;
            });
        }

        int emission(int id) {
            int light = emission.get(id);
            if (light >= 0) return light;
            light = materials.get(id).createBlockData().getLightEmission();
            emission.set(id, light);
            return light;
        }
    }

    private short[][] edges(World world, ChunkKey key) {
        short[][] edges = new short[4][];
        synchronized (loadLock) {
            for (int side = 0; side < 4; side++) {
                CachedChunk next = chunkCache.get(key.neighbor(side));
                if (next != null && next.world.get() == world && next.landscape != null) edges[side] = next.landscape.edges;
            }
        }
        return edges;
    }

    private void refreshEdges(World world, ChunkKey key, short[] edges) {
        for (int side = 0; side < 4; side++) {
            ChunkKey neighbor = key.neighbor(side);
            CachedChunk next = chunkCache.get(neighbor);
            if (next == null || next.world.get() != world || next.stale || next.landscape == null || next.landscape.edges == null) continue;
            for (int i = 0; i < 16; i++) {
                if (edges[side * 16 + i] + 1 >= next.landscape.edges[64 + (side ^ 1) * 16 + i]) continue;
                chunkCache.put(neighbor, new CachedChunk(next.world, next.map, next.landscape, true));
                if (!landscapes.isEmpty() && dirtyLandscapes.size() < MAX_DIRTY_COLUMNS) dirtyLandscapes.add(neighbor);
                break;
            }
        }
    }

    private ChunkData encodeChunk(World world, ChunkKey key, Projection projection) {
        short[] heights = new short[256];
        short[] paletteIndices = new short[256];
        Palette palette = new Palette();
        ByteBuffer floors = null;
        int worldX = key.x() << 4;
        int worldZ = key.z() << 4;
        int minY = world.getMinHeight();
        Material[] tops = new Material[256];
        for (int i = 0; i < heights.length; i++) {
            int x = worldX + (i & 15), z = worldZ + (i >> 4);
            int height = projection == Projection.MAP ? world.getHighestBlockYAt(x, z) : world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE);
            heights[i] = (short) Math.max(minY, height);
            tops[i] = world.getType(x, heights[i], z);
            BlockEntry top = palette.block(tops[i]);
            paletteIndices[i] = top.index();
            if (projection == Projection.MAP) surfaceCache.put(new ColumnKey(key.world(), x, z), new Surface(top.name(), heights[i]));
        }
        LandscapeLayers layers = projection == Projection.LAYERS || projection == Projection.LIGHT
                ? new LandscapeLayers(world, palette, worldX, worldZ, heights, tops, projection == Projection.LIGHT, edges(world, key)) : null;
        for (int i = 0; projection != Projection.MAP && i < heights.length; i++) {
            int x = worldX + (i & 15), z = worldZ + (i >> 4);
            int floorY;
            if (layers != null) {
                floorY = layers.capture(i, x, z, heights[i], tops[i]);
            } else if (palette.block(tops[i]).leaves()) {
                floorY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            } else continue;
            if (floorY >= heights[i] || floorY < minY) continue;
            int floor = layers == null ? palette.block(world.getType(x, floorY, z)).index() : layers.floor;
            if (floors == null) floors = ByteBuffer.allocate(256 * 5);
            floors.put((byte) i).putShort((short) floorY).putShort((short) floor);
        }

        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(2048);
            DataOutputStream output = new DataOutputStream(bytes);
            output.writeInt(key.x());
            output.writeInt(key.z());
            output.writeShort(palette.names.size());
            for (String name : palette.names) writeName(output, name);
            for (int i = 0; i < 256; i++) {
                output.writeShort(heights[i]);
                output.writeShort(paletteIndices[i]);
            }
            byte[] worldName = key.world().getBytes(StandardCharsets.UTF_8);
            if (projection == Projection.MAP) return new ChunkData(worldName, bytes.toByteArray(), false, bytes.size(), bytes.size());
            Map<Biome, Integer> biomes = new LinkedHashMap<>();
            byte[] biomeIndices = new byte[16];
            for (int z = 2; z < 16; z += 4) {
                for (int x = 2; x < 16; x += 4) {
                    Biome biome = world.getBiome(worldX + x, heights[z * 16 + x], worldZ + z);
                    biomeIndices[(z >> 2) * 4 + (x >> 2)] = biomes.computeIfAbsent(biome, ignored -> biomes.size()).byteValue();
                }
            }
            output.writeShort(floors == null ? 0 : floors.position() / 5);
            if (floors != null) output.write(floors.array(), 0, floors.position());
            output.writeByte(biomes.size());
            for (Biome biome : biomes.keySet()) writeName(output, biome.getKey().toString());
            output.write(biomeIndices);
            int landscapeLength = bytes.size();
            if (layers != null) {
                layers.writeBiomes(output, worldX, worldZ, biomes);
                layers.write(output);
            }
            int layersLength = bytes.size();
            if (projection == Projection.LIGHT) layers.writeLight(output);
            return new ChunkData(worldName, bytes.toByteArray(), false, landscapeLength, layersLength, layers == null ? null : layers.edges());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode chunk", e);
        }
    }

    static int sampleLight(World world, int x, int y, int z, int emission, boolean liquid) {
        Block cell = world.getBlockAt(x, y, z);
        int sky = cell.getLightFromSky(), light = Math.max(emission, cell.getLightFromBlocks());
        if (liquid && y + 1 < world.getMaxHeight()) {
            Block above = world.getBlockAt(x, y + 1, z);
            if (sky < 15) sky = Math.max(sky, above.getLightFromSky());
            if (light < 15) light = Math.max(light, above.getLightFromBlocks());
        }
        return sky << 4 | light;
    }

    private static final class LandscapeLayers {
        private static final int WIDTH = 18;
        private final World world;
        private final Palette palette;
        private final Material[][] blocks = new Material[256][];
        private final Material[] beds = new Material[256];
        private final Map<Material, Boolean> trees = new HashMap<>();
        private final Map<Material, Boolean> properties = new HashMap<>();
        private final Map<Material, Boolean> occluding = new HashMap<>();
        private final int min;
        private final int max;
        private final int daylight;
        private final int[] ground = new int[WIDTH * WIDTH];
        private final int[] wet = new int[WIDTH * WIDTH];
        private final int[] surface = new int[WIDTH * WIDTH];
        private final int[] bottoms = new int[256];
        private final short[] heights;
        private final int[] biomeY = new int[256];
        private final int[] types;
        private final ByteArrayOutputStream data = new ByteArrayOutputStream();
        private final ByteArrayOutputStream replacements, lights;
        private int replaced, lastLight, consecutive;
        private int columns;
        private int floor;

        LandscapeLayers(World world, Palette palette, int x, int z, short[] heights, Material[] tops, boolean lighting, short[][] neighbors) {
            this.world = world;
            this.palette = palette;
            this.heights = heights;
            min = world.getMinHeight();
            max = world.getMaxHeight();
            daylight = world.hasSkyLight() ? 240 : 0;
            types = new int[max - min];
            replacements = lighting ? new ByteArrayOutputStream() : null;
            lights = lighting ? new ByteArrayOutputStream() : null;
            Arrays.fill(ground, Integer.MAX_VALUE);
            Arrays.fill(wet, Integer.MAX_VALUE);
            Arrays.fill(surface, Integer.MAX_VALUE);
            for (int i = 0; i < 256; i++) {
                int dx = i & 15, dz = i >> 4;
                biomeY[i] = heights[i];
                scan(i, offset(dx, dz), x + dx, z + dz, heights[i], tops[i]);
                bottoms[i] = ground[offset(dx, dz)];
            }
            if (world.isChunkLoaded((x >> 4) - 1, z >> 4)) border(x, z, -1, 0, 0, 1, neighbors[0], 16);
            if (world.isChunkLoaded((x >> 4) + 1, z >> 4)) border(x, z, 16, 0, 0, 1, neighbors[1], 0);
            if (world.isChunkLoaded(x >> 4, (z >> 4) - 1)) border(x, z, 0, -1, 1, 0, neighbors[2], 48);
            if (world.isChunkLoaded(x >> 4, (z >> 4) + 1)) border(x, z, 0, 16, 1, 0, neighbors[3], 32);
            expose(x, z, heights, tops);
        }

        private static int offset(int x, int z) {
            return (z + 1) * WIDTH + x + 1;
        }

        private short[] edges() {
            short[] result = new short[128];
            for (int i = 0; i < 16; i++) {
                result[i] = (short) ground[offset(0, i)];
                result[i + 16] = (short) ground[offset(15, i)];
                result[i + 32] = (short) ground[offset(i, 0)];
                result[i + 48] = (short) ground[offset(i, 15)];
                result[i + 64] = (short) bottoms[i << 4];
                result[i + 80] = (short) bottoms[(i << 4) + 15];
                result[i + 96] = (short) bottoms[i];
                result[i + 112] = (short) bottoms[240 + i];
            }
            return result;
        }

        private void border(int x, int z, int dx, int dz, int stepX, int stepZ, short[] edges, int start) {
            for (int i = 0; i < 16; i++, dx += stepX, dz += stepZ) {
                int bx = x + dx, bz = z + dz;
                int top = Math.max(min, world.getHighestBlockYAt(bx, bz, HeightMap.WORLD_SURFACE));
                int pos = offset(dx, dz);
                scan(-1, pos, bx, bz, top, world.getType(bx, top, bz));
                if (edges != null) ground[pos] = Math.min(ground[pos], edges[start + i]);
            }
        }

        private boolean tree(Material material) {
            return trees.computeIfAbsent(material, id -> Tag.LEAVES.isTagged(id) || Tag.LOGS.isTagged(id));
        }

        private static boolean water(Material type) {
            return switch (type) {
                case WATER, BUBBLE_COLUMN, KELP, KELP_PLANT, SEAGRASS, TALL_SEAGRASS -> true;
                default -> false;
            };
        }

        private boolean open(Material block) {
            return block.isAir() || tree(block) || !occluding.computeIfAbsent(block, Material::isOccluding);
        }

        private void scan(int i, int pos, int x, int z, int top, Material type) {
            ground[pos] = surface[pos] = top;
            if (top <= min || type.isAir()) return;
            int start = top;
            Material first = type;
            if (water(type)) {
                ground[pos] = wet[pos] = start = Math.max(min, world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR));
                first = world.getType(x, start, z);
                if (i >= 0) beds[i] = first;
                if (start == min || !open(first) && !open(world.getType(x, start - 1, z))) return;
            }
            Material[] column = i < 0 ? null : new Material[top - start + 8];
            int base = start, solid = 0;
            boolean tinted = start != top;
            for (int y = start; y >= min; y--) {
                Material block = y == start ? first : world.getType(x, y, z);
                if (column != null) {
                    if (top - y == column.length) column = Arrays.copyOf(column, column.length * 2);
                    column[top - y] = block;
                }
                boolean tree = !block.isAir() && tree(block);
                if (i >= 0 && !tinted && (tree || block == Material.GRASS_BLOCK || block == Material.SHORT_GRASS || block == Material.TALL_GRASS
                        || water(block) || block == Material.FERN || block == Material.VINE)) {
                    biomeY[i] = y;
                    tinted = true;
                }
                if (block.isAir() || tree || !occluding.computeIfAbsent(block, Material::isOccluding)) {
                    solid = 0;
                    base = y - 1;
                } else if (++solid == 4) break;
            }
            if (i >= 0) blocks[i] = column;
            ground[pos] = Math.max(min, base);
        }

        private static int edge(int[] levels, int pos) {
            return Math.min(Math.min(levels[pos - 1], levels[pos + 1]), Math.min(levels[pos - WIDTH], levels[pos + WIDTH]));
        }

        private void expose(int x, int z, short[] heights, Material[] tops) {
            BitSet pending = new BitSet(256);
            pending.set(0, 256);
            for (int i = pending.nextSetBit(0); i >= 0; i = pending.nextSetBit(0)) {
                pending.clear(i);
                int dx = i & 15, dz = i >> 4, pos = offset(dx, dz);
                int edge = edge(ground, pos);
                if (edge >= bottoms[i] - 1 || tops[i].isAir()) continue;
                int top = heights[i], base = bottoms[i];
                Material[] column = blocks[i];
                if (column == null) {
                    column = new Material[top - edge + 1];
                    column[0] = tops[i];
                    column[top - base] = beds[i];
                } else if (top - edge >= column.length) {
                    column = Arrays.copyOf(column, Math.max(top - edge + 1, column.length * 2));
                }
                int opening = ground[pos];
                while (base > min) {
                    base--;
                    int depth = top - base;
                    if (depth == column.length) column = Arrays.copyOf(column, column.length * 2);
                    Material block = column[depth];
                    if (block == null) column[depth] = block = world.getType(x + dx, base, z + dz);
                    if (open(block)) {
                        opening = Math.max(min, base - 1);
                    } else if (base <= edge + 1) {
                        if (base == min) break;
                        if (depth + 1 == column.length) column = Arrays.copyOf(column, column.length * 2);
                        Material below = column[depth + 1];
                        if (below == null) column[depth + 1] = below = world.getType(x + dx, base - 1, z + dz);
                        if (!open(below)) break;
                    }
                }
                blocks[i] = column;
                bottoms[i] = base;
                if (opening >= ground[pos]) continue;
                ground[pos] = opening;
                if (dx > 0) pending.set(i - 1);
                if (dx < 15) pending.set(i + 1);
                if (dz > 0) pending.set(i - 16);
                if (dz < 15) pending.set(i + 16);
            }
        }

        int capture(int index, int x, int z, int top, Material type) {
            int before = columns;
            int base = captureColumn(index, x, z, top, type);
            if (lights != null && before == columns && base == top) {
                int id = state(x, top, z, type);
                if (id != palette.block(type).index() && type != Material.TALL_GRASS && type != Material.LARGE_FERN) {
                    replaced++;
                    replacements.write(index);
                    varInt(replacements, id);
                }
                light(illumination(x, top, z, top, top, id));
            }
            return base;
        }

        private int captureColumn(int index, int x, int z, int top, Material type) {
            if (top <= min || type.isAir()) return top;
            int base = bottoms[index];
            Material[] column = blocks[index];
            if (water(type) && wet[offset(index & 15, index >> 4)] < top) return waterColumn(index, x, z, top, type);
            if (base >= top) return top;
            if (column[top - base] == Material.GRASS_BLOCK) {
                if (base == top - 1 && (type == Material.SHORT_GRASS || type == Material.FERN)) return top;
                if (base == top - 2 && column[1] == type && (type == Material.TALL_GRASS || type == Material.LARGE_FERN)) return top;
            }
            floor = state(x, base, z, column[top - base]);
            for (int y = base + 1; y <= top; y++) {
                Material block = column[top - y];
                types[y - min] = block.isAir() ? -1 : state(x, y, z, block);
            }
            return writeColumn(index, x, z, base, top, top + 1, -1);
        }

        private int waterColumn(int index, int x, int z, int top, Material type) {
            int pos = offset(index & 15, index >> 4);
            int bed = wet[pos], base = bottoms[index];
            if (bed >= top) return top;
            Material[] column = blocks[index];
            floor = state(x, base, z, column == null ? beds[index] : column[top - base]);
            for (int h = base + 1; h <= bed; h++) {
                Material block = column[top - h];
                types[h - min] = block.isAir() ? -1 : state(x, h, z, block);
            }
            int cap = state(x, top, z, type);
            int light = lights == null ? -1 : illumination(x, top, z, top, top, cap);
            Material first = bed + 1 == top ? type : world.getType(x, bed + 1, z);
            boolean covered = edge(surface, pos) >= top - 1;
            if (base == bed && covered && (type == Material.WATER || type == Material.BUBBLE_COLUMN)
                    && first == type && cap == palette.block(type).index()) {
                if (lights == null) return bed;
                types[bed + 1 - min] = cap;
                int expected = Math.max(0, (light >> 4) - (top - bed)) << 4 | (light & 15);
                if (illumination(x, bed, z, bed, top, floor) == expected) {
                    light(light);
                    return bed;
                }
            }
            int y = bed + 1;
            Material block = first;
            while (y < top && block != Material.WATER) {
                types[y - min] = block.isAir() ? -1 : state(x, y, z, block);
                if (++y < top) block = world.getType(x, y, z);
            }
            if (y < top) Arrays.fill(types, y - min, top - min, palette.block(Material.WATER).index());
            types[top - min] = cap;
            return writeColumn(index, x, z, base, top, covered ? y : top, light);
        }

        private int writeColumn(int index, int x, int z, int base, int top, int waterStart, int surfaceLight) {
            int runs = 0, last = -1;
            if (lights != null) {
                types[base - min] = palette.materials.get(floor).isAir() ? -1 : floor;
                light(illumination(x, base, z, base, top, floor));
            }
            for (int y = base + 1; y <= top; y++) {
                int id = types[y - min];
                if (id >= 0 && lights != null) {
                    id |= (y >= waterStart ? surfaceLight : illumination(x, y, z, base, top, id)) << 16;
                    types[y - min] = id;
                }
                if (id >= 0 && id != last) runs++;
                last = id;
            }
            columns++;
            data.write(index);
            varInt(data, runs);
            int previous = base;
            for (int y = base + 1; y <= top; y++) {
                int id = types[y - min];
                if (id < 0) continue;
                int start = y;
                while (y < top && types[y + 1 - min] == id) y++;
                varInt(data, start - previous - 1);
                varInt(data, y - start);
                varInt(data, id & 65535);
                if (lights != null) light(id >>> 16);
                previous = y;
            }
            return base;
        }

        private int state(int x, int y, int z, Material block) {
            if (properties.computeIfAbsent(block, id -> id.asBlockType().getBlockDataClass() != BlockData.class)) {
                BlockData state = world.getBlockData(x, y, z);
                if (!(state instanceof Orientable axis && axis.getAxis() == Axis.Y && Tag.LOGS.isTagged(block))
                        && !(state instanceof Levelled fluid && fluid.getLevel() == 0 && (block == Material.WATER || block == Material.LAVA))
                        && !(state instanceof Snowable grass && !grass.isSnowy())
                        && !(state instanceof Waterlogged water && !water.isWaterlogged() && Tag.LEAVES.isTagged(block))
                        && block != Material.KELP && block != Material.BUBBLE_COLUMN) return palette.state(state);
            }
            return palette.block(block).index();
        }

        private boolean open(int id) {
            return id < 0 || !occluding.computeIfAbsent(palette.materials.get(id & 65535), Material::isOccluding);
        }

        private boolean open(int x, int y, int z, int dx, int dz) {
            int cx = (x & 15) + dx, cz = (z & 15) + dz;
            if (cx < 0 || cx >= 16 || cz < 0 || cz >= 16) {
                if (ground[offset(cx, cz)] >= y) return false;
                return !occluding.computeIfAbsent(world.getType(x + dx, y, z + dz), Material::isOccluding);
            }
            int i = cz * 16 + cx;
            if (y > heights[i]) return true;
            if (wet[offset(cx, cz)] < y) return true;
            if (blocks[i] == null) return false;
            if (y < bottoms[i]) return false;
            return !occluding.computeIfAbsent(blocks[i][heights[i] - y], Material::isOccluding);
        }

        private int illumination(int x, int y, int z, int base, int top, int id) {
            Material type = palette.materials.get(id);
            if (type.isAir()) return daylight;
            if (!open(id)) {
                if (y == top || open(types[y + 1 - min])) y++;
                else if (open(x, y, z, -1, 0)) x--;
                else if (open(x, y, z, 1, 0)) x++;
                else if (open(x, y, z, 0, -1)) z--;
                else if (open(x, y, z, 0, 1)) z++;
                else if (y > base && open(types[y - 1 - min])) y--;
            }
            int emission = palette.emission(id);
            if (y >= max) return daylight | emission;
            return sampleLight(world, x, y, z, emission, water(type) || type == Material.LAVA);
        }

        private void light(int value) {
            if (consecutive > 0 && (value != lastLight || consecutive == 16383)) flushLight();
            lastLight = value;
            consecutive++;
        }

        private void flushLight() {
            lights.write(lastLight);
            varInt(lights, consecutive);
            consecutive = 0;
        }

        void writeLight(DataOutputStream output) throws IOException {
            output.writeShort(replaced);
            replacements.writeTo(output);
            if (consecutive > 0) flushLight();
            lights.writeTo(output);
        }

        private static void varInt(ByteArrayOutputStream data, int value) {
            while (value >= 128) {
                data.write(128 | (value & 127));
                value >>>= 7;
            }
            data.write(value);
        }

        void writeBiomes(DataOutputStream output, int x, int z, Map<Biome, Integer> names) throws IOException {
            int existing = names.size();
            int[] ids = new int[256];
            for (int i = 0; i < ids.length; i++) {
                Biome biome = world.getBiome(x + (i & 15), biomeY[i], z + (i >> 4));
                ids[i] = names.computeIfAbsent(biome, ignored -> names.size());
            }
            output.writeShort(names.size() - existing);
            for (var entry : names.entrySet()) {
                if (entry.getValue() >= existing) writeName(output, entry.getKey().getKey().toString());
            }
            int bits = Integer.SIZE - Integer.numberOfLeadingZeros(names.size() - 1);
            if (bits == 0) return;
            int packed = 0, filled = 0;
            for (int id : ids) {
                packed |= id << filled;
                filled += bits;
                while (filled >= 8) {
                    output.writeByte(packed);
                    packed >>>= 8;
                    filled -= 8;
                }
            }
        }

        void write(DataOutputStream output) throws IOException {
            output.writeShort(columns);
            data.writeTo(output);
        }
    }

    private static void writeName(DataOutputStream output, String name) throws IOException {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    private void sendChunkData(Session session, ChunkData chunkData, RequestTicket ticket, long current) {
        if (current != generation.get() || !isSubscribed(session)) {
            return;
        }

        SessionBatch batch;
        synchronized (loadLock) {
            if (current != generation.get() || !isSubscribed(session)) {
                return;
            }
            batch = batches.computeIfAbsent(session, ignored -> new SessionBatch(current));
        }
        batch.lock.lock();
        try {
            if (batch.generation != current || current != generation.get() || !isSubscribed(session)) {
                return;
            }
            boolean scoped = ticket.scoped();
            if (!batch.chunks.isEmpty() && batch.scoped != scoped) {
                flushBatch(session, batch);
            }
            batch.scoped = scoped;
            batch.chunks.add(new ChunkReply(chunkData, ticket));
            batch.payloadBytes += chunkData.length(ticket) + Integer.BYTES;
            if (scoped) {
                batch.payloadBytes += Long.BYTES + Integer.BYTES + chunkData.world().length;
            }
            if (batch.chunks.size() >= MAX_BATCHED_CHUNKS || batch.payloadBytes >= MAX_BATCHED_BYTES) {
                flushBatch(session, batch);
            }
        } finally {
            batch.lock.unlock();
        }
    }

    private void flushBatch(Session session, SessionBatch batch) {
        if (batch.generation != generation.get() || !isSubscribed(session) || batch.chunks.isEmpty()) {
            return;
        }

        ByteBuffer payloadBuffer = ByteBuffer.allocate(8 + batch.payloadBytes);
        payloadBuffer.putInt(batch.scoped ? RESPONSE_WORLD_BATCH_MAGIC : RESPONSE_BATCH_MAGIC);
        payloadBuffer.putInt(batch.chunks.size());
        for (ChunkReply reply : batch.chunks) {
            ChunkData chunk = reply.data();
            if (batch.scoped) {
                payloadBuffer.putLong(reply.ticket().value());
                payloadBuffer.putInt(chunk.world().length);
                payloadBuffer.put(chunk.world());
            }
            int length = chunk.length(reply.ticket());
            payloadBuffer.putInt(length);
            payloadBuffer.put(chunk.data(), 0, length);
        }

        batch.chunks.clear();
        batch.payloadBytes = 0;

        DataMessage message = new DataMessage();
        message.setPayload(payloadBuffer.array());
        message.setChannel(CHUNK_CHANNEL);

        byte[] frame = codec.encodeFrame(message, CHUNK_CHANNEL, true, true);
        session.getConnection().getFrameSender().send(frame);
        session.getConnection().addBytesSent(frame.length);
    }

    @Override
    public void onTick() {
        if (stopped) {
            return;
        }
        for (Session session : subscribers.values()) {
            if (!session.getConnection().isOpen()) {
                cleanup(session);
            }
        }

        for (Map.Entry<Session, SessionBatch> entry : batches.entrySet()) {
            Session session = entry.getKey();
            SessionBatch batch = entry.getValue();

            if (!isSubscribed(session)) {
                batches.remove(session);
                continue;
            }

            batch.lock.lock();
            try {
                flushBatch(session, batch);
            } finally {
                batch.lock.unlock();
            }
        }
    }

    private void sendError(Session session, String errorText) {
        if (!isSubscribed(session)) {
            return;
        }

        ErrorMessage error = new ErrorMessage();
        error.setErrorCode(500);
        error.setErrorText(errorText);

        byte[] frame = codec.encodeFrame(error, 0, false);
        session.getConnection().getFrameSender().send(frame);
    }

    private static String readSizedString(ByteBuffer buffer, int length) {
        byte[] bytes = new byte[length];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public void cleanup(Session session) {
        synchronized (loadLock) {
            subscribers.remove(session.getSessionId(), session);
            landscapes.remove(session);
            Map<Long, View> removed = views.remove(session);
            if (removed != null) baselineViews.removeIf(view -> view.session == session);
            batches.remove(session);
            pendingCounts.remove(session);
            var iterator = pendingLoads.entrySet().iterator();
            while (iterator.hasNext()) {
                ChunkRequest request = iterator.next().getValue();
                request.sessions.remove(session);
                if (request.sessions.isEmpty() && !activeLoads.contains(request)) {
                    iterator.remove();
                    loadQueues.get(request.priority).remove(request.load);
                }
            }
        }
    }

    void previewChanges(Consumer<Block> listener) {
        previewChanges = listener;
    }

    private void changed(Block block, boolean before) {
        changed(block, before, 0);
    }

    private void changed(Block block, boolean before, int emission) {
        Consumer<Block> listener = previewChanges;
        if (listener != null) listener.accept(block);
        World world = block.getWorld();
        int x = block.getX();
        int z = block.getZ();
        invalidateBorder(new ChunkKey(world.getName(), x >> 4, z >> 4), (x & 15) == 0, (x & 15) == 15, (z & 15) == 0, (z & 15) == 15);
        invalidateLight(block, emission);
        if (block.getY() < world.getHighestBlockYAt(x, z)) return;
        ColumnKey key = new ColumnKey(world.getName(), x, z);
        synchronized (loadLock) {
            if (stopped) return;
            if (views.values().stream().flatMap(watches -> watches.values().stream()).noneMatch(view -> view.contains(key))) return;
            if (!dirtyColumns.containsKey(key)) {
                if (dirtyColumns.size() >= MAX_DIRTY_COLUMNS) {
                    queueBaseline(new ChunkKey(key.world(), x >> 4, z >> 4));
                    return;
                }
                Surface previous = surfaceCache.get(key);
                if (previous == null && before) previous = surface(world, x, z);
                dirtyColumns.put(key, previous);
            }
        }
    }

    private void invalidateLight(Block block, int emission) {
        synchronized (loadLock) {
            if (stopped || landscapes.isEmpty() && chunkCache.size() == 0) return;
            int range = Math.max(emission, block.getLightFromBlocks());
            if (range == 0) return;
            int x = block.getX(), z = block.getZ();
            int cx = x >> 4, cz = z >> 4;
            for (int i = (x - range) >> 4; i <= (x + range) >> 4; i++) {
                int dx = i < cx ? (x & 15) + 1 : i > cx ? 16 - (x & 15) : 0;
                for (int j = (z - range) >> 4; j <= (z + range) >> 4; j++) {
                    int dz = j < cz ? (z & 15) + 1 : j > cz ? 16 - (z & 15) : 0;
                    if (dx + dz <= 1 || dx + dz > range) continue;
                    ChunkKey key = new ChunkKey(block.getWorld().getName(), i, j);
                    if (dirtyLandscapes.contains(key)) continue;
                    CachedChunk cached = chunkCache.get(key);
                    if (cached != null && cached.find(block.getWorld(), Projection.LIGHT) != null || watched(key)) invalidateLandscape(key);
                }
            }
        }
    }

    private boolean watched(ChunkKey key) {
        for (var watches : landscapes.values()) {
            for (LandscapeView view : watches.values()) if (view.visible.contains(key)) return true;
        }
        return false;
    }

    private Surface surface(World world, int x, int z) {
        int height = Math.max(world.getMinHeight(), world.getHighestBlockYAt(x, z));
        return new Surface(world.getType(x, height, z).getKey().toString(), height);
    }

    private void flushColumns(long current) {
        Map<ColumnKey, Surface> changed = new LinkedHashMap<>();
        synchronized (loadLock) {
            var iterator = dirtyColumns.entrySet().iterator();
            for (int count = 0; count < MAX_COLUMNS_PER_TICK && iterator.hasNext(); count++) {
                Map.Entry<ColumnKey, Surface> entry = iterator.next();
                ColumnKey key = entry.getKey();
                iterator.remove();
                World world = Bukkit.getWorld(key.world());
                if (world == null || !world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) continue;
                Surface next = surface(world, key.x(), key.z());
                Surface previous = entry.getValue();
                surfaceCache.put(key, next);
                if (!Objects.equals(previous, next)) changed.put(key, next);
            }
        }
        if (changed.isEmpty()) return;
        long revision = ++surfaceRevision;
        Map<Session, List<View>> targets = new HashMap<>();
        synchronized (loadLock) {
            views.forEach((session, watches) -> targets.put(session, List.copyOf(watches.values())));
        }
        for (Map.Entry<Session, List<View>> entry : targets.entrySet()) {
            Session session = entry.getKey();
            for (View view : entry.getValue()) {
                if (stopped || current != generation.get()) return;
                if (!isSubscribed(session)) break;
                Map<ChunkKey, List<Map.Entry<ColumnKey, Surface>>> chunks = new LinkedHashMap<>();
                for (Map.Entry<ColumnKey, Surface> column : changed.entrySet()) {
                    ColumnKey key = column.getKey();
                    if (view.contains(key)) chunks.computeIfAbsent(new ChunkKey(key.world(), key.x() >> 4, key.z() >> 4), ignored -> new ArrayList<>()).add(column);
                }
                if (!chunks.isEmpty()) sendColumns(session, view, chunks, revision, current);
            }
        }
    }

    private void sendColumns(Session session, View view, Map<ChunkKey, List<Map.Entry<ColumnKey, Surface>>> chunks, long revision, long current) {
        synchronized (loadLock) {
            if (stopped || current != generation.get() || !isSubscribed(session) || views.getOrDefault(session, Map.of()).get(view.ticket()) != view) return;
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            byte[] world = view.world().getBytes(StandardCharsets.UTF_8);
            output.writeInt(COLUMN_MAGIC);
            output.writeLong(view.ticket());
            output.writeInt(world.length);
            output.write(world);
            output.writeLong(revision);
            output.writeInt(chunks.size());
            for (Map.Entry<ChunkKey, List<Map.Entry<ColumnKey, Surface>>> entry : chunks.entrySet()) {
                output.writeInt(entry.getKey().x());
                output.writeInt(entry.getKey().z());
                output.writeInt(entry.getValue().size());
                for (Map.Entry<ColumnKey, Surface> column : entry.getValue()) {
                    ColumnKey key = column.getKey();
                    Surface surface = column.getValue();
                    byte[] block = surface.block().getBytes(StandardCharsets.UTF_8);
                    output.writeShort((key.z() & 15) * 16 + (key.x() & 15));
                    output.writeShort(surface.height());
                    output.writeShort(block.length);
                    output.write(block);
                }
            }
            DataMessage message = new DataMessage();
            message.setPayload(bytes.toByteArray());
            message.setChannel(CHUNK_CHANNEL);
            byte[] frame = codec.encodeFrame(message, CHUNK_CHANNEL, true, true);
            session.getConnection().getFrameSender().send(frame);
            session.getConnection().addBytesSent(frame.length);
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Encode Map Columns", failure);
        }
    }

    private void flushBaselines(long current) {
        int sampled = 0;
        for (int scan = 0; scan < 32 && sampled < 4; scan++) {
            View view;
            ChunkKey chunk;
            synchronized (loadLock) {
                view = baselineViews.pollFirst();
                if (view == null) return;
                if (views.getOrDefault(view.session, Map.of()).get(view.ticket()) != view || !isSubscribed(view.session)) continue;
                chunk = view.baseline.pollFirst();
                view.sampling = chunk;
                if (!view.baseline.isEmpty()) baselineViews.addLast(view);
            }
            if (chunk == null) continue;
            World world = Bukkit.getWorld(chunk.world());
            if (world == null || !world.isChunkLoaded(chunk.x(), chunk.z())) {
                synchronized (loadLock) { view.sampling = null; }
                continue;
            }
            sampled++;
            List<Map.Entry<ColumnKey, Surface>> columns = new ArrayList<>(256);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    ColumnKey key = new ColumnKey(chunk.world(), chunk.x() * 16 + x, chunk.z() * 16 + z);
                    Surface surface = surface(world, key.x(), key.z());
                    surfaceCache.put(key, surface);
                    columns.add(Map.entry(key, surface));
                }
            }
            sendColumns(view.session, view, Map.of(chunk, columns), ++surfaceRevision, current);
            synchronized (loadLock) { view.sampling = null; }
        }
    }

    private void queueBaseline(ChunkKey chunk) {
        synchronized (loadLock) {
            if (stopped) return;
            for (Map<Long, View> watches : views.values()) {
                for (View view : watches.values()) {
                    if (!isSubscribed(view.session) || !view.world.equals(chunk.world()) || !view.contains(chunk.x(), chunk.z())) continue;
                    if (chunk.equals(view.sampling) || view.baseline.contains(chunk)) continue;
                    view.baseline.addLast(chunk);
                    if (!baselineViews.contains(view)) baselineViews.addLast(view);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        changed(placed, false, Math.max(placed.getBlockData().getLightEmission(), event.getBlockReplacedState().getBlockData().getLightEmission()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockMultiPlaceEvent event) { event.getReplacedBlockStates().forEach(state -> changed(state.getBlock(), false)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { changed(event.getBlock(), true, event.getBlock().getBlockData().getLightEmission()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void burned(BlockBurnEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void faded(BlockFadeEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void formed(BlockFormEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void grown(BlockGrowEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void spread(BlockSpreadEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void decayed(LeavesDecayEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void flowed(BlockFromToEvent event) { changed(event.getToBlock(), true, event.getBlock().getType() == Material.LAVA ? 15 : 0); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void entityChanged(EntityChangeBlockEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(BlockExplodeEvent event) { event.blockList().forEach(block -> changed(block, true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(EntityExplodeEvent event) { event.blockList().forEach(block -> changed(block, true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void extended(BlockPistonExtendEvent event) {
        for (Block block : event.getBlocks()) {
            changed(block, true);
            changed(block.getRelative(event.getDirection()), true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void retracted(BlockPistonRetractEvent event) {
        for (Block block : event.getBlocks()) {
            changed(block, true);
            changed(block.getRelative(event.getDirection()), true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void structure(StructureGrowEvent event) { event.getBlocks().forEach(state -> changed(state.getBlock(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void emptied(PlayerBucketEmptyEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void filled(PlayerBucketFillEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void loaded(ChunkLoadEvent event) {
        Chunk chunk = event.getChunk();
        World world = chunk.getWorld();
        if (Bukkit.getWorld(world.getName()) != world) return;
        ChunkKey key = new ChunkKey(world.getName(), chunk.getX(), chunk.getZ());
        synchronized (loadLock) {
            if (stopped) return;
            invalidateBorder(key, true, true, true, true);
            queueBaseline(key);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void unloaded(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        invalidateBorder(new ChunkKey(chunk.getWorld().getName(), chunk.getX(), chunk.getZ()), true, true, true, true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void populated(ChunkPopulateEvent event) {
        Chunk chunk = event.getChunk();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int worldX = chunk.getX() * 16 + x;
                int worldZ = chunk.getZ() * 16 + z;
                changed(chunk.getWorld().getHighestBlockAt(worldX, worldZ), false);
            }
        }
    }

    private record ColumnKey(String world, int x, int z) { }

    private record Surface(String block, int height) { }

    private static final class View {
        private final Session session;
        private final long ticket;
        private final String world;
        private final int minX;
        private final int minZ;
        private final int maxX;
        private final int maxZ;
        private final ArrayDeque<ChunkKey> baseline = new ArrayDeque<>();
        private ChunkKey sampling;

        private View(Session session, long ticket, String world, int minX, int minZ, int maxX, int maxZ, View previous) {
            this.session = session;
            this.ticket = ticket;
            this.world = world;
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxZ = maxZ;
            List<ChunkKey> chunks = new ArrayList<>();
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    if (previous == null || !previous.world.equals(world) || !previous.contains(x, z)) chunks.add(new ChunkKey(world, x, z));
                }
            }
            int centerX = minX + (maxX - minX) / 2;
            int centerZ = minZ + (maxZ - minZ) / 2;
            chunks.sort(Comparator.comparingInt(chunk -> Math.abs(chunk.x() - centerX) + Math.abs(chunk.z() - centerZ)));
            baseline.addAll(chunks);
            if (previous != null && previous.world.equals(world)) {
                for (ChunkKey pending : previous.baseline) if (contains(pending.x(), pending.z())) baseline.addLast(pending);
                if (previous.sampling != null && contains(previous.sampling.x(), previous.sampling.z())) baseline.addFirst(previous.sampling);
            }
        }

        private long ticket() { return ticket; }
        private String world() { return world; }

        private boolean contains(int x, int z) {
            return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }

        private boolean contains(ColumnKey key) {
            return world.equals(key.world()) && contains(key.x() >> 4, key.z() >> 4);
        }
    }

    public int getSubscriberCount() {
        return subscribers.size();
    }

    public int getCacheSize() {
        synchronized (loadLock) {
            return chunkCache.size();
        }
    }

    private record ChunkKey(String world, int x, int z) {
        ChunkKey neighbor(int side) {
            return switch (side) {
                case 0 -> new ChunkKey(world, x - 1, z);
                case 1 -> new ChunkKey(world, x + 1, z);
                case 2 -> new ChunkKey(world, x, z - 1);
                default -> new ChunkKey(world, x, z + 1);
            };
        }
    }

    private record CachedChunk(WeakReference<World> world, ChunkData map, ChunkData landscape, boolean stale) {
        ChunkData find(World source, Projection projection) {
            if (world.get() != source) return null;
            if (projection == Projection.MAP) return map;
            return !stale && landscape != null && landscape.supports(projection) ? landscape : null;
        }

        CachedChunk with(Projection projection, ChunkData data) {
            return projection == Projection.MAP ? new CachedChunk(world, data, landscape, stale) : new CachedChunk(world, map, data, false);
        }
    }

    private record BlockEntry(short index, String name, boolean leaves) { }

    private enum Projection { MAP, LANDSCAPE, LAYERS, LIGHT }

    private record ChunkData(byte[] world, byte[] data, boolean empty, int landscapeLength, int layersLength, short[] edges) {
        ChunkData(byte[] world, byte[] data, boolean empty, int landscapeLength, int layersLength) {
            this(world, data, empty, landscapeLength, layersLength, null);
        }

        boolean supports(Projection projection) {
            return switch (projection) {
                case MAP -> false;
                case LANDSCAPE -> true;
                case LAYERS -> layersLength > landscapeLength;
                case LIGHT -> data.length > layersLength;
            };
        }
        int length(RequestTicket ticket) {
            return switch (ticket.projection()) {
                case MAP, LIGHT -> data.length;
                case LANDSCAPE -> landscapeLength;
                case LAYERS -> layersLength;
            };
        }
    }

    private record LoadKey(ChunkKey chunk, Projection projection) { }

    private record RequestTicket(boolean scoped, long value, Projection projection) {
    }

    private record ChunkReply(ChunkData data, RequestTicket ticket) {
    }

    private record ChunkResult(ChunkRequest request, World world, boolean available, Throwable error) {
    }

    private static final class ChunkRequest {
        private final LoadKey load;
        private final ChunkKey key;
        private final long generation;
        private final Map<Session, Set<RequestTicket>> sessions = new HashMap<>();
        private Priority priority;

        private ChunkRequest(LoadKey load, Priority priority, long generation) {
            this.load = load;
            this.key = load.chunk();
            this.priority = priority;
            this.generation = generation;
        }
    }

    private static final class SessionBatch {
        private final List<ChunkReply> chunks = new ArrayList<>();
        private final long generation;
        private boolean scoped;
        private final ReentrantLock lock = new ReentrantLock();
        private int payloadBytes;

        private SessionBatch(long generation) {
            this.generation = generation;
        }
    }
}
