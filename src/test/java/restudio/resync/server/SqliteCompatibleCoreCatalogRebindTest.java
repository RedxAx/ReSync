package restudio.resync.server;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.function.FunctionLocator;
import restudio.resync.flow.function.FunctionRevision;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.OpaqueData;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.protocol.ResourceActivationState;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;
import restudio.resync.flow.type.TypedValue;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.storage.StorageSafety;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteCompatibleCoreCatalogRebindTest {
    private static final ServerId SERVER = ServerId.deterministic("sqlite-compatible-core-catalog-rebind-test");
    private static final CatalogBinding SOURCE = new CatalogBinding(54L, new ContentHash("a".repeat(64)),
        new ContentHash("b".repeat(64)));
    private static final CatalogBinding TARGET = new CatalogBinding(55L, new ContentHash("d".repeat(64)),
        new ContentHash("c".repeat(64)));
    private static final UUID SOURCE_MUTATION = UUID.fromString("11111111-1111-4111-8111-111111111111");

    @Test
    void advancesReceiptBoundHistoricalGraphOnceAndReplaysAsSteadyState(@TempDir Path root) throws Exception {
        for (String type : List.of("command", "flow", "function")) {
            assertForwardRebindAndReplay(root.resolve(type), type, true);
        }
    }

    @Test
    void advancesReceiptlessHistoricalGraphOnceAndReplaysAsSteadyState(@TempDir Path root) throws Exception {
        for (String type : List.of("command", "flow", "function")) {
            assertForwardRebindAndReplay(root.resolve("receiptless-" + type), type, false);
        }
    }

    @Test
    void settlesReceiptlessLiveCoreAlreadyOnTheFinalBinding(@TempDir Path root) throws Exception {
        for (String type : List.of("command", "flow", "function")) {
            Path database = root.resolve(type).resolve("runtime/resource-mutations.json");
            ServerResourceLocator resource = resource(type);
            TestCoreAuthority core = new TestCoreAuthority(source(type), SOURCE, true);
            try (FileProtocolResourceMutationAuthority authority = openDeferred(database, core)) {
                authority.settleCatalogBinding(SOURCE);
                assertTrue(authority.durable());
                assertEquals(6L, authority.load(resource).revision());
                assertEquals(SOURCE, CoreCatalogCompatibilityRebind.graph(core.current).catalogBinding());
            }
            assertEquals(0, readAuthority(database).getAsJsonArray("mutations").size());
        }
    }

    private static void assertForwardRebindAndReplay(Path root, String type, boolean seedReceipt) throws Exception {
        Path database = root.resolve("runtime/resource-mutations.json");
        ServerResourceLocator resource = resource(type);
        TestCoreAuthority core = new TestCoreAuthority(source(type), SOURCE, true);
        try (FileProtocolResourceMutationAuthority authority = open(database, core)) {
            assertEquals(6L, authority.load(resource).revision());
        }
        if (seedReceipt) {
            seedSourceReceipt(database, resource);
        }
        core.active = TARGET;

        UUID rebindMutation;
        try (FileProtocolResourceMutationAuthority authority = open(database, core)) {
            var loaded = authority.load(resource);
            assertEquals(7L, loaded.revision());
            assertEquals(7L, CoreCatalogCompatibilityRebind.graph(core.current).revision());
            assertEquals(TARGET, CoreCatalogCompatibilityRebind.graph(core.current).catalogBinding());
            if ("function".equals(type)) {
                assertEquals(7L, core.current.functionSourceDocument().signature().revision().value());
            }
            rebindMutation = loaded.mutationId();
        }

        try (FileProtocolResourceMutationAuthority authority = open(database, core)) {
            assertEquals(7L, authority.load(resource).revision());
            assertEquals(rebindMutation, authority.load(resource).mutationId());
        }
        List<JsonObject> receipts = readAuthority(database).getAsJsonArray("mutations").asList().stream()
            .map(JsonElement::getAsJsonObject).filter(row -> CoreCatalogCompatibilityRebind.PROOF_ACTOR.equals(row.get("actorId").getAsString())).toList();
        assertEquals(1, receipts.size());
        assertEquals("APPLIED", receipts.getFirst().get("status").getAsString());
        try (FileProtocolResourceMutationAuthority authority = openDeferred(database, core)) {
            authority.settleCatalogBinding(TARGET);
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(resource).revision());
            assertEquals(rebindMutation, authority.load(resource).mutationId());
        }
    }

    @Test
    void settlesLegacyResourceOwnersOnceAndPreservesTheReceiptOnReopen(@TempDir Path root) throws Exception {
        Path database = root.resolve("runtime/resource-mutations.json");
        ServerResourceLocator resource = resource("command");
        ServerResourceLocator gui = new ServerResourceLocator(SERVER,
            ContractRef.of(OwnerId.of("builtin"), ResourceTypeId.of("gui")), "observatory", Map.of("future", true));
        PinId pin = PinId.of("gui");
        GraphNode node = new GraphNode(NodeInstanceId.of(UUID.randomUUID()),
            ContractRef.of(OwnerId.of("restudio.resync"), NodeId.of("gui_open")), 2,
            Map.of(pin, new PinValue(pin, TypedValue.locator(TypeExpr.resource(TypeReference.of("builtin", "gui")), gui))));
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 6L, SOURCE, Set.of(), List.of(node),
            List.of(), List.of(), List.of(), OpaqueData.of(Map.of("preserve", true)));
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        CoreGraphStorageBoundary.Decoded source = boundary.decode(boundary.encode(graph,
            new CoreGraphStorageBoundary.AssetMetadata("command", 6L, SOURCE_MUTATION, ResourceActivationState.ACTIVE)), resource);
        TestCoreAuthority core = new TestCoreAuthority(source, SOURCE, true);
        try (FileProtocolResourceMutationAuthority authority = open(database, core)) {
            assertEquals(6L, authority.load(resource).revision());
        }
        core.active = TARGET;
        UUID mutation;
        try (FileProtocolResourceMutationAuthority authority = openDeferred(database, core)) {
            authority.settleCatalogBinding(TARGET);
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(resource).revision());
            mutation = authority.load(resource).mutationId();
            TypedValue value = core.current.graphDocument().nodes().getFirst().values().get(pin).value();
            assertEquals(TypeExpr.resource(TypeReference.of("restudio.resync", "gui")), value.type());
            assertEquals("restudio.resync", value.locator().owner().value());
            assertEquals(gui.id(), value.locator().id());
            assertEquals(gui.unknown(), value.locator().unknown());
        }
        try (FileProtocolResourceMutationAuthority authority = openDeferred(database, core)) {
            authority.settleCatalogBinding(TARGET);
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(resource).revision());
            assertEquals(mutation, authority.load(resource).mutationId());
        }
    }

    @Test
    void leavesAValidatorRejectedHistoricalGraphUntouched(@TempDir Path root) throws Exception {
        Path database = root.resolve("runtime/resource-mutations.json");
        ServerResourceLocator resource = resource("command");
        TestCoreAuthority core = new TestCoreAuthority(source("command"), SOURCE, true);
        try (FileProtocolResourceMutationAuthority authority = open(database, core)) {
            authority.load(resource);
        }
        seedSourceReceipt(database, resource);
        core.active = TARGET;
        core.accept = false;

        try (FileProtocolResourceMutationAuthority authority = open(database, core)) {
            assertEquals(6L, authority.load(resource).revision());
            assertEquals(SOURCE, CoreCatalogCompatibilityRebind.graph(core.current).catalogBinding());
        }
        assertEquals(0L, readAuthority(database).getAsJsonArray("mutations").asList().stream()
            .map(JsonElement::getAsJsonObject).filter(row -> CoreCatalogCompatibilityRebind.PROOF_ACTOR.equals(row.get("actorId").getAsString())).count());
    }

    private static FileProtocolResourceMutationAuthority open(Path database, TestCoreAuthority core) {
        return open(database, core, FileProtocolResourceMutationAuthority.CatalogStartup.IMMEDIATE);
    }

    private static FileProtocolResourceMutationAuthority openDeferred(Path database, TestCoreAuthority core) {
        return open(database, core, FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED);
    }

    private static FileProtocolResourceMutationAuthority open(Path database, TestCoreAuthority core,
                                                                FileProtocolResourceMutationAuthority.CatalogStartup startup) {
        FlowResourceRegistry registry = new FlowResourceRegistry();
        registry.addCoreMutationListener(ignored -> {
        });
        return new FileProtocolResourceMutationAuthority(registry, SERVER, database, core, ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), registry, startup);
    }

    private static void seedSourceReceipt(Path database, ServerResourceLocator resource) throws Exception {
        JsonObject document = readAuthority(database);
        JsonObject state = authorityRow(document, "states", "resource", resource.canonicalText());
        JsonObject receipt = new JsonObject();
        receipt.addProperty("mutationId", SOURCE_MUTATION.toString());
        receipt.addProperty("actorId", "fixture");
        receipt.addProperty("fingerprint", StorageSafety.sha256("fixture"));
        receipt.addProperty("operation", "SAVE");
        receipt.addProperty("requestedResource", resource.canonicalText());
        receipt.addProperty("responseResource", resource.canonicalText());
        receipt.addProperty("targetResource", resource.canonicalText());
        receipt.addProperty("expectedRevision", 5L);
        receipt.addProperty("preconditionHash", "");
        receipt.addProperty("status", "APPLIED");
        receipt.addProperty("resultRevision", state.get("revision").getAsLong());
        receipt.addProperty("resultMutationId", SOURCE_MUTATION.toString());
        receipt.add("resultHash", state.get("payloadHash").deepCopy());
        receipt.addProperty("resultDeleted", false);
        receipt.add("resultActivationState", state.get("activationState").deepCopy());
        receipt.add("resultAssetHash", state.get("assetHash").deepCopy());
        receipt.add("resultCorePayloadHash", state.get("corePayloadHash").deepCopy());
        receipt.add("resultCorePayloadKind", state.get("corePayloadKind").deepCopy());
        receipt.addProperty("sequence", 1L);
        receipt.addProperty("errorCode", "");
        receipt.addProperty("errorMessage", "");
        receipt.addProperty("createdAt", 1L);
        receipt.addProperty("updatedAt", 1L);
        document.getAsJsonArray("mutations").add(receipt);
        document.addProperty("mutationSequence", 1L);
        JsonObject transition = new JsonObject();
        transition.addProperty("published", true);
        document.getAsJsonObject("transitions").add(SOURCE_MUTATION.toString(), transition);
        writeAuthority(database, document);
    }

    private static CoreGraphStorageBoundary.Decoded source(String type) {
        ServerResourceLocator resource = resource(type);
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 6L, SOURCE, Set.of(), List.of(),
            List.of(), List.of(), List.of(), OpaqueData.of(Map.of("preserve", true)));
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        CoreGraphStorageBoundary.AssetMetadata metadata = new CoreGraphStorageBoundary.AssetMetadata(type, 6L,
            SOURCE_MUTATION, ResourceActivationState.ACTIVE);
        byte[] encoded = "function".equals(type)
            ? boundary.encode(new FunctionSourceDocument(new FunctionSignature(new FunctionLocator(resource),
                new FunctionRevision(6L), List.of(), List.of(), Map.of()), graph, OpaqueData.empty()), metadata, resource)
            : boundary.encode(graph, metadata, resource);
        return boundary.decode(encoded, resource);
    }

    private static ServerResourceLocator resource(String type) {
        return new ServerResourceLocator(SERVER,
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(type)), "historical");
    }

    private static final class TestCoreAuthority implements CoreGraphResourceAuthority {
        private final CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        private CoreGraphStorageBoundary.Decoded current;
        private CatalogBinding active;
        private boolean accept;

        private TestCoreAuthority(CoreGraphStorageBoundary.Decoded current, CatalogBinding active, boolean accept) {
            this.current = current;
            this.active = active;
            this.accept = accept;
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public Optional<CoreGraphStorageBoundary.Decoded> load(ServerResourceLocator resource) {
            return Optional.ofNullable(current);
        }

        @Override
        public Optional<CatalogBinding> activeCatalogBinding() {
            return Optional.of(active);
        }

        @Override
        public List<CoreGraphResourceState> list(String type) {
            return current != null && type.equals(current.envelope().resourceType())
                ? List.of(CoreGraphResourceState.live(current)) : List.of();
        }

        @Override
        public Optional<CoreGraphResourceState> state(ServerResourceLocator resource) {
            return Optional.ofNullable(current).map(CoreGraphResourceState::live);
        }

        @Override
        public void validateSave(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded canonicalEnvelope) {
            if (!accept || !active.equals(CoreCatalogCompatibilityRebind.graph(canonicalEnvelope).catalogBinding())) {
                throw new IllegalArgumentException("The candidate is not resolvable under the active publication");
            }
            if (TARGET.equals(active) && CoreCatalogCompatibilityRebind.graph(canonicalEnvelope).nodes().stream()
                .flatMap(node -> node.values().values().stream()).map(PinValue::value)
                .anyMatch(value -> value.locator() != null && value.locator().owner().equals(OwnerId.of("builtin")))) {
                throw new IllegalArgumentException("The resource owner does not match the active catalog");
            }
        }

        @Override
        public CoreGraphStorageBoundary.Decoded save(ServerResourceLocator resource, byte[] canonicalEnvelope,
                                                      UUID mutationId, long expectedRevision,
                                                      ContentHash payloadChecksum) {
            CoreGraphStorageBoundary.Decoded candidate = boundary.decode(canonicalEnvelope, resource);
            validateSave(resource, candidate);
            if (current.envelope().assetRevision() != expectedRevision
                || candidate.envelope().assetRevision() != expectedRevision + 1L
                || !mutationId.toString().equals(candidate.envelope().assetMutationId())
                || !payloadChecksum.equals(candidate.envelope().assetHash())) {
                throw new IllegalStateException("The compatible Core rebind save identity is invalid");
            }
            current = candidate;
            return current;
        }

        @Override
        public CoreGraphStorageBoundary.CoreGraphTombstone delete(ServerResourceLocator resource, UUID mutationId,
                                                                   long expectedRevision,
                                                                   ContentHash payloadChecksum) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CoreGraphStorageBoundary.Decoded activate(ServerResourceLocator resource,
                                                          ResourceActivationState activationState, UUID mutationId,
                                                          long expectedRevision, ContentHash payloadChecksum) {
            throw new UnsupportedOperationException();
        }
    }

    private static JsonObject readAuthority(Path file) throws Exception {
        JsonObject document = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertEquals(FileProtocolResourceMutationAuthority.SCHEMA, document.get("schema").getAsString());
        assertEquals(2, document.get("version").getAsInt());
        return document;
    }

    private static JsonObject authorityRow(JsonObject document, String collection, String field, String value) {
        List<JsonObject> rows = document.getAsJsonArray(collection).asList().stream().map(JsonElement::getAsJsonObject)
            .filter(row -> value.equals(row.get(field).getAsString())).toList();
        assertEquals(1, rows.size());
        return rows.getFirst();
    }

    private static void writeAuthority(Path file, JsonObject document) throws Exception {
        AtomicFiles.write(file, document.toString().getBytes(StandardCharsets.UTF_8));
    }
}
