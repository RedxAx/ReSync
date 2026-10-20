package restudio.resync.flow.protocol;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.resource.ResourcePayloadCodecs;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record ResourceAuthoringQuery(Kind kind, ServerResourceLocator resource, long expectedRevision,
                                     UUID mutationId, CanonicalPayload<Map<String, Object>> payload) {
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    public static final ContractRef<CapabilityId> CAPABILITY = ContractRef.of(OWNER, CapabilityId.of("resource_authoring"));
    public static final ContractRef<OperationId> OPERATION = ContractRef.of(OWNER, OperationId.of("resource.authoring"));
    public static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(OWNER, ResourceTypeId.of("resource.authoring"));
    public static final int MAX_PAYLOAD_BYTES = 131072;
    private static final Set<String> GRAPH_TYPES = Set.of("flow", "function", "command");

    public ResourceAuthoringQuery {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(mutationId, "mutationId");
        if (!OWNER.equals(resource.owner()) || !GRAPH_TYPES.contains(resource.resourceType().value())
            || expectedRevision < 0 || expectedRevision == Long.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid graph identity");
        }
        if ((kind != Kind.STATUS && payload == null) || (kind == Kind.STATUS && payload != null)) {
            throw new IllegalArgumentException("Validation requires a payload and status requires none");
        }
        if (payload != null && CanonicalJson.canonicalBytes(payload.value()).length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Graph payload is too large");
        }
    }

    public ProtocolBody.ControlRequest body() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("resource", resource.canonicalText());
        values.put("expectedRevision", Long.toString(expectedRevision));
        values.put("mutationId", mutationId.toString());
        if (payload != null) {
            values.put("payload", payload.value());
            values.put("payloadHash", payload.checksum().canonicalText());
        }
        return new ProtocolBody.ControlRequest(kind.name().toLowerCase(Locale.ROOT), values, Map.of());
    }

    public static ResourceAuthoringQuery decode(ProtocolBody.ControlRequest body) {
        Objects.requireNonNull(body, "body");
        Kind kind = Kind.valueOf(body.action().toUpperCase(Locale.ROOT));
        if (!kind.name().toLowerCase(Locale.ROOT).equals(body.action()) || !body.unknown().isEmpty()) {
            throw new IllegalArgumentException("Unexpected authoring query fields");
        }
        Map<String, Object> values = body.values();
        Set<String> allowed = kind == Kind.STATUS
            ? Set.of("resource", "expectedRevision", "mutationId")
            : Set.of("resource", "expectedRevision", "mutationId", "payload", "payloadHash");
        if (!allowed.equals(values.keySet())) {
            throw new IllegalArgumentException("Unexpected authoring query fields");
        }
        CanonicalPayload<Map<String, Object>> payload = null;
        if (kind != Kind.STATUS) {
            if (!(values.get("payload") instanceof Map<?, ?> raw)) {
                throw new IllegalArgumentException("Payload is required");
            }
            Map<String, Object> mapped = new LinkedHashMap<>();
            raw.forEach((key, value) -> mapped.put((String) key, value));
            payload = ResourcePayloadCodecs.json().canonicalize(mapped);
            if (!payload.checksum().canonicalText().equals(values.get("payloadHash"))) {
                throw new IllegalArgumentException("Payload checksum differs");
            }
        }
        return new ResourceAuthoringQuery(kind, ServerResourceLocator.parseCanonicalText((String) values.get("resource")),
            Long.parseLong((String) values.get("expectedRevision")), UUID.fromString((String) values.get("mutationId")), payload);
    }

    public enum Kind { CREATE, SAVE, STATUS }
}
