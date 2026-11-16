package restudio.resync.worldgen.preview;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.contract.WorldGenGenerationMode;
import restudio.resync.worldgen.WorldGenGeneratedOutputController;
import restudio.resync.worldgen.datapack.WorldGenDatapackBuild;
import restudio.resync.worldgen.datapack.WorldGenBuildRecipe;
import restudio.resync.worldgen.datapack.WorldGenDatapackCompiler;
import restudio.resync.worldgen.datapack.WorldGenDatapackInstaller;
import restudio.resync.worldgen.datapack.WorldGenInstalledDatapackCapability;
import restudio.resync.worldgen.generator.NodeGraphBiomeProvider;
import restudio.resync.worldgen.generator.NodeGraphChunkGenerator;
import restudio.resync.worldgen.pipeline.PipelineCompiler;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.TerrainPipelineHolder;
import restudio.resync.worldgen.runtime.WorldGenRuntimeRegistry;
import restudio.resync.network.paper.PaperPlayerDataMutationAdmission;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;

public class WorldGenPreviewManager {
    private final Plugin plugin;
    private final Object previewOwnership = new Object();
    private final Map<PreviewKey, PreviewWorld> activePreviews = new ConcurrentHashMap<>();
    private final Map<PreviewKey, PreviewRequest> activeRequests = new ConcurrentHashMap<>();
    private final Map<String, OwnedPreview> ownedPreviews = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> previewCleanups = new ConcurrentHashMap<>();
    private final Map<ChunkKey, ChunkTicket> chunkTickets = new HashMap<>();
    private final AtomicLong previewRevision = new AtomicLong();
    private final WorldGenDatapackCompiler datapackCompiler;
    private final WorldGenInstalledDatapackCapability datapackInstaller;
    private final boolean legacyCompatibility;
    private final WorldGenGeneratedOutputController generatedOutput;
    private final PaperPlayerDataMutationAdmission playerDataAdmission = PaperPlayerDataMutationAdmission.shared();

    public WorldGenPreviewManager(Plugin plugin, boolean legacyCompatibility,
                                  WorldGenGeneratedOutputController generatedOutput,
                                  WorldGenInstalledDatapackCapability datapackInstaller) {
        this.plugin = plugin;
        this.legacyCompatibility = legacyCompatibility;
        this.datapackCompiler = new WorldGenDatapackCompiler(plugin, legacyCompatibility);
        this.datapackInstaller = Objects.requireNonNull(datapackInstaller, "datapackInstaller");
        this.generatedOutput = Objects.requireNonNull(generatedOutput, "generatedOutput");
    }

    public void createPreview(String previewId, String playerUuid, WorldGenGraph graph, World.Environment environment, long seed, Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError) {
        createPreview(previewId, playerUuid, graph, environment, seed, onSuccess, onError, null, null);
    }

    public void createPreview(String previewId, String playerUuid, WorldGenGraph graph, World.Environment environment, long seed,
                              Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError,
                              Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError) {
        createPreview(previewId, playerUuid, graph, environment, seed, onSuccess, onError,
            onPhysicalComplete, onPhysicalError, null);
    }

    public void createPreview(String previewId, String playerUuid, WorldGenGraph graph, World.Environment environment, long seed,
                              Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError,
                              Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError,
                              Consumer<PreviewTermination> onLogicalTermination) {
        try {
            TerrainPipeline pipeline = PipelineCompiler.compile(graph, legacyCompatibility);
            createPreview(previewId, playerUuid, pipeline, environment, seed, onSuccess, onError,
                onPhysicalComplete, onPhysicalError, onLogicalTermination);
        } catch (Throwable failure) {
            notifyError(onError, failure);
            notifyPhysicalFailure(onPhysicalError, failure);
        }
    }

    public void createPreview(String previewId, String playerUuid, WorldGenProject project, World.Environment environment, long seed, Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError) {
        createPreview(previewId, playerUuid, project, environment, seed, onSuccess, onError, null, null);
    }

    public void createPreview(String previewId, String playerUuid, WorldGenProject project, World.Environment environment, long seed,
                              Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError,
                              Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError) {
        createPreview(previewId, playerUuid, project, environment, seed, onSuccess, onError,
            onPhysicalComplete, onPhysicalError, null);
    }

    public void createPreview(String previewId, String playerUuid, WorldGenProject project, World.Environment environment, long seed,
                              Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError,
                              Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError,
                              Consumer<PreviewTermination> onLogicalTermination) {
        try {
            if (project == null || project.getSettings() == null) throw new IllegalArgumentException("WorldGen settings are required");
            project.getSettings().validate();
            WorldGenGenerationMode generationMode = WorldGenGenerationMode.resolve(project.getSettings().getGenerationMode());
            TerrainPipeline pipeline = generationMode == WorldGenGenerationMode.HYBRID ? PipelineCompiler.compileProject(project, legacyCompatibility) : null;
            createPreview(previewId, playerUuid, project, pipeline, environment, seed, onSuccess, onError,
                onPhysicalComplete, onPhysicalError, onLogicalTermination);
        } catch (Throwable failure) {
            notifyError(onError, failure);
            notifyPhysicalFailure(onPhysicalError, failure);
        }
    }

    private void createPreview(String previewId, String playerUuid, TerrainPipeline pipeline, World.Environment environment, long seed, Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError) {
        createPreview(previewId, playerUuid, pipeline, environment, seed, onSuccess, onError, null, null, null);
    }

    private void createPreview(String previewId, String playerUuid, TerrainPipeline pipeline, World.Environment environment, long seed,
                               Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError,
                               Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError,
                               Consumer<PreviewTermination> onLogicalTermination) {
        createPreview(previewId, playerUuid, null, pipeline, environment, seed, onSuccess, onError,
            onPhysicalComplete, onPhysicalError, onLogicalTermination);
    }

    private void createPreview(String previewId, String playerUuid, WorldGenProject project, TerrainPipeline pipeline,
                               World.Environment environment, long seed, Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError,
                               Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError,
                               Consumer<PreviewTermination> onLogicalTermination) {
        PreviewKey previewKey = requirePreviewKey(previewId);
        long revision = previewRevision.incrementAndGet();
        PreviewWorld previous;
        String worldName = physicalWorldName(previewKey, revision);
        PreviewRequest request = new PreviewRequest(previewKey, revision, worldName,
            onPhysicalComplete, onPhysicalError, onLogicalTermination);
        PreviewRequest replacedRequest;
        synchronized (previewOwnership) {
            previous = activePreviews.get(previewKey);
            replacedRequest = activeRequests.put(previewKey, request);
        }
        if (replacedRequest != null) {
            replacedRequest.cancel(PreviewTermination.REPLACED);
        }
        try {
            CompiledDatapack compiled = project == null ? null : compileGenerated(project, request);
            WorldGenDatapackBuild datapackBuild = compiled == null ? null : compiled.build();
            WorldGenGeneratedOutputController.Handoff handoff = compiled == null ? null : compiled.handoff();
            request.throwIfCancellationRequested();
            BukkitTask task = Bukkit.getScheduler().runTask(plugin, () -> {
                if (!request.markStarted()) {
                    return;
                }
                try {
                    request.throwIfCancellationRequested();
                    PreviewWorld previewWorld = createWorldSync(previewKey, playerUuid, pipeline, datapackBuild, worldName, environment, seed, handoff);
                    List<PlayerMove> moves = previewMoves(previewWorld.world(), previous, resolvePreviewPlayer(playerUuid));
                    prepareChunks(moves.stream().map(PlayerMove::target).toList(), () ->
                        !request.isCancellationRequested() && activeRequests.get(previewKey) == request).whenComplete((ready, failure) ->
                        finishPreview(request, previewWorld, moves, ready, failure, onSuccess, onError));
                } catch (Throwable failure) {
                    failPreview(request, null, CompletableFuture.completedFuture(null), failure, onError);
                }
            });
            request.setScheduled(task);
            if (request.isCancellationRequested()) {
                request.cancel(PreviewTermination.CANCELLED);
            }
        } catch (Throwable throwable) {
            if (request.isCancellationRequested() || throwable instanceof CancellationException) {
                request.markCancellation(PreviewTermination.CANCELLED);
                finishCancelled(request, CompletableFuture.completedFuture(null));
            } else {
                notifyError(onError, throwable);
                finishPhysical(request, deletePreviewWorld(worldName), throwable);
            }
        }
    }

    private void finishPreview(PreviewRequest request, PreviewWorld preview, List<PlayerMove> moves, ReadyChunks ready,
                               Throwable failure, Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError) {
        CompletableFuture<Void> replacedCleanup = CompletableFuture.completedFuture(null);
        try (ready) {
            if (failure != null) {
                throw new CompletionException(unwrap(failure));
            }
            requireCurrent(request, preview.world());
            for (PlayerMove move : moves) {
                requireCurrent(request, preview.world());
                teleportPlayer(move, "worldgen-preview-restore");
            }
            PreviewWorld replaced;
            synchronized (previewOwnership) {
                requireCurrent(request, preview.world());
                replaced = activePreviews.put(request.previewId(), preview);
                request.activated.set(true);
            }
            if (replaced != null && !replaced.worldName().equals(preview.worldName())) {
                replacedCleanup = deletePreviewWorld(replaced.worldName());
            }
            requireCurrent(request, preview.world());
            if (onSuccess != null) {
                onSuccess.accept(preview);
            }
        } catch (Throwable throwable) {
            failPreview(request, preview, replacedCleanup, throwable, onError);
            return;
        }
        finishPhysical(request, replacedCleanup, null);
    }

    private void requireCurrent(PreviewRequest request, World world) {
        request.throwIfCancellationRequested();
        if (activeRequests.get(request.previewId()) != request || Bukkit.getWorld(world.getUID()) != world) {
            throw new CancellationException("WorldGen Preview Request Was Replaced");
        }
    }

    private void failPreview(PreviewRequest request, PreviewWorld preview, CompletionStage<Void> replacedCleanup,
                             Throwable failure, Consumer<Throwable> onError) {
        failure = unwrap(failure);
        boolean cancelled = request.isCancellationRequested() || failure instanceof CancellationException;
        CompletableFuture<Void> cleanup = request.retainsActivatedPreview() ? CompletableFuture.completedFuture(null)
            : preview == null ? deletePreviewWorld(request.worldName()) : deleteActivePreview(request.previewId(), preview);
        cleanup = combine(cleanup, replacedCleanup);
        if (cancelled) {
            finishCancelled(request, cleanup);
        } else {
            notifyError(onError, unwrap(failure));
            finishPhysical(request, cleanup, unwrap(failure));
        }
    }

    private CompiledDatapack compileGenerated(WorldGenProject project, PreviewRequest request) {
        WorldGenBuildRecipe recipe = WorldGenBuildRecipe.capture(project);
        WorldGenGeneratedOutputController.Handoff handoff = generatedOutput.acquireHandoff("worldgen-preview-compile");
        request.setHandoff(handoff);
        try {
            request.throwIfCancellationRequested();
            WorldGenGeneratedOutputController.TransactionResult<WorldGenDatapackBuild> transaction = handoff.transact(
                stage -> datapackCompiler.compile(project, stage, recipe));
            request.throwIfCancellationRequested();
            WorldGenDatapackBuild build = transaction.value();
            build.setFolder(transaction.activePath(build.getFolder()));
            return new CompiledDatapack(build, handoff);
        } catch (IOException | RuntimeException | Error exception) {
            handoff.close();
            request.clearHandoff(handoff);
            throw new IllegalStateException("WorldGen Preview Compile Failed: " + exception.getMessage(), exception);
        }
    }

    public void updatePreview(String previewId, WorldGenGraph graph, Consumer<PreviewWorld> onSuccess, Consumer<Throwable> onError) {
        PreviewKey previewKey = requirePreviewKey(previewId);
        PreviewWorld current = activePreviews.get(previewKey);
        if (current == null) throw new IllegalArgumentException("Preview Missing");
        createPreview(previewId, current.creatorPlayerUuid(), graph, current.world().getEnvironment(), current.world().getSeed(), onSuccess, onError);
    }

    public void stopPreview(String previewId, Runnable onComplete, Consumer<Throwable> onError) {
        PreviewKey previewKey = requirePreviewKey(previewId);
        PreviewRequest request;
        synchronized (previewOwnership) {
            request = activeRequests.get(previewKey);
            if (request != null) {
                request.stopRequested.set(true);
            }
        }
        if (request != null) {
            request.deferPhysicalNotification();
            request.stop();
        }
        PreviewWorld current = activePreviews.get(previewKey);
        List<OwnedPreview> owned = ownedPreviews.values().stream()
            .filter(entry -> entry.key().equals(previewKey))
            .toList();
        if (request == null && current == null && owned.isEmpty()) {
            if (onComplete != null) {
                onComplete.run();
            }
            return;
        }
        CompletableFuture<Void> cleanup = request == null ? CompletableFuture.completedFuture(null) : request.physicalCompletion();
        Map<String, OwnedPreview> targets = new LinkedHashMap<>();
        owned.forEach(entry -> targets.putIfAbsent(entry.preview().worldName(), entry));
        if (current != null) {
            targets.putIfAbsent(current.worldName(), new OwnedPreview(previewKey, current));
        }
        for (OwnedPreview entry : targets.values()) {
            if (request == null || request.physicalComplete.get() || !request.worldName().equals(entry.preview().worldName())) {
                cleanup = combine(cleanup, deleteActivePreview(entry.key(), entry.preview()));
            }
        }
        cleanup.whenComplete((unused, failure) -> {
            if (failure != null) {
                if (request != null) {
                    request.notifyPhysicalFailure(failure);
                    request.notifyLogicalTermination();
                }
                if (onError != null) {
                    onError.accept(failure);
                }
                return;
            }
            try {
                if (request != null) {
                    request.notifyPhysicalComplete();
                    request.notifyLogicalTermination();
                }
                if (onComplete != null) {
                    onComplete.run();
                }
            } catch (Throwable throwable) {
                if (onError != null) {
                    onError.accept(throwable);
                }
            }
        });
    }

    public CompletableFuture<Void> cleanupOrphanedPreviews() {
        CompletableFuture<Void> cleanup = new CompletableFuture<>();
        Runnable unload = () -> {
            try {
                List<CompletableFuture<Void>> loadedWorlds = new ArrayList<>();
                for (World world : new ArrayList<>(Bukkit.getWorlds())) {
                    if (isPreviewWorldName(world.getName())) {
                        loadedWorlds.add(deletePreviewWorld(world.getName()));
                    }
                }
                loadedWorlds.stream().reduce(CompletableFuture.completedFuture(null), this::combine)
                    .whenComplete((unused, unloadFailure) -> {
                        try {
                            if (unloadFailure != null) {
                                cleanup.completeExceptionally(unwrap(unloadFailure));
                                return;
                            }
                            Path root = resolveWorldRoot();
                            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                                try (Stream<Path> stream = Files.list(root)) {
                                    List<Path> orphaned = stream
                                        .filter(Files::isDirectory)
                                        .filter(path -> isPreviewWorldName(path.getFileName().toString()))
                                        .map(path -> path.toAbsolutePath().normalize())
                                        .toList();
                                    for (Path folder : orphaned) {
                                        deleteWorldFolder(root, folder);
                                        WorldGenRuntimeRegistry.unregister(folder.getFileName().toString());
                                    }
                                    cleanup.complete(null);
                                } catch (Throwable failure) {
                                    cleanup.completeExceptionally(failure);
                                }
                            });
                        } catch (Throwable failure) {
                            cleanup.completeExceptionally(failure);
                        }
                    });
            } catch (Throwable failure) {
                cleanup.completeExceptionally(failure);
            }
        };
        if (Bukkit.isPrimaryThread()) {
            unload.run();
        } else {
            try {
                Bukkit.getScheduler().runTask(plugin, unload);
            } catch (Throwable failure) {
                cleanup.completeExceptionally(failure);
            }
        }
        return cleanup;
    }

    public void stopAllPreviews() {
        stopAllPreviewsAsync();
    }

    public CompletableFuture<Void> stopAllPreviewsAsync() {
        List<PreviewRequest> requests;
        synchronized (previewOwnership) {
            requests = new ArrayList<>(activeRequests.values());
            activeRequests.clear();
        }
        Map<String, OwnedPreview> previewsByWorld = new LinkedHashMap<>();
        ownedPreviews.forEach((worldName, entry) -> previewsByWorld.put(worldName, entry));
        activePreviews.forEach((key, preview) -> previewsByWorld.putIfAbsent(preview.worldName(), new OwnedPreview(key, preview)));
        List<OwnedPreview> previews = new ArrayList<>(previewsByWorld.values());
        requests.forEach(PreviewRequest::deferPhysicalNotification);
        requests.forEach(PreviewRequest::stop);
        List<String> requestWorlds = requests.stream().filter(request -> !request.physicalComplete.get()).map(PreviewRequest::worldName).toList();
        CompletableFuture<Void> cleanup = requests.stream().map(PreviewRequest::physicalCompletion)
            .reduce(CompletableFuture.completedFuture(null), this::combine);
        for (OwnedPreview entry : previews) {
            if (!requestWorlds.contains(entry.preview().worldName())) {
                cleanup = combine(cleanup, deleteActivePreview(entry.key(), entry.preview()));
            }
        }
        CompletableFuture<Void> result = cleanup;
        result.whenComplete((unused, failure) -> {
            requests.forEach(request -> {
                if (failure == null) {
                    request.notifyPhysicalComplete();
                    request.notifyLogicalTermination();
                } else {
                    request.notifyPhysicalFailure(failure);
                    request.notifyLogicalTermination();
                }
            });
        });
        return result;
    }

    private PreviewWorld createWorldSync(PreviewKey previewKey, String playerUuid, TerrainPipeline pipeline, WorldGenDatapackBuild datapackBuild,
                                         String worldName, World.Environment environment, long seed,
                                         WorldGenGeneratedOutputController.Handoff handoff) {
        boolean vanilla = datapackBuild != null
            && WorldGenGenerationMode.resolve(datapackBuild.getGenerationMode()) == WorldGenGenerationMode.VANILLA;
        TerrainPipelineHolder pipelineHolder = pipeline == null ? null : new TerrainPipelineHolder(pipeline);
        WorldCreator creator;
        Path installedFolder = null;
        if (vanilla) {
            installedFolder = resolveWorldRoot().resolve(worldName).normalize();
            PreviewWorld pending = new PreviewWorld(worldName, playerUuid, pipelineHolder, null, datapackBuild);
            ownedPreviews.put(worldName, new OwnedPreview(previewKey, pending, installedFolder, installedFolder));
            WorldGenDatapackInstaller.InstallResult install = handoff == null
                ? datapackInstaller.installPreview(datapackBuild, worldName)
                : datapackInstaller.installPreviewWithHandoff(datapackBuild, worldName, handoff.mutationLease());
            if (!install.installed()) {
                throw new IllegalStateException(install.message());
            }
            NamespacedKey dimensionKey = NamespacedKey.fromString(datapackBuild.getDimensionKey());
            if (dimensionKey == null) {
                throw new IllegalStateException("Vanilla Preview Dimension Missing");
            }
            creator = WorldCreator.ofNameAndKey(worldName, dimensionKey);
        } else {
            creator = new WorldCreator(worldName);
            creator.generator(new NodeGraphChunkGenerator(pipelineHolder) {
                @Override
                public Location getFixedSpawnLocation(World world, Random random) {
                    int surface = getBaseHeight(world, random, 0, 0, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                    int y = Math.clamp(surface + 1, world.getMinHeight() + 1, world.getMaxHeight() - 2);
                    return new Location(world, 0.5, y, 0.5);
                }
            });
            creator.biomeProvider(new NodeGraphBiomeProvider(pipelineHolder));
            creator.environment(environment);
        }
        creator.seed(seed);
        creator.type(WorldType.NORMAL);
        creator.generateStructures(vanilla || (pipeline != null && pipeline.hasAnyVanillaStructuresEnabled()));
        World world = creator.createWorld();
        if (world == null) throw new IllegalStateException("Preview World Failed");
        Player player = resolvePreviewPlayer(playerUuid);
        PreviewWorld preview = new PreviewWorld(worldName, player != null ? player.getUniqueId().toString() : playerUuid,
            pipelineHolder, world, datapackBuild);
        ownedPreviews.put(worldName, new OwnedPreview(previewKey, preview,
            world.getWorldFolder().toPath().toAbsolutePath().normalize(), installedFolder));
        configurePreviewWorld(world);
        if (pipelineHolder != null) {
            WorldGenRuntimeRegistry.register(world, pipelineHolder);
        }
        playerDataAdmission.refreshFromBukkit();
        return preview;
    }

    private void configurePreviewWorld(World world) {
        world.setAutoSave(false);
        world.setKeepSpawnInMemory(false);
        world.setViewDistance(4);
        world.setSimulationDistance(4);
    }

    public String requirePreviewId(String previewId) {
        return requirePreviewKey(previewId).value();
    }

    private PreviewKey requirePreviewKey(String previewId) {
        if (previewId == null || previewId.isBlank()) {
            return new PreviewKey("worldgen");
        }
        String value = previewId;
        if (!value.equals(value.trim()) || value.length() > 96
            || !value.chars().allMatch(character -> character >= 'a' && character <= 'z'
                || character >= 'A' && character <= 'Z'
                || character >= '0' && character <= '9'
                || character == '_' || character == '-')) {
            throw new IllegalArgumentException("WorldGen Preview Identity Is Unsafe");
        }
        return new PreviewKey(value);
    }

    private String physicalWorldName(PreviewKey previewKey, long revision) {
        String encoded = HexFormat.of().formatHex(previewKey.value().getBytes(StandardCharsets.UTF_8));
        return "resync_preview_" + encoded + "_" + revision + "_" + UUID.randomUUID();
    }

    private boolean isPreviewWorldName(String worldName) {
        return worldName != null && worldName.startsWith("resync_preview_");
    }

    private List<PlayerMove> previewMoves(World world, PreviewWorld previous, Player fallbackPlayer) {
        List<PlayerMove> moves = new ArrayList<>();
        Set<UUID> players = new LinkedHashSet<>();
        if (previous != null && previous.world() != null && Bukkit.getWorld(previous.world().getUID()) == previous.world()) {
            for (Player player : previous.world().getPlayers()) {
                Location location = player.getLocation();
                moves.add(new PlayerMove(player.getUniqueId(), previous.world().getUID(),
                    new Location(world, location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch())));
                players.add(player.getUniqueId());
            }
        }
        if (fallbackPlayer != null && players.add(fallbackPlayer.getUniqueId())) {
            Location spawn = world.getSpawnLocation();
            spawn.setX(spawn.getBlockX() + 0.5);
            spawn.setZ(spawn.getBlockZ() + 0.5);
            moves.add(new PlayerMove(fallbackPlayer.getUniqueId(), fallbackPlayer.getWorld().getUID(), spawn));
        }
        return moves;
    }

    private Player resolvePreviewPlayer(String playerUuid) {
        try {
            if (playerUuid != null && !playerUuid.isBlank()) {
                Player player = Bukkit.getPlayer(UUID.fromString(playerUuid));
                if (player != null) {
                    return player;
                }
            }
        } catch (Exception ignored) {
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            return player;
        }
        return null;
    }

    private CompletableFuture<Void> unloadWorld(String worldName, OwnedPreview owned) {
        World world = owned == null || owned.preview().world() == null
            ? Bukkit.getWorld(worldName) : Bukkit.getWorld(owned.preview().world().getUID());
        if (world == null) {
            return CompletableFuture.completedFuture(null);
        }
        List<PlayerMove> moves = new ArrayList<>();
        World fallbackWorld = findFallbackWorld(world);
        if (!world.getPlayers().isEmpty() && fallbackWorld == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("WorldGen Preview Fallback World Is Unavailable"));
        }
        if (fallbackWorld != null) {
            Location fallback = fallbackWorld.getSpawnLocation();
            fallback.setX(fallback.getBlockX() + 0.5);
            fallback.setZ(fallback.getBlockZ() + 0.5);
            for (Player player : world.getPlayers()) {
                moves.add(new PlayerMove(player.getUniqueId(), world.getUID(), fallback.clone()));
            }
        }
        return prepareChunks(moves.stream().map(PlayerMove::target).toList(), () -> Bukkit.getWorld(world.getUID()) == world).thenAccept(ready -> {
            try (ready) {
                if (Bukkit.getWorld(world.getUID()) != world) {
                    throw new IllegalStateException("WorldGen Preview World Changed Before Unload: " + worldName);
                }
                playerDataAdmission.refreshFromBukkit();
                for (PlayerMove move : moves) {
                    teleportPlayer(move, "worldgen-preview-unload");
                }
                if (!world.getPlayers().isEmpty() || !Bukkit.unloadWorld(world, true)) {
                    throw new IllegalStateException("WorldGen Preview World Could Not Be Unloaded: " + worldName);
                }
                if (Bukkit.getWorld(world.getUID()) != null) {
                    throw new IllegalStateException("WorldGen Preview World Remains Loaded: " + worldName);
                }
                playerDataAdmission.refreshFromBukkit();
            }
        });
    }

    private World findFallbackWorld(World excludedWorld) {
        for (World world : Bukkit.getWorlds()) {
            if (!world.getUID().equals(excludedWorld.getUID()) && !isPreviewWorldName(world.getName())) {
                return world;
            }
        }
        return null;
    }

    private void teleportPlayer(PlayerMove move, String operation) {
        Player player = Bukkit.getPlayer(move.playerId());
        if (player == null || !player.isOnline() || !player.getWorld().getUID().equals(move.sourceWorld())) {
            return;
        }
        World target = move.target().getWorld();
        if (target == null || Bukkit.getWorld(target.getUID()) != target) {
            throw new IllegalStateException("WorldGen Preview Destination World Is Unavailable");
        }
        if (!playerDataAdmission.mutatePlayer(operation, player, () -> player.teleport(move.target()))) {
            throw new IllegalStateException("WorldGen Preview Player Could Not Be Teleported");
        }
    }

    private CompletableFuture<ReadyChunks> prepareChunks(List<Location> locations, BooleanSupplier current) {
        ReadyChunks ready = new ReadyChunks();
        Set<ChunkKey> keys = new LinkedHashSet<>();
        for (Location location : locations) {
            World world = Objects.requireNonNull(location.getWorld(), "world");
            ready.worlds.put(world.getUID(), world);
            int centerX = location.getBlockX() >> 4;
            int centerZ = location.getBlockZ() >> 4;
            for (int x = centerX - 1; x <= centerX + 1; x++) {
                for (int z = centerZ - 1; z <= centerZ + 1; z++) {
                    keys.add(new ChunkKey(world.getUID(), x, z));
                }
            }
        }
        CompletableFuture<Void> loads = CompletableFuture.completedFuture(null);
        for (ChunkKey key : keys) {
            loads = loads.thenCompose(unused -> {
                if (!current.getAsBoolean()) {
                    return CompletableFuture.failedFuture(new CancellationException("WorldGen Preview Chunk Preparation Was Cancelled"));
                }
                World world = ready.worlds.get(key.world());
                if (Bukkit.getWorld(key.world()) != world) {
                    return CompletableFuture.failedFuture(new IllegalStateException("WorldGen Preview Destination World Is Unavailable"));
                }
                return world.getChunkAtAsync(key.x(), key.z(), true, false).thenAccept(chunk -> ready.retain(key, chunk));
            });
        }
        return loads.handle((unused, failure) -> {
            if (failure != null) {
                try {
                    ready.close();
                } catch (Throwable closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw new CompletionException(unwrap(failure));
            }
            return ready;
        });
    }

    private CompletableFuture<Void> deleteActivePreview(PreviewKey previewKey, PreviewWorld expected) {
        CompletableFuture<Void> cleanup = deletePreviewWorld(expected.worldName());
        cleanup.whenComplete((unused, failure) -> {
            if (failure == null) {
                activePreviews.remove(previewKey, expected);
            }
        });
        return cleanup;
    }

    private CompletableFuture<Void> deletePreviewWorld(String worldName) {
        CompletableFuture<Void> existing = previewCleanups.get(worldName);
        if (existing != null) {
            return existing;
        }
        CompletableFuture<Void> cleanup = new CompletableFuture<>();
        existing = previewCleanups.putIfAbsent(worldName, cleanup);
        if (existing != null) {
            return existing;
        }
        cleanup.whenComplete((unused, failure) -> previewCleanups.remove(worldName, cleanup));
        Runnable unload = () -> {
            try {
                OwnedPreview owned = ownedPreviews.get(worldName);
                if (owned == null) {
                    World world = Bukkit.getWorld(worldName);
                    if (world != null) {
                        PreviewWorld preview = new PreviewWorld(worldName, null, null, world, null);
                        OwnedPreview discovered = new OwnedPreview(new PreviewKey(worldName), preview);
                        OwnedPreview existingOwner = ownedPreviews.putIfAbsent(worldName, discovered);
                        owned = existingOwner == null ? discovered : existingOwner;
                    }
                }
                OwnedPreview target = owned;
                unloadWorld(worldName, target).whenComplete((unused, unloadFailure) -> {
                    if (unloadFailure != null) {
                        cleanup.completeExceptionally(unwrap(unloadFailure));
                        return;
                    }
                    if (target == null) {
                        cleanup.complete(null);
                        return;
                    }
                    try {
                        Path root = resolveWorldRoot();
                        Path folder = target.folder();
                        Path installedFolder = target.installedFolder();
                        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                            try {
                                deleteWorldFolder(root, folder);
                                if (installedFolder != null && !installedFolder.equals(folder)) {
                                    deleteWorldFolder(root, installedFolder);
                                }
                                WorldGenRuntimeRegistry.unregister(worldName);
                                ownedPreviews.remove(worldName, target);
                                cleanup.complete(null);
                            } catch (Throwable failure) {
                                cleanup.completeExceptionally(failure);
                            }
                        });
                    } catch (Throwable failure) {
                        cleanup.completeExceptionally(failure);
                    }
                });
            } catch (Throwable failure) {
                cleanup.completeExceptionally(failure);
            }
        };
        if (Bukkit.isPrimaryThread()) {
            unload.run();
        } else {
            try {
                Bukkit.getScheduler().runTask(plugin, unload);
            } catch (Throwable failure) {
                cleanup.completeExceptionally(failure);
            }
        }
        return cleanup;
    }

    private void finishCancelled(PreviewRequest request, CompletionStage<Void> cleanup) {
        request.markCancellation(PreviewTermination.CANCELLED);
        finishPhysical(request, cleanup, null);
    }

    private void finishPhysical(PreviewRequest request, CompletionStage<Void> cleanup, Throwable failure) {
        CompletionStage<Void> physicalCleanup = cleanup == null ? CompletableFuture.completedFuture(null) : cleanup;
        physicalCleanup.whenComplete((unused, cleanupFailure) ->
            completePhysical(request, cleanupFailure == null ? failure : appendFailure(failure, unwrap(cleanupFailure)), false));
    }

    private void completePhysical(PreviewRequest request, Throwable failure, boolean cancellationCleaned) {
        PreviewWorld cancelledPreview = null;
        synchronized (request) {
            if (request.physicalComplete.get()) {
                return;
            }
            if (!cancellationCleaned && request.isCancellationRequested() && !request.retainsActivatedPreview()) {
                PreviewWorld current = activePreviews.get(request.previewId());
                if (current != null && request.worldName().equals(current.worldName())) {
                    cancelledPreview = current;
                }
            }
            if (cancelledPreview == null) {
                request.physicalComplete.set(true);
            }
        }
        if (cancelledPreview != null) {
            deleteActivePreview(request.previewId(), cancelledPreview).whenComplete((unused, cleanupFailure) ->
                completePhysical(request, cleanupFailure == null ? failure : appendFailure(failure, unwrap(cleanupFailure)), true));
            return;
        }
        Throwable terminalFailure = failure;
        Throwable handoffFailure = request.closeHandoff();
        if (handoffFailure != null) {
            terminalFailure = appendFailure(terminalFailure, handoffFailure);
        }
        activeRequests.remove(request.previewId(), request);
        request.complete(terminalFailure);
        if (terminalFailure != null && !request.physicalNotificationDeferred()) {
            request.notifyPhysicalFailure(terminalFailure);
        } else if (terminalFailure == null && !request.physicalNotificationDeferred()) {
            request.notifyPhysicalComplete();
        }
        if (!request.physicalNotificationDeferred()) {
            request.notifyLogicalTermination();
        }
    }

    private Throwable appendFailure(Throwable current, Throwable next) {
        if (current == null) {
            return next;
        }
        if (current != next) {
            current.addSuppressed(next);
        }
        return current;
    }

    private Throwable unwrap(Throwable failure) {
        if (failure instanceof CompletionException completion && completion.getCause() != null) {
            return completion.getCause();
        }
        return failure;
    }

    private void notifyError(Consumer<Throwable> onError, Throwable failure) {
        if (onError == null) {
            return;
        }
        try {
            onError.accept(failure);
        } catch (Throwable ignored) {
        }
    }

    private void notifyPhysicalFailure(Consumer<Throwable> onPhysicalError, Throwable failure) {
        if (onPhysicalError == null) {
            return;
        }
        try {
            onPhysicalError.accept(failure);
        } catch (Throwable ignored) {
        }
    }

    private CompletableFuture<Void> combine(CompletionStage<Void> first, CompletionStage<Void> second) {
        BiFunction<Void, Void, Void> completion = (unused, ignored) -> null;
        return first.toCompletableFuture().thenCombine(second.toCompletableFuture(), completion).toCompletableFuture();
    }

    private Path resolveWorldRoot() {
        return Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
    }

    private void deleteWorldFolder(Path root, Path folder) throws IOException {
        if (!folder.startsWith(root) || folder.equals(root)) {
            throw new IllegalArgumentException("WorldGen Preview Folder Escapes World Root");
        }
        if (Files.notExists(folder)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(folder)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
        if (Files.exists(folder)) {
            throw new IOException("WorldGen Preview Folder Could Not Be Removed: " + folder);
        }
    }

    private record PlayerMove(UUID playerId, UUID sourceWorld, Location target) {
    }

    private record ChunkKey(UUID world, int x, int z) {
    }

    private static final class ChunkTicket {
        private final World world;
        private final boolean owned;
        private int uses = 1;

        private ChunkTicket(World world, boolean owned) {
            this.world = world;
            this.owned = owned;
        }
    }

    private final class ReadyChunks implements AutoCloseable {
        private final Map<UUID, World> worlds = new HashMap<>();
        private final Set<ChunkKey> retained = new LinkedHashSet<>();

        private void retain(ChunkKey key, Chunk chunk) {
            World world = worlds.get(key.world());
            if (!Bukkit.isPrimaryThread() || chunk == null || chunk.getWorld() != world
                || Bukkit.getWorld(key.world()) != world || !world.isChunkLoaded(key.x(), key.z())) {
                throw new IllegalStateException("WorldGen Preview Chunk Is Unavailable");
            }
            ChunkTicket ticket = chunkTickets.get(key);
            if (ticket != null && ticket.world != world) {
                throw new IllegalStateException("WorldGen Preview Chunk World Changed");
            }
            if (ticket == null) {
                ticket = new ChunkTicket(world, world.addPluginChunkTicket(key.x(), key.z(), plugin));
                chunkTickets.put(key, ticket);
            } else {
                ticket.uses++;
            }
            retained.add(key);
        }

        @Override
        public void close() {
            Throwable failure = null;
            for (ChunkKey key : retained) {
                ChunkTicket ticket = chunkTickets.get(key);
                if (ticket != null && --ticket.uses == 0) {
                    chunkTickets.remove(key);
                    if (ticket.owned && Bukkit.getWorld(key.world()) == ticket.world) {
                        try {
                            ticket.world.removePluginChunkTicket(key.x(), key.z(), plugin);
                        } catch (Throwable throwable) {
                            failure = appendFailure(failure, throwable);
                        }
                    }
                }
            }
            retained.clear();
            if (failure != null) {
                throw new CompletionException(failure);
            }
        }
    }

    private record PreviewKey(String value) {
        private PreviewKey {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("WorldGen Preview Identity Is Required");
            }
        }
    }

    private record OwnedPreview(PreviewKey key, PreviewWorld preview, Path folder, Path installedFolder) {
        private OwnedPreview(PreviewKey key, PreviewWorld preview) {
            this(key, preview, preview.world().getWorldFolder().toPath().toAbsolutePath().normalize(), null);
        }
    }

    public record PreviewWorld(String worldName, String creatorPlayerUuid, TerrainPipelineHolder pipelineHolder, World world, WorldGenDatapackBuild datapackBuild) {
    }

    private record CompiledDatapack(WorldGenDatapackBuild build, WorldGenGeneratedOutputController.Handoff handoff) {
    }

    private final class PreviewRequest {
        private final PreviewKey previewId;
        private final long revision;
        private final String worldName;
        private final Runnable onPhysicalComplete;
        private final Consumer<Throwable> onPhysicalError;
        private final Consumer<PreviewTermination> onLogicalTermination;
        private final AtomicReference<BukkitTask> scheduled = new AtomicReference<>();
        private final AtomicReference<WorldGenGeneratedOutputController.Handoff> handoff = new AtomicReference<>();
        private final AtomicBoolean taskStarted = new AtomicBoolean();
        private final AtomicBoolean activated = new AtomicBoolean();
        private final AtomicBoolean stopRequested = new AtomicBoolean();
        private final AtomicBoolean cancellationRequested = new AtomicBoolean();
        private final AtomicReference<PreviewTermination> cancellationReason = new AtomicReference<>();
        private final AtomicBoolean physicalNotificationDeferred = new AtomicBoolean();
        private final AtomicBoolean physicalNotificationSent = new AtomicBoolean();
        private final AtomicBoolean logicalTerminationSent = new AtomicBoolean();
        private final AtomicBoolean physicalComplete = new AtomicBoolean();
        private final CompletableFuture<Void> physicalCompletion = new CompletableFuture<>();

        private PreviewRequest(PreviewKey previewId, long revision, String worldName,
                               Runnable onPhysicalComplete, Consumer<Throwable> onPhysicalError,
                               Consumer<PreviewTermination> onLogicalTermination) {
            this.previewId = previewId;
            this.revision = revision;
            this.worldName = worldName;
            this.onPhysicalComplete = onPhysicalComplete;
            this.onPhysicalError = onPhysicalError;
            this.onLogicalTermination = onLogicalTermination;
        }

        private PreviewKey previewId() {
            return previewId;
        }

        private String worldName() {
            return worldName;
        }

        private boolean isCancellationRequested() {
            return cancellationRequested.get();
        }

        private void throwIfCancellationRequested() {
            WorldGenGeneratedOutputController.Handoff current = handoff.get();
            if (cancellationRequested.get() || stopRequested.get() || current != null && current.isCancellationRequested()) {
                throw new CancellationException("WorldGen Preview Creation Was Cancelled");
            }
        }

        private boolean markStarted() {
            return taskStarted.compareAndSet(false, true);
        }

        private void setScheduled(BukkitTask task) {
            scheduled.set(task);
        }

        private void setHandoff(WorldGenGeneratedOutputController.Handoff value) {
            handoff.set(value);
            value.onCancel(this::cancel);
            if (cancellationRequested.get()) {
                value.cancel();
            }
        }

        private void clearHandoff(WorldGenGeneratedOutputController.Handoff value) {
            handoff.compareAndSet(value, null);
        }

        private boolean retainsActivatedPreview() {
            return activated.get() && !stopRequested.get();
        }

        private void stop() {
            synchronized (this) {
                stopRequested.set(true);
            }
            cancel(PreviewTermination.CANCELLED);
        }

        private void cancel() {
            cancel(PreviewTermination.CANCELLED);
        }

        private void cancel(PreviewTermination reason) {
            synchronized (this) {
                cancellationRequested.set(true);
                markCancellation(reason);
            }
            WorldGenGeneratedOutputController.Handoff current = handoff.get();
            if (current != null && !current.isCancellationRequested()) {
                try {
                    current.cancel();
                } catch (RuntimeException ignored) {
                }
            }
            BukkitTask task = scheduled.get();
            if (task == null || taskStarted.get()) {
                return;
            }
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
            }
            if (taskStarted.compareAndSet(false, true)) {
                finishCancelled(this, CompletableFuture.completedFuture(null));
            }
        }

        private void markCancellation(PreviewTermination reason) {
            if (reason != null) {
                cancellationReason.compareAndSet(null, reason);
            }
        }

        private void deferPhysicalNotification() {
            physicalNotificationDeferred.set(true);
        }

        private boolean physicalNotificationDeferred() {
            return physicalNotificationDeferred.get();
        }

        private CompletableFuture<Void> physicalCompletion() {
            return physicalCompletion;
        }

        private void complete(Throwable failure) {
            if (failure == null) {
                physicalCompletion.complete(null);
            } else {
                physicalCompletion.completeExceptionally(failure);
            }
        }

        private Throwable closeHandoff() {
            WorldGenGeneratedOutputController.Handoff current = handoff.getAndSet(null);
            if (current == null) {
                return null;
            }
            try {
                current.close();
                return null;
            } catch (Throwable failure) {
                return failure;
            }
        }

        private void notifyPhysicalComplete() {
            if (!physicalNotificationSent.compareAndSet(false, true)) {
                return;
            }
            if (onPhysicalComplete == null) {
                return;
            }
            try {
                onPhysicalComplete.run();
            } catch (RuntimeException ignored) {
            }
        }

        private void notifyPhysicalFailure(Throwable failure) {
            if (!physicalNotificationSent.compareAndSet(false, true)) {
                return;
            }
            if (onPhysicalError == null) {
                return;
            }
            try {
                onPhysicalError.accept(failure);
            } catch (RuntimeException ignored) {
            }
        }

        private void notifyLogicalTermination() {
            PreviewTermination reason = cancellationReason.get();
            if (reason == null || !logicalTerminationSent.compareAndSet(false, true)) {
                return;
            }
            if (onLogicalTermination == null) {
                return;
            }
            try {
                onLogicalTermination.accept(reason);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public enum PreviewTermination {
        CANCELLED,
        REPLACED
    }
}
