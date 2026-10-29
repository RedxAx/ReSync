package restudio.resync.qa;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class QaOperationContract {
    private QaOperationContract() { }

    static boolean readOnly(String operation) {
        return Set.of("execution.describe", "execution.discover", "game.inspect", "custom.inspect", "custom.item.inspect",
            "custom.block.inspect", "npc.inspect", "advancement.inspect", "advancement.progress", "advancement.evaluate",
            "catalog.inspect", "resource.discover", "resource.list", "resource.load", "payload.canonicalize").contains(operation);
    }

    static Map<String, Object> describe(Map<String, Object> source) {
        String id = (String) source.get("id");
        Map<String, Object> result = new LinkedHashMap<>(source);
        result.put("effect", readOnly(id) ? "read" : "execute");
        result.put("readOnly", readOnly(id));
        if (source.get("input") instanceof Map<?, ?> input) {
            Map<String, Object> properties = new LinkedHashMap<>();
            for (String group : List.of("required", "optional")) {
                if (input.get(group) instanceof List<?> fields) for (Object field : fields) properties.put((String) field, field(id, (String) field));
            }
            properties.put("requestId", field(id, "requestId"));
            result.put("inputSchema", Map.of("type", "object", "properties", Map.copyOf(properties), "required",
                input.getOrDefault("required", null) instanceof List<?> fields ? fields : List.of(), "additionalProperties", true));
        }
        return Map.copyOf(result);
    }

    private static Map<String, Object> field(String operation, String name) {
        if (Set.of("input", "inputs", "variables", "payload", "presentation").contains(name)) return Map.of("type", "object");
        if (Set.of("cancelled", "dropItems").contains(name)) return Map.of("type", "boolean");
        if (Set.of("x", "y", "z").contains(name)) return Map.of("type", operation.startsWith("custom.block.") ? "integer" : "number");
        if (Set.of("experience", "amount", "slot", "limit", "revision", "expectedRevision", "timeoutMillis", "authorityEpoch", "catalogGeneration").contains(name)) {
            return Map.of("type", "integer");
        }
        if (Set.of("yaw", "pitch", "radius").contains(name)) return Map.of("type", "number");
        if (name.equals("resourceType")) return Map.of("type", "string", "enum", List.of("flow", "function", "command"));
        return Map.of("type", "string");
    }
}
