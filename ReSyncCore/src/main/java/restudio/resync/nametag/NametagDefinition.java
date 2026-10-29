package restudio.resync.nametag;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record NametagDefinition(String id, int schemaVersion, boolean enabled, List<String> lines, double offsetY,
                                double scale, int lineWidth, String backgroundColor, boolean textShadow,
                                boolean seeThrough, String billboard, String alignment, double viewRange,
                                int refreshTicks, String permission, int priority) {
    public static final String TYPE = "nametag_definition";
    private static final List<String> DEFAULT_LINES = List.of("<white>{entity_name}</white>");
    private static final Set<String> BILLBOARDS = Set.of("center", "vertical", "horizontal", "fixed");
    private static final Set<String> ALIGNMENTS = Set.of("left", "center", "right");
    private static final Set<String> REQUIRED_FIELDS = Set.of("id", "schemaVersion", "enabled", "lines", "offsetY", "scale",
        "lineWidth", "backgroundColor", "textShadow", "seeThrough", "billboard", "alignment", "viewRange", "refreshTicks");
    private static final Set<String> VALUE_FIELDS = Set.of("id", "schemaVersion", "enabled", "lines", "offsetY", "scale",
        "lineWidth", "backgroundColor", "textShadow", "seeThrough", "billboard", "alignment", "viewRange", "refreshTicks", "permission", "priority");

    public NametagDefinition(String id, int schemaVersion, boolean enabled, List<String> lines, double offsetY,
                             double scale, int lineWidth, String backgroundColor, boolean textShadow,
                             boolean seeThrough, String billboard, String alignment, double viewRange, int refreshTicks) {
        this(id, schemaVersion, enabled, lines, offsetY, scale, lineWidth, backgroundColor, textShadow, seeThrough,
            billboard, alignment, viewRange, refreshTicks, "", 0);
    }

    public NametagDefinition {
        if (id == null) {
            throw new IllegalArgumentException("Nametag id must be text");
        }
        if (schemaVersion != 1) {
            throw new IllegalArgumentException("Nametag schemaVersion must be 1");
        }
        if (lines == null || lines.isEmpty() || lines.size() > 16 || lines.stream().anyMatch(line -> line == null)) {
            throw new IllegalArgumentException("Nametag lines must contain 1 to 16 strings");
        }
        if (lines.stream().anyMatch(line -> line.length() > 4096) || lines.stream().mapToInt(String::length).sum() > 16384) {
            throw new IllegalArgumentException("Nametag text must fit within 4096 characters per line and 16384 characters total");
        }
        lines = List.copyOf(lines);
        bounded("offsetY", offsetY, -8, 16);
        bounded("scale", scale, 0.1, 8);
        bounded("lineWidth", lineWidth, 1, 2048);
        if (backgroundColor == null || !backgroundColor.matches("#[0-9a-fA-F]{8}")) {
            throw new IllegalArgumentException("Nametag backgroundColor must use #AARRGGBB");
        }
        if (billboard == null || !BILLBOARDS.contains(billboard)) {
            throw new IllegalArgumentException("Nametag billboard must be center, vertical, horizontal or fixed");
        }
        if (alignment == null || !ALIGNMENTS.contains(alignment)) {
            throw new IllegalArgumentException("Nametag alignment must be left, center or right");
        }
        bounded("viewRange", viewRange, 1, 128);
        bounded("refreshTicks", refreshTicks, 1, 1200);
        if (permission == null) {
            throw new IllegalArgumentException("Nametag permission must be text");
        }
        permission = permission.trim();
        if (permission.length() > 256 || !permission.isEmpty() && !permission.matches("[A-Za-z0-9_.*:-]+")) {
            throw new IllegalArgumentException("Nametag permission must be a permission node of up to 256 characters");
        }
        bounded("priority", priority, -1000000, 1000000);
    }

    public static NametagDefinition from(JsonObject value) {
        if (value == null) {
            throw new IllegalArgumentException("Nametag Definition is required");
        }
        return new NametagDefinition(text(value, "id", ""), integer(value, "schemaVersion", 1),
            bool(value, "enabled", true), lines(value), number(value, "offsetY", 0.3), number(value, "scale", 1),
            integer(value, "lineWidth", 200), text(value, "backgroundColor", "#40000000"),
            bool(value, "textShadow", true), bool(value, "seeThrough", false), text(value, "billboard", "center"),
            text(value, "alignment", "center"), number(value, "viewRange", 32), integer(value, "refreshTicks", 10),
            text(value, "permission", ""), integer(value, "priority", 0));
    }

    public static JsonObject defaults(String id) {
        if (id == null) {
            throw new IllegalArgumentException("Nametag id must be text");
        }
        JsonObject value = new JsonObject();
        value.addProperty("id", id);
        value.addProperty("schemaVersion", 1);
        value.addProperty("enabled", true);
        JsonArray lines = new JsonArray();
        DEFAULT_LINES.forEach(lines::add);
        value.add("lines", lines);
        value.addProperty("offsetY", 0.3);
        value.addProperty("scale", 1);
        value.addProperty("lineWidth", 200);
        value.addProperty("backgroundColor", "#40000000");
        value.addProperty("textShadow", true);
        value.addProperty("seeThrough", false);
        value.addProperty("billboard", "center");
        value.addProperty("alignment", "center");
        value.addProperty("viewRange", 32);
        value.addProperty("refreshTicks", 10);
        value.addProperty("permission", "");
        value.addProperty("priority", 0);
        return value;
    }

    public Map<String, Object> value() {
        return Map.ofEntries(Map.entry("id", id), Map.entry("schemaVersion", schemaVersion), Map.entry("enabled", enabled),
            Map.entry("lines", lines), Map.entry("offsetY", offsetY), Map.entry("scale", scale), Map.entry("lineWidth", lineWidth),
            Map.entry("backgroundColor", backgroundColor), Map.entry("textShadow", textShadow), Map.entry("seeThrough", seeThrough),
            Map.entry("billboard", billboard), Map.entry("alignment", alignment), Map.entry("viewRange", viewRange), Map.entry("refreshTicks", refreshTicks),
            Map.entry("permission", permission), Map.entry("priority", priority));
    }

    public static NametagDefinition fromValue(Object raw) {
        if (raw instanceof NametagDefinition definition) {
            return definition;
        }
        if (!(raw instanceof Map<?, ?> value) || !value.keySet().containsAll(REQUIRED_FIELDS) || !VALUE_FIELDS.containsAll(value.keySet())) {
            throw new IllegalArgumentException("Nametag Definition requires its complete typed value");
        }
        try {
            if (!(value.get("lines") instanceof List<?> lines)) {
                throw new IllegalArgumentException("Nametag lines must be a list");
            }
            return new NametagDefinition((String) value.get("id"), integer(value.get("schemaVersion")), (Boolean) value.get("enabled"),
                lines.stream().map(line -> (String) line).toList(), numeric(value.get("offsetY")), numeric(value.get("scale")),
                integer(value.get("lineWidth")), (String) value.get("backgroundColor"), (Boolean) value.get("textShadow"),
                (Boolean) value.get("seeThrough"), (String) value.get("billboard"), (String) value.get("alignment"),
                numeric(value.get("viewRange")), integer(value.get("refreshTicks")),
                value.containsKey("permission") ? (String) value.get("permission") : "", value.containsKey("priority") ? integer(value.get("priority")) : 0);
        } catch (ClassCastException | NullPointerException | ArithmeticException exception) {
            throw new IllegalArgumentException("Nametag Definition fields must match their declared types", exception);
        }
    }

    private static double numeric(Object value) {
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("Nametag numeric fields must be numbers");
        }
        return number.doubleValue();
    }

    private static int integer(Object value) {
        numeric(value);
        return new BigDecimal(value.toString()).intValueExact();
    }

    private static List<String> lines(JsonObject value) {
        if (!value.has("lines")) {
            return DEFAULT_LINES;
        }
        JsonElement element = value.get("lines");
        if (!element.isJsonArray() || element.getAsJsonArray().isEmpty() || element.getAsJsonArray().size() > 16) {
            throw new IllegalArgumentException("Nametag lines must contain 1 to 16 strings");
        }
        List<String> lines = new ArrayList<>();
        for (JsonElement line : element.getAsJsonArray()) {
            if (!line.isJsonPrimitive() || !line.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Nametag lines must contain strings");
            }
            lines.add(line.getAsString());
        }
        return lines;
    }

    private static String text(JsonObject value, String field, String fallback) {
        if (!value.has(field)) {
            return fallback;
        }
        JsonElement element = value.get(field);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Nametag " + field + " must be text");
        }
        return element.getAsString();
    }

    private static boolean bool(JsonObject value, String field, boolean fallback) {
        if (!value.has(field)) {
            return fallback;
        }
        JsonElement element = value.get(field);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Nametag " + field + " must be a boolean");
        }
        return element.getAsBoolean();
    }

    private static double number(JsonObject value, String field, double fallback) {
        if (!value.has(field)) {
            return fallback;
        }
        JsonElement element = value.get(field);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Nametag " + field + " must be a number");
        }
        double number = element.getAsDouble();
        if (!Double.isFinite(number)) {
            throw new IllegalArgumentException("Nametag " + field + " must be finite");
        }
        return number;
    }

    private static int integer(JsonObject value, String field, int fallback) {
        if (!value.has(field)) {
            return fallback;
        }
        number(value, field, fallback);
        try {
            return value.get(field).getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException failure) {
            throw new IllegalArgumentException("Nametag " + field + " must be an integer", failure);
        }
    }

    private static void bounded(String field, double value, double minimum, double maximum) {
        if (!Double.isFinite(value) || value < minimum || value > maximum) {
            throw new IllegalArgumentException("Nametag " + field + " must be between " + minimum + " and " + maximum);
        }
    }
}
