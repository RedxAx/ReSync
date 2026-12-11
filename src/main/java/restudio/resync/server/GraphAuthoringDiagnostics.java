package restudio.resync.server;

import restudio.resync.flow.diagnostic.Diagnostic;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.type.TypedValue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class GraphAuthoringDiagnostics {
    private static final int LIMIT = 50;
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    private static final PinId TEXT = PinId.of("text");
    private static final Set<ContractRef<NodeId>> MESSAGE_NODES = Set.of(
        ContractRef.of(OWNER, NodeId.of("player.player_message")),
        ContractRef.of(OWNER, NodeId.of("player.player_send_message")),
        ContractRef.of(OWNER, NodeId.of("player.player_send_action_bar")));

    private GraphAuthoringDiagnostics() {
    }

    public static List<Map<String, Object>> warnings(GraphDocument graph) {
        if (graph == null) return List.of();
        Set<NodeInstanceId> connected = new HashSet<>();
        for (var connection : graph.connections()) {
            if (TEXT.equals(connection.target().pinId())) connected.add(connection.target().nodeId());
        }
        List<Map<String, Object>> warnings = new ArrayList<>();
        for (GraphNode node : graph.nodes()) {
            if (!MESSAGE_NODES.contains(node.definition()) || connected.contains(node.instanceId())) continue;
            PinValue text = node.configuredValues().get(TEXT);
            if (text != null && !blank(text.value())) continue;
            warnings.add(Map.of("code", "REQUIRED_INPUT_MISSING", "severity", "WARNING",
                "nodeId", node.instanceId().canonicalText(), "pinId", TEXT.canonicalText(),
                "message", "Connect Text or enter a nonblank message."));
            if (warnings.size() == LIMIT) break;
        }
        return List.copyOf(warnings);
    }

    private static boolean blank(TypedValue value) {
        return switch (value.state()) {
            case ABSENT, NULL -> true;
            case VALUE -> value.value() instanceof String text && text.isBlank();
            case LOCATOR, OPAQUE -> false;
        };
    }

    public static List<Map<String, Object>> project(List<Diagnostic> diagnostics) {
        return diagnostics.stream().limit(LIMIT).map(GraphAuthoringDiagnostics::project).toList();
    }

    private static Map<String, Object> project(Diagnostic diagnostic) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("code", diagnostic.code());
        result.put("severity", diagnostic.severity().name());
        result.put("message", boundedAuthoringText(diagnostic.message()));
        result.put("remediation", boundedAuthoringText(diagnostic.remediation()));
        for (String field : List.of("nodeId", "pinId", "sourceId", "value", "reason", "branchId", "elementId")) {
            Object value = diagnostic.evidence().get(field);
            if (value instanceof String text) result.put(field, boundedAuthoringText(text));
        }
        if (diagnostic.evidence().get("nodeInstanceId") instanceof String nodeId) result.put("nodeId", boundedAuthoringText(nodeId));
        if (!result.containsKey("nodeId") && diagnostic.context().nodeId() != null) result.put("nodeId", diagnostic.context().nodeId().canonicalText());
        if (!result.containsKey("pinId") && diagnostic.context().pinId() != null) result.put("pinId", diagnostic.context().pinId().canonicalText());
        return Map.copyOf(result);
    }

    static String boundedAuthoringText(String value) {
        if (value == null) {
            return "The resource payload is invalid";
        }
        return value.substring(0, Math.min(512, value.length()));
    }
}
