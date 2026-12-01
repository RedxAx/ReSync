package restudio.resync.flow.protocol;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.cache.CatalogCacheKey;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.resource.ResourcePayloadCodecs;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record ResourceAuthoringQuery(Kind kind, ServerResourceLocator resource, long expectedRevision,
                                     UUID mutationId, CanonicalPayload<Map<String, Object>> payload, Resolution resolution,
                                     ResourcePresentationIntent presentation, Page page) {
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    public static final ContractRef<CapabilityId> CAPABILITY = ContractRef.of(OWNER, CapabilityId.of("resource_authoring"));
    public static final ContractRef<CapabilityId> SCHEMA_CAPABILITY = ContractRef.of(OWNER, CapabilityId.of("resource_schemas"));
    public static final ContractRef<CapabilityId> USAGES_CAPABILITY = ContractRef.of(OWNER, CapabilityId.of("resource_usages"));
    public static final ContractRef<OperationId> OPERATION = ContractRef.of(OWNER, OperationId.of("resource.authoring"));
    public static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(OWNER, ResourceTypeId.of("resource.authoring"));
    public static final int MAX_PAYLOAD_BYTES = 131072;
    public static final String NO_ADMISSION = "RESOURCE_MUTATION_NOT_ADMITTED";

    public ResourceAuthoringQuery(Kind kind, ServerResourceLocator resource, long expectedRevision,
                                  UUID mutationId, CanonicalPayload<Map<String, Object>> payload, Resolution resolution,
                                  ResourcePresentationIntent presentation) {
        this(kind, resource, expectedRevision, mutationId, payload, resolution, presentation, null);
    }

    public static ResourceAuthoringQuery usages(ServerResourceLocator resource, String cursor, int limit) {
        return new ResourceAuthoringQuery(Kind.USAGES, resource, 0L, UUID.randomUUID(), null, null, null, new Page(cursor, limit));
    }

    public record Page(String cursor, int limit) {
        public Page {
            cursor = cursor == null ? "" : cursor;
            if (cursor.length() > 128 || limit < 1 || limit > 200) throw new IllegalArgumentException("Invalid resource usage page");
        }
    }

    public ResourceAuthoringQuery(Kind kind, ServerResourceLocator resource, long expectedRevision,
                                  UUID mutationId, CanonicalPayload<Map<String, Object>> payload) {
        this(kind, resource, expectedRevision, mutationId, payload, null, null);
    }

    public ResourceAuthoringQuery(Kind kind, ServerResourceLocator resource, long expectedRevision,
                                  UUID mutationId, CanonicalPayload<Map<String, Object>> payload, Resolution resolution) {
        this(kind, resource, expectedRevision, mutationId, payload, resolution, null);
    }

    public ResourceAuthoringQuery {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(mutationId, "mutationId");
        boolean validation = kind == Kind.CREATE || kind == Kind.SAVE;
        if (!OWNER.equals(resource.owner()) || expectedRevision < 0 || expectedRevision == Long.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid resource identity");
        }
        if (validation != (payload != null) || (kind == Kind.RESOLVE) != (resolution != null)) {
            throw new IllegalArgumentException("Validation requires a payload and status requires none");
        }
        if ((kind == Kind.USAGES) != (page != null)) throw new IllegalArgumentException("Usage queries require a page");
        if (presentation != null && kind != Kind.CREATE) {
            throw new IllegalArgumentException("Presentation requires a create validation");
        }
        if (payload != null && CanonicalJson.canonicalBytes(payload.value()).length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Resource payload is too large");
        }
        if (resolution != null && (resource.canonicalText().length() > 2048 || !resource.serverId().equals(resolution.catalogKey().serverId())
            || resolution.source() != null && (!resource.serverId().equals(resolution.source().serverId())
                || !resource.owner().equals(resolution.source().owner())))) {
            throw new IllegalArgumentException("Original mutation belongs to another server");
        }
    }

    public ProtocolBody.ControlRequest body() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("resource", resource.canonicalText());
        values.put("expectedRevision", Long.toString(expectedRevision));
        values.put("mutationId", mutationId.toString());
        if (page != null) {
            values.put("cursor", page.cursor());
            values.put("limit", page.limit());
        }
        if (payload != null) {
            values.put("payload", payload.value());
            values.put("payloadHash", payload.checksum().canonicalText());
        }
        if (presentation != null) {
            values.put("presentation", Map.of("displayName", presentation.displayName(), "path", presentation.path(),
                "sortOrder", presentation.sortOrder()));
        }
        if (resolution != null) {
            values.put("originalClientId", resolution.clientId());
            values.put("originalRequestId", resolution.requestId().toString());
            values.put("originalEpoch", Long.toString(resolution.authorityEpoch()));
            values.put("originalContract", resolution.contractVersion().toString());
            values.put("originalCatalog", resolution.catalogKey().canonicalText());
            values.put("originalOperation", resolution.operation().name());
            values.put("originalSource", resolution.source() == null ? "" : resolution.source().canonicalText());
            values.put("originalActivation", resolution.activationState() == null ? "" : resolution.activationState().wireName());
            values.put("originalFingerprint", resolution.fingerprint().canonicalText());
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
        Set<String> allowed = switch (kind) {
            case STATUS, SCHEMA -> Set.of("resource", "expectedRevision", "mutationId");
            case USAGES -> Set.of("resource", "expectedRevision", "mutationId", "cursor", "limit");
            case RESOLVE -> Set.of("resource", "expectedRevision", "mutationId", "originalClientId", "originalRequestId",
                "originalEpoch", "originalContract", "originalCatalog", "originalOperation", "originalSource", "originalActivation", "originalFingerprint");
            case CREATE -> values.containsKey("presentation")
                ? Set.of("resource", "expectedRevision", "mutationId", "payload", "payloadHash", "presentation")
                : Set.of("resource", "expectedRevision", "mutationId", "payload", "payloadHash");
            case SAVE -> Set.of("resource", "expectedRevision", "mutationId", "payload", "payloadHash");
        };
        if (!allowed.equals(values.keySet())) {
            throw new IllegalArgumentException("Unexpected authoring query fields");
        }
        CanonicalPayload<Map<String, Object>> payload = null;
        if (kind == Kind.CREATE || kind == Kind.SAVE) {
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
            Long.parseLong((String) values.get("expectedRevision")), UUID.fromString((String) values.get("mutationId")), payload,
            kind == Kind.RESOLVE ? new Resolution((String) values.get("originalClientId"), UUID.fromString((String) values.get("originalRequestId")),
                Long.parseLong((String) values.get("originalEpoch")), version((String) values.get("originalContract")),
                CatalogCacheKey.parseCanonicalText((String) values.get("originalCatalog")), ResourceOperationKind.valueOf((String) values.get("originalOperation")),
                "".equals(values.get("originalSource")) ? null : ServerResourceLocator.parseCanonicalText((String) values.get("originalSource")),
                "".equals(values.get("originalActivation")) ? null : ResourceActivationState.fromWireName((String) values.get("originalActivation")),
                new ContentHash((String) values.get("originalFingerprint"))) : null,
            values.containsKey("presentation") ? presentation(values.get("presentation")) : null,
            kind == Kind.USAGES ? new Page((String) values.get("cursor"), new BigDecimal(values.get("limit").toString()).intValueExact()) : null);
    }

    private static ResourcePresentationIntent presentation(Object value) {
        if (!(value instanceof Map<?, ?> fields) || !fields.keySet().equals(Set.of("displayName", "path", "sortOrder"))
            || !(fields.get("displayName") instanceof String name) || !(fields.get("path") instanceof String path)
            || !(fields.get("sortOrder") instanceof Number order)) {
            throw new IllegalArgumentException("Resource presentation is invalid");
        }
        return new ResourcePresentationIntent(name, path, new BigDecimal(order.toString()).intValueExact());
    }

    private static CatalogVersion version(String text) {
        String[] parts = Objects.requireNonNull(text).split("\\.", -1);
        if (parts.length != 2) throw new IllegalArgumentException("Original contract is invalid");
        CatalogVersion version = new CatalogVersion(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        if (!version.toString().equals(text)) throw new IllegalArgumentException("Original contract is invalid");
        return version;
    }

    public record Resolution(String clientId, UUID requestId, long authorityEpoch, CatalogVersion contractVersion,
                             CatalogCacheKey catalogKey, ResourceOperationKind operation, ServerResourceLocator source,
                             ResourceActivationState activationState, ContentHash fingerprint) {
        public Resolution {
            if (clientId == null || clientId.isBlank() || clientId.length() > 2048
                || authorityEpoch < 1L || catalogKey == null || catalogKey.canonicalText().length() > 2048
                || source != null && source.canonicalText().length() > 2048) {
                throw new IllegalArgumentException("Original mutation identity is invalid");
            }
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(contractVersion);
            Objects.requireNonNull(fingerprint);
            if (!Set.of(ResourceOperationKind.CREATE, ResourceOperationKind.SAVE, ResourceOperationKind.DELETE,
                ResourceOperationKind.DUPLICATE, ResourceOperationKind.ACTIVATE, ResourceOperationKind.RENAME).contains(operation)
                || (operation == ResourceOperationKind.DUPLICATE) != (source != null)
                || (operation == ResourceOperationKind.ACTIVATE) != (activationState != null)) {
                throw new IllegalArgumentException("Original mutation operation is invalid");
            }
        }

        public static Resolution from(ProtocolEnvelope<Map<String, Object>> original, String clientId, String catalogKey) {
            if (original.kind() != ProtocolEnvelope.Kind.REQUEST || !(original.body() instanceof ProtocolBody.ResourceRequest request)) {
                throw new IllegalArgumentException("Original mutation request is invalid");
            }
            return new Resolution(clientId, original.requestId(), original.authorityEpoch(), original.contractVersion(),
                CatalogCacheKey.parseCanonicalText(catalogKey), request.operation().kind(),
                request.operation() instanceof ResourceDuplicateRequest duplicate ? duplicate.source() : null,
                request.operation() instanceof ResourceActivateRequest activate ? activate.targetState() : null,
                fingerprint(original, clientId, catalogKey));
        }

        public static ContentHash fingerprint(ProtocolEnvelope<Map<String, Object>> original, String clientId, String catalogKey) {
            String canonical = new ProtocolEnvelopeCodec<>(ResourcePayloadCodecs.json()).encodeText(original);
            return new ContentHash(CanonicalJson.sha256("resource-no-admission-v1",
                Map.of("clientId", clientId, "catalogKey", catalogKey, "envelope", canonical)));
        }
    }

    public enum Kind { CREATE, SAVE, STATUS, RESOLVE, SCHEMA, USAGES }
}
