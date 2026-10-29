package restudio.resync.flow.protocol;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.resource.ResourcePayloadCodecs;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record QaQuery(Action action, String operation, Map<String, Object> input, UUID runId, UUID processId) {
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    public static final ContractRef<CapabilityId> CAPABILITY = ContractRef.of(OWNER, CapabilityId.of("qa"));
    public static final ContractRef<OperationId> OPERATION = ContractRef.of(OWNER, OperationId.of("qa.query"));
    public static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(OWNER, ResourceTypeId.of("qa.query"));
    public enum Action { DESCRIBE, INSPECT, RUN, POLL }

    public QaQuery {
        Objects.requireNonNull(action, "QA action is required");
        operation = Objects.requireNonNull(operation, "QA operation is required");
        if (operation.length() > 128 || !operation.isEmpty() && !operation.matches("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*")) {
            throw new IllegalArgumentException("QA operation identity is invalid");
        }
        input = ResourcePayloadCodecs.json().normalize(Objects.requireNonNull(input, "QA input is required"));
        if (CanonicalJson.canonicalBytes(input).length > 32768) throw new IllegalArgumentException("QA input exceeds 32768 bytes");
        if ((action == Action.RUN || action == Action.INSPECT) && (operation.isEmpty() || runId == null)) {
            throw new IllegalArgumentException("QA execution requires an operation and original run ID");
        }
        if (action == Action.POLL && (runId == null || processId == null)) throw new IllegalArgumentException("QA polling requires the original run and process IDs");
        if (action == Action.RUN && processId == null) throw new IllegalArgumentException("QA execution requires the process ID from QA discovery");
        if (action == Action.DESCRIBE && (runId != null || processId != null || !input.isEmpty())
            || action == Action.POLL && (!operation.isEmpty() || !Set.of("pointer", "offset", "limit").containsAll(input.keySet()))) {
            throw new IllegalArgumentException("Unexpected QA action fields");
        }
        if (input.containsKey("requestId") && !runId.toString().equals(input.get("requestId"))) {
            throw new IllegalArgumentException("QA input request ID differs from the original run ID");
        }
    }

    public ProtocolBody.ControlRequest body() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("operation", operation);
        values.put("input", input);
        if (runId != null) values.put("runId", runId.toString());
        if (processId != null) values.put("processId", processId.toString());
        return new ProtocolBody.ControlRequest(action.name().toLowerCase(Locale.ROOT), values, Map.of());
    }

    @SuppressWarnings("unchecked")
    public static QaQuery decode(ProtocolBody.ControlRequest body) {
        Action action = Action.valueOf(body.action().toUpperCase(Locale.ROOT));
        Map<String, Object> values = body.values();
        if (!body.unknown().isEmpty() || !body.action().equals(action.name().toLowerCase(Locale.ROOT))
            || !Set.of("operation", "input", "runId", "processId").containsAll(values.keySet())
            || !(values.get("operation") instanceof String operation) || !(values.get("input") instanceof Map<?, ?> input)) {
            throw new IllegalArgumentException("Invalid QA query fields");
        }
        return new QaQuery(action, operation, (Map<String, Object>) input,
            values.containsKey("runId") ? uuid(values.get("runId")) : null,
            values.containsKey("processId") ? uuid(values.get("processId")) : null);
    }

    private static UUID uuid(Object value) {
        if (!(value instanceof String text)) throw new IllegalArgumentException("QA identity must be a UUID");
        UUID id = UUID.fromString(text);
        if (!id.toString().equals(text)) throw new IllegalArgumentException("QA identity must be a canonical UUID");
        return id;
    }
}
