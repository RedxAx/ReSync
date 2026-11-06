package restudio.resync.flow.graph;

import restudio.resync.flow.catalog.CatalogNodeDescriptor;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypedValue;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PropertyFamilyPins {
    private static final PinId PROPERTY = PinId.of("property");

    private PropertyFamilyPins() {
    }

    public static boolean enabled(Map<?, ?> metadata) {
        if (metadata == null) return false;
        if (Boolean.TRUE.equals(metadata.get("propertyFamily"))) return true;
        if (metadata.get("handlerConfig") instanceof Map<?, ?> config && Boolean.TRUE.equals(config.get("propertyFamily"))) return true;
        return metadata.get("authoredSource") instanceof Map<?, ?> authored && enabled(authored);
    }

    public static boolean valuePin(String id) {
        return "value".equals(id);
    }

    public static boolean any(TypeExpr type) {
        return type instanceof TypeExpr.Named named && named.reference().ownerId().equals("builtin") && named.reference().localId().equals("any");
    }

    public static TypedValue specialize(TypeExpr type, TypedValue value) {
        if (type.equals(value.type()) || !any(type) && !any(value.type())) return value;
        return new TypedValue(type, value.state(), null, value.value(), value.locator(), value.unknown());
    }

    public static boolean accepts(TypeExpr type, TypedValue value) {
        try {
            return type.equals(specialize(type, value).type());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static Map<String, TypeExpr> types(CatalogNodeDescriptor definition) {
        if (!enabled(definition.metadata())) return Map.of();
        Map<String, TypeExpr> types = new LinkedHashMap<>();
        for (CatalogNodeDescriptor.Pin pin : definition.pins()) {
            if (pin.direction() != CatalogNodeDescriptor.Direction.OUTPUT) continue;
            Object property = pin.presentation().visibleWhen().get("property");
            if (property instanceof String selected) types.put(selected, pin.type());
        }
        return Collections.unmodifiableMap(types);
    }

    public static TypeExpr selectedType(CatalogNodeDescriptor definition, GraphNode node, Set<PinId> linkedInputs) {
        if (node == null || linkedInputs.contains(PROPERTY) || !enabled(definition.metadata())) return null;
        PinValue configured = node.configuredValues().get(PROPERTY);
        TypedValue value = configured == null ? definition.pins().stream()
            .filter(pin -> pin.id().equals(PROPERTY) && pin.direction() == CatalogNodeDescriptor.Direction.INPUT)
            .filter(pin -> pin.defaultValue() != null)
            .map(CatalogNodeDescriptor.Pin::defaultValue).findFirst().orElse(null) : configured.value();
        return value != null && value.state() == TypedValue.State.VALUE && value.value() instanceof String selected
            ? types(definition).get(selected) : null;
    }

    public static List<String> actions(Map<String, TypeExpr> types, String property, List<String> declared) {
        if (property == null || property.isBlank()) return declared;
        if (declared.contains("set")) return types.containsKey(property) ? List.of("set") : declared.contains("do") ? List.of("do") : List.of();
        return declared;
    }

    public static Map<NodeInstanceId, Set<PinId>> linkedInputs(GraphDocument graph) {
        Map<NodeInstanceId, Set<PinId>> result = new LinkedHashMap<>();
        for (GraphConnection connection : graph.connections()) {
            if (connection.target().pinId().equals(PROPERTY)) result.put(connection.target().nodeId(), Set.of(PROPERTY));
        }
        return result;
    }
}
