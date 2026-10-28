package restudio.resync.player;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.regex.Pattern;

public record HistoryTypeDefinition(String id, String displayName, String description) {
    public static final String TYPE = "history_type_definition";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{1,96}");

    public HistoryTypeDefinition {
        if (id == null || !ID.matcher(id).matches() || id.contains("..") || id.equals(".") || id.endsWith(".json")) {
            throw new IllegalArgumentException("History Type ID must use a valid resource ID");
        }
        if (displayName == null || displayName.isBlank() || displayName.length() > 64 || displayName.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("History Type Name must contain 1 to 64 characters without control characters");
        }
        description = description == null ? "" : description;
        if (description.length() > 512) {
            throw new IllegalArgumentException("History Type Description must contain at most 512 characters");
        }
    }

    public static HistoryTypeDefinition from(JsonObject value) {
        if (value == null) throw new IllegalArgumentException("History Type is required");
        return new HistoryTypeDefinition(text(value, "id", ""), text(value, "displayName", ""), text(value, "description", ""));
    }

    private static String text(JsonObject value, String field, String fallback) {
        if (!value.has(field)) return fallback;
        JsonElement element = value.get(field);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("History Type " + field + " must be text");
        }
        return element.getAsString();
    }
}
