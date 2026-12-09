package restudio.resync.worldgen.datapack;

import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.contract.WorldGenNodeIdentity;
import restudio.resync.worldgen.data.WorldGenStage;
import restudio.resync.worldgen.pipeline.PipelineValidator;
import restudio.resync.worldgen.registry.WorldGenNodeDefinitions;
import restudio.resync.worldgen.registry.WorldGenNodeRegistry;
import restudio.resync.worldgen.registry.WorldGenNodeDefinition;

import java.util.Map;
import java.util.Set;

public final class VanillaWorldGenValidator {
    private static final Set<String> FEATURE_NODES = Set.of("ore_vein", "vegetation_patch", "liquid_lake", "disk", "boulder", "placed_feature", "scatter", "output_features");
    private static final Set<String> STRUCTURE_NODES = Set.of("structure_placement", "output_structures");
    private static final Set<String> SPAWN_NODES = Set.of("spawn_rule", "output_spawns");

    private VanillaWorldGenValidator() {
    }

    public static void validate(WorldGenProject project) {
        validate(project, false);
    }

    public static void validate(WorldGenProject project, boolean legacyCompatibility) {
        if (project == null) {
            throw new IllegalArgumentException("WorldGen Project Missing");
        }
        if (project.getSettings() == null) throw new IllegalArgumentException("WorldGen settings are required");
        project.getSettings().validate();
        WorldGenNodeRegistry registry = WorldGenNodeRegistry.getInstance();
        if (!registry.hasDefinitions()) WorldGenNodeDefinitions.registerDefaults(registry);
        WorldGenVanillaCatalog catalog = WorldGenVanillaCatalog.forProject(project);
        catalog.requireBlock(project.getSettings().getDefaultBlock());
        catalog.requireBlock(project.getSettings().getDefaultFluid());
        PipelineValidator.validateFields(project, legacyCompatibility, catalog);
        if (project.getBiomeProfiles() != null) {
            for (var profile : project.getBiomeProfiles()) {
                if (profile != null && profile.getSurfaceReference() != null && !profile.getSurfaceReference().isBlank()) {
                    throw new IllegalArgumentException("Biome Profile Surface References Require Hybrid Mode: " + profile.getId());
                }
            }
        }
        for (WorldGenStage stage : WorldGenStage.values()) {
            PipelineValidator.validateStage(project.graph(stage), stage, Set.of(), true, legacyCompatibility, catalog);
            validateExtensions(project.graph(stage), registry, stage, legacyCompatibility);
        }
        requireEmpty(project.getTerrainGraph(), "Terrain", "Choose A Vanilla Terrain Preset In World Settings");
        requireEmpty(project.getSurfaceGraph(), "Surface", "Vanilla Surface Rules Come From The Selected Terrain Preset");
        requireEmpty(project.getCaveGraph(), "Caves", "Vanilla Caves Come From The Selected Terrain Preset");
        validateNodes(project.getFeatureGraph(), FEATURE_NODES, "Features", legacyCompatibility);
        validateNodes(project.getStructureGraph(), STRUCTURE_NODES, "Structures", legacyCompatibility);
        validateNodes(project.getSpawnGraph(), SPAWN_NODES, "Spawns", legacyCompatibility);
        validateFeatureRules(project.getFeatureGraph(), legacyCompatibility);
        validateStructureRules(project.getStructureGraph(), legacyCompatibility);
        validateSpawnRules(project.getSpawnGraph(), legacyCompatibility);
    }

    private static void validateExtensions(WorldGenGraph graph, WorldGenNodeRegistry registry, WorldGenStage stage, boolean legacyCompatibility) {
        if (graph == null) return;
        for (WorldGenNode node : graph.getNodes().values()) {
            String type = WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
            WorldGenNodeDefinition definition = registry.getDefinitionByLocalId(type);
            if ("Fields".equals(definition.getCategory()) || Set.of("surface_height", "surface_depth", "surface_slope", "surface_normal",
                "surface_biome", "fluid_depth", "block_state").contains(type)) {
                throw new IllegalArgumentException(type + " Requires Hybrid Mode In " + stage.name());
            }
        }
    }

    private static void requireEmpty(WorldGenGraph graph, String stage, String action) {
        if (graph != null && graph.getNodes() != null && !graph.getNodes().isEmpty()) {
            throw new IllegalArgumentException(stage + " Graph Isn't Available In Vanilla Mode. " + action);
        }
    }

    private static void validateNodes(WorldGenGraph graph, Set<String> supported, String stage, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            String type = node == null ? "" : WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
            if (node != null && !supported.contains(type)) {
                throw new IllegalArgumentException(type + " Isn't Available In Vanilla " + stage);
            }
        }
    }

    private static void validateFeatureRules(WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            if (node == null || !"scatter".equals(WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility))) {
                continue;
            }
            double count = number(node.getInputValues(), "count", 8);
            double chance = number(node.getInputValues(), "chance", 1);
            if (count < 1 || count != Math.rint(count)) {
                throw new IllegalArgumentException("Vanilla Feature Count Must Be A Whole Number Of At Least 1");
            }
            if (chance <= 0 || chance > 1) {
                throw new IllegalArgumentException("Vanilla Feature Chance Must Be Greater Than 0 And At Most 1");
            }
            double rarity = 1.0 / chance;
            if (Math.abs(rarity - Math.rint(rarity)) > 0.000001) {
                throw new IllegalArgumentException("Vanilla Feature Chance Must Be 1 Divided By A Whole Number");
            }
        }
    }

    private static void validateStructureRules(WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            if (node == null || !"structure_placement".equals(WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility))) {
                continue;
            }
            String anchor = text(node.getInputValues(), "anchor", "surface");
            double yOffset = number(node.getInputValues(), "y_offset", 0);
            if (!"surface".equalsIgnoreCase(anchor) || yOffset != 0) {
                throw new IllegalArgumentException("Vanilla Structures Use Their Game-Defined Terrain Placement And Cannot Apply An Anchor Or Y Offset");
            }
        }
    }

    private static void validateSpawnRules(WorldGenGraph graph, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            if (node == null || !"spawn_rule".equals(WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility))) {
                continue;
            }
            Map<String, Object> values = node.getInputValues();
            boolean nativeRule = text(values, "block_below", "").isBlank()
                && "any".equalsIgnoreCase(text(values, "time", "any"))
                && "any".equalsIgnoreCase(text(values, "weather", "any"))
                && number(values, "min_light", 0) == 0
                && number(values, "max_light", 15) == 15
                && number(values, "min_y", -64) == -64
                && number(values, "max_y", 319) == 319;
            if (!nativeRule) {
                throw new IllegalArgumentException("Vanilla Spawns Support Biome, Category, Weight, And Group Size. Height, Block, Light, Time, And Weather Need Hybrid Mode");
            }
        }
    }

    private static double number(Map<String, Object> values, String key, double fallback) {
        Object value = values == null ? null : values.get(key);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? fallback : Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String text(Map<String, Object> values, String key, String fallback) {
        Object value = values == null ? null : values.get(key);
        return value == null ? fallback : String.valueOf(value);
    }
}
