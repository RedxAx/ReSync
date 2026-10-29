package restudio.resync.world;

import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameMode;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Ambient;
import org.bukkit.entity.Animals;
import org.bukkit.entity.Axolotl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.entity.WaterMob;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import restudio.resync.Log;
import restudio.resync.ReSync;
import restudio.resync.network.paper.PaperPlayerDataMutationAdmission;
import restudio.resync.player.PlayerTrackingService;
import restudio.resync.storage.AsyncStorageExecutor;
import restudio.resync.worldgen.WorldGenProjectStorage;
import restudio.resync.worldgen.WorldGenGeneratedOutputController;
import restudio.resync.worldgen.contract.WorldGenGenerationMode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.datapack.WorldGenBuildRecipe;
import restudio.resync.worldgen.datapack.WorldGenDatapackBuild;
import restudio.resync.worldgen.datapack.WorldGenDatapackCompiler;
import restudio.resync.worldgen.datapack.WorldGenDatapackInstaller;
import restudio.resync.worldgen.datapack.WorldGenInstalledDatapackCapability;
import restudio.resync.worldgen.generator.NodeGraphBiomeProvider;
import restudio.resync.worldgen.generator.NodeGraphChunkGenerator;
import restudio.resync.worldgen.pipeline.PipelineCompiler;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.TerrainPipelineHolder;
import restudio.resync.worldgen.runtime.WorldGenRuntimeRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

public class WorldManagementManager implements WorldManagementService, Listener, WorldManagementPersistenceParticipant.Controller {
    private static final String MODULE_ID = "worldManagement";
    private static final String GLOBAL_STATE_KEY = "__global__";
    private static final String WORLD_LOCATION_FACET = "worldLocation";
    private static final long PORTAL_COOLDOWN_MS = 1500L;
    private static final long FACET_UPDATE_INTERVAL_MS = 500L;
    private final ReSync plugin;
    private final PlayerTrackingService trackingService;
    private final WorldStateStorage storage;
    private final AsyncStorageExecutor storageExecutor = new AsyncStorageExecutor();
    private final WorldGenProjectStorage worldGenProjectStorage;
    private final WorldGenGeneratedOutputController generatedOutput;
    private final WorldGenDatapackCompiler worldGenDatapackCompiler;
    private final WorldGenInstalledDatapackCapability worldGenDatapackInstaller;
    private final WorldMapService mapService;
    private final Map<String, WorldRegistryEntry> worlds = new ConcurrentHashMap<>();
    private final Map<String, WorldPortal> portals = new ConcurrentHashMap<>();
    private final Map<String, WorldInventoryGroup> inventoryGroups = new ConcurrentHashMap<>();
    private final Map<String, WorldSignPortal> signPortals = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, WorldPlayerState>> playerStates = new ConcurrentHashMap<>();
    private final List<WorldManagementListener> listeners = new CopyOnWriteArrayList<>();
    private final Map<UUID, Map<String, Long>> portalCooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, Long> facetUpdates = new ConcurrentHashMap<>();
    private volatile Map<String, List<WorldPortal>> portalIndex = Map.of();
    private volatile BukkitTask lockTask;
    private volatile Object economy;
    private volatile WorldExternalPersistenceCapability externalPersistenceCapability;
    private final PaperPlayerDataMutationAdmission playerDataAdmission = PaperPlayerDataMutationAdmission.shared();

    public WorldManagementManager(ReSync plugin, Path dataRoot, PlayerTrackingService trackingService,
                                  WorldGenProjectStorage worldGenProjectStorage,
                                  WorldExternalPersistenceCapability externalPersistenceCapability,
                                  WorldGenGeneratedOutputController generatedOutput,
                                  WorldGenInstalledDatapackCapability worldGenDatapackInstaller) {
        this.plugin = plugin;
        this.trackingService = trackingService;
        this.externalPersistenceCapability = Objects.requireNonNull(externalPersistenceCapability, "externalPersistenceCapability");
        this.storage = new WorldStateStorage(dataRoot);
        if (worldGenProjectStorage == null) {
            throw new IllegalArgumentException("WorldGen project storage is required");
        }
        this.worldGenProjectStorage = worldGenProjectStorage;
        this.generatedOutput = Objects.requireNonNull(generatedOutput, "generatedOutput");
        this.worldGenDatapackCompiler = new WorldGenDatapackCompiler(plugin);
        this.worldGenDatapackInstaller = Objects.requireNonNull(worldGenDatapackInstaller, "worldGenDatapackInstaller");
        this.mapService = new DefaultWorldMapService();
        replaceMetadata(storage.loadState());
        mapService.registerExtension(new WorldPortalMapExtension(this));
        mapService.registerExtension(new WorldPlayersMapExtension(trackingService));
    }

    @Override
    public WorldMapService getMapService() {
        return mapService;
    }

    @Override
    public Path persistenceRoot() {
        return storage.getRootPath();
    }

    @Override
    public void flushPersistence() throws IOException {
        storageExecutor.flush();
        storage.flushPersistence();
    }

    @Override
    public void quiescePersistence() throws IOException {
        storageExecutor.flush();
        storage.quiescePersistence();
    }

    @Override
    public void resumePersistence() throws IOException {
        storage.resumePersistence();
    }

    @Override
    public synchronized void rebindPersistence(Path activeRoot) throws IOException {
        Path previousRoot = storage.getRootPath();
        MetadataSnapshot previous = snapshotMetadata();
        WorldStateStorage.State candidate = storage.readCandidateState(activeRoot);
        validateCandidateMetadata(candidate);
        try {
            storage.rebindPersistence(activeRoot);
            replaceMetadata(candidate);
        } catch (IOException | RuntimeException failure) {
            try {
                storage.rebindPersistence(previousRoot);
            } catch (IOException | RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            try {
                replaceMetadata(previous);
            } catch (RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            if (failure instanceof IOException ioException) {
                throw ioException;
            }
            throw (RuntimeException) failure;
        }
    }

    @Override
    public void healthCheckPersistence() throws IOException {
        storage.healthCheckPersistence();
    }

    public void bindExternalPersistence(WorldExternalPersistenceCapability capability) {
        this.externalPersistenceCapability = Objects.requireNonNull(capability, "capability");
    }

    public void bindExternalPersistence(WorldExternalPersistenceAdapterRegistration registration,
                                        WorldExternalPersistenceAdapter adapter,
                                        Collection<WorldExternalPersistenceCapability.WorldRoot> roots) throws IOException {
        externalPersistenceCapability.bind(registration, adapter, roots);
    }

    public void registerExternalWorldRoot(String worldName, Path worldRoot) throws IOException {
        externalPersistenceCapability.registerWorld(worldName, worldRoot);
    }

    public void clearExternalPersistence() {
        this.externalPersistenceCapability = WorldExternalPersistenceCapability.unavailable();
    }

    public WorldExternalPersistenceCapability externalPersistence() {
        return externalPersistenceCapability;
    }

    public WorldExternalPersistenceCapability.Health externalPersistenceHealth() {
        return externalPersistence().health();
    }

    public void drainExternalPersistence(Duration timeout) throws IOException {
        requireExternalPersistence().drain(timeout);
    }

    public void saveExternalPersistence() throws IOException {
        requireExternalPersistence().save();
    }

    public void quiesceExternalPersistence() throws IOException {
        requireExternalPersistence().quiesce();
    }

    public void resumeExternalPersistence() throws IOException {
        requireExternalPersistence().resume();
    }

    public void healthCheckExternalPersistence() throws IOException {
        requireExternalPersistence().healthCheck();
    }

    public WorldExternalPersistenceCapability.ExternalWorldSnapshot snapshotExternalWorld(String worldName, Path destination)
        throws IOException {
        return requireExternalPersistence().snapshot(worldName, destination);
    }

    public void restoreExternalWorld(String worldName, WorldExternalPersistenceCapability.ExternalWorldSnapshot snapshot)
        throws IOException {
        requireExternalPersistence().restore(worldName, snapshot);
    }

    public void rebindExternalWorld(String worldName, Path worldRoot) throws IOException {
        requireExternalPersistence().rebindWorld(worldName, worldRoot);
    }

    public void rebindExternalPersistence(Map<String, Path> worldRoots) throws IOException {
        requireExternalPersistence().rebind(worldRoots);
    }

    private WorldExternalPersistenceCapability requireExternalPersistence() {
        return externalPersistenceCapability;
    }

    @Override
    public void addListener(WorldManagementListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    @Override
    public void removeListener(WorldManagementListener listener) {
        listeners.remove(listener);
    }

    @Override
    public WorldSnapshot createSnapshot() {
        return callSync(this::createSnapshotSync);
    }

    @Override
    public List<WorldGameRuleDescriptor> getGameRuleDescriptors() {
        return callSync(this::createGameRuleDescriptors);
    }

    @Override
    public List<WorldGeneratorDescriptor> getGeneratorDescriptors() {
        return callSync(this::createGeneratorDescriptors);
    }

    @Override
    public List<WorldPortal> getPortals() {
        List<WorldPortal> output = new ArrayList<>();
        for (WorldPortal portal : portals.values()) {
            output.add(portal.copy());
        }
        output.sort(portalComparator());
        return output;
    }

    @Override
    public List<WorldPortal> getPortalsByWorld(String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return List.of();
        }
        List<WorldPortal> source = portalIndex.get(worldKey(worldName));
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<WorldPortal> output = new ArrayList<>();
        for (WorldPortal portal : source) {
            output.add(portal.copy());
        }
        output.sort(portalComparator());
        return output;
    }

    @Override
    public WorldPortal getPortal(String portalIdOrName) {
        return callSync(() -> {
            PortalLookupResult lookup = findPortal(portalIdOrName);
            return lookup.portal() == null ? null : lookup.portal().copy();
        });
    }

    @Override
    public List<WorldInventoryGroup> getInventoryGroups() {
        List<WorldInventoryGroup> output = new ArrayList<>();
        for (WorldInventoryGroup group : inventoryGroups.values()) {
            output.add(group.copy());
        }
        output.sort(Comparator.comparing(WorldInventoryGroup::getDisplayName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(WorldInventoryGroup::getGroupId, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return output;
    }

    @Override
    public List<WorldSignPortal> getSignPortals() {
        List<WorldSignPortal> output = new ArrayList<>();
        for (WorldSignPortal signPortal : signPortals.values()) {
            output.add(signPortal.copy());
        }
        output.sort(Comparator.comparing(WorldSignPortal::getWorldName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparingInt(WorldSignPortal::getY)
            .thenComparingInt(WorldSignPortal::getX)
            .thenComparingInt(WorldSignPortal::getZ));
        return output;
    }

    @Override
    public WorldOperationResult createWorld(String worldName, String seed, String environment, String generator) {
        return guardedWorldCreationMutation("createWorld", worldName == null ? List.of() : List.of(worldName),
            () -> callSync(() -> createWorldSync(worldName, seed, environment, generator, null)));
    }

    @Override
    public WorldOperationResult createWorld(String worldName, String seed, String environment, String generator, String generatorConfig) {
        return guardedWorldCreationMutation("createWorld", worldName == null ? List.of() : List.of(worldName),
            () -> callSync(() -> createWorldSync(worldName, seed, environment, generator, generatorConfig)));
    }

    @Override
    public WorldOperationResult importUnregisteredWorlds() {
        List<String> folders = findUnregisteredWorldFolders();
        return folders.isEmpty() ? callSync(this::importUnregisteredWorldsSync)
            : guardedWorldCreationMutation("importUnregisteredWorlds", folders, () -> callSync(this::importUnregisteredWorldsSync));
    }

    @Override
    public WorldOperationResult scanUnregisteredWorlds() {
        return callSync(this::scanUnregisteredWorldsSync);
    }

    @Override
    public WorldOperationResult cloneWorldAsync(String sourceWorld, String targetWorld, boolean loadAfterClone) {
        WorldExternalPersistenceCapability capability = externalPersistenceCapability;
        try (WorldExternalPersistenceCapability.MutationLease ignored = capability.acquireClone("cloneWorld", sourceWorld, targetWorld)) {
            return cloneWorldWithoutExternalPersistence(sourceWorld, targetWorld, loadAfterClone);
        } catch (WorldExternalPersistenceCapability.IdentityRejectedException exception) {
            return WorldOperationResult.failure("cloneWorld", targetWorld, "WorldPersistenceIdentityRejected");
        } catch (WorldExternalPersistenceCapability.OperationRejectedException exception) {
            return WorldOperationResult.failure("cloneWorld", targetWorld, exception.code());
        }
    }

    private WorldOperationResult cloneWorldWithoutExternalPersistence(String sourceWorld, String targetWorld, boolean loadAfterClone) {
        ClonePreparation preparation = callSync(() -> prepareCloneWorld(sourceWorld, targetWorld));
        if (preparation.failure() != null) {
            return preparation.failure();
        }
        try {
            WorldFileUtil.copyDirectory(preparation.sourceFolder(), preparation.targetFolder());
            Files.deleteIfExists(preparation.targetFolder().resolve("uid.dat"));
            Files.deleteIfExists(preparation.targetFolder().resolve("session.lock"));
        } catch (Exception exception) {
            try {
                WorldFileUtil.deleteDirectory(preparation.targetFolder());
            } catch (Exception ignored) {
            }
            return WorldOperationResult.failure("cloneWorld", preparation.target(), "CloneFailed:" + exception.getMessage());
        }
        return callSync(() -> finishCloneWorld(preparation, loadAfterClone));
    }

    @Override
    public WorldOperationResult deleteWorld(String worldName, boolean deleteFiles, String fallbackWorld) {
        return guardedWorldMutation("deleteWorld", worldName,
            () -> callSync(() -> deleteWorldSync(worldName, deleteFiles, fallbackWorld)));
    }

    @Override
    public WorldOperationResult loadWorld(String worldName) {
        return guardedWorldMutation("loadWorld", worldName, () -> callSync(() -> loadWorldSync(worldName)));
    }

    @Override
    public WorldOperationResult unloadWorld(String worldName, String fallbackWorld) {
        return guardedWorldMutation("unloadWorld", worldName,
            () -> callSync(() -> unloadWorldSync(worldName, fallbackWorld)));
    }

    @Override
    public WorldOperationResult setGameRule(String worldName, String ruleName, String value) {
        return guardedWorldMutation("setGameRule", worldName,
            () -> callSync(() -> setGameRuleSync(worldName, ruleName, value)));
    }

    @Override
    public WorldOperationResult setGameRules(String worldName, Map<String, String> rules) {
        return guardedWorldMutation("setGameRules", worldName,
            () -> callSync(() -> setGameRulesSync(worldName, rules)));
    }

    @Override
    public WorldOperationResult setDifficulty(String worldName, String difficulty) {
        return guardedWorldMutation("setDifficulty", worldName,
            () -> callSync(() -> setDifficultySync(worldName, difficulty)));
    }

    @Override
    public WorldOperationResult setTimeLock(String worldName, boolean enabled, long lockedTime) {
        return guardedWorldMutation("setTimeLock", worldName,
            () -> callSync(() -> setTimeLockSync(worldName, enabled, lockedTime)));
    }

    @Override
    public WorldOperationResult setWeatherLock(String worldName, boolean enabled, boolean storm, boolean thundering) {
        return guardedWorldMutation("setWeatherLock", worldName,
            () -> callSync(() -> setWeatherLockSync(worldName, enabled, storm, thundering)));
    }

    @Override
    public WorldOperationResult setIsolatedPlayerState(String worldName, boolean enabled) {
        return guardedWorldMutation("setIsolatedPlayerState", worldName,
            () -> callSync(() -> setIsolatedPlayerStateSync(worldName, enabled)));
    }

    @Override
    public WorldOperationResult setWorldProfile(String worldName, WorldProfileSettings profileSettings) {
        return guardedWorldMutation("setWorldProfile", worldName,
            () -> callSync(() -> setWorldProfileSync(worldName, profileSettings)));
    }

    @Override
    public WorldOperationResult updateWorld(WorldRegistryEntry world) {
        String worldName = world == null ? null : world.getWorldName();
        return guardedWorldMutation("updateWorld", worldName,
            () -> callSync(() -> updateWorldSync(world)));
    }

    @Override
    public WorldOperationResult createPortal(WorldPortal portal) {
        return guardedWorldMutation("createPortal", portal == null ? List.of()
            : mergeWorldNames(mergeWorldNames(List.of(), portal.getSourceWorld()), portal.getDestinationWorld()),
            () -> callSync(() -> createPortalSync(portal)));
    }

    @Override
    public WorldOperationResult resizePortal(WorldPortal portal) {
        return guardedWorldMutation("resizePortal", portal == null ? List.of()
            : mergeWorldNames(mergeWorldNames(List.of(), portal.getSourceWorld()), portal.getDestinationWorld()),
            () -> callSync(() -> resizePortalSync(portal)));
    }

    @Override
    public WorldOperationResult deletePortal(String portalId) {
        return guardedWorldMutation("deletePortal", portalWorldNames(portalId), () -> callSync(() -> deletePortalSync(portalId)));
    }

    @Override
    public WorldOperationResult setPortalEnabled(String portalIdOrName, boolean enabled) {
        return guardedWorldMutation("setPortalEnabled", portalWorldNames(portalIdOrName),
            () -> callSync(() -> setPortalEnabledSync(portalIdOrName, enabled)));
    }

    @Override
    public WorldOperationResult setPortalDestination(String portalIdOrName, String destinationWorld, double destinationX, double destinationY, double destinationZ,
                                                     float destinationYaw, float destinationPitch) {
        return guardedWorldMutation("setPortalDestination", mergeWorldNames(portalWorldNames(portalIdOrName), destinationWorld),
            () -> callSync(() -> setPortalDestinationSync(portalIdOrName, destinationWorld, destinationX, destinationY, destinationZ, destinationYaw, destinationPitch)));
    }

    @Override
    public WorldOperationResult setPortalBounds(String portalIdOrName, String sourceWorld, double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        return guardedWorldMutation("setPortalBounds", mergeWorldNames(portalWorldNames(portalIdOrName), sourceWorld),
            () -> callSync(() -> setPortalBoundsSync(portalIdOrName, sourceWorld, minX, minY, minZ, maxX, maxY, maxZ)));
    }

    @Override
    public WorldOperationResult teleportPlayerToWorld(String playerName, String worldName, Double x, Double y, Double z, Float yaw, Float pitch) {
        return guardedWorldMutation("teleportPlayerToWorld", worldName,
            () -> callSync(() -> teleportPlayerToWorldSync(playerName, worldName, x, y, z, yaw, pitch)));
    }

    @Override
    public WorldOperationResult teleportPlayerToWorldSpawn(String playerName, String worldName) {
        return guardedWorldMutation("teleportPlayerToWorldSpawn", worldName,
            () -> callSync(() -> teleportPlayerToWorldSpawnSync(playerName, worldName)));
    }

    @Override
    public WorldOperationResult teleportPlayerToPortal(String playerName, String portalIdOrName) {
        return guardedWorldMutation("teleportPlayerToPortal", portalWorldNames(portalIdOrName),
            () -> callSync(() -> teleportPlayerToPortalSync(playerName, portalIdOrName)));
    }

    @Override
    public WorldOperationResult createInventoryGroup(WorldInventoryGroup group) {
        return guardedWorldMutation("createInventoryGroup", group == null ? null : group.getWorlds(),
            () -> callSync(() -> createInventoryGroupSync(group)));
    }

    @Override
    public WorldOperationResult updateInventoryGroup(WorldInventoryGroup group) {
        return guardedWorldMutation("updateInventoryGroup", group == null ? null : group.getWorlds(),
            () -> callSync(() -> updateInventoryGroupSync(group)));
    }

    @Override
    public WorldOperationResult deleteInventoryGroup(String groupId) {
        return guardedWorldMutation("deleteInventoryGroup", inventoryGroupWorldNames(groupId),
            () -> callSync(() -> deleteInventoryGroupSync(groupId)));
    }

    @Override
    public WorldOperationResult createSignPortal(WorldSignPortal signPortal) {
        return guardedWorldMutation("createSignPortal", signPortal == null ? null : signPortal.getWorldName(),
            () -> callSync(() -> createSignPortalSync(signPortal)));
    }

    @Override
    public WorldOperationResult deleteSignPortal(String signId) {
        return guardedWorldMutation("deleteSignPortal", signPortalWorldName(signId),
            () -> callSync(() -> deleteSignPortalSync(signId)));
    }

    @Override
    public WorldOperationResult whoWorld(String worldName) {
        return callSync(() -> whoWorldSync(worldName));
    }

    @Override
    public WorldOperationResult purgeWorld(String worldName, boolean monsters, boolean animals, boolean ambient, boolean misc, boolean vehicles, boolean items) {
        return guardedWorldMutation("purgeWorld", worldName,
            () -> callSync(() -> purgeWorldSync(worldName, monsters, animals, ambient, misc, vehicles, items)));
    }

    @Override
    public void start() {
        callSync(() -> {
            Bukkit.getPluginManager().registerEvents(this, plugin);
            if (externalPersistenceCapability.normalMutationAdmissionOpen()) {
                bootstrapLoadedWorlds();
            }
            if (lockTask != null) {
                lockTask.cancel();
            }
            lockTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
            publishSnapshotEvent();
            return null;
        });
    }

    @Override
    public void stop() {
        callSync(() -> {
            Throwable failure = null;
            try {
                HandlerList.unregisterAll(this);
                if (lockTask != null) {
                    lockTask.cancel();
                    lockTask = null;
                }
                try (EventMutationScope mutation = beginEventMutation("stop", List.copyOf(worlds.keySet()))) {
                    if (mutation != null) {
                        storageExecutor.flush();
                        persistAll();
                    }
                }
            } catch (IOException | RuntimeException | Error exception) {
                failure = exception;
            } finally {
                try {
                    storageExecutor.shutdown();
                } catch (IOException exception) {
                    if (failure == null) {
                        failure = exception;
                    } else {
                        failure.addSuppressed(exception);
                    }
                }
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException exception) {
                throw exception;
            }
            if (failure != null) {
                throw new IllegalStateException("Failed to stop world management storage", failure);
            }
            return null;
        });
    }

    @Override
    public void tick() {
        List<String> names = worlds.keySet().stream().toList();
        List<WorldExternalPersistenceCapability.MutationLease> leases = acquireWorldLeases("tick", names);
        if (leases == null) {
            return;
        }
        try {
            applyLocksTick();
        } finally {
            leases.forEach(WorldExternalPersistenceCapability.MutationLease::close);
        }
    }

    public void reconcileStoredItems(UnaryOperator<ItemStack> transformer) {
        if (transformer == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("reconcileStoredItems", worlds.keySet());
        if (mutation == null) {
            return;
        }
        try (mutation) {
            callSync(() -> {
                boolean changed = false;
                for (Map<String, WorldPlayerState> states : playerStates.values()) {
                    if (states == null) {
                        continue;
                    }
                    for (WorldPlayerState state : states.values()) {
                        changed |= reconcileStoredStateItems(state, transformer);
                    }
                }
                if (changed) {
                    persistPlayerStatesAsync();
                }
                return null;
            });
        }
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        World world = event.getWorld();
        if (world == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("worldLoad", List.of(world.getName()));
        if (mutation == null) {
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldRegistryEntry entry = getOrCreateEntry(world.getName());
            syncEntryFromWorld(entry, world);
            applyEntryState(entry, world);
            persistWorldsAsync();
            publishMessage(WorldChannelMessage.event("worldLoaded", buildWorldStatePayload(entry)));
            publishSnapshotEvent();
        }
    }

    @EventHandler
    public void onWorldUnload(WorldUnloadEvent event) {
        String worldName = event.getWorld().getName();
        EventMutationScope mutation = beginEventMutation("worldUnload", List.of(worldName));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldRegistryEntry entry = getOrCreateEntry(worldName);
            entry.setLoaded(false);
            entry.setUpdatedAt(System.currentTimeMillis());
            persistWorldsAsync();
            publishMessage(WorldChannelMessage.event("worldUnloaded", buildWorldStatePayload(entry)));
            publishSnapshotEvent();
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String targetWorld = player.getWorld().getName();
        EventMutationScope mutation = beginEventMutation("playerJoin", List.of(targetWorld));
        if (mutation == null) {
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            initializePlayerState(player, targetWorld);
            enforceWorldProfile(player, targetWorld, false, false);
            updatePlayerFacet(player, true);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (player == null || player.getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("playerQuit", List.of(player.getWorld().getName()));
        if (mutation == null) {
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            captureWorldState(player, player.getWorld().getName());
            persistPlayerStatesAsync();
            portalCooldowns.remove(player.getUniqueId());
            facetUpdates.remove(player.getUniqueId());
            if (trackingService != null) {
                trackingService.removeFacetAsync(player.getUniqueId(), WORLD_LOCATION_FACET)
                    .whenComplete((ignored, failure) -> {
                        if (failure != null) Log.warn("World Player Location Could Not Be Removed: " + failure.getMessage());
                    });
            }
        }
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        String fromWorld = event.getFrom() == null ? null : event.getFrom().getName();
        String targetWorld = player.getWorld().getName();
        EventMutationScope mutation = beginEventMutation("playerChangedWorld", mergeWorldNames(mergeWorldNames(List.of(), fromWorld), targetWorld));
        if (mutation == null) {
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            handleWorldTransition(player, fromWorld, targetWorld);
            enforceWorldProfile(player, targetWorld, true, true);
            updatePlayerFacet(player, true);
        }
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        if (player == null) {
            return;
        }
        if (player.getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("playerRespawn", List.of(player.getWorld().getName()));
        if (mutation == null) {
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldProfileSettings profile = profileFor(player.getWorld() == null ? null : player.getWorld().getName());
            if (profile != null && profile.getRespawnWorld() != null && !profile.getRespawnWorld().isBlank()) {
                World targetWorld = ensureWorldLoaded(profile.getRespawnWorld(), "respawnWorld");
                if (targetWorld != null) {
                    event.setRespawnLocation(resolveProfileSpawn(targetWorld, profile));
                    return;
                }
            }
            if (profile != null && profile.isCustomSpawnEnabled()) {
                event.setRespawnLocation(resolveProfileSpawn(player.getWorld(), profile));
            }
        }
    }

    @EventHandler
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getTo().getWorld() == null || event.getPlayer() == null) {
            return;
        }
        Player player = event.getPlayer();
        String targetWorld = event.getTo().getWorld().getName();
        String sourceWorld = player.getWorld() == null ? null : player.getWorld().getName();
        EventMutationScope mutation = beginEventMutation("playerTeleport", mergeWorldNames(mergeWorldNames(List.of(), sourceWorld), targetWorld));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldProfileSettings profile = profileFor(targetWorld);
            if (!canAccessWorld(player, targetWorld, profile)) {
                event.setCancelled(true);
                if (profile != null) {
                    sendPlayerMessage(player, profile.getDenyMessage(), targetWorld, "Access Denied");
                }
            }
        }
    }

    @EventHandler
    public void onPlayerMove(PlayerMoveEvent event) {
        if (event.getTo() == null) {
            return;
        }
        if (event.getFrom().getWorld() == event.getTo().getWorld()
            && event.getFrom().getBlockX() == event.getTo().getBlockX()
            && event.getFrom().getBlockY() == event.getTo().getBlockY()
            && event.getFrom().getBlockZ() == event.getTo().getBlockZ()) {
            return;
        }
        String sourceWorld = event.getFrom().getWorld() == null ? null : event.getFrom().getWorld().getName();
        String targetWorld = event.getTo().getWorld() == null ? null : event.getTo().getWorld().getName();
        EventMutationScope mutation = beginEventMutation("playerMove", mergeWorldNames(mergeWorldNames(List.of(), sourceWorld), targetWorld));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            tryPortalTeleport(event.getPlayer(), event.getTo());
            updatePlayerFacet(event.getPlayer(), false);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onVehicleMove(VehicleMoveEvent event) {
        if (event.getTo() == null || event.getVehicle() == null) {
            return;
        }
        if (event.getFrom().getWorld() == event.getTo().getWorld()
            && event.getFrom().getBlockX() == event.getTo().getBlockX()
            && event.getFrom().getBlockY() == event.getTo().getBlockY()
            && event.getFrom().getBlockZ() == event.getTo().getBlockZ()) {
            return;
        }
        String sourceWorld = event.getFrom().getWorld() == null ? null : event.getFrom().getWorld().getName();
        String targetWorld = event.getTo().getWorld() == null ? null : event.getTo().getWorld().getName();
        EventMutationScope mutation = beginEventMutation("vehicleMove", mergeWorldNames(mergeWorldNames(List.of(), sourceWorld), targetWorld));
        if (mutation == null) {
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            tryVehiclePortalTeleport(event.getVehicle(), event.getTo());
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent event) {
        if (event.getFrom() == null || event.getFrom().getWorld() == null) {
            event.setCancelled(true);
            return;
        }
        EventMutationScope mutation = beginEventMutation("playerPortal", List.of(event.getFrom().getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            Location destination = resolveLinkedPortalDestination(event.getPlayer(), event.getFrom(), event.getCause());
            if (destination != null) {
                event.setTo(destination);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFoodLevelChange(FoodLevelChangeEvent event) {
        if (!(event.getEntity() instanceof Player player) || player.getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("foodLevelChange", List.of(player.getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldProfileSettings profile = profileFor(player.getWorld().getName());
            if (profile == null || profile.isHungerEnabled()) {
                return;
            }
            if (event.getFoodLevel() < player.getFoodLevel()) {
                event.setCancelled(true);
                event.setFoodLevel(player.getFoodLevel());
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityRegainHealth(EntityRegainHealthEvent event) {
        if (!(event.getEntity() instanceof Player player) || player.getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("entityRegainHealth", List.of(player.getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldProfileSettings profile = profileFor(player.getWorld().getName());
            if (profile == null || profile.isAutoHealEnabled()) {
                return;
            }
            EntityRegainHealthEvent.RegainReason reason = event.getRegainReason();
            if (reason == EntityRegainHealthEvent.RegainReason.SATIATED || reason == EntityRegainHealthEvent.RegainReason.REGEN) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        if (event.getLocation() == null || event.getLocation().getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("creatureSpawn", List.of(event.getLocation().getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldProfileSettings profile = profileFor(event.getLocation().getWorld().getName());
            if (profile == null) {
                return;
            }
            if (event.getEntity() instanceof Monster && !profile.isMonsterSpawnsEnabled()) {
                event.setCancelled(true);
                return;
            }
            if ((event.getEntity() instanceof Animals || event.getEntity() instanceof Ambient || event.getEntity() instanceof WaterMob || event.getEntity() instanceof Axolotl)
                && !profile.isAnimalSpawnsEnabled()) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntitySpawn(EntitySpawnEvent event) {
        if (event.getLocation() == null || event.getLocation().getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("entitySpawn", List.of(event.getLocation().getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            Entity entity = event.getEntity();
            if (entity instanceof Player || entity instanceof LivingEntity) {
                return;
            }
            WorldProfileSettings profile = profileFor(event.getLocation().getWorld().getName());
            if (profile == null || profile.isNonLivingEntitySpawnsEnabled()) {
                return;
            }
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerBedEnter(PlayerBedEnterEvent event) {
        Player player = event.getPlayer();
        if (player == null || player.getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("playerBedEnter", List.of(player.getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            WorldProfileSettings profile = profileFor(player.getWorld().getName());
            if (profile == null || profile.isBedRespawnEnabled()) {
                return;
            }
            event.setCancelled(true);
            sendPlayerMessage(player, profile.getDenyMessage(), player.getWorld().getName(), "Beds Disabled");
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null || event.getPlayer() == null || event.getPlayer().getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("playerInteract", List.of(event.getPlayer().getWorld().getName()));
        if (mutation == null) {
            event.setCancelled(true);
            return;
        }
        mutation.deferToNextTick();
        try (mutation) {
            if (event.getClickedBlock().getState() instanceof Sign) {
                WorldSignPortal signPortal = findSignPortal(event.getClickedBlock());
                if (signPortal != null && signPortal.isEnabled()) {
                    event.setCancelled(true);
                    WorldPortal portal = resolveSignPortalDestination(signPortal);
                    if (portal != null) {
                        usePortal(event.getPlayer(), portal, "signPortalTeleport");
                    }
                    return;
                }
            }
            if (event.getClickedBlock().getType() != Material.RESPAWN_ANCHOR) {
                return;
            }
            WorldProfileSettings profile = profileFor(event.getPlayer().getWorld().getName());
            if (profile == null || profile.isAnchorRespawnEnabled()) {
                return;
            }
            event.setCancelled(true);
            sendPlayerMessage(event.getPlayer(), profile.getDenyMessage(), event.getPlayer().getWorld().getName(), "Respawn Anchors Disabled");
        }
    }

    private WorldSnapshot createSnapshotSync() {
        bootstrapLoadedWorlds();
        WorldSnapshot snapshot = new WorldSnapshot();
        List<WorldRegistryEntry> worldEntries = new ArrayList<>();
        for (WorldRegistryEntry entry : worlds.values()) {
            worldEntries.add(entry.copy());
        }
        worldEntries.sort(Comparator.comparing(WorldRegistryEntry::getWorldName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        List<WorldDashboardEntry> dashboardEntries = new ArrayList<>();
        for (WorldRegistryEntry entry : worldEntries) {
            dashboardEntries.add(buildDashboardEntry(entry));
        }
        List<WorldPortal> portalEntries = new ArrayList<>();
        for (WorldPortal portal : portals.values()) {
            portalEntries.add(portal.copy());
        }
        portalEntries.sort(Comparator.comparing(WorldPortal::getPortalName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        List<WorldInventoryGroup> inventoryGroupEntries = new ArrayList<>();
        for (WorldInventoryGroup group : inventoryGroups.values()) {
            inventoryGroupEntries.add(group.copy());
        }
        inventoryGroupEntries.sort(Comparator.comparing(WorldInventoryGroup::getDisplayName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(WorldInventoryGroup::getGroupId, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        List<WorldSignPortal> signPortalEntries = new ArrayList<>();
        for (WorldSignPortal signPortal : signPortals.values()) {
            signPortalEntries.add(signPortal.copy());
        }
        signPortalEntries.sort(Comparator.comparing(WorldSignPortal::getWorldName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparingInt(WorldSignPortal::getY)
            .thenComparingInt(WorldSignPortal::getX)
            .thenComparingInt(WorldSignPortal::getZ));
        snapshot.setWorlds(worldEntries);
        snapshot.setDashboard(dashboardEntries);
        snapshot.setPortals(portalEntries);
        snapshot.setInventoryGroups(inventoryGroupEntries);
        snapshot.setSignPortals(signPortalEntries);
        snapshot.setGameRuleDescriptors(createGameRuleDescriptors());
        snapshot.setGeneratorDescriptors(createGeneratorDescriptors());
        snapshot.setGeneratorHints(createGeneratorHints());
        snapshot.setGeneratedAt(System.currentTimeMillis());
        return snapshot;
    }

    private WorldOperationResult createWorldSync(String worldName, String seed, String environment, String generator, String generatorConfig) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("createWorld", worldName, "InvalidWorldName");
        }
        if (Bukkit.getWorld(normalizedName) != null) {
            return WorldOperationResult.failure("createWorld", normalizedName, "WorldAlreadyLoaded");
        }
        Path folder = Bukkit.getWorldContainer().toPath().resolve(normalizedName);
        if (Files.exists(folder)) {
            return WorldOperationResult.failure("createWorld", normalizedName, "WorldFolderAlreadyExists");
        }
        WorldCreator creator = new WorldCreator(normalizedName);
        World.Environment parsedEnvironment = parseEnvironment(environment);
        if (parsedEnvironment != null) {
            creator.environment(parsedEnvironment);
        }
        Long parsedSeed = parseSeed(seed);
        if (parsedSeed != null) {
            creator.seed(parsedSeed);
        }
        WorldGenDatapackBuild worldGenDatapack;
        TerrainPipelineHolder worldGenPipeline;
        WorldGenGeneratedOutputController.Handoff generatedHandoff = null;
        try {
            worldGenPipeline = createWorldGenPipeline(generator, generatorConfig);
            PreparedWorldGenDatapack prepared = compileWorldGenDatapack(generator, generatorConfig, normalizedName);
            worldGenDatapack = prepared == null ? null : prepared.build();
            generatedHandoff = prepared == null ? null : prepared.handoff();
            if (generatedHandoff != null) {
                generatedHandoff.throwIfCancellationRequested();
            }
        } catch (RuntimeException exception) {
            if (generatedHandoff != null) {
                generatedHandoff.close();
            }
            return WorldOperationResult.failure("createWorld", normalizedName, "WorldGenPreparationFailed")
                .withData("errorCode", "WORLDGEN_PREPARATION_FAILED")
                .withData("details", exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage());
        }
        try {
            boolean vanillaWorldGen = worldGenDatapack != null
                && WorldGenGenerationMode.resolve(worldGenDatapack.getGenerationMode()) == WorldGenGenerationMode.VANILLA;
            if (vanillaWorldGen) {
                NamespacedKey dimensionKey = NamespacedKey.fromString(worldGenDatapack.getDimensionKey());
                if (dimensionKey == null) {
                    return WorldOperationResult.failure("createWorld", normalizedName, "WorldGenDimensionMissing");
                }
                creator = WorldCreator.ofNameAndKey(normalizedName, dimensionKey);
                if (parsedSeed != null) {
                    creator.seed(parsedSeed);
                }
            }
            ChunkGenerator chunkGenerator = worldGenPipeline != null
                ? new NodeGraphChunkGenerator(worldGenPipeline)
                : vanillaWorldGen ? null : createGenerator(generator, generatorConfig);
            if (worldGenPipeline != null) {
                creator.generator(chunkGenerator);
                creator.biomeProvider(new NodeGraphBiomeProvider(worldGenPipeline));
            } else if (chunkGenerator != null) {
                creator.generator(chunkGenerator);
            } else if (!vanillaWorldGen && generator != null && !generator.isBlank()) {
                creator.generator(generator);
            }
            World world = creator.createWorld();
            if (world == null) {
                return WorldOperationResult.failure("createWorld", normalizedName, "WorldCreationFailed");
            }
            if (worldGenPipeline != null) {
                WorldGenRuntimeRegistry.register(world, worldGenPipeline);
            } else if (chunkGenerator instanceof NodeGraphChunkGenerator nodeGraphChunkGenerator) {
                WorldGenRuntimeRegistry.register(world, nodeGraphChunkGenerator.getPipelineHolder());
            }
            WorldRegistryEntry entry = getOrCreateEntry(world.getName());
            syncEntryFromWorld(entry, world);
            entry.setGenerator(generator == null ? "" : generator);
            entry.setGeneratorConfig(generatorConfig == null ? "" : generatorConfig);
            persistWorlds();
            publishMessage(WorldChannelMessage.event("worldCreated", buildWorldStatePayload(entry)));
            publishSnapshotEvent();
            WorldOperationResult result = WorldOperationResult.success("createWorld", world.getName(), "WorldCreated").withData("world", entry.copy());
            if (worldGenDatapack != null) {
                result.withData("worldGenProjectId", worldGenDatapack.getProjectId())
                    .withData("worldGenDatapack", worldGenDatapack.getPackName())
                    .withData("worldGenDatapackFiles", worldGenDatapack.getFileCount())
                    .withData("worldGenWarnings", List.copyOf(worldGenDatapack.getWarnings()));
            }
            return result;
        } finally {
            if (generatedHandoff != null) {
                generatedHandoff.close();
            }
        }
    }

    private WorldOperationResult scanUnregisteredWorldsSync() {
        List<String> unregistered = findUnregisteredWorldFolders();
        unregistered.sort(String.CASE_INSENSITIVE_ORDER);
        return WorldOperationResult.success("scanUnregisteredWorlds", null, "ScanCompleted")
            .withData("worlds", unregistered)
            .withData("count", unregistered.size());
    }

    private WorldOperationResult importUnregisteredWorldsSync() {
        List<String> candidates = findUnregisteredWorldFolders();
        List<WorldRegistryEntry> imported = new ArrayList<>();
        for (String worldName : candidates) {
            WorldRegistryEntry entry = getOrCreateEntry(worldName);
            World loaded = Bukkit.getWorld(worldName);
            if (loaded != null) {
                syncEntryFromWorld(entry, loaded);
            } else {
                entry.setWorldName(worldName);
                if (entry.getEnvironment() == null || entry.getEnvironment().isBlank()) {
                    entry.setEnvironment(World.Environment.NORMAL.name());
                }
                if (entry.getDifficulty() == null || entry.getDifficulty().isBlank()) {
                    entry.setDifficulty(Difficulty.NORMAL.name());
                }
                entry.setLoaded(false);
                entry.setUpdatedAt(System.currentTimeMillis());
            }
            imported.add(entry.copy());
        }
        if (!imported.isEmpty()) {
            persistWorlds();
        }
        LinkedHashMap<String, Object> importedData = new LinkedHashMap<>();
        importedData.put("count", imported.size());
        importedData.put("worlds", imported);
        publishMessage(WorldChannelMessage.event("worldsImported", importedData));
        publishSnapshotEvent();
        return WorldOperationResult.success("importUnregisteredWorlds", null, "ImportCompleted")
            .withData("worlds", imported)
            .withData("count", imported.size());
    }

    private ClonePreparation prepareCloneWorld(String sourceWorld, String targetWorld) {
        String source = sanitizeWorldName(sourceWorld);
        String target = sanitizeWorldName(targetWorld);
        if (source == null || target == null) {
            return new ClonePreparation(source, target, null, null, null, WorldOperationResult.failure("cloneWorld", targetWorld, "InvalidWorldName"));
        }
        if (source.equalsIgnoreCase(target)) {
            return new ClonePreparation(source, target, null, null, null, WorldOperationResult.failure("cloneWorld", target, "SourceAndTargetMustDiffer"));
        }
        Path sourceFolder = Bukkit.getWorldContainer().toPath().resolve(source);
        Path targetFolder = Bukkit.getWorldContainer().toPath().resolve(target);
        if (!Files.exists(sourceFolder)) {
            return new ClonePreparation(source, target, sourceFolder, targetFolder, null, WorldOperationResult.failure("cloneWorld", target, "SourceWorldMissing"));
        }
        if (Files.exists(targetFolder) || worlds.containsKey(worldKey(target)) || Bukkit.getWorld(target) != null) {
            return new ClonePreparation(source, target, sourceFolder, targetFolder, null, WorldOperationResult.failure("cloneWorld", target, "TargetWorldAlreadyExists"));
        }
        World sourceLoaded = Bukkit.getWorld(source);
        if (sourceLoaded != null) {
            sourceLoaded.save();
        }
        WorldRegistryEntry sourceEntry = worlds.get(worldKey(source));
        return new ClonePreparation(source, target, sourceFolder, targetFolder, sourceEntry != null ? sourceEntry.copy() : null, null);
    }

    private WorldOperationResult finishCloneWorld(ClonePreparation preparation, boolean loadAfterClone) {
        WorldRegistryEntry targetEntry = getOrCreateEntry(preparation.target());
        targetEntry.setWorldName(preparation.target());
        WorldRegistryEntry sourceEntry = preparation.sourceEntry();
        if (sourceEntry != null) {
            targetEntry.setEnvironment(sourceEntry.getEnvironment());
            targetEntry.setDifficulty(sourceEntry.getDifficulty());
            targetEntry.setGenerator(sourceEntry.getGenerator());
            targetEntry.setGeneratorConfig(sourceEntry.getGeneratorConfig());
            targetEntry.setProfileSettings(sourceEntry.getProfileSettings());
            targetEntry.setGameRules(sourceEntry.getGameRules());
            targetEntry.setTimeLockEnabled(sourceEntry.isTimeLockEnabled());
            targetEntry.setLockedTime(sourceEntry.getLockedTime());
            targetEntry.setWeatherLockEnabled(sourceEntry.isWeatherLockEnabled());
            targetEntry.setLockedStorm(sourceEntry.isLockedStorm());
            targetEntry.setLockedThundering(sourceEntry.isLockedThundering());
            targetEntry.setIsolatedPlayerState(sourceEntry.isIsolatedPlayerState());
        }
        targetEntry.setLoaded(false);
        targetEntry.setUpdatedAt(System.currentTimeMillis());
        persistWorlds();
        publishMessage(WorldChannelMessage.event("worldCloned", buildWorldStatePayload(targetEntry)));
        if (loadAfterClone) {
            WorldOperationResult loadResult = loadWorldSync(preparation.target());
            if (!loadResult.isSuccess()) {
                return WorldOperationResult.failure("cloneWorld", preparation.target(), "CloneLoadFailed:" + loadResult.getMessage()).withData("world", targetEntry.copy());
            }
        } else {
            publishSnapshotEvent();
        }
        return WorldOperationResult.success("cloneWorld", preparation.target(), "WorldCloned").withData("world", targetEntry.copy());
    }

    private WorldOperationResult deleteWorldSync(String worldName, boolean deleteFiles, String fallbackWorld) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("deleteWorld", worldName, "InvalidWorldName");
        }
        World loaded = Bukkit.getWorld(normalizedName);
        if (loaded != null) {
            World fallback = resolveFallbackWorld(normalizedName, fallbackWorld);
            if (fallback == null) {
                return WorldOperationResult.failure("deleteWorld", normalizedName, "FallbackWorldMissing");
            }
            for (Player player : new ArrayList<>(loaded.getPlayers())) {
                mutatePlayer("world-delete-fallback", player, () -> player.teleport(fallback.getSpawnLocation()));
            }
            if (!Bukkit.unloadWorld(loaded, true)) {
                return WorldOperationResult.failure("deleteWorld", normalizedName, "WorldUnloadFailed");
            }
        }
        if (deleteFiles) {
            Path targetFolder = Bukkit.getWorldContainer().toPath().resolve(normalizedName);
            try {
                WorldFileUtil.deleteDirectory(targetFolder);
                LinkedHashMap<String, Object> data = new LinkedHashMap<>();
                data.put("worldName", normalizedName);
                publishMessage(WorldChannelMessage.event("worldFilesDeleted", data));
            } catch (Exception exception) {
                return WorldOperationResult.failure("deleteWorld", normalizedName, "DeleteFilesFailed:" + exception.getMessage());
            }
        }
        worlds.remove(worldKey(normalizedName));
        for (Map<String, WorldPlayerState> states : playerStates.values()) {
            if (states != null) {
                states.remove(normalizedName);
            }
        }
        int removedPortals = 0;
        for (WorldPortal portal : new ArrayList<>(portals.values())) {
            if (equalsWorld(portal.getSourceWorld(), normalizedName) || equalsWorld(portal.getDestinationWorld(), normalizedName)) {
                portals.remove(portal.getPortalId());
                removedPortals++;
            }
        }
        rebuildPortalIndex();
        persistWorlds();
        persistPortals();
        LinkedHashMap<String, Object> deletedData = new LinkedHashMap<>();
        deletedData.put("worldName", normalizedName);
        deletedData.put("removedPortals", removedPortals);
        publishMessage(WorldChannelMessage.event("worldDeleted", deletedData));
        publishSnapshotEvent();
        return WorldOperationResult.success("deleteWorld", normalizedName, "WorldDeleted")
            .withData("removedPortals", removedPortals)
            .withData("deleteFiles", deleteFiles);
    }

    private WorldOperationResult loadWorldSync(String worldName) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("loadWorld", worldName, "InvalidWorldName");
        }
        World world = Bukkit.getWorld(normalizedName);
        if (world == null) {
            Path folder = Bukkit.getWorldContainer().toPath().resolve(normalizedName);
            if (!Files.exists(folder)) {
                return WorldOperationResult.failure("loadWorld", normalizedName, "WorldFolderMissing");
            }
            WorldCreator creator = new WorldCreator(normalizedName);
            WorldRegistryEntry existing = worlds.get(worldKey(normalizedName));
            if (existing != null) {
                World.Environment environment = parseEnvironment(existing.getEnvironment());
                if (environment != null) {
                    creator.environment(environment);
                }
                ChunkGenerator chunkGenerator = createGenerator(existing.getGenerator(), existing.getGeneratorConfig());
                if (chunkGenerator != null) {
                    creator.generator(chunkGenerator);
                } else if (existing.getGenerator() != null && !existing.getGenerator().isBlank()) {
                    creator.generator(existing.getGenerator());
                }
            }
            world = creator.createWorld();
            if (world == null) {
                return WorldOperationResult.failure("loadWorld", normalizedName, "WorldLoadFailed");
            }
        }
        WorldRegistryEntry entry = getOrCreateEntry(world.getName());
        syncEntryFromWorld(entry, world);
        applyEntryState(entry, world);
        persistWorlds();
        publishMessage(WorldChannelMessage.event("worldLoaded", buildWorldStatePayload(entry)));
        publishSnapshotEvent();
        return WorldOperationResult.success("loadWorld", world.getName(), "WorldLoaded").withData("world", entry.copy());
    }

    private WorldOperationResult unloadWorldSync(String worldName, String fallbackWorld) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("unloadWorld", worldName, "InvalidWorldName");
        }
        World world = Bukkit.getWorld(normalizedName);
        if (world == null) {
            WorldRegistryEntry entry = worlds.get(worldKey(normalizedName));
            if (entry != null) {
                entry.setLoaded(false);
                entry.setUpdatedAt(System.currentTimeMillis());
                persistWorlds();
            }
            publishSnapshotEvent();
            return WorldOperationResult.success("unloadWorld", normalizedName, "WorldAlreadyUnloaded");
        }
        World fallback = resolveFallbackWorld(normalizedName, fallbackWorld);
        if (fallback == null) {
            return WorldOperationResult.failure("unloadWorld", normalizedName, "FallbackWorldMissing");
        }
        for (Player player : new ArrayList<>(world.getPlayers())) {
            mutatePlayer("world-unload-fallback", player, () -> player.teleport(fallback.getSpawnLocation()));
        }
        boolean unloaded = Bukkit.unloadWorld(world, true);
        if (!unloaded) {
            return WorldOperationResult.failure("unloadWorld", normalizedName, "WorldUnloadFailed");
        }
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        entry.setLoaded(false);
        entry.setUpdatedAt(System.currentTimeMillis());
        persistWorlds();
        publishMessage(WorldChannelMessage.event("worldUnloaded", buildWorldStatePayload(entry)));
        publishSnapshotEvent();
        return WorldOperationResult.success("unloadWorld", normalizedName, "WorldUnloaded").withData("world", entry.copy());
    }

    private WorldOperationResult setGameRuleSync(String worldName, String ruleName, String value) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null || ruleName == null || ruleName.isBlank()) {
            return WorldOperationResult.failure("setGameRule", worldName, "InvalidGameRuleRequest");
        }
        String safeValue = value == null ? "" : value;
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        World world = Bukkit.getWorld(normalizedName);
        if (world != null) {
            if (!applyGameRule(world, ruleName, safeValue)) {
                return WorldOperationResult.failure("setGameRule", normalizedName, "InvalidGameRuleValue");
            }
            entry.setGameRules(readGameRules(world));
            entry.setLoaded(true);
        } else {
            LinkedHashMap<String, String> rules = new LinkedHashMap<>(entry.getGameRules());
            rules.put(ruleName, safeValue);
            entry.setGameRules(rules);
            entry.setLoaded(false);
        }
        entry.setUpdatedAt(System.currentTimeMillis());
        persistWorlds();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("worldName", normalizedName);
        data.put("ruleName", ruleName);
        data.put("value", safeValue);
        publishMessage(WorldChannelMessage.event("worldRuleUpdated", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("setGameRule", normalizedName, "GameRuleUpdated")
            .withData("ruleName", ruleName)
            .withData("value", safeValue);
    }

    private WorldOperationResult setGameRulesSync(String worldName, Map<String, String> rules) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null || rules == null || rules.isEmpty()) {
            return WorldOperationResult.failure("setGameRules", worldName, "InvalidGameRuleRequest");
        }
        LinkedHashMap<String, String> changedRules = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : rules.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                continue;
            }
            changedRules.put(entry.getKey(), entry.getValue() == null ? "" : entry.getValue());
        }
        if (changedRules.isEmpty()) {
            return WorldOperationResult.failure("setGameRules", normalizedName, "NoGameRulesProvided");
        }
        WorldRegistryEntry worldEntry = getOrCreateEntry(normalizedName);
        World world = Bukkit.getWorld(normalizedName);
        if (world != null) {
            for (Map.Entry<String, String> entry : changedRules.entrySet()) {
                if (!applyGameRule(world, entry.getKey(), entry.getValue())) {
                    return WorldOperationResult.failure("setGameRules", normalizedName, "InvalidGameRuleValue");
                }
            }
            worldEntry.setGameRules(readGameRules(world));
            worldEntry.setLoaded(true);
        } else {
            LinkedHashMap<String, String> storedRules = new LinkedHashMap<>(worldEntry.getGameRules());
            storedRules.putAll(changedRules);
            worldEntry.setGameRules(storedRules);
            worldEntry.setLoaded(false);
        }
        worldEntry.setUpdatedAt(System.currentTimeMillis());
        persistWorlds();
        LinkedHashMap<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("worldName", normalizedName);
        eventData.put("count", changedRules.size());
        eventData.put("rules", new LinkedHashMap<>(changedRules));
        publishMessage(WorldChannelMessage.event("worldRulesUpdated", eventData));
        publishSnapshotEvent();
        return WorldOperationResult.success("setGameRules", normalizedName, "GameRulesUpdated")
            .withData("count", changedRules.size())
            .withData("rules", new LinkedHashMap<>(changedRules));
    }

    private WorldOperationResult setDifficultySync(String worldName, String difficulty) {
        String normalizedName = sanitizeWorldName(worldName);
        Difficulty parsed = parseDifficulty(difficulty);
        if (normalizedName == null || parsed == null) {
            return WorldOperationResult.failure("setDifficulty", worldName, "InvalidDifficulty");
        }
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        entry.setDifficulty(parsed.name());
        World loaded = Bukkit.getWorld(normalizedName);
        if (loaded != null) {
            loaded.setDifficulty(parsed);
            entry.setLoaded(true);
        } else {
            entry.setLoaded(false);
        }
        entry.setUpdatedAt(System.currentTimeMillis());
        persistWorlds();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("worldName", normalizedName);
        data.put("difficulty", parsed.name());
        publishMessage(WorldChannelMessage.event("worldDifficultyUpdated", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("setDifficulty", normalizedName, "DifficultyUpdated").withData("difficulty", parsed.name());
    }

    private WorldOperationResult setTimeLockSync(String worldName, boolean enabled, long lockedTime) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("setTimeLock", worldName, "InvalidWorldName");
        }
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        entry.setTimeLockEnabled(enabled);
        if (lockedTime >= 0) {
            entry.setLockedTime(lockedTime);
        }
        entry.setUpdatedAt(System.currentTimeMillis());
        World world = Bukkit.getWorld(normalizedName);
        if (world != null && enabled) {
            world.setTime(entry.getLockedTime());
            entry.setLoaded(true);
        }
        persistWorlds();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("worldName", normalizedName);
        data.put("enabled", enabled);
        data.put("lockedTime", entry.getLockedTime());
        publishMessage(WorldChannelMessage.event("worldTimeLockUpdated", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("setTimeLock", normalizedName, "TimeLockUpdated")
            .withData("enabled", enabled)
            .withData("lockedTime", entry.getLockedTime());
    }

    private WorldOperationResult setWeatherLockSync(String worldName, boolean enabled, boolean storm, boolean thundering) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("setWeatherLock", worldName, "InvalidWorldName");
        }
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        entry.setWeatherLockEnabled(enabled);
        entry.setLockedStorm(storm);
        entry.setLockedThundering(thundering);
        entry.setUpdatedAt(System.currentTimeMillis());
        World world = Bukkit.getWorld(normalizedName);
        if (world != null && enabled) {
            world.setStorm(storm);
            world.setThundering(thundering);
            entry.setLoaded(true);
        }
        persistWorlds();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("worldName", normalizedName);
        data.put("enabled", enabled);
        data.put("storm", storm);
        data.put("thundering", thundering);
        publishMessage(WorldChannelMessage.event("worldWeatherLockUpdated", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("setWeatherLock", normalizedName, "WeatherLockUpdated")
            .withData("enabled", enabled)
            .withData("storm", storm)
            .withData("thundering", thundering);
    }

    private WorldOperationResult setIsolatedPlayerStateSync(String worldName, boolean enabled) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("setIsolatedPlayerState", worldName, "InvalidWorldName");
        }
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        entry.setIsolatedPlayerState(enabled);
        entry.setUpdatedAt(System.currentTimeMillis());
        persistWorlds();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("worldName", normalizedName);
        data.put("enabled", enabled);
        publishMessage(WorldChannelMessage.event("worldIsolatedStateUpdated", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("setIsolatedPlayerState", normalizedName, "IsolatedStateUpdated").withData("enabled", enabled);
    }

    private WorldOperationResult setWorldProfileSync(String worldName, WorldProfileSettings profileSettings) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("setWorldProfile", worldName, "InvalidWorldName");
        }
        WorldRegistryEntry entry = getOrCreateEntry(normalizedName);
        WorldProfileSettings normalized = profileSettings == null ? new WorldProfileSettings() : profileSettings.copy();
        if (normalized.getRespawnWorld() != null && !normalized.getRespawnWorld().isBlank()) {
            normalized.setRespawnWorld(sanitizeWorldName(normalized.getRespawnWorld()));
        }
        entry.setProfileSettings(normalized);
        entry.setUpdatedAt(System.currentTimeMillis());
        reconcileProfileInventoryGroup(entry);
        World world = Bukkit.getWorld(normalizedName);
        if (world != null) {
            applyProfileState(entry, world);
        }
        persistWorlds();
        publishMessage(WorldChannelMessage.event("worldProfileUpdated", buildWorldStatePayload(entry)));
        publishSnapshotEvent();
        return WorldOperationResult.success("setWorldProfile", normalizedName, "WorldProfileUpdated").withData("world", entry.copy());
    }

    private WorldOperationResult updateWorldSync(WorldRegistryEntry incoming) {
        String normalizedName = incoming != null ? sanitizeWorldName(incoming.getWorldName()) : null;
        Difficulty difficulty = incoming != null ? parseDifficulty(incoming.getDifficulty()) : null;
        WorldRegistryEntry entry = normalizedName != null ? worlds.get(worldKey(normalizedName)) : null;
        if (entry == null) {
            return WorldOperationResult.failure("updateWorld", normalizedName, "WorldNotFound");
        }
        if (difficulty == null) {
            return WorldOperationResult.failure("updateWorld", normalizedName, "InvalidDifficulty");
        }
        WorldProfileSettings profile = incoming.getProfileSettings().copy();
        if (profile.getRespawnWorld() != null && !profile.getRespawnWorld().isBlank()) {
            String respawnWorld = sanitizeWorldName(profile.getRespawnWorld());
            if (respawnWorld == null) {
                return WorldOperationResult.failure("updateWorld", normalizedName, "InvalidRespawnWorld");
            }
            profile.setRespawnWorld(respawnWorld);
        }
        entry.setDifficulty(difficulty.name());
        entry.setIsolatedPlayerState(incoming.isIsolatedPlayerState());
        entry.setTimeLockEnabled(incoming.isTimeLockEnabled());
        entry.setLockedTime(incoming.getLockedTime());
        entry.setWeatherLockEnabled(incoming.isWeatherLockEnabled());
        entry.setLockedStorm(incoming.isLockedStorm());
        entry.setLockedThundering(incoming.isLockedThundering());
        entry.setProfileSettings(profile);
        entry.setUpdatedAt(System.currentTimeMillis());
        reconcileProfileInventoryGroup(entry);
        World loaded = Bukkit.getWorld(normalizedName);
        if (loaded != null) {
            loaded.setDifficulty(difficulty);
            applyProfileState(entry, loaded);
            if (entry.isTimeLockEnabled()) {
                loaded.setTime(entry.getLockedTime());
            }
            if (entry.isWeatherLockEnabled()) {
                loaded.setStorm(entry.isLockedStorm());
                loaded.setThundering(entry.isLockedThundering());
            }
            entry.setLoaded(true);
        }
        persistWorlds();
        publishMessage(WorldChannelMessage.event("worldUpdated", buildWorldStatePayload(entry)));
        publishSnapshotEvent();
        return WorldOperationResult.success("updateWorld", normalizedName, "WorldUpdated").withData("world", entry.copy());
    }

    private WorldOperationResult createPortalSync(WorldPortal portal) {
        if (portal == null) {
            return WorldOperationResult.failure("createPortal", null, "InvalidPortal");
        }
        String sourceWorld = sanitizeWorldName(portal.getSourceWorld());
        String destinationWorld = sanitizeWorldName(portal.getDestinationWorld());
        if (sourceWorld == null || destinationWorld == null) {
            return WorldOperationResult.failure("createPortal", sourceWorld, "InvalidPortalWorld");
        }
        WorldPortal normalized = portal.copy();
        if (normalized.getPortalId() == null || normalized.getPortalId().isBlank()) {
            normalized.setPortalId(UUID.randomUUID().toString());
        }
        if (normalized.getPortalName() == null || normalized.getPortalName().isBlank()) {
            normalized.setPortalName(normalized.getPortalId());
        }
        normalized.setSourceWorld(sourceWorld);
        normalized.setDestinationWorld(destinationWorld);
        normalized.setVehiclePassthroughEnabled(portal.isVehiclePassthroughEnabled());
        normalized.setEntityPassthroughEnabled(portal.isEntityPassthroughEnabled());
        normalized.setDestinationMode(portal.getDestinationMode());
        normalized.setCannonPower(portal.getCannonPower());
        normalized.normalizeBounds();
        portals.put(normalized.getPortalId(), normalized);
        rebuildPortalIndex();
        persistPortals();
        publishMessage(WorldChannelMessage.event("portalCreated", normalized.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("createPortal", sourceWorld, "PortalCreated").withData("portal", normalized.copy());
    }

    private WorldOperationResult resizePortalSync(WorldPortal portal) {
        if (portal == null || portal.getPortalId() == null || portal.getPortalId().isBlank()) {
            return WorldOperationResult.failure("resizePortal", null, "InvalidPortal");
        }
        WorldPortal existing = portals.get(portal.getPortalId());
        if (existing == null) {
            return WorldOperationResult.failure("resizePortal", null, "PortalNotFound");
        }
        WorldPortal updated = existing.copy();
        if (portal.getPortalName() != null && !portal.getPortalName().isBlank()) {
            updated.setPortalName(portal.getPortalName());
        }
        if (portal.getSourceWorld() != null && !portal.getSourceWorld().isBlank()) {
            updated.setSourceWorld(sanitizeWorldName(portal.getSourceWorld()));
        }
        if (portal.getDestinationWorld() != null && !portal.getDestinationWorld().isBlank()) {
            updated.setDestinationWorld(sanitizeWorldName(portal.getDestinationWorld()));
        }
        updated.setMinX(portal.getMinX());
        updated.setMinY(portal.getMinY());
        updated.setMinZ(portal.getMinZ());
        updated.setMaxX(portal.getMaxX());
        updated.setMaxY(portal.getMaxY());
        updated.setMaxZ(portal.getMaxZ());
        updated.setDestinationX(portal.getDestinationX());
        updated.setDestinationY(portal.getDestinationY());
        updated.setDestinationZ(portal.getDestinationZ());
        updated.setDestinationYaw(portal.getDestinationYaw());
        updated.setDestinationPitch(portal.getDestinationPitch());
        updated.setEnabled(portal.isEnabled());
        updated.setAccessPermission(portal.getAccessPermission());
        updated.setBypassPermission(portal.getBypassPermission());
        updated.setUsageFeeEnabled(portal.isUsageFeeEnabled());
        updated.setUsageFee(portal.getUsageFee());
        updated.setCooldownMillis(portal.getCooldownMillis());
        updated.setPriority(portal.getPriority());
        updated.setSafeTeleport(portal.isSafeTeleport());
        updated.setPreserveVelocity(portal.isPreserveVelocity());
        updated.setEnterMessage(portal.getEnterMessage());
        updated.setVehiclePassthroughEnabled(portal.isVehiclePassthroughEnabled());
        updated.setEntityPassthroughEnabled(portal.isEntityPassthroughEnabled());
        updated.setDestinationMode(portal.getDestinationMode());
        updated.setCannonPower(portal.getCannonPower());
        updated.normalizeBounds();
        portals.put(updated.getPortalId(), updated);
        rebuildPortalIndex();
        persistPortals();
        publishMessage(WorldChannelMessage.event("portalResized", updated.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("resizePortal", updated.getSourceWorld(), "PortalUpdated").withData("portal", updated.copy());
    }

    private WorldOperationResult setPortalEnabledSync(String portalIdOrName, boolean enabled) {
        PortalLookupResult lookup = findPortal(portalIdOrName);
        if (lookup.errorMessage() != null) {
            return WorldOperationResult.failure("setPortalEnabled", null, lookup.errorMessage());
        }
        WorldPortal updated = lookup.portal().copy();
        updated.setEnabled(enabled);
        portals.put(updated.getPortalId(), updated);
        rebuildPortalIndex();
        persistPortals();
        publishMessage(WorldChannelMessage.event("portalUpdated", updated.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("setPortalEnabled", updated.getSourceWorld(), "PortalUpdated")
            .withData("portal", updated.copy())
            .withData("portalId", updated.getPortalId())
            .withData("enabled", enabled);
    }

    private WorldOperationResult setPortalDestinationSync(String portalIdOrName, String destinationWorld, double destinationX, double destinationY, double destinationZ,
                                                          float destinationYaw, float destinationPitch) {
        PortalLookupResult lookup = findPortal(portalIdOrName);
        if (lookup.errorMessage() != null) {
            return WorldOperationResult.failure("setPortalDestination", null, lookup.errorMessage());
        }
        String normalizedDestinationWorld = sanitizeWorldName(destinationWorld);
        if (normalizedDestinationWorld == null) {
            return WorldOperationResult.failure("setPortalDestination", null, "InvalidDestinationWorld");
        }
        WorldPortal updated = lookup.portal().copy();
        updated.setDestinationWorld(normalizedDestinationWorld);
        updated.setDestinationX(destinationX);
        updated.setDestinationY(destinationY);
        updated.setDestinationZ(destinationZ);
        updated.setDestinationYaw(destinationYaw);
        updated.setDestinationPitch(destinationPitch);
        portals.put(updated.getPortalId(), updated);
        rebuildPortalIndex();
        persistPortals();
        publishMessage(WorldChannelMessage.event("portalUpdated", updated.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("setPortalDestination", updated.getSourceWorld(), "PortalUpdated")
            .withData("portal", updated.copy())
            .withData("portalId", updated.getPortalId());
    }

    private WorldOperationResult setPortalBoundsSync(String portalIdOrName, String sourceWorld, double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        PortalLookupResult lookup = findPortal(portalIdOrName);
        if (lookup.errorMessage() != null) {
            return WorldOperationResult.failure("setPortalBounds", null, lookup.errorMessage());
        }
        String normalizedSourceWorld = sanitizeWorldName(sourceWorld);
        if (normalizedSourceWorld == null) {
            return WorldOperationResult.failure("setPortalBounds", null, "InvalidSourceWorld");
        }
        WorldPortal updated = lookup.portal().copy();
        updated.setSourceWorld(normalizedSourceWorld);
        updated.setMinX(minX);
        updated.setMinY(minY);
        updated.setMinZ(minZ);
        updated.setMaxX(maxX);
        updated.setMaxY(maxY);
        updated.setMaxZ(maxZ);
        updated.normalizeBounds();
        portals.put(updated.getPortalId(), updated);
        rebuildPortalIndex();
        persistPortals();
        publishMessage(WorldChannelMessage.event("portalUpdated", updated.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("setPortalBounds", updated.getSourceWorld(), "PortalUpdated")
            .withData("portal", updated.copy())
            .withData("portalId", updated.getPortalId());
    }

    private WorldOperationResult deletePortalSync(String portalId) {
        if (portalId == null || portalId.isBlank()) {
            return WorldOperationResult.failure("deletePortal", null, "InvalidPortalId");
        }
        PortalLookupResult lookup = findPortal(portalId);
        if (lookup.errorMessage() != null) {
            return WorldOperationResult.failure("deletePortal", null, lookup.errorMessage());
        }
        WorldPortal removed = portals.remove(lookup.portal().getPortalId());
        rebuildPortalIndex();
        persistPortals();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("portalId", removed.getPortalId());
        publishMessage(WorldChannelMessage.event("portalDeleted", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("deletePortal", removed.getSourceWorld(), "PortalDeleted").withData("portalId", removed.getPortalId());
    }

    private WorldOperationResult teleportPlayerToWorldSync(String playerName, String worldName, Double x, Double y, Double z, Float yaw, Float pitch) {
        Player player = findPlayer(playerName);
        if (player == null) {
            return WorldOperationResult.failure("teleportPlayerToWorld", worldName, "PlayerNotFound");
        }
        World targetWorld = ensureWorldLoaded(worldName, "teleportPlayerToWorld");
        if (targetWorld == null) {
            return WorldOperationResult.failure("teleportPlayerToWorld", worldName, "WorldLoadFailed");
        }
        Location target = x == null || y == null || z == null
            ? targetWorld.getSpawnLocation()
            : new Location(targetWorld, x, y, z, yaw == null ? player.getLocation().getYaw() : yaw, pitch == null ? player.getLocation().getPitch() : pitch);
        return teleportPlayer(player, target, "teleportPlayerToWorld", "PlayerTeleported");
    }

    private WorldOperationResult teleportPlayerToWorldSpawnSync(String playerName, String worldName) {
        Player player = findPlayer(playerName);
        if (player == null) {
            return WorldOperationResult.failure("teleportPlayerToWorldSpawn", worldName, "PlayerNotFound");
        }
        World targetWorld = ensureWorldLoaded(worldName, "teleportPlayerToWorldSpawn");
        if (targetWorld == null) {
            return WorldOperationResult.failure("teleportPlayerToWorldSpawn", worldName, "WorldLoadFailed");
        }
        return teleportPlayer(player, targetWorld.getSpawnLocation(), "teleportPlayerToWorldSpawn", "PlayerTeleported");
    }

    private WorldOperationResult teleportPlayerToPortalSync(String playerName, String portalIdOrName) {
        Player player = findPlayer(playerName);
        if (player == null) {
            return WorldOperationResult.failure("teleportPlayerToPortal", null, "PlayerNotFound");
        }
        PortalLookupResult lookup = findPortal(portalIdOrName);
        if (lookup.errorMessage() != null) {
            return WorldOperationResult.failure("teleportPlayerToPortal", null, lookup.errorMessage());
        }
        return usePortal(player, lookup.portal(), "teleportPlayerToPortal");
    }

    private WorldOperationResult createInventoryGroupSync(WorldInventoryGroup group) {
        if (group == null) {
            return WorldOperationResult.failure("createInventoryGroup", null, "InvalidInventoryGroup");
        }
        WorldInventoryGroup normalized = normalizeInventoryGroup(group, group.getGroupId());
        if (normalized == null) {
            return WorldOperationResult.failure("createInventoryGroup", null, "InvalidInventoryGroup");
        }
        String key = groupKey(normalized.getGroupId());
        if (inventoryGroups.containsKey(key)) {
            return WorldOperationResult.failure("createInventoryGroup", null, "InventoryGroupAlreadyExists");
        }
        inventoryGroups.put(key, normalized);
        synchronizeInventoryGroupWorldAssignments(normalized, null);
        persistWorlds();
        persistInventoryGroups();
        publishMessage(WorldChannelMessage.event("inventoryGroupCreated", normalized.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("createInventoryGroup", null, "InventoryGroupCreated").withData("group", normalized.copy());
    }

    private WorldOperationResult updateInventoryGroupSync(WorldInventoryGroup group) {
        if (group == null || group.getGroupId() == null || group.getGroupId().isBlank()) {
            return WorldOperationResult.failure("updateInventoryGroup", null, "InvalidInventoryGroup");
        }
        String key = groupKey(group.getGroupId());
        WorldInventoryGroup existing = inventoryGroups.get(key);
        if (existing == null) {
            return WorldOperationResult.failure("updateInventoryGroup", null, "InventoryGroupNotFound");
        }
        WorldInventoryGroup normalized = normalizeInventoryGroup(group, existing.getGroupId());
        inventoryGroups.put(key, normalized);
        synchronizeInventoryGroupWorldAssignments(normalized, existing);
        persistWorlds();
        persistInventoryGroups();
        publishMessage(WorldChannelMessage.event("inventoryGroupUpdated", normalized.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("updateInventoryGroup", null, "InventoryGroupUpdated").withData("group", normalized.copy());
    }

    private WorldOperationResult deleteInventoryGroupSync(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return WorldOperationResult.failure("deleteInventoryGroup", null, "InvalidInventoryGroupId");
        }
        WorldInventoryGroup removed = inventoryGroups.remove(groupKey(groupId));
        if (removed == null) {
            return WorldOperationResult.failure("deleteInventoryGroup", null, "InventoryGroupNotFound");
        }
        for (WorldRegistryEntry entry : worlds.values()) {
            WorldProfileSettings profile = entry.getProfileSettings();
            if (profile.getInventoryGroupId() != null && profile.getInventoryGroupId().equalsIgnoreCase(removed.getGroupId())) {
                profile.setInventoryGroupId("");
                entry.setProfileSettings(profile);
                entry.setUpdatedAt(System.currentTimeMillis());
            }
        }
        persistWorlds();
        persistInventoryGroups();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("groupId", removed.getGroupId());
        publishMessage(WorldChannelMessage.event("inventoryGroupDeleted", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("deleteInventoryGroup", null, "InventoryGroupDeleted").withData("groupId", removed.getGroupId());
    }

    private WorldOperationResult createSignPortalSync(WorldSignPortal signPortal) {
        if (signPortal == null) {
            return WorldOperationResult.failure("createSignPortal", null, "InvalidSignPortal");
        }
        String worldName = sanitizeWorldName(signPortal.getWorldName());
        if (worldName == null) {
            return WorldOperationResult.failure("createSignPortal", null, "InvalidWorldName");
        }
        WorldPortal portal = resolveSignPortalDestination(signPortal);
        if (portal == null) {
            return WorldOperationResult.failure("createSignPortal", worldName, "PortalNotFound");
        }
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            return WorldOperationResult.failure("createSignPortal", worldName, "WorldNotLoaded");
        }
        Block block = world.getBlockAt(signPortal.getX(), signPortal.getY(), signPortal.getZ());
        if (!(block.getState() instanceof Sign)) {
            return WorldOperationResult.failure("createSignPortal", worldName, "SignBlockRequired");
        }
        WorldSignPortal normalized = signPortal.copy();
        if (normalized.getSignId() == null || normalized.getSignId().isBlank()) {
            normalized.setSignId(UUID.randomUUID().toString());
        }
        normalized.setWorldName(worldName);
        normalized.setPortalId(portal.getPortalId());
        normalized.setPortalName(portal.getPortalName());
        normalized.setUpdatedAt(System.currentTimeMillis());
        signPortals.put(normalized.getSignId(), normalized);
        persistSignPortals();
        publishMessage(WorldChannelMessage.event("signPortalCreated", normalized.copy()));
        publishSnapshotEvent();
        return WorldOperationResult.success("createSignPortal", worldName, "SignPortalCreated").withData("signPortal", normalized.copy());
    }

    private WorldOperationResult deleteSignPortalSync(String signId) {
        if (signId == null || signId.isBlank()) {
            return WorldOperationResult.failure("deleteSignPortal", null, "InvalidSignPortalId");
        }
        WorldSignPortal removed = signPortals.remove(signId);
        if (removed == null) {
            return WorldOperationResult.failure("deleteSignPortal", null, "SignPortalNotFound");
        }
        persistSignPortals();
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("signId", removed.getSignId());
        publishMessage(WorldChannelMessage.event("signPortalDeleted", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("deleteSignPortal", removed.getWorldName(), "SignPortalDeleted").withData("signId", removed.getSignId());
    }

    private WorldOperationResult whoWorldSync(String worldName) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("whoWorld", worldName, "InvalidWorldName");
        }
        World world = Bukkit.getWorld(normalizedName);
        List<Map<String, Object>> players = new ArrayList<>();
        if (world != null) {
            for (Player player : world.getPlayers()) {
                LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
                entry.put("playerId", player.getUniqueId().toString());
                entry.put("playerName", player.getName());
                entry.put("gameMode", player.getGameMode().name());
                entry.put("health", player.getHealth());
                entry.put("food", player.getFoodLevel());
                Location location = player.getLocation();
                entry.put("x", location.getX());
                entry.put("y", location.getY());
                entry.put("z", location.getZ());
                players.add(entry);
            }
        }
        players.sort(Comparator.comparing(value -> String.valueOf(value.get("playerName")), String.CASE_INSENSITIVE_ORDER));
        return WorldOperationResult.success("whoWorld", normalizedName, "WorldPlayersListed")
            .withData("players", players)
            .withData("count", players.size());
    }

    private WorldOperationResult purgeWorldSync(String worldName, boolean monsters, boolean animals, boolean ambient, boolean misc, boolean vehicles, boolean items) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return WorldOperationResult.failure("purgeWorld", worldName, "InvalidWorldName");
        }
        World world = Bukkit.getWorld(normalizedName);
        if (world == null) {
            return WorldOperationResult.failure("purgeWorld", normalizedName, "WorldNotLoaded");
        }
        int removed = 0;
        for (Entity entity : new ArrayList<>(world.getEntities())) {
            if (entity instanceof Player) {
                continue;
            }
            if (!matchesPurgeCategory(entity, monsters, animals, ambient, misc, vehicles, items)) {
                continue;
            }
            entity.remove();
            removed++;
        }
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("worldName", normalizedName);
        data.put("removed", removed);
        publishMessage(WorldChannelMessage.event("worldPurged", data));
        publishSnapshotEvent();
        return WorldOperationResult.success("purgeWorld", normalizedName, "WorldPurged").withData("removed", removed);
    }

    private void bootstrapLoadedWorlds() {
        List<String> worldNames = Bukkit.getWorlds().stream().map(World::getName).toList();
        List<WorldExternalPersistenceCapability.MutationLease> leases = acquireWorldLeases("bootstrapLoadedWorlds", worldNames);
        if (leases == null) {
            return;
        }
        try {
        Set<String> known = new LinkedHashSet<>();
        for (World world : Bukkit.getWorlds()) {
            WorldRegistryEntry entry = getOrCreateEntry(world.getName());
            syncEntryFromWorld(entry, world);
            applyEntryState(entry, world);
            known.add(worldKey(world.getName()));
        }
        for (WorldRegistryEntry entry : worlds.values()) {
            if (!known.contains(worldKey(entry.getWorldName()))) {
                entry.setLoaded(false);
            }
        }
        persistWorlds();
        } finally {
            leases.forEach(WorldExternalPersistenceCapability.MutationLease::close);
        }
    }

    private void applyLocksTick() {
        for (WorldRegistryEntry entry : worlds.values()) {
            if (entry == null || entry.getWorldName() == null || entry.getWorldName().isBlank()) {
                continue;
            }
            World world = Bukkit.getWorld(entry.getWorldName());
            if (world == null) {
                entry.setLoaded(false);
                continue;
            }
            entry.setLoaded(true);
            if (entry.isTimeLockEnabled()) {
                world.setTime(entry.getLockedTime());
            }
            if (entry.isWeatherLockEnabled()) {
                world.setStorm(entry.isLockedStorm());
                world.setThundering(entry.isLockedThundering());
            }
        }
    }

    private void handleWorldTransition(Player player, String fromWorld, String targetWorld) {
        if (player == null || targetWorld == null || targetWorld.isBlank()) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("worldTransition", mergeWorldNames(mergeWorldNames(List.of(), fromWorld), targetWorld));
        if (mutation == null) {
            return;
        }
        try (mutation) {
            captureWorldState(player, fromWorld);
            if (fromWorld == null || !fromWorld.equalsIgnoreCase(targetWorld)) {
                WorldPlayerState applyState = stateForWorld(player, targetWorld);
                WorldPlayerStateCodec.apply(player, applyState, playerDataAdmission);
            }
            persistPlayerStates();
        }
    }

    private void initializePlayerState(Player player, String worldName) {
        if (player == null || worldName == null || worldName.isBlank()) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("initializePlayerState", List.of(worldName));
        if (mutation == null) {
            return;
        }
        try (mutation) {
            Map<String, WorldPlayerState> states = playerStates.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>());
            WorldPlayerState globalState = states.get(GLOBAL_STATE_KEY);
            if (globalState == null) {
                globalState = WorldPlayerStateCodec.capture(player, GLOBAL_STATE_KEY);
                states.put(GLOBAL_STATE_KEY, globalState);
            }
            String key = worldStateKey(worldName);
            if (!states.containsKey(key)) {
                WorldPlayerState targetState = globalState.copy();
                targetState.setWorldName(key);
                targetState.setUpdatedAt(System.currentTimeMillis());
                states.put(key, targetState);
            }
            if (!GLOBAL_STATE_KEY.equals(stateKey(worldName))) {
                WorldPlayerStateCodec.apply(player, stateForWorld(player, worldName), playerDataAdmission);
            }
            persistPlayerStates();
        }
    }

    private void tryPortalTeleport(Player player, Location location) {
        String sourceWorld = location.getWorld() == null ? null : location.getWorld().getName();
        if (sourceWorld == null || sourceWorld.isBlank()) {
            return;
        }
        List<WorldPortal> sourcePortals = portalIndex.get(worldKey(sourceWorld));
        if (sourcePortals == null || sourcePortals.isEmpty()) {
            return;
        }
        for (WorldPortal portal : sourcePortals) {
            if (portal == null || !portal.isEnabled()) {
                continue;
            }
            if (!portal.contains(location)) {
                continue;
            }
            usePortal(player, portal, "portalTeleport");
            return;
        }
    }

    private void updatePlayerFacet(Player player, boolean force) {
        if (trackingService == null || player == null || player.getWorld() == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("updatePlayerFacet", List.of(player.getWorld().getName()));
        if (mutation == null) {
            return;
        }
        try (mutation) {
            long now = System.currentTimeMillis();
            if (!force && now - facetUpdates.getOrDefault(player.getUniqueId(), 0L) < FACET_UPDATE_INTERVAL_MS) {
                return;
            }
            Location location = player.getLocation();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("world", player.getWorld().getName());
            data.put("x", location.getX());
            data.put("y", location.getY());
            data.put("z", location.getZ());
            data.put("yaw", location.getYaw());
            data.put("pitch", location.getPitch());
            data.put("gameMode", player.getGameMode().name());
            data.put("health", player.getHealth());
            data.put("food", player.getFoodLevel());
            data.put("online", true);
            trackingService.upsertFacetAsync(player.getUniqueId(), player.getName(), WORLD_LOCATION_FACET, MODULE_ID, data)
                .whenComplete((ignored, failure) -> {
                    if (failure != null) Log.warn("World Player Location Could Not Be Saved: " + failure.getMessage());
                });
            facetUpdates.put(player.getUniqueId(), now);
        }
    }

    private void captureState(Player player, String stateKey) {
        if (player == null || stateKey == null || stateKey.isBlank()) {
            return;
        }
        Map<String, WorldPlayerState> perWorld = playerStates.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>());
        perWorld.put(stateKey, WorldPlayerStateCodec.capture(player, stateKey));
    }

    private void captureWorldState(Player player, String worldName) {
        if (player == null) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("captureWorldState", worldName == null ? List.of() : List.of(worldName));
        if (mutation == null) {
            return;
        }
        try (mutation) {
            String key = worldStateKey(worldName);
            Map<String, WorldPlayerState> perWorld = playerStates.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>());
            WorldPlayerState captured = WorldPlayerStateCodec.capture(player, key);
            perWorld.put(key, captured);
            WorldInventoryGroup group = inventoryGroupForWorld(worldName);
            if (group != null) {
                String groupStateKey = "group:" + group.getGroupId();
                WorldPlayerState groupState = perWorld.getOrDefault(groupStateKey, captured.copy());
                mergeSharedState(groupState, captured, group);
                groupState.setWorldName(groupStateKey);
                groupState.setUpdatedAt(System.currentTimeMillis());
                perWorld.put(groupStateKey, groupState);
            }
        }
    }

    private WorldPlayerState stateForWorld(Player player, String worldName) {
        Map<String, WorldPlayerState> perWorld = playerStates.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>());
        String key = worldStateKey(worldName);
        WorldPlayerState state = perWorld.get(key);
        if (state == null) {
            WorldPlayerState fallback = perWorld.getOrDefault(GLOBAL_STATE_KEY, WorldPlayerStateCodec.capture(player, GLOBAL_STATE_KEY));
            state = fallback.copy();
            state.setWorldName(key);
            state.setUpdatedAt(System.currentTimeMillis());
            perWorld.put(key, state);
        } else {
            state = state.copy();
        }
        WorldInventoryGroup group = inventoryGroupForWorld(worldName);
        if (group != null) {
            WorldPlayerState groupState = perWorld.get("group:" + group.getGroupId());
            if (groupState != null) {
                mergeSharedState(state, groupState, group);
            }
        }
        return state;
    }

    private void mergeSharedState(WorldPlayerState target, WorldPlayerState source, WorldInventoryGroup group) {
        if (target == null || source == null || group == null) {
            return;
        }
        if (group.isShareInventory()) {
            target.setInventory(source.getInventory());
        }
        if (group.isShareArmor()) {
            target.setArmor(source.getArmor());
        }
        if (group.isShareOffhand()) {
            target.setOffhand(source.getOffhand());
        }
        if (group.isShareEnderChest()) {
            target.setEnderChest(source.getEnderChest());
        }
        if (group.isShareHealth()) {
            target.setHealth(source.getHealth());
            target.setFoodLevel(source.getFoodLevel());
            target.setSaturation(source.getSaturation());
            target.setExhaustion(source.getExhaustion());
        }
        if (group.isShareExperience()) {
            target.setExpProgress(source.getExpProgress());
            target.setExpLevel(source.getExpLevel());
            target.setTotalExp(source.getTotalExp());
        }
        if (group.isShareGameMode()) {
            target.setGameMode(source.getGameMode());
        }
    }

    private String worldStateKey(String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return GLOBAL_STATE_KEY;
        }
        WorldRegistryEntry entry = worlds.get(worldKey(worldName));
        if (entry != null && entry.isIsolatedPlayerState()) {
            return worldName;
        }
        return worldName;
    }

    private String stateKey(String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return GLOBAL_STATE_KEY;
        }
        WorldInventoryGroup inventoryGroup = inventoryGroupForWorld(worldName);
        if (inventoryGroup != null) {
            return "group:" + inventoryGroup.getGroupId();
        }
        WorldRegistryEntry entry = worlds.get(worldKey(worldName));
        if (entry != null && entry.isIsolatedPlayerState()) {
            return worldName;
        }
        return GLOBAL_STATE_KEY;
    }

    private WorldRegistryEntry getOrCreateEntry(String worldName) {
        return worlds.computeIfAbsent(worldKey(worldName), ignored -> {
            WorldRegistryEntry entry = new WorldRegistryEntry();
            entry.setWorldName(worldName);
            entry.setEnvironment(World.Environment.NORMAL.name());
            entry.setDifficulty(Difficulty.NORMAL.name());
            entry.setLoaded(Bukkit.getWorld(worldName) != null);
            entry.setUpdatedAt(System.currentTimeMillis());
            return entry;
        });
    }

    private void syncEntryFromWorld(WorldRegistryEntry entry, World world) {
        entry.setWorldName(world.getName());
        entry.setEnvironment(world.getEnvironment().name());
        entry.setDifficulty(world.getDifficulty().name());
        entry.setLoaded(true);
        if (entry.getGenerator() == null) {
            entry.setGenerator("");
        }
        if (entry.getGeneratorConfig() == null) {
            entry.setGeneratorConfig("");
        }
        entry.setGameRules(readGameRules(world));
        entry.setUpdatedAt(System.currentTimeMillis());
    }

    private void applyEntryState(WorldRegistryEntry entry, World world) {
        if (entry.getDifficulty() != null && !entry.getDifficulty().isBlank()) {
            Difficulty difficulty = parseDifficulty(entry.getDifficulty());
            if (difficulty != null) {
                world.setDifficulty(difficulty);
            }
        }
        if (entry.getGameRules() != null && !entry.getGameRules().isEmpty()) {
            for (Map.Entry<String, String> gameRule : entry.getGameRules().entrySet()) {
                applyGameRule(world, gameRule.getKey(), gameRule.getValue());
            }
        }
        if (entry.isTimeLockEnabled()) {
            world.setTime(entry.getLockedTime());
        }
        if (entry.isWeatherLockEnabled()) {
            world.setStorm(entry.isLockedStorm());
            world.setThundering(entry.isLockedThundering());
        }
        applyProfileState(entry, world);
    }

    private WorldDashboardEntry buildDashboardEntry(WorldRegistryEntry entry) {
        WorldDashboardEntry dashboardEntry = new WorldDashboardEntry();
        dashboardEntry.setWorldName(entry.getWorldName());
        World loaded = entry.getWorldName() == null ? null : Bukkit.getWorld(entry.getWorldName());
        boolean isLoaded = loaded != null;
        dashboardEntry.setLoaded(isLoaded);
        dashboardEntry.setStatus(isLoaded ? "Loaded" : "Unloaded");
        dashboardEntry.setPlayerCount(isLoaded ? loaded.getPlayers().size() : 0);
        dashboardEntry.setEnvironment(isLoaded ? loaded.getEnvironment().name() : entry.getEnvironment());
        dashboardEntry.setDifficulty(isLoaded ? loaded.getDifficulty().name() : entry.getDifficulty());
        dashboardEntry.setIsolatedPlayerState(entry.isIsolatedPlayerState());
        dashboardEntry.setTimeLockEnabled(entry.isTimeLockEnabled());
        dashboardEntry.setWeatherLockEnabled(entry.isWeatherLockEnabled());
        WorldProfileSettings profile = entry.getProfileSettings();
        if (profile != null) {
            dashboardEntry.setAlias(profile.getAlias());
            dashboardEntry.setHidden(profile.isHidden());
            dashboardEntry.setForceGameMode(profile.isForceGameMode());
            dashboardEntry.setGameMode(profile.getGameMode());
            dashboardEntry.setEntryFeeEnabled(profile.isEntryFeeEnabled());
            dashboardEntry.setEntryFee(profile.getEntryFee());
            dashboardEntry.setPvpEnabled(profile.isPvpEnabled());
            dashboardEntry.setKeepSpawnLoaded(profile.isKeepSpawnLoaded());
            dashboardEntry.setAutoSaveEnabled(profile.isAutoSaveEnabled());
            dashboardEntry.setAnimalSpawnsEnabled(profile.isAnimalSpawnsEnabled());
            dashboardEntry.setMonsterSpawnsEnabled(profile.isMonsterSpawnsEnabled());
            dashboardEntry.setHungerEnabled(profile.isHungerEnabled());
            dashboardEntry.setAutoHealEnabled(profile.isAutoHealEnabled());
            dashboardEntry.setBedRespawnEnabled(profile.isBedRespawnEnabled());
            dashboardEntry.setAnchorRespawnEnabled(profile.isAnchorRespawnEnabled());
        }
        return dashboardEntry;
    }

    private Map<String, Object> buildWorldStatePayload(WorldRegistryEntry entry) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("world", entry.copy());
        payload.put("dashboard", buildDashboardEntry(entry));
        return payload;
    }

    private void reconcileProfileInventoryGroup(WorldRegistryEntry entry) {
        if (entry == null || entry.getWorldName() == null || entry.getWorldName().isBlank()) {
            return;
        }
        WorldProfileSettings profile = entry.getProfileSettings();
        if (profile.getInventoryGroupId() == null || profile.getInventoryGroupId().isBlank()) {
            return;
        }
        WorldInventoryGroup group = inventoryGroups.get(groupKey(profile.getInventoryGroupId()));
        if (group == null) {
            profile.setInventoryGroupId("");
            entry.setProfileSettings(profile);
            return;
        }
        LinkedHashSet<String> worldsForGroup = new LinkedHashSet<>(group.getWorlds());
        worldsForGroup.add(entry.getWorldName());
        group.setWorlds(new ArrayList<>(worldsForGroup));
        group.setUpdatedAt(System.currentTimeMillis());
        inventoryGroups.put(groupKey(group.getGroupId()), group);
        persistInventoryGroups();
    }

    private List<String> findUnregisteredWorldFolders() {
        Path worldContainer = Bukkit.getWorldContainer().toPath();
        List<String> worldsOnDisk = new ArrayList<>();
        try (var stream = Files.list(worldContainer)) {
            stream.filter(Files::isDirectory).forEach(path -> {
                if (Files.exists(path.resolve("level.dat"))) {
                    String name = path.getFileName().toString();
                    if (!worlds.containsKey(worldKey(name))) {
                        worldsOnDisk.add(name);
                    }
                }
            });
        } catch (Exception exception) {
            publishMessage(WorldChannelMessage.error("scanWorldFolders", "ScanFailed:" + exception.getMessage()));
        }
        return worldsOnDisk;
    }

    private World resolveFallbackWorld(String excludedWorld, String preferredFallback) {
        if (preferredFallback != null && !preferredFallback.isBlank()) {
            World preferred = Bukkit.getWorld(preferredFallback);
            if (preferred != null && !equalsWorld(preferred.getName(), excludedWorld)) {
                return preferred;
            }
        }
        for (World world : Bukkit.getWorlds()) {
            if (!equalsWorld(world.getName(), excludedWorld)) {
                return world;
            }
        }
        return null;
    }

    private void rebuildPortalIndex() {
        Map<String, List<WorldPortal>> byWorld = new LinkedHashMap<>();
        for (WorldPortal portal : portals.values()) {
            if (portal == null || portal.getSourceWorld() == null || portal.getSourceWorld().isBlank()) {
                continue;
            }
            byWorld.computeIfAbsent(worldKey(portal.getSourceWorld()), ignored -> new ArrayList<>()).add(portal);
        }
        for (List<WorldPortal> list : byWorld.values()) {
            list.sort(portalComparator());
        }
        portalIndex = byWorld;
    }

    private PortalLookupResult findPortal(String portalIdOrName) {
        if (portalIdOrName == null || portalIdOrName.isBlank()) {
            return new PortalLookupResult(null, "InvalidPortal");
        }
        WorldPortal direct = portals.get(portalIdOrName);
        if (direct != null) {
            return new PortalLookupResult(direct, null);
        }
        WorldPortal caseInsensitiveId = null;
        List<WorldPortal> nameMatches = new ArrayList<>();
        for (WorldPortal portal : portals.values()) {
            if (portal == null) {
                continue;
            }
            if (portal.getPortalId() != null && portal.getPortalId().equalsIgnoreCase(portalIdOrName)) {
                caseInsensitiveId = portal;
                break;
            }
            if (portal.getPortalName() != null && portal.getPortalName().equalsIgnoreCase(portalIdOrName)) {
                nameMatches.add(portal);
            }
        }
        if (caseInsensitiveId != null) {
            return new PortalLookupResult(caseInsensitiveId, null);
        }
        if (nameMatches.size() == 1) {
            return new PortalLookupResult(nameMatches.getFirst(), null);
        }
        if (nameMatches.size() > 1) {
            return new PortalLookupResult(null, "PortalNameAmbiguous");
        }
        return new PortalLookupResult(null, "PortalNotFound");
    }

    private List<WorldGameRuleDescriptor> createGameRuleDescriptors() {
        List<WorldGameRuleDescriptor> descriptors = new ArrayList<>();
        for (GameRule<?> gameRule : GameRule.values()) {
            if (gameRule == null || gameRule.getName() == null || gameRule.getName().isBlank()) {
                continue;
            }
            WorldGameRuleDescriptor descriptor = new WorldGameRuleDescriptor();
            descriptor.setName(gameRule.getName());
            descriptor.setType(resolveGameRuleType(gameRule));
            descriptors.add(descriptor);
        }
        descriptors.sort(Comparator.comparing(WorldGameRuleDescriptor::getName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return descriptors;
    }

    private List<WorldGeneratorDescriptor> createGeneratorDescriptors() {
        List<WorldGeneratorDescriptor> descriptors = new ArrayList<>();
        for (WorldGeneratorDescriptor descriptor : ReSyncBuiltInGenerators.createDescriptors()) {
            descriptors.add(descriptor.copy());
        }
        WorldGeneratorDescriptor worldGen = new WorldGeneratorDescriptor();
        worldGen.setId("worldgen_project");
        worldGen.setDisplayName("WorldGen Project");
        worldGen.setBuiltIn(true);
        worldGen.setConfigurable(true);
        worldGen.setConfigPlaceholder("WorldGen Project ID");
        worldGen.setDefaultConfig(worldGenProjectStorage.listProjectIds().isEmpty() ? "" : worldGenProjectStorage.listProjectIds().getFirst());
        descriptors.add(worldGen);
        for (String hint : createGeneratorHints()) {
            if (descriptors.stream().anyMatch(value -> value.getId() != null && value.getId().equalsIgnoreCase(hint))) {
                continue;
            }
            WorldGeneratorDescriptor descriptor = new WorldGeneratorDescriptor();
            descriptor.setId(hint);
            descriptor.setDisplayName(hint);
            descriptor.setBuiltIn(false);
            descriptor.setConfigurable(false);
            descriptor.setConfigPlaceholder("");
            descriptor.setDefaultConfig("");
            descriptors.add(descriptor);
        }
        descriptors.sort(Comparator.comparing(WorldGeneratorDescriptor::getDisplayName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return descriptors;
    }

    private ChunkGenerator createGenerator(String generator, String generatorConfig) {
        if ("worldgen_project".equalsIgnoreCase(generator) || "WORLDGEN_PROJECT".equalsIgnoreCase(generator)) {
            TerrainPipelineHolder pipeline = createWorldGenPipeline(generator, generatorConfig);
            return pipeline == null ? null : new NodeGraphChunkGenerator(pipeline);
        }
        ChunkGenerator builtIn = ReSyncBuiltInGenerators.createGenerator(generator, generatorConfig);
        return builtIn;
    }

    private TerrainPipelineHolder createWorldGenPipeline(String generator, String generatorConfig) {
        if (!"worldgen_project".equalsIgnoreCase(generator) && !"WORLDGEN_PROJECT".equalsIgnoreCase(generator)) {
            return null;
        }
        WorldGenProject project = worldGenProjectStorage.getProject(generatorConfig);
        if (project == null) {
            throw new IllegalArgumentException("WorldGen Project Missing");
        }
        if (WorldGenGenerationMode.resolve(project.getSettings().getGenerationMode()) == WorldGenGenerationMode.VANILLA) {
            return null;
        }
        TerrainPipeline pipeline = PipelineCompiler.compileProject(project);
        return new TerrainPipelineHolder(pipeline);
    }

    private PreparedWorldGenDatapack compileWorldGenDatapack(String generator, String generatorConfig, String worldName) {
        if (!"worldgen_project".equalsIgnoreCase(generator) && !"WORLDGEN_PROJECT".equalsIgnoreCase(generator)) {
            return null;
        }
        WorldGenProject project = worldGenProjectStorage.getProject(generatorConfig);
        if (project == null) {
            throw new IllegalArgumentException("WorldGen Project Missing");
        }
        WorldGenBuildRecipe recipe = WorldGenBuildRecipe.capture(project);
        WorldGenGeneratedOutputController.Handoff handoff = generatedOutput.acquireHandoff("world-management-worldgen-compile");
        try {
            WorldGenGeneratedOutputController.TransactionResult<WorldGenDatapackBuild> transaction = handoff.transact(
                stage -> worldGenDatapackCompiler.compile(project, stage, recipe));
            WorldGenDatapackBuild build = transaction.value();
            build.setFolder(transaction.activePath(build.getFolder()));
            handoff.throwIfCancellationRequested();
            WorldGenDatapackInstaller.InstallResult install = worldGenDatapackInstaller.installWithHandoff(
                build, worldName, handoff.mutationLease());
            if (!install.installed()) {
                throw new IllegalStateException(install.message() == null || install.message().isBlank() ? "WorldGen Datapack Install Failed" : install.message());
            }
            return new PreparedWorldGenDatapack(build, handoff);
        } catch (IOException | RuntimeException | Error exception) {
            handoff.close();
            throw new IllegalStateException("WorldGen Datapack Compile Failed: " + exception.getMessage(), exception);
        }
    }

    private record PreparedWorldGenDatapack(WorldGenDatapackBuild build,
                                            WorldGenGeneratedOutputController.Handoff handoff) {
    }

    private void applyProfileState(WorldRegistryEntry entry, World world) {
        if (entry == null || world == null) {
            return;
        }
        WorldProfileSettings profile = entry.getProfileSettings();
        if (profile == null) {
            return;
        }
        applyWorldBooleanSetter(world, "setPVP", profile.isPvpEnabled());
        applyWorldBooleanSetter(world, "setAutoSave", profile.isAutoSaveEnabled());
        applyWorldBooleanSetter(world, "setKeepSpawnInMemory", profile.isKeepSpawnLoaded());
        applyWorldSpawnFlags(world, profile.isMonsterSpawnsEnabled(), profile.isAnimalSpawnsEnabled());
        if (profile.isCustomSpawnEnabled()) {
            world.setSpawnLocation(resolveProfileSpawn(world, profile));
        }
    }

    private void enforceWorldProfile(Player player, String worldName, boolean allowTeleportOut, boolean chargeEntry) {
        if (player == null || worldName == null || worldName.isBlank()) {
            return;
        }
        EventMutationScope mutation = beginEventMutation("enforceWorldProfile", List.of(worldName));
        if (mutation == null) {
            return;
        }
        try (mutation) {
            WorldProfileSettings profile = profileFor(worldName);
            if (profile == null) {
                return;
            }
            if (!canAccessWorld(player, worldName, profile)) {
                sendPlayerMessage(player, profile.getDenyMessage(), worldName, "Access Denied");
                World fallback = resolveFallbackWorld(worldName, profile.getRespawnWorld());
                if (allowTeleportOut && fallback != null) {
                    mutatePlayer("world-profile-denied-teleport", player, () -> player.teleport(fallback.getSpawnLocation()));
                }
                return;
            }
            if (chargeEntry) {
                if (!consumeEntryFee(player, worldName, profile)) {
                    World fallback = resolveFallbackWorld(worldName, profile.getRespawnWorld());
                    if (allowTeleportOut && fallback != null) {
                        mutatePlayer("world-profile-fee-teleport", player, () -> player.teleport(fallback.getSpawnLocation()));
                    }
                    return;
                }
            }
            if (profile.isForceGameMode()) {
                GameMode gameMode = parseGameMode(profile.getGameMode());
                if (gameMode != null && player.getGameMode() != gameMode) {
                    mutatePlayer("world-profile-game-mode", player, () -> player.setGameMode(gameMode));
                }
            }
            if (profile.isCustomSpawnEnabled()) {
                Location spawn = resolveProfileSpawn(player.getWorld(), profile);
                if (spawn != null && player.getLocation().distanceSquared(spawn) > 9.0) {
                    mutatePlayer("world-profile-spawn", player, () -> player.teleport(spawn));
                }
            }
            sendPlayerMessage(player, profile.getArrivalMessage(), worldName, null);
        }
    }

    private WorldProfileSettings profileFor(String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return null;
        }
        WorldRegistryEntry entry = worlds.get(worldKey(worldName));
        return entry == null ? null : entry.getProfileSettings();
    }

    private WorldInventoryGroup inventoryGroupForWorld(String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return null;
        }
        WorldRegistryEntry entry = worlds.get(worldKey(worldName));
        if (entry != null) {
            String groupId = entry.getProfileSettings().getInventoryGroupId();
            if (groupId != null && !groupId.isBlank()) {
                WorldInventoryGroup group = inventoryGroups.get(groupKey(groupId));
                if (group != null) {
                    return group;
                }
            }
        }
        for (WorldInventoryGroup group : inventoryGroups.values()) {
            if (group != null && group.containsWorld(worldName)) {
                return group;
            }
        }
        return null;
    }

    private boolean canAccessWorld(Player player, String worldName, WorldProfileSettings profile) {
        if (player == null || profile == null) {
            return true;
        }
        String bypassPermission = profile.getBypassPermission();
        if (bypassPermission != null && !bypassPermission.isBlank() && player.hasPermission(bypassPermission)) {
            return true;
        }
        String accessPermission = profile.getAccessPermission();
        return accessPermission == null || accessPermission.isBlank() || player.hasPermission(accessPermission);
    }

    private boolean consumeEntryFee(Player player, String worldName, WorldProfileSettings profile) {
        if (player == null || profile == null || !profile.isEntryFeeEnabled() || profile.getEntryFee() <= 0.0) {
            return true;
        }
        Object resolvedEconomy = getEconomy();
        if (resolvedEconomy == null) {
            return true;
        }
        if (getBalance(resolvedEconomy, player) < profile.getEntryFee()) {
            publishMessage(WorldChannelMessage.error("worldEntryFee", "InsufficientFunds:" + worldName));
            sendPlayerMessage(player, profile.getDenyMessage(), worldName, "Insufficient Funds");
            return false;
        }
        return withdrawPlayer(resolvedEconomy, player, profile.getEntryFee());
    }

    private Object getEconomy() {
        if (economy == null) {
            try {
                Class<?> economyClass = Class.forName("net.milkbowl.vault.economy.Economy");
                var registration = Bukkit.getServicesManager().getRegistration(economyClass);
                economy = registration == null ? null : registration.getProvider();
            } catch (ClassNotFoundException e) {
                economy = null;
            }
        }
        return economy;
    }

    private double getBalance(Object eco, Player player) {
        try {
            return (double) eco.getClass().getMethod("getBalance", Player.class).invoke(eco, player);
        } catch (Exception e) {
            return 0.0;
        }
    }

    private boolean withdrawPlayer(Object eco, Player player, double amount) {
        try {
            Object response = eco.getClass().getMethod("withdrawPlayer", Player.class, double.class).invoke(eco, player, amount);
            return (boolean) response.getClass().getMethod("transactionSuccess").invoke(response);
        } catch (Exception e) {
            Log.warn("[World] Economy withdraw failed: " + e.getMessage());
            return false;
        }
    }

    private Location resolveProfileSpawn(World world, WorldProfileSettings profile) {
        if (world == null) {
            return null;
        }
        if (profile == null || !profile.isCustomSpawnEnabled()) {
            return world.getSpawnLocation();
        }
        return new Location(world, profile.getSpawnX(), profile.getSpawnY(), profile.getSpawnZ(), profile.getSpawnYaw(), profile.getSpawnPitch());
    }

    private GameMode parseGameMode(String gameMode) {
        if (gameMode == null || gameMode.isBlank()) {
            return null;
        }
        try {
            return GameMode.valueOf(gameMode.toUpperCase(Locale.ROOT));
        } catch (Exception ignored) {
            return null;
        }
    }

    private List<String> createGeneratorHints() {
        LinkedHashSet<String> hints = new LinkedHashSet<>();
        List<String> commonIds = List.of("default", "normal", "overworld", "nether", "end", "flat");
        for (Plugin value : Bukkit.getPluginManager().getPlugins()) {
            if (value == null) {
                continue;
            }
            try {
                if (value.getDefaultWorldGenerator("__resync_probe__", null) != null) {
                    hints.add(value.getName());
                }
                for (String candidateId : commonIds) {
                    if (value.getDefaultWorldGenerator("__resync_probe__", candidateId) != null) {
                        hints.add(value.getName() + ":" + candidateId);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        List<String> output = new ArrayList<>(hints);
        output.sort(String.CASE_INSENSITIVE_ORDER);
        return output;
    }

    private Map<String, String> readGameRules(World world) {
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        for (GameRule<?> gameRule : GameRule.values()) {
            String value = readGameRule(world, gameRule);
            if (value != null) {
                values.put(gameRule.getName(), value);
            }
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private String readGameRule(World world, GameRule<?> gameRule) {
        try {
            Object value = world.getGameRuleValue((GameRule<Object>) gameRule);
            return value == null ? null : String.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private boolean applyGameRule(World world, String ruleName, String value) {
        GameRule<?> gameRule = GameRule.getByName(ruleName);
        if (gameRule == null) {
            return false;
        }
        Class<?> type = gameRule.getType();
        try {
            if (Boolean.class.equals(type)) {
                return world.setGameRule((GameRule<Boolean>) gameRule, Boolean.parseBoolean(value));
            }
            if (Integer.class.equals(type)) {
                return world.setGameRule((GameRule<Integer>) gameRule, Integer.parseInt(value));
            }
        } catch (IllegalArgumentException ignored) {
            return false;
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private String resolveGameRuleType(GameRule<?> gameRule) {
        if (gameRule == null || gameRule.getType() == null) {
            return "unknown";
        }
        if (Boolean.class.equals(gameRule.getType())) {
            return "boolean";
        }
        if (Integer.class.equals(gameRule.getType())) {
            return "integer";
        }
        return gameRule.getType().getSimpleName().toLowerCase(Locale.ROOT);
    }

    private Player findPlayer(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return null;
        }
        Player exact = Bukkit.getPlayerExact(playerName);
        return exact != null ? exact : Bukkit.getPlayer(playerName);
    }

    private void mutatePlayer(String operation, Player player, Runnable mutation) {
        playerDataAdmission.mutatePlayer(operation, player, mutation);
    }

    private World ensureWorldLoaded(String worldName, String action) {
        String normalizedName = sanitizeWorldName(worldName);
        if (normalizedName == null) {
            return null;
        }
        EventMutationScope mutation = beginEventMutation("loadWorld", List.of(normalizedName));
        if (mutation == null) {
            return null;
        }
        try (mutation) {
            World world = Bukkit.getWorld(normalizedName);
            if (world != null) {
                return world;
            }
            WorldOperationResult result = loadWorldSync(normalizedName);
            if (!result.isSuccess()) {
                publishMessage(WorldChannelMessage.error(action, result.getMessage()));
                return null;
            }
            return Bukkit.getWorld(normalizedName);
        }
    }

    private WorldOperationResult teleportPlayer(Player player, Location target, String action, String message) {
        if (player == null || target == null || target.getWorld() == null) {
            return WorldOperationResult.failure(action, null, "InvalidTeleportTarget");
        }
        String sourceWorld = player.getWorld() == null ? null : player.getWorld().getName();
        List<String> names = mergeWorldNames(mergeWorldNames(List.of(), sourceWorld), target.getWorld().getName());
        EventMutationScope mutation = beginEventMutation("teleportPlayer", names);
        if (mutation == null) {
            return WorldOperationResult.failure(action, target.getWorld().getName(), "WORLD_REPLACEMENT_FENCE_CLOSED");
        }
        try (mutation) {
            boolean teleported = playerDataAdmission.mutatePlayer("world-teleport", player, () -> player.teleport(target));
            if (!teleported) {
                return WorldOperationResult.failure(action, target.getWorld().getName(), "TeleportFailed");
            }
            LinkedHashMap<String, Object> data = new LinkedHashMap<>();
            data.put("playerId", player.getUniqueId().toString());
            data.put("playerName", player.getName());
            data.put("worldName", target.getWorld().getName());
            data.put("x", target.getX());
            data.put("y", target.getY());
            data.put("z", target.getZ());
            data.put("yaw", target.getYaw());
            data.put("pitch", target.getPitch());
            publishMessage(WorldChannelMessage.event("worldPlayerTeleported", data));
            return WorldOperationResult.success(action, target.getWorld().getName(), message)
                .withData("playerName", player.getName())
                .withData("worldName", target.getWorld().getName())
                .withData("x", target.getX())
                .withData("y", target.getY())
                .withData("z", target.getZ())
                .withData("yaw", target.getYaw())
                .withData("pitch", target.getPitch());
        }
    }

    private WorldOperationResult usePortal(Player player, WorldPortal portal, String action) {
        if (player == null || portal == null) {
            return WorldOperationResult.failure(action, null, "InvalidPortal");
        }
        if (!portal.isEnabled()) {
            return WorldOperationResult.failure(action, portal.getSourceWorld(), "PortalDisabled");
        }
        if (isPortalCooldownActive(player.getUniqueId(), portal)) {
            return WorldOperationResult.failure(action, portal.getSourceWorld(), "PortalCooldownActive")
                .withData("portalId", portal.getPortalId())
                .withData("portalName", portal.getPortalName());
        }
        if (!canAccessPortal(player, portal)) {
            sendPlayerMessage(player, null, portal.getDestinationWorld(), "Portal Denied");
            setPortalCooldown(player.getUniqueId(), portal.getPortalId(), System.currentTimeMillis() + 1000L);
            return WorldOperationResult.failure(action, portal.getSourceWorld(), "PortalAccessDenied")
                .withData("portalId", portal.getPortalId())
                .withData("portalName", portal.getPortalName());
        }
        if (!consumePortalFee(player, portal)) {
            setPortalCooldown(player.getUniqueId(), portal.getPortalId(), System.currentTimeMillis() + 1000L);
            return WorldOperationResult.failure(action, portal.getSourceWorld(), "PortalFeeFailed")
                .withData("portalId", portal.getPortalId())
                .withData("portalName", portal.getPortalName());
        }
        World destinationWorld = ensureWorldLoaded(portal.getDestinationWorld(), action);
        if (destinationWorld == null) {
            return WorldOperationResult.failure(action, portal.getDestinationWorld(), "WorldLoadFailed")
                .withData("portalId", portal.getPortalId())
                .withData("portalName", portal.getPortalName());
        }
        Location target = resolvePortalTarget(portal, destinationWorld);
        Vector velocity = portal.isPreserveVelocity() && player.getVelocity() != null ? player.getVelocity().clone() : null;
        WorldOperationResult result = teleportPlayer(player, target, action, "PlayerTeleported")
            .withData("portalId", portal.getPortalId())
            .withData("portalName", portal.getPortalName());
        if (!result.isSuccess()) {
            return result;
        }
        if (velocity != null) {
            mutatePlayer("world-portal-velocity", player, () -> player.setVelocity(velocity));
        } else if ("CANNON".equalsIgnoreCase(portal.getDestinationMode())) {
            mutatePlayer("world-portal-cannon", player, () -> player.setVelocity(target.getDirection().normalize().multiply(portal.getCannonPower())));
        }
        long now = System.currentTimeMillis();
        setPortalCooldown(player.getUniqueId(), portal.getPortalId(), now + portal.getCooldownMillis());
        portal.setLastUsedAt(now);
        if (portal.getEnterMessage() != null && !portal.getEnterMessage().isBlank()) {
            sendPlayerMessage(player, portal.getEnterMessage(), destinationWorld.getName(), null);
        }
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("portalId", portal.getPortalId());
        data.put("playerId", player.getUniqueId().toString());
        data.put("playerName", player.getName());
        data.put("sourceWorld", portal.getSourceWorld());
        data.put("destinationWorld", destinationWorld.getName());
        data.put("priority", portal.getPriority());
        publishMessage(WorldChannelMessage.event("portalUsed", data));
        return result;
    }

    private void tryVehiclePortalTeleport(Vehicle vehicle, Location location) {
        if (vehicle == null || location == null || location.getWorld() == null) {
            return;
        }
        String sourceWorld = location.getWorld().getName();
        List<WorldPortal> sourcePortals = portalIndex.get(worldKey(sourceWorld));
        if (sourcePortals == null || sourcePortals.isEmpty()) {
            return;
        }
        for (WorldPortal portal : sourcePortals) {
            if (portal == null || !portal.isEnabled() || !portal.isVehiclePassthroughEnabled() || !portal.contains(location)) {
                continue;
            }
            World destinationWorld = ensureWorldLoaded(portal.getDestinationWorld(), "vehiclePortalTeleport");
            if (destinationWorld == null) {
                return;
            }
            Location target = resolvePortalTarget(portal, destinationWorld);
            Vector velocity = portal.isPreserveVelocity() && vehicle.getVelocity() != null ? vehicle.getVelocity().clone() : null;
            if (!vehicle.teleport(target)) {
                return;
            }
            if (velocity != null) {
                vehicle.setVelocity(velocity);
            } else if ("CANNON".equalsIgnoreCase(portal.getDestinationMode())) {
                vehicle.setVelocity(target.getDirection().normalize().multiply(portal.getCannonPower()));
            }
            long now = System.currentTimeMillis();
            portal.setLastUsedAt(now);
            publishMessage(WorldChannelMessage.event("portalUsed", Map.of(
                "portalId", portal.getPortalId(),
                "sourceWorld", portal.getSourceWorld(),
                "destinationWorld", destinationWorld.getName(),
                "vehicleType", vehicle.getType().name()
            )));
            return;
        }
    }

    private Location resolveLinkedPortalDestination(Entity entity, Location from, PlayerTeleportEvent.TeleportCause cause) {
        if (from == null || from.getWorld() == null || cause == null) {
            return null;
        }
        World sourceWorld = from.getWorld();
        WorldProfileSettings profile = profileFor(sourceWorld.getName());
        if (profile == null) {
            return null;
        }
        if (cause == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL) {
            if (!profile.isAutoLinkNetherPortal()) {
                return null;
            }
            World targetWorld = sourceWorld.getEnvironment() == World.Environment.NETHER
                ? ensureWorldLoaded(profile.getLinkedOverworld(), "linkedNetherPortal")
                : ensureWorldLoaded(profile.getLinkedNetherWorld(), "linkedNetherPortal");
            if (targetWorld == null) {
                return null;
            }
            double scale = sourceWorld.getEnvironment() == World.Environment.NETHER ? profile.getNetherScale() : 1.0 / profile.getNetherScale();
            return buildLinkedLocation(from, targetWorld, scale, entity);
        }
        if (cause == PlayerTeleportEvent.TeleportCause.END_PORTAL || cause == PlayerTeleportEvent.TeleportCause.END_GATEWAY) {
            if (!profile.isAutoLinkEndPortal()) {
                return null;
            }
            World targetWorld = sourceWorld.getEnvironment() == World.Environment.THE_END
                ? ensureWorldLoaded(profile.getLinkedOverworld(), "linkedEndPortal")
                : ensureWorldLoaded(profile.getLinkedEndWorld(), "linkedEndPortal");
            if (targetWorld == null) {
                return null;
            }
            double scale = sourceWorld.getEnvironment() == World.Environment.THE_END ? profile.getEndScale() : 1.0 / profile.getEndScale();
            return buildLinkedLocation(from, targetWorld, scale, entity);
        }
        return null;
    }

    private Location buildLinkedLocation(Location from, World targetWorld, double scale, Entity entity) {
        if (from == null || targetWorld == null) {
            return null;
        }
        double x = from.getX() * scale;
        double z = from.getZ() * scale;
        double y = Math.max(targetWorld.getMinHeight() + 1, Math.min(from.getY(), targetWorld.getMaxHeight() - 2));
        Location location = new Location(targetWorld, x, y, z, from.getYaw(), from.getPitch());
        if (entity instanceof Player) {
            return findSafePortalTarget(location);
        }
        return location;
    }

    private WorldSignPortal findSignPortal(Block block) {
        if (block == null) {
            return null;
        }
        for (WorldSignPortal signPortal : signPortals.values()) {
            if (signPortal != null && signPortal.matches(block)) {
                return signPortal;
            }
        }
        return null;
    }

    private WorldPortal resolveSignPortalDestination(WorldSignPortal signPortal) {
        if (signPortal == null) {
            return null;
        }
        if (signPortal.getPortalId() != null && !signPortal.getPortalId().isBlank()) {
            WorldPortal direct = portals.get(signPortal.getPortalId());
            if (direct != null) {
                return direct;
            }
        }
        PortalLookupResult lookup = findPortal(signPortal.getPortalName());
        return lookup.portal();
    }

    private boolean matchesPurgeCategory(Entity entity, boolean monsters, boolean animals, boolean ambient, boolean misc, boolean vehicles, boolean items) {
        if (entity instanceof Vehicle) {
            return vehicles;
        }
        if (entity instanceof Item) {
            return items;
        }
        if (entity instanceof Monster) {
            return monsters;
        }
        if (entity instanceof Animals || entity instanceof WaterMob || entity instanceof Axolotl) {
            return animals;
        }
        if (entity instanceof Ambient) {
            return ambient;
        }
        return misc;
    }

    private WorldInventoryGroup normalizeInventoryGroup(WorldInventoryGroup group, String fallbackId) {
        if (group == null) {
            return null;
        }
        String groupId = group.getGroupId();
        if ((groupId == null || groupId.isBlank()) && fallbackId != null && !fallbackId.isBlank()) {
            groupId = fallbackId;
        }
        if (groupId == null || groupId.isBlank()) {
            return null;
        }
        WorldInventoryGroup normalized = group.copy();
        normalized.setGroupId(groupId.trim());
        if (normalized.getDisplayName() == null || normalized.getDisplayName().isBlank()) {
            normalized.setDisplayName(normalized.getGroupId());
        }
        LinkedHashSet<String> worldNames = new LinkedHashSet<>();
        for (String worldName : normalized.getWorlds()) {
            String sanitized = sanitizeWorldName(worldName);
            if (sanitized != null) {
                worldNames.add(sanitized);
            }
        }
        normalized.setWorlds(new ArrayList<>(worldNames));
        normalized.setUpdatedAt(System.currentTimeMillis());
        return normalized;
    }

    private void synchronizeInventoryGroupWorldAssignments(WorldInventoryGroup updated, WorldInventoryGroup previous) {
        Set<String> previousWorlds = new LinkedHashSet<>();
        if (previous != null) {
            previousWorlds.addAll(previous.getWorlds());
        }
        Set<String> nextWorlds = new LinkedHashSet<>(updated.getWorlds());
        for (String worldName : previousWorlds) {
            if (nextWorlds.contains(worldName)) {
                continue;
            }
            WorldRegistryEntry entry = worlds.get(worldKey(worldName));
            if (entry == null) {
                continue;
            }
            WorldProfileSettings profile = entry.getProfileSettings();
            if (updated.getGroupId().equalsIgnoreCase(profile.getInventoryGroupId())) {
                profile.setInventoryGroupId("");
                entry.setProfileSettings(profile);
                entry.setUpdatedAt(System.currentTimeMillis());
            }
        }
        for (WorldRegistryEntry entry : worlds.values()) {
            WorldProfileSettings profile = entry.getProfileSettings();
            if (!updated.getGroupId().equalsIgnoreCase(profile.getInventoryGroupId())) {
                continue;
            }
            if (!nextWorlds.contains(entry.getWorldName())) {
                profile.setInventoryGroupId("");
                entry.setProfileSettings(profile);
                entry.setUpdatedAt(System.currentTimeMillis());
            }
        }
        for (String worldName : nextWorlds) {
            WorldRegistryEntry entry = getOrCreateEntry(worldName);
            WorldProfileSettings profile = entry.getProfileSettings();
            profile.setInventoryGroupId(updated.getGroupId());
            entry.setProfileSettings(profile);
            entry.setUpdatedAt(System.currentTimeMillis());
        }
    }

    private boolean canAccessPortal(Player player, WorldPortal portal) {
        if (player == null || portal == null) {
            return true;
        }
        String bypassPermission = portal.getBypassPermission();
        if (bypassPermission != null && !bypassPermission.isBlank() && player.hasPermission(bypassPermission)) {
            return true;
        }
        String accessPermission = portal.getAccessPermission();
        return accessPermission == null || accessPermission.isBlank() || player.hasPermission(accessPermission);
    }

    private boolean consumePortalFee(Player player, WorldPortal portal) {
        if (player == null || portal == null || !portal.isUsageFeeEnabled() || portal.getUsageFee() <= 0.0) {
            return true;
        }
        Object resolvedEconomy = getEconomy();
        if (resolvedEconomy == null) {
            return true;
        }
        if (getBalance(resolvedEconomy, player) < portal.getUsageFee()) {
            publishMessage(WorldChannelMessage.error("portalFee", "InsufficientFunds:" + portal.getPortalId()));
            sendPlayerMessage(player, null, portal.getDestinationWorld(), "Insufficient Funds");
            return false;
        }
        boolean success = withdrawPlayer(resolvedEconomy, player, portal.getUsageFee());
        if (!success) {
            publishMessage(WorldChannelMessage.error("portalFee", "WithdrawFailed:" + portal.getPortalId()));
            sendPlayerMessage(player, null, portal.getDestinationWorld(), "Portal Fee Failed");
        }
        return success;
    }

    private boolean isPortalCooldownActive(UUID playerId, WorldPortal portal) {
        if (playerId == null || portal == null || portal.getPortalId() == null || portal.getPortalId().isBlank()) {
            return false;
        }
        Map<String, Long> cooldowns = portalCooldowns.get(playerId);
        if (cooldowns == null || cooldowns.isEmpty()) {
            return false;
        }
        long until = cooldowns.getOrDefault(portal.getPortalId(), 0L);
        return until > System.currentTimeMillis();
    }

    private void setPortalCooldown(UUID playerId, String portalId, long until) {
        if (playerId == null || portalId == null || portalId.isBlank()) {
            return;
        }
        portalCooldowns.computeIfAbsent(playerId, ignored -> new ConcurrentHashMap<>()).put(portalId, until);
    }

    private Location resolvePortalTarget(WorldPortal portal, World destinationWorld) {
        Location target = new Location(destinationWorld,
            portal.getDestinationX(),
            portal.getDestinationY(),
            portal.getDestinationZ(),
            portal.getDestinationYaw(),
            portal.getDestinationPitch());
        return portal.isSafeTeleport() ? findSafePortalTarget(target) : target;
    }

    private Location findSafePortalTarget(Location target) {
        if (target == null || target.getWorld() == null) {
            return target;
        }
        World world = target.getWorld();
        int baseX = target.getBlockX();
        int baseY = Math.max(world.getMinHeight() + 1, Math.min(target.getBlockY(), world.getMaxHeight() - 2));
        int baseZ = target.getBlockZ();
        for (int radius = 0; radius <= 4; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (radius > 0 && Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
                        continue;
                    }
                    for (int dy = -2; dy <= 4; dy++) {
                        Location candidate = createSafeStandingLocation(world, baseX + dx, baseY + dy, baseZ + dz, target.getYaw(), target.getPitch());
                        if (candidate != null) {
                            return candidate;
                        }
                    }
                }
            }
        }
        Location highest = createSafeStandingLocation(world, baseX, world.getHighestBlockYAt(baseX, baseZ) + 1, baseZ, target.getYaw(), target.getPitch());
        return highest == null ? target : highest;
    }

    private Location createSafeStandingLocation(World world, int x, int y, int z, float yaw, float pitch) {
        if (!isSafeStandingLocation(world, x, y, z)) {
            return null;
        }
        return new Location(world, x + 0.5, y, z + 0.5, yaw, pitch);
    }

    private boolean isSafeStandingLocation(World world, int x, int y, int z) {
        if (world == null || y <= world.getMinHeight() || y >= world.getMaxHeight() - 1) {
            return false;
        }
        Block ground = world.getBlockAt(x, y - 1, z);
        Block feet = world.getBlockAt(x, y, z);
        Block head = world.getBlockAt(x, y + 1, z);
        return isSafeGround(ground) && isPassable(feet) && isPassable(head);
    }

    private boolean isPassable(Block block) {
        if (block == null) {
            return false;
        }
        return block.isPassable() || !block.getType().isSolid();
    }

    private boolean isSafeGround(Block block) {
        if (block == null || block.isLiquid()) {
            return false;
        }
        Material type = block.getType();
        if (!type.isSolid()) {
            return false;
        }
        return switch (type) {
            case LAVA, MAGMA_BLOCK, CAMPFIRE, SOUL_CAMPFIRE, FIRE, SOUL_FIRE, CACTUS -> false;
            default -> true;
        };
    }

    private void sendPlayerMessage(Player player, String template, String worldName, String fallback) {
        if (player == null) {
            return;
        }
        String message = template == null || template.isBlank() ? fallback : template;
        if (message == null || message.isBlank()) {
            return;
        }
        String resolvedWorld = worldName == null ? "" : worldName;
        String formatted = message
            .replace("%world%", resolvedWorld)
            .replace("{world}", resolvedWorld)
            .replace("<world>", resolvedWorld);
        player.sendMessage("[ReSync] " + formatted);
    }

    private void applyWorldBooleanSetter(World world, String methodName, boolean value) {
        if (world == null || methodName == null || methodName.isBlank()) {
            return;
        }
        try {
            World.class.getMethod(methodName, boolean.class).invoke(world, value);
        } catch (Exception ignored) {
        }
    }

    private void applyWorldSpawnFlags(World world, boolean monsters, boolean animals) {
        if (world == null) {
            return;
        }
        try {
            World.class.getMethod("setSpawnFlags", boolean.class, boolean.class).invoke(world, monsters, animals);
        } catch (Exception ignored) {
        }
    }

    private Comparator<WorldPortal> portalComparator() {
        return Comparator.comparingInt(WorldPortal::getPriority).reversed()
            .thenComparing(WorldPortal::getPortalName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
    }

    private record PortalLookupResult(WorldPortal portal, String errorMessage) {
    }

    private record MetadataSnapshot(List<WorldRegistryEntry> worlds, List<WorldPortal> portals,
                                    List<WorldInventoryGroup> inventoryGroups, List<WorldSignPortal> signPortals,
                                    Map<UUID, Map<String, WorldPlayerState>> playerStates) {
    }

    private record ClonePreparation(String source, String target, Path sourceFolder, Path targetFolder, WorldRegistryEntry sourceEntry, WorldOperationResult failure) {
    }

    private record ItemStackTransform(String encoded, boolean changed) {
    }

    private void publishSnapshotEvent() {
        publishMessage(WorldChannelMessage.event("snapshot", createSnapshotSync()));
    }

    private void publishMessage(WorldChannelMessage message) {
        for (WorldManagementListener listener : listeners) {
            try {
                listener.onMessage(message);
            } catch (Exception ignored) {
            }
        }
    }

    private void replaceMetadata(WorldStateStorage.State state) {
        if (state == null) {
            replaceMetadata(List.of(), List.of(), List.of(), List.of(), Map.of());
            return;
        }
        replaceMetadata(state.worlds(), state.portals(), state.inventoryGroups(), state.signPortals(), state.playerStates());
    }

    private void validateCandidateMetadata(WorldStateStorage.State state) throws IOException {
        Set<String> worldKeys = new LinkedHashSet<>();
        for (WorldRegistryEntry entry : state.worlds()) {
            if (entry == null || sanitizeWorldName(entry.getWorldName()) == null
                || !worldKeys.add(worldKey(entry.getWorldName()))) {
                throw new IOException("World management candidate contains invalid or duplicate world metadata");
            }
        }
        Set<String> portalIds = new LinkedHashSet<>();
        for (WorldPortal portal : state.portals()) {
            if (portal == null || portal.getPortalId() == null || portal.getPortalId().isBlank()
                || !portalIds.add(portal.getPortalId())) {
                throw new IOException("World management candidate contains invalid or duplicate portal metadata");
            }
        }
        Set<String> groupKeys = new LinkedHashSet<>();
        for (WorldInventoryGroup group : state.inventoryGroups()) {
            if (group == null || group.getGroupId() == null || group.getGroupId().isBlank()
                || !groupKeys.add(groupKey(group.getGroupId()))) {
                throw new IOException("World management candidate contains invalid or duplicate inventory metadata");
            }
        }
        Set<String> signIds = new LinkedHashSet<>();
        for (WorldSignPortal signPortal : state.signPortals()) {
            if (signPortal == null || signPortal.getSignId() == null || signPortal.getSignId().isBlank()
                || !signIds.add(signPortal.getSignId())) {
                throw new IOException("World management candidate contains invalid or duplicate sign metadata");
            }
        }
        for (Map<String, WorldPlayerState> states : state.playerStates().values()) {
            if (states == null) {
                throw new IOException("World management candidate contains invalid player metadata");
            }
            for (Map.Entry<String, WorldPlayerState> entry : states.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                    throw new IOException("World management candidate contains invalid player state metadata");
                }
            }
        }
    }

    private void replaceMetadata(MetadataSnapshot state) {
        replaceMetadata(state.worlds(), state.portals(), state.inventoryGroups(), state.signPortals(), state.playerStates());
    }

    private void replaceMetadata(Collection<WorldRegistryEntry> worldEntries, Collection<WorldPortal> portalEntries,
                                 Collection<WorldInventoryGroup> groupEntries, Collection<WorldSignPortal> signEntries,
                                 Map<UUID, Map<String, WorldPlayerState>> stateEntries) {
        Map<String, WorldRegistryEntry> nextWorlds = new LinkedHashMap<>();
        if (worldEntries != null) {
            for (WorldRegistryEntry entry : worldEntries) {
                if (entry == null || entry.getWorldName() == null || entry.getWorldName().isBlank()) {
                    continue;
                }
                nextWorlds.put(worldKey(entry.getWorldName()), entry.copy());
            }
        }
        Map<String, WorldPortal> nextPortals = new LinkedHashMap<>();
        if (portalEntries != null) {
            for (WorldPortal portal : portalEntries) {
                if (portal == null || portal.getPortalId() == null || portal.getPortalId().isBlank()) {
                    continue;
                }
                WorldPortal copy = portal.copy();
                copy.normalizeBounds();
                nextPortals.put(copy.getPortalId(), copy);
            }
        }
        Map<String, WorldInventoryGroup> nextGroups = new LinkedHashMap<>();
        if (groupEntries != null) {
            for (WorldInventoryGroup group : groupEntries) {
                if (group == null || group.getGroupId() == null || group.getGroupId().isBlank()) {
                    continue;
                }
                nextGroups.put(groupKey(group.getGroupId()), group.copy());
            }
        }
        Map<String, WorldSignPortal> nextSigns = new LinkedHashMap<>();
        if (signEntries != null) {
            for (WorldSignPortal signPortal : signEntries) {
                if (signPortal == null || signPortal.getSignId() == null || signPortal.getSignId().isBlank()) {
                    continue;
                }
                nextSigns.put(signPortal.getSignId(), signPortal.copy());
            }
        }
        Map<UUID, Map<String, WorldPlayerState>> nextPlayerStates = new LinkedHashMap<>();
        if (stateEntries != null) {
            for (Map.Entry<UUID, Map<String, WorldPlayerState>> entry : stateEntries.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                Map<String, WorldPlayerState> perWorld = new LinkedHashMap<>();
                if (entry.getValue() != null) {
                    for (Map.Entry<String, WorldPlayerState> stateEntry : entry.getValue().entrySet()) {
                        if (stateEntry.getKey() == null || stateEntry.getKey().isBlank() || stateEntry.getValue() == null) {
                            continue;
                        }
                        perWorld.put(stateEntry.getKey(), stateEntry.getValue().copy());
                    }
                }
                nextPlayerStates.put(entry.getKey(), perWorld);
            }
        }
        worlds.clear();
        worlds.putAll(nextWorlds);
        portals.clear();
        portals.putAll(nextPortals);
        inventoryGroups.clear();
        inventoryGroups.putAll(nextGroups);
        signPortals.clear();
        signPortals.putAll(nextSigns);
        playerStates.clear();
        for (Map.Entry<UUID, Map<String, WorldPlayerState>> entry : nextPlayerStates.entrySet()) {
            playerStates.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
        }
        rebuildPortalIndex();
    }

    private MetadataSnapshot snapshotMetadata() {
        List<WorldRegistryEntry> worldEntries = new ArrayList<>();
        worlds.values().forEach(entry -> worldEntries.add(entry.copy()));
        List<WorldPortal> portalEntries = new ArrayList<>();
        portals.values().forEach(portal -> portalEntries.add(portal.copy()));
        List<WorldInventoryGroup> groupEntries = new ArrayList<>();
        inventoryGroups.values().forEach(group -> groupEntries.add(group.copy()));
        List<WorldSignPortal> signEntries = new ArrayList<>();
        signPortals.values().forEach(signPortal -> signEntries.add(signPortal.copy()));
        Map<UUID, Map<String, WorldPlayerState>> stateEntries = new LinkedHashMap<>();
        for (Map.Entry<UUID, Map<String, WorldPlayerState>> entry : playerStates.entrySet()) {
            Map<String, WorldPlayerState> perWorld = new LinkedHashMap<>();
            if (entry.getValue() != null) {
                for (Map.Entry<String, WorldPlayerState> stateEntry : entry.getValue().entrySet()) {
                    if (stateEntry.getKey() != null && stateEntry.getValue() != null) {
                        perWorld.put(stateEntry.getKey(), stateEntry.getValue().copy());
                    }
                }
            }
            stateEntries.put(entry.getKey(), perWorld);
        }
        return new MetadataSnapshot(worldEntries, portalEntries, groupEntries, signEntries, stateEntries);
    }

    private void persistWorlds() {
        List<WorldRegistryEntry> entries = new ArrayList<>();
        for (WorldRegistryEntry entry : worlds.values()) {
            entries.add(entry.copy());
        }
        entries.sort(Comparator.comparing(WorldRegistryEntry::getWorldName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        storage.saveWorlds(entries);
    }

    private void persistWorldsAsync() {
        List<WorldRegistryEntry> entries = new ArrayList<>();
        for (WorldRegistryEntry entry : worlds.values()) {
            entries.add(entry.copy());
        }
        entries.sort(Comparator.comparing(WorldRegistryEntry::getWorldName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        submitStorageMutation("persistWorlds", () -> storage.saveWorlds(entries));
    }

    private void persistPortals() {
        List<WorldPortal> entries = new ArrayList<>();
        for (WorldPortal portal : portals.values()) {
            entries.add(portal.copy());
        }
        entries.sort(portalComparator());
        storage.savePortals(entries);
    }

    private void persistInventoryGroups() {
        List<WorldInventoryGroup> entries = new ArrayList<>();
        for (WorldInventoryGroup group : inventoryGroups.values()) {
            entries.add(group.copy());
        }
        entries.sort(Comparator.comparing(WorldInventoryGroup::getDisplayName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(WorldInventoryGroup::getGroupId, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        storage.saveInventoryGroups(entries);
    }

    private void persistSignPortals() {
        List<WorldSignPortal> entries = new ArrayList<>();
        for (WorldSignPortal signPortal : signPortals.values()) {
            entries.add(signPortal.copy());
        }
        entries.sort(Comparator.comparing(WorldSignPortal::getWorldName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparingInt(WorldSignPortal::getY)
            .thenComparingInt(WorldSignPortal::getX)
            .thenComparingInt(WorldSignPortal::getZ));
        storage.saveSignPortals(entries);
    }

    private void persistPlayerStates() {
        Map<UUID, Map<String, WorldPlayerState>> copy = new LinkedHashMap<>();
        for (Map.Entry<UUID, Map<String, WorldPlayerState>> entry : playerStates.entrySet()) {
            Map<String, WorldPlayerState> states = new LinkedHashMap<>();
            if (entry.getValue() != null) {
                for (Map.Entry<String, WorldPlayerState> stateEntry : entry.getValue().entrySet()) {
                    if (stateEntry.getValue() != null) {
                        states.put(stateEntry.getKey(), stateEntry.getValue().copy());
                    }
                }
            }
            copy.put(entry.getKey(), states);
        }
        storage.savePlayerStates(copy);
    }

    private void persistPlayerStatesAsync() {
        Map<UUID, Map<String, WorldPlayerState>> copy = new LinkedHashMap<>();
        for (Map.Entry<UUID, Map<String, WorldPlayerState>> entry : playerStates.entrySet()) {
            Map<String, WorldPlayerState> states = new LinkedHashMap<>();
            if (entry.getValue() != null) {
                for (Map.Entry<String, WorldPlayerState> stateEntry : entry.getValue().entrySet()) {
                    if (stateEntry.getValue() != null) {
                        states.put(stateEntry.getKey(), stateEntry.getValue().copy());
                    }
                }
            }
            copy.put(entry.getKey(), states);
        }
        submitStorageMutation("persistPlayerStates", () -> storage.savePlayerStates(copy));
    }

    private void submitStorageMutation(String action, Runnable operation) {
        EventMutationScope scope = beginEventMutation(action, List.copyOf(worlds.keySet()));
        if (scope == null) {
            return;
        }
        try {
            storageExecutor.submitLatest(action, () -> {
                try {
                    operation.run();
                } catch (RuntimeException | Error failure) {
                    Log.warn("World storage write failed for " + action + ": " + failure.getMessage());
                    throw failure;
                }
            }, scope::close);
        } catch (RuntimeException | Error exception) {
            scope.close();
            throw exception;
        }
    }

    private void persistAll() {
        persistWorlds();
        persistPortals();
        persistInventoryGroups();
        persistSignPortals();
        persistPlayerStates();
    }

    private boolean reconcileStoredStateItems(WorldPlayerState state, UnaryOperator<ItemStack> transformer) {
        if (state == null) {
            return false;
        }
        boolean changed = false;
        ItemStackTransform inventory = transformEncodedItems(state.getInventory(), 36, transformer);
        if (inventory.changed()) {
            state.setInventory(inventory.encoded());
            changed = true;
        }
        ItemStackTransform armor = transformEncodedItems(state.getArmor(), 4, transformer);
        if (armor.changed()) {
            state.setArmor(armor.encoded());
            changed = true;
        }
        ItemStackTransform offhand = transformEncodedItems(state.getOffhand(), 1, transformer);
        if (offhand.changed()) {
            state.setOffhand(offhand.encoded());
            changed = true;
        }
        ItemStackTransform enderChest = transformEncodedItems(state.getEnderChest(), 54, transformer);
        if (enderChest.changed()) {
            state.setEnderChest(enderChest.encoded());
            changed = true;
        }
        return changed;
    }

    private ItemStackTransform transformEncodedItems(String encoded, int fallbackSize, UnaryOperator<ItemStack> transformer) {
        ItemStack[] items = WorldPlayerStateCodec.decodeItemStacks(encoded, fallbackSize);
        boolean changed = false;
        for (int index = 0; index < items.length; index++) {
            ItemStack current = items[index];
            ItemStack updated = transformer.apply(current);
            if (updated != current) {
                items[index] = updated;
                changed = true;
            }
        }
        return new ItemStackTransform(changed ? WorldPlayerStateCodec.encodeItemStacks(items) : encoded, changed);
    }

    private String sanitizeWorldName(String worldName) {
        if (worldName == null) {
            return null;
        }
        String trimmed = worldName.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..")) {
            return null;
        }
        return trimmed;
    }

    private String worldKey(String worldName) {
        return worldName == null ? "" : worldName.toLowerCase(Locale.ROOT);
    }

    private String groupKey(String groupId) {
        return groupId == null ? "" : groupId.toLowerCase(Locale.ROOT);
    }

    private boolean equalsWorld(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return left.equalsIgnoreCase(right);
    }

    private World.Environment parseEnvironment(String environment) {
        if (environment == null || environment.isBlank()) {
            return null;
        }
        try {
            return World.Environment.valueOf(environment.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private Difficulty parseDifficulty(String difficulty) {
        if (difficulty == null || difficulty.isBlank()) {
            return null;
        }
        try {
            return Difficulty.valueOf(difficulty.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private Long parseSeed(String seed) {
        if (seed == null || seed.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(seed);
        } catch (NumberFormatException ignored) {
            return (long) seed.hashCode();
        }
    }

    private WorldOperationResult guardedWorldMutation(String action, String worldName, Supplier<WorldOperationResult> operation) {
        return guardedWorldMutation(action, worldName == null ? List.of() : List.of(worldName), operation);
    }

    private WorldOperationResult guardedWorldMutation(String action, Collection<String> worldNames,
                                                      Supplier<WorldOperationResult> operation) {
        List<String> names = worldNames == null ? List.of() : worldNames.stream().distinct().toList();
        String target = names.isEmpty() ? null : names.getFirst();
        if (names.isEmpty()) {
            return WorldOperationResult.failure(action, target, "WorldPersistenceIdentityRejected");
        }
        try (WorldExternalPersistenceCapability.MutationLease ignored = externalPersistenceCapability.acquireNormalMutation(action, names)) {
            return operation.get();
        } catch (WorldExternalPersistenceCapability.IdentityRejectedException exception) {
            return WorldOperationResult.failure(action, target, "WorldPersistenceIdentityRejected");
        } catch (WorldExternalPersistenceCapability.OperationRejectedException exception) {
            return WorldOperationResult.failure(action, target, exception.code());
        }
    }

    private WorldOperationResult guardedWorldCreationMutation(String action, Collection<String> worldNames,
                                                               Supplier<WorldOperationResult> operation) {
        List<String> names = worldNames == null ? List.of() : worldNames.stream().distinct().toList();
        if (names.isEmpty()) {
            return WorldOperationResult.failure(action, null, "WorldPersistenceIdentityRejected");
        }
        List<WorldExternalPersistenceCapability.MutationLease> leases = new ArrayList<>();
        try {
            for (String name : names) {
                leases.add(externalPersistenceCapability.acquireCreation(action, name));
            }
            return operation.get();
        } catch (WorldExternalPersistenceCapability.IdentityRejectedException exception) {
            return WorldOperationResult.failure(action, names.getFirst(), "WorldPersistenceIdentityRejected");
        } catch (WorldExternalPersistenceCapability.OperationRejectedException exception) {
            return WorldOperationResult.failure(action, names.getFirst(), exception.code());
        } finally {
            leases.forEach(WorldExternalPersistenceCapability.MutationLease::close);
        }
    }

    private EventMutationScope beginEventMutation(String action, Collection<String> worldNames) {
        List<WorldExternalPersistenceCapability.MutationLease> leases = acquireWorldLeases(action, worldNames);
        if (leases == null) {
            return null;
        }
        return new EventMutationScope(plugin, leases);
    }

    private List<WorldExternalPersistenceCapability.MutationLease> acquireWorldLeases(String action,
                                                                                        Collection<String> worldNames) {
        if (worldNames == null || worldNames.isEmpty()) {
            return null;
        }
        List<WorldExternalPersistenceCapability.MutationLease> leases = new ArrayList<>();
        try {
            for (String worldName : worldNames) {
                leases.add(externalPersistenceCapability.acquireNormalMutation(action, worldName));
            }
            return leases;
        } catch (WorldExternalPersistenceCapability.IdentityRejectedException | WorldExternalPersistenceCapability.OperationRejectedException exception) {
            leases.forEach(WorldExternalPersistenceCapability.MutationLease::close);
            return null;
        }
    }

    private List<String> portalWorldNames(String portalIdOrName) {
        if (portalIdOrName == null || portalIdOrName.isBlank()) {
            return List.of();
        }
        WorldPortal portal = portals.get(portalIdOrName);
        if (portal == null) {
            for (WorldPortal candidate : portals.values()) {
                if (portalIdOrName.equalsIgnoreCase(candidate.getPortalName())) {
                    portal = candidate;
                    break;
                }
            }
        }
        if (portal == null) {
            return List.of();
        }
        return mergeWorldNames(mergeWorldNames(List.of(), portal.getSourceWorld()), portal.getDestinationWorld());
    }

    private List<String> inventoryGroupWorldNames(String groupId) {
        WorldInventoryGroup group = groupId == null ? null : inventoryGroups.get(groupKey(groupId));
        return group == null || group.getWorlds() == null ? List.of() : List.copyOf(group.getWorlds());
    }

    private String signPortalWorldName(String signId) {
        WorldSignPortal signPortal = signId == null ? null : signPortals.get(signId);
        return signPortal == null ? null : signPortal.getWorldName();
    }

    private static final class EventMutationScope implements AutoCloseable {
        private final List<WorldExternalPersistenceCapability.MutationLease> leases;
        private final Plugin plugin;
        private boolean closed;
        private boolean deferred;
        private boolean scheduled;

        private EventMutationScope(Plugin plugin, List<WorldExternalPersistenceCapability.MutationLease> leases) {
            this.plugin = plugin;
            this.leases = List.copyOf(leases);
        }

        private void deferToNextTick() {
            deferred = true;
        }

        @Override
        public void close() {
            if (closed || (deferred && scheduled)) {
                return;
            }
            if (deferred) {
                scheduled = true;
                Bukkit.getScheduler().runTask(plugin, this::releaseNow);
                return;
            }
            releaseNow();
        }

        private void releaseNow() {
            if (closed) {
                return;
            }
            closed = true;
            leases.forEach(WorldExternalPersistenceCapability.MutationLease::close);
        }
    }

    private List<String> mergeWorldNames(Collection<String> names, String additional) {
        List<String> merged = new ArrayList<>(names == null ? List.of() : names);
        if (additional != null) {
            merged.add(additional);
        }
        return merged;
    }

    private <T> T callSync(Supplier<T> supplier) {
        if (Bukkit.isPrimaryThread()) {
            return supplier.get();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable throwable) {
                future.completeExceptionally(throwable);
            }
        });
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (Exception exception) {
            throw new IllegalStateException("SyncExecutionFailed", exception);
        }
    }
}
