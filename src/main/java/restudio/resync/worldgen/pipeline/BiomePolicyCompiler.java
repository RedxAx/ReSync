package restudio.resync.worldgen.pipeline;

import restudio.resync.worldgen.data.WorldGenBiomeProfile;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.data.WorldGenProjectSettings;
import restudio.resync.worldgen.data.WorldGenSpawnRule;
import restudio.resync.worldgen.contract.WorldGenNodeIdentity;
import restudio.resync.worldgen.runtime.PlacementRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public final class BiomePolicyCompiler {
    public record Result(CompiledBiomePolicy policy, List<WorldGenSpawnRule> spawnRules) {
    }

    private BiomePolicyCompiler() {
    }

    public static Result compile(WorldGenProject project) {
        return compile(project, false);
    }

    public static Result compile(WorldGenProject project, boolean legacyCompatibility) {
        return compile(project, legacyCompatibility, node -> PlacementRules.literals(node.getInputValues()));
    }

    public static Result compile(WorldGenProject project, boolean legacyCompatibility, Function<WorldGenNode, PlacementRules> placementRules) {
        WorldGenProjectSettings settings = project.getSettings();
        Map<String, Boolean> featureOverrides = new HashMap<>(settings == null ? Map.of() : settings.getBiomeVanillaFeatureOverrides());
        Map<String, Boolean> structureOverrides = new HashMap<>();
        Map<String, Boolean> spawnOverrides = new HashMap<>();
        List<WorldGenSpawnRule> spawnRules = new ArrayList<>();
        collectProfilePolicies(project, featureOverrides, structureOverrides, spawnOverrides, spawnRules);
        collectNodePolicies(project.getBiomeGraph(), featureOverrides, structureOverrides, spawnOverrides, legacyCompatibility);
        collectSpawnRules(project.getSpawnGraph(), spawnRules, legacyCompatibility, placementRules);
        boolean defaultFeatures = collectOverridePolicies(project.getFeatureGraph(), "scatter", "poisson_scatter", featureOverrides,
            settings == null || settings.isVanillaFeaturesEnabled(), legacyCompatibility);
        boolean defaultStructures = collectOverridePolicies(project.getStructureGraph(), "structure_placement", null, structureOverrides,
            settings == null || settings.isVanillaStructuresEnabled(), legacyCompatibility);
        boolean defaultSpawns = collectOverridePolicies(project.getSpawnGraph(), "spawn_rule", null, spawnOverrides,
            settings == null || settings.isVanillaSpawnsEnabled(), legacyCompatibility);
        return new Result(new CompiledBiomePolicy(
            defaultFeatures,
            defaultStructures,
            defaultSpawns,
            featureOverrides, structureOverrides, spawnOverrides), spawnRules);
    }

    private static void collectProfilePolicies(WorldGenProject project, Map<String, Boolean> featureOverrides, Map<String, Boolean> structureOverrides,
                                               Map<String, Boolean> spawnOverrides, List<WorldGenSpawnRule> spawnRules) {
        if (project == null || project.getBiomeProfiles() == null) {
            return;
        }
        for (WorldGenBiomeProfile profile : project.getBiomeProfiles()) {
            if (profile == null || profile.getId() == null || profile.getId().isBlank()) {
                continue;
            }
            featureOverrides.put(profile.getId(), profile.isKeepVanillaFeatures());
            structureOverrides.put(profile.getId(), profile.isKeepVanillaStructures());
            spawnOverrides.put(profile.getId(), profile.isKeepVanillaSpawns());
            if (profile.getVanillaBaseBiome() != null && !profile.getVanillaBaseBiome().isBlank()) {
                featureOverrides.put(profile.getVanillaBaseBiome(), profile.isKeepVanillaFeatures());
                structureOverrides.put(profile.getVanillaBaseBiome(), profile.isKeepVanillaStructures());
                spawnOverrides.put(profile.getVanillaBaseBiome(), profile.isKeepVanillaSpawns());
            }
            if (profile.getSpawnRules() != null) {
                for (WorldGenSpawnRule source : profile.getSpawnRules()) {
                    if (source == null) continue;
                    WorldGenSpawnRule rule = new WorldGenSpawnRule(source);
                    if (rule.getBiomeFilters().isEmpty()) rule.setBiomeFilters(List.of(TerrainPipeline.normalizeBiomeId(profile.getId())));
                    spawnRules.add(rule);
                }
            }
        }
    }

    private static void collectNodePolicies(WorldGenGraph graph, Map<String, Boolean> featureOverrides, Map<String, Boolean> structureOverrides,
                                            Map<String, Boolean> spawnOverrides, boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        for (WorldGenNode node : graph.getNodes().values()) {
            if (node == null || node.getInputValues() == null) {
                continue;
            }
            List<String> ids = new ArrayList<>();
            addPolicyId(ids, node.getInputValues().get("biome"));
            addPolicyId(ids, node.getInputValues().get("true_biome"));
            addPolicyId(ids, node.getInputValues().get("false_biome"));
            addPolicyId(ids, node.getInputValues().get("profile"));
            String type = localType(node, legacyCompatibility);
            if ("climate_map".equals(type) || "biome_climate_router".equals(type)) {
                ids.addAll(List.of("minecraft:snowy_plains", "minecraft:desert", "minecraft:forest", "minecraft:savanna", "minecraft:plains"));
            }
            for (String biomeId : ids) {
                if (node.getInputValues().containsKey("keep_vanilla_features")) {
                    featureOverrides.put(biomeId, booleanValue(node.getInputValues().get("keep_vanilla_features"), false));
                }
                if (node.getInputValues().containsKey("keep_vanilla_structures")) {
                    structureOverrides.put(biomeId, booleanValue(node.getInputValues().get("keep_vanilla_structures"), false));
                }
                if (node.getInputValues().containsKey("keep_vanilla_spawns")) {
                    spawnOverrides.put(biomeId, booleanValue(node.getInputValues().get("keep_vanilla_spawns"), false));
                }
            }
            if (booleanValue(node.getInputValues().get("keep_vanilla_features"), false)) {
                featureOverrides.put(TerrainPipeline.ANY_POLICY_KEY, true);
            }
            if (booleanValue(node.getInputValues().get("keep_vanilla_structures"), false)) {
                structureOverrides.put(TerrainPipeline.ANY_POLICY_KEY, true);
            }
            if (booleanValue(node.getInputValues().get("keep_vanilla_spawns"), false)) {
                spawnOverrides.put(TerrainPipeline.ANY_POLICY_KEY, true);
            }
        }
    }

    private static void collectSpawnRules(WorldGenGraph graph, List<WorldGenSpawnRule> spawnRules, boolean legacyCompatibility, Function<WorldGenNode, PlacementRules> placementRules) {
        if (graph == null || graph.getNodes() == null) {
            return;
        }
        Set<String> active = activeNodes(graph, "output_spawns", legacyCompatibility);
        for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
            WorldGenNode node = entry.getValue();
            if (node == null || !active.contains(entry.getKey()) || !"spawn_rule".equals(localType(node, legacyCompatibility))) {
                continue;
            }
            WorldGenSpawnRule rule = new WorldGenSpawnRule();
            rule.setEntityType(String.valueOf(node.getInputValues().getOrDefault("entity", "minecraft:zombie")));
            rule.setWeight(Math.round(number(node.getInputValues().get("weight"), 10f)));
            rule.setMinGroup(Math.round(number(node.getInputValues().get("min_group"), 1f)));
            rule.setMaxGroup(Math.round(number(node.getInputValues().get("max_group"), 4f)));
            rule.setCategory(String.valueOf(node.getInputValues().getOrDefault("category", "monster")));
            String biome = String.valueOf(node.getInputValues().getOrDefault("biome", "")).trim();
            rule.setBiomeFilters(biome.isBlank() ? List.of() : List.of(biome));
            rule.setMinY(Math.round(number(node.getInputValues().get("min_y"), -64f)));
            rule.setMaxY(Math.round(number(node.getInputValues().get("max_y"), 319f)));
            rule.setBlockBelow(String.valueOf(node.getInputValues().getOrDefault("block_below", "")));
            rule.setMinLight(Math.round(number(node.getInputValues().get("min_light"), 0f)));
            rule.setMaxLight(Math.round(number(node.getInputValues().get("max_light"), 15f)));
            rule.setTime(String.valueOf(node.getInputValues().getOrDefault("time", "any")));
            rule.setWeather(String.valueOf(node.getInputValues().getOrDefault("weather", "any")));
            rule.setPlacementRules(placementRules.apply(node));
            spawnRules.add(rule);
        }
    }

    private static boolean collectOverridePolicies(WorldGenGraph graph, String firstType, String secondType, Map<String, Boolean> overrides, boolean defaultValue,
                                                   boolean legacyCompatibility) {
        if (graph == null || graph.getNodes() == null) {
            return defaultValue;
        }
        boolean result = defaultValue;
        String outputType = "structure_placement".equals(firstType) ? "output_structures" : "spawn_rule".equals(firstType) ? "output_spawns" : "output_features";
        Set<String> active = activeNodes(graph, outputType, legacyCompatibility);
        for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
            WorldGenNode node = entry.getValue();
            String type = node == null ? "" : localType(node, legacyCompatibility);
            if (node == null || !active.contains(entry.getKey()) || !firstType.equals(type) && (secondType == null || !secondType.equals(type))
                || !booleanValue(node.getInputValues().get("override_vanilla"), false)) {
                continue;
            }
            String biome = String.valueOf(node.getInputValues().getOrDefault("biome", "")).trim();
            if (biome.isBlank()) {
                result = false;
            } else {
                overrides.put(biome, false);
            }
        }
        return result;
    }

    private static Set<String> activeNodes(WorldGenGraph graph, String outputType, boolean legacyCompatibility) {
        Set<String> active = new LinkedHashSet<>();
        List<String> pending = new ArrayList<>();
        graph.getNodes().forEach((id, node) -> {
            if (node != null && outputType.equals(localType(node, legacyCompatibility))) {
                active.add(id);
                pending.add(id);
            }
        });
        if (pending.isEmpty()) {
            return new LinkedHashSet<>(graph.getNodes().keySet());
        }
        for (int index = 0; index < pending.size(); index++) {
            String target = pending.get(index);
            for (WorldGenConnection connection : graph.getConnections()) {
                if (target.equals(connection.getTargetNodeId()) && active.add(connection.getSourceNodeId())) {
                    pending.add(connection.getSourceNodeId());
                }
            }
        }
        return active;
    }

    private static String localType(WorldGenNode node, boolean legacyCompatibility) {
        try {
            return WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
        } catch (RuntimeException exception) {
            throw new CompilationException(exception.getMessage());
        }
    }

    private static void addPolicyId(List<String> ids, Object value) {
        if (value == null) {
            return;
        }
        String id = String.valueOf(value);
        if (!id.isBlank()) {
            ids.add(id);
        }
    }

    private static boolean booleanValue(Object value, boolean fallback) {
        if (value instanceof Boolean bool) return bool;
        if (value == null) return fallback;
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static float number(Object value, float fallback) {
        if (value instanceof Number number) return number.floatValue();
        if (value == null) return fallback;
        try {
            return Float.parseFloat(String.valueOf(value));
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
