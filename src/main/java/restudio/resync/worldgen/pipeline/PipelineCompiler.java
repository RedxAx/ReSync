package restudio.resync.worldgen.pipeline;

import restudio.flow.data.FlowDataType;
import restudio.resync.worldgen.contract.WorldGenGenerationMode;
import restudio.resync.worldgen.contract.WorldGenNodeIdentity;
import restudio.resync.worldgen.contract.WorldGenTargetVersion;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenBiomeProfile;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.data.WorldGenSerializer;
import restudio.resync.worldgen.data.WorldGenStage;
import restudio.resync.worldgen.evaluator.FractalEvaluator;
import restudio.resync.worldgen.evaluator.NoiseEvaluator;
import restudio.resync.worldgen.datapack.VanillaWorldGenValidator;
import restudio.resync.worldgen.datapack.WorldGenVanillaCatalog;
import restudio.resync.worldgen.registry.WorldGenNodeDefinitions;
import restudio.resync.worldgen.registry.WorldGenNodeRegistry;
import restudio.resync.worldgen.runtime.FeaturePlacement;
import restudio.resync.worldgen.runtime.FeaturePlacement.Feature;
import restudio.resync.worldgen.runtime.FeaturePlacement.Kind;
import restudio.resync.worldgen.runtime.PlacementRules;
import restudio.resync.worldgen.registry.WorldGenNodeDefinition;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.TreeType;
import org.bukkit.block.data.BlockData;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class PipelineCompiler {
    private static final Set<String> PLACEMENT_FIELDS = Set.of("chance", "count", "min_y", "max_y", "biome", "mask", "filter", "density", "exclusion", "min_slope", "max_slope", "substrate");
    public static WorldGenCompileDiagnostics diagnoseProject(WorldGenProject project) {
        return diagnoseProject(project, false);
    }

    public static WorldGenCompileDiagnostics diagnoseProject(WorldGenProject project, boolean legacyCompatibility) {
        long started = System.nanoTime();
        WorldGenCompileDiagnostics diagnostics = new WorldGenCompileDiagnostics();
        try {
            validateProjectNodeIdentities(project, legacyCompatibility);
            if (isVanilla(project)) {
                VanillaWorldGenValidator.validate(project, legacyCompatibility);
            } else {
                compileProject(project, legacyCompatibility);
            }
            diagnostics.setSuccess(true);
            WorldGenGraphDiagnostics.add(project, legacyCompatibility, diagnostics);
            if (!isVanilla(project)) {
                addCapabilityWarnings(project, diagnostics);
            }
        } catch (CompilationException exception) {
            diagnostics.setSuccess(false);
            diagnostics.add(stageFromMessage(exception.getMessage()), "error", exception.getMessage());
        } catch (Exception exception) {
            diagnostics.setSuccess(false);
            diagnostics.add("project", "error", exception.getMessage());
        }
        diagnostics.setElapsedMillis(Math.max(1L, (System.nanoTime() - started) / 1_000_000L));
        return diagnostics;
    }

    private static void addCapabilityWarnings(WorldGenProject project, WorldGenCompileDiagnostics diagnostics) {
        if (project == null) {
            return;
        }
        if (hasNodes(project.getStructureGraph())) {
            diagnostics.add("structure", "warning", "Datapack structure live activation is not supported yet");
        }
    }

    private static boolean hasNodes(WorldGenGraph graph) {
        return graph != null && graph.getNodes() != null && !graph.getNodes().isEmpty();
    }

    private static String stageFromMessage(String message) {
        if (message == null) {
            return "project";
        }
        String lower = message.toLowerCase(Locale.ROOT);
        for (WorldGenStage stage : WorldGenStage.values()) {
            if (lower.startsWith(stage.name().toLowerCase(Locale.ROOT))) {
                return stage.name().toLowerCase(Locale.ROOT);
            }
        }
        return "project";
    }

    public static TerrainPipeline compileProject(WorldGenProject project) {
        return compileProject(project, false);
    }

    public static TerrainPipeline compileProject(WorldGenProject project, boolean legacyCompatibility) {
        if (project == null) throw new CompilationException("Project Missing");
        if (project.getSettings() == null) throw new CompilationException("WorldGen settings are required");
        project.getSettings().validate();
        if (isVanilla(project)) throw new CompilationException("Vanilla Projects Compile Through The Datapack Pipeline");
        validateProjectNodeIdentities(project, legacyCompatibility);
        if (project.getSettings() != null) {
            String targetVersion = project.getSettings().getTargetVersion();
            if (targetVersion != null && !targetVersion.isBlank() && !WorldGenTargetVersion.AUTOMATIC.equalsIgnoreCase(targetVersion.trim())) {
                WorldGenTargetVersion.require(targetVersion);
            }
        }
        WorldGenNodeRegistry registry = WorldGenNodeRegistry.getInstance();
        if (!registry.hasDefinitions()) {
            WorldGenNodeDefinitions.registerDefaults(registry);
        }
        project.rebuildIndices();
        WorldGenVanillaCatalog catalog = WorldGenVanillaCatalog.forProject(project);
        var settings = project.getSettings();
        catalog.requireBlock(settings.getDefaultBlock());
        catalog.requireBlock(settings.getDefaultFluid());
        Material defaultBlock = runtimeBlock(settings.getDefaultBlock(), Material.STONE);
        Material defaultFluid = runtimeBlock(settings.getDefaultFluid(), Material.WATER);
        PipelineValidator.validateFields(project, legacyCompatibility, catalog);
        PipelineValidator.validateTerrainStage(project.getTerrainGraph(), legacyCompatibility, catalog);
        PipelineValidator.validateStage(project.getBiomeGraph(), WorldGenStage.BIOME, Set.of("output_biome"), true, legacyCompatibility, catalog);
        PipelineValidator.validateStage(project.getSurfaceGraph(), WorldGenStage.SURFACE, Set.of("output_block"), true, legacyCompatibility, catalog);
        PipelineValidator.validateStage(project.getCaveGraph(), WorldGenStage.CAVE, Set.of(), true, legacyCompatibility, catalog);
        PipelineValidator.validateStage(project.getFeatureGraph(), WorldGenStage.FEATURE, Set.of(), true, legacyCompatibility, catalog);
        PipelineValidator.validateStage(project.getStructureGraph(), WorldGenStage.STRUCTURE, Set.of(), true, legacyCompatibility, catalog);
        PipelineValidator.validateStage(project.getSpawnGraph(), WorldGenStage.SPAWN, Set.of(), true, legacyCompatibility, catalog);
        CompiledGraphs compiled = new CompiledGraphs(profileChoices(project));
        for (var entry : project.getFields().entrySet()) compileInto(compiled, "field:" + entry.getKey(), entry.getValue(), legacyCompatibility);
        compileInto(compiled, "terrain", project.getTerrainGraph(), legacyCompatibility);
        compileInto(compiled, "biome", project.getBiomeGraph(), legacyCompatibility);
        compileInto(compiled, "surface", project.getSurfaceGraph(), legacyCompatibility);
        compileInto(compiled, "cave", project.getCaveGraph(), legacyCompatibility);
        compileInto(compiled, "feature", project.getFeatureGraph(), legacyCompatibility);
        compileInto(compiled, "structure", project.getStructureGraph(), legacyCompatibility);
        compileInto(compiled, "spawn", project.getSpawnGraph(), legacyCompatibility);
        if (compiled.heightOutput == null && compiled.densityOutput == null) throw new CompilationException("Terrain Output Missing");
        BiomePolicyCompiler.Result biomePolicy = BiomePolicyCompiler.compile(project, legacyCompatibility, node -> spawnPlacementRules(node, compiled));
        TerrainPipeline pipeline = new TerrainPipeline(compiled.nodes, compiled.upstreams, compiled.outputNodes, compiled.heightOutput, compiled.densityOutput,
            compiled.continentalnessOutput, compiled.erosionOutput, compiled.weirdnessOutput, compiled.depthOutput,
            compiled.temperatureOutput, compiled.humidityOutput, compiled.biomeOutput, compiled.blockOutput, compiled.caveOutput, compiled.featureOutput, compiled.structureOutput, compiled.spawnOutput,
            biomePolicy.policy(), settings.getSeaLevel(), defaultBlock, defaultFluid,
            biomePolicy.spawnRules(), new StructureTerrainPolicy(settings.isVanillaStructureTerrainSafety(),
                settings.getVanillaStructureSampleRadius(), settings.getVanillaStructureMaxHeightDelta()), compiled.fieldOutputs);
        pipeline.configureProfileSurfaces(profileSurfaces(project, compiled, legacyCompatibility));
        return pipeline;
    }

    private static boolean isVanilla(WorldGenProject project) {
        return project != null && project.getSettings() != null
            && WorldGenGenerationMode.resolve(project.getSettings().getGenerationMode()) == WorldGenGenerationMode.VANILLA;
    }

    private static Material runtimeBlock(String id, Material offlineDefault) {
        Material material = TerrainPipeline.material(id, null);
        if (material != null && material.isBlock()) return material;
        if (Bukkit.getServer() == null) return offlineDefault;
        throw new CompilationException("Block " + id + " Is Not Available On This Server");
    }

    public static TerrainPipeline compile(WorldGenGraph graph) {
        return compile(graph, false);
    }

    public static WorldGenProject normalizeForRuntime(WorldGenProject project, boolean legacyCompatibility) {
        if (project == null) {
            throw new CompilationException("Project Missing");
        }
        validateProjectNodeIdentities(project, legacyCompatibility);
        WorldGenProject normalized = WorldGenSerializer.deserializeProject(WorldGenSerializer.serializeProject(project));
        for (WorldGenGraph graph : normalized.getFields().values()) normalizeGraphForRuntime(graph, legacyCompatibility);
        normalizeGraphForRuntime(normalized.getTerrainGraph(), legacyCompatibility);
        normalizeGraphForRuntime(normalized.getBiomeGraph(), legacyCompatibility);
        normalizeGraphForRuntime(normalized.getSurfaceGraph(), legacyCompatibility);
        normalizeGraphForRuntime(normalized.getCaveGraph(), legacyCompatibility);
        normalizeGraphForRuntime(normalized.getFeatureGraph(), legacyCompatibility);
        normalizeGraphForRuntime(normalized.getStructureGraph(), legacyCompatibility);
        normalizeGraphForRuntime(normalized.getSpawnGraph(), legacyCompatibility);
        return normalized;
    }

    public static TerrainPipeline compile(WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null) throw new CompilationException("Graph Missing");
        validateGraphNodeIdentities(graph, legacyCompatibility);
        WorldGenNodeRegistry registry = WorldGenNodeRegistry.getInstance();
        if (!registry.hasDefinitions()) {
            WorldGenNodeDefinitions.registerDefaults(registry);
        }
        graph.rebuildIndices();
        PipelineValidator.validateDefinitions(graph, registry, legacyCompatibility, WorldGenVanillaCatalog.forProject(null));
        PipelineValidator.validateTypes(graph, registry, legacyCompatibility);
        PipelineValidator.validateDag(graph);
        Map<String, PipelineNode> nodes = new HashMap<>();
        for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
            if ("named_field".equals(WorldGenNodeIdentity.localId(entry.getValue().getType(), legacyCompatibility))) {
                throw new CompilationException("Named Fields Require A WorldGen Project");
            }
            nodes.put(entry.getKey(), createNode(entry.getValue(), legacyCompatibility, Map.of()));
        }
        Map<String, Map<String, PipelineNode>> upstreams = new HashMap<>();
        for (WorldGenConnection connection : graph.getConnections()) {
            PipelineNode source = nodes.get(connection.getSourceNodeId());
            if (source != null) {
                upstreams.computeIfAbsent(connection.getTargetNodeId(), key -> new HashMap<>()).put(connection.getTargetPin(), new PipelineNode.Projection(source, connection.getSourcePin()));
            }
        }
        List<PipelineNode> outputNodes = new ArrayList<>();
        PipelineNode heightOutput = null;
        PipelineNode biomeOutput = null;
        PipelineNode blockOutput = null;
        Set<String> nodesWithOutgoing = new HashSet<>();
        for (WorldGenConnection connection : graph.getConnections()) {
            nodesWithOutgoing.add(connection.getSourceNodeId());
        }
        for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
            PipelineNode pipelineNode = nodes.get(entry.getKey());
            if (!nodesWithOutgoing.contains(entry.getKey())) {
                outputNodes.add(pipelineNode);
            }
            String type = WorldGenNodeIdentity.localId(entry.getValue().getType(), legacyCompatibility);
            if ("output_height".equals(type)) heightOutput = pipelineNode;
            if ("output_biome".equals(type)) biomeOutput = pipelineNode;
            if ("output_block".equals(type)) blockOutput = pipelineNode;
        }
        if (heightOutput == null) throw new CompilationException("Output Height Missing");
        return new TerrainPipeline(nodes, upstreams, outputNodes, heightOutput, biomeOutput, blockOutput);
    }

    private static void compileInto(CompiledGraphs compiled, String prefix, WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes().isEmpty()) {
            return;
        }
        Map<String, String> ids = new HashMap<>();
        for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
            String id = prefix + ":" + entry.getKey();
            ids.put(entry.getKey(), id);
            PipelineNode node = createNode(entry.getValue(), legacyCompatibility, compiled.profiles);
            compiled.nodes.put(id, node);
            compiled.nodeIds.put(entry.getValue(), id);
            String type = WorldGenNodeIdentity.localId(entry.getValue().getType(), legacyCompatibility);
            if (prefix.startsWith("field:") && "output_field".equals(type)) compiled.fieldOutputs.put(prefix.substring(6), node);
            if ("output_height".equals(type)) compiled.heightOutput = node;
            if ("output_density".equals(type)) compiled.densityOutput = node;
            if ("output_continentalness".equals(type)) compiled.continentalnessOutput = node;
            if ("output_erosion".equals(type)) compiled.erosionOutput = node;
            if ("output_weirdness".equals(type)) compiled.weirdnessOutput = node;
            if ("output_depth".equals(type)) compiled.depthOutput = node;
            if ("output_temperature".equals(type)) compiled.temperatureOutput = node;
            if ("output_humidity".equals(type)) compiled.humidityOutput = node;
            if ("output_biome".equals(type)) compiled.biomeOutput = node;
            if ("output_block".equals(type)) compiled.blockOutput = node;
            if ("carve_if".equals(type)) compiled.caveOutput = node;
            if ("output_features".equals(type)) compiled.featureOutput = node;
            if ("output_structures".equals(type)) compiled.structureOutput = node;
            if ("output_spawns".equals(type)) compiled.spawnOutput = node;
        }
        Set<String> nodesWithOutgoing = new HashSet<>();
        for (WorldGenConnection connection : graph.getConnections()) {
            String sourceId = ids.get(connection.getSourceNodeId());
            String targetId = ids.get(connection.getTargetNodeId());
            PipelineNode source = compiled.nodes.get(sourceId);
            if (source != null && targetId != null) {
                nodesWithOutgoing.add(sourceId);
                compiled.upstreams.computeIfAbsent(targetId, key -> new HashMap<>()).put(connection.getTargetPin(), new PipelineNode.Projection(source, connection.getSourcePin()));
            }
        }
        for (String id : ids.values()) {
            if (!nodesWithOutgoing.contains(id)) {
                PipelineNode outputNode = compiled.nodes.get(id);
                if (outputNode != null) compiled.outputNodes.add(outputNode);
            }
        }
        if ("feature".equals(prefix) && compiled.featureOutput != null) {
            for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
                if ("output_features".equals(WorldGenNodeIdentity.localId(entry.getValue().getType(), legacyCompatibility))) {
                    Object plan = featurePlan(entry.getKey(), graph, compiled, legacyCompatibility, new HashMap<>());
                    PipelineNode resident = (context, ignored) -> plan;
                    compiled.featureOutput = resident;
                    compiled.nodes.put(ids.get(entry.getKey()), resident);
                }
            }
        }
    }

    public static void invalidate(String graphId) {
    }

    private static PipelineNode createNode(WorldGenNode source, boolean legacyCompatibility, Map<String, BiomeChoice> profiles) {
        WorldGenNode node = new WorldGenNode(source.getType(), source.getX(), source.getY(), new HashMap<>(source.getInputValues()));
        String type = WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
        for (String pin : List.of("keep_vanilla_features", "keep_vanilla_structures", "keep_vanilla_spawns", "override_vanilla")) {
            if (node.getInputValues().containsKey(pin)) node.setInputValue(pin, booleanValue(node.getInputValues().get(pin), false));
        }
        if ("select_biome".equals(type) || "ordered_rules_biome".equals(type)) {
            for (String pin : List.of("true_value", "false_value", "value_1", "value_2", "value_3", "value_4", "fallback")) {
                Object literal = node.getInputValues().get(pin);
                if (literal != null) node.setInputValue(pin, resolveBiome(literal, profiles));
            }
        }
        PipelineNode field = FieldNodes.compile(type, node);
        if (field != null) return field;
        PipelineNode surface = SurfaceNodes.compile(type, node);
        if (surface != null) return surface;
        PipelineNode fractal = FractalEvaluator.compile(type, node);
        if (fractal != null) return fractal;
        return switch (type) {
            case "simplex" -> (ctx, upstreams) -> NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), inputFloat(node, upstreams, "frequency", 0.01f));
            case "perlin" -> (ctx, upstreams) -> NoiseEvaluator.evaluatePerlin(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), inputFloat(node, upstreams, "frequency", 0.01f));
            case "value" -> (ctx, upstreams) -> NoiseEvaluator.evaluateValue(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), inputFloat(node, upstreams, "frequency", 0.01f));
            case "cellular" -> (ctx, upstreams) -> NoiseEvaluator.evaluateCellular(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), inputFloat(node, upstreams, "frequency", 0.01f), String.valueOf(input(node, upstreams, "distance_func", "euclidean")));
            case "white" -> (ctx, upstreams) -> NoiseEvaluator.evaluateWhite(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx));
            case "add" -> (ctx, upstreams) -> inputFloat(node, upstreams, "a", 0f) + inputFloat(node, upstreams, "b", 0f);
            case "multiply" -> (ctx, upstreams) -> inputFloat(node, upstreams, "a", 1f) * inputFloat(node, upstreams, "b", 1f);
            case "remap" -> (ctx, upstreams) -> remap(inputFloat(node, upstreams, "in", 0f), inputFloat(node, upstreams, "from_min", -1f), inputFloat(node, upstreams, "from_max", 1f), inputFloat(node, upstreams, "to_min", 0f), inputFloat(node, upstreams, "to_max", 128f));
            case "clamp" -> (ctx, upstreams) -> clamp(inputFloat(node, upstreams, "in", 0f), inputFloat(node, upstreams, "min", 0f), inputFloat(node, upstreams, "max", 1f));
            case "abs" -> (ctx, upstreams) -> Math.abs(inputFloat(node, upstreams, "in", 0f));
            case "min" -> (ctx, upstreams) -> Math.min(inputFloat(node, upstreams, "a", 0f), inputFloat(node, upstreams, "b", 0f));
            case "max" -> (ctx, upstreams) -> Math.max(inputFloat(node, upstreams, "a", 0f), inputFloat(node, upstreams, "b", 0f));
            case "terrace" -> (ctx, upstreams) -> terrace(inputFloat(node, upstreams, "in", 0f), inputFloat(node, upstreams, "step_count", 8f));
            case "continental_shelf" -> (ctx, upstreams) -> remap(NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.0016f / Math.max(0.05f, inputFloat(node, upstreams, "scale", 1f))), -1f, 1f, 28f, 112f) - inputFloat(node, upstreams, "ocean", 0.42f) * 24f;
            case "mountain_range" -> (ctx, upstreams) -> clamp((Math.abs(NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.0048f / Math.max(0.05f, inputFloat(node, upstreams, "scale", 1f)))) - 0.22f) * 180f * inputFloat(node, upstreams, "amount", 1f), 0f, 148f);
            case "river_network" -> (ctx, upstreams) -> clamp(remap(NoiseEvaluator.evaluateCellular(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.0025f * Math.max(0.05f, inputFloat(node, upstreams, "density", 1f)), "euclidean"), 0f, 0.09f, -inputFloat(node, upstreams, "depth", 24f), 0f), -inputFloat(node, upstreams, "depth", 24f), 0f);
            case "eroded_peaks" -> (ctx, upstreams) -> terrace(clamp((Math.abs(NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.0065f)) - 0.15f) * 150f * inputFloat(node, upstreams, "amount", 1f), 0f, 128f), inputFloat(node, upstreams, "terraces", 12f));
            case "badlands_plateau" -> (ctx, upstreams) -> terrace(clamp(inputFloat(node, upstreams, "height", 86f) + NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.009f) * inputFloat(node, upstreams, "erosion", 0.55f) * 30f, 42f, 156f), 9f);
            case "volcanic_field" -> (ctx, upstreams) -> clamp(inputFloat(node, upstreams, "height", 72f) + NoiseEvaluator.evaluateCellular(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.007f, "euclidean") * inputFloat(node, upstreams, "roughness", 0.7f) * 80f, 30f, 190f);
            case "density_from_height" -> (ctx, upstreams) -> (number(TerrainPipeline.heightInput(upstreams, "height", ctx, node.getInputValues().getOrDefault("height", 64f)), 64f) - ctx.y()) / Math.max(1f, inputFloat(node, upstreams, "falloff", 12f));
            case "terrain_density" -> (ctx, upstreams) -> {
                float continentalness = inputFloat(node, upstreams, "continentalness", 0f);
                float erosion = inputFloat(node, upstreams, "erosion", 0f);
                float weirdness = inputFloat(node, upstreams, "weirdness", 0f);
                float depth = inputFloat(node, upstreams, "depth", 0f);
                float base = inputFloat(node, upstreams, "base", 64f);
                float ridge = Math.max(0f, weirdness) * 48f;
                float valley = Math.max(0f, -erosion) * 28f;
                float land = continentalness * 54f;
                float targetHeight = base + land + ridge - valley + depth * 24f;
                float caveNoise = NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx) + 977, 0.018f);
                return (targetHeight - ctx.y()) / 18f + caveNoise * 0.18f;
            };
            case "output_height" -> (ctx, upstreams) -> inputFloat(node, upstreams, "height", 64f);
            case "output_density" -> (ctx, upstreams) -> inputFloat(node, upstreams, "density", 0f);
            case "output_continentalness" -> (ctx, upstreams) -> inputFloat(node, upstreams, "continentalness", 0f);
            case "output_erosion" -> (ctx, upstreams) -> inputFloat(node, upstreams, "erosion", 0f);
            case "output_weirdness" -> (ctx, upstreams) -> inputFloat(node, upstreams, "weirdness", 0f);
            case "output_depth" -> (ctx, upstreams) -> inputFloat(node, upstreams, "depth", 0f);
            case "output_temperature" -> (ctx, upstreams) -> inputFloat(node, upstreams, "temperature", 0.5f);
            case "output_humidity" -> (ctx, upstreams) -> inputFloat(node, upstreams, "humidity", 0.5f);
            case "output_biome", "biome_constant" -> biomeInput(node, "biome", "minecraft:plains", profiles);
            case "biome_profile" -> biomeInput(node, "profile", "minecraft:plains", profiles);
            case "biome_select" -> biomeSelect(node, profiles, false);
            case "biome_blend" -> biomeSelect(node, profiles, true);
            case "climate_map" -> (ctx, upstreams) -> biomeChoice(node, climateBiome(inputFloat(node, upstreams, "temperature", 0.5f), inputFloat(node, upstreams, "humidity", 0.5f)), profiles);
            case "biome_climate_router" -> (ctx, upstreams) -> {
                float temperature = inputFloat(node, upstreams, "temperature", Float.NaN);
                float humidity = inputFloat(node, upstreams, "humidity", Float.NaN);
                float continentalness = inputFloat(node, upstreams, "continentalness", Float.NaN);
                float erosion = inputFloat(node, upstreams, "erosion", Float.NaN);
                float weirdness = inputFloat(node, upstreams, "weirdness", Float.NaN);
                if (Float.isNaN(temperature)) {
                    temperature = clamp(remap(NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.0018f * inputFloat(node, upstreams, "temperature_scale", 1f)), -1f, 1f, 0f, 1f), 0f, 1f);
                }
                if (Float.isNaN(humidity)) {
                    humidity = clamp(remap(NoiseEvaluator.evaluatePerlin(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx) + 411, 0.002f * inputFloat(node, upstreams, "humidity_scale", 1f)), -1f, 1f, 0f, 1f), 0f, 1f);
                }
                return biomeChoice(node, climateBiome(temperature, humidity, Float.isNaN(continentalness) ? 0f : continentalness, Float.isNaN(erosion) ? 0f : erosion, Float.isNaN(weirdness) ? 0f : weirdness), profiles);
            };
            case "temperature", "humidity", "continentalness", "erosion", "weirdness" -> (ctx, upstreams) -> inputFloat(node, upstreams, "value", 0f);
            case "cave_noise" -> (ctx, upstreams) -> NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), inputFloat(node, upstreams, "frequency", 0.02f));
            case "worm_cave" -> (ctx, upstreams) -> NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.015f) + inputFloat(node, upstreams, "radius", 3f) * 0.05f;
            case "cheese_cave" -> (ctx, upstreams) -> NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.04f) - inputFloat(node, upstreams, "threshold", 0.6f);
            case "ravine" -> (ctx, upstreams) -> Math.abs(NoiseEvaluator.evaluateSimplex(ctx.x(), 0f, ctx.z(), seed(node, upstreams, ctx), 0.01f)) - inputFloat(node, upstreams, "width", 6f) * 0.01f;
            case "carve_if" -> (ctx, upstreams) -> inputBoolean(node, upstreams, "mask", true) ? inputFloat(node, upstreams, "density", 1f) : 1f;
            case "density_combine" -> (ctx, upstreams) -> Math.min(inputFloat(node, upstreams, "a", 1f), inputFloat(node, upstreams, "b", 1f));
            case "cave_system" -> (ctx, upstreams) -> NoiseEvaluator.evaluateSimplex(ctx.x(), ctx.y(), ctx.z(), seed(node, upstreams, ctx), 0.018f * inputFloat(node, upstreams, "scale", 1f)) - 0.42f / Math.max(0.05f, inputFloat(node, upstreams, "amount", 1f));
            case "ore_vein" -> featureNode(node, Kind.ORE, "block", "minecraft:coal_ore", "size", 8);
            case "tree_feature" -> (ctx, upstreams) -> treeFeature(String.valueOf(input(node, upstreams, "tree", "oak")));
            case "vegetation_patch" -> featureNode(node, Kind.PATCH, "block", "minecraft:short_grass", null, 3);
            case "liquid_lake" -> featureNode(node, Kind.LAKE, "fluid", "minecraft:water", null, 4);
            case "disk" -> featureNode(node, Kind.DISK, "block", "minecraft:clay", "radius", 4);
            case "boulder" -> featureNode(node, Kind.BOULDER, "block", "minecraft:mossy_cobblestone", null, 2);
            case "placed_feature" -> throw new CompilationException("Feature Catalog References Require Vanilla Mode. Hybrid Mode Cannot Execute A Placed Feature Reference");
            case "scatter" -> (ctx, upstreams) -> featurePlacements(node, upstreams, false);
            case "poisson_scatter" -> (ctx, upstreams) -> featurePlacements(node, upstreams, true);
            case "height_filter" -> (ctx, upstreams) -> ctx.y() >= inputFloat(node, upstreams, "min", 0f) && ctx.y() <= inputFloat(node, upstreams, "max", 320f);
            case "chance_filter" -> (ctx, upstreams) -> deterministicChance(ctx.x(), ctx.z(), seed(node, upstreams, ctx, "salt"), inputFloat(node, upstreams, "chance", 0.5f));
            case "structure_placement" -> (ctx, upstreams) -> append(input(node, upstreams, "previous", ""), "structure:" + input(node, upstreams, "structure_id", "") + ":" + Math.round(inputFloat(node, upstreams, "spacing", 32f)) + ":" + Math.round(inputFloat(node, upstreams, "separation", 8f)) + ":" + seed(node, upstreams, ctx, "salt") + ":" + Math.round(inputFloat(node, upstreams, "y_offset", 0f)) + ":" + input(node, upstreams, "anchor", "surface") + "|" + input(node, upstreams, "biome", "") + "|" + inputBoolean(node, upstreams, "terrain_match", true));
            case "spawn_rule" -> (ctx, upstreams) -> append(input(node, upstreams, "previous", ""), "spawn:" + input(node, upstreams, "entity", "minecraft:zombie") + ":" + input(node, upstreams, "category", "monster") + ":" + Math.round(inputFloat(node, upstreams, "weight", 10f)) + ":" + Math.round(inputFloat(node, upstreams, "min_group", 1f)) + ":" + Math.round(inputFloat(node, upstreams, "max_group", 4f)) + ":" + input(node, upstreams, "biome", "") + ":" + Math.round(inputFloat(node, upstreams, "min_y", -64f)) + ":" + Math.round(inputFloat(node, upstreams, "max_y", 319f)) + ":" + input(node, upstreams, "block_below", "") + ":" + Math.round(inputFloat(node, upstreams, "min_light", 0f)) + ":" + Math.round(inputFloat(node, upstreams, "max_light", 15f)) + ":" + input(node, upstreams, "time", "any") + ":" + input(node, upstreams, "weather", "any") + ":" + inputBoolean(node, upstreams, "override_vanilla", false));
            case "output_features" -> (ctx, upstreams) -> orderedFeatures(input(node, upstreams, "placements", List.of()));
            case "output_structures" -> (ctx, upstreams) -> input(node, upstreams, "placements", "");
            case "output_spawns" -> (ctx, upstreams) -> input(node, upstreams, "table", "");
            default -> throw new CompilationException("Unsupported Node " + type);
        };
    }

    private static void validateProjectNodeIdentities(WorldGenProject project, boolean legacyCompatibility) {
        if (project == null) {
            return;
        }
        for (WorldGenGraph graph : project.getFields().values()) validateGraphNodeIdentities(graph, legacyCompatibility);
        validateGraphNodeIdentities(project.getTerrainGraph(), legacyCompatibility);
        validateGraphNodeIdentities(project.getBiomeGraph(), legacyCompatibility);
        validateGraphNodeIdentities(project.getSurfaceGraph(), legacyCompatibility);
        validateGraphNodeIdentities(project.getCaveGraph(), legacyCompatibility);
        validateGraphNodeIdentities(project.getFeatureGraph(), legacyCompatibility);
        validateGraphNodeIdentities(project.getStructureGraph(), legacyCompatibility);
        validateGraphNodeIdentities(project.getSpawnGraph(), legacyCompatibility);
    }

    private static void normalizeGraphForRuntime(WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            if (node != null) {
                node.setType(WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility));
            }
        }
        graph.rebuildIndices();
    }

    private static void validateGraphNodeIdentities(WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            if (node == null) {
                throw new CompilationException("WorldGen Node Missing");
            }
            try {
                WorldGenNodeIdentity.canonical(node.getType(), legacyCompatibility);
            } catch (RuntimeException exception) {
                throw new CompilationException(exception.getMessage());
            }
        }
    }

    private static Object featurePlan(String id, WorldGenGraph graph, CompiledGraphs compiled,
                                      boolean legacyCompatibility, Map<String, Object> memo) {
        if (memo.containsKey(id)) return memo.get(id);
        WorldGenNode node = graph.getNodes().get(id);
        String type = WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
        Object result;
        if ("output_features".equals(type)) {
            String source = sourceId(graph, id, "placements");
            result = orderedFeatures(source == null ? List.of() : featurePlan(source, graph, compiled, legacyCompatibility, memo));
        } else if ("scatter".equals(type) || "poisson_scatter".equals(type)) {
            List<FeaturePlacement> placements = new ArrayList<>();
            String previous = sourceId(graph, id, "previous");
            if (previous != null) placements.addAll(orderedFeatures(featurePlan(previous, graph, compiled, legacyCompatibility, memo)));
            String featureId = sourceId(graph, id, "feature");
            if (featureId == null) throw new CompilationException("Feature Placement Requires A Connected Feature");
            Object definition = constantValue(featureId, graph, compiled, legacyCompatibility, new HashMap<>());
            if (!(definition instanceof Feature feature)) throw new CompilationException("Feature Placement Requires A Connected Feature");
            Map<String, Object> values = new HashMap<>(node.getInputValues());
            for (String pin : List.of("spacing", "generation_step", "anchor", "cluster_size", "cluster_radius", "min_spacing")) {
                String source = sourceId(graph, id, pin);
                if (source != null) values.put(pin, constantValue(source, graph, compiled, legacyCompatibility, new HashMap<>()));
            }
            WorldGenNode configured = new WorldGenNode(node.getType(), node.getX(), node.getY(), values);
            Map<String, PipelineNode> constants = Map.of("feature", (context, ignored) -> feature);
            FeaturePlacement placement = featurePlacements(configured, constants, "poisson_scatter".equals(type)).getFirst();
            Map<String, PipelineNode> bindings = compiled.upstreams.getOrDefault(compiled.nodeIds.get(node), Map.of());
            int minY = bindings.containsKey("min_y") ? -2032 : placement.minY();
            int maxY = bindings.containsKey("max_y") ? 2031 : placement.maxY();
            placements.add(new FeaturePlacement(placement.feature(), placement.count(), placement.chance(), minY, maxY,
                placement.biome(), placement.generationStep(), placement.spacing(), placement.salt(), placementRules(configured, bindings)));
            result = List.copyOf(placements);
        } else {
            throw new CompilationException("Unsupported Feature Placement Chain Node " + type);
        }
        memo.put(id, result);
        return result;
    }

    private static Object constantValue(String id, WorldGenGraph graph, CompiledGraphs compiled,
                                        boolean legacyCompatibility, Map<String, Object> memo) {
        if (memo.containsKey(id)) return memo.get(id);
        WorldGenNode node = graph.getNodes().get(id);
        String type = WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
        if (!Set.of("ore_vein", "tree_feature", "vegetation_patch", "liquid_lake", "disk", "boulder", "block_state",
            "add", "multiply", "remap", "clamp", "abs", "min", "max", "terrace", "curve", "spline", "smoothstep", "lerp", "power", "divide",
            "smooth_min", "smooth_max", "threshold", "range", "and", "or", "not", "select_float", "select_density", "select_block", "select_biome",
            "biome_constant", "biome_profile", "biome_select", "biome_blend").contains(type)) {
            throw new CompilationException("Feature Definitions And Placement Layout Require Constant Inputs. Unsupported Dynamic Node " + type);
        }
        Map<String, PipelineNode> constants = new HashMap<>();
        for (WorldGenConnection connection : graph.getConnections()) {
            if (!id.equals(connection.getTargetNodeId())) continue;
            Object source = constantValue(connection.getSourceNodeId(), graph, compiled, legacyCompatibility, memo);
            Object value = source instanceof PipelineNode.Outputs outputs ? outputs.output(connection.getSourcePin()) : source;
            constants.put(connection.getTargetPin(), (context, ignored) -> value);
        }
        Object value = compiled.nodes.get(compiled.nodeIds.get(node)).evaluate(new EvalContext(0f, 0f, 0f, 0L, null), constants);
        memo.put(id, value);
        return value;
    }

    private static String sourceId(WorldGenGraph graph, String nodeId, String pin) {
        for (WorldGenConnection connection : graph.getConnections()) {
            if (nodeId.equals(connection.getTargetNodeId()) && pin.equals(connection.getTargetPin())) return connection.getSourceNodeId();
        }
        return null;
    }

    private static PlacementRules placementRules(WorldGenNode node, Map<String, PipelineNode> bindings) {
        Map<String, PlacementRules.Field> fields = new HashMap<>();
        Map<String, Object> values = node.getInputValues();
        for (String pin : PLACEMENT_FIELDS) {
            if (!bindings.containsKey(pin) && !values.containsKey(pin)) continue;
            if ("count".equals(pin) && !bindings.containsKey(pin)) continue;
            fields.put(pin, TerrainPipeline.deferred(bindings, pin, values.get(pin)));
        }
        return PlacementRules.configured(fields, values);
    }

    private static PlacementRules spawnPlacementRules(WorldGenNode node, CompiledGraphs compiled) {
        Map<String, PipelineNode> bindings = compiled.upstreams.getOrDefault(compiled.nodeIds.get(node), Map.of());
        for (String pin : bindings.keySet()) {
            if (!PLACEMENT_FIELDS.contains(pin) && !"previous".equals(pin)) {
                throw new CompilationException("Spawn " + pin + " Requires Literal Configuration");
            }
        }
        return placementRules(node, bindings);
    }

    private static Map<String, PipelineNode> profileSurfaces(WorldGenProject project, CompiledGraphs compiled, boolean legacyCompatibility) {
        Map<String, PipelineNode> surfaces = new HashMap<>();
        WorldGenGraph graph = project.getSurfaceGraph();
        for (WorldGenBiomeProfile profile : project.getBiomeProfiles()) {
            String reference = profile.getSurfaceReference();
            if (reference == null || reference.isBlank()) continue;
            WorldGenNode source = graph == null ? null : graph.getNodes().get(reference);
            if (source == null && reference.startsWith("surface:")) {
                reference = reference.substring(8);
                source = graph == null ? null : graph.getNodes().get(reference);
            }
            if (source == null) throw new CompilationException("Biome Profile Surface Reference Is Missing: " + reference);
            WorldGenNodeDefinition definition = WorldGenNodeRegistry.getInstance().getDefinitionByLocalId(WorldGenNodeIdentity.localId(source.getType(), legacyCompatibility));
            if (definition == null) throw new CompilationException("Biome Profile Surface Reference Is Unsupported: " + reference);
            var outputs = definition.getOutputs().stream().filter(pin -> FlowDataType.BLOCK.equals(pin.dataType())).toList();
            if (outputs.size() != 1) throw new CompilationException("Biome Profile Surface Reference Requires One Block Output: " + reference);
            PipelineNode compiledSource = compiled.nodes.get("surface:" + reference);
            surfaces.put(TerrainPipeline.normalizeBiomeId(profile.getId()), new PipelineNode.Projection(compiledSource, outputs.getFirst().name()));
        }
        return Map.copyOf(surfaces);
    }

    private static float number(Object value, float fallback) {
        return value instanceof Number number ? number.floatValue() : fallback;
    }

    private static PipelineNode featureNode(WorldGenNode node, Kind kind, String pin, String fallback, String sizePin, int size) {
        return (context, upstreams) -> {
            Object value = input(node, upstreams, pin, fallback);
            Material block;
            if (value instanceof Material material) block = material;
            else if (value instanceof BlockData data) block = data.getMaterial();
            else if (value instanceof SurfaceRule.Block rule) block = rule.resolve(null).getMaterial();
            else block = Material.matchMaterial(String.valueOf(value));
            if (block == null || !block.isBlock() || block.isAir()) throw new CompilationException("Feature Block Is Not Available On This Server");
            if (kind == Kind.LAKE && block != Material.WATER && block != Material.LAVA) throw new CompilationException("Feature Lake Requires Water Or Lava");
            int extent = sizePin == null ? size : featureNumber(inputFloat(node, upstreams, sizePin, size), sizePin, 1, kind == Kind.ORE ? 64 : 8);
            return new Feature(kind, block, "", extent);
        };
    }

    private static Feature treeFeature(String reference) {
        String name = reference.substring(reference.indexOf(':') + 1).toUpperCase(Locale.ROOT);
        name = switch (name) {
            case "OAK" -> "TREE";
            case "SPRUCE" -> "REDWOOD";
            default -> name;
        };
        try {
            return new Feature(Kind.TREE, null, TreeType.valueOf(name).name(), 1);
        } catch (IllegalArgumentException failure) {
            throw new CompilationException("Unsupported Hybrid Tree " + reference);
        }
    }

    private static List<FeaturePlacement> featurePlacements(WorldGenNode node, Map<String, PipelineNode> upstreams, boolean spaced) {
        List<FeaturePlacement> placements = new ArrayList<>();
        Object previous = input(node, upstreams, "previous", List.of());
        if (previous instanceof List<?> values) {
            for (Object value : values) {
                if (!(value instanceof FeaturePlacement placement)) throw new CompilationException("Feature Placement Chain Is Invalid");
                placements.add(placement);
            }
        }
        Object value = input(node, upstreams, "feature", null);
        if (!(value instanceof Feature feature)) throw new CompilationException("Feature Placement Requires A Connected Feature");
        int count = spaced ? 1 : featureNumber(inputFloat(node, upstreams, "count", 8), "count", 0, 64);
        float chance = spaced ? 1 : inputFloat(node, upstreams, "chance", 1);
        if (!Float.isFinite(chance) || chance < 0 || chance > 1) throw new CompilationException("Feature Chance Must Be Between 0 And 1");
        int minY = featureNumber(inputFloat(node, upstreams, "min_y", -64), "min_y", -2032, 2031);
        int maxY = featureNumber(inputFloat(node, upstreams, "max_y", 319), "max_y", -2032, 2031);
        if (minY > maxY) throw new CompilationException("Feature Height Limits Are Inverted");
        int spacing = spaced ? featureNumber(inputFloat(node, upstreams, "spacing", 12), "spacing", 1, 256) : 0;
        String step = String.valueOf(input(node, upstreams, "generation_step", "vegetal_decoration"));
        FeaturePlacement.generationStep(step);
        placements.add(new FeaturePlacement(feature, count, chance, minY, maxY,
            String.valueOf(input(node, upstreams, "biome", "")),
            step, spacing, 0));
        return List.copyOf(placements);
    }

    private static int featureNumber(float value, String field, int min, int max) {
        if (!Float.isFinite(value) || value < min || value > max) {
            throw new CompilationException("Feature " + field + " Must Be Between " + min + " And " + max);
        }
        return Math.round(value);
    }

    private static List<FeaturePlacement> orderedFeatures(Object value) {
        if (!(value instanceof List<?> values)) throw new CompilationException("Feature Output Requires A Placement Chain");
        List<FeaturePlacement> placements = new ArrayList<>();
        for (Object item : values) {
            if (!(item instanceof FeaturePlacement placement)) throw new CompilationException("Feature Placement Chain Is Invalid");
            placements.add(placement);
        }
        placements.sort(Comparator.comparingInt(placement -> FeaturePlacement.generationStep(placement.generationStep())));
        return List.copyOf(placements);
    }

    private static Object input(WorldGenNode node, Map<String, PipelineNode> upstreams, String pin, Object fallback) {
        return TerrainPipeline.input(upstreams, pin, node.getInputValues().getOrDefault(pin, fallback));
    }

    private static float inputFloat(WorldGenNode node, Map<String, PipelineNode> upstreams, String pin, float fallback) {
        Object value = input(node, upstreams, pin, fallback);
        return value instanceof Number number ? number.floatValue() : fallback;
    }

    private static int seed(WorldGenNode node, Map<String, PipelineNode> upstreams, EvalContext context) {
        return seed(node, upstreams, context, "seed");
    }

    private static int seed(WorldGenNode node, Map<String, PipelineNode> upstreams, EvalContext context, String pin) {
        Object value = input(node, upstreams, pin, 0L);
        long worldSeed = context.seed();
        long nodeSeed = value instanceof Number number ? number.longValue() : 0L;
        return Long.hashCode(worldSeed + nodeSeed);
    }

    private static boolean inputBoolean(WorldGenNode node, Map<String, PipelineNode> upstreams, String pin, boolean fallback) {
        Object value = input(node, upstreams, pin, fallback);
        if (value instanceof Boolean bool) return bool;
        return fallback;
    }

    private static Map<String, BiomeChoice> profileChoices(WorldGenProject project) {
        Map<String, BiomeChoice> choices = new HashMap<>();
        for (WorldGenBiomeProfile profile : project.getBiomeProfiles()) {
            String id = TerrainPipeline.normalizeBiomeId(profile.getId());
            BiomeChoice choice = new BiomeChoice(id, profile.isKeepVanillaFeatures(), profile.isKeepVanillaStructures(), profile.isKeepVanillaSpawns(),
                TerrainPipeline.normalizeBiomeId(profile.getVanillaBaseBiome()));
            if (choices.putIfAbsent(id, choice) != null) throw new CompilationException("Duplicate Biome Profile " + id);
        }
        return Map.copyOf(choices);
    }

    private static PipelineNode biomeInput(WorldGenNode node, String pin, String fallback, Map<String, BiomeChoice> profiles) {
        BiomeChoice literal = biomeChoice(node, node.getInputValues().getOrDefault(pin, fallback), profiles);
        return (context, upstreams) -> upstreams.containsKey(pin) ? biomeChoice(node, input(node, upstreams, pin, literal), profiles) : literal;
    }

    private static PipelineNode biomeSelect(WorldGenNode node, Map<String, BiomeChoice> profiles, boolean blend) {
        PipelineNode yes = biomeInput(node, blend ? "b" : "true_biome", "minecraft:forest", profiles);
        PipelineNode no = biomeInput(node, blend ? "a" : "false_biome", "minecraft:plains", profiles);
        return (context, upstreams) -> {
            boolean selected = blend ? inputFloat(node, upstreams, "weight", 0.5f) >= 0.5f : inputBoolean(node, upstreams, "mask", false);
            return (selected ? yes : no).evaluate(context, upstreams);
        };
    }

    private static BiomeChoice resolveBiome(Object value, Map<String, BiomeChoice> profiles) {
        if (value instanceof BiomeChoice choice) return choice;
        String id = TerrainPipeline.normalizeBiomeId(value);
        BiomeChoice profile = profiles.get(id);
        return profile == null ? new BiomeChoice(id, false, false, false, id) : profile;
    }

    private static BiomeChoice biomeChoice(WorldGenNode node, Object value, Map<String, BiomeChoice> profiles) {
        BiomeChoice choice = resolveBiome(value, profiles);
        boolean features = booleanValue(node.getInputValues().get("keep_vanilla_features"), choice.keepVanillaFeatures());
        boolean structures = booleanValue(node.getInputValues().get("keep_vanilla_structures"), choice.keepVanillaStructures());
        boolean spawns = booleanValue(node.getInputValues().get("keep_vanilla_spawns"), choice.keepVanillaSpawns());
        if (features == choice.keepVanillaFeatures() && structures == choice.keepVanillaStructures() && spawns == choice.keepVanillaSpawns()) return choice;
        return new BiomeChoice(choice.biomeId(), features, structures, spawns, choice.baseBiome());
    }

    private static boolean booleanValue(Object value, boolean fallback) {
        if (value instanceof Boolean bool) return bool;
        if (value == null) return fallback;
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static String climateBiome(float temperature, float humidity) {
        return climateBiome(temperature, humidity, 0f, 0f, 0f);
    }

    private static String climateBiome(float temperature, float humidity, float continentalness, float erosion, float weirdness) {
        if (continentalness < -0.45f) return temperature < 0.25f ? "minecraft:frozen_ocean" : "minecraft:ocean";
        if (Math.abs(continentalness) < 0.12f && erosion < -0.25f) return "minecraft:river";
        if (weirdness > 0.55f && temperature < 0.55f) return "minecraft:stony_peaks";
        if (weirdness > 0.45f) return "minecraft:windswept_hills";
        if (erosion < -0.5f && humidity > 0.55f) return "minecraft:old_growth_pine_taiga";
        if (temperature < 0.25f) return "minecraft:snowy_plains";
        if (temperature > 0.8f && humidity < 0.35f) return "minecraft:desert";
        if (temperature > 0.85f && humidity > 0.65f) return "minecraft:jungle";
        if (humidity > 0.7f) return "minecraft:forest";
        if (temperature > 0.7f) return "minecraft:savanna";
        return "minecraft:plains";
    }

    private static boolean deterministicChance(float x, float z, int seed, float chance) {
        long hash = 1469598103934665603L;
        hash ^= Math.round(x) * 1099511628211L;
        hash ^= Math.round(z) * 1402946736689701973L;
        hash ^= seed * 1609587929392839161L;
        double value = ((hash >>> 11) & 0xFFFFFF) / (double) 0xFFFFFF;
        return value < chance;
    }

    private static float remap(float value, float fromMin, float fromMax, float toMin, float toMax) {
        if (fromMax == fromMin) return toMin;
        return toMin + (value - fromMin) / (fromMax - fromMin) * (toMax - toMin);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float terrace(float value, float steps) {
        float count = Math.max(1f, steps);
        return Math.round(value * count) / count;
    }

    private static String append(Object previous, Object value) {
        String head = previous == null ? "" : String.valueOf(previous).trim();
        String tail = value == null ? "" : String.valueOf(value).trim();
        if (tail.isBlank()) {
            return head;
        }
        return head.isBlank() ? tail : head + "\n" + tail;
    }

    private static class CompiledGraphs {
        private final Map<String, BiomeChoice> profiles;
        private final Map<String, PipelineNode> nodes = new HashMap<>();
        private final Map<WorldGenNode, String> nodeIds = new IdentityHashMap<>();
        private final Map<String, PipelineNode> fieldOutputs = new HashMap<>();
        private final Map<String, Map<String, PipelineNode>> upstreams = new HashMap<>();
        private final List<PipelineNode> outputNodes = new ArrayList<>();
        private PipelineNode heightOutput;
        private PipelineNode densityOutput;
        private PipelineNode continentalnessOutput;
        private PipelineNode erosionOutput;
        private PipelineNode weirdnessOutput;
        private PipelineNode depthOutput;
        private PipelineNode temperatureOutput;
        private PipelineNode humidityOutput;
        private PipelineNode biomeOutput;
        private PipelineNode blockOutput;
        private PipelineNode caveOutput;
        private PipelineNode featureOutput;
        private PipelineNode structureOutput;
        private PipelineNode spawnOutput;

        private CompiledGraphs(Map<String, BiomeChoice> profiles) {
            this.profiles = profiles;
        }
    }
}
