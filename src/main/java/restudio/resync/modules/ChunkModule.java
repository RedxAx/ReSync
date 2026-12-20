package restudio.resync.modules;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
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
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.event.world.ChunkPopulateEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.scheduler.BukkitTask;
import restudio.resync.cache.LRUCache;
import restudio.resync.core.Session;
import restudio.resync.modules.TerrainRevision.Column;
import restudio.resync.modules.TerrainRevision.Section;
import restudio.resync.modules.TerrainRevision.State;
import restudio.resync.protocol.Codec;
import restudio.resync.protocol.MapObjects;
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
import java.util.IdentityHashMap;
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
    private static final int SURFACE = Integer.MAX_VALUE;

    private volatile boolean stopped;
    private final AtomicLong generation = new AtomicLong();
    private final Codec codec;
    private final PaperLight lightReader = new PaperLight();
    private final PaperTerrain terrain = new PaperTerrain();
    private TerrainBuffers buffers;
    private final TerrainCapture capture = new TerrainCapture(lightReader);
    private static final long REVISION_LIMIT = 24L << 20;
    private long revisionBytes;
    private Object revisionGeneration = new Object();
    private final LinkedHashSet<Resident> revisions = new LinkedHashSet<>();
    private final Map<String, ResidentTable> byWorld = new HashMap<>();
    private final LinkedHashMap<ChunkKey, Prior> evicted = new LinkedHashMap<>();
    private final LRUCache<ChunkKey, CachedChunk> chunkCache;
    private final ChunkKey[] invalidated = new ChunkKey[16];
    private final LRUCache<ColumnKey, Surface> surfaceCache;
    private volatile Consumer<Block> previewChanges;
    private volatile RetraceRuntime history;
    private final Map<Session, Map<Long, LandscapeView>> landscapes = new HashMap<>();
    private volatile int objectWatches;
    private final Set<ChunkKey> dirtyLandscapes = new LinkedHashSet<>();
    private final Set<ChunkKey> dirtyObjects = new LinkedHashSet<>();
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
        this.surfaceCache = new LRUCache<>(65536, cacheTtlMinutes * 60 * 1000);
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
            revisions.clear();
            byWorld.clear();
            evicted.clear();
            revisionBytes = 0;
            revisionGeneration = new Object();
            buffers = null;
            Arrays.fill(invalidated, null);
            surfaceCache.clear();
            views.clear();
            landscapes.clear();
            objectWatches = 0;
            dirtyLandscapes.clear();
            dirtyObjects.clear();
            previewChanges = null;
            history = null;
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
        if (marker == LANDSCAPE_VIEW_MAGIC || marker == MapObjects.VIEW) {
            landscapeView(session, buffer, marker == MapObjects.VIEW);
            return;
        }
        if (marker == MapObjects.SLICE_REQUEST) {
            if (buffer.remaining() < 3) return;
            int ceiling = buffer.getShort();
            int flags = Byte.toUnsignedInt(buffer.get());
            if (ceiling < -2048 || ceiling > 2047 || flags > 1) return;
            handleBatchRequest(session, buffer, true, Projection.LIGHT, flags == 1, ceiling);
            return;
        }
        Projection projection = switch (marker) {
            case REQUEST_BATCH_MAGIC, REQUEST_WORLD_BATCH_MAGIC -> Projection.MAP;
            case REQUEST_LANDSCAPE_MAGIC -> Projection.LANDSCAPE;
            case REQUEST_LAYERS_MAGIC -> Projection.LAYERS;
            case REQUEST_LIGHT_MAGIC, MapObjects.REQUEST -> Projection.LIGHT;
            default -> null;
        };
        if (projection != null) {
            handleBatchRequest(session, buffer, marker != REQUEST_BATCH_MAGIC, projection, marker == MapObjects.REQUEST, SURFACE);
            return;
        }

        buffer.position(0);
        handleLegacyRequest(session, buffer);
    }

    private record LandscapeView(long ticket, Set<ChunkKey> visible, boolean objects) {}

    private void landscapeView(Session session, ByteBuffer buffer, boolean objects) {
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
                LandscapeView previous = watches.remove(ticket);
                if (previous != null && previous.objects) objectWatches--;
                if (watches.isEmpty()) landscapes.remove(session);
            } else if (watches.containsKey(ticket) || watches.size() < 8) {
                LandscapeView previous = watches.put(ticket, new LandscapeView(ticket, visible, objects));
                objectWatches += (objects ? 1 : 0) - (previous != null && previous.objects ? 1 : 0);
            }
        }
    }

    void resetHistory(String world) {
        synchronized (loadLock) {
            chunkCache.removeIf(key -> key.world().equals(world));
            byWorld.remove(world);
            revisions.removeIf(resident -> resident.key.world.equals(world));
            evicted.keySet().removeIf(key -> key.world.equals(world));
            surfaceCache.removeIf(key -> key.world().equals(world));
            dirtyColumns.keySet().removeIf(key -> key.world().equals(world));
            for (var watches : landscapes.values()) for (var view : watches.values()) {
                for (ChunkKey key : view.visible()) {
                    if (dirtyLandscapes.size() >= MAX_DIRTY_COLUMNS) return;
                    if (key.world().equals(world)) dirtyLandscapes.add(key);
                }
            }
        }
    }

    private void cache(ChunkKey key, CachedChunk chunk) {
        invalidated[key.slot()] = null;
        chunkCache.put(key, chunk);
    }

    private boolean invalidated(ChunkKey key) {
        return key.equals(invalidated[key.slot()]) && (landscapes.isEmpty() || dirtyLandscapes.contains(key));
    }

    private void invalidateLandscape(ChunkKey key) {
        synchronized (loadLock) {
            Resident resident = resident(key.world, key.x, key.z);
            if (resident != null) resident.entry.invalidate();
            if (invalidated(key)) return;
            chunkCache.remove(key);
            invalidated[key.slot()] = key;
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

    boolean watchingLandscape(Session session, Block block) {
        return watchingChunk(session, block == null ? null : new ChunkKey(block.getWorld().getName(), block.getX() >> 4, block.getZ() >> 4));
    }

    private boolean watchingChunk(Session session, ChunkKey key) {
        synchronized (loadLock) {
            var watches = landscapes.get(session);
            if (watches == null || watches.isEmpty() || !isSubscribed(session)) return false;
            if (key == null) return true;
            for (var view : watches.values()) if (view.visible.contains(key)) return true;
            return false;
        }
    }

    int landscapeLight(World world, int x, int y, int z, BlockData data, boolean surface) {
        int daylight = world.hasSkyLight() ? 240 : 0;
        Material type = data.getMaterial();
        if (type.isAir()) return daylight;
        int min = world.getMinHeight(), max = world.getMaxHeight();
        int emission = data.getLightEmission();
        if (data.isOccluding()) {
            if (surface || y + 1 >= max || !world.getBlockData(x, y + 1, z).isOccluding()) y++;
            else if (openLightFace(world, x - 1, y, z)) x--;
            else if (openLightFace(world, x + 1, y, z)) x++;
            else if (openLightFace(world, x, y, z - 1)) z--;
            else if (openLightFace(world, x, y, z + 1)) z++;
            else if (y > min && !world.getBlockData(x, y - 1, z).isOccluding()) y--;
        }
        if (y >= max) return daylight | emission;
        var column = lightReader.column(world, x >> 4, z >> 4);
        int sample = lightReader.sample(world, column, x, y, z, emission, LandscapeLayers.fluid(type));
        return surface ? sample | daylight : sample;
    }

    private static boolean openLightFace(World world, int x, int y, int z) {
        int chunkX = x >> 4, chunkZ = z >> 4;
        return chunkX >= -1875000 && chunkX < 1875000 && chunkZ >= -1875000 && chunkZ < 1875000
            && world.isChunkLoaded(chunkX, chunkZ) && !world.getBlockData(x, y, z).isOccluding();
    }

    private void flushLandscapes(long current) {
        Map<Session, List<LandscapeView>> targets = new HashMap<>();
        Set<ChunkKey> changes, objectChanges;
        synchronized (loadLock) {
            if (dirtyLandscapes.isEmpty() && dirtyObjects.isEmpty()) return;
            changes = Set.copyOf(dirtyLandscapes);
            objectChanges = dirtyObjects.isEmpty() ? changes : new LinkedHashSet<>(dirtyObjects);
            if (objectChanges != changes) objectChanges.addAll(changes);
            dirtyLandscapes.clear();
            dirtyObjects.clear();
            landscapes.forEach((session, watches) -> targets.put(session, List.copyOf(watches.values())));
        }
        for (var entry : targets.entrySet()) {
            Session session = entry.getKey();
            for (LandscapeView view : entry.getValue()) {
                if (stopped || current != generation.get()) return;
                if (!isSubscribed(session)) break;
                Set<ChunkKey> relevant = view.objects ? objectChanges : changes;
                Set<ChunkKey> smaller = view.visible.size() < relevant.size() ? view.visible : relevant;
                ByteBuffer buffer = null;
                int count = 0;
                for (ChunkKey key : smaller) {
                    if (!view.visible.contains(key) || !relevant.contains(key)) continue;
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

    private boolean watchingObjects(Session session, ChunkKey key) {
        synchronized (loadLock) {
            var watches = landscapes.get(session);
            if (watches == null || !isSubscribed(session)) return false;
            for (var view : watches.values()) if (view.objects && view.visible.contains(key)) return true;
            return false;
        }
    }

    private void changedObject(Entity entity, Location at) {
        if (at == null || at.getWorld() == null) return;
        synchronized (loadLock) {
            if (stopped || landscapes.isEmpty() || dirtyObjects.size() >= MAX_DIRTY_COLUMNS) return;
            var key = new ChunkKey(at.getWorld().getName(), at.getBlockX() >> 4, at.getBlockZ() >> 4);
            if (dirtyObjects.contains(key)) return;
            for (var watches : landscapes.values()) {
                for (var view : watches.values()) {
                    if (!view.objects || !view.visible.contains(key)) continue;
                    if (ChunkObjects.visible(entity)) dirtyObjects.add(key);
                    return;
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onMapObjectAdded(EntityAddToWorldEvent event) {
        Entity entity = event.getEntity();
        if (objectWatches != 0 && (entity instanceof ItemDisplay || entity instanceof Item)) changedObject(entity, entity.getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onMapObjectRemoved(EntityRemoveFromWorldEvent event) {
        Entity entity = event.getEntity();
        if (objectWatches != 0 && (entity instanceof ItemDisplay || entity instanceof Item)) changedObject(entity, entity.getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMapObjectMoved(EntityTeleportEvent event) {
        Entity entity = event.getEntity();
        if (objectWatches == 0 || !(entity instanceof ItemDisplay || entity instanceof Item)) return;
        changedObject(entity, event.getFrom());
        changedObject(entity, event.getTo());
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

    private void handleBatchRequest(Session session, ByteBuffer buffer, boolean scoped, Projection projection, boolean objects, int ceiling) {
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
            handleChunkRequest(session, world, chunkX, chunkZ, priority, new RequestTicket(scoped, ticket, projection, objects), ceiling);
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
        handleChunkRequest(session, world, chunkX, chunkZ, priority, new RequestTicket(false, 0L, Projection.MAP, false), SURFACE);
    }

    private void handleChunkRequest(Session session, String world, int chunkX, int chunkZ, Priority priority, RequestTicket ticket, int ceiling) {
        synchronized (loadLock) {
            if (!isSubscribed(session)) {
                return;
            }
            LoadKey key = new LoadKey(new ChunkKey(world, chunkX, chunkZ), ticket.projection(), ceiling);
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
            boolean scopedOut;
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
                scopedOut = request.load.sliced() && request.sessions.keySet().stream().noneMatch(session -> watchingChunk(session, request.key));
                activeLoads.add(request);
            }
            if (scopedOut || request.key.x() < -1875000 || request.key.x() >= 1875000 || request.key.z() < -1875000 || request.key.z() >= 1875000) {
                completeEmpty(request);
                continue;
            }
            World world = Bukkit.getWorld(request.key.world());
            if (world == null) {
                completeRequest(request, null, "World not found: " + request.key.world());
                continue;
            }
            boolean loaded = world.isChunkLoaded(request.key.x(), request.key.z());
            if ((!loaded && request.load.projection() != Projection.MAP) || (request.load.sliced() && request.load.ceiling < world.getMinHeight())) {
                completeEmpty(request);
                continue;
            }
            CachedChunk cached;
            synchronized (loadLock) {
                cached = chunkCache.get(request.key);
            }
            ChunkData resident = cached == null ? null : cached.find(world, request.load);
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
        completeRequest(request, emptyChunk(request.key), null);
    }

    private static ChunkData emptyChunk(ChunkKey key) {
        byte[] empty = ByteBuffer.allocate(10).putInt(key.x()).putInt(key.z()).putShort((short) 0).array();
        return new ChunkData(key.world().getBytes(StandardCharsets.UTF_8), empty, true, empty.length, empty.length);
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
        boolean scopedOut;
        synchronized (loadLock) {
            cached = chunkCache.get(request.key);
            if (request.sessions.keySet().stream().noneMatch(this::isSubscribed)) {
                completeRequest(request, null, null);
                return;
            }
            scopedOut = request.load.sliced() && request.sessions.keySet().stream().noneMatch(session -> watchingChunk(session, request.key));
        }
        if (scopedOut || request.load.projection() != Projection.MAP && !result.world().isChunkLoaded(request.key.x(), request.key.z())) {
            completeEmpty(request);
            return;
        }
        try {
            ChunkData data = captureLoaded(result.world(), request.load, cached, result.available(), request.generation);
            if (data == null) completeEmpty(request);
            else completeRequest(request, data, null);
        } catch (RuntimeException e) {
            completeRequest(request, null, "Failed to encode chunk: " + e.getMessage());
        }
    }

    void invalidateHistory(World world, int x, int z, boolean changed) {
        ChunkKey key = new ChunkKey(world.getName(), x, z);
        if (changed) invalidateBorder(key, true, true, true, true);
        else invalidateLandscape(key);
    }

    TerrainRevision historyChunk(World world, int x, int sectionY, int z, boolean notify, TerrainRevision prior) {
        TerrainRevision result = revision(world, x, z, false);
        if (notify && (result == null || result != prior) && previewChanges != null)
            previewChanges.accept(world.getBlockAt(x * 16, sectionY * 16, z * 16));
        return result;
    }

    TerrainRevision recordingChunk(World world, int x, int z) {
        TerrainRevision result = revision(world, x, z, false);
        RetraceRuntime observer = history;
        if (result != null && observer != null) observer.surface(world, x, z, result, true);
        return result;
    }

    TerrainRevision cameraChunk(World world, int x, int z) {
        if (stopped || !world.isChunkLoaded(x, z)) return null;
        TerrainCapture.Entry current = entry(world, x, z).entry;
        int tick = Bukkit.getCurrentTick();
        if (capture.read(world, x, z, current, tick) == null) return finish(current, null, tick);
        if (current.revision != null && current.revision.center() != current.column) current.edge = null;
        return finish(current, current.camera(world, x, z), tick);
    }

    TerrainRevision nearChunk(World world, int x, int z) {
        return revision(world, x, z, true);
    }

    private static final class ResidentTable {
        private long[] keys = new long[32];
        private Resident[] values = new Resident[32];
        private int size;

        private static int mix(long key) {
            long h = key * 0x9e3779b97f4a7c15L;
            return (int) (h ^ (h >>> 32));
        }

        boolean isEmpty() { return size == 0; }

        Resident get(long key) {
            int mask = keys.length - 1;
            for (int slot = mix(key) & mask; ; slot = (slot + 1) & mask) {
                Resident value = values[slot];
                if (value == null) return null;
                if (keys[slot] == key) return value;
            }
        }

        void put(long key, Resident value) {
            if (size * 2 >= keys.length) grow();
            int mask = keys.length - 1;
            for (int slot = mix(key) & mask; ; slot = (slot + 1) & mask) {
                if (values[slot] == null) {
                    keys[slot] = key;
                    values[slot] = value;
                    size++;
                    return;
                }
                if (keys[slot] == key) {
                    values[slot] = value;
                    return;
                }
            }
        }

        void remove(long key) {
            int mask = keys.length - 1;
            int slot = mix(key) & mask;
            while (true) {
                Resident value = values[slot];
                if (value == null) return;
                if (keys[slot] == key) break;
                slot = (slot + 1) & mask;
            }
            size--;
            int hole = slot;
            for (int next = (hole + 1) & mask; values[next] != null; next = (next + 1) & mask) {
                int ideal = mix(keys[next]) & mask;
                if (((next - ideal) & mask) >= ((next - hole) & mask)) {
                    keys[hole] = keys[next];
                    values[hole] = values[next];
                    hole = next;
                }
            }
            values[hole] = null;
        }

        private void grow() {
            long[] oldKeys = keys;
            Resident[] oldValues = values;
            int next = oldKeys.length << 1;
            keys = new long[next];
            values = new Resident[next];
            int mask = next - 1;
            for (int i = 0; i < oldValues.length; i++) {
                Resident value = oldValues[i];
                if (value == null) continue;
                long key = oldKeys[i];
                int slot = mix(key) & mask;
                while (values[slot] != null) slot = (slot + 1) & mask;
                keys[slot] = key;
                values[slot] = value;
            }
        }
    }

    private static final class Resident {
        final ChunkKey key;
        final TerrainCapture.Entry entry;

        Resident(World world, int x, int z) {
            key = new ChunkKey(world.getName(), x, z);
            entry = new TerrainCapture.Entry(world);
        }
    }

    private record Prior(WeakReference<World> world, WeakReference<TerrainRevision.Column> column) {}

    private Resident resident(String name, int x, int z) {
        var index = byWorld.get(name);
        Resident result = index == null ? null : index.get(Chunk.getChunkKey(x, z));
        if (result != null) revisions.addLast(result);
        return result;
    }

    private Resident entry(World world, int x, int z) {
        String name = world.getName();
        Resident result = resident(name, x, z);
        if (result != null && result.entry.world.refersTo(world)) return result;
        if (result != null) revisions.remove(result);
        result = new Resident(world, x, z);
        Prior prior = evicted.remove(result.key);
        if (prior != null && prior.world.refersTo(world)) {
            result.entry.column = prior.column.get();
            result.entry.recovering = result.entry.column != null;
        }
        byWorld.computeIfAbsent(name, ignored -> new ResidentTable()).put(Chunk.getChunkKey(x, z), result);
        revisions.add(result);
        revisionBytes += result.entry.overhead();
        return result;
    }

    private void evict(Resident resident) {
        ChunkKey key = resident.key;
        var index = byWorld.get(key.world);
        index.remove(Chunk.getChunkKey(key.x, key.z));
        if (index.isEmpty()) byWorld.remove(key.world);
        TerrainCapture.Entry entry = resident.entry;
        if (entry.column == null) return;
        evicted.put(key, new Prior(entry.world, new WeakReference<>(entry.column)));
        if (evicted.size() > 1024) evicted.pollFirstEntry();
    }

    private TerrainRevision finish(TerrainCapture.Entry current, TerrainRevision result, int tick) {
        revisionBytes += current.account(revisionGeneration);
        if (revisionBytes > REVISION_LIMIT || revisions.size() > 512) trimRevisions(tick);
        return result;
    }

    private void trimRevisions(int tick) {
        revisionGeneration = new Object();
        revisionBytes = 0;
        int kept = 0;
        boolean overflow = false;
        for (int pass = 0; pass < 3; pass++) {
            var entries = revisions.reversed().iterator();
            while (entries.hasNext()) {
                Resident resident = entries.next();
                TerrainCapture.Entry entry = resident.entry;
                if (entry.active(tick) != (pass < 2)) continue;
                if (pass == 1) {
                    if (entry.revision == null) continue;
                    if (!overflow && revisionBytes < REVISION_LIMIT * 7 / 8) {
                        long bytes = entry.revision.account(revisionGeneration);
                        if (bytes <= REVISION_LIMIT - revisionBytes) {
                            revisionBytes += bytes;
                            continue;
                        }
                        overflow = true;
                    }
                    entry.revision = null;
                    entry.edge = null;
                    entry.stale = true;
                    continue;
                }
                if (!overflow && kept < 448 && (pass == 0 || revisionBytes < REVISION_LIMIT * 7 / 8)) {
                    long bytes = entry.overhead() + (pass == 0 ? entry.camera.account(revisionGeneration) + entry.column.account(revisionGeneration)
                        : entry.account(revisionGeneration));
                    if (bytes <= REVISION_LIMIT - revisionBytes) {
                        revisionBytes += bytes;
                        kept++;
                        continue;
                    }
                    overflow = true;
                }
                evict(resident);
                entries.remove();
            }
        }
        if (overflow) {
            revisionGeneration = new Object();
            revisionBytes = 0;
            for (Resident resident : revisions) revisionBytes += resident.entry.overhead() + resident.entry.account(revisionGeneration);
        }
    }

    private TerrainRevision revision(World world, int x, int z, boolean near) {
        if (stopped || !world.isChunkLoaded(x, z)) return null;
        Resident resident = entry(world, x, z);
        ChunkKey key = resident.key;
        int tick = Bukkit.getCurrentTick();
        TerrainCapture.Entry current = resident.entry;
        TerrainRevision previous = current.revision;
        boolean refresh = current.stale || previous == null || previous.center() != current.column;
        if ((near || refresh) && capture.read(world, x, z, current, tick) == null) return finish(current, null, tick);
        if (refresh || previous.center() != current.column || !near && deeper(world, key, current)) {
            TerrainRevision.Column[] borders = new TerrainRevision.Column[4];
            TerrainRevision.Edge[] seeds = new TerrainRevision.Edge[4];
            for (int side = 0; side < 4; side++) {
                int nx = key.neighborX(side), nz = key.neighborZ(side);
                if (!world.isChunkLoaded(nx, nz)) continue;
                Resident neighbor = entry(world, nx, nz);
                TerrainCapture.Entry next = neighbor.entry;
                borders[side] = capture.read(world, nx, nz, next, tick);
                revisionBytes += next.account(revisionGeneration);
                if (borders[side] == null) return finish(current, null, tick);
                seeds[side] = next.edge;
                if (seeds[side] == null) {
                    CachedChunk cached = chunkCache.get(neighbor.key);
                    if (cached != null && cached.world.refersTo(world) && cached.landscape != null && cached.landscape.edges != null)
                        seeds[side] = new TerrainRevision.Edge(cached.landscape.edges);
                }
            }
            current.update(world, x, z, borders, seeds);
        }
        current.stale = false;
        if (!near && current.edge == null) current.edge = current.revision.edge();
        invalidated[key.slot()] = null;
        return finish(current, current.revision, tick);
    }

    private boolean deeper(World world, ChunkKey key, TerrainCapture.Entry current) {
        short[] bottom = current.edge == null ? null : current.edge.known();
        if (bottom == null) return false;
        for (int side = 0; side < 4; side++) {
            Resident next = resident(key.world, key.neighborX(side), key.neighborZ(side));
            if (next == null || !next.entry.world.refersTo(world) || next.entry.edge == null) continue;
            short[] neighbor = next.entry.edge.known();
            if (neighbor == null) continue;
            for (int i = 0; i < 16; i++) {
                if (neighbor[(side ^ 1) * 16 + i] + 1 < bottom[64 + side * 16 + i]) return true;
            }
        }
        return false;
    }

    private ChunkData captureLoaded(World world, LoadKey load, CachedChunk cached, boolean available, long expected) {
        ChunkKey key = load.chunk;
        ChunkData resident = cached == null ? null : cached.find(world, load);
        RetraceRuntime observer = !load.sliced() && load.projection == Projection.LIGHT ? history : null;
        if (resident != null) {
            if (observer != null) observer.surface(world, key.x(), key.z(), TerrainRevision.projected(resident.data()), false);
            return resident;
        }
        if (!available || !world.isChunkLoaded(key.x(), key.z())) return null;
        ChunkData data = load.sliced() ? encodeChunk(world, key, load.projection, load.ceiling) : encodeChunk(world, key, load.projection);
        synchronized (loadLock) {
            if (stopped || generation.get() != expected) return null;
            if (cached == null || cached.world().get() != world) cached = new CachedChunk(new WeakReference<>(world), null, null, false, null);
            cache(key, cached.with(load, data));
            if (data.edges != null) refreshEdges(world, key, data.edges, load.ceiling);
        }
        if (observer != null) observer.surface(world, key.x(), key.z(), TerrainRevision.projected(data.data()), false);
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
        byte[] objects = null;
        for (Map.Entry<Session, List<RequestTicket>> entry : sessions.entrySet()) {
            if (request.load.sliced() && (data == null || !data.empty()) && !watchingChunk(entry.getKey(), request.key)) {
                ChunkData empty = emptyChunk(request.key);
                for (RequestTicket ticket : entry.getValue()) sendChunkData(entry.getKey(), empty, ticket, null, request.generation);
                continue;
            }
            for (RequestTicket ticket : entry.getValue()) {
                if (request.generation != generation.get()) {
                    return;
                }
                if (data != null && data.empty() && !ticket.scoped()) {
                    sendError(entry.getKey(), "Chunk has not been generated");
                } else if (data != null) {
                    byte[] extra = null;
                    if (ticket.objects() && !data.empty()) {
                        if (watchingObjects(entry.getKey(), request.key)) {
                            if (objects == null) {
                                try {
                                    objects = ChunkObjects.capture(Bukkit.getWorld(request.key.world()), request.key.x(), request.key.z());
                                } catch (RuntimeException unavailable) {
                                    objects = ChunkObjects.EMPTY;
                                }
                            }
                            extra = objects;
                        } else extra = ChunkObjects.EMPTY;
                    }
                    sendChunkData(entry.getKey(), data, ticket, extra, request.generation);
                } else if (error != null) {
                    sendError(entry.getKey(), error);
                }
            }
        }
    }

    private boolean isSubscribed(Session session) {
        return !stopped && subscribers.get(session.getSessionId()) == session && session.getConnection().isOpen();
    }

    private final EnumMap<Material, Integer> defaultLight = new EnumMap<>(Material.class);

    private static final class Palette {
        final ChunkModule live;
        final TerrainRevision frozen;
        final Map<Material, TerrainRevision.State> facts;
        final Map<String, Integer> projected;

        Palette(ChunkModule live, TerrainRevision frozen) {
            this.live = live;
            this.frozen = frozen;
            facts = frozen == null ? null : new HashMap<>();
            projected = frozen == null ? null : new HashMap<>();
            if (frozen != null) facts.put(Material.AIR, TerrainRevision.State.EMPTY);
        }

        TerrainRevision.State read(int x, int y, int z) {
            var state = frozen.state(x, y, z);
            facts.putIfAbsent(state.type(), state);
            return state;
        }

        int state(TerrainRevision.State state) {
            if (state.name().equals(state.key())) return block(state.type()).index();
            Integer present = projected.get(state.name());
            if (present != null) return present;
            int id = names.size();
            names.add(state.name());
            add(state.type(), state.emission());
            projected.put(state.name(), id);
            return id;
        }

        final Map<Material, BlockEntry> blocks = new HashMap<>();
        final List<String> names = new ArrayList<>();
        final Map<BlockData, Integer> variants = new HashMap<>();
        final List<Material> materials = new ArrayList<>();
        private static final int AIR = 1, SOLID = 2, LIQUID = 4;
        private byte[] emission = new byte[32], traits = new byte[32];

        private void add(Material material, int light) {
            int id = materials.size();
            if (id == emission.length) {
                emission = Arrays.copyOf(emission, id * 2);
                traits = Arrays.copyOf(traits, id * 2);
            }
            var fact = facts == null ? null : facts.get(material);
            if (frozen == null ? material.isAir() : fact.air()) traits[id] |= AIR;
            if (frozen == null ? material.isOccluding() : fact.opaque()) traits[id] |= SOLID;
            if (LandscapeLayers.fluid(material)) traits[id] |= LIQUID;
            emission[id] = (byte) light;
            materials.add(material);
        }

        BlockEntry block(Material material) {
            BlockEntry entry = blocks.get(material);
            if (entry == null) {
                var fact = facts == null ? null : facts.get(material);
                entry = frozen == null ? new BlockEntry((short) names.size(), material.getKey().toString(), Tag.LEAVES.isTagged(material))
                    : new BlockEntry((short) names.size(), fact.key(), fact.leaves());
                names.add(entry.name());
                add(material, -1);
                blocks.put(material, entry);
            }
            return entry;
        }

        int state(BlockData state, boolean canonical) {
            Integer present = variants.get(state);
            if (present != null) return present;
            Material material = state.getMaterial();
            String name = canonical ? live.terrain.name(state) : state.getAsString();
            int id;
            if (name.equals(material.getKey().toString())) id = block(material).index();
            else {
                id = names.size();
                names.add(name);
                add(material, state.getLightEmission());
            }
            variants.put(state, id);
            return id;
        }

        int emission(int id) {
            int light = emission[id];
            if (light >= 0) return light;
            light = frozen == null ? live.defaultLight.computeIfAbsent(materials.get(id), type -> type.createBlockData().getLightEmission())
                : facts.get(materials.get(id)).defaultEmission();
            emission[id] = (byte) light;
            return light;
        }
    }

    private short[][] edges(World world, ChunkKey key, int ceiling) {
        short[][] edges = new short[4][];
        synchronized (loadLock) {
            for (int side = 0; side < 4; side++) {
                CachedChunk next = chunkCache.get(key.neighbor(side));
                if (next == null || !next.world.refersTo(world)) continue;
                ChunkData data = next.landscape(ceiling);
                if (data != null) edges[side] = data.edges;
            }
        }
        return edges;
    }

    private void refreshEdges(World world, ChunkKey key, short[] edges, int ceiling) {
        for (int side = 0; side < 4; side++) {
            ChunkKey neighbor = key.neighbor(side);
            CachedChunk next = chunkCache.get(neighbor);
            if (next == null || !next.world.refersTo(world) || ceiling == SURFACE && next.stale) continue;
            ChunkData data = next.landscape(ceiling);
            if (data == null || data.edges == null) continue;
            for (int i = 0; i < 16; i++) {
                if (edges[side * 16 + i] + 1 >= data.edges[64 + (side ^ 1) * 16 + i]) continue;
                cache(neighbor, ceiling == SURFACE ? new CachedChunk(next.world, next.map, next.landscape, true, next.cut)
                    : new CachedChunk(next.world, next.map, next.landscape, next.stale, null));
                if (!landscapes.isEmpty() && dirtyLandscapes.size() < MAX_DIRTY_COLUMNS) dirtyLandscapes.add(neighbor);
                break;
            }
        }
    }

    private static final class Runs {
        private byte[] bytes;
        private int size;

        Runs(int capacity) {
            bytes = new byte[capacity];
        }

        void write(int value) {
            if (size == bytes.length) bytes = Arrays.copyOf(bytes, size * 2);
            bytes[size++] = (byte) value;
        }

        void number(int value) {
            while (value >= 128) {
                write(128 | (value & 127));
                value >>>= 7;
            }
            write(value);
        }

        void count(int at, int value) {
            if (value < 128) {
                bytes[at] = (byte) value;
                return;
            }
            int extra = (31 - Integer.numberOfLeadingZeros(value)) / 7;
            if (size + extra > bytes.length) bytes = Arrays.copyOf(bytes, size * 2);
            System.arraycopy(bytes, at + 1, bytes, at + 1 + extra, size - at - 1);
            int end = size + extra;
            size = at;
            number(value);
            size = end;
        }

        void writeTo(DataOutputStream out) throws IOException {
            out.write(bytes, 0, size);
        }
    }

    private static final class TerrainBuffers {
        final short[] heights = new short[256];
        final short[] indices = new short[256];
        final Material[] tops = new Material[256];
        final Voxel[][] columns = new Voxel[256][];
        final Voxel[] beds = new Voxel[256];
        final int[] depths = new int[256], bottoms = new int[256], biomeY = new int[256], biomeIds = new int[256];
        final int[] ground = new int[LandscapeLayers.WIDTH * LandscapeLayers.WIDTH];
        final int[] wet = new int[ground.length];
        final Map<Object, Voxel> states = new IdentityHashMap<>();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream(4096);
        final Runs layers = new Runs(2048);
        final Runs lights = new Runs(1024);
        final Runs replacements = new Runs(256);
        final ByteBuffer floors = ByteBuffer.allocate(256 * 5);
        final BitSet pending = new BitSet(256);
        private int[] types = new int[384];

        int[] types(int length) {
            if (length > types.length) types = new int[length];
            return types;
        }

        void reset() {
            for (int i = 0; i < depths.length; i++) {
                if (depths[i] != 0) Arrays.fill(columns[i], 0, depths[i], null);
            }
            Arrays.fill(depths, 0);
            Arrays.fill(beds, null);
            states.clear();
            bytes.reset();
            layers.size = lights.size = replacements.size = 0;
            floors.clear();
        }
    }

    private ChunkData encodeChunk(World world, ChunkKey key, Projection projection) {
        return encodeChunk(world, key, projection, SURFACE);
    }

    private ChunkData encodeChunk(World world, ChunkKey key, Projection projection, int ceiling) {
        TerrainBuffers work = buffers;
        buffers = null;
        if (work == null) work = new TerrainBuffers();
        try {
            return encodeChunk(this, world, key, projection, work, null, null, ceiling);
        } finally {
            work.reset();
            buffers = work;
        }
    }

    private static final ThreadLocal<TerrainBuffers> PROJECTION = ThreadLocal.withInitial(TerrainBuffers::new);
    private static final ThreadLocal<Boundary> BOUNDARY = ThreadLocal.withInitial(Boundary::new);

    static short[] boundary(TerrainRevision source) {
        short[][] seeds = source.seeds();
        return BOUNDARY.get().resolve(source, seeds);
    }

    static byte[] project(TerrainRevision source) {
        return project(source, SURFACE);
    }

    static byte[] project(TerrainRevision source, int ceiling) {
        short[][] seeds = ceiling == SURFACE ? source.seeds() : new short[4][];
        TerrainBuffers work = PROJECTION.get();
        try {
            var key = new ChunkKey("", source.x(), source.z());
            return encodeChunk(null, null, key, Projection.LIGHT, work, source, seeds, ceiling).data;
        } finally {
            if (work.bytes.size() > 262144 || work.layers.bytes.length > 262144 || work.lights.bytes.length > 262144
                    || work.states.size() > 2048 || work.types.length > 1024) PROJECTION.remove();
            else work.reset();
        }
    }

    private static ChunkData encodeChunk(ChunkModule live, World world, ChunkKey key, Projection projection, TerrainBuffers work,
                                         TerrainRevision frozen, short[][] seeds, int ceiling) {
        Palette palette = new Palette(live, frozen);
        int worldX = key.x() << 4, worldZ = key.z() << 4;
        int minY = frozen == null ? world.getMinHeight() : frozen.minY();
        if (ceiling == SURFACE) readSurface(world, key, projection, work, palette, minY);
        LandscapeLayers layers = projection == Projection.LAYERS || projection == Projection.LIGHT
                ? new LandscapeLayers(world, palette, worldX, worldZ, work.heights, work.tops, projection == Projection.LIGHT,
                    frozen == null ? live.edges(world, key, ceiling) : seeds, work, ceiling) : null;
        ByteBuffer floors = projection == Projection.MAP ? null : captureFloors(world, worldX, worldZ, minY, work, palette, layers);
        return writeProjection(world, key, projection, work, palette, layers, floors);
    }

    private static void readSurface(World world, ChunkKey key, Projection projection, TerrainBuffers work, Palette palette, int minY) {
        short[] heights = work.heights, paletteIndices = work.indices;
        Material[] tops = work.tops;
        int worldX = key.x() << 4, worldZ = key.z() << 4;
        TerrainRevision frozen = palette.frozen;
        ChunkModule live = palette.live;
        for (int i = 0; i < heights.length; i++) {
            int x = worldX + (i & 15), z = worldZ + (i >> 4);
            int height = frozen != null ? frozen.height(x, z, HeightMap.WORLD_SURFACE)
                : projection == Projection.MAP ? world.getHighestBlockYAt(x, z) : world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE);
            heights[i] = (short) Math.max(minY, height);
            tops[i] = frozen == null ? world.getType(x, heights[i], z) : palette.read(x, heights[i], z).type();
            BlockEntry top = palette.block(tops[i]);
            paletteIndices[i] = top.index();
            if (projection == Projection.MAP) live.surfaceCache.put(new ColumnKey(key.world(), x, z), new Surface(top.name(), heights[i]));
        }
    }

    private static ByteBuffer captureFloors(World world, int worldX, int worldZ, int minY, TerrainBuffers work, Palette palette, LandscapeLayers layers) {
        ByteBuffer floors = null;
        short[] heights = work.heights;
        Material[] tops = work.tops;
        for (int i = 0; i < heights.length; i++) {
            int x = worldX + (i & 15), z = worldZ + (i >> 4);
            int floorY;
            if (layers != null) {
                floorY = layers.capture(i, x, z, heights[i], tops[i]);
            } else if (palette.block(tops[i]).leaves() || grassCover(tops[i])) {
                floorY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            } else continue;
            if (floorY >= heights[i] || floorY < minY) continue;
            int floor = layers == null ? palette.block(world.getType(x, floorY, z)).index() : layers.floor;
            if (floors == null) floors = work.floors;
            floors.put((byte) i).putShort((short) floorY).putShort((short) floor);
        }
        return floors;
    }

    private static boolean grassCover(Material type) {
        return type == Material.SHORT_GRASS || type == Material.FERN || type == Material.TALL_GRASS || type == Material.LARGE_FERN;
    }

    private static ChunkData writeProjection(World world, ChunkKey key, Projection projection, TerrainBuffers work, Palette palette,
                                             LandscapeLayers layers, ByteBuffer floors) {
        int worldX = key.x() << 4, worldZ = key.z() << 4;
        short[] heights = work.heights, paletteIndices = work.indices;
        TerrainRevision frozen = palette.frozen;
        try {
            ByteArrayOutputStream bytes = work.bytes;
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
            Map<String, Integer> biomes = new LinkedHashMap<>();
            byte[] biomeIndices = new byte[16];
            for (int z = 2; z < 16; z += 4) {
                for (int x = 2; x < 16; x += 4) {
                    int y = heights[z * 16 + x];
                    String biome = frozen == null ? world.getBiome(worldX + x, y, worldZ + z).getKey().toString() : frozen.biome(worldX + x, y, worldZ + z);
                    biomeIndices[(z >> 2) * 4 + (x >> 2)] = biomes.computeIfAbsent(biome, ignored -> biomes.size()).byteValue();
                }
            }
            output.writeShort(floors == null ? 0 : floors.position() / 5);
            if (floors != null) output.write(floors.array(), 0, floors.position());
            output.writeByte(biomes.size());
            for (String biome : biomes.keySet()) writeName(output, biome);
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

    private static final class Voxel {
        final Material type;
        final BlockData data;
        final TerrainRevision.State fact;
        final boolean air, tree, solid, properties;
        int id = -1;

        Voxel(Material type, BlockData data) {
            this.type = type;
            this.data = data;
            fact = null;
            air = type.isAir();
            tree = Tag.LEAVES.isTagged(type) || Tag.LOGS.isTagged(type);
            solid = type.isOccluding();
            properties = type.asBlockType().getBlockDataClass() != BlockData.class;
        }

        Voxel(TerrainRevision.State fact) {
            this.fact = fact;
            data = null;
            type = fact.type();
            air = fact.air();
            tree = fact.tree();
            solid = fact.opaque();
            properties = fact.variant();
        }

        boolean open() { return air || tree || !solid; }
    }

    private static final class Boundary {
        private static final int AIR = 1, OPEN = 2, KNOWN = 4;
        private final byte[] traits = new byte[Material.values().length];
        private final int[] ground = new int[LandscapeLayers.WIDTH * LandscapeLayers.WIDTH];
        private final int[] bottoms = new int[256];
        private final boolean[] air = new boolean[256];
        private final BitSet pending = new BitSet(256);

        short[] resolve(TerrainRevision source, short[][] seeds) {
            int min = source.minY();
            Column center = source.center();
            Arrays.fill(traits, (byte) 0);
            traits[Material.AIR.ordinal()] = KNOWN | AIR | OPEN;
            Arrays.fill(ground, Integer.MAX_VALUE);
            pending.set(0, 256);
            for (int i = 0; i < 256; i++) {
                int pos = LandscapeLayers.offset(i & 15, i >> 4);
                bottoms[i] = ground[pos] = scan(center, i, min, i);
            }
            for (int side = 0; side < 4; side++) {
                Column border = source.border(side);
                if (border == null) continue;
                for (int i = 0; i < 16; i++) {
                    int x = side < 2 ? (side == 0 ? -1 : 16) : i;
                    int z = side >= 2 ? (side == 2 ? -1 : 16) : i;
                    int cell = border.cell(x, 0, z);
                    int base = scan(border, cell, min, -1);
                    if (seeds[side] != null) base = Math.min(base, seeds[side][(side ^ 1) * 16 + i]);
                    ground[LandscapeLayers.offset(x, z)] = base;
                }
            }
            for (int i = pending.nextSetBit(0); i >= 0; i = pending.nextSetBit(0)) {
                pending.clear(i);
                int x = i & 15, z = i >> 4, pos = LandscapeLayers.offset(x, z);
                int edge = LandscapeLayers.edge(ground, pos);
                if (edge >= bottoms[i] - 1 || air[i]) continue;
                int opening = expose(center.sections(), min, i, edge, ground[pos]);
                if (opening >= ground[pos]) continue;
                ground[pos] = opening;
                if (x > 0) pending.set(i - 1);
                if (x < 15) pending.set(i + 1);
                if (z > 0) pending.set(i - 16);
                if (z < 15) pending.set(i + 16);
            }
            return LandscapeLayers.edges(ground, bottoms);
        }

        private static boolean open(State state) {
            return (state.flags() & (TerrainRevision.AIR | TerrainRevision.TREE | TerrainRevision.OPAQUE)) != TerrainRevision.OPAQUE;
        }

        private int scan(Column column, int cell, int min, int index) {
            int stride = column.side() < 0 ? 256 : 16;
            int top = Math.max(min, column.heights()[cell]);
            Section[] sections = column.sections();
            State first = sections[(top - min) >> 4].state(cell + (top & 15) * stride);
            int type = first.type().ordinal();
            int flags = traits[type];
            if (flags == 0) traits[type] = (byte) (flags = KNOWN | (first.air() ? AIR : 0) | (open(first) ? OPEN : 0));
            if (index >= 0) air[index] = (flags & AIR) != 0;
            if (top == min || (flags & AIR) != 0) return top;
            boolean fluid = LandscapeLayers.fluid(first.type());
            int start = fluid ? Math.max(min, column.heights()[stride + cell]) : top;
            if (start == min) return min;
            int base = start, solid = 0;
            for (int y = start; y >= min;) {
                Section section = sections[(y - min) >> 4];
                int bottom = y & ~15;
                if ((y & 15) == 15 && section.palette().length == 1 && section.palette()[0].type() == Material.AIR) {
                    solid = 0;
                    base = y = bottom - 1;
                    continue;
                }
                for (int at = cell + (y & 15) * stride; y >= bottom; y--, at -= stride) {
                    boolean gap = y != start || fluid ? open(section.state(at)) : index < 0 ? (flags & OPEN) != 0 : open(first);
                    if (gap) {
                        base = y - 1;
                        solid = 0;
                    } else if (++solid == 4 || fluid && solid == 2 && y == start - 1) return base;
                }
            }
            return Math.max(min, base);
        }

        private int expose(Section[] sections, int min, int i, int edge, int opening) {
            int y = bottoms[i] - 1;
            while (y >= min) {
                int index = (y - min) >> 4;
                Section section = sections[index];
                int bottom = y & ~15;
                if ((y & 15) == 15 && section.palette().length == 1 && section.palette()[0].type() == Material.AIR) {
                    y = bottom - 1;
                    opening = Math.max(min, y);
                    continue;
                }
                for (int at = i + ((y & 15) << 8); y >= bottom; y--, at -= 256) {
                    if (open(section.state(at))) opening = Math.max(min, y - 1);
                    else if (y <= edge + 1 && (y == min || !open(y == bottom ? sections[index - 1].state(i + 3840) : section.state(at - 256)))) {
                        bottoms[i] = y;
                        return opening;
                    }
                }
            }
            bottoms[i] = min;
            return opening;
        }
    }

    private static final class LandscapeLayers {
        private final TerrainRevision frozen;
        private final PaperTerrain terrain;
        private static final int WIDTH = 18;
        private final World world;
        private final Palette palette;
        private final Voxel[][] blocks;
        private final Voxel[] beds;
        private final int[] depths;
        private final Map<Object, Voxel> states;
        private final Object[] sections;
        private final int chunkX, chunkZ;
        private final Voxel air;
        private final PaperLight.Column lighting;
        private final int ceiling;
        private final int min;
        private final int max;
        private final int daylight;
        private final int[] ground, wet, bottoms;
        private final short[] heights;
        private final int[] biomeY, biomeIds;
        private final int[] types;
        private final Runs data, replacements, lights;
        private final Object[][] borders = new Object[4][];
        private Section slice;
        private int sliceX, sliceZ, sliceY, cell, stride;
        private Object lastState;
        private Voxel lastVoxel;
        private int replaced, lastLight, consecutive;
        private int columns;
        private int floor;

        LandscapeLayers(World world, Palette palette, int x, int z, short[] heights, Material[] tops, boolean lighting, short[][] neighbors,
                        TerrainBuffers work, int ceiling) {
            this.world = world;
            this.palette = palette;
            this.heights = heights;
            frozen = palette.frozen;
            terrain = palette.live == null ? null : palette.live.terrain;
            this.ceiling = ceiling;
            min = frozen == null ? world.getMinHeight() : frozen.minY();
            max = frozen == null ? world.getMaxHeight() : frozen.maxY();
            daylight = (frozen == null ? world.hasSkyLight() : frozen.skylight()) ? 240 : 0;
            types = work.types(max - min);
            chunkX = x >> 4;
            chunkZ = z >> 4;
            sections = frozen == null ? terrain.sections(world, chunkX, chunkZ) : null;
            this.lighting = lighting && sections != null ? palette.live.lightReader.column(world, chunkX, chunkZ) : null;
            blocks = work.columns;
            beds = work.beds;
            depths = work.depths;
            states = work.states;
            air = material(Material.AIR);
            ground = work.ground;
            wet = work.wet;
            bottoms = work.bottoms;
            biomeY = work.biomeY;
            biomeIds = work.biomeIds;
            data = work.layers;
            replacements = lighting ? work.replacements : null;
            lights = lighting ? work.lights : null;
            Arrays.fill(ground, Integer.MAX_VALUE);
            Arrays.fill(wet, Integer.MAX_VALUE);
            for (int i = 0; i < 256; i++) {
                int dx = i & 15, dz = i >> 4;
                if (ceiling != SURFACE) {
                    int height = cutHeight(sections, x + dx, z + dz);
                    heights[i] = (short) height;
                    tops[i] = read(x + dx, height, z + dz).type;
                    work.indices[i] = palette.block(tops[i]).index();
                }
                biomeY[i] = heights[i];
                scan(i, offset(dx, dz), x + dx, z + dz, heights[i], tops[i], sections);
                bottoms[i] = ground[offset(dx, dz)];
            }
            if (frozen == null ? world.isChunkLoaded((x >> 4) - 1, z >> 4) : frozen.loaded(0)) border(x, z, -1, 0, 0, 1, neighbors[0], 16);
            if (frozen == null ? world.isChunkLoaded((x >> 4) + 1, z >> 4) : frozen.loaded(1)) border(x, z, 16, 0, 0, 1, neighbors[1], 0);
            if (frozen == null ? world.isChunkLoaded(x >> 4, (z >> 4) - 1) : frozen.loaded(2)) border(x, z, 0, -1, 1, 0, neighbors[2], 48);
            if (frozen == null ? world.isChunkLoaded(x >> 4, (z >> 4) + 1) : frozen.loaded(3)) border(x, z, 0, 16, 1, 0, neighbors[3], 32);
            expose(x, z, heights, tops, work.pending);
        }

        private static int offset(int x, int z) {
            return (z + 1) * WIDTH + x + 1;
        }

        private short[] edges() { return edges(ground, bottoms); }

        private static short[] edges(int[] ground, int[] bottoms) {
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

        private int cutHeight(Object[] source, int x, int z) {
            int y = Math.min(ceiling, frozen == null ? world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE) : frozen.height(x, z, HeightMap.WORLD_SURFACE));
            while (y > min) {
                int bottom = emptyFloor(source, x, y, z);
                if (bottom == y && !read(source, x, y, z).air) return y;
                y = bottom - 1;
            }
            return min;
        }

        private void border(int x, int z, int dx, int dz, int stepX, int stepZ, short[] edges, int start) {
            Object[] neighbor = frozen == null ? terrain.sections(world, (x + dx) >> 4, (z + dz) >> 4) : null;
            borders[(start >> 4) ^ 1] = neighbor;
            for (int i = 0; i < 16; i++, dx += stepX, dz += stepZ) {
                int bx = x + dx, bz = z + dz;
                int top = ceiling != SURFACE ? cutHeight(neighbor, bx, bz)
                    : Math.max(min, frozen == null ? world.getHighestBlockYAt(bx, bz, HeightMap.WORLD_SURFACE) : frozen.height(bx, bz, HeightMap.WORLD_SURFACE));
                int pos = offset(dx, dz);
                scan(-1, pos, bx, bz, top, frozen == null ? world.getType(bx, top, bz) : palette.read(bx, top, bz).type(), neighbor);
                if (edges != null) ground[pos] = Math.min(ground[pos], edges[start + i]);
            }
        }

        private Voxel material(Material type) {
            Voxel known = states.get(type);
            if (known == null) states.put(type, known = frozen == null ? new Voxel(type, null) : new Voxel(palette.facts.get(type)));
            return known;
        }

        private Section slice(int x, int y, int z) {
            int section = (y - min) >> 4;
            if (slice == null || section != sliceY || x != sliceX || z != sliceZ) {
                Column column = frozen.column(x, z);
                slice = column.sections()[section];
                sliceX = x;
                sliceY = section;
                sliceZ = z;
                cell = column.cell(x, 0, z);
                stride = column.side() < 0 ? 256 : 16;
            }
            return slice;
        }

        private Voxel read(int x, int y, int z) {
            return read(sections, x, y, z);
        }

        private Voxel read(Object[] source, int x, int y, int z) {
            if (frozen != null) {
                State fact = y < min || y >= max ? State.EMPTY : slice(x, y, z).state(cell + (y & 15) * stride);
                if (fact == lastState) return lastVoxel;
                Voxel value = states.get(fact);
                if (value == null) {
                    palette.facts.putIfAbsent(fact.type(), fact);
                    states.put(fact, value = new Voxel(fact));
                }
                lastState = fact;
                return lastVoxel = value;
            }
            if (source != null && y >= min && y < max) {
                Object palette = source[(y - min) >> 4];
                if (palette == null) return air;
                Object state = terrain.state(palette, (y & 15) << 8 | (z & 15) << 4 | (x & 15));
                if (state != null) {
                    if (state == lastState) return lastVoxel;
                    Voxel value = states.get(state);
                    if (value == null) {
                        BlockData data = terrain.data(state);
                        if (data == null) return material(world.getType(x, y, z));
                        value = new Voxel(data.getMaterial(), data);
                        states.put(state, value);
                    }
                    lastState = state;
                    return lastVoxel = value;
                }
            }
            return material(world.getType(x, y, z));
        }

        private int emptyFloor(Object[] source, int x, int y, int z) {
            if ((y & 15) != 15) return y;
            if (frozen != null) return frozen.emptyFloor(x, y, z);
            if (source == null) return y;
            int index = (y - min) >> 4;
            if (source[index] != null) return y;
            while (index > 0 && source[index - 1] == null) index--;
            return min + (index << 4);
        }

        private Voxel[] column(int i, int length) {
            Voxel[] values = blocks[i];
            if (values == null) blocks[i] = values = new Voxel[Math.max(16, length)];
            else if (values.length < length) blocks[i] = values = Arrays.copyOf(values, Math.max(values.length * 2, length));
            return values;
        }

        private static boolean water(Material type) {
            return switch (type) {
                case WATER, BUBBLE_COLUMN, KELP, KELP_PLANT, SEAGRASS, TALL_SEAGRASS -> true;
                default -> false;
            };
        }

        private static boolean fluid(Material type) { return type == Material.LAVA || water(type); }

        private void scan(int i, int pos, int x, int z, int top, Material type, Object[] source) {
            ground[pos] = top;
            if (top <= min || material(type).air) return;
            int start = top;
            Voxel first = i < 0 ? material(type) : read(source, x, top, z);
            if (fluid(type)) {
                if (ceiling != SURFACE) {
                    while (start > min) {
                        Voxel block = read(source, x, start, z);
                        if (frozen == null ? block.type.isSolid() : block.fact.solid()) break;
                        start--;
                    }
                } else {
                    start = Math.max(min, frozen == null ? world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR) : frozen.height(x, z, HeightMap.OCEAN_FLOOR));
                }
                ground[pos] = wet[pos] = start;
                first = read(source, x, start, z);
                if (i >= 0) beds[i] = first;
                if (start == min || !first.open() && !read(source, x, start - 1, z).open()) return;
            }
            Voxel[] column = i < 0 ? null : column(i, top - start + 8);
            int base = start, solid = 0;
            boolean tinted = start != top;
            for (int y = start; y >= min; y--) {
                int bottom = emptyFloor(source, x, y, z);
                if (bottom < y) {
                    if (column != null) {
                        if (top - bottom >= column.length) column = column(i, top - bottom + 1);
                        Arrays.fill(column, top - y, top - bottom + 1, air);
                        depths[i] = top - bottom + 1;
                    }
                    solid = 0;
                    base = bottom - 1;
                    y = bottom;
                    continue;
                }
                Voxel block = y == start ? first : read(source, x, y, z);
                if (column != null) {
                    if (top - y == column.length) column = column(i, top - y + 1);
                    column[top - y] = block;
                    depths[i] = top - y + 1;
                }
                Material kind = block.type;
                if (i >= 0 && !tinted && (block.tree || kind == Material.GRASS_BLOCK || kind == Material.SHORT_GRASS || kind == Material.TALL_GRASS
                        || water(kind) || kind == Material.FERN || kind == Material.VINE)) {
                    biomeY[i] = y;
                    tinted = true;
                }
                if (block.open()) {
                    solid = 0;
                    base = y - 1;
                } else if (++solid == 4) break;
            }
            ground[pos] = Math.max(min, base);
        }

        private static int edge(int[] levels, int pos) {
            return Math.min(Math.min(levels[pos - 1], levels[pos + 1]), Math.min(levels[pos - WIDTH], levels[pos + WIDTH]));
        }

        private void expose(int x, int z, short[] heights, Material[] tops, BitSet pending) {
            pending.set(0, 256);
            for (int i = pending.nextSetBit(0); i >= 0; i = pending.nextSetBit(0)) {
                pending.clear(i);
                int dx = i & 15, dz = i >> 4, pos = offset(dx, dz);
                int edge = edge(ground, pos);
                if (edge >= bottoms[i] - 1 || material(tops[i]).air) continue;
                int top = heights[i], base = bottoms[i];
                Voxel[] column = column(i, top - edge + 1);
                int depth = depths[i];
                if (depth == 0) {
                    column[0] = material(tops[i]);
                    column[top - base] = beds[i];
                    depth = top - base + 1;
                }
                int opening = ground[pos];
                while (base > min) {
                    base--;
                    int at = top - base;
                    int bottom = emptyFloor(sections, x + dx, base, z + dz);
                    if (bottom < base) {
                        if (top - bottom >= column.length) column = column(i, top - bottom + 1);
                        Arrays.fill(column, at, top - bottom + 1, air);
                        depth = Math.max(depth, top - bottom + 1);
                        base = bottom;
                        opening = Math.max(min, bottom - 1);
                        continue;
                    }
                    if (at == column.length) column = column(i, at + 1);
                    if (at >= depth) column[depth++] = read(x + dx, base, z + dz);
                    if (column[at].open()) {
                        opening = Math.max(min, base - 1);
                    } else if (base <= edge + 1) {
                        if (base == min) break;
                        if (at + 1 == column.length) column = column(i, at + 2);
                        if (at + 1 >= depth) column[depth++] = read(x + dx, base - 1, z + dz);
                        if (!column[at + 1].open()) break;
                    }
                }
                depths[i] = depth;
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
            if (before == columns && base == top) {
                int id = state(x, top, z, read(x, top, z));
                if (id != palette.block(type).index()) {
                    if (lights != null) {
                        replaced++;
                        replacements.write(index);
                        replacements.number(id);
                    } else if (top > min) {
                        floor = state(x, top - 1, z, read(x, top - 1, z));
                        types[top - min] = id;
                        return writeColumn(index, x, z, top - 1, top);
                    }
                }
                if (lights != null) light(illumination(x, top, z, top, top, id));
            }
            return base;
        }

        private int captureColumn(int index, int x, int z, int top, Material type) {
            if (top <= min || material(type).air) return top;
            int base = bottoms[index];
            Voxel[] column = blocks[index];
            if (wet[offset(index & 15, index >> 4)] < top) return fluidColumn(index, x, z, top);
            if (base >= top) return top;
            floor = state(x, base, z, column[top - base]);
            for (int y = base + 1; y <= top; y++) {
                Voxel block = column[top - y];
                if (block.air && sections != null && sections[(y - min) >> 4] == null) {
                    int next = ((y - min) >> 4) + 1;
                    while (next < sections.length && sections[next] == null) next++;
                    int end = Math.min(top + 1, min + (next << 4));
                    types[y - min] = y - end;
                    if (end > y + 1) types[end - 1 - min] = -1;
                    y = end - 1;
                } else types[y - min] = block.air ? -1 : state(x, y, z, block);
            }
            return writeColumn(index, x, z, base, top);
        }

        private int fluidColumn(int index, int x, int z, int top) {
            int pos = offset(index & 15, index >> 4);
            int bed = wet[pos], base = bottoms[index];
            if (bed >= top) return top;
            Voxel[] column = blocks[index];
            floor = state(x, base, z, depths[index] == 0 ? beds[index] : column[top - base]);
            for (int h = base + 1; h <= bed; h++) {
                Voxel block = column[top - h];
                types[h - min] = block.air ? -1 : state(x, h, z, block);
            }
            for (int y = bed + 1; y <= top; y++) {
                Voxel block = read(x, y, z);
                types[y - min] = block.air ? -1 : state(x, y, z, block);
            }
            return writeColumn(index, x, z, base, top);
        }

        private int writeColumn(int index, int x, int z, int base, int top) {
            if (lights != null) {
                types[base - min] = (palette.traits[floor] & Palette.AIR) != 0 ? -1 : floor;
                light(illumination(x, base, z, base, top, floor));
            }
            columns++;
            data.write(index);
            int count = data.size;
            data.write(0);
            int runs = 0, previous = base, start = base, last = -1;
            for (int y = base + 1; y <= top; y++) {
                int id = types[y - min];
                if (id >= 0 && lights != null) id |= illumination(x, y, z, base, top, id) << 16;
                if (id != last) {
                    if (last >= 0) {
                        run(start - previous - 1, y - start - 1, last);
                        previous = y - 1;
                        runs++;
                    }
                    start = y;
                    last = id;
                }
                if (id < 0) y += -id - 1;
            }
            if (last >= 0) {
                run(start - previous - 1, top - start, last);
                runs++;
            }
            data.count(count, runs);
            return base;
        }

        private void run(int gap, int length, int id) {
            data.number(gap);
            data.number(length);
            data.number(id & 65535);
            if (lights != null) light(id >>> 16);
        }

        private int state(int x, int y, int z, Voxel voxel) {
            if (voxel.id >= 0) return voxel.id;
            if (voxel.fact != null) return voxel.id = palette.state(voxel.fact);
            if (voxel.data != null) return voxel.id = palette.state(voxel.data, true);
            if (!voxel.properties) return voxel.id = palette.block(voxel.type).index();
            return palette.state(world.getBlockData(x, y, z), false);
        }

        private boolean open(int id) {
            return id < 0 || (palette.traits[id & 65535] & Palette.SOLID) == 0;
        }

        private boolean open(int x, int y, int z, int dx, int dz) {
            int cx = (x & 15) + dx, cz = (z & 15) + dz;
            if (cx < 0 || cx >= 16 || cz < 0 || cz >= 16) {
                if (ground[offset(cx, cz)] >= y) return false;
                int side = cx < 0 ? 0 : cx >= 16 ? 1 : cz < 0 ? 2 : 3;
                return !read(borders[side], x + dx, y, z + dz).solid;
            }
            int i = cz * 16 + cx;
            if (y > heights[i]) return true;
            if (wet[offset(cx, cz)] < y) return true;
            if (depths[i] == 0) return false;
            if (y < bottoms[i]) return false;
            return !blocks[i][heights[i] - y].solid;
        }

        private int illumination(int x, int y, int z, int base, int top, int id) {
            int flags = palette.traits[id];
            if ((flags & Palette.AIR) != 0) return daylight;
            int direct = y == top && ceiling == SURFACE ? daylight : 0;
            if ((flags & Palette.SOLID) != 0) {
                boolean above = y == top ? y != ceiling || y + 1 >= max || !read(x, y + 1, z).solid : open(types[y + 1 - min]);
                if (above) y++;
                else if (open(x, y, z, -1, 0)) x--;
                else if (open(x, y, z, 1, 0)) x++;
                else if (open(x, y, z, 0, -1)) z--;
                else if (open(x, y, z, 0, 1)) z++;
                else if (y > base && open(types[y - 1 - min])) y--;
            }
            int emission = palette.emission(id);
            if (y >= max) return daylight | emission;
            boolean liquid = (flags & Palette.LIQUID) != 0;
            if (frozen == null) return direct | palette.live.lightReader.sample(world, lighting, x, y, z, emission, liquid);
            int sample = slice(x, y, z).light(cell + (y & 15) * stride);
            int above = liquid && y + 1 < max ? slice(x, y + 1, z).light(cell + ((y + 1) & 15) * stride) : 0;
            return direct | Math.max(sample & 240, above & 240) | Math.max(emission, Math.max(sample & 15, above & 15));
        }

        private void light(int value) {
            if (consecutive > 0 && (value != lastLight || consecutive == 16383)) flushLight();
            lastLight = value;
            consecutive++;
        }

        private void flushLight() {
            lights.write(lastLight);
            lights.number(consecutive);
            consecutive = 0;
        }

        void writeLight(DataOutputStream output) throws IOException {
            output.writeShort(replaced);
            replacements.writeTo(output);
            if (consecutive > 0) flushLight();
            lights.writeTo(output);
        }

        void writeBiomes(DataOutputStream output, int x, int z, Map<String, Integer> names) throws IOException {
            int existing = names.size();
            int[] ids = biomeIds;
            for (int i = 0; i < ids.length; i++) {
                int bx = x + (i & 15), bz = z + (i >> 4);
                String biome = frozen == null ? world.getBiome(bx, biomeY[i], bz).getKey().toString() : frozen.biome(bx, biomeY[i], bz);
                ids[i] = names.computeIfAbsent(biome, ignored -> names.size());
            }
            output.writeShort(names.size() - existing);
            for (var entry : names.entrySet()) {
                if (entry.getValue() >= existing) writeName(output, entry.getKey());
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

    private void sendChunkData(Session session, ChunkData chunkData, RequestTicket ticket, byte[] objects, long current) {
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
            var reply = new ChunkReply(chunkData, ticket, objects);
            batch.chunks.add(reply);
            batch.payloadBytes += reply.length() + Integer.BYTES;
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
            payloadBuffer.putInt(reply.length());
            payloadBuffer.put(chunk.data(), 0, chunk.length(reply.ticket()));
            if (reply.objects() != null) {
                payloadBuffer.put(reply.objects());
                payloadBuffer.putInt(reply.objects().length);
            }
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
            var watches = landscapes.remove(session);
            if (watches != null) for (var view : watches.values()) if (view.objects) objectWatches--;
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

    void previewChanges(Consumer<Block> listener, RetraceRuntime history) {
        previewChanges = listener;
        this.history = history;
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
        ColumnKey key;
        synchronized (loadLock) {
            if (stopped || views.isEmpty()) return;
            key = new ColumnKey(world.getName(), x, z);
            if (dirtyColumns.containsKey(key) || !watched(key)) return;
        }
        int height = world.getHighestBlockYAt(x, z);
        if (block.getY() < height) return;
        synchronized (loadLock) {
            if (stopped || dirtyColumns.containsKey(key) || !watched(key)) return;
            if (dirtyColumns.size() >= MAX_DIRTY_COLUMNS) {
                queueBaseline(new ChunkKey(key.world(), x >> 4, z >> 4));
                return;
            }
            Surface previous = surfaceCache.get(key);
            if (previous == null && before) previous = surface(world, x, z, height);
            dirtyColumns.put(key, previous);
        }
    }

    private boolean watched(ColumnKey key) {
        for (var watches : views.values()) {
            for (View view : watches.values()) if (view.contains(key)) return true;
        }
        return false;
    }

    private void invalidateLight(Block block, int emission) {
        synchronized (loadLock) {
            if (stopped || landscapes.isEmpty() && chunkCache.size() == 0 && revisions.isEmpty()) return;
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
                    if (resident(key.world, i, j) != null) {
                        invalidateLandscape(key);
                        continue;
                    }
                    if (invalidated(key)) continue;
                    CachedChunk cached = chunkCache.get(key);
                    if (cached != null && (cached.cut != null || cached.find(block.getWorld(), Projection.LIGHT) != null) || watched(key)) invalidateLandscape(key);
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
        return surface(world, x, z, world.getHighestBlockYAt(x, z));
    }

    private Surface surface(World world, int x, int z, int top) {
        int height = Math.max(world.getMinHeight(), top);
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
    public void primed(TNTPrimeEvent event) { changed(event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(BlockExplodeEvent event) {
        changed(event.getBlock(), true);
        event.blockList().forEach(block -> changed(block, true));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(EntityExplodeEvent event) { event.blockList().forEach(block -> changed(block, true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void extended(BlockPistonExtendEvent event) {
        piston(event.getBlock(), event.getDirection(), event.getBlocks());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void retracted(BlockPistonRetractEvent event) {
        piston(event.getBlock(), event.getDirection(), event.getBlocks());
    }

    private void piston(Block base, BlockFace movement, List<Block> blocks) {
        BlockFace facing = base.getBlockData() instanceof Directional piston ? piston.getFacing() : movement;
        var footprint = new LinkedHashMap<Block, Integer>();
        for (Block block : blocks) {
            int emission = block.getBlockData().getLightEmission();
            footprint.merge(block, emission, Math::max);
            footprint.merge(block.getRelative(movement), emission, Math::max);
        }
        footprint.putIfAbsent(base, 0);
        footprint.putIfAbsent(base.getRelative(facing), 0);
        footprint.forEach((block, emission) -> changed(block, true, emission));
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
        int slot() { return (x & 3) << 2 | (z & 3); }

        int neighborX(int side) { return x + (side == 0 ? -1 : side == 1 ? 1 : 0); }
        int neighborZ(int side) { return z + (side == 2 ? -1 : side == 3 ? 1 : 0); }

        ChunkKey neighbor(int side) {
            return new ChunkKey(world, neighborX(side), neighborZ(side));
        }
    }

    private record Cut(int ceiling, ChunkData data) {}

    private record CachedChunk(WeakReference<World> world, ChunkData map, ChunkData landscape, boolean stale, Cut cut) {
        ChunkData landscape(int ceiling) {
            if (ceiling == SURFACE) return landscape;
            return cut != null && cut.ceiling == ceiling ? cut.data : null;
        }

        ChunkData find(World source, LoadKey load) {
            if (!load.sliced()) return find(source, load.projection);
            return world.refersTo(source) ? landscape(load.ceiling) : null;
        }

        ChunkData find(World source, Projection projection) {
            if (world.get() != source) return null;
            if (projection == Projection.MAP) return map;
            return !stale && landscape != null && landscape.supports(projection) ? landscape : null;
        }

        CachedChunk with(LoadKey load, ChunkData data) {
            if (load.sliced()) return new CachedChunk(world, map, landscape, stale, new Cut(load.ceiling, data));
            return load.projection == Projection.MAP ? new CachedChunk(world, data, landscape, stale, cut)
                : new CachedChunk(world, map, data, false, cut);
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

    private record LoadKey(ChunkKey chunk, Projection projection, int ceiling) {
        boolean sliced() { return ceiling != SURFACE; }
    }

    private record RequestTicket(boolean scoped, long value, Projection projection, boolean objects) {
    }

    private record ChunkReply(ChunkData data, RequestTicket ticket, byte[] objects) {
        int length() { return data.length(ticket) + (objects == null ? 0 : objects.length + Integer.BYTES); }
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
