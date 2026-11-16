package restudio.resync.server;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.graph.StringTemplatePins;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypedValue;
import restudio.resync.storage.StorageSafety;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class CoreStringHandles {
    private static final String OWNER = "restudio.resync";
    private static final Set<String> SCOREBOARD = Set.of(
        "scoreboard_create", "scoreboard_set_display", "scoreboard_set_score", "scoreboard_reset_score",
        "scoreboard_get_score", "scoreboard_remove", "scoreboard_add_score", "scoreboard_remove_score",
        "scoreboard_set_name", "scoreboard_set_render_type", "scoreboard_set_sidebar_line", "scoreboard_clear_sidebar");
    private static final Pin OBJECTIVE = new Pin(new PinId("objective_id"), "scoreboard");
    private static final Map<String, Pin> MENUS = Map.of(
        "menu_create", new Pin(new PinId("menu_id"), "gui"),
        "menu_duplicate", new Pin(new PinId("new_menu_id"), "gui"));
    static final String REGISTRATION = StorageSafety.sha256(CanonicalJson.canonicalize(Map.of(
        "sourceVersion", 2, "targetVersion", 3, "scoreboardNodes", SCOREBOARD.stream().sorted().toList(),
        "objectivePin", OBJECTIVE.id().canonicalText(),
        "menuPins", Map.of("menu_create", "menu_id", "menu_duplicate", "new_menu_id"))));

    private CoreStringHandles() {
    }

    static boolean applies(GraphDocument graph) {
        return graph.nodes().stream().anyMatch(node -> pin(node) != null);
    }

    static List<GraphNode> nodes(GraphDocument graph, List<GraphNode> nodes) {
        ServerId server = graph.resource().serverId();
        return nodes.stream().map(node -> project(node, server)).toList();
    }

    private static Pin pin(GraphNode node) {
        if (node.definitionVersion() != 2 || !OWNER.equals(node.definition().owner().value())) {
            return null;
        }
        String id = node.definition().localId();
        return SCOREBOARD.contains(id) ? OBJECTIVE : MENUS.get(id);
    }

    private static GraphNode project(GraphNode node, ServerId server) {
        Pin pin = pin(node);
        if (pin == null) {
            return node;
        }
        Map<PinId, PinValue> values = new LinkedHashMap<>(node.values());
        values.computeIfPresent(pin.id(), (id, old) -> new PinValue(id, value(old.value(), pin, server), old.unknown()));
        Map<Object, Object> inspector = new LinkedHashMap<>(node.inspector());
        inspector.putAll(node.inspectorFields());
        return new GraphNode(node.instanceId(), node.definition(), 3, node.modeId(), values, inspector,
            node.branches(), node.repeatables(), node.inspectorState(), node.x(), node.y(), node.unknown());
    }

    private static TypedValue value(TypedValue old, Pin pin, ServerId server) {
        TypeExpr string = StringTemplatePins.STRING;
        if (string.equals(old.type())) {
            return old;
        }
        if (!(old.type() instanceof TypeExpr.ResourceType source) || !pin.resourceType().equals(source.resourceType().localId())
            || !legacyOwner(source.resourceType().ownerId())) {
            throw new IllegalArgumentException("Legacy String Handle Has An Unexpected Type: " + pin.id());
        }
        return switch (old.state()) {
            case ABSENT -> TypedValue.absent(string, old.unknown());
            case NULL -> TypedValue.nullValue(string, old.unknown());
            case VALUE -> handle((ServerResourceLocator) old.value(), old, pin, server);
            case LOCATOR -> handle(old.locator(), old, pin, server);
            case OPAQUE -> throw new IllegalArgumentException("Legacy String Handle Is Opaque: " + pin.id());
        };
    }

    private static TypedValue handle(ServerResourceLocator locator, TypedValue old, Pin pin, ServerId server) {
        if (!server.equals(locator.serverId()) || !pin.resourceType().equals(locator.resourceType().value())
            || !legacyOwner(locator.owner().value())) {
            throw new IllegalArgumentException("Legacy String Handle Does Not Match A Local Resource: " + pin.id());
        }
        return TypedValue.value(StringTemplatePins.STRING, locator.id(), old.unknown());
    }

    private static boolean legacyOwner(String owner) {
        return "builtin".equals(owner) || OWNER.equals(owner);
    }

    private record Pin(PinId id, String resourceType) {
    }
}
