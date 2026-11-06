package restudio.resync.hologram;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.canonical.CanonicalLimits;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class HologramObjectEdit {
    private static final CanonicalLimits LIMITS = new CanonicalLimits(65536, 32768, 32, 16384, 8192, 32768, 128, 128, 4096, 128, 4096, true);
    private static final Set<String> SECTION = Set.of("transform", "animation", "interaction", "visible");
    private static final Set<String> LINE = Set.of("projection", "text", "item", "block", "transform", "animation", "style", "interaction", "textAnimation", "visible");
    private static final Set<String> TRANSFORM = Set.of("translation", "rotation", "scale");
    private static final Set<String> VECTOR = Set.of("x", "y", "z");
    private static final Set<String> ANIMATION = Set.of("durationTicks", "mode", "easing", "frames");
    private static final Set<String> FRAME = Set.of("tick", "transform");
    private static final Set<String> STYLE = Set.of("lineWidth", "backgroundColor", "textShadow", "seeThrough", "billboard", "alignment", "glow", "glowColor", "itemTransform");
    private static final Set<String> INTERACTION = Set.of("width", "height", "cooldownTicks", "leftClick", "rightClick", "leftPage", "rightPage", "permission", "playerOnly");
    private static final Set<String> ACTION = Set.of("type", "target", "functionId", "inputs", "console");
    private static final Set<String> TEXT_ANIMATION = Set.of("mode", "frameMillis", "width", "colors", "motion");

    public record Result(HologramDefinition definition, Boolean visible) { }

    private HologramObjectEdit() { }

    public static Map<String, Object> object(HologramDefinition definition, String sectionId, String lineId) {
        HologramDefinition.Section section = section(definition, sectionId);
        if (lineId == null || lineId.isBlank()) return HologramDefinition.value(section);
        return HologramDefinition.value(section.lines().stream().filter(line -> line.id().equals(lineId)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Hologram object does not exist: " + sectionId + '/' + lineId)));
    }

    public static Result apply(HologramDefinition definition, String sectionId, String lineId, Map<String, Object> changes) {
        Objects.requireNonNull(changes, "Hologram changes are required");
        if (changes.isEmpty()) throw new IllegalArgumentException("Provide at least one hologram property");
        String json = CanonicalJson.canonicalize(changes, LIMITS);
        JsonObject patch = JsonParser.parseString(json).getAsJsonObject();
        validate(patch, lineId == null || lineId.isBlank() ? SECTION : LINE);
        Map<String, Object> original = object(definition, sectionId, lineId);
        Boolean visible = null;
        if (patch.has("visible")) {
            JsonElement value = patch.remove("visible");
            if (value.isJsonNull()) visible = true;
            else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) visible = value.getAsBoolean();
            else throw new IllegalArgumentException("Hologram visibility must be a boolean");
        }
        if (patch.isEmpty()) return new Result(definition, visible);
        if (same(original, patch, true)) return new Result(definition, visible);
        JsonObject target = JsonParser.parseString(CanonicalJson.canonicalize(original)).getAsJsonObject();
        merge(target, patch);
        HologramDefinition.Section originalSection = section(definition, sectionId);
        HologramDefinition.Section changed;
        if (lineId != null && !lineId.isBlank()) {
            HologramDefinition.Line line = HologramDefinition.line(target);
            if ((line.projection().equals("text_display") || line.projection().equals("entity_name")) && line.style().glow()) {
                throw new IllegalArgumentException("Glow requires an item or block projection");
            }
            var lines = new ArrayList<>(originalSection.lines());
            for (int index = 0; index < lines.size(); index++) if (lines.get(index).id().equals(lineId)) { lines.set(index, line); break; }
            changed = new HologramDefinition.Section(originalSection.id(), originalSection.transform(), originalSection.animation(), originalSection.interaction(), lines);
        } else changed = HologramDefinition.section(target);
        if (changed.equals(originalSection)) return new Result(definition, visible);
        var sections = new ArrayList<>(definition.sections());
        sections.set(sections.indexOf(originalSection), changed);
        HologramDefinition edited = new HologramDefinition(definition.id(), definition.schemaVersion(), definition.enabled(), sections, definition.placements(),
            definition.offsetY(), definition.viewRange(), definition.refreshTicks(), definition.permission(), definition.priority(), definition.pages(), definition.fonts(), definition.pageMode());
        return new Result(edited, visible);
    }

    private static HologramDefinition.Section section(HologramDefinition definition, String id) {
        return definition.sections().stream().filter(section -> section.id().equals(id)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Hologram section does not exist: " + id));
    }

    private static void validate(JsonObject patch, Set<String> allowed) {
        for (var entry : patch.entrySet()) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (!allowed.contains(key)) throw new IllegalArgumentException("Hologram property cannot be edited: " + key);
            if (value.isJsonNull()) continue;
            Set<String> nested = switch (key) {
                case "transform" -> TRANSFORM;
                case "translation", "rotation", "scale" -> VECTOR;
                case "animation" -> ANIMATION;
                case "style" -> STYLE;
                case "interaction" -> INTERACTION;
                case "leftClick", "rightClick" -> ACTION;
                case "textAnimation" -> TEXT_ANIMATION;
                default -> null;
            };
            if (nested != null) {
                if (!value.isJsonObject()) throw new IllegalArgumentException("Hologram property requires an object: " + key);
                validate(value.getAsJsonObject(), nested);
            } else if (key.equals("frames")) {
                if (!value.isJsonArray()) throw new IllegalArgumentException("Animation frames require an array");
                for (JsonElement frame : value.getAsJsonArray()) {
                    if (!frame.isJsonObject()) throw new IllegalArgumentException("Animation frame requires an object");
                    validate(frame.getAsJsonObject(), FRAME);
                }
            } else if (key.equals("inputs")) {
                if (!value.isJsonObject()) throw new IllegalArgumentException("Action inputs require an object");
            } else if (key.equals("colors")) {
                if (!value.isJsonArray()) throw new IllegalArgumentException("Text colors require an array");
                for (JsonElement color : value.getAsJsonArray()) if (!color.isJsonPrimitive() || !color.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("Text colors must be strings");
                }
            } else {
                if (!value.isJsonPrimitive()) throw new IllegalArgumentException("Hologram property requires a value: " + key);
                var primitive = value.getAsJsonPrimitive();
                switch (key) {
                    case "visible", "textShadow", "seeThrough", "glow", "console", "playerOnly" -> {
                        if (!primitive.isBoolean()) throw new IllegalArgumentException("Hologram property requires a boolean: " + key);
                    }
                    case "x", "y", "z", "height", "width", "durationTicks", "tick", "lineWidth", "cooldownTicks", "frameMillis" -> {
                        if (!primitive.isNumber() || !Double.isFinite(primitive.getAsDouble())) throw new IllegalArgumentException("Hologram property requires a finite number: " + key);
                        if (!Set.of("x", "y", "z", "height", "width").contains(key) || key.equals("width") && allowed == TEXT_ANIMATION) {
                            try { primitive.getAsBigDecimal().intValueExact(); }
                            catch (ArithmeticException failure) { throw new IllegalArgumentException("Hologram property requires an integer: " + key); }
                        }
                    }
                    default -> {
                        if (!primitive.isString()) throw new IllegalArgumentException("Hologram property requires text: " + key);
                    }
                }
            }
        }
    }

    private static void merge(JsonObject target, JsonObject changes) {
        changes.entrySet().forEach(entry -> {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (value.isJsonNull()) target.remove(key);
            else if (value.isJsonObject() && target.has(key) && target.get(key).isJsonObject()) {
                JsonObject child = value.getAsJsonObject(), existing = target.getAsJsonObject(key);
                if ((key.equals("leftClick") || key.equals("rightClick")) && !actionType(child, actionType(existing, "function")).equals(actionType(existing, "function"))) target.add(key, child.deepCopy());
                else merge(existing, child);
            }
            else target.add(key, value.deepCopy());
        });
    }

    private static String actionType(JsonObject value, String fallback) {
        String type = value.has("type") && !value.get("type").isJsonNull() ? value.get("type").getAsString() : value.has("functionId") ? "function" : fallback;
        return type.equals("functionRef") ? "function" : type;
    }

    private static boolean same(Object current, JsonElement change, boolean partial) {
        if (change.isJsonNull()) return false;
        if (change.isJsonObject()) {
            if (!(current instanceof Map<?, ?> values)) return false;
            JsonObject object = change.getAsJsonObject();
            if (!partial && values.size() != object.size()) return false;
            for (var entry : object.entrySet()) if (!values.containsKey(entry.getKey()) || !same(values.get(entry.getKey()), entry.getValue(), partial)) return false;
            return true;
        }
        if (change.isJsonArray()) {
            if (!(current instanceof List<?> values) || values.size() != change.getAsJsonArray().size()) return false;
            for (int index = 0; index < values.size(); index++) if (!same(values.get(index), change.getAsJsonArray().get(index), false)) return false;
            return true;
        }
        var primitive = change.getAsJsonPrimitive();
        if (primitive.isBoolean()) return current instanceof Boolean value && primitive.getAsBoolean() == value;
        if (primitive.isNumber()) return current instanceof Number value && primitive.getAsBigDecimal().compareTo(new BigDecimal(value.toString())) == 0;
        return current instanceof String value && primitive.getAsString().equals(value);
    }
}
