package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Block;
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

public class ChunkModule implements Module, Listener {
    private static final String CHANNEL_ID = "chunks";
    private static final ModuleMetadata METADATA = ModuleMetadata.of("chunksLegacyHandler", "ChunksLegacyHandler", CHANNEL_ID);
    private static final int CHUNK_CHANNEL = 1000;
    private static final int REQUEST_BATCH_MAGIC = 0x52435131;
    private static final int RESPONSE_BATCH_MAGIC = 0x52435031;
    private static final int REQUEST_WORLD_BATCH_MAGIC = 0x52435132;
    private static final int RESPONSE_WORLD_BATCH_MAGIC = 0x52435032;
    private static final int VIEW_MAGIC = 0x52435632;
    private static final int COLUMN_MAGIC = 0x52434432;
    private static final int MAX_COLUMNS_PER_TICK = 256;
    private static final int MAX_DIRTY_COLUMNS = 65536;
    private static final int MAX_WORLD_NAME_LENGTH = 256;
    private static final int MAX_REQUESTS_PER_MESSAGE = 1024;
    private static final int MAX_LOADS_PER_TICK = 4;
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
    private final Map<Session, Map<Long, View>> views = new HashMap<>();
    private final ArrayDeque<View> baselineViews = new ArrayDeque<>();
    private final Map<ColumnKey, Surface> dirtyColumns = new LinkedHashMap<>();
    private long surfaceRevision;
    private final ConcurrentHashMap<String, Session> subscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Session, SessionBatch> batches = new ConcurrentHashMap<>();
    private final Object loadLock = new Object();
    private final Map<ChunkKey, ChunkRequest> pendingLoads = new HashMap<>();
    private final Map<Session, Integer> pendingCounts = new HashMap<>();
    private final Set<ChunkRequest> activeLoads = new LinkedHashSet<>();
    private final EnumMap<Priority, LinkedHashSet<ChunkKey>> loadQueues = new EnumMap<>(Priority.class);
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
        if (marker == REQUEST_BATCH_MAGIC || marker == REQUEST_WORLD_BATCH_MAGIC) {
            handleBatchRequest(session, buffer, marker == REQUEST_WORLD_BATCH_MAGIC);
            return;
        }

        buffer.position(0);
        handleLegacyRequest(session, buffer);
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

    private void handleBatchRequest(Session session, ByteBuffer buffer, boolean scoped) {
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
            handleChunkRequest(session, world, chunkX, chunkZ, priority, new RequestTicket(scoped, ticket));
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
        handleChunkRequest(session, world, chunkX, chunkZ, priority, new RequestTicket(false, 0L));
    }

    private void handleChunkRequest(Session session, String world, int chunkX, int chunkZ, Priority priority, RequestTicket ticket) {
        synchronized (loadLock) {
            if (!isSubscribed(session)) {
                return;
            }
            ChunkKey key = new ChunkKey(world, chunkX, chunkZ);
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
        flushBaselines(current);
        for (int i = 0; i < MAX_LOADS_PER_TICK; i++) {
            ChunkResult result = completedLoads.poll();
            if (result == null) {
                break;
            }
            finishChunkLoad(result);
        }
        int dispatched = 0;
        for (int i = 0; i < MAX_REQUESTS_PER_TICK; i++) {
            ChunkRequest request;
            synchronized (loadLock) {
                if (stopped || current != generation.get() || activeLoads.size() >= MAX_ACTIVE_LOADS || dispatched >= MAX_LOADS_PER_TICK) {
                    return;
                }
                request = pollNextRequest();
                if (request == null) {
                    return;
                }
                request.sessions.keySet().removeIf(session -> !isSubscribed(session));
                if (request.sessions.isEmpty()) {
                    pendingLoads.remove(request.key, request);
                    continue;
                }
                activeLoads.add(request);
            }
            World world = Bukkit.getWorld(request.key.world());
            if (world == null) {
                completeRequest(request, null, "World not found: " + request.key.world());
                continue;
            }
            CachedChunk cached;
            synchronized (loadLock) {
                cached = chunkCache.get(request.key);
            }
            if (cached != null && cached.world().get() == world) {
                completeRequest(request, cached.data(), null);
                continue;
            }
            dispatched++;
            try {
                world.getChunkAtAsync(request.key.x(), request.key.z(), false).whenComplete((chunk, error) -> {
                    synchronized (loadLock) {
                        if (!stopped && request.generation == generation.get() && activeLoads.contains(request)) {
                            completedLoads.offer(new ChunkResult(request, world, chunk, error));
                        }
                    }
                });
            } catch (RuntimeException e) {
                completeRequest(request, null, "Failed to load chunk: " + e.getMessage());
            }
        }
    }

    private ChunkRequest pollNextRequest() {
        for (Priority priority : Priority.values()) {
            Set<ChunkKey> queue = loadQueues.get(priority);
            if (!queue.isEmpty()) {
                ChunkKey key = queue.iterator().next();
                queue.remove(key);
                return pendingLoads.get(key);
            }
        }
        return null;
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
        if (result.chunk() == null) {
            ByteBuffer data = ByteBuffer.allocate(10);
            data.putInt(request.key.x());
            data.putInt(request.key.z());
            data.putShort((short) 0);
            completeRequest(request, new ChunkData(request.key.world().getBytes(StandardCharsets.UTF_8), data.array(), true), null);
            return;
        }
        if (!result.chunk().isLoaded()) {
            completeRequest(request, null, null);
            return;
        }
        synchronized (loadLock) {
            if (request.sessions.keySet().stream().noneMatch(this::isSubscribed)) {
                completeRequest(request, null, null);
                return;
            }
        }
        try {
            ChunkData chunkData = new ChunkData(request.key.world().getBytes(StandardCharsets.UTF_8), encodeChunk(result.chunk()), false);
            synchronized (loadLock) {
                if (stopped || request.generation != generation.get()) {
                    return;
                }
                chunkCache.put(request.key, new CachedChunk(new WeakReference<>(result.world()), chunkData));
            }
            completeRequest(request, chunkData, null);
        } catch (RuntimeException e) {
            completeRequest(request, null, "Failed to encode chunk: " + e.getMessage());
        }
    }

    private void completeRequest(ChunkRequest request, ChunkData data, String error) {
        Map<Session, List<RequestTicket>> sessions = new HashMap<>();
        synchronized (loadLock) {
            if (stopped || request.generation != generation.get() || !activeLoads.remove(request)) {
                return;
            }
            pendingLoads.remove(request.key, request);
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

    private byte[] encodeChunk(Chunk chunk) {
        short[] heights = new short[256];
        short[] paletteIndices = new short[256];
        List<String> palette = new ArrayList<>();
        Map<String, Short> paletteLookup = new HashMap<>();

        int worldX = chunk.getX() << 4;
        int worldZ = chunk.getZ() << 4;

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int blockY = chunk.getWorld().getHighestBlockYAt(worldX + x, worldZ + z);
                String blockId = chunk.getBlock(x, blockY, z).getType().getKey().toString();

                short paletteIndex = paletteLookup.computeIfAbsent(blockId, ignored -> {
                    short created = (short) palette.size();
                    palette.add(blockId);
                    return created;
                });

                int index = z * 16 + x;
                heights[index] = (short) blockY;
                paletteIndices[index] = paletteIndex;
                surfaceCache.put(new ColumnKey(chunk.getWorld().getName(), worldX + x, worldZ + z), new Surface(blockId, blockY));
            }
        }

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(2048);
            DataOutputStream dos = new DataOutputStream(baos);

            dos.writeInt(chunk.getX());
            dos.writeInt(chunk.getZ());
            dos.writeShort(palette.size());

            for (String blockId : palette) {
                byte[] bytes = blockId.getBytes(StandardCharsets.UTF_8);
                dos.writeShort(bytes.length);
                dos.write(bytes);
            }

            for (int i = 0; i < 256; i++) {
                dos.writeShort(heights[i]);
                dos.writeShort(paletteIndices[i]);
            }

            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to encode chunk", e);
        }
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
            batch.payloadBytes += chunkData.data().length + Integer.BYTES;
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
            payloadBuffer.putInt(chunk.data().length);
            payloadBuffer.put(chunk.data());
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
                    loadQueues.get(request.priority).remove(request.key);
                }
            }
        }
    }

    private void changed(Block block, boolean before) {
        World world = block.getWorld();
        int x = block.getX();
        int z = block.getZ();
        int height = world.getHighestBlockYAt(x, z);
        if (block.getY() < height) return;
        ColumnKey key = new ColumnKey(world.getName(), x, z);
        synchronized (loadLock) {
            if (stopped) return;
            chunkCache.remove(new ChunkKey(key.world(), x >> 4, z >> 4));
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

    private Surface surface(World world, int x, int z) {
        int height = world.getHighestBlockYAt(x, z);
        return new Surface(world.getBlockAt(x, height, z).getType().getKey().toString(), height);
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
    public void placed(BlockPlaceEvent event) { changed(event.getBlockPlaced(), false); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockMultiPlaceEvent event) { event.getReplacedBlockStates().forEach(state -> changed(state.getBlock(), false)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { changed(event.getBlock(), true); }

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
    public void flowed(BlockFromToEvent event) { changed(event.getToBlock(), true); }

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
            chunkCache.remove(key);
            queueBaseline(key);
        }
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
    }

    private record CachedChunk(WeakReference<World> world, ChunkData data) {
    }

    private record ChunkData(byte[] world, byte[] data, boolean empty) {
    }

    private record RequestTicket(boolean scoped, long value) {
    }

    private record ChunkReply(ChunkData data, RequestTicket ticket) {
    }

    private record ChunkResult(ChunkRequest request, World world, Chunk chunk, Throwable error) {
    }

    private static final class ChunkRequest {
        private final ChunkKey key;
        private final long generation;
        private final Map<Session, Set<RequestTicket>> sessions = new HashMap<>();
        private Priority priority;

        private ChunkRequest(ChunkKey key, Priority priority, long generation) {
            this.key = key;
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
