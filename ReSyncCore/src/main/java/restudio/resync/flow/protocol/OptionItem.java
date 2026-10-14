package restudio.resync.flow.protocol;

import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.type.TypedValue;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record OptionItem(TypedValue value, String label, String description, boolean available, String reason, Map<String, Object> presentation) {
    public OptionItem(TypedValue value, String label, String description, boolean available, String reason) {
        this(value, label, description, available, reason, Map.of());
    }

    public OptionItem {
        value = Objects.requireNonNull(value, "value");
        label = ProtocolValues.requiredText(label, "label", 256);
        description = ProtocolValues.requiredText(description, "description", 512);
        reason = ProtocolValues.optionalText(reason, "reason", 512);
        if (!available && (reason == null || reason.isBlank())) {
            throw new IllegalArgumentException("Unavailable options require a reason");
        }
        presentation = immutablePresentation(presentation);
    }

    private static Map<String, Object> immutablePresentation(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        JsonValue.JsonObject object = (JsonValue.JsonObject) CanonicalCodec.decodePermissive(CanonicalJson.canonicalBytes(source));
        Map<String, Object> copy = new LinkedHashMap<>();
        object.fields().forEach((key, value) -> copy.put(key, value.toJava()));
        return Collections.unmodifiableMap(copy);
    }
}
