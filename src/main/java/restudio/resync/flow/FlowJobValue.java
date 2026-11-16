package restudio.resync.flow;

import restudio.flow.data.FlowJobReference;
import restudio.flow.data.FlowOperationResult;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

final class FlowJobValue {
    private FlowJobValue() {
    }

    static Map<String, Object> encode(FlowJobReference<?> job) {
        FlowJobReference.Snapshot<?> snapshot = job.snapshot();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", snapshot.id());
        value.put("kind", snapshot.kind());
        value.put("owner", snapshot.owner());
        value.put("createdAt", snapshot.createdAt().toString());
        value.put("state", snapshot.state().name());
        value.put("progress", snapshot.progress());
        value.put("metadata", snapshot.metadata());
        value.put("cancellationRequested", snapshot.cancellationRequested());
        FlowOperationResult<?> outcome = snapshot.outcome();
        if (outcome != null) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", outcome.success());
            result.put("value", outcome.value());
            result.put("errorCode", outcome.errorCode());
            result.put("message", outcome.message());
            result.put("details", outcome.details());
            value.put("outcome", result);
        } else {
            value.put("outcome", null);
        }
        return value;
    }

    static FlowJobReference<?> decode(Object raw) {
        Map<String, Object> value = object(raw);
        if (!(value.get("progress") instanceof Number progress) || !Double.isFinite(progress.doubleValue())
            || progress.doubleValue() < 0 || progress.doubleValue() > 1
            || !(value.get("cancellationRequested") instanceof Boolean cancelled)) {
            throw new IllegalArgumentException("Runtime Job Snapshot Is Invalid");
        }
        FlowOperationResult<Object> outcome = null;
        if (value.get("outcome") != null) {
            Map<String, Object> result = object(value.get("outcome"));
            if (!(result.get("success") instanceof Boolean success) || !result.containsKey("value")) {
                throw new IllegalArgumentException("Runtime Job Outcome Is Invalid");
            }
            outcome = new FlowOperationResult<>(success, result.get("value"), text(result, "errorCode", true),
                text(result, "message", true), object(result.get("details")));
        }
        return FlowJobReference.restore(new FlowJobReference.Snapshot<>(text(value, "id", false), text(value, "kind", false),
            text(value, "owner", false), Instant.parse(text(value, "createdAt", false)),
            FlowJobReference.State.valueOf(text(value, "state", false)), progress.doubleValue(),
            object(value.get("metadata")), cancelled, outcome));
    }

    private static String text(Map<String, Object> value, String key, boolean emptyAllowed) {
        if (!(value.get(key) instanceof String text) || !emptyAllowed && text.isBlank()) {
            throw new IllegalArgumentException("Runtime Job " + key + " Is Invalid");
        }
        return text;
    }

    private static Map<String, Object> object(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) throw new IllegalArgumentException("Runtime Job Object Is Required");
        Map<String, Object> value = new LinkedHashMap<>();
        map.forEach((key, entry) -> {
            if (!(key instanceof String name)) throw new IllegalArgumentException("Runtime Job Keys Must Be Strings");
            value.put(name, entry);
        });
        return value;
    }
}
