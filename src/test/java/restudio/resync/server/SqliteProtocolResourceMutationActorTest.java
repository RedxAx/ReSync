package restudio.resync.server;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.core.ConnectionInfo;
import restudio.resync.core.ConnectionState;
import restudio.resync.core.Session;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.protocol.CanonicalPayload;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.ProtocolEnvelope;
import restudio.resync.flow.protocol.ResourceCreateRequest;
import restudio.resync.flow.protocol.ResourceOperation;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.modules.flow.FlowResourceAdapter;
import restudio.resync.modules.flow.FlowResourceCommitListener;
import restudio.resync.modules.flow.FlowResourceMutationStamp;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.protocol.FrameSender;
import restudio.resync.resources.ReSyncManagedResource;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.security.ClientIdentity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteProtocolResourceMutationActorTest {
    private static final ServerId SERVER = new ServerId(UUID.fromString("11111111-1111-4111-8111-111111111111"));
    private static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(new OwnerId("restudio.resync"),
        new ResourceTypeId(ReSyncResourceCatalog.GUI));

    @Test
    void exactReplayRequiresTheSameActor(@TempDir Path directory) {
        Map<String, JsonObject> values = new ConcurrentHashMap<>();
        FlowResourceRegistry registry = registry(values);
        ServerResourceLocator resource = resource("actor-replay");
        UUID mutationId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
        ProtocolEnvelope<Map<String, Object>> request = create(resource, "Draft", mutationId);

        try (FileProtocolResourceMutationAuthority authority = authority(registry, directory)) {
            ProtocolEnvelopeDispatchResult first = mutate(authority, request, "actor-a");
            assertTrue(first.handled(), first.code() + ": " + first.message());

            ProtocolEnvelopeDispatchResult replay = mutate(authority, request, "actor-b");
            assertFalse(replay.handled());
            assertEquals(409, replay.transportCode());
            assertEquals(FileProtocolResourceMutationAuthority.ACTOR_CONFLICT_CODE, replay.code());
            assertNull(replay.response());
        }
    }

    @Test
    void sameActorReplayRemainsIdempotentAfterRestart(@TempDir Path directory) {
        Map<String, JsonObject> values = new ConcurrentHashMap<>();
        FlowResourceRegistry registry = registry(values);
        ServerResourceLocator resource = resource("actor-restart");
        UUID mutationId = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
        ProtocolEnvelope<Map<String, Object>> request = create(resource, "Draft", mutationId);

        try (FileProtocolResourceMutationAuthority authority = authority(registry, directory)) {
            ProtocolEnvelopeDispatchResult first = mutate(authority, request, "actor-a");
            assertTrue(first.handled(), first.code() + ": " + first.message());
        }
        try (FileProtocolResourceMutationAuthority authority = authority(registry, directory)) {
            ProtocolEnvelopeDispatchResult replay = mutate(authority, request, "actor-a");
            assertTrue(replay.handled(), replay.code() + ": " + replay.message());
            ProtocolBody.ResourceDocumentResponse body = assertInstanceOf(ProtocolBody.ResourceDocumentResponse.class,
                replay.response().body());
            assertEquals(mutationId, body.document().mutationId());
            assertEquals(1, body.document().revision());
        }
    }


    @Test
    void pendingRecoveryUsesTheStoredActor(@TempDir Path directory) throws Exception {
        Path database = directory.resolve("resource.json");
        ServerResourceLocator resource = resource("pending-recovery");
        UUID mutationId = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        CanonicalPayload<Map<String, Object>> payload = ResourcePayloadCodecs.json().canonicalize(
            Map.of("id", resource.id(), "name", "Recovered"));
        writePendingReceipt(database, resource, mutationId, "stored-actor", payload);
        FlowResourceRegistry registry = registry(new ConcurrentHashMap<>());

        try (FileProtocolResourceMutationAuthority authority = authority(registry, directory)) {
            JsonObject recovered = (JsonObject) registry.get(ReSyncResourceCatalog.GUI).get(resource.id());
            assertEquals("Recovered", recovered.get("name").getAsString());
            assertEquals("stored-actor", registry.auditSnapshot().getLast().actor());
        }
    }

    private static FlowResourceRegistry registry(Map<String, JsonObject> values) {
        FlowResourceRegistry registry = new FlowResourceRegistry();
        registry.setCommitListener(new FlowResourceCommitListener() {
            @Override
            public void saved(String type, String resourceId, String payload) {
            }

            @Override
            public void deleted(String type, String resourceId) {
            }
        });
        registry.register(new FixtureAdapter(values));
        return registry;
    }

    private static FileProtocolResourceMutationAuthority authority(FlowResourceRegistry registry, Path directory) {
        return new FileProtocolResourceMutationAuthority(registry, SERVER, directory.resolve("resource.json"),
            CoreGraphResourceAuthority.unavailable(), AuthorityEpoch.fixed(1L));
    }

    private static ServerResourceLocator resource(String id) {
        return new ServerResourceLocator(SERVER, TYPE, id);
    }

    private static ProtocolEnvelope<Map<String, Object>> create(ServerResourceLocator resource, String name, UUID mutationId) {
        CanonicalPayload<Map<String, Object>> payload = ResourcePayloadCodecs.json().canonicalize(
            Map.of("id", resource.id(), "name", name));
        ResourceCreateRequest<Map<String, Object>> operation = new ResourceCreateRequest<>(resource, payload, mutationId);
        return envelope(resource, operation);
    }

    private static ProtocolEnvelope<Map<String, Object>> envelope(ServerResourceLocator resource, ResourceOperation operation) {
        ContentHash payloadHash = operation instanceof ResourceCreateRequest<?> create ? create.payloadHash() : null;
        UUID mutationId = operation instanceof ResourceCreateRequest<?> create ? create.mutationId() : null;
        return new ProtocolEnvelope<>(ProtocolEnvelope.Kind.REQUEST, new CatalogVersion(1, 0), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), SERVER, resource, 0, 1L, mutationId,
            ContractRef.of(new OwnerId("restudio.resync"), new OperationId("resource." + operation.kind().name().toLowerCase())),
            Set.of(ContractRef.of(new OwnerId("restudio.resync"), new CapabilityId("resources"))),
            ContractRef.of(new OwnerId("restudio.resync"), new ResourceTypeId("resource.document")), null, payloadHash, false,
            null, null, null, null, null, 0, ProtocolEnvelope.Status.ACCEPTED, List.of(), Map.of(),
            new ProtocolBody.ResourceRequest(operation));
    }

    private static ProtocolEnvelopeDispatchResult mutate(FileProtocolResourceMutationAuthority authority,
                                                          ProtocolEnvelope<Map<String, Object>> request, String actor) {
        ConnectionInfo connection = connection(actor);
        return authority.mutate(connection, session(connection, actor), request,
            ((ProtocolBody.ResourceRequest) request.body()).operation());
    }

    private static ConnectionInfo connection(String actor) {
        ConnectionInfo connection = new ConnectionInfo(null, new FrameSender() {
            @Override
            public void send(byte[] frame) {
            }

            @Override
            public void close(int code, String reason) {
            }
        }, 1);
        connection.setClientId(actor);
        connection.setClientVersion("2.1.0");
        connection.setState(ConnectionState.AUTHENTICATED);
        connection.setProtocolResourceAccess(true);
        return connection;
    }

    private static Session session(ConnectionInfo connection, String actor) {
        return new Session("session-" + actor, actor, connection, new ClientIdentity(actor, "2.1.0"));
    }


    private static void writePendingReceipt(Path database, ServerResourceLocator resource, UUID mutationId,
                                            String actor, CanonicalPayload<Map<String, Object>> payload) throws Exception {
        Files.createDirectories(database.getParent());
        try (FileProtocolResourceMutationAuthority ignored = new FileProtocolResourceMutationAuthority(
            new FlowResourceRegistry(), SERVER, database, CoreGraphResourceAuthority.unavailable(), AuthorityEpoch.fixed(1L))) {
        }
        JsonObject document = JsonParser.parseString(Files.readString(database)).getAsJsonObject();
        JsonObject receipt = new JsonObject();
        receipt.addProperty("mutationId", mutationId.toString());
        receipt.addProperty("actorId", actor);
        receipt.addProperty("fingerprint", "0".repeat(64));
        receipt.addProperty("operation", "CREATE");
        receipt.addProperty("requestedResource", resource.canonicalText());
        receipt.addProperty("responseResource", resource.canonicalText());
        receipt.addProperty("targetResource", resource.canonicalText());
        receipt.addProperty("expectedRevision", 0L);
        receipt.addProperty("preconditionHash", "");
        receipt.addProperty("status", "PENDING");
        receipt.addProperty("resultRevision", 1L);
        receipt.addProperty("resultMutationId", mutationId.toString());
        receipt.addProperty("resultHash", payload.checksum().canonicalText());
        receipt.addProperty("resultDeleted", false);
        receipt.addProperty("resultActivationState", "ACTIVE");
        receipt.addProperty("resultPayload", new Gson().toJson(payload.value()));
        receipt.addProperty("sequence", 0L);
        receipt.addProperty("errorCode", "");
        receipt.addProperty("errorMessage", "");
        receipt.addProperty("createdAt", Instant.now().toEpochMilli());
        receipt.addProperty("updatedAt", Instant.now().toEpochMilli());
        document.getAsJsonArray("mutations").add(receipt);
        AtomicFiles.write(database, document.toString().getBytes(StandardCharsets.UTF_8));
    }


    private static final class FixtureAdapter implements FlowResourceAdapter<JsonObject> {
        private final Map<String, JsonObject> values;
        private final Map<String, FlowResourceMutationStamp> stamps = new ConcurrentHashMap<>();

        private FixtureAdapter(Map<String, JsonObject> values) {
            this.values = values;
        }

        @Override
        public ReSyncManagedResource descriptor() {
            return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.GUI);
        }

        @Override
        public JsonObject get(String id) {
            JsonObject value = values.get(id);
            return value == null ? null : value.deepCopy();
        }

        @Override
        public List<String> listIds() {
            return List.copyOf(values.keySet());
        }

        @Override
        public JsonObject deserialize(String json) {
            return new Gson().fromJson(json, JsonObject.class);
        }

        @Override
        public String serialize(JsonObject value) {
            return value.toString();
        }

        @Override
        public String id(JsonObject value) {
            return value.get("id").getAsString();
        }

        @Override
        public void save(JsonObject value) {
            save(value, UUID.randomUUID(), currentRevision(id(value)));
        }

        @Override
        public boolean supportsAuthoritativeMutationIdentity() {
            return true;
        }

        @Override
        public void save(JsonObject value, UUID mutationId, long expectedRevision) {
            String id = id(value);
            long currentRevision = currentRevision(id);
            if (currentRevision != expectedRevision) {
                throw new IllegalStateException("Unexpected expected revision");
            }
            JsonObject copy = value.deepCopy();
            values.put(id, copy);
            stamps.put(id, new FlowResourceMutationStamp(ReSyncResourceCatalog.GUI, id, expectedRevision + 1L,
                mutationId, payloadHash(copy), false));
        }

        @Override
        public void delete(String id) {
            values.remove(id);
        }

        @Override
        public void delete(String id, UUID mutationId, long expectedRevision) {
            long currentRevision = currentRevision(id);
            if (currentRevision != expectedRevision || !values.containsKey(id)) {
                throw new IllegalStateException("Unexpected expected revision");
            }
            FlowResourceMutationStamp previous = stamps.get(id);
            values.remove(id);
            stamps.put(id, new FlowResourceMutationStamp(ReSyncResourceCatalog.GUI, id, expectedRevision + 1L,
                mutationId, previous.payloadHash(), true));
        }

        @Override
        public FlowResourceMutationStamp readMutationStamp(String id) {
            return stamps.get(id);
        }

        private long currentRevision(String id) {
            FlowResourceMutationStamp stamp = stamps.get(id);
            return stamp == null ? 0L : stamp.revision();
        }

        private String payloadHash(JsonObject value) {
            Map<String, Object> payload = new Gson().fromJson(value.toString(), Map.class);
            return ResourcePayloadCodecs.json().canonicalize(payload).checksum().canonicalText();
        }

        @Override
        public Set<String> supportedOperations() {
            return Set.of("discover", "query", "get", "create", "validate", "save", "update", "delete");
        }
    }
}
