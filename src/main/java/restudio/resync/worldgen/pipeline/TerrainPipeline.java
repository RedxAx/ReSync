package restudio.resync.worldgen.pipeline;

import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.EntityType;
import org.bukkit.generator.WorldInfo;
import restudio.resync.worldgen.data.WorldGenSpawnRule;
import restudio.resync.worldgen.runtime.FeaturePlacement;
import restudio.resync.worldgen.runtime.PlacementRules;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public class TerrainPipeline {
    public static final String ANY_POLICY_KEY = "worldgen:any";
    private static final List<Biome> BIOMES = List.of(Biome.PLAINS, Biome.FOREST, Biome.DESERT, Biome.SAVANNA, Biome.TAIGA, Biome.SNOWY_PLAINS);
    private final Map<String, PipelineNode> nodes;
    private final Map<PipelineNode, String> nodeIds;
    private final Map<String, Map<String, PipelineNode>> upstreams;
    private final List<PipelineNode> outputNodes;
    private final PipelineNode heightOutput;
    private final PipelineNode densityOutput;
    private final PipelineNode continentalnessOutput;
    private final PipelineNode erosionOutput;
    private final PipelineNode weirdnessOutput;
    private final PipelineNode depthOutput;
    private final PipelineNode temperatureOutput;
    private final PipelineNode humidityOutput;
    private final PipelineNode biomeOutput;
    private final PipelineNode blockOutput;
    private final PipelineNode caveOutput;
    private final PipelineNode featureOutput;
    private final PipelineNode structureOutput;
    private final PipelineNode spawnOutput;
    private final CompiledBiomePolicy biomePolicy;
    private final BiomeChoice defaultBiome;
    private final List<WorldGenSpawnRule> spawnRules;
    private final StructureTerrainPolicy structureTerrainPolicy;
    private final Map<String, PipelineNode> fieldOutputs;
    private Map<String, PipelineNode> profileSurfaces = Map.of();
    private boolean profilesConfigured;
    private final Map<Material, BlockData> materialStates = new ConcurrentHashMap<>();

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode biomeOutput, PipelineNode blockOutput) {
        this(nodes, upstreams, outputNodes, heightOutput, null, null, null, null, null, null, null, biomeOutput, blockOutput, null, null, null, null, true, true, true, 63, Material.STONE, Material.WATER, Map.of(), Map.of(), Map.of(), List.of());
    }

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode biomeOutput, PipelineNode blockOutput, PipelineNode caveOutput,
                           PipelineNode featureOutput, PipelineNode structureOutput, PipelineNode spawnOutput,
                           boolean vanillaFeaturesEnabled, boolean vanillaStructuresEnabled, boolean vanillaSpawnsEnabled,
                           Map<String, Boolean> biomeVanillaFeatureOverrides) {
        this(nodes, upstreams, outputNodes, heightOutput, null, null, null, null, null, null, null, biomeOutput, blockOutput, caveOutput, featureOutput, structureOutput, spawnOutput,
            new CompiledBiomePolicy(vanillaFeaturesEnabled, vanillaStructuresEnabled, vanillaSpawnsEnabled, biomeVanillaFeatureOverrides, Map.of(), Map.of()), 63, Material.STONE, Material.WATER, List.of());
    }

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode biomeOutput, PipelineNode blockOutput, PipelineNode caveOutput,
                           PipelineNode featureOutput, PipelineNode structureOutput, PipelineNode spawnOutput,
                           boolean vanillaFeaturesEnabled, boolean vanillaStructuresEnabled, boolean vanillaSpawnsEnabled,
                           Map<String, Boolean> biomeVanillaFeatureOverrides, Map<String, Boolean> biomeVanillaStructureOverrides,
                           Map<String, Boolean> biomeVanillaSpawnOverrides, List<WorldGenSpawnRule> spawnRules) {
        this(nodes, upstreams, outputNodes, heightOutput, null, null, null, null, null, null, null, biomeOutput, blockOutput, caveOutput, featureOutput, structureOutput, spawnOutput,
            new CompiledBiomePolicy(vanillaFeaturesEnabled, vanillaStructuresEnabled, vanillaSpawnsEnabled, biomeVanillaFeatureOverrides, biomeVanillaStructureOverrides, biomeVanillaSpawnOverrides), 63, Material.STONE, Material.WATER, spawnRules);
    }

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode densityOutput, PipelineNode continentalnessOutput, PipelineNode erosionOutput,
                           PipelineNode weirdnessOutput, PipelineNode depthOutput, PipelineNode temperatureOutput, PipelineNode humidityOutput,
                           PipelineNode biomeOutput, PipelineNode blockOutput, PipelineNode caveOutput,
                           PipelineNode featureOutput, PipelineNode structureOutput, PipelineNode spawnOutput,
                           boolean vanillaFeaturesEnabled, boolean vanillaStructuresEnabled, boolean vanillaSpawnsEnabled,
                           int seaLevel, Material defaultBlock, Material defaultFluid,
                           Map<String, Boolean> biomeVanillaFeatureOverrides, Map<String, Boolean> biomeVanillaStructureOverrides,
                           Map<String, Boolean> biomeVanillaSpawnOverrides, List<WorldGenSpawnRule> spawnRules) {
        this(nodes, upstreams, outputNodes, heightOutput, densityOutput, continentalnessOutput, erosionOutput, weirdnessOutput, depthOutput, temperatureOutput,
            humidityOutput, biomeOutput, blockOutput, caveOutput, featureOutput, structureOutput, spawnOutput,
            new CompiledBiomePolicy(vanillaFeaturesEnabled, vanillaStructuresEnabled, vanillaSpawnsEnabled, biomeVanillaFeatureOverrides, biomeVanillaStructureOverrides, biomeVanillaSpawnOverrides),
            seaLevel, defaultBlock, defaultFluid, spawnRules);
    }

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode densityOutput, PipelineNode continentalnessOutput, PipelineNode erosionOutput,
                           PipelineNode weirdnessOutput, PipelineNode depthOutput, PipelineNode temperatureOutput, PipelineNode humidityOutput,
                           PipelineNode biomeOutput, PipelineNode blockOutput, PipelineNode caveOutput,
                           PipelineNode featureOutput, PipelineNode structureOutput, PipelineNode spawnOutput,
                           CompiledBiomePolicy biomePolicy, int seaLevel, Material defaultBlock, Material defaultFluid,
                           List<WorldGenSpawnRule> spawnRules) {
        this(nodes, upstreams, outputNodes, heightOutput, densityOutput, continentalnessOutput, erosionOutput, weirdnessOutput, depthOutput,
            temperatureOutput, humidityOutput, biomeOutput, blockOutput, caveOutput, featureOutput, structureOutput, spawnOutput, biomePolicy,
            seaLevel, defaultBlock, defaultFluid, spawnRules, StructureTerrainPolicy.DEFAULT);
    }

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode densityOutput, PipelineNode continentalnessOutput, PipelineNode erosionOutput,
                           PipelineNode weirdnessOutput, PipelineNode depthOutput, PipelineNode temperatureOutput, PipelineNode humidityOutput,
                           PipelineNode biomeOutput, PipelineNode blockOutput, PipelineNode caveOutput,
                           PipelineNode featureOutput, PipelineNode structureOutput, PipelineNode spawnOutput,
                           CompiledBiomePolicy biomePolicy, int seaLevel, Material defaultBlock, Material defaultFluid,
                           List<WorldGenSpawnRule> spawnRules, StructureTerrainPolicy structureTerrainPolicy) {
        this(nodes, upstreams, outputNodes, heightOutput, densityOutput, continentalnessOutput, erosionOutput, weirdnessOutput, depthOutput,
            temperatureOutput, humidityOutput, biomeOutput, blockOutput, caveOutput, featureOutput, structureOutput, spawnOutput, biomePolicy,
            seaLevel, defaultBlock, defaultFluid, spawnRules, structureTerrainPolicy, Map.of());
    }

    public TerrainPipeline(Map<String, PipelineNode> nodes, Map<String, Map<String, PipelineNode>> upstreams, List<PipelineNode> outputNodes,
                           PipelineNode heightOutput, PipelineNode densityOutput, PipelineNode continentalnessOutput, PipelineNode erosionOutput,
                           PipelineNode weirdnessOutput, PipelineNode depthOutput, PipelineNode temperatureOutput, PipelineNode humidityOutput,
                           PipelineNode biomeOutput, PipelineNode blockOutput, PipelineNode caveOutput,
                           PipelineNode featureOutput, PipelineNode structureOutput, PipelineNode spawnOutput,
                           CompiledBiomePolicy biomePolicy, int seaLevel, Material defaultBlock, Material defaultFluid,
                           List<WorldGenSpawnRule> spawnRules, StructureTerrainPolicy structureTerrainPolicy, Map<String, PipelineNode> fieldOutputs) {
        this.nodes = Map.copyOf(nodes);
        this.nodeIds = indexNodeIds(this.nodes);
        this.fieldOutputs = Map.copyOf(fieldOutputs);
        this.upstreams = copyUpstreams(upstreams);
        this.outputNodes = List.copyOf(outputNodes);
        this.heightOutput = heightOutput;
        this.densityOutput = densityOutput;
        this.continentalnessOutput = continentalnessOutput;
        this.erosionOutput = erosionOutput;
        this.weirdnessOutput = weirdnessOutput;
        this.depthOutput = depthOutput;
        this.temperatureOutput = temperatureOutput;
        this.humidityOutput = humidityOutput;
        this.biomeOutput = biomeOutput;
        this.blockOutput = blockOutput;
        this.caveOutput = caveOutput;
        this.featureOutput = featureOutput;
        this.structureOutput = structureOutput;
        this.spawnOutput = spawnOutput;
        this.biomePolicy = biomePolicy != null ? biomePolicy : new CompiledBiomePolicy(false, false, false, Map.of(), Map.of(), Map.of());
        this.defaultBiome = new BiomeChoice("minecraft:plains", this.biomePolicy.defaultFeatures(),
            this.biomePolicy.defaultStructures(), this.biomePolicy.defaultSpawns());
        this.structureTerrainPolicy = structureTerrainPolicy != null ? structureTerrainPolicy : StructureTerrainPolicy.DEFAULT;
        this.seaLevel = seaLevel;
        this.defaultBlock = defaultBlock == null ? Material.STONE : defaultBlock;
        this.defaultFluid = defaultFluid == null ? Material.WATER : defaultFluid;
        this.spawnRules = spawnRules != null ? List.copyOf(spawnRules) : List.of();
    }

    private final int seaLevel;
    private final Material defaultBlock;
    private final Material defaultFluid;

    public void configureProfileSurfaces(Map<String, PipelineNode> surfaces) {
        if (profilesConfigured) throw new IllegalStateException("Biome Profile Surfaces Already Configured");
        profileSurfaces = Map.copyOf(surfaces);
        profilesConfigured = true;
    }

    public Column column(float x, float z, long seed, WorldInfo worldInfo) {
        return new Column(x, z, seed, worldInfo);
    }

    public float getHeight(float x, float z, long seed, WorldInfo worldInfo) {
        return column(x, z, seed, worldInfo).height();
    }

    public boolean hasDensityOutput() {
        return densityOutput != null;
    }

    public float getDensity(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return column(x, z, seed, worldInfo).density(y);
    }

    public float getContinentalness(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return field(continentalnessOutput, x, y, z, seed, worldInfo, 0f);
    }

    public float getErosion(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return field(erosionOutput, x, y, z, seed, worldInfo, 0f);
    }

    public float getWeirdness(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return field(weirdnessOutput, x, y, z, seed, worldInfo, 0f);
    }

    public float getDepth(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return field(depthOutput, x, y, z, seed, worldInfo, 0f);
    }

    public float getTemperature(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return field(temperatureOutput, x, y, z, seed, worldInfo, 0.5f);
    }

    public float getHumidity(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return field(humidityOutput, x, y, z, seed, worldInfo, 0.5f);
    }

    private float field(PipelineNode output, float x, float y, float z, long seed, WorldInfo worldInfo, float fallback) {
        if (output == null) {
            return fallback;
        }
        return asFloat(sample(output, new EvalContext(x, y, z, seed, worldInfo), fallback), fallback);
    }

    public Biome getBiome(float x, float y, float z, long seed, WorldInfo worldInfo) {
        if (biomeOutput == null) return Biome.PLAINS;
        Object raw = sample(biomeOutput, new EvalContext(x, y, z, seed, worldInfo), null);
        return biomeValue(raw);
    }

    public BiomeChoice getBiomeChoice(float x, float y, float z, long seed, WorldInfo worldInfo) {
        if (biomeOutput == null) {
            return defaultBiome;
        }
        Object raw = sample(biomeOutput, new EvalContext(x, y, z, seed, worldInfo), null);
        if (raw instanceof BiomeChoice choice) {
            return choice;
        }
        String biomeId;
        if (raw instanceof Biome biome) {
            biomeId = "minecraft:" + biome.name().toLowerCase(Locale.ROOT);
        } else if (raw instanceof String id) {
            biomeId = normalizeBiomeId(id);
        } else {
            Biome biome = biomeValue(raw);
            biomeId = "minecraft:" + biome.name().toLowerCase(Locale.ROOT);
        }
        Biome biome = biome(biomeId, Biome.PLAINS);
        return new BiomeChoice(biomeId, isVanillaFeaturesEnabled(biome), isVanillaStructuresEnabled(biome), isVanillaSpawnsEnabled(biome));
    }

    public Material getBlock(float x, float y, float z, long seed, float height, WorldInfo worldInfo) {
        return column(x, z, seed, worldInfo).block(y, height);
    }

    public BlockData getBlockData(float x, float y, float z, long seed, float height, WorldInfo worldInfo) {
        return column(x, z, seed, worldInfo).blockData(y, height);
    }

    public Material getDefaultBlock() {
        return defaultBlock;
    }

    public Material getDefaultFluid() {
        return defaultFluid;
    }

    public boolean hasCaveOutput() {
        return caveOutput != null;
    }

    public boolean hasSurfaceRules() {
        return blockOutput != null || !profileSurfaces.isEmpty();
    }

    public int getSeaLevel() {
        return seaLevel;
    }

    public Material defaultMaterial(float y, float height) {
        return densityOutput == null && y < height ? defaultBlock : defaultSurfaceBlock(y, height);
    }

    private Material defaultSurfaceBlock(float y, float height) {
        if (y >= height) {
            return height <= seaLevel + 1 ? Material.SAND : Material.GRASS_BLOCK;
        }
        if (y >= height - 4) {
            return height <= seaLevel + 1 ? Material.SANDSTONE : Material.DIRT;
        }
        return defaultBlock;
    }

    public float getCaveDensity(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return column(x, z, seed, worldInfo).caveDensity(y);
    }

    public boolean hasFeatureOutput() {
        return featureOutput != null;
    }

    @SuppressWarnings("unchecked")
    public List<FeaturePlacement> getFeaturePlacements(float x, float y, float z, long seed, WorldInfo worldInfo) {
        if (featureOutput == null) return List.of();
        Object value = sample(featureOutput, new EvalContext(x, y, z, seed, worldInfo), null);
        if (!(value instanceof List<?> placements)) {
            throw new IllegalStateException("Compiled Feature Placement Chain Is Invalid");
        }
        return (List<FeaturePlacement>) placements;
    }

    public String getStructurePlacement(float x, float y, float z, long seed, WorldInfo worldInfo) {
        if (structureOutput == null) return "";
        Object value = sample(structureOutput, new EvalContext(x, y, z, seed, worldInfo), null);
        return value == null ? "" : String.valueOf(value);
    }

    public String getSpawnTable(float x, float y, float z, long seed, WorldInfo worldInfo) {
        if (spawnOutput == null) return "";
        Object value = sample(spawnOutput, new EvalContext(x, y, z, seed, worldInfo), null);
        return value == null ? "" : String.valueOf(value);
    }

    public boolean isVanillaFeaturesEnabled() {
        return biomePolicy.defaultFeatures();
    }

    public boolean hasAnyVanillaFeaturesEnabled() {
        return biomePolicy.hasAnyFeatures();
    }

    public boolean isVanillaFeaturesEnabled(Biome biome) {
        return biomePolicy.features(biome);
    }

    public boolean isVanillaFeaturesEnabled(String biomeId) {
        return biomePolicy.features(biomeId);
    }

    public boolean isVanillaFeaturesEnabled(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return getBiomeChoice(x, y, z, seed, worldInfo).keepVanillaFeatures();
    }

    public boolean isVanillaStructuresEnabled() {
        return biomePolicy.defaultStructures();
    }

    public boolean hasAnyVanillaStructuresEnabled() {
        return biomePolicy.hasAnyStructures();
    }

    public boolean isVanillaStructuresEnabled(Biome biome) {
        return biomePolicy.structures(biome);
    }

    public boolean isVanillaStructuresEnabled(String biomeId) {
        return biomePolicy.structures(biomeId);
    }

    public boolean isVanillaStructuresEnabled(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return getBiomeChoice(x, y, z, seed, worldInfo).keepVanillaStructures();
    }

    public boolean isVanillaStructureTerrainSuitable(float x, float z, long seed, WorldInfo worldInfo) {
        if (!structureTerrainPolicy.enabled() || structureTerrainPolicy.sampleRadius() == 0) {
            return true;
        }
        int radius = structureTerrainPolicy.sampleRadius();
        float minimum = Float.POSITIVE_INFINITY;
        float maximum = Float.NEGATIVE_INFINITY;
        for (int offsetX = -radius; offsetX <= radius; offsetX += radius) {
            for (int offsetZ = -radius; offsetZ <= radius; offsetZ += radius) {
                float height = getHeight(x + offsetX, z + offsetZ, seed, worldInfo);
                minimum = Math.min(minimum, height);
                maximum = Math.max(maximum, height);
            }
        }
        return maximum - minimum <= structureTerrainPolicy.maxHeightDelta();
    }

    public boolean isVanillaSpawnsEnabled() {
        return biomePolicy.defaultSpawns();
    }

    public boolean hasAnyVanillaSpawnsEnabled() {
        return biomePolicy.hasAnySpawns();
    }

    public boolean isVanillaSpawnsEnabled(Biome biome) {
        return biomePolicy.spawns(biome);
    }

    public boolean isVanillaSpawnsEnabled(String biomeId) {
        return biomePolicy.spawns(biomeId);
    }

    public boolean isVanillaSpawnsEnabled(float x, float y, float z, long seed, WorldInfo worldInfo) {
        return getBiomeChoice(x, y, z, seed, worldInfo).keepVanillaSpawns();
    }

    public List<WorldGenSpawnRule> getSpawnRules() {
        return spawnRules;
    }

    public EntityType entityType(String id, EntityType fallback) {
        if (id == null || id.isBlank()) return fallback;
        String value = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        try {
            return EntityType.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    public SurfaceContext surfaceContext(EvalContext context) {
        return column(context.x(), context.z(), context.seed(), context.worldInfo()).context(context.y());
    }

    public Object sample(PipelineNode node, EvalContext context, Object fallback) {
        if (node == null) return fallback;
        Column column = column(context.x(), context.z(), context.seed(), context.worldInfo());
        return copyValue(column.evaluation.at(context).value(node));
    }

    public Object sampleField(String name, EvalContext context) {
        return column(context.x(), context.z(), context.seed(), context.worldInfo()).sampleField(name, context.y());
    }

    public Object sampleNode(String nodeId, String outputPin, EvalContext context) {
        return column(context.x(), context.z(), context.seed(), context.worldInfo()).sampleNode(nodeId, outputPin, context.y());
    }

    private static Biome biomeValue(Object value) {
        if (value instanceof BiomeChoice choice) return biome(choice.baseBiome(), Biome.PLAINS);
        if (value instanceof Biome biome) return biome;
        if (value instanceof String id) return biome(id, Biome.PLAINS);
        int index = Math.clamp(Math.round(Math.abs(asFloat(value, 0f)) * (BIOMES.size() - 1)), 0, BIOMES.size() - 1);
        return BIOMES.get(index);
    }

    private BlockData blockState(Material material) {
        return materialStates.computeIfAbsent(material, Material::createBlockData).clone();
    }

    private static Object copyValue(Object value) {
        return value instanceof BlockData data ? data.clone() : value;
    }

    private static boolean sameContext(EvalContext left, EvalContext right) {
        return left.x() == right.x() && left.y() == right.y() && left.z() == right.z()
            && left.seed() == right.seed() && left.worldInfo() == right.worldInfo();
    }

    private static float asFloat(Object value, float fallback) {
        if (value instanceof Number number) return number.floatValue();
        return fallback;
    }

    public static Material material(String id, Material fallback) {
        if (id == null || id.isBlank()) return fallback;
        String value = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        Material material = Material.matchMaterial(value.toUpperCase(Locale.ROOT));
        return material != null ? material : fallback;
    }

    public static Biome biome(String id, Biome fallback) {
        if (id == null || id.isBlank()) return fallback;
        String value = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        try {
            return Biome.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    public static String normalizeBiomeId(Object id) {
        if (id == null || String.valueOf(id).isBlank()) {
            return "minecraft:plains";
        }
        String value = String.valueOf(id).toLowerCase(Locale.ROOT);
        return value.contains(":") ? value : "minecraft:" + value;
    }

    private static Map<String, Map<String, PipelineNode>> copyUpstreams(Map<String, Map<String, PipelineNode>> upstreams) {
        Map<String, Map<String, PipelineNode>> copy = new HashMap<>();
        upstreams.forEach((key, value) -> copy.put(key, Map.copyOf(value)));
        return Map.copyOf(copy);
    }

    private static Map<PipelineNode, String> indexNodeIds(Map<String, PipelineNode> nodes) {
        Map<PipelineNode, String> ids = new IdentityHashMap<>();
        nodes.forEach((id, node) -> ids.put(node, id));
        return Collections.unmodifiableMap(ids);
    }

    public final class Column {
        private final EvalContext planeContext;
        private final Evaluation evaluation;
        private Float height;
        private Integer surface;
        private boolean findingHeight;
        private boolean findingSurface;
        private boolean findingGradient;
        private SurfaceContext.Gradient gradient;
        private final Supplier<SurfaceContext.Gradient> surfaceGradient = this::gradient;
        private float currentY;

        private Column(float x, float z, long seed, WorldInfo worldInfo) {
            planeContext = new EvalContext(x, 0f, z, seed, worldInfo);
            evaluation = new Evaluation(this);
        }

        public float height() {
            if (height != null) return height;
            if (findingHeight) throw new IllegalStateException("Recursive Terrain Height");
            findingHeight = true;
            try {
                if (heightOutput != null) {
                    height = asFloat(evaluation.plane().value(heightOutput), 64f);
                } else if (densityOutput == null) {
                    height = 64f;
                } else {
                    int found = seaLevel;
                    for (int y = maximum() - 1; y >= minimum(); y--) {
                        if (asFloat(evaluation.scanAt(y).value(densityOutput), 0f) > 0f) {
                            found = y;
                            break;
                        }
                    }
                    height = (float) found;
                }
                return height;
            } finally {
                findingHeight = false;
            }
        }

        public float density(float y) {
            Frame frame = at(y);
            return densityOutput == null ? (height() - y) / 12f : asFloat(frame.value(densityOutput), 0f);
        }

        public float caveDensity(float y) {
            return caveOutput == null ? 1f : asFloat(at(y).value(caveOutput), 1f);
        }

        public Object sampleField(String name, float y) {
            Frame frame = at(y);
            PipelineNode field = fieldOutputs.get(name);
            if (field != null) return copyValue(frame.value(field));
            return switch (name) {
                case "height" -> height();
                case "density" -> density(y);
                case "cave_density" -> caveDensity(y);
                case "surface_height" -> surfaceHeight();
                case "continentalness" -> continentalnessOutput == null ? 0f : frame.value(continentalnessOutput);
                case "erosion" -> erosionOutput == null ? 0f : frame.value(erosionOutput);
                case "weirdness" -> weirdnessOutput == null ? 0f : frame.value(weirdnessOutput);
                case "depth" -> depthOutput == null ? 0f : frame.value(depthOutput);
                case "temperature" -> temperatureOutput == null ? 0.5f : frame.value(temperatureOutput);
                case "humidity" -> humidityOutput == null ? 0.5f : frame.value(humidityOutput);
                case "biome" -> biomeOutput == null ? "minecraft:plains" : frame.value(biomeOutput);
                case "material" -> terrainBlock(y);
                default -> throw new IllegalArgumentException("Unknown Named Field: " + name);
            };
        }

        public Object sampleNode(String nodeId, String outputPin, float y) {
            PipelineNode node = nodes.get(nodeId);
            if (node == null) throw new IllegalArgumentException("Unknown Terrain Node: " + nodeId);
            Object value = at(y).value(node);
            return copyValue(value instanceof PipelineNode.Outputs outputs ? outputs.output(outputPin) : value);
        }

        public Material block(float y, float height) {
            return blockData(y, height).getMaterial();
        }

        public BlockData blockData(float y, float height) {
            if (!hasSurfaceRules()) return defaultBlockData(y, height);
            Frame frame = at(y);
            PipelineNode output = blockOutput;
            if (!profileSurfaces.isEmpty() && biomeOutput != null) {
                Object biome = frame.value(biomeOutput);
                String id = biome instanceof BiomeChoice choice ? choice.biomeId() : biome instanceof Biome value ? normalizeBiomeId(value.name()) : normalizeBiomeId(biome);
                output = profileSurfaces.getOrDefault(id, output);
            }
            if (output != null) {
                Object value = frame.value(output);
                if (value instanceof SurfaceRule rule) {
                    BlockData data = rule.resolve(context(frame.context, frame));
                    if (data != null) return data;
                    return defaultBlockData(y, height);
                }
                boolean surfaceLayer = densityOutput == null ? y >= height : y >= height - 4;
                if (surfaceLayer) {
                    if (value instanceof BlockData data) return data.clone();
                    if (value instanceof Material material) return blockState(material);
                    if (value instanceof String id) return blockState(material(id, defaultSurfaceBlock(y, height)));
                }
                return blockState(defaultBlock);
            }
            return defaultBlockData(y, height);
        }

        private BlockData defaultBlockData(float y, float height) {
            return blockState(defaultMaterial(y, height));
        }

        public BlockData terrainBlock(float y) {
            int top = surfaceHeight();
            if (y < minimum() || y >= maximum()) return blockState(Material.AIR);
            boolean solid;
            if (densityOutput != null) {
                solid = density(y) > 0f && caveDensity(y) >= -0.38f;
            } else {
                int height = Math.clamp(Math.round(height()), minimum(), maximum() - 1);
                solid = y <= height && (y >= height - 3 || caveDensity(y) >= -0.38f);
            }
            if (solid) return blockData(y, top);
            return blockState(y <= seaLevel && y >= top ? defaultFluid : Material.AIR);
        }

        public void knownSurface(int height) {
            surface = height;
        }

        public int surfaceHeight() {
            if (surface != null) return surface;
            if (findingSurface) throw new IllegalStateException("Recursive Terrain Surface");
            findingSurface = true;
            float savedY = currentY;
            try {
                int top = densityOutput == null ? Math.clamp(Math.round(height()), minimum(), maximum() - 1) : maximum() - 1;
                for (int y = top; y >= minimum(); y--) {
                    Frame frame = evaluation.scanAt(y);
                    if ((densityOutput == null || asFloat(frame.value(densityOutput), 0f) > 0f)
                        && (densityOutput == null && y >= top - 3 || caveOutput == null || asFloat(frame.value(caveOutput), 1f) >= -0.38f)) {
                        surface = y;
                        return y;
                    }
                }
                surface = minimum() - 1;
                return surface;
            } finally {
                currentY = savedY;
                findingSurface = false;
            }
        }

        public SurfaceContext context() {
            return context(currentY);
        }

        public SurfaceContext context(float y) {
            Frame frame = at(y);
            return context(frame.context, frame);
        }

        private SurfaceContext context(EvalContext context, Frame frame) {
            int top = surfaceHeight();
            Object value = biomeOutput == null ? null : frame.value(biomeOutput);
            String biomeId = value instanceof BiomeChoice choice ? choice.biomeId()
                : value instanceof Biome biome ? normalizeBiomeId(biome.name()) : value instanceof String id ? normalizeBiomeId(id) : normalizeBiomeId(biomeValue(value).name());
            return new SurfaceContext(top, top - context.y(),
                defaultFluid.isAir() ? 0f : Math.max(0f, Math.min(seaLevel, maximum() - 1) - top), biomeId, surfaceGradient);
        }

        private SurfaceContext.Gradient gradient() {
            if (gradient != null) return gradient;
            if (findingGradient) throw new IllegalStateException("Recursive Terrain Surface Gradient");
            findingGradient = true;
            try {
                float dx = (neighbor(1, 0) - neighbor(-1, 0)) * 0.5f;
                float dz = (neighbor(0, 1) - neighbor(0, -1)) * 0.5f;
                float slope = (float) Math.sqrt(dx * dx + dz * dz);
                float length = (float) Math.sqrt(dx * dx + 1f + dz * dz);
                gradient = new SurfaceContext.Gradient(slope, -dx / length, 1f / length, -dz / length);
                return gradient;
            } finally {
                findingGradient = false;
            }
        }

        private int neighbor(float dx, float dz) {
            return column(planeContext.x() + dx, planeContext.z() + dz, planeContext.seed(), planeContext.worldInfo()).surfaceHeight();
        }

        private TerrainPipeline owner() {
            return TerrainPipeline.this;
        }

        private int minimum() {
            return planeContext.worldInfo() == null ? -64 : planeContext.worldInfo().getMinHeight();
        }

        private int maximum() {
            return planeContext.worldInfo() == null ? 320 : planeContext.worldInfo().getMaxHeight();
        }

        private Frame at(float y) {
            currentY = y;
            return evaluation.at(new EvalContext(planeContext.x(), y, planeContext.z(), planeContext.seed(), planeContext.worldInfo()));
        }
    }

    private final class Evaluation {
        private final Column column;
        private Frame plane;
        private Frame sample;
        private Frame scan;
        private final List<Frame> resamples = new ArrayList<>();
        private final List<Frame> planes = new ArrayList<>();
        private final List<Column> sampledColumns = new ArrayList<>();
        private int depth;

        private Evaluation(Column column) {
            this.column = column;
        }

        private Frame plane() {
            if (plane == null) plane = new Frame(this, column.planeContext);
            return plane;
        }

        private Column columnAt(EvalContext context) {
            EvalContext target = new EvalContext(context.x(), 0f, context.z(), context.seed(), context.worldInfo());
            if (sameContext(target, column.planeContext)) return column;
            for (Column cached : sampledColumns) {
                if (sameContext(target, cached.planeContext)) return cached;
            }
            Column sampled = TerrainPipeline.this.column(target.x(), target.z(), target.seed(), target.worldInfo());
            if (sampledColumns.size() < 64) sampledColumns.add(sampled);
            return sampled;
        }

        private Frame scanAt(float y) {
            EvalContext plane = column.planeContext;
            EvalContext target = new EvalContext(plane.x(), y, plane.z(), plane.seed(), plane.worldInfo());
            if (y == 0f) return plane();
            if (scan == null) scan = new Frame(this, target);
            else if (!sameContext(target, scan.context)) scan.reset(target);
            return scan;
        }

        private Frame at(EvalContext context) {
            if (sameContext(context, column.planeContext)) return plane();
            if (sample == null) sample = new Frame(this, context);
            else if (!sameContext(context, sample.context)) sample.reset(context);
            return sample;
        }

        private Object resample(PipelineNode node, EvalContext target, Frame current) {
            if (sameContext(target, current.context)) return current.value(node);
            if (sameContext(target, column.planeContext)) return plane().value(node);
            if (target.y() == 0f) {
                for (Frame frame : planes) {
                    if (sameContext(target, frame.context)) return frame.value(node);
                }
                if (planes.size() < 64) {
                    Frame frame = new Frame(this, target);
                    planes.add(frame);
                    return frame.value(node);
                }
            }
            if (depth >= 64) throw new IllegalStateException("Terrain Sampling Recursion Limit Exceeded");
            Frame frame;
            if (depth == resamples.size()) {
                frame = new Frame(this, target);
                resamples.add(frame);
            } else {
                frame = resamples.get(depth);
                if (!sameContext(target, frame.context)) frame.reset(target);
            }
            depth++;
            try {
                return frame.value(node);
            } finally {
                depth--;
            }
        }
    }

    private final class Frame {
        private static final Object ACTIVE = new Object();
        private static final Object EMPTY = new Object();
        private final Evaluation evaluation;
        private final Map<PipelineNode, Object> memo = new IdentityHashMap<>(8);
        private final Map<PipelineNode, MemoizingUpstreamMap> views = new IdentityHashMap<>(8);
        private EvalContext context;

        private Frame(Evaluation evaluation, EvalContext context) {
            this.evaluation = evaluation;
            this.context = context;
        }

        private void reset(EvalContext context) {
            this.context = context;
            memo.clear();
        }

        private Object value(PipelineNode node) {
            if (node == null) return null;
            Object cached = memo.get(node);
            if (cached == ACTIVE) throw new IllegalStateException("Recursive Terrain Field");
            if (cached != null) return cached == EMPTY ? null : cached;
            memo.put(node, ACTIVE);
            try {
                Object value;
                if (node instanceof PipelineNode.Projection projection) {
                    Object source = value(projection.source());
                    value = source instanceof PipelineNode.Outputs outputs ? outputs.output(projection.pin()) : source;
                } else {
                    MemoizingUpstreamMap view = views.computeIfAbsent(node, key -> new MemoizingUpstreamMap(
                        upstreams.getOrDefault(nodeIds.getOrDefault(key, ""), Map.of()), this));
                    value = node.evaluate(context, view);
                }
                memo.put(node, value == null ? EMPTY : value);
                return value;
            } catch (RuntimeException | Error failure) {
                memo.remove(node);
                throw failure;
            }
        }
    }

    private final class MemoizingUpstreamMap extends AbstractMap<String, PipelineNode> {
        private final Map<String, PipelineNode> upstreams;
        private final Frame frame;

        private MemoizingUpstreamMap(Map<String, PipelineNode> upstreams, Frame frame) {
            this.upstreams = upstreams;
            this.frame = frame;
        }

        @Override
        public PipelineNode get(Object key) {
            return upstreams.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return upstreams.containsKey(key);
        }

        @Override
        public Set<Entry<String, PipelineNode>> entrySet() {
            return upstreams.entrySet();
        }

        private Object value(String pin, Object fallback) {
            PipelineNode node = get(pin);
            return node == null ? fallback : frame.value(node);
        }
    }

    public static Object input(Map<String, PipelineNode> upstreams, String pin, Object fallback) {
        if (upstreams instanceof TerrainPipeline.MemoizingUpstreamMap map) return map.value(pin, fallback);
        PipelineNode node = upstreams.get(pin);
        return node == null ? fallback : node.evaluate(new EvalContext(0f, 0f, 0f, 0, null), Map.of());
    }

    public static Object heightInput(Map<String, PipelineNode> upstreams, String pin, Object fallback) {
        if (upstreams instanceof TerrainPipeline.MemoizingUpstreamMap map) {
            PipelineNode node = map.get(pin);
            if (node == null) return fallback;
            EvalContext context = map.frame.context;
            EvalContext target = new EvalContext(context.x(), 0f, context.z(), context.seed(), context.worldInfo());
            return map.frame.evaluation.resample(node, target, map.frame);
        }
        return input(upstreams, pin, fallback);
    }

    public static Object heightInput(Map<String, PipelineNode> upstreams, String pin, EvalContext context, Object fallback) {
        if (upstreams instanceof TerrainPipeline.MemoizingUpstreamMap) return heightInput(upstreams, pin, fallback);
        return sample(upstreams, pin, new EvalContext(context.x(), 0f, context.z(), context.seed(), context.worldInfo()), fallback);
    }

    public static Object sample(Map<String, PipelineNode> upstreams, String pin, EvalContext target, Object fallback) {
        PipelineNode node = upstreams.get(pin);
        if (node == null) return fallback;
        if (upstreams instanceof TerrainPipeline.MemoizingUpstreamMap map) return map.frame.evaluation.resample(node, target, map.frame);
        return node.evaluate(target, Map.of());
    }

    public static Object namedField(Map<String, PipelineNode> upstreams, EvalContext context, String name, Object fallback) {
        if (upstreams instanceof TerrainPipeline.MemoizingUpstreamMap map) {
            TerrainPipeline pipeline = map.frame.evaluation.column.owner();
            PipelineNode node = pipeline.fieldOutputs.get(name);
            if (node == null) throw new IllegalArgumentException("Unknown Named Field: " + name);
            return map.frame.evaluation.resample(node, context, map.frame);
        }
        return fallback;
    }

    public static PlacementRules.Field deferred(Map<String, PipelineNode> upstreams, String pin, Object fallback) {
        PipelineNode node = upstreams.get(pin);
        return node == null ? (pipeline, context) -> fallback : (pipeline, context) -> pipeline.sample(node, context, fallback);
    }

    public static SurfaceContext surfaceContext(Map<String, PipelineNode> upstreams, EvalContext context) {
        if (upstreams instanceof TerrainPipeline.MemoizingUpstreamMap map) {
            Column column = map.frame.evaluation.column;
            EvalContext plane = column.planeContext;
            if (context.x() == plane.x() && context.z() == plane.z() && context.seed() == plane.seed() && context.worldInfo() == plane.worldInfo()) {
                return column.context(context, map.frame);
            }
            Column target = map.frame.evaluation.columnAt(context);
            return target.context(context, target.evaluation.at(context));
        }
        return new SurfaceContext(context.y(), 0f, 0f, 0f, 1f, 0f, 0f, "minecraft:plains");
    }
}
