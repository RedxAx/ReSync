package restudio.resync.qa;

import restudio.resync.flow.graph.GraphDocument;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class QaResults {
    private QaResults() { }

    @SuppressWarnings("unchecked")
    static Map<String, Object> describe(Map<String, Object> source, GraphDocument graph, Set<String> pureNodes) {
        if (!(source.get("nodeResults") instanceof Map<?, ?> nodes)) return source;
        Map<String, Object> result = new LinkedHashMap<>(source);
        Map<String, Object> reported = new LinkedHashMap<>();
        List<Object> diagnostics = new ArrayList<>();
        if (source.get("diagnostics") instanceof List<?> existing) diagnostics.addAll(existing);
        int failed = 0;
        for (Map.Entry<?, ?> entry : nodes.entrySet()) {
            String id = entry.getKey().toString();
            if (!(entry.getValue() instanceof Map<?, ?> raw)) continue;
            Map<String, Object> node = new LinkedHashMap<>((Map<String, Object>) raw);
            Map<?, ?> outputs = raw.get("outputs") instanceof Map<?, ?> values ? values : Map.of();
            boolean operationFailed = !pureNodes.contains(id) && Boolean.FALSE.equals(material(outputs.get("success")))
                || "failure".equals(raw.get("status"));
            node.put("executionStatus", raw.get("status") == null ? "unknown" : raw.get("status"));
            node.put("operationStatus", operationFailed ? "failed" : "cancelled".equals(raw.get("status")) ? "cancelled" : "succeeded");
            if (operationFailed) {
                failed++;
                boolean handled = graph.connections().stream().anyMatch(connection -> connection.source().nodeId().canonicalText().equals(id)
                    && connection.source().pinId().value().equals("failed"));
                Map<String, Object> diagnostic = new LinkedHashMap<>();
                diagnostic.put("code", text(material(outputs.get("error_code")), "QA.NODE_OPERATION_FAILED"));
                diagnostic.put("error_code", diagnostic.get("code"));
                diagnostic.put("message", text(material(outputs.get("message")), "The node operation failed"));
                diagnostic.put("nodeId", id);
                diagnostic.put("failurePathConnected", handled);
                diagnostic.put("severity", handled ? "warning" : "error");
                int existing = -1;
                for (int index = 0; index < diagnostics.size(); index++) if (diagnostics.get(index) instanceof Map<?, ?> previous
                    && (id.equals(previous.get("nodeId")) || previous.get("evidence") instanceof Map<?, ?> evidence
                        && id.equals(evidence.get("nodeId")) && Boolean.TRUE.equals(evidence.get("handlerExecuted")))) {
                    existing = index;
                    Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) previous);
                    diagnostic.forEach((key, value) -> { if (!key.equals("code")) merged.put(key, value); });
                    diagnostics.set(index, Map.copyOf(merged));
                    break;
                }
                if (existing < 0) diagnostics.add(Map.copyOf(diagnostic));
            }
            reported.put(id, Map.copyOf(node));
        }
        result.put("nodeResults", Map.copyOf(reported));
        result.put("operationSucceeded", failed == 0 && "success".equals(source.get("status")));
        result.put("failedOperations", failed);
        result.put("diagnostics", List.copyOf(diagnostics));
        return Map.copyOf(result);
    }

    private static Object material(Object value) {
        return value instanceof Map<?, ?> typed && "value".equals(typed.get("state")) ? typed.get("value") : null;
    }

    private static String text(Object value, String fallback) { return value instanceof String text && !text.isBlank() ? text : fallback; }
}
