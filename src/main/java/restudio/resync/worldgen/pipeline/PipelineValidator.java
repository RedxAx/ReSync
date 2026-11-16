package restudio.resync.worldgen.pipeline;

import org.bukkit.Bukkit;
import restudio.flow.data.FlowDataType;
import restudio.resync.flow.identity.PinId;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenStage;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.datapack.WorldGenVanillaCatalog;
import restudio.resync.worldgen.registry.WorldGenNodeDefinition;
import restudio.resync.worldgen.registry.WorldGenNodeRegistry;
import restudio.resync.worldgen.contract.WorldGenNodeIdentity;
import restudio.resync.worldgen.contract.WorldGenGenerationMode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class PipelineValidator {
    public static final int MAX_FIELDS = 256;
    public static final int MAX_FIELD_NODES = 4096;
    public static final int MAX_FIELD_CONNECTIONS = 16384;
    public static final int MAX_TOTAL_FIELD_NODES = 16384;
    public static final int MAX_FIELD_DEPTH = 64;
    public static final String FIELD_NAME_PATTERN = "[a-z][a-z0-9_]{0,63}";
    private static final Set<String> SURFACE_CONTEXT_NODES = Set.of("surface_height", "surface_depth", "surface_slope", "surface_normal",
        "fluid_depth", "surface_biome", "biome_filter", "slope_mask", "beach_rule", "underwater_rule", "snow_rule");

    private PipelineValidator() {
    }

    public static void validateFields(WorldGenProject project, boolean legacyCompatibility, WorldGenVanillaCatalog catalog) {
        if (project == null) throw new CompilationException("Project Missing");
        Map<String, WorldGenGraph> fields = project.getFields();
        if (fields == null) throw new CompilationException("Fields Missing");
        if (fields.size() > MAX_FIELDS) throw new CompilationException("Too Many Named Fields. Maximum " + MAX_FIELDS);
        WorldGenNodeRegistry registry = WorldGenNodeRegistry.getInstance();
        Map<String, Set<String>> dependencies = new HashMap<>();
        Map<String, Boolean> surfaceFields = new HashMap<>();
        int nodeCount = 0;
        for (var entry : fields.entrySet()) {
            String name = entry.getKey();
            if (name == null || !name.matches(FIELD_NAME_PATTERN)) throw new CompilationException("Invalid Field Name " + name);
            WorldGenGraph graph = entry.getValue();
            validateGraphShape(graph);
            nodeCount += graph.getNodes().size();
            if (graph.getNodes().size() > MAX_FIELD_NODES || graph.getConnections().size() > MAX_FIELD_CONNECTIONS
                || nodeCount > MAX_TOTAL_FIELD_NODES) throw new CompilationException("Field Graph Limit Exceeded " + name);
            graph.rebuildIndices();
            validateDefinitions(graph, registry, legacyCompatibility, catalog);
            validateTypes(graph, registry, legacyCompatibility);
            validateDag(graph);
            validateSingleInputConnections(graph);
            int outputs = 0;
            for (WorldGenNode node : graph.getNodes().values()) {
                String type = localType(node, legacyCompatibility);
                if ("output_field".equals(type)) {
                    outputs++;
                    continue;
                }
                WorldGenNodeDefinition definition = registry.getDefinitionByLocalId(type);
                if (type.startsWith("output_") || "carve_if".equals(type) || definition.getOutputs().isEmpty()
                    || definition.getOutputs().stream().noneMatch(pin -> FlowDataType.NUMBER.isAssignableFrom(pin.dataType())
                        || FlowDataType.BOOLEAN.equals(pin.dataType()) || FlowDataType.BIOME.equals(pin.dataType()) || FlowDataType.BLOCK.equals(pin.dataType()))) {
                    throw new CompilationException("Field " + name + " Unsupported Node " + type);
                }
            }
            if (outputs != 1) throw new CompilationException("Field " + name + " Requires One Output Field");
            dependencies.put(name, fieldReferences(graph, fields, legacyCompatibility));
            surfaceFields.put(name, graph.getNodes().values().stream().anyMatch(node -> SURFACE_CONTEXT_NODES.contains(localType(node, legacyCompatibility))));
        }
        Map<String, Integer> depths = new HashMap<>();
        for (String name : fields.keySet()) validateFieldDepth(name, dependencies, depths, new HashSet<>());
        Map<String, Boolean> capabilities = new HashMap<>();
        for (String name : fields.keySet()) requiresSurface(name, dependencies, surfaceFields, capabilities);
        for (WorldGenStage stage : WorldGenStage.values()) {
            WorldGenGraph graph = project.graph(stage);
            if (graph == null) continue;
            validateGraphShape(graph);
            Set<String> references = fieldReferences(graph, fields, legacyCompatibility);
            if (!allowsSurfaceContext(stage)) {
                for (String name : references) {
                    if (capabilities.get(name)) throw new CompilationException(stage.name() + " Named Field " + name + " Requires Surface Context");
                }
                validateSurfaceContext(graph, stage, legacyCompatibility);
            }
            for (WorldGenNode node : graph.getNodes().values()) {
                if ("output_field".equals(localType(node, legacyCompatibility))) {
                    throw new CompilationException(stage.name() + " Output Field Belongs In Fields");
                }
            }
        }
        validateSurfaceReferences(project, registry, legacyCompatibility);
    }

    private static boolean requiresSurface(String name, Map<String, Set<String>> dependencies, Map<String, Boolean> direct, Map<String, Boolean> capabilities) {
        Boolean known = capabilities.get(name);
        if (known != null) return known;
        boolean required = direct.get(name);
        for (String dependency : dependencies.getOrDefault(name, Set.of())) {
            required |= requiresSurface(dependency, dependencies, direct, capabilities);
        }
        capabilities.put(name, required);
        return required;
    }

    private static boolean allowsSurfaceContext(WorldGenStage stage) {
        return stage == WorldGenStage.SURFACE || stage == WorldGenStage.FEATURE || stage == WorldGenStage.STRUCTURE || stage == WorldGenStage.SPAWN;
    }

    private static void validateSurfaceContext(WorldGenGraph graph, WorldGenStage stage, boolean legacyCompatibility) {
        if (allowsSurfaceContext(stage)) return;
        for (WorldGenNode node : graph.getNodes().values()) {
            if (SURFACE_CONTEXT_NODES.contains(localType(node, legacyCompatibility))) {
                throw new CompilationException(stage.name() + " Node " + node.getType() + " Requires Surface Context");
            }
        }
    }

    private static void validateSurfaceReferences(WorldGenProject project, WorldGenNodeRegistry registry, boolean legacyCompatibility) {
        if (project.getSettings() != null && WorldGenGenerationMode.VANILLA.id().equals(project.getSettings().getGenerationMode())) return;
        if (project.getBiomeProfiles() == null) return;
        WorldGenGraph surface = project.getSurfaceGraph();
        for (var profile : project.getBiomeProfiles()) {
            if (profile == null || profile.getSurfaceReference() == null || profile.getSurfaceReference().isBlank()) continue;
            String reference = profile.getSurfaceReference();
            String local = reference;
            if (surface != null && !surface.getNodes().containsKey(local) && reference.startsWith("surface:")) local = reference.substring(8);
            WorldGenNode node = surface == null ? null : surface.getNodes().get(local);
            if (node == null) throw new CompilationException("Biome Profile " + profile.getId() + " Surface Reference Missing " + reference);
            WorldGenNodeDefinition definition = registry.getDefinitionByLocalId(localType(node, legacyCompatibility));
            if (definition == null || definition.getOutputs().stream().filter(pin -> FlowDataType.BLOCK.equals(pin.dataType())).count() != 1) {
                throw new CompilationException("Biome Profile " + profile.getId() + " Surface Reference Requires One Block Output " + reference);
            }
        }
    }

    private static Set<String> fieldReferences(WorldGenGraph graph, Map<String, WorldGenGraph> fields, boolean legacyCompatibility) {
        Set<String> references = new HashSet<>();
        Set<String> connectedNames = new HashSet<>();
        for (WorldGenConnection connection : graph.getConnections()) {
            if ("name".equals(connection.getTargetPin())) connectedNames.add(connection.getTargetNodeId());
        }
        for (var entry : graph.getNodes().entrySet()) {
            WorldGenNode node = entry.getValue();
            if (!"named_field".equals(localType(node, legacyCompatibility))) continue;
            Object value = node.getInputValues() == null ? null : node.getInputValues().getOrDefault("name", "terrain");
            if (!(value instanceof String name) || !name.matches(FIELD_NAME_PATTERN)) {
                throw new CompilationException("Node " + entry.getKey() + " Requires A Literal Field Name");
            }
            if (connectedNames.contains(entry.getKey())) {
                throw new CompilationException("Node " + entry.getKey() + " Requires A Literal Field Name");
            }
            if (!fields.containsKey(name)) throw new CompilationException("Named Field Missing " + name);
            references.add(name);
        }
        return references;
    }

    private static int validateFieldDepth(String name, Map<String, Set<String>> dependencies, Map<String, Integer> depths, Set<String> active) {
        Integer known = depths.get(name);
        if (known != null) return known;
        if (!active.add(name)) throw new CompilationException("Field Cycle Detected " + name);
        if (active.size() > MAX_FIELD_DEPTH) throw new CompilationException("Field Reference Depth Exceeded " + MAX_FIELD_DEPTH);
        int depth = 1;
        for (String dependency : dependencies.getOrDefault(name, Set.of())) {
            depth = Math.max(depth, 1 + validateFieldDepth(dependency, dependencies, depths, active));
        }
        if (depth > MAX_FIELD_DEPTH) throw new CompilationException("Field Reference Depth Exceeded " + MAX_FIELD_DEPTH);
        active.remove(name);
        depths.put(name, depth);
        return depth;
    }

    private static void validateGraphShape(WorldGenGraph graph) {
        if (graph == null) throw new CompilationException("Field Graph Missing");
        if (graph.getNodes() == null || graph.getConnections() == null) throw new CompilationException("Graph Content Missing");
        if (graph.getNodes().entrySet().stream().anyMatch(entry -> entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null)) {
            throw new CompilationException("Node Missing");
        }
        if (graph.getConnections().stream().anyMatch(connection -> connection == null)) throw new CompilationException("Connection Missing");
    }

    static void validateTerrainStage(WorldGenGraph graph) {
        validateTerrainStage(graph, false);
    }

    static void validateTerrainStage(WorldGenGraph graph, boolean legacyCompatibility) {
        validateTerrainStage(graph, legacyCompatibility, WorldGenVanillaCatalog.forProject(null));
    }

    static void validateTerrainStage(WorldGenGraph graph, boolean legacyCompatibility, WorldGenVanillaCatalog catalog) {
        validateStage(graph, WorldGenStage.TERRAIN, Set.of(), false, legacyCompatibility, catalog);
        boolean hasTerrainOutput = graph.getNodes().values().stream().anyMatch(node -> "output_height".equals(localType(node, legacyCompatibility)) || "output_density".equals(localType(node, legacyCompatibility)));
        if (!hasTerrainOutput) throw new CompilationException("TERRAIN Output Missing");
    }

    static void validateStage(WorldGenGraph graph, WorldGenStage stage, Set<String> requiredOutputs, boolean allowEmpty) {
        validateStage(graph, stage, requiredOutputs, allowEmpty, false);
    }

    public static void validateStage(WorldGenGraph graph, WorldGenStage stage, Set<String> requiredOutputs, boolean allowEmpty,
                              boolean legacyCompatibility) {
        validateStage(graph, stage, requiredOutputs, allowEmpty, legacyCompatibility, WorldGenVanillaCatalog.forProject(null));
    }

    public static void validateStage(WorldGenGraph graph, WorldGenStage stage, Set<String> requiredOutputs, boolean allowEmpty,
                                     boolean legacyCompatibility, WorldGenVanillaCatalog catalog) {
        if (graph == null) {
            if (allowEmpty) return;
            throw new CompilationException(stage.name() + " Graph Missing");
        }
        validateGraphShape(graph);
        if (allowEmpty && graph.getNodes().isEmpty()) {
            return;
        }
        WorldGenNodeRegistry registry = WorldGenNodeRegistry.getInstance();
        graph.rebuildIndices();
        validateDefinitions(graph, registry, legacyCompatibility, catalog);
        validateTypes(graph, registry, legacyCompatibility);
        validateDag(graph);
        validateSingleInputConnections(graph);
        validateSingleOutputs(graph, stage, legacyCompatibility);
        validateSurfaceContext(graph, stage, legacyCompatibility);
        for (String requiredOutput : requiredOutputs) {
            boolean found = graph.getNodes().values().stream().anyMatch(node -> requiredOutput.equals(localType(node, legacyCompatibility)));
            if (!found) throw new CompilationException(stage.name() + " Output Missing");
        }
    }

    static void validateDag(WorldGenGraph graph) {
        Map<String, Integer> incoming = new HashMap<>();
        Map<String, List<String>> outgoing = new HashMap<>();
        graph.getNodes().keySet().forEach(id -> incoming.put(id, 0));
        for (WorldGenConnection connection : graph.getConnections()) {
            incoming.compute(connection.getTargetNodeId(), (key, value) -> value == null ? 1 : value + 1);
            outgoing.computeIfAbsent(connection.getSourceNodeId(), key -> new ArrayList<>()).add(connection.getTargetNodeId());
        }
        ArrayDeque<String> queue = new ArrayDeque<>();
        incoming.forEach((id, count) -> {
            if (count == 0) queue.add(id);
        });
        int visited = 0;
        while (!queue.isEmpty()) {
            String nodeId = queue.removeFirst();
            visited++;
            for (String target : outgoing.getOrDefault(nodeId, List.of())) {
                int count = incoming.compute(target, (key, value) -> value == null ? 0 : value - 1);
                if (count == 0) queue.add(target);
            }
        }
        if (visited != graph.getNodes().size()) throw new CompilationException("Cycle Detected");
    }

    static void validateTypes(WorldGenGraph graph, WorldGenNodeRegistry registry) {
        validateTypes(graph, registry, false);
    }

    static void validateTypes(WorldGenGraph graph, WorldGenNodeRegistry registry, boolean legacyCompatibility) {
        for (WorldGenConnection connection : graph.getConnections()) {
            if (connection == null) throw new CompilationException("Connection Missing");
            WorldGenNode sourceNode = graph.getNodes().get(connection.getSourceNodeId());
            WorldGenNode targetNode = graph.getNodes().get(connection.getTargetNodeId());
            if (sourceNode == null) throw new CompilationException("Connection Source Node Missing " + connection.getSourceNodeId());
            if (targetNode == null) throw new CompilationException("Connection Target Node Missing " + connection.getTargetNodeId());
            WorldGenNodeDefinition sourceDefinition = registry.getDefinitionByLocalId(localType(sourceNode, legacyCompatibility));
            WorldGenNodeDefinition targetDefinition = registry.getDefinitionByLocalId(localType(targetNode, legacyCompatibility));
            if (sourceDefinition == null || targetDefinition == null) throw new CompilationException("Node Definition Missing");
            if (connection.getSourcePin() == null || connection.getSourcePin().isBlank()
                || connection.getTargetPin() == null || connection.getTargetPin().isBlank()) throw new CompilationException("Pin Definition Missing");
            WorldGenNodeDefinition.PinDefinition sourcePin = sourceDefinition.output(PinId.of(connection.getSourcePin()));
            WorldGenNodeDefinition.PinDefinition targetPin = targetDefinition.input(PinId.of(connection.getTargetPin()));
            if (sourcePin == null || targetPin == null) throw new CompilationException("Pin Definition Missing");
            String targetType = localType(targetNode, legacyCompatibility);
            String targetId = targetPin.id().value();
            if (Boolean.TRUE.equals(targetPin.constraints().get("literalOnly"))
                || "override_vanilla".equals(targetId) || targetId.startsWith("keep_vanilla_")
                || ("block_state".equals(targetType) && "block".equals(targetId))
                || ("output_block".equals(targetType) && "y".equals(targetId))) {
                throw new CompilationException("Node " + connection.getTargetNodeId() + " Input " + connection.getTargetPin() + " Requires A Literal Value");
            }
            if (!sourcePin.dataType().equals(targetPin.dataType())) throw new CompilationException("Type Mismatch");
        }
    }

    static void validateDefinitions(WorldGenGraph graph, WorldGenNodeRegistry registry, boolean legacyCompatibility,
                                            WorldGenVanillaCatalog catalog) {
        for (Map.Entry<String, WorldGenNode> entry : graph.getNodes().entrySet()) {
            WorldGenNode node = entry.getValue();
            WorldGenNodeDefinition definition = node == null ? null : registry.getDefinitionByLocalId(localType(node, legacyCompatibility));
            if (definition == null) throw new CompilationException("Unsupported Node " + (node == null ? entry.getKey() : node.getType()));
            if (node.getInputValues() == null) throw new CompilationException("Input Values Missing For Node " + entry.getKey());
            String type = localType(node, legacyCompatibility);
            if ("block_state".equals(type)) {
                Object state = node.getInputValues().getOrDefault("block", "minecraft:stone");
                if (!(state instanceof String id) || id.isBlank()) throw new CompilationException("Block State Requires A Literal Block State");
                validateBlockState(id, catalog);
            }
            if ("output_block".equals(type)) {
                Object y = node.getInputValues().getOrDefault("y", 0f);
                if (!(y instanceof Number number) || number.doubleValue() != 0d) {
                    throw new CompilationException("Output Block Supports Y Zero Only. Vertical Placement Requires A Placement Stage");
                }
            }
            for (WorldGenNodeDefinition.PinDefinition pin : definition.getInputs()) {
                if (!node.getInputValues().containsKey(pin.name())) continue;
                Object value = node.getInputValues().get(pin.name());
                if (FlowDataType.NUMBER.isAssignableFrom(pin.dataType())
                    && (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()))) {
                    throw new CompilationException("Node " + entry.getKey() + " input " + pin.id().value() + " requires a finite number");
                }
                if (FlowDataType.BOOLEAN.equals(pin.dataType()) && !(value instanceof Boolean)) {
                    throw new CompilationException("Node " + entry.getKey() + " input " + pin.id().value() + " requires a boolean");
                }
                if (FlowDataType.BLOCK.equals(pin.dataType()) || FlowDataType.BIOME.equals(pin.dataType())) {
                    if (value == null && pin.defaultValue() == null) continue;
                    if (!(value instanceof String id)) {
                        throw new CompilationException("Node " + entry.getKey() + " input " + pin.id().value() + " requires a resource ID");
                    }
                    if (id.isBlank()) continue;
                    try {
                        if (FlowDataType.BLOCK.equals(pin.dataType())) {
                            if ("Surface".equals(definition.getCategory()) || "block_state".equals(type)
                                || type.equals("select_block") || type.equals("select_surface")
                                || type.equals("ordered_rules_block") || type.equals("ordered_rules_surface")) validateBlockState(id, catalog);
                            else catalog.requireBlock(id);
                        }
                        else catalog.requireBiome(id);
                    } catch (IllegalArgumentException exception) {
                        throw new CompilationException("Node " + entry.getKey() + " input " + pin.id().value() + ". " + exception.getMessage());
                    }
                }
            }
        }
    }

    private static void validateBlockState(String id, WorldGenVanillaCatalog catalog) {
        String state = id.strip().toLowerCase(Locale.ROOT);
        int properties = state.indexOf('[');
        catalog.requireBlock(properties < 0 ? state : state.substring(0, properties));
        if (properties >= 0) {
            try {
                Bukkit.createBlockData(state);
            } catch (IllegalArgumentException exception) {
                throw new CompilationException("Invalid Surface Block State: " + id);
            }
        }
    }

    private static void validateSingleInputConnections(WorldGenGraph graph) {
        Set<String> targets = new HashSet<>();
        for (WorldGenConnection connection : graph.getConnections()) {
            String target = connection.getTargetNodeId() + ":" + connection.getTargetPin();
            if (!targets.add(target)) throw new CompilationException("Duplicate Input Connection " + target);
        }
    }

    private static void validateSingleOutputs(WorldGenGraph graph, WorldGenStage stage, boolean legacyCompatibility) {
        Set<String> outputTypes = switch (stage) {
            case TERRAIN -> Set.of("output_height", "output_density", "output_continentalness", "output_erosion", "output_weirdness", "output_depth", "output_temperature", "output_humidity");
            case BIOME -> Set.of("output_biome");
            case SURFACE -> Set.of("output_block");
            case CAVE -> Set.of("carve_if");
            case FEATURE -> Set.of("output_features");
            case STRUCTURE -> Set.of("output_structures");
            case SPAWN -> Set.of("output_spawns");
        };
        Map<String, Integer> counts = new HashMap<>();
        for (WorldGenNode node : graph.getNodes().values()) {
            String type = node == null ? "" : localType(node, legacyCompatibility);
            if (node != null && outputTypes.contains(type)) {
                int count = counts.compute(type, (key, value) -> value == null ? 1 : value + 1);
                if (count > 1) throw new CompilationException(stage.name() + " Duplicate Output " + type);
            }
        }
    }

    private static String localType(WorldGenNode node, boolean legacyCompatibility) {
        if (node == null) {
            return "";
        }
        try {
            return WorldGenNodeIdentity.localId(node.getType(), legacyCompatibility);
        } catch (RuntimeException exception) {
            throw new CompilationException(exception.getMessage());
        }
    }
}
