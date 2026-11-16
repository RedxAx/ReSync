package restudio.resync.server;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.core.ConnectionInfo;
import restudio.resync.core.ConnectionState;
import restudio.resync.core.Session;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.migration.LegacyRuntimeActivationGate;
import restudio.resync.flow.protocol.CanonicalPayload;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.ProtocolEnvelope;
import restudio.resync.flow.protocol.ResourceCreateRequest;
import restudio.resync.flow.protocol.ResourceDocument;
import restudio.resync.flow.protocol.ResourceDuplicateRequest;
import restudio.resync.flow.protocol.ResourceOperation;
import restudio.resync.flow.protocol.ResourcePresentationIntent;
import restudio.resync.flow.protocol.ResourceSaveRequest;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.modules.flow.FlowResourceAdapter;
import restudio.resync.modules.flow.FlowResourceCommitListener;
import restudio.resync.modules.flow.FlowResourceKey;
import restudio.resync.modules.flow.FlowResourceMutationListener;
import restudio.resync.modules.flow.FlowResourceMutationStamp;
import restudio.resync.modules.flow.FlowResourcePacketRouter;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.protocol.FrameSender;
import restudio.resync.protocol.ReSyncProtocolContract;
import restudio.resync.resources.ReSyncManagedResource;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.security.ClientIdentity;
import restudio.resync.storage.AssetPersistenceGate;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.worldgen.WorldGenProjectStorage;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.registry.WorldGenNodeDefinitions;
import restudio.resync.worldgen.registry.WorldGenNodeRegistry;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteProtocolWorldGenDuplicateAdmissionTest {
    private static final Gson GSON = new Gson();
    private static final ServerId SERVER = ServerId.deterministic("worldgen-duplicate-admission");

    @Test
    void aggregateWorldGenDuplicateAdmitsSourceTargetAndProjectMetadata(@TempDir Path directory) throws Exception {
        FlowResourceRegistry registry = new FlowResourceRegistry();
        registry.register(new AggregateWorldGenAdapter());
        ServerResourceLocator source = resource("source");
        ServerResourceLocator target = resource("target");
        ResourceDuplicateRequest duplicate = new ResourceDuplicateRequest(source, target, 4L, UUID.randomUUID());

        try (FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            registry, SERVER, directory.resolve("authority").resolve("resource.json"), CoreGraphResourceAuthority.unavailable(),
            ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), registry)) {
            Method commandFactory = FileProtocolResourceMutationAuthority.class.getDeclaredMethod(
                "command", ProtocolEnvelope.class, ResourceOperation.class);
            commandFactory.setAccessible(true);
            Object command = commandFactory.invoke(authority, null, duplicate);
            Method mutationKeys = FileProtocolResourceMutationAuthority.class.getDeclaredMethod("mutationKeys", command.getClass());
            mutationKeys.setAccessible(true);

            @SuppressWarnings("unchecked")
            List<FlowResourceKey> keys = (List<FlowResourceKey>) mutationKeys.invoke(authority, command);
            assertEquals(3, keys.size());
            assertEquals(Set.of(
                new FlowResourceKey(ReSyncResourceCatalog.WORLDGEN, source.id()),
                new FlowResourceKey(ReSyncResourceCatalog.WORLDGEN, target.id()),
                new FlowResourceKey(ReSyncResourceCatalog.PROJECT_METADATA, SERVER.canonicalText())), Set.copyOf(keys));
        }
    }

    @Test
    void projectMetadataDuplicateCanonicalizesAliasSourceAndTarget(@TempDir Path directory) throws Exception {
        FlowResourceRegistry registry = new FlowResourceRegistry();
        ServerResourceLocator alias = projectMetadata("project");
        ServerResourceLocator canonical = projectMetadata(SERVER.canonicalText());
        UUID mutationId = UUID.randomUUID();
        ResourceDuplicateRequest duplicate = new ResourceDuplicateRequest(alias, canonical, 4L, mutationId);
        ResourceDuplicateRequest reversed = new ResourceDuplicateRequest(canonical, alias, 4L, mutationId);

        try (FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            registry, SERVER, directory.resolve("authority").resolve("resource.json"), CoreGraphResourceAuthority.unavailable(),
            ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), registry)) {
            Method commandFactory = FileProtocolResourceMutationAuthority.class.getDeclaredMethod(
                "command", ProtocolEnvelope.class, ResourceOperation.class);
            commandFactory.setAccessible(true);
            Object command = commandFactory.invoke(authority, null, duplicate);
            Object reversedCommand = commandFactory.invoke(authority, null, reversed);
            Method sourceAccessor = command.getClass().getDeclaredMethod("source");
            Method resourceAccessor = command.getClass().getDeclaredMethod("resource");
            Method responseAccessor = command.getClass().getDeclaredMethod("responseResource");
            Method fingerprint = FileProtocolResourceMutationAuthority.class.getDeclaredMethod(
                "fingerprint", command.getClass(), String.class);
            sourceAccessor.setAccessible(true);
            resourceAccessor.setAccessible(true);
            responseAccessor.setAccessible(true);
            fingerprint.setAccessible(true);

            assertEquals(canonical, sourceAccessor.invoke(command));
            assertEquals(canonical, resourceAccessor.invoke(command));
            assertEquals(canonical, responseAccessor.invoke(command));
            assertEquals(fingerprint.invoke(authority, command, "client"),
                fingerprint.invoke(authority, reversedCommand, "client"));
        }
    }

    @Test
    void worldGenDuplicatePersistsAtomicStateAndReplaysAfterCallbackLossAndRestart(@TempDir Path directory) throws Exception {
        Path assets = directory.resolve("assets");
        Path database = directory.resolve("resource.json");
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(assets, GSON)) {
            AssetPersistenceGate persistenceGate = new AssetPersistenceGate(directory);
            FlowStorage storage = new FlowStorage(directory.toFile(), LegacyRuntimeActivationGate.runtime(directory), persistenceGate,
                SERVER, coordinator);
            WorldGenProjectStorage worldGenStorage = new WorldGenProjectStorage(directory.toFile(), LegacyRuntimeActivationGate.runtime(directory),
                persistenceGate, coordinator);
            try {
                FlowResourceRegistry registry = new FlowResourceRegistry();
                registry.setCommitListener(new FlowResourceCommitListener() {
                    @Override
                    public void saved(String type, String resourceId, String payload) {
                    }

                    @Override
                    public void deleted(String type, String resourceId) {
                    }
                });
                FlowResourcePacketRouter router = new FlowResourcePacketRouter(storage, null, null, null,
                    null, null, null, registry, ignored -> {
                });
                router.registerExternalLifecycle(worldGenStorage, null);
                WorldGenNodeDefinitions.registerDefaults(WorldGenNodeRegistry.getInstance());
                FlowResourceAdapter<WorldGenProject> worldGenAdapter = adapter(registry, ReSyncResourceCatalog.WORLDGEN);

                ServerResourceLocator sourceResource = resource("protocol-source");
                ServerResourceLocator targetResource = resource("protocol-target");
                WorldGenProject source = worldGenProject(sourceResource.id());
                UUID sourceMutation = UUID.fromString("20000000-0000-4000-8000-000000000002");
                ResourcePresentationIntent sourcePresentation = new ResourcePresentationIntent(
                    "Protocol Source", "WorldGen/protocol-source.json", 5);
                ProtocolEnvelope<Map<String, Object>> create = envelope(sourceResource,
                    new ResourceCreateRequest<>(sourceResource, canonical(worldGenAdapter.serialize(source)), sourceMutation,
                        sourcePresentation));
                UUID duplicateMutation = UUID.fromString("30000000-0000-4000-8000-000000000003");
                ProtocolEnvelope<Map<String, Object>> duplicate = envelope(targetResource,
                    new ResourceDuplicateRequest(sourceResource, targetResource, 1L, duplicateMutation));

                FlowResourceMutationStamp sourceStamp;
                String sourceJson;
                ResourceDocument<Map<String, Object>> firstDocument;
                long committedSequence;
                ResourceSaveRequest<Map<String, Object>> save;
                JsonObject interruptedAuthority;
                try (FileProtocolResourceMutationAuthority authority = authority(registry, database, coordinator)) {
                    ProtocolEnvelopeDispatchResult created = mutate(authority, create);
                    assertTrue(created.handled(), created.code() + ": " + created.message());
                    sourceStamp = worldGenAdapter.readMutationStamp(sourceResource.id());
                    sourceJson = worldGenAdapter.serialize(worldGenAdapter.get(sourceResource.id()));
                    assertEquals(canonical(statePayload(database, sourceResource)).value(), canonical(sourceJson).value());
                    AtomicBoolean failPublication = new AtomicBoolean(true);
                    registry.setMutationListener(new FlowResourceMutationListener() {
                        @Override
                        public void saved(String type, String resourceId, String payload) {
                            if (failPublication.getAndSet(false)) {
                                throw new IllegalStateException("callback lost");
                            }
                        }

                        @Override
                        public void deleted(String type, String resourceId) {
                        }
                    });

                    ProtocolEnvelopeDispatchResult first = mutate(authority, duplicate);
                    assertFalse(first.handled());
                    assertEquals("RESOURCE_MUTATION_PENDING", first.code());
                    firstDocument = authority.load(targetResource);
                    assertEquals(targetResource, firstDocument.resource());
                    assertEquals(1L, firstDocument.revision());
                    assertEquals(duplicateMutation, firstDocument.mutationId());
                    assertEquals(targetResource.id(), firstDocument.payload().get("id"));
                    assertEquals(sourceStamp, worldGenAdapter.readMutationStamp(sourceResource.id()));
                    assertEquals(sourceJson, worldGenAdapter.serialize(worldGenAdapter.get(sourceResource.id())));
                    assertTrue(Files.isRegularFile(assets.resolve(ReSyncResourceCatalog.defaultFolder(ReSyncResourceCatalog.WORLDGEN))
                        .resolve("protocol-target.json")));
                    assertWorldGenMetadata(assets.resolve("project.json"), sourceResource.id(), targetResource.id());
                    assertDurableDuplicateState(database, sourceResource, targetResource, sourceStamp, duplicateMutation,
                        firstDocument, storage);
                    committedSequence = coordinator.read(AssetTransactionCoordinator.Snapshot::rootSequence);

                    ProtocolEnvelopeDispatchResult callbackLossReplay = mutate(authority, duplicate);
                    assertTrue(callbackLossReplay.handled(), callbackLossReplay.code() + ": " + callbackLossReplay.message());
                    assertEquals(firstDocument, document(callbackLossReplay));
                    assertEquals(committedSequence, coordinator.read(AssetTransactionCoordinator.Snapshot::rootSequence).longValue());
                }

                try (FileProtocolResourceMutationAuthority authority = authority(registry, database, coordinator)) {
                    ProtocolEnvelopeDispatchResult restartReplay = mutate(authority, duplicate);
                    assertTrue(restartReplay.handled(), restartReplay.code() + ": " + restartReplay.message());
                    assertEquals(firstDocument, document(restartReplay));
                    assertEquals(committedSequence, coordinator.read(AssetTransactionCoordinator.Snapshot::rootSequence).longValue());
                    assertEquals(sourceStamp, worldGenAdapter.readMutationStamp(sourceResource.id()));
                    assertEquals(sourceJson, worldGenAdapter.serialize(worldGenAdapter.get(sourceResource.id())));
                    assertDurableDuplicateState(database, sourceResource, targetResource, sourceStamp, duplicateMutation,
                        firstDocument, storage);

                    UUID laterSave = UUID.randomUUID();
                    source.getSettings().setSeaLevel(61);
                    worldGenStorage.saveProject(source, laterSave, sourceStamp.revision());
                    ResourceDocument<Map<String, Object>> updated = authority.list(SERVER, sourceResource.type(), sourceResource.id()).getFirst();
                    assertEquals(sourceStamp.revision() + 1L, updated.revision());
                    assertEquals(laterSave, updated.mutationId());
                    assertEquals(61, ((Number) ((Map<?, ?>) updated.payload().get("settings")).get("seaLevel")).intValue());
                    assertEquals(updated, authority.load(sourceResource));

                    JsonObject draft = JsonParser.parseString(worldGenAdapter.serialize(source)).getAsJsonObject();
                    JsonObject nodes = draft.getAsJsonObject("terrainGraph").getAsJsonObject("nodes");
                    nodes.entrySet().forEach(entry -> {
                        entry.getValue().getAsJsonObject().remove("x");
                        entry.getValue().getAsJsonObject().remove("y");
                    });
                    draft.getAsJsonObject("settings").addProperty("seaLevel", 60);
                    save = new ResourceSaveRequest<>(sourceResource, updated.revision(),
                        canonical(draft.toString()), UUID.randomUUID());
                    interruptedAuthority = JsonParser.parseString(Files.readString(database)).getAsJsonObject();
                    ProtocolEnvelopeDispatchResult saved = mutate(authority, envelope(sourceResource, save));
                    assertTrue(saved.handled(), saved.code() + ": " + saved.message());
                    assertEquals(save.mutationId(), authority.load(sourceResource).mutationId());
                    JsonObject pending = persistedRow(database, "mutations", "mutationId", save.mutationId().toString());
                    pending.addProperty("status", "PENDING");
                    pending.addProperty("sequence", 0L);
                    pending.addProperty("resultHash", save.payloadHash().canonicalText());
                    pending.addProperty("resultPayload", ResourcePayloadCodecs.json().canonicalInput(save.payload()));
                    interruptedAuthority.getAsJsonArray("mutations").add(pending);
                }

                Files.writeString(database, GSON.toJson(interruptedAuthority));
                long beforeRecovery = coordinator.committedSequence();
                try (FileProtocolResourceMutationAuthority authority = authority(registry, database, coordinator)) {
                    ResourceDocument<Map<String, Object>> recovered = authority.load(sourceResource);
                    assertEquals(save.mutationId(), recovered.mutationId());
                    assertEquals(save.expectedRevision() + 1L, recovered.revision());
                    assertEquals("APPLIED", persistedRow(database, "mutations", "mutationId",
                        save.mutationId().toString()).get("status").getAsString());
                    assertEquals(beforeRecovery, coordinator.committedSequence());
                }
            } finally {
                worldGenStorage.closePersistence();
            }
        }
    }

    private static ServerResourceLocator resource(String id) {
        return new ServerResourceLocator(SERVER,
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(ReSyncResourceCatalog.WORLDGEN)), id);
    }

    private static ServerResourceLocator projectMetadata(String id) {
        return new ServerResourceLocator(SERVER,
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(ReSyncResourceCatalog.PROJECT_METADATA)), id);
    }

    private static FileProtocolResourceMutationAuthority authority(FlowResourceRegistry registry, Path database,
                                                                   AssetTransactionCoordinator coordinator) {
        return new FileProtocolResourceMutationAuthority(registry, SERVER, database,
            CoreGraphResourceAuthority.unavailable(), ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), registry,
            FileProtocolResourceMutationAuthority.CatalogStartup.IMMEDIATE, coordinator);
    }

    private static CanonicalPayload<Map<String, Object>> canonical(String serialized) {
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = GSON.fromJson(serialized, Map.class);
        return ResourcePayloadCodecs.json().canonicalize(payload);
    }

    private static ProtocolEnvelope<Map<String, Object>> envelope(ServerResourceLocator resource, ResourceOperation operation) {
        ContentHash payloadHash = operation instanceof ResourceCreateRequest<?> create ? create.payloadHash()
            : operation instanceof ResourceSaveRequest<?> save ? save.payloadHash() : null;
        long revision = operation instanceof ResourceDuplicateRequest duplicate ? duplicate.expectedRevision()
            : operation instanceof ResourceSaveRequest<?> save ? save.expectedRevision() : 0L;
        UUID mutationId = operation instanceof ResourceCreateRequest<?> create ? create.mutationId()
            : operation instanceof ResourceSaveRequest<?> save ? save.mutationId() : ((ResourceDuplicateRequest) operation).mutationId();
        return new ProtocolEnvelope<>(ProtocolEnvelope.Kind.REQUEST, ReSyncProtocolContract.GENERIC_RESOURCE_CONTRACT_VERSION,
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), SERVER, resource, revision, 1L,
            mutationId, ContractRef.of(OwnerId.of("restudio.resync"),
                OperationId.of("resource." + operation.kind().name().toLowerCase())),
            Set.of(ContractRef.of(OwnerId.of("restudio.resync"), CapabilityId.of("resources")),
                ReSyncProtocolContract.RESOURCE_CREATE_PRESENTATION_CAPABILITY),
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of("resource.document")), null, payloadHash,
            false, null, null, null, null, null, 0, ProtocolEnvelope.Status.ACCEPTED, List.of(), Map.of(),
            new ProtocolBody.ResourceRequest(operation));
    }

    private static ProtocolEnvelopeDispatchResult mutate(FileProtocolResourceMutationAuthority authority,
                                                           ProtocolEnvelope<Map<String, Object>> request) {
        ConnectionInfo connection = authenticatedConnection();
        return authority.mutate(connection, new Session("session", "client", connection,
            new ClientIdentity("client", "2.1.0")), request,
            ((ProtocolBody.ResourceRequest) request.body()).operation());
    }

    private static ConnectionInfo authenticatedConnection() {
        ConnectionInfo connection = new ConnectionInfo(null, new FrameSender() {
            @Override
            public void send(byte[] frame) {
            }

            @Override
            public void close(int code, String reason) {
            }
        }, 1);
        connection.setClientId("client");
        connection.setClientVersion("2.1.0");
        connection.setState(ConnectionState.AUTHENTICATED);
        connection.setProtocolResourceAccess(true);
        return connection;
    }

    @SuppressWarnings("unchecked")
    private static ResourceDocument<Map<String, Object>> document(ProtocolEnvelopeDispatchResult result) {
        ProtocolBody.ResourceDocumentResponse body = assertInstanceOf(ProtocolBody.ResourceDocumentResponse.class,
            result.response().body());
        return (ResourceDocument<Map<String, Object>>) (ResourceDocument<?>) body.document();
    }

    private static void assertWorldGenMetadata(Path metadataFile, String sourceId, String targetId) throws Exception {
        JsonObject metadata = JsonParser.parseString(Files.readString(metadataFile)).getAsJsonObject();
        Map<String, JsonObject> entries = new LinkedHashMap<>();
        metadata.getAsJsonArray("resources").forEach(element -> {
            JsonObject entry = element.getAsJsonObject();
            if (ReSyncResourceCatalog.WORLDGEN.equals(entry.get("type").getAsString())) {
                entries.put(entry.get("id").getAsString(), entry);
            }
        });
        assertEquals("WorldGen/protocol-source.json", entries.get(sourceId).get("path").getAsString());
        assertEquals("protocol-target.json", entries.get(targetId).get("path").getAsString());
    }

    private static void assertDurableDuplicateState(Path database, ServerResourceLocator source,
                                                     ServerResourceLocator target, FlowResourceMutationStamp sourceStamp,
                                                     UUID mutationId,
                                                     ResourceDocument<Map<String, Object>> targetDocument,
                                                     FlowStorage storage) throws Exception {
        assertState(database, source, sourceStamp.revision(), sourceStamp.mutationId(),
            new ContentHash(sourceStamp.payloadHash()), false);
        assertState(database, target, 1L, mutationId, targetDocument.payloadHash(), false);
        Map<?, ?> targetPayload = GSON.fromJson(statePayload(database, target), Map.class);
        assertEquals(target.id(), targetPayload.get("id"));
        FlowStorage.ResourceIdentity metadataIdentity = storage.readProjectMetadataIdentity(SERVER.canonicalText());
        assertEquals(mutationId.toString(), metadataIdentity.mutationId());
        ServerResourceLocator metadataResource = projectMetadata(SERVER.canonicalText());
        assertState(database, metadataResource, metadataIdentity.revision(), mutationId,
            new ContentHash(metadataIdentity.payloadHash()), false);
        Map<?, ?> metadataPayload = GSON.fromJson(statePayload(database, metadataResource), Map.class);
        List<?> resources = assertInstanceOf(List.class, metadataPayload.get("resources"));
        assertTrue(resources.stream().map(Map.class::cast).anyMatch(resource ->
            ReSyncResourceCatalog.WORLDGEN.equals(resource.get("type")) && target.id().equals(resource.get("id"))));
        JsonObject receipt = persistedRow(database, "mutations", "mutationId", mutationId.toString());
        assertEquals("DUPLICATE", receipt.get("operation").getAsString());
        assertEquals(target.canonicalText(), receipt.get("requestedResource").getAsString());
        assertEquals(target.canonicalText(), receipt.get("responseResource").getAsString());
        assertEquals(source.canonicalText(), receipt.get("sourceResource").getAsString());
        assertEquals(target.canonicalText(), receipt.get("targetResource").getAsString());
        assertEquals(1L, receipt.get("expectedRevision").getAsLong());
        assertEquals("APPLIED", receipt.get("status").getAsString());
        assertEquals(1L, receipt.get("resultRevision").getAsLong());
        assertEquals(mutationId.toString(), receipt.get("resultMutationId").getAsString());
        assertEquals(targetDocument.payloadHash().canonicalText(), receipt.get("resultHash").getAsString());
        assertFalse(receipt.get("resultDeleted").getAsBoolean());
    }

    private static void assertState(Path database, ServerResourceLocator resource, long revision,
                                    UUID mutationId, ContentHash payloadHash, boolean deleted) throws Exception {
        JsonObject state = persistedRow(database, "states", "resource", resource.canonicalText());
        assertEquals(revision, state.get("revision").getAsLong());
        if (mutationId != null) assertEquals(mutationId.toString(), state.get("mutationId").getAsString());
        if (payloadHash != null) assertEquals(payloadHash.canonicalText(), state.get("payloadHash").getAsString());
        assertEquals(deleted, state.get("deleted").getAsBoolean());
    }

    private static String statePayload(Path database, ServerResourceLocator resource) throws Exception {
        return persistedRow(database, "states", "resource", resource.canonicalText()).get("payload").getAsString();
    }

    private static JsonObject persistedRow(Path file, String collection, String field, String value) throws Exception {
        List<JsonObject> rows = JsonParser.parseString(Files.readString(file)).getAsJsonObject()
            .getAsJsonArray(collection).asList().stream().map(JsonElement::getAsJsonObject)
            .filter(row -> value.equals(row.get(field).getAsString())).toList();
        assertEquals(1, rows.size());
        return rows.getFirst();
    }

    private static WorldGenProject worldGenProject(String id) {
        WorldGenProject project = new WorldGenProject();
        project.setId(id);
        WorldGenGraph graph = new WorldGenGraph();
        Map<String, WorldGenNode> nodes = new LinkedHashMap<>();
        nodes.put("noise", new WorldGenNode("worldgen:simplex", 0, 0,
            Map.of("seed", 0, "frequency", 0.01f)));
        nodes.put("height", new WorldGenNode("worldgen:output_height", 160, 0, Map.of()));
        graph.setNodes(nodes);
        graph.setConnections(List.of(new WorldGenConnection("noise", "out", "height", "height")));
        project.setTerrainGraph(graph);
        return project;
    }

    @SuppressWarnings("unchecked")
    private static <T> FlowResourceAdapter<T> adapter(FlowResourceRegistry registry, String type) {
        return (FlowResourceAdapter<T>) registry.get(type);
    }

    private static final class AggregateWorldGenAdapter implements FlowResourceAdapter<JsonObject> {
        private final Gson gson = new Gson();

        @Override
        public ReSyncManagedResource descriptor() {
            return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.WORLDGEN);
        }

        @Override
        public JsonObject get(String id) {
            return null;
        }

        @Override
        public List<String> listIds() {
            return List.of();
        }

        @Override
        public JsonObject deserialize(String json) {
            return gson.fromJson(json, JsonObject.class);
        }

        @Override
        public String serialize(JsonObject value) {
            return gson.toJson(value);
        }

        @Override
        public String id(JsonObject value) {
            return value != null && value.has("id") ? value.get("id").getAsString() : "";
        }

        @Override
        public void save(JsonObject value) {
        }

        @Override
        public void delete(String id) {
        }

        @Override
        public boolean supportsAuthoritativeMutationIdentity() {
            return true;
        }

        @Override
        public boolean supportsAggregateCreate() {
            return true;
        }

        @Override
        public Set<String> supportedOperations() {
            return Set.of("discover", "query", "get", "create", "validate", "save", "update", "duplicate", "delete");
        }
    }
}
