package restudio.resync.action;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.flow.canonical.CanonicalJson;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record ActionBinding(String type, String target, Map<String, Object> inputs, boolean console) {
    private static final Set<String> TYPES = Set.of("function", "flow", "command", "menu", "trade", "dialog", "event");

    public ActionBinding {
        Objects.requireNonNull(type, "Action type is required");
        if (!TYPES.contains(type)) throw new IllegalArgumentException("Unknown action type: " + type);
        Objects.requireNonNull(target, "Action target is required");
        if (target.length() > (type.equals("command") ? 8192 : 256)) throw new IllegalArgumentException("Action target is too long");
        if (console && !type.equals("command")) throw new IllegalArgumentException("Only commands may run as console");
        inputs = freeze(Objects.requireNonNull(inputs, "Action inputs are required"));
    }

    public static ActionBinding from(JsonObject value) {
        String type = text(value, "type", "function");
        if (type.equals("functionRef")) type = "function";
        String functionId = text(value, "functionId", "");
        if (!functionId.isBlank() && !type.equals("function")) throw new IllegalArgumentException("Function ID is only used by Function actions");
        String target = text(value, "target", functionId);
        if (type.equals("function") && !functionId.isBlank() && !target.equals(functionId)) throw new IllegalArgumentException("Function action targets disagree");
        JsonObject inputs = value.has("inputs") && !value.get("inputs").isJsonNull() ? value.getAsJsonObject("inputs") : new JsonObject();
        return new ActionBinding(type, target, object(CanonicalJson.parse(inputs.toString())), value.has("console") && !value.get("console").isJsonNull() && value.get("console").getAsBoolean());
    }

    public boolean active() {
        return !target.isBlank();
    }

    public String functionId() {
        return type.equals("function") ? target : "";
    }

    public Map<String, Object> value() {
        if (type.equals("function")) return Map.of("functionId", target, "inputs", inputs);
        Map<String, Object> value = new LinkedHashMap<>(Map.of("type", type, "target", target, "inputs", inputs));
        if (console) value.put("console", true);
        return Collections.unmodifiableMap(value);
    }

    public JsonObject json() {
        return JsonParser.parseString(CanonicalJson.canonicalize(value())).getAsJsonObject();
    }

    private static Map<String, Object> freeze(Map<String, Object> values) {
        Map<String, Object> copy = new LinkedHashMap<>();
        values.forEach((key, value) -> copy.put(Objects.requireNonNull(key, "Action input name is required"), freeze(value)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> values) return freeze(object(values));
        if (value instanceof List<?> values) return values.stream().map(ActionBinding::freeze).toList();
        if (value instanceof Number number) return number instanceof Float || number instanceof Double
            ? BigDecimal.valueOf(number.doubleValue()) : new BigDecimal(number.toString());
        if (value == null || value instanceof String || value instanceof Boolean) return value;
        throw new IllegalArgumentException("Action inputs must contain JSON values");
    }

    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> values)) throw new IllegalArgumentException("Action inputs must be an object");
        Map<String, Object> copy = new LinkedHashMap<>();
        values.forEach((key, entry) -> {
            if (!(key instanceof String name)) throw new IllegalArgumentException("Action input names must be text");
            copy.put(name, entry);
        });
        return copy;
    }

    private static String text(JsonObject value, String name, String fallback) {
        return value.has(name) && !value.get(name).isJsonNull() ? value.get(name).getAsString() : fallback;
    }
}
