package restudio.resync.modules;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ChargedProjectiles;
import io.papermc.paper.datacomponent.item.Consumable;
import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent;
import io.papermc.paper.event.player.PlayerArmSwingEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.chat.ChatRenderer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import restudio.resync.Log;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.Difficulty;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.GameRule;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Item;
import org.bukkit.entity.Pose;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.ChestedHorse;
import org.bukkit.entity.Llama;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.enchantments.EnchantmentOffer;
import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerExpChangeEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLevelChangeEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.MainHand;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.MenuType;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.AbstractHorseInventory;
import org.bukkit.inventory.ArmoredHorseInventory;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.inventory.view.BeaconView;
import org.bukkit.inventory.view.BrewingStandView;
import org.bukkit.inventory.view.CrafterView;
import org.bukkit.inventory.view.EnchantmentView;
import org.bukkit.inventory.view.FurnaceView;
import org.bukkit.inventory.view.LecternView;
import org.bukkit.inventory.view.LoomView;
import org.bukkit.inventory.view.MerchantView;
import org.bukkit.inventory.view.StonecutterView;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.Action;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.type.Bed;
import restudio.flow.data.FlowGraph;
import restudio.resync.core.ConnectionState;
import restudio.resync.core.Session;
import restudio.resync.flow.FlowExecutor;
import restudio.resync.flow.FlowExecutionListener;
import restudio.resync.player.PlayerDossier;
import restudio.resync.player.PlayerEventRecord;
import restudio.resync.player.PlayerSessionRecord;
import restudio.resync.player.PlayerHistoryFeed;
import restudio.resync.player.PlayerFacetState;
import restudio.resync.player.PlayerSessionLinkService;
import restudio.resync.player.PlayerTrackingPrivacyPolicy;
import restudio.resync.player.PlayerTrackingListener;
import restudio.resync.player.PlayerTrackingService;
import restudio.resync.player.PlayerTrackingUpdate;
import restudio.resync.player.PlayerControlAuthorizer;
import restudio.resync.protocol.Codec;
import restudio.resync.protocol.FrameSender;
import restudio.resync.protocol.MapObjects;
import restudio.resync.protocol.PlayerControl;
import restudio.resync.protocol.PlayerSceneView;
import restudio.resync.protocol.PlayerSections;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.MapNotes;
import restudio.resync.modules.PlayerPreviewScene.OpenChest;
import restudio.resync.modules.PlayerPreviewScene.Position;
import restudio.resync.protocol.messages.DataMessage;
import restudio.resync.protocol.messages.SubscribeRequest;
import restudio.resync.protocol.messages.UnsubscribeRequest;
import restudio.resync.network.paper.PaperPlayerDataMutationAdmission;
import restudio.resync.modules.chat.event.ReSyncChatDeliveryEvent;
import restudio.resync.customcontent.ItemStackPreviewMetadata;
import java.io.Writer;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

public class PlayerTrackingModule implements Module, Listener, PlayerTrackingListener, FlowExecutionListener {
    private static final ModuleMetadata METADATA = ModuleMetadata.of("playerTracking", "PlayerTracking", "player_tracking");
    private static final int HURT_TICKS = 10;
    private static final int DEATH_TICKS = 20;
    private static final float HURT_WALK_SPEED = 1.5f;
    private static final LiveKey ROSTER_KEY = new LiveKey(null, "roster");
    private static final LiveSample ROSTER_REQUEST = new LiveSample(0, 0, new byte[0], null, null, 0);
    private final Set<Session> subscribedSessions = ConcurrentHashMap.newKeySet();
    private final Set<Session> legacyBroadSessions = ConcurrentHashMap.newKeySet();
    private final Set<Session> streamSessions = ConcurrentHashMap.newKeySet();
    private final Map<Session, MapWatch> mapSessions = new ConcurrentHashMap<>();
    private final Set<Session> batchSessions = ConcurrentHashMap.newKeySet();
    private final Set<Session> diagnosticSessions = ConcurrentHashMap.newKeySet();
    private final Map<Session, List<PendingFrame>> pendingFrames = new HashMap<>();
    private final Map<Session, LiveStream> liveStreams = new HashMap<>();
    private long liveSampleVersion;
    private int flushTaskId = -1;
    private boolean flushing;
    private long metricsAt;
    private long captureNanos;
    private long capturePeak;
    private long captureCount;
    private long encodeNanos;
    private long encodePeak;
    private long encodeCount;
    private long sentBytes;
    private long sentFrames;
    private final Map<UUID, PlayerDossier> roster = new HashMap<>();
    private LiveSample encodedRoster;
    private static final class MapWatch {
        private final Session session;
        private int interval, tick;
        private long revision;

        private MapWatch(Session session, int interval) {
            this.session = session;
            this.interval = interval;
            tick = Bukkit.getCurrentTick();
        }
    }

    private record MapPosition(UUID world, double x, double y, double z, float yaw, float pitch, float bodyYaw, long revision) {
        MapPosition(Location at, float body, long revision) {
            this(at.getWorld().getUID(), at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch(), body, revision);
        }

        boolean matches(Location at, float body) {
            return x == at.getX() && y == at.getY() && z == at.getZ() && yaw == at.getYaw() && pitch == at.getPitch()
                    && bodyYaw == body && world.equals(at.getWorld().getUID());
        }
    }
    private final Map<UUID, MapPosition> mapLocations = new HashMap<>();
    private long mapRevision;
    private final Location mapSample = new Location(null, 0, 0, 0);
    private long heartbeatAt;
    private final Map<Session, Set<UUID>> watchedPlayers = new ConcurrentHashMap<>();
    private final Map<Session, Map<String, HistoryWatch>> historyWatches = new ConcurrentHashMap<>();
    private final Map<UUID, HistoryCursor> historyCursors = new LinkedHashMap<>(16, 0.75f, true);
    private ThreadPoolExecutor previews;
    private final Map<Session, Map<UUID, VisualLease>> visualWatches = new ConcurrentHashMap<>();
    private final Map<UUID, VisualState> visualStates = new ConcurrentHashMap<>();
    private PlayerSceneEffects sceneEffects;
    private final Map<VisualLease, MapGesture> mapGestures = new LinkedHashMap<>();
    private ChunkModule mapChunks;
    private PlayerRecordingStore recordings;
    private final Set<Session> recordingWatches = ConcurrentHashMap.newKeySet();
    private PlayerRecordingPolicy recordingPolicy;
    private RetraceRuntime history;
    private RetraceInspector inspector;
    private RetraceAccess access;
    private record Grants(List<Retrace.Action> actions, boolean recordings, boolean playback, boolean manageRecordings, boolean liveContainers, boolean mapNotes, boolean playerSections) {}
    private static final class RetraceWatch {
        long revision = -1;
        int offset;
    }
    private final Map<Session, RetraceWatch> retraceWatches = new HashMap<>();
    private final Map<Session, Grants> grants = new HashMap<>();
    private final Map<UUID, PlayerRecordingCapture> captures = new HashMap<>();
    private static final long TERRAIN_QUEUE = Math.clamp(Runtime.getRuntime().maxMemory() / 24, 32L << 20, 96L << 20);
    private final AtomicLong queuedTerrain = new AtomicLong();
    private static final long TERRAIN_NANOS = 1_500_000L;
    private static final int TERRAIN_ROUNDS = 4;
    private final List<PlayerRecordingCapture> landscapeQueue = new ArrayList<>(PlayerRecordingStore.CAPTURES);
    private int landscapeStart;
    private Delivery delivery;
    private final Set<UUID> starting = new HashSet<>();
    private Map<UUID, OpenChest> openChests;
    private int visualTaskId = -1;
    private long visualSequence;
    private long motionSequence;
    private final GsonComponentSerializer visualComponents = GsonComponentSerializer.gson();
    private final PlainTextComponentSerializer visualText = PlainTextComponentSerializer.plainText();
    private PlayerImpersonation impersonation;
    private final PlayerControlAuthorizer controlAuthorizer = new PlayerControlAuthorizer();
    private final Gson gson = new Gson();
    private ModuleContext context;
    private Codec codec;
    private int channelId;
    private PlayerTrackingService trackingService;
    private PlayerSessionLinkService sessionLinkService;
    private FlowExecutor flowExecutor;
    private PaperPlayerDataMutationAdmission playerDataAdmission;
    private final PlayerTrackingPrivacyPolicy privacyPolicy = new PlayerTrackingPrivacyPolicy();
    private final Map<UUID, PendingLive> pendingLiveBroadcasts = new HashMap<>();
    private final Map<UUID, Long> lastLiveBroadcastAt = new ConcurrentHashMap<>();
    private final Map<UUID, Long> stateRevisions = new ConcurrentHashMap<>();
    private final Map<UUID, InventoryState> inventories = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Object>> lastScopedStates = new ConcurrentHashMap<>();
    private int liveStateTaskId = -1;
    private volatile boolean running;
    private volatile long lifecycle;
    private volatile CompletableFuture<Void> drained = CompletableFuture.completedFuture(null);

    @Override
    public ModuleMetadata getMetadata() {
        return METADATA;
    }

    @Override
    public void initialize(ModuleContext context) {
        this.context = context;
        this.codec = context.getCodec();
        this.channelId = context.getChannelMuxer().getChannel(getChannelId()).getNumericId();
        this.trackingService = context.getRequiredService(PlayerTrackingService.class);
        this.sessionLinkService = context.getRequiredService(PlayerSessionLinkService.class);
        this.playerDataAdmission = PaperPlayerDataMutationAdmission.shared();
    }

    @Override
    public void start(ModuleContext context) {
        if (!drained.isDone()) throw new IllegalStateException("Recording Storage Is Still Draining");
        drained.join();
        lifecycle++;
        metricsAt = System.nanoTime();
        captureNanos = capturePeak = captureCount = encodeNanos = encodePeak = encodeCount = sentBytes = sentFrames = 0;
        previews = LivePreview.workers();
        running = true;
        access = new RetraceAccess(context);
        history = new RetraceRuntime(context, access);
        inspector = new RetraceInspector(context, history, id -> {
            PlayerDossier player = roster.get(id);
            return player == null ? history.names.current(id) : player.getPlayerName();
        });
        recordings = new PlayerRecordingStore(context.getPlugin().getDataFolder().toPath().resolve("recordings"),
                Math.min(codec.getMaxEncodedFrameBytes(), codec.getMaxDecompressedPayloadBytes()), history);
        recordingPolicy = new PlayerRecordingPolicy(recordings, this::automaticStart, this::automaticStop);
        ChunkModule chunks = context.getService(ChunkModule.class);
        mapChunks = chunks;
        if (chunks != null) chunks.previewChanges(this::previewChanged, history.enabled() ? history : null);
        impersonation = new PlayerImpersonation(this, context.getPlugin());
        trackingService.addListener(this);
        Bukkit.getPluginManager().registerEvents(this, context.getPlugin());
        attachFlowExecutor(context.getService(FlowExecutor.class));
        for (PlayerDossier dossier : trackingService.getDossiers()) {
            UUID id = parsePlayerId(dossier.getPlayerId());
            if (id != null) roster.put(id, presence(id, dossier.getPlayerName(), false, dossier.getFirstSeenAt(), dossier.getLastSeenAt()));
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            history.observe(player);
            observePresence(player, true);
            track(trackingService.markOnlineAsync(player, "bootstrap"));
        }
        liveStateTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(context.getPlugin(), this::broadcastLivePlayerData, 20L, 20L);
    }

    @Override
    public void stop(ModuleContext context) {
        prepareStop(context);
        drained.join();
    }

    @Override
    public CompletionStage<Void> finishStopAsync(ModuleContext context) {
        return drained;
    }

    @Override
    public void prepareStop(ModuleContext context) {
        if (!running) return;
        running = false;
        mapGestures.clear();
        mapChunks = null;
        visualWatches.values().forEach(watched -> watched.values().forEach(VisualLease::cancel));
        if (previews != null) previews.shutdownNow();
        previews = null;
        if (impersonation != null) impersonation.close();
        lifecycle++;
        if (recordingPolicy != null) recordingPolicy.close();
        recordingPolicy = null;
        for (PlayerRecordingCapture capture : captures.values()) saveRecording(capture, true, null, null);
        captures.clear();
        starting.clear();
        PlayerRecordingStore store = recordings;
        RetraceRuntime runtime = history;
        if (inspector != null) inspector.close();
        inspector = null;
        recordings = null;
        history = null;
        if (store != null) store.beginDrain();
        if (runtime != null) runtime.detach();
        drained = CompletableFuture.runAsync(() -> {
            try {
                if (store != null) store.shutdown();
            } finally {
                if (runtime != null) runtime.close();
            }
        }, task -> Thread.ofVirtual().name("ReSync-Recording-Drain").start(task));
        for (Player player : Bukkit.getOnlinePlayers()) {
            track(trackingService.markOfflineAsync(player.getUniqueId(), player.getName(), "shutdown"));
            sessionLinkService.unlinkPlayer(player.getUniqueId());
        }
        ChunkModule chunks = context.getService(ChunkModule.class);
        if (chunks != null) chunks.previewChanges(null, null);
        trackingService.removeListener(this);
        if (flowExecutor != null) {
            flowExecutor.removeExecutionListener(this);
            flowExecutor = null;
        }
        HandlerList.unregisterAll(this);
        retraceWatches.clear();
        grants.clear();
        subscribedSessions.clear();
        recordingWatches.clear();
        legacyBroadSessions.clear();
        streamSessions.clear();
        mapSessions.clear();
        batchSessions.clear();
        diagnosticSessions.clear();
        pendingFrames.clear();
        liveStreams.clear();
        roster.clear();
        encodedRoster = null;
        mapLocations.clear();
        watchedPlayers.clear();
        historyWatches.clear();
        historyCursors.clear();
        visualWatches.clear();
        refreshEffects();
        openChests = null;
        visualStates.clear();
        if (visualTaskId >= 0) {
            Bukkit.getScheduler().cancelTask(visualTaskId);
            visualTaskId = -1;
        }
        if (liveStateTaskId >= 0) {
            Bukkit.getScheduler().cancelTask(liveStateTaskId);
            liveStateTaskId = -1;
        }
        if (flushTaskId >= 0) Bukkit.getScheduler().cancelTask(flushTaskId);
        flushTaskId = -1;
        pendingLiveBroadcasts.clear();
        lastLiveBroadcastAt.clear();
        stateRevisions.clear();
        inventories.clear();
        lastScopedStates.clear();
    }

    @Override
    public void onTick() {
        if (flowExecutor == null && context != null) {
            attachFlowExecutor(context.getService(FlowExecutor.class));
        }
    }

    private void attachFlowExecutor(FlowExecutor executor) {
        if (executor == null || flowExecutor == executor) {
            return;
        }
        if (flowExecutor != null) {
            flowExecutor.removeExecutionListener(this);
        }
        flowExecutor = executor;
        flowExecutor.addExecutionListener(this);
    }

    @Override
    public void onSubscribe(Session session, SubscribeRequest req) {
        onServer(() -> subscribe(session, req));
    }

    private void subscribe(Session session, SubscribeRequest req) {
        if (!currentSession(session)) return;
        LiveStream previousLive = liveStreams.get(session);
        if (previousLive != null && previousLive.terminal) return;
        subscribedSessions.add(session);
        boolean scoped = isScopedSubscription(req.getData());
        if (scoped) {
            legacyBroadSessions.remove(session);
            watchedPlayers.computeIfAbsent(session, ignored -> ConcurrentHashMap.newKeySet());
            JsonObject payload = gson.fromJson(req.getData(), JsonObject.class);
            LiveStream live = liveStreams.get(session);
            if (versionOne(payload, "liveVersion")) {
                if (live == null) {
                    live = new LiveStream();
                    liveStreams.put(session, live);
                }
                if (watchedPlayers.get(session).size() > 64) {
                    closeLive(session, 1008, "Player Watch Limit Exceeded");
                    return;
                }
                live.active = true;
            } else if (live != null) {
                live.active = false;
                live.pending.clear();
                invalidateBaselines(live);
            }
            if (payload.has("batchVersion") && payload.get("batchVersion").getAsInt() == 1) batchSessions.add(session);
            if (payload.has("diagnosticsVersion") && payload.get("diagnosticsVersion").getAsInt() == 1) {
                diagnosticSessions.removeIf(value -> !value.getConnection().isOpen());
                if (diagnosticSessions.isEmpty()) resetMetrics(System.nanoTime());
                diagnosticSessions.add(session);
            }
            sendCapabilities(session);
            if (payload.has("streamVersion") && payload.get("streamVersion").getAsInt() == 1
                && (!payload.has("roster") || payload.get("roster").getAsBoolean())) {
                streamSessions.add(session);
                sendRoster(session);
            } else {
                streamSessions.remove(session);
            }
        } else {
            LiveStream live = liveStreams.get(session);
            if (live != null) {
                live.active = false;
                live.pending.clear();
                invalidateBaselines(live);
            }
            legacyBroadSessions.add(session);
            sendSnapshot(session);
        }
        handleSubscribeBinding(session, req.getData());
    }

    private boolean isScopedSubscription(String data) {
        if (data == null || data.isBlank()) return false;
        try {
            JsonObject payload = gson.fromJson(data, JsonObject.class);
            return payload != null && payload.has("mode") && "scoped".equalsIgnoreCase(payload.get("mode").getAsString());
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public void onUnsubscribe(Session session, UnsubscribeRequest req) {
        onServer(() -> removeSubscription(session));
    }

    private void removeSubscription(Session session) {
        if (impersonation != null) impersonation.release(session);
        retraceWatches.remove(session);
        if (history != null) history.cancel(session);
        grants.remove(session);
        subscribedSessions.remove(session);
        recordingWatches.remove(session);
        legacyBroadSessions.remove(session);
        streamSessions.remove(session);
        mapSessions.remove(session);
        batchSessions.remove(session);
        diagnosticSessions.remove(session);
        pendingFrames.remove(session);
        LiveStream live = liveStreams.get(session);
        if (live != null) {
            live.active = false;
            live.pending.clear();
            invalidateBaselines(live);
            live.baselineEpochs.clear();
            live.dossiers.clear();
            live.oneShots.clear();
        }
        watchedPlayers.remove(session);
        historyWatches.remove(session);
        if (historyWatches.isEmpty()) historyCursors.clear();
        var removed = visualWatches.remove(session);
        if (removed != null) {
            removed.values().forEach(VisualLease::cancel);
            refreshEffects();
        }
        releaseVisuals();
    }

    @Override
    public void cleanup(Session session) {
        onServer(() -> {
            removeSubscription(session);
            sessionLinkService.unlinkSession(session);
        });
    }

    @Override
    public void cleanupSession(Session session) {
        onServer(() -> {
            removeSubscription(session);
            liveStreams.remove(session);
            sessionLinkService.unlinkSession(session);
        });
    }

    @Override
    public boolean onUnsubscribedData(Session session, DataMessage req) {
        byte[] payload = req.getPayload();
        if (payload == null || payload.length == 0 || payload.length > 512) return false;
        LiveAck ack;
        try {
            ack = liveAck(gson.fromJson(new String(payload, StandardCharsets.UTF_8), JsonObject.class));
        } catch (RuntimeException ignored) {
            return false;
        }
        if (ack == null) return false;
        onServer(() -> acceptLiveAck(session, ack));
        return true;
    }

    @Override
    public void onData(Session session, DataMessage req) {
        long receivedAt = System.currentTimeMillis();
        onServer(() -> acceptData(session, req, receivedAt));
    }

    private void acceptData(Session session, DataMessage req, long receivedAt) {
        if (!currentSession(session)) return;
        if (req.getPayload() != null && req.getPayload().length > 0) {
            try {
                JsonObject payload = gson.fromJson(new String(req.getPayload(), StandardCharsets.UTF_8), JsonObject.class);
                if (payload != null && payload.has("type") && "retrace".equals(payload.get("type").getAsString())) {
                    if (subscribedSessions.contains(session) && history != null) retrace(session, payload);
                    return;
                }
                if (acceptLiveData(session, payload, receivedAt)) return;
                if (payload != null && payload.has("type") && "player_control".equals(payload.get("type").getAsString())
                        && payload.has("action")) {
                    String action = payload.get("action").getAsString();
                    if ("inspectBlockContainer".equals(action)) {
                        if (subscribedSessions.contains(session) && req.getPayload().length <= 2048) inspectBlockContainer(session, payload);
                        return;
                    }
                    if (action.startsWith("impersonate")) {
                        if (subscribedSessions.contains(session) && req.getPayload().length <= 2048) {
                            impersonate(session, gson.fromJson(payload, PlayerImpersonation.Request.class));
                        }
                        return;
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (!subscribedSessions.contains(session)) return;
        if (req.getPayload() == null || req.getPayload().length == 0) {
            sendSnapshot(session);
            return;
        }
        try {
            String json = new String(req.getPayload(), StandardCharsets.UTF_8);
            TrackingRequest request = gson.fromJson(json, TrackingRequest.class);
            if (request == null || request.action == null || request.action.isBlank()) {
                sendSnapshot(session);
                return;
            }
            if ("player_recording".equals(request.type)) {
                handleRecording(session, request);
                return;
            }
            if ("player_control".equalsIgnoreCase(request.type)) {
                handlePlayerControl(session, request);
                return;
            }
            switch (request.action) {
                case "snapshot" -> sendSnapshot(session);
                case "dossier" -> sendDossier(session, request.playerId);
                case "capabilities" -> sendCapabilities(session);
                case "watchRoster" -> { streamSessions.add(session); sendRoster(session); }
                case "unwatchRoster" -> {
                    streamSessions.remove(session);
                    LiveStream live = activeLive(session);
                    if (live != null) live.pending.keySet().removeIf(key -> "roster".equals(key.category()) || "heartbeat".equals(key.category()));
                }
                case "watch" -> watchPlayer(session, request.playerId);
                case "unwatch" -> unwatchPlayer(session, request.playerId);
                case "watchVisuals" -> watchVisuals(session, request.playerId);
                case "previewScene" -> previewScene(session, request);
                case "camera" -> camera(session, request);
                case "unwatchVisuals" -> unwatchVisuals(session, request.playerId);
                case "watchHistory" -> watchHistory(session, request);
                case "unwatchHistory" -> {
                    Map<String, HistoryWatch> watches = historyWatches.get(session);
                    if (watches != null) {
                        watches.remove(request.watchId);
                        if (watches.isEmpty()) historyWatches.remove(session, watches);
                        if (historyWatches.isEmpty()) historyCursors.clear();
                    }
                }
                case "watchMap" -> watchMap(session, Math.clamp(request.movementTicks, 1, 1200));
                case "unwatchMap" -> {
                    mapSessions.remove(session);
                    LiveStream live = activeLive(session);
                    if (live != null) live.pending.keySet().removeIf(key -> "location".equals(key.category())
                        && !watchedPlayers.getOrDefault(session, Set.of()).contains(key.playerId()) && !live.oneShots.containsKey(key.playerId()));
                }
                case "link" -> linkSession(session, request.playerId);
                case "unlink" -> unlinkSession(session, request.playerId);
                default -> sendSnapshot(session);
            }
        } catch (Exception e) {
            Log.warn("PlayerTracking request failed: " + e.getMessage());
        }
    }

    @Override
    public void onUpdate(PlayerTrackingUpdate update) {
        boolean refreshDossier = !Bukkit.isPrimaryThread();
        onServer(() -> broadcast(update, refreshDossier));
    }

    private static void track(CompletionStage<Void> result) {
        result.whenComplete((ignored, failure) -> {
            if (failure != null) Log.warn("Player History Could Not Be Saved: " + failure.getMessage());
        });
    }

    private void onServer(Runnable action) {
        long ticket = lifecycle;
        if (!running || !context.getPlugin().isEnabled()) return;
        if (Bukkit.isPrimaryThread()) action.run();
        else context.scheduleIfEnabled(() -> {
            if (running && ticket == lifecycle) action.run();
        });
    }

    private boolean currentSession(Session session) {
        return session.getConnection().isOpen() && context.getSessionManager().getSession(session.getConnection()) == session;
    }

    @Override
    public void onFlowExecution(FlowGraph graph, String startNodeId, Player player, Event event) {
        if (player == null || graph == null) {
            return;
        }
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("flowId", graph.getId());
        data.put("startNodeId", startNodeId);
        data.put("eventType", event != null ? event.getEventName() : null);
        track(trackingService.recordEventAsync(player.getUniqueId(), player.getName(), getModuleId(), "flow", "execute", data));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        history.observe(player);
        observePresence(player, true);
        track(trackingService.markOnlineAsync(player, "bukkit"));
        track(trackingService.recordEventAsync(player.getUniqueId(), player.getName(), getModuleId(), "state", "join", Map.of()));
        if (hasVisualWatch(player.getUniqueId())) visualStates.put(player.getUniqueId(), new VisualState());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        for (var watched : visualWatches.values()) {
            var lease = watched.get(player.getUniqueId());
            if (lease != null) lease.cancel();
        }
        chestChanged(player, null);
        PlayerRecordingCapture capture = captures.remove(player.getUniqueId());
        if (capture != null) saveRecording(capture, true, null, null);
        observePresence(player, false);
        track(trackingService.recordEventAsync(player.getUniqueId(), player.getName(), getModuleId(), "state", "quit", Map.of()));
        track(trackingService.markOfflineAsync(player.getUniqueId(), player.getName(), "bukkit"));
        sessionLinkService.unlinkPlayer(player.getUniqueId());
        visualStates.remove(player.getUniqueId());
        mapLocations.remove(player.getUniqueId());
        LiveKey location = new LiveKey(player.getUniqueId(), "location");
        for (LiveStream live : liveStreams.values()) {
            if (live.pending.remove(location) != null) live.prepared = null;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerArmSwing(PlayerArmSwingEvent event) {
        sendVisualAction(event.getPlayer(), "swing", event.getHand());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVisualBlockDamage(BlockDamageEvent event) {
        VisualState state = visualStates.get(event.getPlayer().getUniqueId());
        if (state != null) state.breaking = event.getBlock();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVisualBlockDamageAbort(BlockDamageAbortEvent event) {
        endBreaking(event.getPlayer(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVisualBlockBreak(BlockBreakEvent event) {
        mapEdit(event.getPlayer(), event.getBlock());
        endBreaking(event.getPlayer(), event.getBlock());
    }

    private void endBreaking(Player player, Block block) {
        VisualState state = visualStates.get(player.getUniqueId());
        if (state == null || !block.equals(state.breaking)) return;
        state.breaking = null;
        recordAction(player, "breakStop", "main", Map.of());
        for (Map.Entry<Session, Map<UUID, VisualLease>> watch : visualWatches.entrySet()) {
            if (watch.getValue().containsKey(player.getUniqueId())) sendVisual(watch.getKey(), player, "breakStop", "main", Map.of());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerAttack(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player player) sendVisualAction(player, "attack", EquipmentSlot.HAND);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerPlace(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (var replaced : multi.getReplacedBlockStates()) mapEdit(event.getPlayer(), replaced.getBlock());
        } else mapEdit(event.getPlayer(), event.getBlockPlaced());
        sendVisualAction(event.getPlayer(), "place", event.getHand());
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.useInteractedBlock() == Event.Result.DENY && event.useItemInHand() == Event.Result.DENY) return;
        if (event.getClickedBlock() != null) previewChanged(event.getClickedBlock());
        sendVisualAction(event.getPlayer(), "interact", event.getHand());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        sendVisualAction(event.getPlayer(), "interact", event.getHand());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVisualChat(AsyncChatEvent event) {
        if (!running || event.viewers().isEmpty()) return;
        Player player = event.getPlayer();
        recordChat(player, visualText.serialize(event.message()), "");
        long acceptedNanos = System.nanoTime();
        long timestamp = System.currentTimeMillis();
        Component message = event.message();
        ChatRenderer renderer = event.renderer();
        forwardVisualChat(player, acceptedNanos, timestamp, () -> renderer.render(player, player.displayName(), message, player));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVisualChatDelivery(ReSyncChatDeliveryEvent event) {
        if (!running) return;
        String message = event.getMessage();
        recordChat(event.getPlayer(), message == null ? visualText.serialize(event.getComponent()) : message, event.getChannel());
        forwardVisualChat(event.getPlayer(), event.getAcceptedNanos(), event.getTimestamp(), event::getComponent);
    }

    private void recordChat(Player player, String message, String channel) {
        if (!running) return;
        Map<String, Object> data = privacyPolicy.sanitizeChat(message, "", context.getConfig().getPlayerTracking().isCaptureChatText());
        if (channel != null && !channel.isBlank()) data.put("channel", channel);
        track(trackingService.recordEventAsync(player.getUniqueId(), player.getName(), getModuleId(), "chat", "message", data));
    }

    private void forwardVisualChat(Player player, long acceptedNanos, long timestamp, Supplier<Component> message) {
        if (!running) return;
        long generation = lifecycle;
        UUID uuid = player.getUniqueId();
        Map<Session, VisualLease> recipients = new LinkedHashMap<>();
        for (Map.Entry<Session, Map<UUID, VisualLease>> watch : visualWatches.entrySet()) {
            VisualLease lease = watch.getValue().get(uuid);
            if (lease != null && acceptedNanos - lease.startedNanos >= 0 && watch.getKey().getConnection().isOpen()) recipients.put(watch.getKey(), lease);
        }
        if (recipients.isEmpty()) return;
        onServer(() -> {
            if (lifecycle != generation || !player.isOnline() || Bukkit.getPlayer(uuid) != player) return;
            recipients.entrySet().removeIf(entry -> {
                Map<UUID, VisualLease> watched = visualWatches.get(entry.getKey());
                return watched == null || !Objects.equals(watched.get(uuid), entry.getValue()) || !entry.getKey().getConnection().isOpen();
            });
            if (recipients.isEmpty()) return;
            try {
                Component rendered = message.get();
                String component = visualComponent(rendered);
                if (component == null) return;
                String text = visualText.serialize(rendered);
                if (text.length() > 4096) return;
                Map<String, Object> data = Map.of("message", text, "component", component, "timestamp", timestamp);
                for (Session session : recipients.keySet()) sendVisual(session, player, "chat", "main", data);
            } catch (RuntimeException ignored) {
            }
        });
    }

    private String visualComponent(Component component) {
        StringBuilder value = new StringBuilder();
        Writer writer = new Writer() {
            @Override public void write(char[] text, int offset, int length) {
                if (length > 65536 - value.length()) throw new IllegalArgumentException("Chat Component Is Too Large");
                value.append(text, offset, length);
            }
            @Override public void write(String text, int offset, int length) {
                if (length > 65536 - value.length()) throw new IllegalArgumentException("Chat Component Is Too Large");
                value.append(text, offset, offset + length);
            }
            @Override public void write(int character) {
                if (value.length() >= 65536) throw new IllegalArgumentException("Chat Component Is Too Large");
                value.append((char) character);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        visualComponents.serializer().toJson(component, Component.class, writer);
        String result = value.toString();
        return result.getBytes(StandardCharsets.UTF_8).length <= 65536 ? result : null;
    }

    @EventHandler
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        track(trackingService.recordEventAsync(player.getUniqueId(), player.getName(), getModuleId(), "command", "execute",
            privacyPolicy.sanitizeCommand(event.getMessage(), context.getConfig().getPlayerTracking().isCaptureCommandArguments())));
        String message = event.getMessage();
        if (message == null || message.isBlank()) return;
        if (!message.startsWith("/")) message = "/" + message;
        if (message.length() > 4096) message = message.substring(0, 4096);
        Map<String, Object> data = Map.of("message", message, "timestamp", System.currentTimeMillis());
        for (Map.Entry<Session, Map<UUID, VisualLease>> watch : visualWatches.entrySet()) {
            if (watch.getValue().containsKey(player.getUniqueId())) sendVisual(watch.getKey(), player, "command", "main", data);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            scheduleLivePlayerDataBroadcast(player, 1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            scheduleLivePlayerDataBroadcast(player, 1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player) {
            chestChanged(player, null);
            scheduleLivePlayerDataBroadcast(player, 1L);
            if (hasVisualWatch(player.getUniqueId())) {
                VisualState state = visualStates.computeIfAbsent(player.getUniqueId(), ignored -> new VisualState());
                state.pendingContainer = null;
                closeContainer(player, state);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        if (openChests != null) chestChanged(player, chest(player, event.getInventory()));
        if (hasVisualWatch(player.getUniqueId())) {
            VisualState state = visualStates.computeIfAbsent(player.getUniqueId(), ignored -> new VisualState());
            state.pendingContainer = new PendingContainer(player, event.getView(), event.titleOverride(), Bukkit.getCurrentTick() + 1);
            queueFlush();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDropItem(PlayerDropItemEvent event) {
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityPickupItem(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player) {
            scheduleLivePlayerDataBroadcast(player, 1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerSwapHandItems(PlayerSwapHandItemsEvent event) {
        VisualState state = visualStates.get(event.getPlayer().getUniqueId());
        if (state != null && state.breaking != null) endBreaking(event.getPlayer(), state.breaking);
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerItemHeld(PlayerItemHeldEvent event) {
        VisualState state = visualStates.get(event.getPlayer().getUniqueId());
        if (state != null && state.breaking != null) endBreaking(event.getPlayer(), state.breaking);
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerItemConsume(PlayerItemConsumeEvent event) {
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFoodLevelChange(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player) {
            scheduleLivePlayerDataBroadcast(player, 1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player) {
            markHurt(player, event.getFinalDamage());
            scheduleLivePlayerDataBroadcast(player, 1L);
        }
    }

    private void markHurt(Player player, double damage) {
        VisualState state = visualStates.get(player.getUniqueId());
        if (state == null || damage <= 0) return;
        state.hurtTick = Bukkit.getCurrentTick();
        state.walkSpeed = HURT_WALK_SPEED;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityRegainHealth(EntityRegainHealthEvent event) {
        if (event.getEntity() instanceof Player player) {
            scheduleLivePlayerDataBroadcast(player, 1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerExpChange(PlayerExpChangeEvent event) {
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerLevelChange(PlayerLevelChangeEvent event) {
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null || from.getX() == to.getX() && from.getY() == to.getY() && from.getZ() == to.getZ() && from.getYaw() == to.getYaw() && from.getPitch() == to.getPitch()) {
            return;
        }
        if (hasLegacyLiveWatch(event.getPlayer().getUniqueId())) scheduleThrottledLivePlayerDataBroadcast(event.getPlayer(), 500L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        VisualState state = visualStates.get(event.getPlayer().getUniqueId());
        if (state != null) state.resetMotion = true;
        scheduleLivePlayerDataBroadcast(event.getPlayer(), 1L);
    }

    private void handleSubscribeBinding(Session session, String rawData) {
        if (rawData == null || rawData.isBlank()) {
            return;
        }
        try {
            TrackingRequest request = gson.fromJson(rawData, TrackingRequest.class);
            if (request != null && "link".equals(request.action)) {
                linkSession(session, request.playerId);
            }
        } catch (Exception ignored) {
        }
    }

    private void sendSnapshot(Session session) {
        if (activeLive(session) != null || streamSessions.contains(session)) {
            sendRoster(session);
            return;
        }
        List<PlayerDossier> dossiers = new ArrayList<>();
        Set<UUID> included = new HashSet<>();
        for (PlayerDossier dossier : trackingService.getDossiers()) {
            UUID id = parsePlayerId(dossier.getPlayerId());
            if (id != null) {
                included.add(id);
                applyRosterPresence(dossier, roster.get(id));
            }
            dossiers.add(enrichDossier(dossier));
        }
        roster.forEach((id, dossier) -> {
            if (!included.contains(id)) dossiers.add(enrichDossier(dossier.copy()));
        });
        send(session, PlayerTrackingUpdate.snapshot(dossiers));
    }

    private PlayerDossier presence(UUID playerId, String name, boolean online, long firstSeenAt, long lastSeenAt) {
        PlayerDossier value = new PlayerDossier();
        value.setPlayerId(playerId.toString());
        value.setPlayerName(name);
        value.setOnline(online);
        value.setFirstSeenAt(firstSeenAt);
        value.setLastSeenAt(lastSeenAt);
        return value;
    }

    private void sendRoster(Session session) {
        if (activeLive(session) == null) send(session, rosterUpdate());
        else putLive(session, ROSTER_KEY, ROSTER_REQUEST);
    }

    private PlayerTrackingUpdate rosterUpdate() {
        PlayerTrackingUpdate update = PlayerTrackingUpdate.snapshot(List.copyOf(roster.values()));
        update.setType("roster");
        return update;
    }

    private LiveSample rosterSample() {
        if (encodedRoster == null) {
            long sampledAt = System.currentTimeMillis();
            JsonObject payload = gson.toJsonTree(rosterUpdate()).getAsJsonObject();
            payload.addProperty("sampledAt", sampledAt);
            encodedRoster = new LiveSample(++liveSampleVersion, sampledAt, gson.toJson(payload).getBytes(StandardCharsets.UTF_8), null, null, 0);
        }
        return encodedRoster;
    }

    private PlayerDossier location(Player player) {
        Location at = player.getLocation(mapSample);
        float body = player.getBodyYaw();
        if (!mapSessions.isEmpty()) observeMapPosition(player.getUniqueId(), at, body);
        return location(player, at, body);
    }

    private PlayerDossier location(Player player, Location at, float bodyYaw) {
        PlayerDossier value = new PlayerDossier();
        value.setPlayerId(player.getUniqueId().toString());
        value.setPlayerName(player.getName());
        value.setOnline(true);
        PlayerFacetState facet = new PlayerFacetState();
        facet.setFacetId("worldLocation");
        facet.setModuleId(getModuleId());
        facet.setUpdatedAt(System.currentTimeMillis());
        Map<String, Object> position = locationData(at);
        position.put("bodyYaw", bodyYaw);
        facet.setData(position);
        value.getFacets().put("worldLocation", facet);
        return value;
    }

    private void watchMap(Session session, int interval) {
        MapWatch watch = mapSessions.get(session);
        if (watch != null) {
            watch.interval = interval;
            return;
        }
        watch = new MapWatch(session, interval);
        mapSessions.put(session, watch);
        if (activeLive(session) != null) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (mapSessions.get(session) != watch) return;
                sendLocation(session, player);
            }
        } else {
            PlayerTrackingUpdate update = PlayerTrackingUpdate.snapshot(Bukkit.getOnlinePlayers().stream().map(this::location).toList());
            update.setType("locations");
            send(session, update);
        }
        watch.revision = mapRevision;
    }

    private void sendLocation(Session session, Player player) {
        long sampledAt = System.currentTimeMillis();
        PlayerTrackingUpdate update = PlayerTrackingUpdate.delta("location", location(player));
        update.setType("location");
        sendReplaceable(session, player.getUniqueId(), "location", update, sampledAt, null);
    }

    private void sendDossier(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        if (uuid == null) {
            sendSnapshot(session);
            return;
        }
        LiveStream live = activeLive(session);
        if (live != null) {
            boolean watched = watchedPlayers.getOrDefault(session, Set.of()).contains(uuid);
            boolean oneShot = live.oneShots.containsKey(uuid);
            Player player = Bukkit.getPlayer(uuid);
            boolean online = player != null && player.isOnline();
            if (!watched && !oneShot && online) {
                if (live.oneShots.size() >= 64) {
                    closeLive(session, 1008, "Player Read Limit Exceeded");
                    return;
                }
                live.oneShots.put(uuid, 0L);
            }
            if (watched ? live.dossiers.add(uuid) : !oneShot) {
                PlayerDossier dossier = readDossier(uuid);
                if (dossier != null) {
                    dossier.getFacets().remove("playerData");
                    dossier.getFacets().remove("worldLocation");
                    send(session, PlayerTrackingUpdate.delta("dossier", dossier));
                    flushFrames(session);
                }
            }
            if (online) {
                sendLocation(session, player);
                queueCurrentPlayerData(session, uuid);
            }
            return;
        }
        PlayerDossier dossier = readDossier(uuid);
        if (dossier != null) send(session, PlayerTrackingUpdate.delta("dossier", enrichDossier(dossier)));
    }

    private PlayerDossier readDossier(UUID playerId) {
        PlayerDossier dossier = trackingService.getDossier(playerId);
        PlayerDossier current = roster.get(playerId);
        if (dossier == null) return current == null ? null : current.copy();
        applyRosterPresence(dossier, current);
        return dossier;
    }

    private Grants grants(Session session) {
        boolean listed = recordings != null && access.recording(session, "list");
        boolean inspect = access.allows(session, "inspect");
        return new Grants(history == null ? List.of() : history.actions(session), listed, listed && access.recording(session, "page"),
            listed && access.recording(session, "start"), access.liveContainers(session), context.getService(MapNoteHub.class) != null && inspect, inspect);
    }

    private void refreshGrants(Session session) {
        if (!currentSession(session)) return;
        Grants current = grants(session);
        if (!current.equals(grants.get(session))) sendCapabilities(session, current);
    }

    private void sendCapabilities(Session session) {
        sendCapabilities(session, grants(session));
    }

    private void sendCapabilities(Session session, Grants current) {
        LinkedHashMap<String, Object> response = new LinkedHashMap<>();
        response.put("type", "player_control_capabilities");
        response.put("version", 2);
        response.put("provider", "resync");
        response.put("sections", List.of("overview", "activity", "history", "inventory", "enderChest", "effects", "extensions"));
        boolean control = impersonation != null && controlAuthorizer.allows(session, PlayerControl.START) && PlayerImpersonation.available();
        List<String> operations = controlAuthorizer.operations(session);
        response.put("operations", control ? operations : operations.stream().filter(operation -> !"impersonate".equals(operation)).toList());
        response.put("inventoryDrops", true);
        response.put("playerVisuals", true);
        response.put("playerSceneVersion", PlayerSceneView.VERSION);
        if (current.playerSections()) response.put("playerSections", PlayerSections.VERSION);
        response.put("playerSceneMaxAspect", PlayerSceneView.MAX_LIVE_ASPECT);
        response.put("playerSceneLayers", 1);
        response.put("playerMapCadence", 1);
        response.put("playerLandscapeVersion", MapObjects.SLICE_VERSION);
        response.put("playerFirstPersonVersion", 2);
        response.put("playerContainers", true);
        if (current.mapNotes()) response.put("mapNotesVersion", MapNotes.VERSION);
        if (current.liveContainers()) response.put("blockContainerInspectionVersion", 1);
        if (control) {
            response.put("playerImpersonationVersion", PlayerControl.VERSION);
        }
        response.put("playerBatchVersion", 1);
        response.put("playerLiveVersion", 1);
        response.put("playerDiagnosticsVersion", 1);
        response.put("playerHistoryVersion", 1);
        if (current.actions().contains(Retrace.Action.GET_POLICY)) response.put("captureSettingsVersion", CaptureSettings.VERSION);
        if (current.recordings()) {
            response.put("playerRecordingVersion", PlayerRecording.VERSION);
            response.put("playerRecordingServerListVersion", 1);
            response.put("recordingCatalogVersion", 1);
            response.put("playerRecordingManage", current.manageRecordings());
            response.put("playerRecordingPlayback", current.playback());
            if (current.playback()) response.put("playerRecordingFindVersion", 1);
            response.put("playerRecordingSparseVersion", 1);
            response.put("recordingVisibilityVersion", 1);
        }
        Grants previous = grants.put(session, current);
        if (previous != null && previous.mapNotes() && !current.mapNotes()) {
            var notes = context.getService(MapNoteHub.class);
            if (notes != null) notes.disconnect(session);
        }
        if (previous != null && !previous.actions().equals(current.actions())) retraceWatches.remove(session);
        if (!current.actions().isEmpty()) {
            response.put("retraceVersion", Retrace.VERSION);
            response.put("retraceSearch", Retrace.SEARCH_VERSION);
            response.put("retraceHideSpread", true);
            response.put("retraceActions", current.actions().stream().map(Enum::name).toList());
        }
        response.put("playerHistoryScopes", List.of("Global", "Player"));
        sendRaw(session, response);
    }

    private void impersonate(Session session, PlayerImpersonation.Request request) {
        boolean reply = request.requestId != null && !request.requestId.isBlank() && request.requestId.length() <= 128;
        if (!reply && PlayerControl.START.equals(request.action)) return;
        PlayerImpersonation.Result result = impersonation != null && controlAuthorizer.allows(session, request.action)
                ? impersonation.request(session, parsePlayerId(request.playerId), request)
                : PlayerImpersonation.Result.reject("Unauthorized");
        if (!reply) return;
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("type", "player_control_response");
        response.put("version", 2);
        response.put("requestId", request.requestId);
        response.put("action", request.action);
        response.put("success", result.success());
        response.put("reason", result.reason());
        response.putAll(result.data());
        sendRaw(session, response);
        flushFrames(session);
    }

    boolean controlView(Session session, UUID id, String viewId) {
        if (!running || !currentSession(session) || viewId == null || !subscribedSessions.contains(session)) return false;
        VisualLease watch = visualWatches.getOrDefault(session, Map.of()).get(id);
        PlayerPreviewScene view = watch == null ? null : watch.scenes.get(viewId);
        return view != null && view.firstPerson();
    }

    boolean controlContainer(UUID id, InventoryView view, long containerId, int slot) {
        VisualState state = visualStates.get(id);
        ContainerState container = state == null ? null : state.container;
        return container != null && container.id == containerId && container.view == view && slot < container.slots.length;
    }

    void controlFeedback(Session session, Player player, Component line) {
        try {
            String component = visualComponent(line);
            if (component != null) sendVisual(session, player, "chat", "main", Map.of("component", component, "message", ""));
        } catch (IllegalArgumentException ignored) {}
    }

    long controlHands(Player player) {
        syncInventoryRevisionIfChanged(player);
        scheduleLivePlayerDataBroadcast(player, 1L);
        return inventoryRevision(player.getUniqueId());
    }

    long controlClick(Player player) {
        VisualState state = visualStates.get(player.getUniqueId());
        if (state == null) return -1L;
        refreshContainer(player, state);
        return state.containerRevision;
    }

    long controlInventory(Player player) {
        VisualState state = visualStates.computeIfAbsent(player.getUniqueId(), ignored -> new VisualState());
        state.pendingContainer = null;
        openContainer(player, state, player.getOpenInventory(), Component.text("Inventory"));
        return state.container == null ? 0 : state.container.id;
    }

    private void pushHistory(Session session) {
        RetraceWatch watch = retraceWatches.get(session);
        if (watch == null) return;
        if (!history.permitted(session, Retrace.Action.INSPECT)) {
            retraceWatches.remove(session);
            history.cancel(session);
            return;
        }
        history.heartbeat(session, id -> sendPayload(session, Map.of("type", "retrace_progress", "requestId", id)));
        RetraceHistory archive = history.history();
        if (archive == null) return;
        long revision = archive.revision();
        var names = history.names.page(watch.offset);
        if (revision == watch.revision && names.isEmpty()) return;
        sendPayload(session, Map.of("type", "retrace_changed", "revision", Long.toString(revision), "names", names, "offset", watch.offset));
        watch.offset += names.size();
        watch.revision = revision;
    }

    private void retrace(Session session, JsonObject payload) {
        String requestId = payload.get("requestId").getAsString();
        String action = payload.get("action").getAsString();
        RetraceRuntime runtime = history;
        try {
            if (!UUID.fromString(requestId).toString().equalsIgnoreCase(requestId)) throw new IllegalArgumentException();
            if ("cancel".equals(action)) {
                runtime.cancel(session, requestId);
                return;
            }
            boolean jobs = payload.has("search") && payload.get("search").getAsInt() == Retrace.SEARCH_VERSION;
            if (jobs && runtime.permitted(session, Retrace.Action.INSPECT) && !retraceWatches.containsKey(session)) {
                retraceWatches.put(session, new RetraceWatch());
                pushHistory(session);
            }
            String text = payload.has("query") ? payload.get("query").getAsString() : "";
            runtime.request(session, requestId, action, payload.get("data").getAsString(), text, jobs, recordings, data -> {
                if (runtime != history || !currentSession(session) || !subscribedSessions.contains(session)) return;
                refreshGrants(session);
                if (data == null) sendPayload(session, Map.of("type", "retrace", "action", action, "requestId", requestId, "success", false, "error", "Invalid History Request"));
                else sendPayload(session, Map.of("type", "retrace", "action", action, "requestId", requestId, "success", true, "data", data));
            });
        } catch (RuntimeException invalid) {
            sendPayload(session, Map.of("type", "retrace", "action", action, "requestId", requestId, "success", false, "error", "History Request Unavailable"));
        }
    }

    private void inspectBlockContainer(Session session, JsonObject request) {
        JsonElement id = request.get("requestId");
        if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()) return;
        String requestId = id.getAsString();
        if (requestId.isBlank() || requestId.length() > 256) return;
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("type", "player_control_response");
        response.put("version", 2);
        response.put("requestId", requestId);
        response.put("action", "inspectBlockContainer");
        response.put("success", false);
        response.put("status", "denied");
        if (!access.liveContainers(session)) {
            refreshGrants(session);
            sendPayload(session, response);
            return;
        }
        long started = System.nanoTime();
        try {
            LiveBlockContainer.Result result = LiveBlockContainer.read(request);
            response.put("status", result.status());
            LiveBlockContainer.Snapshot snapshot = result.snapshot();
            if (snapshot != null) {
                Map<String, Object> data = new LinkedHashMap<>(containerTitle(snapshot.title()));
                data.put("containerKey", "minecraft:" + snapshot.menu());
                data.put("containerType", snapshot.menu());
                data.put("containerTopSize", snapshot.contents().length);
                data.put("containerSlotCount", snapshot.contents().length);
                data.put("containerRevision", 0);
                data.put("containerItems", itemList(snapshot.contents(), 0));
                if (!snapshot.properties().isEmpty()) data.put("containerProperties", snapshot.properties());
                response.put("data", data);
                response.put("success", true);
                byte[] encoded = gson.toJson(response).getBytes(StandardCharsets.UTF_8);
                if (encoded.length <= Math.min(256 * 1024, Math.min(codec.getMaxEncodedFrameBytes(), codec.getMaxDecompressedPayloadBytes()) - 128)) {
                    sendBytes(session, encoded);
                    return;
                }
                response.put("status", "too_large");
            }
        } catch (RuntimeException unavailable) {
            response.put("status", "unavailable");
        } finally {
            recordEncoding(started);
        }
        response.remove("data");
        response.put("success", false);
        sendPayload(session, response);
    }

    private void recordingResponse(Session session, TrackingRequest request, Map<String, Object> payload, String error) {
        if (session == null || !currentSession(session) || !subscribedSessions.contains(session)) return;
        if (!access.recording(session, request.action)) {
            refreshGrants(session);
            error = "Unauthorized";
        }
        sendPayload(session, recordingReply(request, payload, error));
    }

    private Map<String, Object> recordingReply(TrackingRequest request, Map<String, Object> payload, String error) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("type", "player_recording");
        response.put("action", request.action);
        response.put("requestId", request.requestId);
        response.put("playerId", request.playerId);
        response.put("success", error == null);
        if (error != null) response.put("error", error);
        else response.putAll(payload);
        return response;
    }

    private void captureSettings(Session session, TrackingRequest request) {
        PlayerRecordingStore store = recordings;
        if (history == null || history.settings() == null) {
            recordingResponse(session, request, null, "Capture Settings Unavailable");
            return;
        }
        if ("save_capture_settings".equals(request.action)) {
            try {
                var proposed = CaptureSettings.decode(request.captureSettings);
                history.configure(proposed).whenComplete((saved, failure) -> onServer(() -> {
                    if (store != recordings) return;
                    if (failure != null) {
                        recordingResponse(session, request, null, "Could Not Save Capture Settings");
                        return;
                    }
                    store.configure(saved);
                    if (mapChunks != null) mapChunks.previewChanges(this::previewChanged, history.enabled() ? history : null);
                    for (var capture : List.copyOf(captures.values())) {
                        Player player = Bukkit.getPlayer(capture.target);
                        if (player == null || !canRecord(player) || captures.size() > store.slots()
                                || store.isAutomatic(capture.id) && !store.allows(capture.target)) automaticStop(capture.id, capture.target);
                    }
                    for (Session subscriber : subscribedSessions) refreshGrants(subscriber);
                    recordingResponse(session, request, Map.of("settings", saved.encode()), null);
                }));
            } catch (RuntimeException invalid) {
                recordingResponse(session, request, null, invalid.getMessage() == null ? "Invalid Capture Settings" : invalid.getMessage());
            }
            return;
        }
        UUID id = parsePlayerId(request.playerId);
        history.historyBytes().whenComplete((size, problem) -> {
            if (problem != null) {
                onServer(() -> recordingResponse(session, request, null, "History Storage Unavailable"));
                return;
            }
            store.submit(false, () -> store.summary(size), (summary, error) -> onServer(() -> {
                if (store != recordings) return;
                if (error == null && id != null) summary.put("playerState", recordingState(id));
                recordingResponse(session, request, summary, error);
            }));
        });
    }

    private boolean canRecord(Player player) {
        return !recordings.excluded(player.getUniqueId()) && recordings.includes(player.getWorld().getName());
    }

    private String recordingState(UUID id) {
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline()) return "Offline";
        if (recordings.excluded(id)) return "Excluded";
        if (!recordings.includes(player.getWorld().getName())) return "Outside Selected Worlds";
        if (captures.containsKey(id)) return "Recording";
        return recordingPolicy.reason(id);
    }

    private void publishRecordings() {
        var changes = recordings.changes();
        if (changes == null) return;
        var payload = Map.<String, Object>of("type", "recording_catalog", "revision", Long.toString(changes.revision()),
            "players", changes.players(), "reset", changes.reset(), "finalizing", changes.finalizing());
        for (Session session : recordingWatches) {
            if (currentSession(session) && subscribedSessions.contains(session) && access.recording(session, "list")) sendPayload(session, payload);
            else recordingWatches.remove(session);
        }
    }

    private void handleRecording(Session session, TrackingRequest request) {
        if (request.requestId == null || request.requestId.isBlank() || request.requestId.length() > 128) return;
        if (recordings == null || !access.recording(session, request.action)) {
            recordingResponse(session, request, null, "Unauthorized");
            return;
        }
        if ("capture_settings".equals(request.action) || "save_capture_settings".equals(request.action)) {
            captureSettings(session, request);
            return;
        }
        UUID playerId = parsePlayerId(request.playerId);
        UUID id = parsePlayerId("start".equals(request.action) ? request.requestId : request.recordingId);
        boolean find = "find".equals(request.action);
        boolean narrowed = request.recordingId != null && !request.recordingId.isBlank();
        boolean serverList = "server_list".equals(request.action);
        if ((serverList ? request.playerId != null || request.recordingId != null : playerId == null)
                || id == null && !serverList && !"list".equals(request.action) && !find
                || find && (request.since <= 0 || narrowed && (id == null || !id.toString().equalsIgnoreCase(request.recordingId)))
                || request.page < 0 || request.page > 720
                || request.part < 0 || request.part >= 128) {
            recordingResponse(session, request, null, "Invalid Recording Request");
            return;
        }
        if ("delete".equals(request.action) && (!id.toString().equalsIgnoreCase(request.recordingId)
                || !playerId.toString().equalsIgnoreCase(request.playerId))) {
            recordingResponse(session, request, null, "Invalid Recording Identity");
            return;
        }
        PlayerRecordingStore store = recordings;
        if (request.recordingCatalogVersion == 1 && (serverList || "list".equals(request.action) || find || "open".equals(request.action))) recordingWatches.add(session);
        if (find && request.recordingWorld != null && !history.permitted(session, Retrace.Action.INSPECT)) {
            recordingResponse(session, request, null, "History Inspection Unavailable");
            return;
        }
        PlayerRecordingCapture active = captures.get(playerId);
        if ("status".equals(request.action) && active != null && id.equals(active.id)) {
            var status = store.activeStatus(id, playerId);
            if (status != null) {
                recordingResponse(session, request, Map.of("recording", status), null);
                return;
            }
        }
        if ("start".equals(request.action) && active == null) {
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                recordingResponse(session, request, null, "Player Offline");
                return;
            }
            if (!canRecord(player)) {
                recordingResponse(session, request, null, "Player Excluded Or Outside Selected Worlds");
                return;
            }
            if (captures.size() + starting.size() + recordingPolicy.reserved() >= store.slots() || recordingPolicy.starting(playerId) || !starting.add(playerId)) {
                recordingResponse(session, request, null, "Recording Server Busy");
                return;
            }
            String name = player.getName();
            store.submit(false, () -> store.create(id, playerId, name), (start, error) -> onServer(() -> {
                if (store != recordings) return;
                starting.remove(playerId);
                if (error != null) {
                    recordingResponse(session, request, null, error);
                    return;
                }
                if (start.created()) {
                    try {
                        if (!access.recording(session, request.action) || !subscribedSessions.contains(session)) throw new IllegalStateException("Unauthorized");
                        if (!player.isOnline() || !canRecord(player) || captures.size() >= store.slots() || captures.containsKey(playerId)) throw new IllegalStateException("Player Or Slot Unavailable");
                        beginRecording(id, player);
                    } catch (RuntimeException failure) {
                        captures.remove(playerId);
                        refreshEffects();
                        releaseVisuals();
                        store.submit(true, () -> store.append(id, 0, true, "", 0, 0, List.of()), (ignored, reason) -> {});
                        Log.warn("Player Recording Could Not Start: " + failure.getMessage());
                        recordingResponse(session, request, null, "Recording Could Not Start");
                        return;
                    }
                }
                recordingResponse(session, request, Map.of("recording", start.recording()), null);
            }));
            return;
        }
        if ("stop".equals(request.action) && active != null && id.equals(active.id)) {
            captures.remove(playerId);
            saveRecording(active, true, session, request);
            return;
        }
        if ("page".equals(request.action)) {
            boolean includeCuts = history != null && history.permitted(session, Retrace.Action.INSPECT);
            int frameLimit = session.getConnection().getMaxEncodedFrameBytes();
            store.submit(false, () -> {
                byte[] payload = store.readPagePayload(id, playerId, request.page, request.part, request.baseline, request.packedTerrain,
                    includeCuts, request.recordingVisibilityVersion == 1, request.playerRecordingSparseVersion == 1, frameLimit,
                    request.action, request.requestId, request.playerId);
                DataMessage message = new DataMessage();
                message.setChannel(channelId);
                message.setPayload(payload);
                return codec.encodeBase64Frame(message, channelId);
            }, (frame, error) -> onServer(() -> {
                if (store != recordings || !currentSession(session) || !subscribedSessions.contains(session)) return;
                if (!access.recording(session, request.action) || includeCuts && (history == null || !history.permitted(session, Retrace.Action.INSPECT)))
                    recordingResponse(session, request, null, "Unauthorized");
                else if (error != null) recordingResponse(session, request, null, error);
                else {
                    session.getConnection().getFrameSender().send(frame);
                    sentFrames++;
                    sentBytes += frame.length;
                }
            }));
            return;
        }
        store.submit(false, () -> switch (request.action) {
            case "list", "server_list" -> store.list(playerId, request.page, request.since, request.order, request.recordingSearch, request.recordingFilter);
            case "find" -> store.find(playerId, request.since, id, request.recordingWorld == null ? null :
                new Retrace.Cut(UUID.fromString(request.recordingAuthority), Long.parseLong(request.recordingIncarnation),
                    request.recordingWorld, Long.parseLong(request.recordingTick), Long.parseLong(request.recordingSequence)));
            case "delete" -> store.delete(id, playerId, request.requestId);
            case "start", "stop", "open", "status" -> {
                PlayerRecordingStore.Metadata metadata = store.info(id, playerId, "open".equals(request.action));
                if ("open".equals(request.action) && metadata.pages() == 0) throw new IllegalArgumentException("First Recording Page Is Still Being Saved");
                if ("stop".equals(request.action) && metadata.active()) throw new IllegalArgumentException("Recording Is Starting");
                yield Map.<String, Object>of("recording", metadata);
            }
            default -> throw new IllegalArgumentException("Unknown Recording Request");
        }, (payload, error) -> onServer(() -> {
            if (store == recordings) recordingResponse(session, request, payload,
                find && request.recordingWorld != null && !history.permitted(session, Retrace.Action.INSPECT) ? "Unauthorized" : error);
        }));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void recordingTick(ServerTickEndEvent event) {
        if (running && !mapGestures.isEmpty()) flushMapGestures();
        if (running && !mapSessions.isEmpty()) broadcastMapMovement();
        else if (!mapLocations.isEmpty()) mapLocations.clear();
        if (running && recordingPolicy != null) {
            recordingPolicy.tick(Bukkit.getOnlinePlayers(), () -> recordings.slots() - captures.size() - starting.size(),
                id -> !captures.containsKey(id) && !starting.contains(id));
            if (!recordingWatches.isEmpty()) publishRecordings();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void recordingDeath(PlayerDeathEvent event) {
        if (running && recordingPolicy != null) recordingPolicy.death(event.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void recordingUnload(WorldUnloadEvent event) {
        resetTerrain(event.getWorld());
        if (history != null) history.unloaded(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void recordingLoad(WorldLoadEvent event) {
        if (history != null) history.loaded(event.getWorld());
        resetTerrain(event.getWorld());
    }

    private void resetTerrain(World world) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("World Reset Requires The Server Thread");
        for (var capture : captures.values()) capture.reset(world.getName());
        for (var watched : visualWatches.values()) for (var lease : watched.values()) {
            for (var scene : lease.scenes.values()) if (scene.inWorld(world.getUID())) scene.preview().cancel();
        }
        var chunks = context.getService(ChunkModule.class);
        if (chunks != null) chunks.resetHistory(world.getName());
    }

    public void resetHistory(World world) {
        resetTerrain(world);
        if (history != null && history.enabled()) history.reset(world);
    }

    private void automaticStart(UUID id, UUID target) {
        Player player = Bukkit.getPlayer(target);
        var store = recordings;
        if (running && player != null && player.isOnline() && !captures.containsKey(target) && !starting.contains(target)
                && captures.size() + starting.size() < store.slots() && store.allows(target) && canRecord(player) && store.capturing(id, store.policy())) {
            try {
                beginRecording(id, player);
                return;
            } catch (RuntimeException error) {
                captures.remove(target);
                refreshEffects();
                releaseVisuals();
                Log.warn("Automatic Recording Could Not Start: " + error.getMessage());
            }
        }
        store.gap("Player Unavailable Or Busy");
        store.submit(true, () -> store.append(id, 0, true, "", 0, 0, List.of()), (v, error) -> {});
    }

    private void automaticStop(UUID id, UUID target) {
        PlayerRecordingCapture active = captures.get(target);
        if (active == null || !id.equals(active.id)) return;
        captures.remove(target);
        saveRecording(active, true, null, null);
    }

    private final class Delivery implements Listener {
        @EventHandler(priority = EventPriority.MONITOR)
        public void sent(PlayerChunkLoadEvent event) {
            PlayerRecordingCapture capture = captures.get(event.getPlayer().getUniqueId());
            if (capture != null) capture.delivered(event.getChunk(), true);
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void forgotten(PlayerChunkUnloadEvent event) {
            PlayerRecordingCapture capture = captures.get(event.getPlayer().getUniqueId());
            if (capture != null) capture.delivered(event.getChunk(), false);
        }
    }

    private void beginRecording(UUID id, Player player) {
        UUID target = player.getUniqueId();
        VisualState state = visualStates.computeIfAbsent(target, ignored -> new VisualState());
        refreshContainer(player, state);
        sampleVisualPosition(player, state);
        ensureChests();
        PlayerPreviewScene scene = new PlayerPreviewScene("1", true, true, true, openChests.values(), PlayerSceneView.MAX_ACTORS, true, true);
        scene.camera(0, 0, 0, PlayerSceneView.MAX_ASPECT, PlayerSceneView.EYE_FOV);
        scene.encoder().enableEffects(true, true, false);
        PlayerRecordingCapture capture = new PlayerRecordingCapture(id, target, scene, context.getService(ChunkModule.class), Bukkit.getCurrentTick());
        capture.radius(recordings.radius(id));
        captures.put(target, capture);
        if (sceneEffects == null) sceneEffects = new PlayerSceneEffects();
        refreshEffects();
        ensureVisualTask();
        recordTick(capture, player, state, capture.start, visualPose(player, state));
    }

    private void recordAction(Player player, String action, String hand, Map<String, Object> data) {
        PlayerRecordingCapture capture = captures.get(player.getUniqueId());
        if (capture == null) return;
        var event = visualEvent(player, action, hand, data);
        if (data.containsKey("swing") || "breakStop".equals(action)) capture.gesture(event);
        else capture.event(event);
    }

    private void recordTick(PlayerRecordingCapture capture, Player player, VisualState state, int tick, Map<String, Object> pose) {
        int time = tick - capture.start;
        if (time >= PlayerRecordingCapture.LIMIT || !canRecord(player)) {
            captures.remove(capture.target);
            saveRecording(capture, true, null, null);
            return;
        }
        boolean checkpoint = time % PlayerRecording.PAGE_TICKS == 0;
        if (checkpoint && time != 0) {
            boolean terrainFull = queuedTerrain.get() >= TERRAIN_QUEUE;
            if (recordings.full() || terrainFull) {
                recordings.gap(terrainFull ? "Recording Terrain Queue Full" : "Recording Queue Full");
                captures.remove(capture.target);
                saveRecording(capture, true, null, null);
                return;
            }
            saveRecording(capture, false, null, null);
        }
        int x = (int) Math.floor(state.x) >> 4, z = (int) Math.floor(state.z) >> 4;
        capture.advance(time, state.world, x, z, checkpoint);
        if (time % 5 == 0) capture.playerData(livePlayerData(player));
        if (!pose.equals(capture.pose)) {
            capture.pose = pose;
            capture.event(visualEvent(player, "pose", "main", pose));
        }
        if (checkpoint) {
            if (state.container != null) recordAction(player, "containerOpen", "main", containerSnapshot(state.container, null));
            else recordAction(player, "containerClose", "main", Map.of("containerOpen", false, "containerId", state.containerId, "containerRevision", state.containerRevision));
        }
        capture.frame(capture.scene.record(player, tick, state.motionEpoch, state.x, state.y, state.z));
        capture.landscape(player, state.world, x, z);
    }

    private void saveRecording(PlayerRecordingCapture capture, boolean last, Session session, TrackingRequest request) {
        if (last && running) refreshEffects();
        PlayerRecordingStore store = recordings;
        PlayerRecordingCapture.Page page = capture.drain(last);
        long retained = page.retained();
        queuedTerrain.addAndGet(retained);
        store.save(last, () -> store.append(capture.id, page.duration(), last, page.world(), page.x(), page.z(), page.samples()), (metadata, error) -> {
            queuedTerrain.addAndGet(-retained);
            if (error != null) {
                store.gap(error);
                Log.warn("Player Recording " + capture.id + " Stopped: " + error);
            }
            if (session == null && (last || error == null)) return;
            onServer(() -> {
                if (store != recordings) return;
                if (error != null && captures.remove(capture.target, capture)) refreshEffects();
                if (session != null) recordingResponse(session, request, metadata == null ? null : Map.of("recording", metadata), error);
            });
        });
    }

    private void handlePlayerControl(Session session, TrackingRequest request) {
        if (!controlAuthorizer.allows(session, request.action)) {
            sendControlResponse(session, request, false, "Unauthorized", Map.of());
            return;
        }
        switch (request.action) {
            case "inventoryEdit" -> handleInventoryEdit(session, request);
            case "inventoryEditBatch" -> handleInventoryEdit(session, request);
            case "playerDataSnapshot" -> sendPlayerDataSnapshot(session, request);
            case "inventorySnapshot" -> sendInventorySnapshot(session, request, false);
            case "enderSnapshot" -> sendInventorySnapshot(session, request, true);
            case "gameRulesList" -> sendGameRulesList(session, request);
            case "gameRuleSet" -> setGameRule(session, request);
            case "liveSettingsList" -> sendLiveSettingsList(session, request);
            case "liveSettingSet" -> setLiveSetting(session, request);
            default -> sendControlResponse(session, request, false, "UnsupportedOperation", Map.of());
        }
    }

    private void handleInventoryEdit(Session session, TrackingRequest request) {
        UUID uuid = parsePlayerId(request.playerId);
        List<InventoryEditRequest> edits = inventoryEdits(request);
        List<InventoryEditRequest> drops = request.drops == null ? List.of() : request.drops;
        if (uuid == null || edits.isEmpty() && drops.isEmpty() || edits.size() > 68 || drops.size() > 64) {
            sendControlResponse(session, request, false, "InvalidPlayerOrSlot", Map.of());
            return;
        }
        Player onlinePlayer = Bukkit.getPlayer(uuid);
        if (onlinePlayer == null || !onlinePlayer.isOnline()) {
            sendControlResponse(session, request, false, "PlayerOffline", Map.of());
            return;
        }
        long generation = lifecycle;
        context.scheduleIfEnabled(() -> {
            if (!running || lifecycle != generation || !onlinePlayer.isOnline() || Bukkit.getPlayer(uuid) != onlinePlayer) {
                sendControlResponse(session, request, false, "PlayerOffline", Map.of());
                return;
            }
            World world = onlinePlayer.getWorld();
            try (PaperPlayerDataMutationAdmission.Lease ignored = playerDataAdmission.acquirePdc(
                "player-tracking-inventory-edit:" + uuid, uuid, world.getWorldFolder().toPath())) {
                syncInventoryRevisionIfChanged(onlinePlayer);
                long currentInventoryRevision = inventoryRevision(uuid);
                if (request.baseInventoryRevision < 0L || request.baseInventoryRevision != currentInventoryRevision) {
                    sendControlResponse(session, request, false, "InventoryChanged", Map.of("playerData", livePlayerData(onlinePlayer)));
                    sendLivePlayerData(onlinePlayer, "inventoryChanged");
                    return;
                }
                boolean success = true;
                LinkedHashMap<String, ItemStack> replacements = new LinkedHashMap<>();
                LinkedHashMap<String, ItemStack> previous = new LinkedHashMap<>();
                List<ItemStack> dropItems = new ArrayList<>();
                List<Item> spawned = new ArrayList<>();
                for (InventoryEditRequest edit : edits) {
                    if (edit == null || !isValidInventorySlot(onlinePlayer, edit.slot) || replacements.containsKey(edit.slot)) {
                        success = false;
                        break;
                    }
                    ItemStack replacement = itemFromRequest(edit);
                    if (replacement == null && !requestsAir(edit)) {
                        success = false;
                        break;
                    }
                    replacements.put(edit.slot, replacement);
                    ItemStack current = getInventoryItem(onlinePlayer, edit.slot);
                    previous.put(edit.slot, current != null ? current.clone() : null);
                }
                if (success) {
                    for (InventoryEditRequest drop : drops) {
                        if (drop == null || drop.count <= 0) {
                            success = false;
                            break;
                        }
                        ItemStack item = itemFromRequest(drop);
                        if (item == null || item.getType().isAir() || item.getAmount() != drop.count || item.getAmount() > item.getMaxStackSize()) {
                            success = false;
                            break;
                        }
                        dropItems.add(item);
                    }
                }
                try {
                    if (success) {
                        for (Map.Entry<String, ItemStack> edit : replacements.entrySet()) {
                            if (!applyInventoryEdit(onlinePlayer, edit.getKey(), edit.getValue())) {
                                success = false;
                                break;
                            }
                        }
                    }
                    if (success) {
                        for (ItemStack item : dropItems) {
                            if (!running || lifecycle != generation || !onlinePlayer.isOnline() || Bukkit.getPlayer(uuid) != onlinePlayer || onlinePlayer.getWorld() != world) {
                                success = false;
                                break;
                            }
                            Item entity = world.dropItemNaturally(onlinePlayer.getLocation(), item);
                            spawned.add(entity);
                            entity.setThrower(uuid);
                            entity.setPickupDelay(40);
                            if (!entity.isValid()) {
                                success = false;
                                break;
                            }
                        }
                    }
                } catch (RuntimeException exception) {
                    success = false;
                }
                if (!running || lifecycle != generation || !onlinePlayer.isOnline() || Bukkit.getPlayer(uuid) != onlinePlayer || onlinePlayer.getWorld() != world) success = false;
                if (!success) {
                    for (Item item : spawned) item.remove();
                    for (Map.Entry<String, ItemStack> entry : previous.entrySet()) applyInventoryEdit(onlinePlayer, entry.getKey(), entry.getValue());
                    onlinePlayer.updateInventory();
                    sendControlResponse(session, request, false, "InventoryEditFailed", Map.of("playerData", livePlayerData(onlinePlayer)));
                    sendLivePlayerData(onlinePlayer, "inventoryRollback");
                    return;
                }
                onlinePlayer.updateInventory();
                syncInventoryRevisionIfChanged(onlinePlayer);
                bumpStateRevision(uuid);
                sendControlResponse(session, request, true, "InventoryUpdated", Map.of("playerData", livePlayerData(onlinePlayer)));
                sendLivePlayerData(onlinePlayer, "inventoryEdit");
            } catch (RuntimeException exception) {
                sendControlResponse(session, request, false, "PlayerDataUnavailable", Map.of());
            }
        });
    }

    private boolean isValidInventorySlot(Player player, String slot) {
        if (player == null || slot == null || slot.isBlank()) {
            return false;
        }
        try {
            if (slot.startsWith("enderchest.")) {
                int index = parseSlot(slot, "enderchest.");
                return index >= 0 && index < player.getEnderChest().getSize();
            }
            if (slot.startsWith("hotbar.")) {
                int index = parseSlot(slot, "hotbar.");
                return index >= 0 && index < 9;
            }
            if (slot.startsWith("inventory.")) {
                int index = parseSlot(slot, "inventory.");
                return index >= 0 && index < 27;
            }
            return switch (slot) {
                case "armor.head", "armor.chest", "armor.legs", "armor.feet", "weapon.offhand" -> true;
                default -> false;
            };
        } catch (Exception e) {
            return false;
        }
    }

    private List<InventoryEditRequest> inventoryEdits(TrackingRequest request) {
        if (request.edits != null && !request.edits.isEmpty()) {
            return request.edits;
        }
        if (request.slot == null || request.slot.isBlank()) {
            return List.of();
        }
        InventoryEditRequest edit = new InventoryEditRequest();
        edit.slot = request.slot;
        edit.itemId = request.itemId;
        edit.count = request.count;
        edit.item = request.item;
        return List.of(edit);
    }

    private boolean applyInventoryEdit(Player player, String slot, ItemStack item) {
        try {
            if (slot.startsWith("enderchest.")) {
                player.getEnderChest().setItem(parseSlot(slot, "enderchest."), item);
                return true;
            }
            if (slot.startsWith("hotbar.")) {
                player.getInventory().setItem(parseSlot(slot, "hotbar."), item);
                return true;
            }
            if (slot.startsWith("inventory.")) {
                player.getInventory().setItem(parseSlot(slot, "inventory.") + 9, item);
                return true;
            }
            switch (slot) {
                case "armor.head" -> player.getInventory().setHelmet(item);
                case "armor.chest" -> player.getInventory().setChestplate(item);
                case "armor.legs" -> player.getInventory().setLeggings(item);
                case "armor.feet" -> player.getInventory().setBoots(item);
                case "weapon.offhand" -> player.getInventory().setItemInOffHand(item);
                default -> {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private ItemStack getInventoryItem(Player player, String slot) {
        if (slot.startsWith("enderchest.")) return player.getEnderChest().getItem(parseSlot(slot, "enderchest."));
        if (slot.startsWith("hotbar.")) return player.getInventory().getItem(parseSlot(slot, "hotbar."));
        if (slot.startsWith("inventory.")) return player.getInventory().getItem(parseSlot(slot, "inventory.") + 9);
        return switch (slot) {
            case "armor.head" -> player.getInventory().getHelmet();
            case "armor.chest" -> player.getInventory().getChestplate();
            case "armor.legs" -> player.getInventory().getLeggings();
            case "armor.feet" -> player.getInventory().getBoots();
            case "weapon.offhand" -> player.getInventory().getItemInOffHand();
            default -> null;
        };
    }

    private ItemStack itemFromRequest(InventoryEditRequest edit) {
        if (requestsAir(edit)) return null;
        if (edit.item != null && !edit.item.isEmpty()) {
            try {
                LinkedHashMap<String, Object> serialized = new LinkedHashMap<>(edit.item);
                serialized.remove("encodedItem");
                ItemStack item = ItemStack.deserialize(serialized);
                if (item.getType().isAir() || edit.count > item.getMaxStackSize()) return null;
                item.setAmount(edit.count);
                return item;
            } catch (Exception ignored) {
                return null;
            }
        }
        String itemId = edit.itemId == null || edit.itemId.isBlank() ? "minecraft:air" : edit.itemId;
        int count = Math.max(0, edit.count);
        if (count <= 0 || "minecraft:air".equalsIgnoreCase(itemId)) {
            return null;
        }
        Material material = Material.matchMaterial(itemId);
        if (material == null && itemId.startsWith("minecraft:")) {
            material = Material.matchMaterial(itemId.substring("minecraft:".length()));
        }
        return material == null || count > material.getMaxStackSize() ? null : new ItemStack(material, count);
    }

    private boolean requestsAir(InventoryEditRequest edit) {
        return edit != null && (edit.count <= 0 || "minecraft:air".equalsIgnoreCase(edit.itemId) || "air".equalsIgnoreCase(edit.itemId));
    }

    private int parseSlot(String slot, String prefix) {
        return Integer.parseInt(slot.substring(prefix.length()));
    }

    private void sendPlayerDataSnapshot(Session session, TrackingRequest request) {
        UUID uuid = parsePlayerId(request.playerId);
        context.scheduleIfEnabled(() -> {
            Player player = uuid != null ? Bukkit.getPlayer(uuid) : null;
            if (player == null || !player.isOnline()) {
                sendControlResponse(session, request, false, "PlayerOffline", Map.of());
                return;
            }
            sendControlResponse(session, request, true, "PlayerData", Map.of("playerData", livePlayerData(player)));
        });
    }

    private void sendInventorySnapshot(Session session, TrackingRequest request, boolean ender) {
        UUID uuid = parsePlayerId(request.playerId);
        context.scheduleIfEnabled(() -> {
            Player player = uuid != null ? Bukkit.getPlayer(uuid) : null;
            if (player == null || !player.isOnline()) {
                sendControlResponse(session, request, false, "PlayerOffline", Map.of());
                return;
            }
            Map<String, Object> data = ender
                    ? Map.of("enderChest", itemList(player.getEnderChest().getContents(), 0))
                    : Map.of("inventory", itemList(player.getInventory().getStorageContents(), 0), "armor", armorList(player), "offhand", itemList(new ItemStack[] { player.getInventory().getItemInOffHand() }, -106));
            sendControlResponse(session, request, true, ender ? "EnderSnapshot" : "InventorySnapshot", data);
        });
    }

    private void sendGameRulesList(Session session, TrackingRequest request) {
        World world = resolveWorld(request.worldName);
        if (world == null) {
            sendControlResponse(session, request, false, "WorldUnavailable", Map.of());
            return;
        }
        List<Map<String, Object>> rules = new ArrayList<>();
        for (String name : world.getGameRules()) {
            GameRule<?> rule = GameRule.getByName(name);
            Object value = rule == null ? world.getGameRuleValue(name) : world.getGameRuleValue(rule);
            Class<?> type = rule == null ? String.class : rule.getType();
            rules.add(Map.of("key", name, "value", value == null ? "" : String.valueOf(value), "type", type == Boolean.class ? "boolean" : Number.class.isAssignableFrom(type) ? "integer" : "string"));
        }
        sendControlResponse(session, request, true, "GameRules", Map.of("worldName", world.getName(), "rules", rules));
    }

    private void setGameRule(Session session, TrackingRequest request) {
        World world = resolveWorld(request.worldName);
        if (world == null || request.key == null || request.value == null) {
            sendControlResponse(session, request, false, "InvalidGameRule", Map.of());
            return;
        }
        context.scheduleIfEnabled(() -> {
            boolean success = world.setGameRuleValue(request.key, request.value);
            sendControlResponse(session, request, success, success ? "GameRuleUpdated" : "InvalidGameRule", Map.of());
        });
    }

    private void sendLiveSettingsList(Session session, TrackingRequest request) {
        World world = resolveWorld(request.worldName);
        if (world == null) {
            sendControlResponse(session, request, false, "WorldUnavailable", Map.of());
            return;
        }
        List<Map<String, Object>> settings = List.of(
                Map.of("key", "difficulty", "value", world.getDifficulty().name().toLowerCase(), "type", "string"),
                Map.of("key", "time", "value", String.valueOf(world.getTime()), "type", "integer"),
                Map.of("key", "storm", "value", String.valueOf(world.hasStorm()), "type", "boolean"),
                Map.of("key", "thundering", "value", String.valueOf(world.isThundering()), "type", "boolean")
        );
        sendControlResponse(session, request, true, "LiveSettings", Map.of("worldName", world.getName(), "settings", settings));
    }

    private void setLiveSetting(Session session, TrackingRequest request) {
        World world = resolveWorld(request.worldName);
        if (world == null || request.key == null || request.value == null) {
            sendControlResponse(session, request, false, "InvalidLiveSetting", Map.of());
            return;
        }
        context.scheduleIfEnabled(() -> {
            boolean success = true;
            try {
                switch (request.key) {
                    case "time" -> world.setTime(Long.parseLong(request.value));
                    case "storm" -> world.setStorm(Boolean.parseBoolean(request.value));
                    case "thundering" -> world.setThundering(Boolean.parseBoolean(request.value));
                    case "difficulty" -> world.setDifficulty(Difficulty.valueOf(request.value.toUpperCase()));
                    default -> success = false;
                }
            } catch (Exception e) {
                success = false;
            }
            sendControlResponse(session, request, success, success ? "LiveSettingUpdated" : "InvalidLiveSetting", Map.of());
        });
    }

    private World resolveWorld(String worldName) {
        if (worldName != null && !worldName.isBlank()) {
            World world = Bukkit.getWorld(worldName);
            if (world != null) return world;
        }
        return Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().getFirst();
    }

    private PlayerDossier enrichDossier(PlayerDossier dossier) {
        if (dossier == null || dossier.getPlayerId() == null) {
            return dossier;
        }
        UUID uuid = parsePlayerId(dossier.getPlayerId());
        if (uuid == null) {
            return dossier;
        }
        Player player = Bukkit.getPlayer(uuid);
        if (player == null || !dossier.isOnline() || !player.isOnline()) {
            return dossier;
        }
        PlayerFacetState facet = new PlayerFacetState();
        facet.setFacetId("playerData");
        facet.setModuleId(getModuleId());
        facet.setUpdatedAt(System.currentTimeMillis());
        facet.setData(livePlayerData(player));
        dossier.getFacets().put("playerData", facet);
        return dossier;
    }

    private Map<String, Object> livePlayerData(Player player) {
        return livePlayerData(player, true);
    }

    private Map<String, Object> livePlayerData(Player player, boolean includeInventory) {
        long started = System.nanoTime();
        syncInventoryRevisionIfChanged(player);
        InventoryState inventory = inventories.get(player.getUniqueId());
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("health", player.getHealth());
        data.put("absorption", player.getAbsorptionAmount());
        data.put("food", player.getFoodLevel());
        data.put("saturation", player.getSaturation());
        data.put("experienceLevel", player.getLevel());
        data.put("experienceProgress", player.getExp());
        data.put("totalExperience", player.getTotalExperience());
        data.put("gameMode", player.getGameMode().name().toLowerCase());
        data.put("flying", player.isFlying());
        data.put("fallFlying", player.isGliding());
        data.put("stateRevision", stateRevision(player.getUniqueId()));
        data.put("inventoryRevision", inventoryRevision(player.getUniqueId()));
        data.put("selectedSlot", player.getInventory().getHeldItemSlot());
        data.put("location", locationData(player.getLocation()));
        if (includeInventory) {
            data.put("inventory", inventory.storage.items);
            data.put("armor", inventory.armor.items);
            data.put("offhand", inventory.offhand.items);
            data.put("enderChest", inventory.ender.items);
        }
        data.put("effects", player.getActivePotionEffects().stream().map(effect -> {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("id", effect.getType().getKey().toString());
            out.put("amplifier", effect.getAmplifier());
            out.put("duration", effect.getDuration());
            out.put("ambient", effect.isAmbient());
            out.put("showParticles", effect.hasParticles());
            out.put("showIcon", effect.hasIcon());
            return out;
        }).toList());
        data.put("attributes", attributes(player));
        recordCapture(started);
        return data;
    }

    private Map<String, Object> locationData(Location location) {
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("x", location.getX());
        data.put("y", location.getY());
        data.put("z", location.getZ());
        data.put("yaw", location.getYaw());
        data.put("pitch", location.getPitch());
        data.put("dimension", location.getWorld() != null ? location.getWorld().getName() : "");
        return data;
    }

    private List<Map<String, Object>> armorList(Player player) {
        List<Map<String, Object>> items = new ArrayList<>();
        ItemStack[] armor = player.getInventory().getArmorContents();
        for (int i = 0; i < armor.length; i++) {
            Map<String, Object> item = itemData(armor[i], 100 + i);
            if (!item.isEmpty()) {
                items.add(item);
            }
        }
        return items;
    }

    private List<Map<String, Object>> itemList(ItemStack[] contents, int slotOffset) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (contents == null) {
            return items;
        }
        for (int i = 0; i < contents.length; i++) {
            int slot = slotOffset == -106 ? -106 : i + slotOffset;
            Map<String, Object> item = itemData(contents[i], slot);
            if (!item.isEmpty()) {
                items.add(item);
            }
        }
        return items;
    }

    private Map<String, Object> itemData(ItemStack item, int slot) {
        if (item == null || item.getType().isAir()) {
            return Map.of();
        }
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("id", item.getType().getKey().toString());
        data.put("count", item.getAmount());
        data.put("slot", slot);
        data.put("tag", new LinkedHashMap<>(item.serialize()));
        data.put("maxStackSize", item.getMaxStackSize());
        Map<String, Object> visual = ItemStackPreviewMetadata.fromStack(item);
        String action = visualUseAction(item);
        if (!"ITEM".equals(action) && !("CROSSBOW_CHARGE".equals(action) && charged(item))) {
            visual.put("useAction", action);
            Consumable consumable = item.getData(DataComponentTypes.CONSUMABLE);
            if (consumable != null) visual.put("useTicks", Math.max(1, Math.round(consumable.consumeSeconds() * 20)));
        }
        data.put("visual", visual);
        return data;
    }

    private List<Map<String, Object>> attributes(Player player) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Attribute attribute : Attribute.values()) {
            AttributeInstance instance = player.getAttribute(attribute);
            if (instance == null) {
                continue;
            }
            LinkedHashMap<String, Object> data = new LinkedHashMap<>();
            data.put("id", attribute.getKey().toString());
            data.put("base", instance.getBaseValue());
            data.put("value", instance.getValue());
            out.add(data);
        }
        return out;
    }

    private void sendControlResult(Session session, String action, boolean success, String reason) {
        LinkedHashMap<String, Object> response = new LinkedHashMap<>();
        response.put("type", "player_control_result");
        response.put("version", 1);
        response.put("action", action);
        response.put("success", success);
        response.put("reason", reason);
        sendRaw(session, response);
    }

    private void sendControlResponse(Session session, TrackingRequest request, boolean success, String reason, Map<String, Object> payload) {
        LinkedHashMap<String, Object> response = new LinkedHashMap<>();
        response.put("type", "player_control_response");
        response.put("version", 2);
        response.put("requestId", request.requestId);
        response.put("action", request.action);
        response.put("success", success);
        response.put("reason", reason);
        if (payload != null) {
            response.putAll(payload);
        }
        UUID playerId = parsePlayerId(request.playerId);
        discardLiveState(session, playerId);
        sendRaw(session, response);
        flushFrames(session);
        refreshLiveState(session, playerId);
    }

    private void linkSession(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        if (uuid != null && uuid.equals(sessionLinkService.getLinkedPlayer(session))) {
            sessionLinkService.link(uuid, session);
        }
    }

    private void unlinkSession(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        if (uuid != null) {
            sessionLinkService.unlinkPlayer(uuid);
        } else {
            sessionLinkService.unlinkSession(session);
        }
    }

    private UUID parsePlayerId(String playerId) {
        if (playerId == null || playerId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(playerId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void watchHistory(Session session, TrackingRequest request) {
        if (request.historyVersion != PlayerHistoryFeed.VERSION || request.watchId == null) return;
        try {
            if (!UUID.fromString(request.watchId).toString().equals(request.watchId)) return;
            UUID player = request.playerId == null || request.playerId.isBlank() ? null : UUID.fromString(request.playerId);
            if (!PlayerHistoryFeed.scope(player).equals(request.scope)) return;
            Set<String> categories = PlayerHistoryFeed.categories(request.categories);
            Map<String, HistoryWatch> watches = historyWatches.computeIfAbsent(session, ignored -> new LinkedHashMap<>());
            if (watches.size() >= PlayerHistoryFeed.MAX_WATCHES && !watches.containsKey(request.watchId)) return;
            HistoryWatch watch = new HistoryWatch(request.watchId, player, categories, System.currentTimeMillis());
            watches.put(request.watchId, watch);
            long ticket = lifecycle;
            trackingService.historyReady().whenComplete((ignored, failure) -> onServer(() -> {
                if (ticket != lifecycle || !currentSession(session) || historyWatches.getOrDefault(session, Map.of()).get(watch.id) != watch) return;
                sendRaw(session, Map.of("type", "player_history_reset", "version", PlayerHistoryFeed.VERSION,
                        "watchId", watch.id, "scope", PlayerHistoryFeed.scope(player), "ready", failure == null));
                flushFrames(session);
                if (failure != null) Log.warn("History Archive Is Pending: " + failure.getMessage());
            }));
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void broadcastHistory(UUID playerId, PlayerDossier dossier, String reason) {
        if (historyWatches.isEmpty() || reason == null || reason.startsWith("facet:") || reason.startsWith("facetRemoved:")) return;
        HistoryCursor cursor = historyCursors.get(playerId);
        if (cursor == null) {
            if (historyCursors.size() >= 10000) historyCursors.remove(historyCursors.keySet().iterator().next());
            cursor = new HistoryCursor();
            historyCursors.put(playerId, cursor);
        }
        List<PlayerEventRecord> admitted = new ArrayList<>();
        for (PlayerEventRecord event : dossier.getRecentEvents()) {
            if (!cursor.events.contains(event.getEventId())) admitted.add(event.copy());
            cursor.events.add(event.getEventId());
        }
        while (cursor.events.size() > 500) cursor.events.remove(cursor.events.iterator().next());
        PlayerSessionRecord active = dossier.getActiveSession();
        PlayerSessionRecord completed = dossier.getSessions().isEmpty() ? null : dossier.getSessions().getFirst();
        String stamp = (active == null ? "" : active.getSessionId() + ":" + active.getStartedAt()) + "|"
                + (completed == null ? "" : completed.getSessionId() + ":" + completed.getEndedAt());
        boolean sessionChanged = (active != null || completed != null) && !stamp.equals(cursor.session) && dossier.getLastSeenAt() >= cursor.observedAt;
        if (sessionChanged) cursor.session = stamp;
        cursor.observedAt = Math.max(cursor.observedAt, dossier.getLastSeenAt());
        for (Map.Entry<Session, Map<String, HistoryWatch>> entry : historyWatches.entrySet()) {
            Session session = entry.getKey();
            if (!currentSession(session)) continue;
            for (HistoryWatch watch : entry.getValue().values()) {
                if (watch.player != null && !watch.player.equals(playerId)) continue;
                List<PlayerEventRecord> events = admitted.stream().filter(event -> event.getTimestamp() >= watch.startedAt
                        && PlayerHistoryFeed.includes(watch.categories, event.getCategory())).toList();
                boolean sessions = sessionChanged && PlayerHistoryFeed.includes(watch.categories, "sessions");
                if (events.isEmpty() && !sessions) continue;
                LinkedHashMap<String, Object> history = new LinkedHashMap<>();
                history.put("playerId", playerId.toString());
                history.put("playerName", dossier.getPlayerName());
                history.put("firstSeenAt", dossier.getFirstSeenAt());
                history.put("lastSeenAt", dossier.getLastSeenAt());
                history.put("totalPlayTimeMs", dossier.getTotalPlayTimeMs());
                history.put("recentEvents", List.copyOf(events));
                if (sessions) {
                    history.put("activeSession", active == null ? null : active.copy());
                    history.put("sessions", completed == null ? List.of() : List.of(completed.copy()));
                }
                LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
                payload.put("type", "player_history");
                payload.put("version", PlayerHistoryFeed.VERSION);
                payload.put("watchId", watch.id);
                payload.put("scope", PlayerHistoryFeed.scope(watch.player));
                payload.put("reason", reason);
                payload.put("playerId", playerId.toString());
                payload.put("sessionChanged", sessions);
                payload.put("dossier", history);
                sendRaw(session, payload);
                flushFrames(session);
            }
        }
    }

    private static final class HistoryWatch {
        private final String id;
        private final UUID player;
        private final Set<String> categories;
        private final long startedAt;

        private HistoryWatch(String id, UUID player, Set<String> categories, long startedAt) {
            this.id = id;
            this.player = player;
            this.categories = categories;
            this.startedAt = startedAt;
        }
    }

    private static final class HistoryCursor {
        private final Set<String> events = new LinkedHashSet<>();
        private String session = "";
        private long observedAt;
    }

    private void observePresence(Player player, boolean online) {
        UUID id = player.getUniqueId();
        PlayerDossier previous = roster.get(id);
        String name = player.getName();
        if (previous != null && previous.isOnline() == online && Objects.equals(previous.getPlayerName(), name)) return;
        long now = System.currentTimeMillis();
        long firstSeen = previous == null || previous.getFirstSeenAt() <= 0 ? now : previous.getFirstSeenAt();
        publishPresence(id, presence(id, name, online, firstSeen, now), online ? "playerOnline" : "playerOffline");
    }

    private void publishPresence(UUID id, PlayerDossier value, String reason) {
        roster.put(id, value);
        encodedRoster = null;
        if (streamSessions.isEmpty()) return;
        PlayerTrackingUpdate change = PlayerTrackingUpdate.delta(reason, value);
        change.setType("presence");
        for (Session session : streamSessions) send(session, change);
    }

    private static void applyRosterPresence(PlayerDossier dossier, PlayerDossier current) {
        dossier.setOnline(current != null && current.isOnline());
        if (current != null) dossier.setPlayerName(current.getPlayerName());
    }

    private void broadcast(PlayerTrackingUpdate update, boolean refreshDossier) {
        if (update == null || update.getDossier() == null) return;
        UUID playerId = parsePlayerId(update.getPlayerId());
        if (playerId == null) return;
        PlayerDossier dossier = update.getDossier();
        broadcastHistory(playerId, dossier, update.getReason());
        PlayerDossier current = roster.get(playerId);
        if (current == null) {
            current = presence(playerId, dossier.getPlayerName(), false, dossier.getFirstSeenAt(), dossier.getLastSeenAt());
            publishPresence(playerId, current, update.getReason());
        }
        PlayerTrackingUpdate published = null;
        for (Session session : subscribedSessions) {
            Set<UUID> watched = watchedPlayers.get(session);
            LiveStream live = activeLive(session);
            boolean oneShotOffline = live != null && !current.isOnline() && live.oneShots.containsKey(playerId);
            if (!legacyBroadSessions.contains(session) && !oneShotOffline && (watched == null || !watched.contains(playerId))) continue;
            if (published == null) {
                if (refreshDossier) dossier = readDossier(playerId);
                else if (dossier.isOnline() != current.isOnline() || !Objects.equals(dossier.getPlayerName(), current.getPlayerName())) {
                    dossier = dossier.copy();
                    applyRosterPresence(dossier, current);
                }
                published = PlayerTrackingUpdate.delta(update.getReason(), dossier);
            }
            if (live == null) {
                send(session, published);
            } else {
                discardLiveState(session, playerId);
                PlayerDossier history = dossier.copy();
                history.getFacets().remove("playerData");
                history.getFacets().remove("worldLocation");
                send(session, PlayerTrackingUpdate.delta(update.getReason(), history));
                flushFrames(session);
                if (!dossier.isOnline()) {
                    live.oneShots.remove(playerId);
                    invalidateBaseline(live, playerId);
                    if (watched == null || !watched.contains(playerId)) live.baselineEpochs.remove(playerId);
                }
                refreshLiveState(session, playerId);
            }
        }
    }

    private MapPosition observeMapPosition(UUID id, Location at, float bodyYaw) {
        MapPosition position = mapLocations.get(id);
        if (position == null || !position.matches(at, bodyYaw)) {
            position = new MapPosition(at, bodyYaw, ++mapRevision);
            mapLocations.put(id, position);
        }
        return position;
    }

    private void broadcastMapMovement() {
        int tick = Bukkit.getCurrentTick();
        List<MapWatch> due = null;
        long oldest = Long.MAX_VALUE;
        for (var watch : mapSessions.values()) {
            if (tick - watch.tick < watch.interval || !watch.session.getConnection().isOpen()) continue;
            if (due == null) due = new ArrayList<>();
            due.add(watch);
            oldest = Math.min(oldest, watch.revision);
        }
        if (due == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            Location at = player.getLocation(mapSample);
            float bodyYaw = player.getBodyYaw();
            MapPosition position = observeMapPosition(id, at, bodyYaw);
            if (position.revision <= oldest) continue;
            long sampledAt = System.currentTimeMillis();
            PlayerTrackingUpdate change = PlayerTrackingUpdate.delta("location", location(player, at, bodyYaw));
            change.setType("location");
            LiveSample sample = null;
            for (MapWatch watch : due) {
                if (position.revision <= watch.revision || mapSessions.get(watch.session) != watch) continue;
                if (activeLive(watch.session) == null) sendRaw(watch.session, change);
                else {
                    if (sample == null) sample = liveSample(change, sampledAt, null);
                    putLive(watch.session, new LiveKey(id, "location"), sample);
                }
            }
        }
        for (MapWatch watch : due) {
            watch.revision = mapRevision;
            watch.tick = tick;
        }
    }

    private void broadcastLivePlayerData() {
        if (history != null) for (Session session : subscribedSessions) {
            refreshGrants(session);
            pushHistory(session);
        }
        if (subscribedSessions.isEmpty()) {
            return;
        }
        for (Session session : new ArrayList<>(subscribedSessions)) if (!session.getConnection().isOpen()) {
            removeSubscription(session);
        }
        long now = System.currentTimeMillis();
        if (now >= heartbeatAt) {
            heartbeatAt = now + 5000;
            PlayerTrackingUpdate heartbeat = new PlayerTrackingUpdate();
            heartbeat.setType("heartbeat");
            for (Session session : streamSessions) sendReplaceable(session, null, "heartbeat", heartbeat, now, null);
            publishMetrics();
        }
        for (var entry : watchedPlayers.entrySet()) {
            Session session = entry.getKey();
            if (mapSessions.containsKey(session) || activeLive(session) == null) continue;
            for (UUID id : entry.getValue()) {
                Player player = Bukkit.getPlayer(id);
                if (player != null && player.isOnline()) sendLocation(session, player);
            }
        }
        Set<UUID> legacyTargets = ConcurrentHashMap.newKeySet();
        if (!legacyBroadSessions.isEmpty()) Bukkit.getOnlinePlayers().forEach(player -> legacyTargets.add(player.getUniqueId()));
        for (UUID playerId : legacyTargets) {
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) continue;
            sendLivePlayerData(player, "livePlayerData");
        }
        Set<UUID> scopedTargets = ConcurrentHashMap.newKeySet();
        for (Set<UUID> watched : watchedPlayers.values()) scopedTargets.addAll(watched);
        scopedTargets.removeAll(legacyTargets);
        for (UUID playerId : scopedTargets) {
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) continue;
            long sampledAt = System.currentTimeMillis();
            Map<String, Object> data = livePlayerData(player, hasLegacyLiveWatch(playerId));
            boolean changed = !Objects.equals(lastScopedStates.get(playerId), data);
            if (!changed && !hasNegotiatedWatch(playerId)) continue;
            if (changed) data.put("stateRevision", bumpStateRevision(playerId));
            sendLivePlayerData(player, "livePlayerData", data, sampledAt);
        }
    }

    private void scheduleThrottledLivePlayerDataBroadcast(Player player, long throttleMs) {
        if (player == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastLiveBroadcastAt.get(player.getUniqueId());
        if (last != null && now - last < throttleMs) {
            return;
        }
        lastLiveBroadcastAt.put(player.getUniqueId(), now);
        scheduleLivePlayerDataBroadcast(player, 1L);
    }

    private void scheduleLivePlayerDataBroadcast(Player player, long delayTicks) {
        if (player == null || !hasLiveWatch(player.getUniqueId())) {
            return;
        }
        UUID uuid = player.getUniqueId();
        int due = Bukkit.getCurrentTick() + (int) Math.clamp(delayTicks, 1, 20);
        pendingLiveBroadcasts.merge(uuid, new PendingLive(player, due), (previous, next) -> previous.player() == next.player() && previous.tick() <= next.tick() ? previous : next);
        queueFlush();
    }

    private void queueFlush() {
        if (!running || flushing || flushTaskId >= 0) return;
        long generation = lifecycle;
        flushTaskId = Bukkit.getScheduler().scheduleSyncDelayedTask(context.getPlugin(), () -> {
            if (!running || lifecycle != generation) return;
            flushTaskId = -1;
            flushing = true;
            try {
                int tick = Bukkit.getCurrentTick();
                for (Map.Entry<UUID, PendingLive> entry : new ArrayList<>(pendingLiveBroadcasts.entrySet())) {
                    if (entry.getValue().tick() > tick) continue;
                    pendingLiveBroadcasts.remove(entry.getKey());
                    Player player = Bukkit.getPlayer(entry.getKey());
                    if (player != entry.getValue().player() || !player.isOnline() || !hasLiveWatch(entry.getKey())) continue;
                    long sampledAt = System.currentTimeMillis();
                    Map<String, Object> data = livePlayerData(player, hasLegacyLiveWatch(entry.getKey()));
                    if (Objects.equals(lastScopedStates.get(entry.getKey()), data)) continue;
                    data.put("stateRevision", bumpStateRevision(entry.getKey()));
                    lastLiveBroadcastAt.put(entry.getKey(), System.currentTimeMillis());
                    sendLivePlayerData(player, "livePlayerData", data, sampledAt);
                }
                for (Map.Entry<UUID, VisualState> entry : visualStates.entrySet()) {
                    if (entry.getValue().pendingContainer == null) continue;
                    Player player = Bukkit.getPlayer(entry.getKey());
                    if (player != null && player.isOnline() && hasVisualWatch(entry.getKey())) refreshContainer(player, entry.getValue());
                }
                for (Session session : new ArrayList<>(pendingFrames.keySet())) flushFrames(session);
                for (Session session : new ArrayList<>(liveStreams.keySet())) flushLive(session);
            } finally {
                flushing = false;
                if (!pendingLiveBroadcasts.isEmpty() || !pendingFrames.isEmpty() || hasLiveCredit()) queueFlush();
            }
        }, 1L);
    }

    private long stateRevision(UUID uuid) {
        return uuid == null ? 0L : stateRevisions.getOrDefault(uuid, 0L);
    }

    private long inventoryRevision(UUID uuid) {
        InventoryState inventory = uuid == null ? null : inventories.get(uuid);
        return inventory == null ? 0L : inventory.revision();
    }

    private long bumpStateRevision(UUID uuid) {
        return uuid == null ? 0L : stateRevisions.merge(uuid, 1L, Long::sum);
    }

    private void syncInventoryRevisionIfChanged(Player player) {
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        InventoryState previous = inventories.get(uuid);
        ItemState storage = captureItems(previous == null ? null : previous.storage, player.getInventory().getStorageContents(), 0);
        ItemState armor = captureItems(previous == null ? null : previous.armor, player.getInventory().getArmorContents(), 100);
        ItemState offhand = captureItems(previous == null ? null : previous.offhand, new ItemStack[]{player.getInventory().getItemInOffHand()}, -106);
        ItemState ender = captureItems(previous == null ? null : previous.ender, player.getEnderChest().getContents(), 0);
        if (previous != null && previous.storage == storage && previous.armor == armor && previous.offhand == offhand && previous.ender == ender) return;
        long revision = previous == null ? 0L : Math.addExact(previous.revision(), 1L);
        String encoded = gson.toJson(Map.of("inventory", storage.items, "armor", armor.items, "offhand", offhand.items, "enderChest", ender.items));
        InventoryState current = new InventoryState(storage, armor, offhand, ender, revision,
            encoded.substring(1, encoded.length() - 1).getBytes(StandardCharsets.UTF_8));
        inventories.put(uuid, current);
    }

    private ItemState captureItems(ItemState previous, ItemStack[] contents, int offset) {
        boolean fresh = previous == null || previous.slots.length != contents.length;
        ItemStack[] slots = fresh ? new ItemStack[contents.length] : null;
        List<Map<String, Object>> encoded = fresh ? new ArrayList<>() : null;
        if (fresh) for (int index = 0; index < contents.length; index++) encoded.add(Map.of());
        for (int index = 0; index < contents.length; index++) {
            ItemStack item = containerItem(contents[index]);
            if (Objects.equals(item, fresh ? null : previous.slots[index])) continue;
            if (slots == null) {
                slots = previous.slots.clone();
                encoded = new ArrayList<>(previous.encoded);
            }
            ItemStack copy = item == null ? null : item.clone();
            Map<String, Object> data = itemData(copy, offset == -106 ? -106 : index + offset);
            slots[index] = copy;
            encoded.set(index, data);
        }
        return slots == null ? previous : new ItemState(slots, List.copyOf(encoded), encoded.stream().filter(item -> !item.isEmpty()).toList());
    }

    private void sendLivePlayerData(Player player, String reason) {
        if (player == null || !hasLiveWatch(player.getUniqueId())) return;
        long sampledAt = System.currentTimeMillis();
        sendLivePlayerData(player, reason, livePlayerData(player, hasLegacyLiveWatch(player.getUniqueId())), sampledAt);
    }

    private void sendLivePlayerData(Player player, String reason, Map<String, Object> data, long sampledAt) {
        if (player == null || !hasLiveWatch(player.getUniqueId())) {
            return;
        }
        UUID uuid = player.getUniqueId();
        lastScopedStates.put(uuid, data);
        PlayerDossier legacy = null;
        for (Session session : subscribedSessions) {
            Set<UUID> watched = watchedPlayers.get(session);
            if (!legacyBroadSessions.contains(session) && (watched == null || !watched.contains(uuid))) continue;
            if (activeLive(session) != null) {
                queuePlayerData(session, player, reason, data, sampledAt);
            } else {
                if (legacy == null) {
                    legacy = trackingService.getDossier(uuid);
                    if (legacy == null) continue;
                    legacy.getFacets().put("playerData", playerFacet(data, sampledAt));
                }
                send(session, PlayerTrackingUpdate.delta(reason, legacy));
            }
        }
    }

    private PlayerFacetState playerFacet(Map<String, Object> data, long sampledAt) {
        PlayerFacetState facet = new PlayerFacetState();
        facet.setFacetId("playerData");
        facet.setModuleId(getModuleId());
        facet.setUpdatedAt(sampledAt);
        facet.setData(data);
        return facet;
    }

    private boolean hasNegotiatedWatch(UUID playerId) {
        for (Map.Entry<Session, Set<UUID>> watched : watchedPlayers.entrySet()) {
            if (activeLive(watched.getKey()) != null && watched.getValue().contains(playerId)) return true;
        }
        return false;
    }

    private boolean hasLegacyLiveWatch(UUID playerId) {
        if (!legacyBroadSessions.isEmpty()) return true;
        for (Map.Entry<Session, Set<UUID>> watched : watchedPlayers.entrySet()) {
            if (activeLive(watched.getKey()) == null && watched.getValue().contains(playerId)) return true;
        }
        return false;
    }

    private boolean hasLiveWatch(UUID playerId) {
        if (!legacyBroadSessions.isEmpty()) return true;
        for (Set<UUID> watched : watchedPlayers.values()) if (watched.contains(playerId)) return true;
        return false;
    }

    private void watchVisuals(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        if (uuid == null) return;
        Map<UUID, VisualLease> watched = visualWatches.computeIfAbsent(session, ignored -> new ConcurrentHashMap<>());
        if (watched.containsKey(uuid)) return;
        if (watched.size() >= 64) {
            if (activeLive(session) != null) closeLive(session, 1008, "Player Visual Watch Limit Exceeded");
            return;
        }
        VisualState state = visualStates.computeIfAbsent(uuid, ignored -> new VisualState());
        Player player = Bukkit.getPlayer(uuid);
        if (player != null && player.isOnline()) refreshContainer(player, state);
        watched.put(uuid, new VisualLease());
        if (player != null && player.isOnline()) {
            sampleVisualPosition(player, state);
            Map<String, Object> pose = visualPose(player, state);
            sendVisual(session, player, "pose", "main", pose);
            if (state.pendingContainer == null && state.container != null) sendVisual(session, player, "containerOpen", "main", containerSnapshot(state.container, null));
            else sendVisual(session, player, "containerClose", "main", Map.of("containerOpen", false, "containerId", state.containerId, "containerRevision", state.containerRevision));
        }
        ensureVisualTask();
    }

    private void ensureVisualTask() {
        if (visualTaskId < 0) {
            long generation = lifecycle;
            visualTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(context.getPlugin(), () -> {
                if (running && lifecycle == generation) captureVisuals();
            }, 1L, 1L);
        }
    }

    private void ensureChests() {
        if (openChests == null) {
            openChests = new HashMap<>();
            for (Player online : Bukkit.getOnlinePlayers()) {
                OpenChest chest = chest(online, online.getOpenInventory().getTopInventory());
                if (chest != null) openChests.put(online.getUniqueId(), chest);
            }
        }
    }

    private void previewScene(Session session, TrackingRequest request) {
        UUID uuid = parsePlayerId(request.playerId);
        if (uuid == null || request.viewId == null || request.viewId.isBlank() || request.viewId.length() > 64) return;
        Map<UUID, VisualLease> watched = visualWatches.get(session);
        VisualLease lease = watched == null ? null : watched.get(uuid);
        if (lease == null) return;
        if (!request.enabled) {
            var removed = lease.scenes.remove(request.viewId);
            if (removed != null) {
                removed.preview().cancel();
                refreshEffects();
            }
            return;
        }
        if (!previewAllowed(session) || !request.mapView && !request.validCamera()) return;
        PlayerPreviewScene view = lease.scenes.get(request.viewId);
        if (view == null) {
            int count = 0, playerCount = 0;
            for (VisualLease entry : watched.values()) {
                if (entry.scenes.containsKey(request.viewId)) return;
                for (var scene : entry.scenes.values()) {
                    if (scene.mapView() != request.mapView) continue;
                    if (++count >= 4 || entry == lease && ++playerCount >= (request.mapView ? 1 : 3)) return;
                }
            }
            var chunks = request.mapView ? null : context.getService(ChunkModule.class);
            if (!request.mapView) {
                if (chunks == null) return;
                ensureChests();
            }
            int limit = request.actorLimit > 0 ? Math.min(request.actorLimit, PlayerSceneView.MAX_ACTORS) : 12;
            boolean particles = request.particles != null ? request.particles : request.actorLimit > 0;
            view = new PlayerPreviewScene(request.viewId, request.compactCells, request.sampleLight, request.waterFaces,
                    request.mapView ? List.of() : openChests.values(), request.entities ? limit : 0, request.objects, request.displays);
            view.live(chunks, request.mapView, !request.mapView && request.playerSections == PlayerSections.VERSION && access.allows(session, "inspect"));
            lease.scenes.put(request.viewId, view);
            if (request.actorLimit > 0 || particles || request.sounds) {
                view.encoder().enableEffects(request.objects, particles, request.sounds);
                if (sceneEffects == null) sceneEffects = new PlayerSceneEffects();
                refreshEffects();
            }
        } else if (view.mapView() == request.mapView && request.particles != null
                && (view.encoder().particlesEnabled() != request.particles || view.encoder().soundsEnabled() != request.sounds)) {
            view.encoder().enableEffects(request.objects, request.particles, request.sounds);
            if (sceneEffects == null) sceneEffects = new PlayerSceneEffects();
            refreshEffects();
        }
        if (view.mapView() && request.mapView) view.entityTicks(Math.clamp(request.entityTicks, 1, 1200));
        if (!view.mapView() && !request.mapView) request.applyCamera(view);
    }

    private void camera(Session session, TrackingRequest request) {
        if (request.viewId == null || request.viewId.length() > 64 || !request.validCamera()) return;
        Map<UUID, VisualLease> watched = visualWatches.get(session);
        if (watched == null) return;
        for (VisualLease lease : watched.values()) {
            PlayerPreviewScene view = lease.scenes.get(request.viewId);
            if (view == null || view.mapView()) continue;
            request.applyCamera(view);
            return;
        }
    }

    private void unwatchVisuals(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        Map<UUID, VisualLease> watched = visualWatches.get(session);
        if (watched != null && uuid != null) {
            var removed = watched.remove(uuid);
            if (removed != null) {
                removed.cancel();
                refreshEffects();
            }
            LiveStream live = liveStreams.get(session);
            if (live != null) {
                live.pending.remove(new LiveKey(uuid, "pose"));
                live.prepared = null;
            }
            if (watched.isEmpty()) visualWatches.remove(session);
        }
        releaseVisuals();
    }

    private void refreshEffects() {
        if (delivery == null && !captures.isEmpty()) {
            delivery = new Delivery();
            Bukkit.getPluginManager().registerEvents(delivery, context.getPlugin());
        } else if (delivery != null && captures.isEmpty()) {
            HandlerList.unregisterAll(delivery);
            delivery = null;
        }
        if (sceneEffects == null) return;
        Map<UUID, List<PlayerSceneEncoder>> routes = new HashMap<>();
        for (var watched : visualWatches.values()) {
            for (var entry : watched.entrySet()) {
                for (PlayerPreviewScene scene : entry.getValue().scenes.values()) {
                    if (scene.encoder().effectsEnabled()) routes.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>()).add(scene.encoder());
                }
            }
        }
        for (PlayerRecordingCapture capture : captures.values()) {
            routes.computeIfAbsent(capture.target, ignored -> new ArrayList<>()).add(capture.scene.encoder());
        }
        sceneEffects.watch(context.getPlugin(), routes);
        if (routes.isEmpty()) sceneEffects = null;
    }

    private void releaseVisuals() {
        visualStates.keySet().removeIf(uuid -> !hasVisualWatch(uuid));
        if (visualWatches.isEmpty() && captures.isEmpty() && visualTaskId >= 0) {
            if (impersonation != null) impersonation.close();
            openChests = null;
            Bukkit.getScheduler().cancelTask(visualTaskId);
            visualTaskId = -1;
        }
    }

    private boolean hasVisualWatch(UUID uuid) {
        if (!running) return false;
        if (captures.containsKey(uuid)) return true;
        for (Map.Entry<Session, Map<UUID, VisualLease>> entry : visualWatches.entrySet()) {
            if (entry.getKey().getConnection().isOpen() && entry.getValue().containsKey(uuid)) return true;
        }
        return false;
    }

    private static OpenChest chest(Player player, Inventory inventory) {
        InventoryType type = inventory.getType();
        if (type != InventoryType.CHEST && type != InventoryType.ENDER_CHEST || player.getGameMode() == GameMode.SPECTATOR) return null;
        Location first, second = null;
        if (inventory instanceof DoubleChestInventory pair) {
            first = pair.getLeftSide().getLocation();
            second = pair.getRightSide().getLocation();
        } else first = inventory.getLocation();
        if (first == null || first.getWorld() == null) return null;
        return new OpenChest(first.getWorld().getUID(), new Position(first.getBlockX(), first.getBlockY(), first.getBlockZ()),
                second == null ? null : new Position(second.getBlockX(), second.getBlockY(), second.getBlockZ()));
    }

    private void chestChanged(Player player, OpenChest next) {
        if (openChests == null) return;
        UUID id = player.getUniqueId();
        OpenChest previous = next == null ? openChests.remove(id) : openChests.put(id, next);
        if (Objects.equals(previous, next)) return;
        for (PlayerRecordingCapture capture : captures.values()) {
            if (previous != null) capture.scene.lidChanged(previous);
            if (next != null) capture.scene.lidChanged(next);
        }
        for (Map<UUID, VisualLease> watched : visualWatches.values()) {
            for (VisualLease lease : watched.values()) {
                for (PlayerPreviewScene scene : lease.scenes.values()) {
                    if (previous != null) scene.lidChanged(previous);
                    if (next != null) scene.lidChanged(next);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void previewItem(ItemSpawnEvent event) {
        previewSpawn(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void previewProjectile(ProjectileLaunchEvent event) {
        previewSpawn(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void previewTnt(EntitySpawnEvent event) {
        if (event.getEntity() instanceof TNTPrimed tnt) previewSpawn(tnt);
    }

    private void previewSpawn(Entity entity) {
        if (sceneEffects == null) return;
        for (PlayerRecordingCapture capture : captures.values()) capture.scene.spawned(entity);
        for (Map<UUID, VisualLease> watched : visualWatches.values()) {
            for (VisualLease lease : watched.values()) {
                for (PlayerPreviewScene scene : lease.scenes.values()) scene.spawned(entity);
            }
        }
    }

    private void previewChanged(Block block) {
        if (history != null) history.dirty(block);
        for (PlayerRecordingCapture capture : captures.values()) capture.changed(block);
        if (visualWatches.isEmpty()) return;
        for (Map<UUID, VisualLease> watched : visualWatches.values()) {
            for (VisualLease lease : watched.values()) {
                for (PlayerPreviewScene scene : lease.scenes.values()) scene.changed(block);
            }
        }
    }

    private boolean previewAllowed(Session session) {
        if (!running || !currentSession(session) || !subscribedSessions.contains(session)
            || !session.getSubscribedChannels().contains(getChannelId()) || session.getIdentity() == null) return false;
        var connection = session.getConnection();
        if (connection.getState() != ConnectionState.AUTHENTICATED || !connection.hasProtocolResourceAccess()) return false;
        if (connection.getWebSocket() != null) return true;
        var identity = session.getCollaborationIdentity();
        if (identity == null || !"minecraft".equals(identity.source())) return false;
        UUID id = parsePlayerId(identity.subjectId());
        if (id == null || context.getSessionManager().getSessionByPlayer(id) != session) return false;
        Player viewer = Bukkit.getPlayer(id);
        return viewer != null && viewer.isOnline() && (viewer.isOp() || viewer.hasPermission("resync.api.access"));
    }

    private void captureVisuals() {
        if (impersonation != null) impersonation.tick();
        if (visualWatches.entrySet().removeIf(entry -> {
            if (currentSession(entry.getKey())) return false;
            entry.getValue().values().forEach(VisualLease::cancel);
            return true;
        })) refreshEffects();
        releaseVisuals();
        if (visualWatches.isEmpty() && captures.isEmpty()) return;
        int tick = Bukkit.getCurrentTick();
        for (Map.Entry<UUID, VisualState> entry : visualStates.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            VisualState state = entry.getValue();
            sampleVisualPosition(player, state);
            boolean controlled = impersonation != null && impersonation.controlling(entry.getKey());
            boolean periodic = (tick & 1) == 0 || controlled;
            boolean changed = false;
            if (periodic) {
                if ((tick & 1) == 0) refreshContainer(player, state);
                Map<String, Object> pose = visualPose(player, state);
                changed = !pose.equals(state.pose);
                state.pose = pose;
            }
            PlayerRecordingCapture capture = captures.get(entry.getKey());
            if (capture != null && tick != capture.start) {
                try {
                    recordTick(capture, player, state, tick, periodic ? state.pose : visualPose(player, state));
                } catch (RuntimeException failure) {
                    Log.warn("Player Recording Stopped: " + failure.getMessage());
                    capture.discard(tick);
                    recordings.gap("Recording Frame Unavailable");
                    captures.remove(entry.getKey());
                    saveRecording(capture, true, null, null);
                }
            }
            for (Map.Entry<Session, Map<UUID, VisualLease>> watch : visualWatches.entrySet()) {
                VisualLease lease = watch.getValue().get(entry.getKey());
                if (lease == null) continue;
                Session session = watch.getKey();
                if (changed || tick % 20 == 0 && activeLive(session) != null) sendVisual(session, player, "pose", "main", state.pose);
                if (lease.scenes.isEmpty()) continue;
                if (!previewAllowed(session)) {
                    lease.cancel();
                    lease.scenes.clear();
                    refreshEffects();
                    continue;
                }
                if (controlled) {
                    var movement = impersonation.movement(entry.getKey(), session, tick, state.motionEpoch, state.x, state.y, state.z);
                    if (movement != null) sendPayload(session, movement);
                }
                for (PlayerPreviewScene scene : lease.scenes.values()) {
                    LivePreview preview = scene.preview();
                    try {
                        if (scene.localTerrain() && !access.allows(session, "inspect")) scene.disableLocalTerrain();
                        var delivery = preview.poll(player, tick, state.motionEpoch);
                        if (delivery != null) {
                            if (delivery.frame() != null && delivery.frame().length > session.getConnection().getMaxEncodedFrameBytes() && scene.localTerrain()) {
                                scene.disableLocalTerrain();
                                continue;
                            }
                            if (delivery.frame() != null && !sendFrame(session, delivery.frame())) {
                                preview.cancel();
                                continue;
                            }
                            if (controlled && delivery.eye() != null) {
                                impersonation.sample(entry.getKey(), session, delivery.tick(), scene, delivery.eye(), delivery.actors());
                            }
                        }
                        if (!scene.due(tick, periodic, state.motionEpoch, state.x, state.y, state.z)) continue;
                        long started = diagnosticSessions.isEmpty() ? 0 : System.nanoTime();
                        preview.submit(previews, player, tick, state.motionEpoch, state.x, state.y, state.z, controlled, this::encodePlayerFrame);
                        if (started != 0) recordCapture(started);
                    } catch (RuntimeException | LinkageError failure) {
                        preview.cancel();
                        Log.warn("Player Preview Failed: " + failure.getMessage());
                    }
                }
            }
        }
        if (!captures.isEmpty()) captureLandscapes(tick);
    }

    private void captureLandscapes(int tick) {
        for (var capture : captures.values()) if (capture.waiting(tick)) landscapeQueue.add(capture);
        int size = landscapeQueue.size();
        if (size == 0) return;
        int first = Math.floorMod(landscapeStart++, size);
        long started = System.nanoTime();
        try {
            for (int round = 0; round < TERRAIN_ROUNDS; round++) {
                boolean progressed = false;
                for (int i = 0; i < size; i++) {
                    var capture = landscapeQueue.get((first + i) % size);
                    if (!capture.waiting(tick) || captures.get(capture.target) != capture) continue;
                    Player player = Bukkit.getPlayer(capture.target);
                    if (player == null || !player.isOnline()) continue;
                    try {
                        capture.captureNext(player);
                        progressed = true;
                    } catch (RuntimeException failure) {
                        Log.warn("Player Recording Terrain Unavailable: " + failure.getMessage());
                        capture.discard(tick);
                        captures.remove(capture.target);
                        recordings.gap("Terrain Unavailable");
                        saveRecording(capture, true, null, null);
                    }
                    if (System.nanoTime() - started >= TERRAIN_NANOS) return;
                }
                if (!progressed) break;
            }
        } finally {
            landscapeQueue.clear();
        }
    }

    private void refreshContainer(Player player, VisualState state) {
        long started = System.nanoTime();
        try {
            captureContainer(player, state);
        } finally {
            recordCapture(started);
        }
    }

    private void captureContainer(Player player, VisualState state) {
        PendingContainer pending = state.pendingContainer;
        if (pending != null) {
            if (Bukkit.getCurrentTick() < pending.tick()) return;
            state.pendingContainer = null;
            if (pending.player() == player && player.getOpenInventory() == pending.view()) {
                openContainer(player, state, pending.view(), pending.title());
                return;
            }
        }
        InventoryView view = player.getOpenInventory();
        if (!isContainer(view)) {
            closeContainer(player, state);
            return;
        }
        ContainerState current = state.container;
        if (current == null || current.view != view || current.reportedSlots != view.countSlots()) {
            openContainer(player, state, view, null);
            return;
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        for (int slot = 0; slot < current.slots.length; slot++) {
            ItemStack item = containerItem(view.getItem(slot));
            if (Objects.equals(item, current.slots[slot])) continue;
            current.slots[slot] = item == null ? null : item.clone();
            Map<String, Object> data = item == null ? Map.of("id", "minecraft:air", "count", 0, "slot", slot, "tag", Map.of(), "maxStackSize", 64) : itemData(item, slot);
            current.items.set(slot, data);
            changes.add(data);
        }
        Map<String, Integer> properties = containerProperties(view);
        Component title = view.title();
        String legacyTitle = view.getTitle();
        boolean legacyTitleChanged = !Objects.equals(legacyTitle, current.sourceLegacyTitle);
        boolean titleChanged = legacyTitleChanged || !Objects.equals(title, current.sourceTitle);
        ItemStack cursor = containerItem(view.getCursor());
        boolean cursorChanged = !Objects.equals(cursor, current.cursor);
        if (cursorChanged) {
            current.cursor = cursor == null ? null : cursor.clone();
            current.cursorData = cursor == null ? Map.of("id", "minecraft:air", "count", 0, "slot", -1, "tag", Map.of(), "maxStackSize", 64) : itemData(cursor, -1);
        }
        if (changes.isEmpty() && !cursorChanged && !titleChanged && properties.equals(current.properties)) return;
        current.properties = properties;
        if (titleChanged) {
            current.sourceTitle = title;
            current.sourceLegacyTitle = legacyTitle;
            current.title = containerTitle(legacyTitleChanged ? LegacyComponentSerializer.legacySection().deserialize(legacyTitle) : title);
        }
        current.revision = ++state.containerRevision;
        sendContainerState(player, "containerUpdate", containerSnapshot(current, changes));
    }

    private boolean isContainer(InventoryView view) {
        InventoryType type = view.getType();
        int slots = view.countSlots();
        return slots > 0 && slots <= 128 && (type != InventoryType.CRAFTING && type != InventoryType.CREATIVE && type != InventoryType.PLAYER
                || impersonation != null && impersonation.inventory(view));
    }

    private void openContainer(Player player, VisualState state, InventoryView view, Component override) {
        if (!isContainer(view)) {
            closeContainer(player, state);
            return;
        }
        ContainerState container = new ContainerState(view, containerSlots(view), ++state.containerId, ++state.containerRevision);
        container.sourceTitle = view.title();
        container.sourceLegacyTitle = view.getTitle();
        container.title = containerTitle(override == null || view.getTopInventory() instanceof AbstractHorseInventory ? container.sourceTitle : override);
        container.properties = containerProperties(view);
        ItemStack cursor = containerItem(view.getCursor());
        container.cursor = cursor == null ? null : cursor.clone();
        container.cursorData = cursor == null ? Map.of("id", "minecraft:air", "count", 0, "slot", -1, "tag", Map.of(), "maxStackSize", 64) : itemData(cursor, -1);
        for (int slot = 0; slot < container.slots.length; slot++) {
            ItemStack item = containerItem(view.getItem(slot));
            container.slots[slot] = item == null ? null : item.clone();
            container.items.add(item == null ? Map.of() : itemData(item, slot));
        }
        state.container = container;
        sendContainerState(player, "containerOpen", containerSnapshot(container, null));
    }

    private void closeContainer(Player player, VisualState state) {
        if (state.container == null) return;
        long id = state.container.id;
        state.container = null;
        long revision = ++state.containerRevision;
        sendContainerState(player, "containerClose", Map.of("containerOpen", false, "containerId", id, "containerRevision", revision));
    }

    private ItemStack containerItem(ItemStack item) {
        return item == null || item.getType().isAir() ? null : item;
    }

    private int containerSlots(InventoryView view) {
        int limit = Math.min(128, view.countSlots());
        for (int slot = 0; slot < limit; slot++) {
            try {
                view.getItem(slot);
            } catch (IndexOutOfBoundsException ignored) {
                return slot;
            }
        }
        return limit;
    }

    private Map<String, Object> containerTitle(Component title) {
        try {
            String component = visualComponent(title);
            String text = visualText.serialize(title);
            return Map.of("containerTitle", text.length() <= 4096 ? text : "", "containerComponent", component == null ? "" : component);
        } catch (RuntimeException ignored) {
            return Map.of("containerTitle", "", "containerComponent", "");
        }
    }

    private Map<String, Object> containerSnapshot(ContainerState container, List<Map<String, Object>> changes) {
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        InventoryView view = container.view;
        boolean horse = view.getTopInventory() instanceof AbstractHorseInventory;
        boolean personal = impersonation != null && impersonation.inventory(view);
        MenuType menu = horse || personal ? null : view.getMenuType();
        data.put("containerOpen", true);
        data.put("containerId", container.id);
        data.put("containerType", personal ? "player" : horse ? "horse" : view.getType().name().toLowerCase(Locale.ROOT));
        data.put("containerKey", personal ? "minecraft:player" : horse ? "minecraft:horse" : menu == null ? "" : menu.getKey().toString());
        if (horse && view.getTopInventory().getHolder() instanceof AbstractHorse entity) data.put("containerEntityType", entity.getType().getKey().toString());
        data.putAll(container.title);
        data.put("containerTopSize", personal ? 9 : Math.clamp(view.getTopInventory().getSize(), 0, container.slots.length));
        data.put("containerSlotCount", container.slots.length);
        data.put("containerRevision", container.revision);
        data.put("containerItems", changes == null ? container.items.stream().filter(item -> !item.isEmpty() && !"minecraft:air".equals(item.get("id"))).toList() : List.copyOf(changes));
        data.put("containerCursor", container.cursorData);
        data.put("containerProperties", container.properties);
        return data;
    }

    private void sendContainerState(Player player, String action, Map<String, Object> data) {
        recordAction(player, action, "main", data);
        for (Map.Entry<Session, Map<UUID, VisualLease>> watch : visualWatches.entrySet()) {
            if (watch.getValue().containsKey(player.getUniqueId())) sendVisual(watch.getKey(), player, action, "main", data);
        }
    }

    private Map<String, Integer> containerProperties(InventoryView view) {
        LinkedHashMap<String, Integer> properties = new LinkedHashMap<>();
        if (view.getTopInventory() instanceof AbstractHorseInventory && view.getTopInventory().getHolder() instanceof AbstractHorse horse) {
            properties.put("horseChested", horse instanceof ChestedHorse chested && chested.isCarryingChest() ? 1 : 0);
            properties.put("horseStrength", horse instanceof Llama llama ? llama.getStrength() : 0);
            properties.put("horseCanEquipArmor", view.getTopInventory() instanceof ArmoredHorseInventory ? 1 : 0);
        }
        switch (view) {
            case FurnaceView furnace -> {
                properties.put("cookProgress", containerProgress(furnace.getCookTime()));
                properties.put("cookDuration", 1000);
                properties.put("burnProgress", containerProgress(furnace.getBurnTime()));
                properties.put("burnDuration", 1000);
            }
            case BrewingStandView brewing -> {
                properties.put("brewTicks", brewing.getBrewingTicks());
                properties.put("brewDuration", brewing.getRecipeBrewTime());
                properties.put("fuelLevel", brewing.getFuelLevel());
                properties.put("fuelCapacity", 20);
            }
            case AnvilView anvil -> {
                properties.put("repairCost", anvil.getRepairCost());
                properties.put("repairItemCountCost", anvil.getRepairItemCountCost());
                properties.put("maximumRepairCost", anvil.getMaximumRepairCost());
            }
            case BeaconView beacon -> properties.put("beaconTier", beacon.getTier());
            case CrafterView crafter -> {
                int disabled = 0;
                for (int slot = 0; slot < 9; slot++) if (crafter.isSlotDisabled(slot)) disabled |= 1 << slot;
                properties.put("disabledSlots", disabled);
                properties.put("powered", crafter.isPowered() ? 1 : 0);
            }
            case EnchantmentView enchantment -> {
                properties.put("enchantmentSeed", enchantment.getEnchantmentSeed());
                EnchantmentOffer[] offers = enchantment.getOffers();
                for (int slot = 0; slot < Math.min(3, offers.length); slot++) {
                    EnchantmentOffer offer = offers[slot];
                    properties.put("offer" + slot + "Cost", offer == null ? 0 : offer.getCost());
                    properties.put("offer" + slot + "Level", offer == null ? 0 : offer.getEnchantmentLevel());
                }
            }
            case LecternView lectern -> properties.put("page", lectern.getPage());
            case LoomView loom -> {
                properties.put("selectedPattern", loom.getSelectedPatternIndex());
                properties.put("patternCount", loom.getSelectablePatterns().size());
            }
            case MerchantView merchant -> {
                properties.put("selectedRecipe", merchant.getTopInventory().getSelectedRecipeIndex());
                properties.put("recipeCount", merchant.getMerchant().getRecipeCount());
                MerchantRecipe recipe = merchant.getTopInventory().getSelectedRecipe();
                properties.put("tradeUses", recipe == null ? 0 : recipe.getUses());
                properties.put("tradeMaxUses", recipe == null ? 0 : recipe.getMaxUses());
            }
            case StonecutterView stonecutter -> {
                properties.put("selectedRecipe", stonecutter.getSelectedRecipeIndex());
                properties.put("recipeCount", stonecutter.getRecipeAmount());
            }
            default -> {}
        }
        return properties.isEmpty() ? Map.of() : Map.copyOf(properties);
    }

    private int containerProgress(float value) {
        return Float.isFinite(value) ? Math.round(Math.clamp(value, 0, 1) * 1000) : 0;
    }

    private void sampleVisualPosition(Player player, VisualState state) {
        int tick = Bukkit.getCurrentTick();
        if (state.sampleTick == tick) return;
        Location location = player.getLocation();
        double dx = location.getX() - state.x;
        double dy = player.isSwimming() ? location.getY() - state.y : 0;
        double dz = location.getZ() - state.z;
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (state.resetMotion || state.world != location.getWorld() || distance > 8) {
            state.walkSpeed = 0;
            state.walkPosition = 0;
            state.breaking = null;
            state.motionEpoch = ++motionSequence;
            state.resetMotion = false;
        } else {
            float target = player.isGliding() ? 0 : (float) Math.min(1, distance * 4);
            state.walkSpeed += (target - state.walkSpeed) * 0.4f;
            if (state.walkSpeed < 0.0001f) state.walkSpeed = 0;
            state.walkPosition += state.walkSpeed;
        }
        state.world = location.getWorld();
        state.x = location.getX();
        state.y = location.getY();
        state.z = location.getZ();
        state.sampleTick = tick;
    }

    private Map<String, Object> visualPose(Player player, VisualState state) {
        long started = System.nanoTime();
        boolean using = player.hasActiveItem();
        EquipmentSlot activeHand = using ? player.getActiveItemHand() : EquipmentSlot.HAND;
        ItemStack item = using ? player.getActiveItem() : player.getInventory().getItemInMainHand();
        String action = using ? visualUseAction(item) : "ITEM";
        boolean charged = !using && charged(item);
        if (!using && !charged) {
            ItemStack offhand = player.getInventory().getItemInOffHand();
            if (charged(offhand)) {
                item = offhand;
                activeHand = EquipmentSlot.OFF_HAND;
                charged = true;
            }
        }
        if (charged) action = "CROSSBOW_HOLD";
        int useTicks = using ? Math.max(0, player.getActiveItemUsedTime()) : 0;
        int useDurationTicks = using ? Math.max(1, useTicks + player.getActiveItemRemainingTime()) : 0;
        int chargeTicks = Math.max(1, useDurationTicks);
        if ("CROSSBOW_CHARGE".equals(action)) chargeTicks = Math.max(1, 25 - 5 * item.getEnchantmentLevel(Enchantment.QUICK_CHARGE));
        else if ("BOW".equals(action)) chargeTicks = 20;
        else if ("THROW_TRIDENT".equals(action)) chargeTicks = 10;
        double speed = player.isGliding() ? player.getVelocity().lengthSquared() / 0.2 : 1;
        speed = Math.max(1, speed * speed * speed);
        LinkedHashMap<String, Object> pose = new LinkedHashMap<>();
        Location location = player.getLocation();
        pose.put("hasLook", true);
        pose.put("motionEpoch", state.motionEpoch);
        pose.put("yaw", location.getYaw());
        pose.put("pitch", location.getPitch());
        pose.put("bodyYaw", player.getBodyYaw());
        pose.put("walkPosition", state.walkPosition);
        pose.put("walkSpeed", state.walkSpeed);
        pose.put("speedValue", speed);
        pose.put("crouching", player.getPose() == Pose.SNEAKING);
        pose.put("sprinting", player.isSprinting());
        pose.put("swimming", player.isSwimming() || player.getPose() == Pose.SWIMMING);
        pose.put("fallFlying", player.isGliding());
        pose.put("flying", player.isFlying());
        pose.put("onGround", player.isOnGround());
        pose.put("riding", player.getVehicle() != null);
        PaperBoatPose.State rowing = PaperBoatPose.read(player);
        if (rowing != null) {
            pose.put("rowing", Map.of("left", rowing.left(), "right", rowing.right(), "leftMoving", rowing.leftMoving(), "rightMoving", rowing.rightMoving()));
        }
        boolean dead = player.isDead();
        int tick = Bukkit.getCurrentTick();
        if (!dead) state.deathTick = Integer.MIN_VALUE;
        else if (state.deathTick == Integer.MIN_VALUE) state.deathTick = tick;
        pose.put("dead", dead);
        pose.put("deathTicks", dead ? Math.min(DEATH_TICKS, tick - state.deathTick + 1) : 0);
        pose.put("hurtTicks", state.hurtTick == Integer.MIN_VALUE ? 0 : Math.clamp(HURT_TICKS - (tick - state.hurtTick), 0, HURT_TICKS));
        pose.put("invisible", player.isInvisible() || player.hasPotionEffect(PotionEffectType.INVISIBILITY));
        pose.put("spectator", player.getGameMode() == GameMode.SPECTATOR);
        pose.put("sleeping", player.isSleeping() || player.getPose() == Pose.SLEEPING);
        boolean bedYawPresent = false;
        float bedYaw = 0;
        if (player.isSleeping() && player.getBedLocation().getBlock().getBlockData() instanceof Bed bed) {
            bedYawPresent = true;
            bedYaw = switch (bed.getFacing()) {
                case WEST -> 90;
                case NORTH -> 180;
                case EAST -> -90;
                default -> 0;
            };
        }
        pose.put("bedYawPresent", bedYawPresent);
        pose.put("bedYaw", bedYaw);
        pose.put("usingItem", using);
        pose.put("useHand", activeHand == EquipmentSlot.OFF_HAND ? "off" : "main");
        pose.put("useAction", action);
        pose.put("useItem", item == null || item.getType().isAir() ? "" : item.getType().getKey().toString());
        pose.put("useTicks", useTicks);
        pose.put("useDurationTicks", useDurationTicks);
        pose.put("chargeTicks", chargeTicks);
        pose.put("leftHanded", player.getMainHand() == MainHand.LEFT);
        recordCapture(started);
        return pose;
    }

    private boolean charged(ItemStack item) {
        if (item == null || item.getType().isAir()) return false;
        ChargedProjectiles projectiles = item.getData(DataComponentTypes.CHARGED_PROJECTILES);
        return projectiles != null && !projectiles.projectiles().isEmpty();
    }

    private String visualUseAction(ItemStack item) {
        if (item == null || item.getType().isAir()) return "ITEM";
        Consumable consumable = item.getData(DataComponentTypes.CONSUMABLE);
        if (consumable != null) {
            return switch (consumable.animation()) {
                case EAT -> "EAT";
                case DRINK -> "DRINK";
                case BLOCK -> "BLOCK";
                case BOW -> "BOW";
                case SPEAR -> "THROW_TRIDENT";
                case CROSSBOW -> "CROSSBOW_CHARGE";
                case SPYGLASS -> "SPYGLASS";
                case TOOT_HORN -> "TOOT_HORN";
                case BRUSH -> "BRUSH";
                default -> "ITEM";
            };
        }
        if (item.hasData(DataComponentTypes.BLOCKS_ATTACKS)) return "BLOCK";
        return switch (item.getType()) {
            case BOW -> "BOW";
            case CROSSBOW -> "CROSSBOW_CHARGE";
            case TRIDENT -> "THROW_TRIDENT";
            case SPYGLASS -> "SPYGLASS";
            case GOAT_HORN -> "TOOT_HORN";
            case BRUSH -> "BRUSH";
            default -> "ITEM";
        };
    }

    private void sendVisualAction(Player player, String action, EquipmentSlot hand) {
        if (hand == null || !hasVisualWatch(player.getUniqueId())) return;
        VisualState state = visualStates.computeIfAbsent(player.getUniqueId(), ignored -> new VisualState());
        int tick = Bukkit.getCurrentTick();
        boolean offhand = hand == EquipmentSlot.OFF_HAND;
        boolean swing = "swing".equals(action);
        if (swing) {
            if (offhand ? state.offhandSwingTick == tick : state.mainHandSwingTick == tick) return;
            if (offhand) state.offhandSwingTick = tick;
            else state.mainHandSwingTick = tick;
        } else {
            if (offhand ? state.offhandTick == tick : state.mainHandTick == tick) return;
            if (offhand) state.offhandTick = tick;
            else state.mainHandTick = tick;
        }
        PotionEffect haste = player.getPotionEffect(PotionEffectType.HASTE);
        PotionEffect fatigue = player.getPotionEffect(PotionEffectType.MINING_FATIGUE);
        int duration = haste != null ? 6 - 1 - haste.getAmplifier() : fatigue != null ? 6 + (1 + fatigue.getAmplifier()) * 2 : 6;
        if (swing && state.breaking != null && !offhand) action = "breakSwing";
        Map<String, Object> data = Map.of("durationTicks", Math.max(1, duration), "swing", swing);
        recordAction(player, action, offhand ? "off" : "main", data);
        for (Map.Entry<Session, Map<UUID, VisualLease>> watch : visualWatches.entrySet()) {
            VisualLease lease = watch.getValue().get(player.getUniqueId());
            if (lease == null) continue;
            Session session = watch.getKey();
            String side = offhand ? "off" : "main";
            if ((swing || "place".equals(action) || "interact".equals(action)) && mapChunks != null && mapChunks.watchingLandscape(session, null)) {
                mapGestures.computeIfAbsent(lease, ignored -> new MapGesture(session, player)).actions.add(new HandAction(action, side, data));
            } else sendVisual(session, player, action, side, data);
        }
    }

    private record HandAction(String action, String side, Map<String, Object> data) {}

    private record MapGesture(Session session, Player player, List<HandAction> actions, Set<Block> edits) {
        MapGesture(Session session, Player player) { this(session, player, new ArrayList<>(2), new LinkedHashSet<>()); }
    }

    private void mapEdit(Player player, Block block) {
        if (mapChunks == null || visualWatches.isEmpty()) return;
        for (var watch : visualWatches.entrySet()) {
            VisualLease lease = watch.getValue().get(player.getUniqueId());
            if (lease == null || !mapChunks.watchingLandscape(watch.getKey(), block)) continue;
            MapGesture gesture = mapGestures.computeIfAbsent(lease, ignored -> new MapGesture(watch.getKey(), player));
            if (gesture.edits.size() < 32) gesture.edits.add(block);
        }
    }

    private void flushMapGestures() {
        var pending = new LinkedHashMap<>(mapGestures);
        mapGestures.clear();
        Map<Block, Map<String, Object>> sampled = new HashMap<>();
        for (var entry : pending.entrySet()) {
            MapGesture gesture = entry.getValue();
            Session session = gesture.session;
            Player player = gesture.player;
            UUID id = player.getUniqueId();
            if (!player.isOnline() || !session.getConnection().isOpen() || visualWatches.getOrDefault(session, Map.of()).get(id) != entry.getKey()) continue;
            var changes = new ArrayList<Map<String, Object>>(gesture.edits.size());
            for (Block block : gesture.edits) {
                if (!mapChunks.watchingLandscape(session, block)) continue;
                Map<String, Object> change = sampled.computeIfAbsent(block, this::mapEditState);
                if (change != null) changes.add(change);
            }
            if (gesture.actions.isEmpty() && !changes.isEmpty()) gesture.actions.add(new HandAction("blockChange", "main", Map.of()));
            if (gesture.actions.isEmpty()) continue;
            LiveStream live = activeLive(session);
            if (live != null) live.pending.remove(new LiveKey(id, "pose"));
            for (int i = 0; i < gesture.actions.size(); i++) {
                HandAction action = gesture.actions.get(i);
                var value = visualEvent(player, action.action, action.side, action.data);
                if (!changes.isEmpty() && i == gesture.actions.size() - 1) value.put("mapBlocks", changes);
                sendFrame(session, value, id, entry.getKey());
            }
            flushFrames(session);
            if (live != null) {
                VisualState state = visualStates.get(id);
                if (state != null) {
                    sampleVisualPosition(player, state);
                    sendVisual(session, player, "pose", "main", visualPose(player, state));
                }
            }
        }
    }

    private Map<String, Object> mapEditState(Block block) {
        World world = block.getWorld();
        int x = block.getX(), y = block.getY(), z = block.getZ();
        int min = world.getMinHeight(), max = world.getMaxHeight();
        if (y < min || y >= max || !world.isChunkLoaded(x >> 4, z >> 4)) return null;
        int top = Math.clamp(world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE), min, max - 1);
        var state = block.getBlockData();
        var surface = y == top ? state : world.getBlockData(x, top, z);
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("world", world.getName());
        change.put("x", x);
        change.put("y", y);
        change.put("z", z);
        change.put("state", state.getAsString());
        change.put("top", top);
        change.put("surface", surface.getAsString());
        change.put("light", mapChunks.landscapeLight(world, x, y, z, state, y == top));
        if (y != top) change.put("surfaceLight", mapChunks.landscapeLight(world, x, top, z, surface, true));
        return change;
    }

    private Map<String, Object> visualEvent(Player player, String action, String hand, Map<String, Object> data) {
        LinkedHashMap<String, Object> value = new LinkedHashMap<>();
        value.put("type", "player_visual");
        value.put("version", 1);
        value.put("playerId", player.getUniqueId().toString());
        value.put("sequence", ++visualSequence);
        value.put("timestamp", System.currentTimeMillis());
        value.put("serverTick", Bukkit.getCurrentTick());
        value.put("action", action);
        value.put("hand", hand);
        value.put("leftHanded", player.getMainHand() == MainHand.LEFT);
        value.putAll(data);
        return value;
    }

    private void sendVisual(Session session, Player player, String action, String hand, Map<String, Object> data) {
        if (!running || !session.getConnection().isOpen()) return;
        Map<String, Object> value = visualEvent(player, action, hand, data);
        Map<UUID, VisualLease> watched = visualWatches.get(session);
        VisualLease lease = watched == null ? null : watched.get(player.getUniqueId());
        if ("pose".equals(action)) {
            sendReplaceable(session, player.getUniqueId(), "pose", value, (long) value.get("timestamp"), lease);
        } else {
            LiveStream live = activeLive(session);
            if (live != null) live.pending.remove(new LiveKey(player.getUniqueId(), "pose"));
            sendFrame(session, value, player.getUniqueId(), lease);
            if (live != null && lease != null) {
                flushFrames(session);
                VisualState state = visualStates.get(player.getUniqueId());
                if (state != null) {
                    sampleVisualPosition(player, state);
                    sendVisual(session, player, "pose", "main", visualPose(player, state));
                }
            }
        }
    }

    private void watchPlayer(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        if (uuid == null) return;
        Set<UUID> watched = watchedPlayers.computeIfAbsent(session, ignored -> ConcurrentHashMap.newKeySet());
        LiveStream live = activeLive(session);
        if (live != null && watched.contains(uuid)) return;
        if (live != null && watched.size() >= 64) {
            closeLive(session, 1008, "Player Watch Limit Exceeded");
            return;
        }
        watched.add(uuid);
        if (live != null) invalidateBaseline(live, uuid);
        sendDossier(session, playerId);
    }

    private void unwatchPlayer(Session session, String playerId) {
        UUID uuid = parsePlayerId(playerId);
        Set<UUID> watched = watchedPlayers.get(session);
        if (uuid != null && watched != null && watched.remove(uuid)) {
            LiveStream live = liveStreams.get(session);
            if (live != null) {
                live.dossiers.remove(uuid);
                live.resyncing.remove(uuid);
                if (live.oneShots.containsKey(uuid)) {
                    invalidateBaseline(live, uuid);
                    refreshLiveState(session, uuid);
                } else {
                    live.baselines.remove(uuid);
                    live.baselineEpochs.remove(uuid);
                    live.baselineStamp++;
                    live.prepared = null;
                    live.pending.keySet().removeIf(key -> uuid.equals(key.playerId()) && !"pose".equals(key.category())
                        && (!"location".equals(key.category()) || !mapSessions.containsKey(session)));
                }
            }
        }
    }

    private void discardLiveState(Session session, UUID playerId) {
        LiveStream live = activeLive(session);
        if (live == null || playerId == null) return;
        live.pending.keySet().removeIf(key -> playerId.equals(key.playerId()));
        live.prepared = null;
    }

    private void refreshLiveState(Session session, UUID playerId) {
        LiveStream live = activeLive(session);
        if (live == null || playerId == null) return;
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline()) return;
        boolean watched = watchedPlayers.getOrDefault(session, Set.of()).contains(playerId) || live.oneShots.containsKey(playerId);
        if (watched || mapSessions.containsKey(session)) sendLocation(session, player);
        if (watched) queueCurrentPlayerData(session, playerId);
        VisualState state = visualStates.get(playerId);
        if (state != null && visualWatches.getOrDefault(session, Map.of()).containsKey(playerId)) {
            sampleVisualPosition(player, state);
            sendVisual(session, player, "pose", "main", visualPose(player, state));
        }
    }

    private LiveStream activeLive(Session session) {
        LiveStream live = liveStreams.get(session);
        return live != null && live.active && subscribedSessions.contains(session) ? live : null;
    }

    private boolean versionOne(JsonObject value, String key) {
        JsonElement version = value == null ? null : value.get(key);
        return version != null && version.isJsonPrimitive() && version.getAsJsonPrimitive().isNumber() && "1".equals(version.getAsString());
    }

    private String exactString(JsonObject value, String key) {
        JsonElement field = value == null ? null : value.get(key);
        return field != null && field.isJsonPrimitive() && field.getAsJsonPrimitive().isString() ? field.getAsString() : null;
    }

    private boolean acceptLiveData(Session session, JsonObject request, long receivedAt) {
        String action = exactString(request, "action");
        if (!"liveAck".equals(action) && !"liveResync".equals(action) && !"clockProbe".equals(action)) return false;
        if ("liveAck".equals(action)) {
            LiveAck ack = liveAck(request);
            if (ack != null) acceptLiveAck(session, ack);
            return true;
        }
        LiveStream live = activeLive(session);
        if (live == null || !versionOne(request, "liveVersion")) return true;
        if ("clockProbe".equals(action)) {
            String nonce = exactString(request, "nonce");
            if (!live.active || nonce == null || nonce.isEmpty() || nonce.length() > 64) return true;
            flushFrames(session);
            sendPayload(session, Map.of("type", "player_clock", "liveVersion", 1, "nonce", nonce,
                "receivedAt", receivedAt, "sentAt", System.currentTimeMillis()));
            return true;
        }
        if (!live.id.equals(exactString(request, "streamId"))) return true;
        if ("liveResync".equals(action)) {
            UUID playerId = parsePlayerId(exactString(request, "playerId"));
            Set<UUID> watched = watchedPlayers.get(session);
            if (!live.active || playerId == null || (watched == null || !watched.contains(playerId)) && !live.oneShots.containsKey(playerId)
                || !live.resyncing.add(playerId)) return true;
            invalidateBaseline(live, playerId);
            queueCurrentPlayerData(session, playerId);
            return true;
        }
        return true;
    }

    private LiveAck liveAck(JsonObject request) {
        if (!"liveAck".equals(exactString(request, "action")) || !versionOne(request, "liveVersion")) return null;
        String streamId = exactString(request, "streamId");
        String sequence = exactString(request, "sequence");
        JsonElement applied = request.get("applied");
        if (streamId == null || streamId.length() != 36 || sequence == null || sequence.isEmpty() || sequence.length() > 19
            || sequence.charAt(0) < '1' || sequence.charAt(0) > '9'
            || applied == null || !applied.isJsonPrimitive() || !applied.getAsJsonPrimitive().isBoolean()) return null;
        for (int i = 1; i < sequence.length(); i++) {
            if (sequence.charAt(i) < '0' || sequence.charAt(i) > '9') return null;
        }
        try {
            if (!UUID.fromString(streamId).toString().equals(streamId) || Long.parseLong(sequence) <= 0) return null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return new LiveAck(streamId, sequence, applied.getAsBoolean());
    }

    private void acceptLiveAck(Session session, LiveAck ack) {
        if (!currentSession(session)) return;
        LiveStream live = liveStreams.get(session);
        if (live == null || !live.id.equals(ack.streamId())) return;
        LiveBatch batch = live.outstanding.remove(ack.sequence());
        if (batch == null) return;
        boolean active = live.active && subscribedSessions.contains(session) && session.getSubscribedChannels().contains(getChannelId());
        if (!ack.applied()) {
            invalidateBaselines(live);
            if (active) {
                MapWatch watch = mapSessions.get(session);
                if (watch != null) {
                    watch.revision = 0;
                    watch.tick = Bukkit.getCurrentTick() - watch.interval;
                }
                Set<UUID> targets = ConcurrentHashMap.newKeySet();
                targets.addAll(watchedPlayers.getOrDefault(session, Set.of()));
                targets.addAll(live.oneShots.keySet());
                for (UUID playerId : targets) queueCurrentPlayerData(session, playerId);
            }
        } else if (active) {
            Set<UUID> watched = watchedPlayers.getOrDefault(session, Set.of());
            for (LiveReceipt receipt : batch.receipts()) {
                UUID playerId = receipt.playerId();
                if (receipt.revision() < 0 || playerId == null || !watched.contains(playerId) && !live.oneShots.containsKey(playerId)
                    || !Objects.equals(live.baselineEpochs.get(playerId), receipt.epoch())) continue;
                if (receipt.baseline()) {
                    Long previous = live.baselines.get(playerId);
                    if (previous == null || previous < receipt.revision()) {
                        live.baselines.put(playerId, receipt.revision());
                        live.baselineStamp++;
                        live.prepared = null;
                    }
                    live.resyncing.remove(playerId);
                }
                if (Objects.equals(live.oneShots.get(playerId), receipt.version())) {
                    live.oneShots.remove(playerId);
                    if (!watched.contains(playerId)) {
                        live.baselines.remove(playerId);
                        live.baselineEpochs.remove(playerId);
                        live.resyncing.remove(playerId);
                        live.baselineStamp++;
                        live.prepared = null;
                    }
                }
            }
        }
        if (active) queueFlush();
    }

    private void invalidateBaseline(LiveStream live, UUID playerId) {
        live.baselines.remove(playerId);
        live.baselineEpochs.put(playerId, ++live.epoch);
        live.baselineStamp++;
        live.prepared = null;
    }

    private void invalidateBaselines(LiveStream live) {
        live.baselines.clear();
        live.resyncing.clear();
        live.baselineStamp++;
        live.prepared = null;
        live.baselineEpochs.replaceAll((playerId, epoch) -> ++live.epoch);
    }

    private void queueCurrentPlayerData(Session session, UUID playerId) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline() || activeLive(session) == null) return;
        long sampledAt = System.currentTimeMillis();
        queuePlayerData(session, player, "livePlayerData", livePlayerData(player, false), sampledAt);
    }

    private void queuePlayerData(Session session, Player player, String reason, Map<String, Object> data, long sampledAt) {
        LiveStream live = activeLive(session);
        if (live == null) return;
        UUID playerId = player.getUniqueId();
        InventoryState inventory = inventories.get(playerId);
        if (inventory == null) return;
        LinkedHashMap<String, Object> scalar = new LinkedHashMap<>(data);
        scalar.keySet().removeAll(List.of("inventory", "armor", "offhand", "enderChest"));
        scalar.put("inventoryRevision", inventory.revision());
        String fields = gson.toJson(scalar);
        String identity = gson.toJson(Map.of("playerId", playerId.toString(), "playerName", player.getName(), "online", true));
        String update = gson.toJson(Map.of("type", "playerData", "reason", reason, "playerId", playerId.toString(), "sampledAt", sampledAt));
        String facet = gson.toJson(Map.of("facetId", "playerData", "moduleId", getModuleId(), "updatedAt", sampledAt));
        String prefix = update.substring(0, update.length() - 1) + ",\"dossier\":" + identity.substring(0, identity.length() - 1)
            + ",\"facets\":{\"playerData\":" + facet.substring(0, facet.length() - 1) + ",\"data\":" + fields.substring(0, fields.length() - 1);
        long epoch = live.baselineEpochs.computeIfAbsent(playerId, ignored -> ++live.epoch);
        long version = ++liveSampleVersion;
        if (live.oneShots.containsKey(playerId)) live.oneShots.put(playerId, version);
        putLive(session, new LiveKey(playerId, "playerData"), new LiveSample(version, sampledAt,
            prefix.getBytes(StandardCharsets.UTF_8), null, inventory, epoch));
    }

    private void sendReplaceable(Session session, UUID playerId, String category, Object payload, long sampledAt, VisualLease lease) {
        LiveStream live = activeLive(session);
        if (live == null) {
            if (lease == null) sendRaw(session, payload);
            else sendFrame(session, payload, playerId, lease);
            return;
        }
        putLive(session, new LiveKey(playerId, category), liveSample(payload, sampledAt, lease));
    }

    private LiveSample liveSample(Object payload, long sampledAt, VisualLease lease) {
        JsonObject isolated = gson.toJsonTree(payload).getAsJsonObject();
        isolated.addProperty("sampledAt", sampledAt);
        return new LiveSample(++liveSampleVersion, sampledAt, gson.toJson(isolated).getBytes(StandardCharsets.UTF_8), lease, null, 0);
    }

    private void putLive(Session session, LiveKey key, LiveSample sample) {
        LiveStream live = activeLive(session);
        if (live == null) return;
        live.pending.put(key, sample);
        if (live.prepared != null && live.prepared.selected().containsKey(key)) live.prepared = null;
        long bytes = 0;
        for (LiveSample pending : live.pending.values()) {
            bytes += pending.encoded().length;
            if (pending.inventory() != null) bytes += pending.inventory().encoded().length;
        }
        if (live.pending.size() > 4096 || bytes > Math.max(1L, liveLimit(session)) * 8L) {
            closeLive(session, 1009, "Pending Player State Exceeds Connection Limit");
            return;
        }
        queueFlush();
    }

    private int liveLimit(Session session) {
        return Math.min(Math.min(codec.getMaxEncodedFrameBytes(), codec.getMaxDecompressedPayloadBytes()),
            session.getConnection().getMaxEncodedFrameBytes()) - 128;
    }

    private boolean currentSample(Session session, LiveKey key, LiveSample sample) {
        if (key.playerId() != null) {
            Player player = Bukkit.getPlayer(key.playerId());
            if (player == null || !player.isOnline()) return false;
        }
        if ("pose".equals(key.category())) {
            Map<UUID, VisualLease> watched = visualWatches.get(session);
            return sample.lease() != null && watched != null && sample.lease().equals(watched.get(key.playerId()));
        }
        if ("playerData".equals(key.category())) {
            LiveStream live = activeLive(session);
            return live != null && (watchedPlayers.getOrDefault(session, Set.of()).contains(key.playerId()) || live.oneShots.containsKey(key.playerId()))
                && Objects.equals(live.baselineEpochs.get(key.playerId()), sample.epoch());
        }
        if ("location".equals(key.category())) {
            LiveStream live = activeLive(session);
            return mapSessions.containsKey(session) || watchedPlayers.getOrDefault(session, Set.of()).contains(key.playerId())
                || live != null && live.oneShots.containsKey(key.playerId());
        }
        if ("status".equals(key.category())) return diagnosticSessions.contains(session);
        return "roster".equals(key.category()) || streamSessions.contains(session);
    }

    private byte[] encodeLiveSample(LiveStream live, LiveKey key, LiveSample sample, List<LiveReceipt> receipts) {
        InventoryState inventory = sample.inventory();
        if (inventory == null) {
            receipts.add(new LiveReceipt(key.playerId(), sample.version(), -1, 0, false));
            return sample.encoded();
        }
        boolean baseline = !Objects.equals(live.baselines.get(key.playerId()), inventory.revision());
        String suffix = ",\"inventoryBaseline\":" + baseline + ",\"inventoryBaseRevision\":\"" + inventory.revision() + "\"";
        ByteArrayOutputStream value = new ByteArrayOutputStream();
        value.writeBytes(sample.encoded());
        value.writeBytes(suffix.getBytes(StandardCharsets.UTF_8));
        if (baseline) {
            value.write(',');
            value.writeBytes(inventory.encoded());
        }
        value.writeBytes("}}}}}".getBytes(StandardCharsets.UTF_8));
        receipts.add(new LiveReceipt(key.playerId(), sample.version(), inventory.revision(), sample.epoch(), baseline));
        return value.toByteArray();
    }

    private boolean hasLiveCredit() {
        for (Map.Entry<Session, LiveStream> entry : liveStreams.entrySet()) {
            LiveStream live = entry.getValue();
            if (live.active && entry.getKey().getConnection().isOpen() && live.outstanding.size() < 2 && !live.pending.isEmpty()) return true;
        }
        return false;
    }

    private void closeLive(Session session, int code, String reason) {
        LiveStream live = liveStreams.get(session);
        if (live != null) live.terminal = true;
        removeSubscription(session);
        session.getConnection().getFrameSender().close(code, reason);
    }

    private boolean currentCandidate(Session session, LiveStream live, LiveCandidate candidate) {
        if (candidate.baselineStamp() != live.baselineStamp || candidate.limit() != liveLimit(session)
            || !candidate.sequence().equals(Long.toString(live.sequence + 1))) return false;
        for (Map.Entry<LiveKey, Long> entry : candidate.selected().entrySet()) {
            LiveSample sample = live.pending.get(entry.getKey());
            if (sample == null || sample.version() != entry.getValue() || !currentSample(session, entry.getKey(), sample)) return false;
        }
        return true;
    }

    private void flushLive(Session session) {
        LiveStream live = activeLive(session);
        if (live == null || !session.getConnection().isOpen()) return;
        while (live.outstanding.size() < 2 && !live.pending.isEmpty()) {
            LiveSample roster = live.pending.get(ROSTER_KEY);
            if (roster != null && roster != encodedRoster) {
                putLive(session, ROSTER_KEY, rosterSample());
                if (!live.active) return;
            }
            if (live.sequence == Long.MAX_VALUE) {
                closeLive(session, 1011, "Player Stream Sequence Exhausted");
                return;
            }
            if (live.prepared == null || !currentCandidate(session, live, live.prepared)) live.prepared = prepareLive(session, live);
            LiveCandidate candidate = live.prepared;
            if (candidate == null || !live.active) return;
            FrameSender.SendResult result;
            try {
                result = session.getConnection().getFrameSender().trySend(candidate.frame());
            } catch (RuntimeException failure) {
                closeLive(session, 1011, "Player State Could Not Be Sent");
                return;
            }
            if (result == FrameSender.SendResult.BACKPRESSURED) return;
            if (result == FrameSender.SendResult.CLOSED) {
                closeLive(session, 1011, "Player Stream Closed");
                return;
            }
            sentBytes += candidate.frame().length;
            sentFrames++;
            live.sequence++;
            live.outstanding.put(candidate.sequence(), new LiveBatch(candidate.receipts()));
            for (LiveKey key : candidate.selected().keySet()) live.pending.remove(key);
            live.prepared = null;
        }
    }

    private LiveCandidate prepareLive(Session session, LiveStream live) {
        long started = System.nanoTime();
        try {
            String sequence = Long.toString(live.sequence + 1);
            List<LiveReceipt> receipts = new ArrayList<>();
            Map<LiveKey, Long> selected = new LinkedHashMap<>();
            ByteArrayOutputStream updates = new ByteArrayOutputStream();
            long sampledAt = Long.MAX_VALUE;
            int limit = liveLimit(session);
            for (Map.Entry<LiveKey, LiveSample> entry : new ArrayList<>(live.pending.entrySet())) {
                if (!currentSample(session, entry.getKey(), entry.getValue())) {
                    live.pending.remove(entry.getKey());
                    continue;
                }
                List<LiveReceipt> next = new ArrayList<>();
                byte[] encoded = encodeLiveSample(live, entry.getKey(), entry.getValue(), next);
                if (encoded.length + 512 > limit) {
                    closeLive(session, 1009, "Player State Exceeds Live Frame Limit");
                    return null;
                }
                if (!selected.isEmpty() && (selected.size() == 64 || updates.size() + encoded.length + 513 > limit)) break;
                if (!selected.isEmpty()) updates.write(',');
                updates.writeBytes(encoded);
                selected.put(entry.getKey(), entry.getValue().version());
                receipts.addAll(next);
                sampledAt = Math.min(sampledAt, entry.getValue().sampledAt());
            }
            if (selected.isEmpty()) return null;
            String prefix = "{\"type\":\"player_tracking_live\",\"version\":1,\"streamId\":\"" + live.id
                + "\",\"sequence\":\"" + sequence + "\",\"sampledAt\":" + sampledAt + ",\"serverTick\":" + Bukkit.getCurrentTick()
                + ",\"sentAt\":" + System.currentTimeMillis() + ",\"updates\":[";
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            payload.writeBytes(prefix.getBytes(StandardCharsets.UTF_8));
            payload.writeBytes(updates.toByteArray());
            payload.writeBytes("]}".getBytes(StandardCharsets.UTF_8));
            DataMessage message = new DataMessage();
            message.setChannel(channelId);
            message.setPayload(payload.toByteArray());
            byte[] frame = codec.encodeFrame(message, channelId, true);
            if (frame.length > session.getConnection().getMaxEncodedFrameBytes()) {
                closeLive(session, 1009, "Player State Exceeds Connection Limit");
                return null;
            }
            return new LiveCandidate(sequence, Map.copyOf(selected), List.copyOf(receipts), live.baselineStamp, limit, frame);
        } catch (RuntimeException failure) {
            closeLive(session, 1011, "Player State Could Not Be Encoded");
            return null;
        } finally {
            recordEncoding(started);
        }
    }

    private void send(Session session, PlayerTrackingUpdate update) {
        sendRaw(session, update);
    }

    private void sendRaw(Session session, Object payload) {
        sendFrame(session, payload, null, null);
    }

    private void sendFrame(Session session, Object payload, UUID visualPlayer, VisualLease visualLease) {
        if (session == null || payload == null || !session.getConnection().isOpen()) {
            return;
        }
        if (batchSessions.contains(session)) {
            List<PendingFrame> frames = pendingFrames.computeIfAbsent(session, ignored -> new ArrayList<>());
            frames.add(new PendingFrame(payload, visualPlayer, visualLease));
            if (frames.size() >= 64) flushFrames(session);
            else queueFlush();
            return;
        }
        sendPayload(session, payload);
    }

    private void flushFrames(Session session) {
        List<PendingFrame> frames = pendingFrames.remove(session);
        if (frames == null || frames.isEmpty() || !session.getConnection().isOpen()) return;
        long started = System.nanoTime();
        try {
            writeFrames(session, frames);
        } finally {
            recordEncoding(started);
        }
    }

    private void writeFrames(Session session, List<PendingFrame> frames) {
        byte[] prefix = ("{\"type\":\"player_tracking_batch\",\"version\":1,\"serverTick\":" + Bukkit.getCurrentTick()
                + ",\"updates\":[").getBytes(StandardCharsets.UTF_8);
        int limit = Math.min(codec.getMaxEncodedFrameBytes(), codec.getMaxDecompressedPayloadBytes()) - 128;
        ByteArrayOutputStream batch = new ByteArrayOutputStream();
        batch.writeBytes(prefix);
        int count = 0;
        for (PendingFrame frame : frames) {
            if (frame.visualPlayer() != null) {
                Map<UUID, VisualLease> watched = visualWatches.get(session);
                if (frame.visualLease() == null || watched == null || !frame.visualLease().equals(watched.get(frame.visualPlayer()))) continue;
            }
            byte[] encoded;
            try {
                encoded = gson.toJson(frame.payload()).getBytes(StandardCharsets.UTF_8);
            } catch (RuntimeException failure) {
                Log.warn("Could Not Encode Player Update");
                if (frame.payload() instanceof Map<?, ?> response && "player_control_response".equals(response.get("type"))) {
                    session.getConnection().getFrameSender().close(1011, "Player Response Could Not Be Encoded");
                    return;
                }
                continue;
            }
            if (count > 0 && batch.size() + encoded.length + 3 > limit) {
                batch.write(']');
                batch.write('}');
                if (!sendBytes(session, batch.toByteArray())) return;
                batch.reset();
                batch.writeBytes(prefix);
                count = 0;
            }
            if (prefix.length + encoded.length + 2 > limit) {
                if (!sendBytes(session, encoded)) return;
                continue;
            }
            if (count++ > 0) batch.write(',');
            batch.writeBytes(encoded);
        }
        if (count > 0) {
            batch.write(']');
            batch.write('}');
            sendBytes(session, batch.toByteArray());
        }
    }

    private void sendPayload(Session session, Object payload) {
        long started = System.nanoTime();
        try {
            sendBytes(session, gson.toJson(payload).getBytes(StandardCharsets.UTF_8));
        } finally {
            recordEncoding(started);
        }
    }

    private byte[] encodePlayerFrame(byte[] payload) {
        if (payload.length > codec.getMaxDecompressedPayloadBytes()) throw new Codec.FrameTooLargeException("Player Update Exceeds Connection Limit");
        DataMessage message = new DataMessage();
        message.setChannel(channelId);
        message.setPayload(payload);
        return codec.encodeFrame(message, channelId, true);
    }

    private boolean sendBytes(Session session, byte[] payload) {
        if (!session.getConnection().isOpen()) return false;
        try {
            return sendFrame(session, encodePlayerFrame(payload));
        } catch (Codec.FrameTooLargeException failure) {
            session.getConnection().getFrameSender().close(1009, "Player Update Exceeds Connection Limit");
            return false;
        } catch (RuntimeException failure) {
            session.getConnection().getFrameSender().close(1011, "Player Update Could Not Be Encoded");
            return false;
        }
    }

    private boolean sendFrame(Session session, byte[] frame) {
        if (!session.getConnection().isOpen()) return false;
        try {
            session.getConnection().getFrameSender().send(frame);
            sentBytes += frame.length;
            sentFrames++;
            return true;
        } catch (RuntimeException failure) {
            session.getConnection().getFrameSender().close(1011, "Player Update Could Not Be Sent");
            return false;
        }
    }

    private void recordCapture(long started) {
        if (diagnosticSessions.isEmpty()) return;
        long elapsed = Math.max(0, System.nanoTime() - started);
        captureNanos += elapsed;
        capturePeak = Math.max(capturePeak, elapsed);
        captureCount++;
    }

    private void recordEncoding(long started) {
        if (diagnosticSessions.isEmpty()) return;
        long elapsed = Math.max(0, System.nanoTime() - started);
        encodeNanos += elapsed;
        encodePeak = Math.max(encodePeak, elapsed);
        encodeCount++;
    }

    private void publishMetrics() {
        long now = System.nanoTime();
        long elapsed = Math.max(1, now - metricsAt);
        diagnosticSessions.removeIf(session -> !session.getConnection().isOpen());
        if (diagnosticSessions.isEmpty()) {
            resetMetrics(now);
            return;
        }
        int subscriptions = subscribedSessions.size() + streamSessions.size() + mapSessions.size();
        for (Set<UUID> watched : watchedPlayers.values()) subscriptions += watched.size();
        for (Map<UUID, VisualLease> watched : visualWatches.values()) subscriptions += watched.size();
        int pending = pendingLiveBroadcasts.size();
        for (List<PendingFrame> frames : pendingFrames.values()) pending += frames.size();
        for (LiveStream live : liveStreams.values()) {
            pending += live.pending.size();
            for (LiveBatch batch : live.outstanding.values()) pending += batch.receipts().size();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "player_stream_status");
        data.put("version", 1);
        data.put("serverTick", Bukkit.getCurrentTick());
        data.put("captureMs", captureCount == 0 ? 0d : captureNanos / (captureCount * 1_000_000d));
        data.put("capturePeakMs", capturePeak / 1_000_000d);
        data.put("encodeMs", encodeCount == 0 ? 0d : encodeNanos / (encodeCount * 1_000_000d));
        data.put("encodePeakMs", encodePeak / 1_000_000d);
        data.put("bytesPerSecond", Math.round(sentBytes * 1_000_000_000d / elapsed));
        data.put("framesPerSecond", Math.round(sentFrames * 1_000_000_000d / elapsed));
        data.put("subscriptions", subscriptions);
        data.put("pendingUpdates", pending);
        resetMetrics(now);
        long sampledAt = System.currentTimeMillis();
        for (Session session : diagnosticSessions) sendReplaceable(session, null, "status", data, sampledAt, null);
    }

    private void resetMetrics(long now) {
        metricsAt = now;
        captureNanos = capturePeak = captureCount = encodeNanos = encodePeak = encodeCount = sentBytes = sentFrames = 0;
    }

    private static final class LiveStream {
        private final String id = UUID.randomUUID().toString();
        private final Map<LiveKey, LiveSample> pending = new LinkedHashMap<>();
        private final Map<String, LiveBatch> outstanding = new LinkedHashMap<>();
        private final Map<UUID, Long> baselines = new HashMap<>();
        private final Map<UUID, Long> baselineEpochs = new HashMap<>();
        private final Set<UUID> resyncing = ConcurrentHashMap.newKeySet();
        private final Set<UUID> dossiers = ConcurrentHashMap.newKeySet();
        private final Map<UUID, Long> oneShots = new HashMap<>();
        private LiveCandidate prepared;
        private long sequence;
        private long epoch;
        private long baselineStamp;
        private boolean active;
        private boolean terminal;
    }

    private record LiveKey(UUID playerId, String category) {}
    private record LiveSample(long version, long sampledAt, byte[] encoded, VisualLease lease, InventoryState inventory, long epoch) {}
    private record LiveReceipt(UUID playerId, long version, long revision, long epoch, boolean baseline) {}
    private record LiveBatch(List<LiveReceipt> receipts) {}
    private record LiveAck(String streamId, String sequence, boolean applied) {}
    private record LiveCandidate(String sequence, Map<LiveKey, Long> selected, List<LiveReceipt> receipts,
                                 long baselineStamp, int limit, byte[] frame) {}
    private static final class VisualLease {
        private final long startedNanos = System.nanoTime();
        private final Map<String, PlayerPreviewScene> scenes = new LinkedHashMap<>();

        void cancel() {
            for (var scene : scenes.values()) scene.preview().cancel();
        }
    }
    private record PendingFrame(Object payload, UUID visualPlayer, VisualLease visualLease) {}
    private record PendingLive(Player player, int tick) {}
    private record PendingContainer(Player player, InventoryView view, Component title, int tick) {}

    private record ItemState(ItemStack[] slots, List<Map<String, Object>> encoded, List<Map<String, Object>> items) {}
    private record InventoryState(ItemState storage, ItemState armor, ItemState offhand, ItemState ender, long revision, byte[] encoded) {}

    private static final class ContainerState {
        private final InventoryView view;
        private final long id;
        private final int reportedSlots;
        private final ItemStack[] slots;
        private final List<Map<String, Object>> items = new ArrayList<>();
        private Component sourceTitle;
        private String sourceLegacyTitle;
        private Map<String, Object> title;
        private Map<String, Integer> properties;
        private ItemStack cursor;
        private Map<String, Object> cursorData;
        private long revision;

        private ContainerState(InventoryView view, int slots, long id, long revision) {
            this.view = view;
            this.id = id;
            this.reportedSlots = view.countSlots();
            this.slots = new ItemStack[slots];
            this.revision = revision;
        }
    }

    private static final class VisualState {
        private PendingContainer pendingContainer;
        private Block breaking;
        private long motionEpoch;
        private boolean resetMotion;
        private ContainerState container;
        private long containerId;
        private long containerRevision;
        private World world;
        private double x;
        private double y;
        private double z;
        private int sampleTick = Integer.MIN_VALUE;
        private int mainHandTick = Integer.MIN_VALUE;
        private int offhandTick = Integer.MIN_VALUE;
        private int mainHandSwingTick = Integer.MIN_VALUE;
        private int offhandSwingTick = Integer.MIN_VALUE;
        private int hurtTick = Integer.MIN_VALUE;
        private int deathTick = Integer.MIN_VALUE;
        private float walkPosition;
        private float walkSpeed;
        private Map<String, Object> pose = Map.of();
    }

    private static class TrackingRequest {
        private String type;
        private String requestId;
        private String action;
        private String playerId;
        private String playerName;
        private boolean online;
        private String slot;
        private String itemId;
        private int count;
        private long baseInventoryRevision = -1L;
        private Map<String, Object> item;
        private List<InventoryEditRequest> edits;
        private List<InventoryEditRequest> drops;
        private String worldName;
        private String key;
        private String value;
        private int historyVersion;
        private String watchId;
        private String recordingId;
        private String order;
        private String captureSettings, recordingSearch, recordingFilter;
        private String recordingWorld, recordingAuthority, recordingIncarnation, recordingTick, recordingSequence;
        private int recordingCatalogVersion;
        private long since;
        private int page, part;
        private boolean baseline, packedTerrain;
        private int recordingVisibilityVersion, playerRecordingSparseVersion;
        private String viewId;
        private int playerSections;
        private boolean compactCells;
        private boolean sampleLight;
        private boolean waterFaces;
        private int actorLimit;
        private int movementTicks = 1;
        private int entityTicks = 2;
        private boolean mapView;
        private boolean entities = true;
        private Boolean particles;
        private boolean sounds;
        private boolean objects;
        private boolean displays;
        private float yaw;
        private float pitch;
        private float distance = -1;
        private float aspect;
        private float fov = PlayerSceneView.EYE_FOV;
        private boolean enabled;
        private String scope;
        private Set<String> categories;

        private boolean validCamera() {
            return Float.isFinite(yaw) && Float.isFinite(pitch) && Float.isFinite(distance) && Float.isFinite(aspect) && Float.isFinite(fov) && distance >= 0 && aspect > 0;
        }

        private void applyCamera(PlayerPreviewScene view) {
            view.camera(yaw % 360f, distance == 0 ? Math.clamp(pitch, -90, 90) : Math.clamp(pitch, PlayerSceneView.MIN_PITCH, PlayerSceneView.MAX_PITCH),
                    distance == 0 ? 0 : Math.clamp(distance, PlayerSceneView.MIN_DISTANCE, PlayerSceneView.MAX_DISTANCE),
                    Math.clamp(aspect, PlayerSceneView.MIN_ASPECT, PlayerSceneView.MAX_LIVE_ASPECT),
                    Math.clamp(fov, PlayerSceneView.MIN_EYE_FOV, PlayerSceneView.MAX_VIEW_FOV));
        }
    }

    private static class InventoryEditRequest {
        private String slot;
        private String itemId;
        private int count;
        private Map<String, Object> item;
    }
}
