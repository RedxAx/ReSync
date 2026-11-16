package restudio.resync.worldgen.pipeline;

import restudio.resync.worldgen.contract.WorldGenGenerationMode;
import restudio.resync.worldgen.contract.WorldGenNodeIdentity;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.data.WorldGenStage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class WorldGenGraphDiagnostics {
    private static final int MAX_WARNINGS = 50;
    private static final Set<String> OUTPUTS = Set.of("output_height", "output_density", "output_continentalness", "output_erosion",
        "output_weirdness", "output_depth", "output_temperature", "output_humidity", "output_biome", "output_block", "carve_if",
        "output_features", "output_structures", "output_spawns", "output_field");
    private static final Set<String> BIOME_POLICIES = Set.of("biome_constant", "biome_profile", "biome_select", "biome_blend", "climate_map", "biome_climate_router");
    private static final Set<String> FEATURES = Set.of("ore_vein", "tree_feature", "vegetation_patch", "liquid_lake", "disk", "boulder", "placed_feature");

    private WorldGenGraphDiagnostics() {
    }

    public static void add(WorldGenProject project, boolean legacyCompatibility, WorldGenCompileDiagnostics diagnostics) {
        boolean vanilla = WorldGenGenerationMode.resolve(project.getSettings().getGenerationMode()) == WorldGenGenerationMode.VANILLA;
        diagnostics.setStructurallyValid(true);
        diagnostics.setEvaluationSupported(true);
        diagnostics.setSupportScope(vanilla ? "Vanilla Datapack Validation" : "Hybrid Pipeline Compilation");
        diagnostics.add("project", "info", "Compilation Checks Structure And Supported Evaluation. World Generation Has Not Been Verified");
        Warnings warnings = new Warnings(diagnostics);
        for (WorldGenStage stage : WorldGenStage.values()) {
            if (warnings.full()) break;
            WorldGenGraph graph = project.graph(stage);
            Set<String> extra = stage == WorldGenStage.SURFACE ? surfaceReferences(project, graph) : Set.of();
            inspect(graph, stage.name().toLowerCase(Locale.ROOT), stage, extra, vanilla, legacyCompatibility, warnings);
        }
        for (var entry : project.getFields().entrySet()) {
            if (warnings.full()) break;
            inspect(entry.getValue(), "field:" + entry.getKey(), null, Set.of(), vanilla, legacyCompatibility, warnings);
        }
    }

    private static void inspect(WorldGenGraph graph, String name, WorldGenStage stage, Set<String> extra, boolean vanilla,
                                boolean legacyCompatibility, Warnings warnings) {
        if (graph == null || graph.getNodes().isEmpty()) return;
        Map<String, List<String>> incoming = new HashMap<>();
        for (var connection : graph.getConnections()) {
            incoming.computeIfAbsent(connection.getTargetNodeId(), key -> new ArrayList<>()).add(connection.getSourceNodeId());
        }
        Set<String> roots = new HashSet<>(extra);
        boolean output = false;
        for (var entry : graph.getNodes().entrySet()) {
            String type = type(entry.getValue(), legacyCompatibility);
            if (OUTPUTS.contains(type)) {
                output = true;
                roots.add(entry.getKey());
            }
            if (stage == WorldGenStage.BIOME && BIOME_POLICIES.contains(type)) roots.add(entry.getKey());
            if (Boolean.TRUE.equals(entry.getValue().getInputValues().get("override_vanilla"))
                && Set.of("scatter", "poisson_scatter", "structure_placement", "spawn_rule").contains(type)) roots.add(entry.getKey());
        }
        boolean implicit = !output && (stage == WorldGenStage.SPAWN || vanilla && (stage == WorldGenStage.FEATURE || stage == WorldGenStage.STRUCTURE));
        if (implicit) {
            boolean placements = stage == WorldGenStage.FEATURE && graph.getNodes().values().stream()
                .anyMatch(node -> Set.of("scatter", "poisson_scatter").contains(type(node, legacyCompatibility)));
            for (var entry : graph.getNodes().entrySet()) {
                String type = type(entry.getValue(), legacyCompatibility);
                if (stage == WorldGenStage.SPAWN && type.equals("spawn_rule")
                    || stage == WorldGenStage.STRUCTURE && type.equals("structure_placement")
                    || stage == WorldGenStage.FEATURE && (placements ? Set.of("scatter", "poisson_scatter").contains(type) : FEATURES.contains(type))) {
                    roots.add(entry.getKey());
                }
            }
        }
        if (vanilla && stage == WorldGenStage.BIOME) roots.addAll(graph.getNodes().keySet());
        if (!output && !implicit && !(vanilla && stage == WorldGenStage.BIOME) && extra.isEmpty()) {
            warnings.add(name, "Graph Has No Output. Connect The Intended Result To A Stage Output");
        }
        Set<String> active = new HashSet<>(roots);
        ArrayDeque<String> pending = new ArrayDeque<>(roots);
        while (!pending.isEmpty()) {
            for (String source : incoming.getOrDefault(pending.removeFirst(), List.of())) {
                if (active.add(source)) pending.addLast(source);
            }
        }
        for (var entry : graph.getNodes().entrySet()) {
            if (warnings.full()) break;
            if (!active.contains(entry.getKey())) {
                warnings.add(name, "Node " + label(entry.getKey()) + " Does Not Feed A Graph Output Or Active Policy");
            }
        }
    }

    private static Set<String> surfaceReferences(WorldGenProject project, WorldGenGraph graph) {
        if (graph == null || project.getBiomeProfiles() == null) return Set.of();
        Set<String> references = new HashSet<>();
        for (var profile : project.getBiomeProfiles()) {
            if (profile == null) continue;
            String reference = profile.getSurfaceReference();
            if (reference == null || reference.isBlank()) continue;
            if (graph.getNodes().containsKey(reference)) references.add(reference);
            else if (reference.startsWith("surface:") && graph.getNodes().containsKey(reference.substring(8))) references.add(reference.substring(8));
        }
        return references;
    }

    private static String type(WorldGenNode node, boolean legacyCompatibility) {
        return WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
    }

    private static String label(String value) {
        return value.length() <= 128 ? value : value.substring(0, 125) + "...";
    }

    private static final class Warnings {
        private final WorldGenCompileDiagnostics diagnostics;
        private int count;

        private Warnings(WorldGenCompileDiagnostics diagnostics) {
            this.diagnostics = diagnostics;
        }

        private boolean full() {
            return count >= MAX_WARNINGS;
        }

        private void add(String stage, String message) {
            if (full()) return;
            diagnostics.add(stage, "warning", message);
            count++;
        }
    }
}
