package restudio.resync.server;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.graph.BranchBinding;
import restudio.resync.flow.graph.BranchCase;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.InspectorState;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.graph.RepeatableBinding;
import restudio.resync.flow.graph.RepeatableElement;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.InspectorFieldId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.ResourceKey;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;
import restudio.resync.flow.type.TypedValue;
import restudio.resync.storage.StorageSafety;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class CoreResourceReferences {
    private static final Map<String, String> TYPES = Map.ofEntries(
        Map.entry("flow", "flow"), Map.entry("function", "function"), Map.entry("command", "command"),
        Map.entry("gui", "gui"), Map.entry("scoreboard", "scoreboard"), Map.entry("tab", "tab"),
        Map.entry("custom_content", "custom_content"), Map.entry("project_metadata", "project_metadata"),
        Map.entry("chat", "chat"), Map.entry("component_builder", "component_builder"), Map.entry("motd_profile", "motd_profile"),
        Map.entry("message_rule", "message_rule"), Map.entry("recipe_definition", "recipe_definition"),
        Map.entry("text_template", "text_template"), Map.entry("advancement_tree", "advancement_tree"), Map.entry("dialog", "dialog"),
        Map.entry("trade_profile", "trade_profile"), Map.entry("npc_definition", "npc_definition"),
        Map.entry("nametag_definition", "nametag_definition"), Map.entry("history_type_definition", "history_type_definition"),
        Map.entry("loot_table", "loot_table"), Map.entry("variable_definition", "variable_definition"),
        Map.entry("timer_definition", "timer_definition"), Map.entry("schedule_definition", "schedule_definition"),
        Map.entry("worldgen", "worldgen"), Map.entry("worldgen_project", "worldgen"), Map.entry("world", "world"),
        Map.entry("structure", "structure"));
    static final String REGISTRATION = StorageSafety.sha256("core-resource-references-v1\n" + CanonicalJson.canonicalize(TYPES));

    private CoreResourceReferences() { }

    static List<GraphNode> nodes(GraphDocument graph) {
        ServerId server = graph.resource().serverId();
        return graph.nodes().stream().map(node -> node(node, server)).toList();
    }

    private static GraphNode node(GraphNode source, ServerId server) {
        Map<PinId, PinValue> values = pins(source.values(), server);
        Map<PinId, PinValue> legacy = pins(source.inspector(), server);
        Map<InspectorFieldId, TypedValue> fields = fields(source.inspectorFields(), server);
        InspectorState state = inspector(source.inspectorState(), server);
        List<BranchBinding> branches = source.branches().stream().map(branch -> branch(branch, server)).toList();
        List<RepeatableBinding> repeatables = source.repeatables().stream().map(group -> repeatable(group, server)).toList();
        if (values.equals(source.values()) && legacy.equals(source.inspector()) && fields.equals(source.inspectorFields())
            && state == source.inspectorState() && branches.equals(source.branches()) && repeatables.equals(source.repeatables())) return source;
        Map<Object, Object> inspector = new LinkedHashMap<>(legacy);
        inspector.putAll(fields);
        return new GraphNode(source.instanceId(), source.definition(), source.definitionVersion(), source.modeId(), values,
            inspector, branches, repeatables, state, source.x(), source.y(), source.unknown());
    }

    private static BranchBinding branch(BranchBinding source, ServerId server) {
        List<BranchCase> cases = source.cases().stream().map(value -> {
            Map<PinId, PinValue> values = pins(value.values(), server);
            InspectorState state = inspector(value.inspectorState(), server);
            return values.equals(value.values()) && state == value.inspectorState() ? value
                : new BranchCase(value.caseId(), values, state, value.unknown());
        }).toList();
        return cases.equals(source.cases()) ? source : new BranchBinding(source.branchId(), source.selectedCaseId(), cases, source.unknown());
    }

    private static RepeatableBinding repeatable(RepeatableBinding source, ServerId server) {
        List<RepeatableElement> elements = source.elements().stream().map(value -> {
            Map<PinId, PinValue> values = pins(value.values(), server);
            return values.equals(value.values()) ? value : new RepeatableElement(value.elementId(), values, value.unknown());
        }).toList();
        return elements.equals(source.elements()) ? source : new RepeatableBinding(source.groupId(), source.ordered(), elements, source.unknown());
    }

    private static InspectorState inspector(InspectorState source, ServerId server) {
        Map<PinId, PinValue> legacy = pins(source.legacyFields(), server);
        Map<InspectorFieldId, TypedValue> fields = fields(source.fields(), server);
        if (legacy.equals(source.legacyFields()) && fields.equals(source.fields())) return source;
        Map<Object, Object> values = new LinkedHashMap<>(legacy);
        values.putAll(fields);
        return new InspectorState(source.state(), values, source.fallback(), source.draftId(), source.baseRevision(), source.unknown());
    }

    private static Map<PinId, PinValue> pins(Map<PinId, PinValue> source, ServerId server) {
        Map<PinId, PinValue> result = new LinkedHashMap<>();
        source.forEach((id, pin) -> {
            TypedValue value = value(pin.value(), server);
            result.put(id, value == pin.value() ? pin : new PinValue(pin.pinId(), value, pin.unknown()));
        });
        return Collections.unmodifiableMap(result);
    }

    private static Map<InspectorFieldId, TypedValue> fields(Map<InspectorFieldId, TypedValue> source, ServerId server) {
        Map<InspectorFieldId, TypedValue> result = new LinkedHashMap<>();
        source.forEach((id, value) -> result.put(id, value(value, server)));
        return Collections.unmodifiableMap(result);
    }

    private static TypedValue value(TypedValue source, ServerId server) {
        TypeExpr target = type(source.type());
        if (target == source.type()) return source;
        TypeExpr selected = source.type() instanceof TypeExpr.UnionType union && source.variantId() != null
            ? union.variant(source.variantId()).type() : source.type();
        Object material = source.value() == null ? null : material(selected, source.value(), server);
        ServerResourceLocator locator = source.locator() == null ? null : locator(source.locator(), server);
        return new TypedValue(target, source.state(), source.variantId(), material, locator, source.unknown());
    }

    private static boolean changes(TypeExpr source) {
        return switch (source) {
            case TypeExpr.ResourceType resource -> "builtin".equals(resource.resourceType().ownerId()) && TYPES.containsKey(resource.resourceType().localId());
            case TypeExpr.OptionalType optional -> changes(optional.element());
            case TypeExpr.ListType list -> changes(list.element());
            case TypeExpr.MapType map -> changes(map.key()) || changes(map.value());
            case TypeExpr.TupleType tuple -> tuple.elements().stream().anyMatch(CoreResourceReferences::changes);
            case TypeExpr.ResultType result -> changes(result.success()) || changes(result.failure());
            case TypeExpr.UnionType union -> union.variants().stream().anyMatch(variant -> changes(variant.type()));
            case TypeExpr.Named named -> named.arguments().stream().anyMatch(CoreResourceReferences::changes);
            case TypeExpr.OpaqueType ignored -> false;
        };
    }

    private static TypeExpr type(TypeExpr source) {
        if (!changes(source)) return source;
        return switch (source) {
            case TypeExpr.ResourceType resource -> new TypeExpr.ResourceType(new TypeReference("restudio.resync",
                TYPES.get(resource.resourceType().localId()), resource.resourceType().unknown()), resource.unknown());
            case TypeExpr.OptionalType optional -> new TypeExpr.OptionalType(type(optional.element()), optional.unknown());
            case TypeExpr.ListType list -> new TypeExpr.ListType(type(list.element()), list.unknown());
            case TypeExpr.MapType map -> new TypeExpr.MapType(type(map.key()), type(map.value()), map.unknown());
            case TypeExpr.TupleType tuple -> new TypeExpr.TupleType(tuple.elements().stream().map(CoreResourceReferences::type).toList(), tuple.unknown());
            case TypeExpr.ResultType result -> new TypeExpr.ResultType(type(result.success()), type(result.failure()), result.unknown());
            case TypeExpr.UnionType union -> new TypeExpr.UnionType(union.variants().stream().map(variant -> new TypeExpr.UnionVariant(
                variant.variantId(), type(variant.type()), variant.displayName(), variant.description(), variant.unknown())).toList(), union.unknown());
            case TypeExpr.Named named -> new TypeExpr.Named(named.reference(), named.arguments().stream().map(CoreResourceReferences::type).toList(), named.unknown());
            case TypeExpr.OpaqueType ignored -> source;
        };
    }

    private static Object material(TypeExpr source, Object value, ServerId server) {
        if (value == null || !changes(source)) return value;
        return switch (source) {
            case TypeExpr.ResourceType ignored -> locator((ServerResourceLocator) value, server);
            case TypeExpr.OptionalType optional -> material(optional.element(), value, server);
            case TypeExpr.ListType list -> Collections.unmodifiableList(((List<?>) value).stream().map(item -> material(list.element(), item, server)).toList());
            case TypeExpr.MapType map -> {
                Map<Object, Object> result = new LinkedHashMap<>();
                ((Map<?, ?>) value).forEach((key, item) -> {
                    Object target = material(map.key(), key, server);
                    if (result.containsKey(target)) throw new IllegalArgumentException("Resource reference migration produces duplicate map keys");
                    result.put(target, material(map.value(), item, server));
                });
                yield Collections.unmodifiableMap(result);
            }
            case TypeExpr.TupleType tuple -> {
                List<?> values = (List<?>) value;
                List<Object> result = new ArrayList<>();
                for (int index = 0; index < tuple.elements().size(); index++) result.add(material(tuple.elements().get(index), values.get(index), server));
                yield Collections.unmodifiableList(result);
            }
            case TypeExpr.ResultType result -> {
                Map<?, ?> values = (Map<?, ?>) value;
                TypeExpr selected = Boolean.TRUE.equals(values.get("success")) ? result.success() : result.failure();
                Map<Object, Object> copy = new LinkedHashMap<>(values);
                copy.put("value", material(selected, values.get("value"), server));
                yield Collections.unmodifiableMap(copy);
            }
            case TypeExpr.Named named -> nested(named, value, server);
            case TypeExpr.UnionType ignored -> throw new IllegalArgumentException("Nested union resource material requires an explicit selected variant");
            case TypeExpr.OpaqueType ignored -> value;
        };
    }

    private static Object nested(TypeExpr source, Object value, ServerId server) {
        if (value instanceof ServerResourceLocator locator) {
            if (matches(source, locator)) return locator(locator, server);
            return value;
        }
        if (value instanceof List<?> list) return Collections.unmodifiableList(list.stream().map(item -> nested(source, item, server)).toList());
        if (value instanceof Map<?, ?> values) {
            Map<Object, Object> result = new LinkedHashMap<>();
            values.forEach((key, item) -> {
                Object target = nested(source, key, server);
                if (result.containsKey(target)) throw new IllegalArgumentException("Resource reference migration produces duplicate map keys");
                result.put(target, nested(source, item, server));
            });
            return Collections.unmodifiableMap(result);
        }
        return value;
    }

    private static boolean matches(TypeExpr source, ServerResourceLocator locator) {
        return switch (source) {
            case TypeExpr.ResourceType resource -> resource.resourceType().ownerId().equals(locator.owner().value())
                && resource.resourceType().localId().equals(locator.resourceType().value());
            case TypeExpr.OptionalType optional -> matches(optional.element(), locator);
            case TypeExpr.ListType list -> matches(list.element(), locator);
            case TypeExpr.MapType map -> matches(map.key(), locator) || matches(map.value(), locator);
            case TypeExpr.TupleType tuple -> tuple.elements().stream().anyMatch(type -> matches(type, locator));
            case TypeExpr.ResultType result -> matches(result.success(), locator) || matches(result.failure(), locator);
            case TypeExpr.UnionType union -> union.variants().stream().anyMatch(variant -> matches(variant.type(), locator));
            case TypeExpr.Named named -> named.arguments().stream().anyMatch(type -> matches(type, locator));
            case TypeExpr.OpaqueType ignored -> false;
        };
    }

    private static ServerResourceLocator locator(ServerResourceLocator source, ServerId server) {
        String target = "builtin".equals(source.owner().value()) ? TYPES.get(source.resourceType().value()) : null;
        if (target == null) return source;
        if (!server.equals(source.serverId())) throw new IllegalArgumentException("Cannot migrate a foreign-server resource reference");
        ContractRef<ResourceTypeId> type = ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(target), source.type().unknown());
        return source.canonicalValue().containsKey("key")
            ? new ServerResourceLocator(source.serverId(), new ResourceKey(type, source.id(), source.key().unknown()), source.unknown())
            : new ServerResourceLocator(source.serverId(), type, source.id(), source.unknown());
    }
}
