package restudio.resync.server;

import org.junit.jupiter.api.Test;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.function.FunctionLocator;
import restudio.resync.flow.function.FunctionRevision;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.graph.FunctionBinding;
import restudio.resync.flow.graph.FunctionParameter;
import restudio.resync.flow.graph.GraphConnection;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphEndpoint;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.OpaqueData;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.graph.StringTemplatePins;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ConnectionId;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.FunctionParameterId;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreCatalogCompatibilityRebindTest {
    private static final ServerId SERVER = ServerId.deterministic("compatible-core-catalog-rebind-test");
    private static final ContentHash SOURCE_CHECKSUM = new ContentHash("a".repeat(64));
    private static final ContentHash TARGET_CHECKSUM = new ContentHash("d".repeat(64));
    private static final CatalogBinding SOURCE = new CatalogBinding(54L, SOURCE_CHECKSUM, new ContentHash("b".repeat(64)));
    private static final CatalogBinding TARGET = new CatalogBinding(55L, TARGET_CHECKSUM, new ContentHash("c".repeat(64)));
    private static final UUID SOURCE_MUTATION = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID REBIND_MUTATION = UUID.fromString("22222222-2222-4222-8222-222222222222");

    @Test
    void rebindsAGraphWithoutChangingTopologyOrOpaquePayload() {
        ServerResourceLocator resource = resource("command", "test");
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 6L, SOURCE, Set.of(), List.of(),
            List.of(), List.of(), List.of(), OpaqueData.of(Map.of("preserve", List.of("exact", 7L))));
        CoreGraphStorageBoundary.Decoded source = decoded(graph, "command", SOURCE_MUTATION);

        CoreGraphStorageBoundary.Decoded rebound = CoreCatalogCompatibilityRebind.project(source, TARGET,
            REBIND_MUTATION);

        assertTrue(CoreCatalogCompatibilityRebind.eligible(source, TARGET));
        assertEquals(7L, rebound.envelope().assetRevision());
        assertEquals(7L, rebound.graphDocument().revision());
        assertEquals(REBIND_MUTATION.toString(), rebound.envelope().assetMutationId());
        assertEquals(TARGET, rebound.graphDocument().catalogBinding());
        assertEquals(graph.nodes(), rebound.graphDocument().nodes());
        assertEquals(graph.connections(), rebound.graphDocument().connections());
        assertEquals(graph.variables(), rebound.graphDocument().variables());
        assertEquals(graph.functions(), rebound.graphDocument().functions());
        assertEquals(graph.requiredCapabilities(), rebound.graphDocument().requiredCapabilities());
        assertEquals(source.graphDocument().unknown(), rebound.graphDocument().unknown());
        assertEquals(source.envelope().assetActivationState(), rebound.envelope().assetActivationState());
        assertNotEquals(source.envelope().assetHash(), rebound.envelope().assetHash());
        assertFalse(CoreCatalogCompatibilityRebind.exactProjection(resource, source, rebound, TARGET));
        UUID expectedMutation = CoreCatalogCompatibilityRebind.mutationId(resource, source, TARGET);
        CoreGraphStorageBoundary.Decoded exact = CoreCatalogCompatibilityRebind.project(source, TARGET, expectedMutation);
        assertTrue(CoreCatalogCompatibilityRebind.exactProjection(resource, source, exact, TARGET));
        assertFalse(CoreCatalogCompatibilityRebind.exactProjection(resource, source, source, TARGET));
        assertFalse(CoreCatalogCompatibilityRebind.exactProjection(resource, source, exact,
            new CatalogBinding(56L, TARGET_CHECKSUM, new ContentHash("c".repeat(64)))));
    }

    @Test
    void rebindsAFunctionWithOneExactGraphAndSignatureRevisionAdvance() {
        ServerResourceLocator resource = resource("function", "historical");
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 9L, SOURCE, Set.of(), List.of(),
            List.of(), List.of(), List.of(), OpaqueData.of(Map.of("graph", true)));
        FunctionSignature signature = new FunctionSignature(new FunctionLocator(resource), new FunctionRevision(9L),
            List.of(), List.of(), Map.of("signature", "preserve"));
        FunctionSourceDocument function = new FunctionSourceDocument(signature, graph,
            OpaqueData.of(Map.of("source", "preserve")));
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        CoreGraphStorageBoundary.Decoded source = boundary.decode(boundary.encode(function,
            new CoreGraphStorageBoundary.AssetMetadata("function", 9L, SOURCE_MUTATION,
                ResourceActivationState.INACTIVE), resource), resource);

        CoreGraphStorageBoundary.Decoded rebound = CoreCatalogCompatibilityRebind.project(source, TARGET,
            REBIND_MUTATION);

        assertEquals(10L, rebound.functionSourceDocument().graph().revision());
        assertEquals(10L, rebound.functionSourceDocument().signature().revision().value());
        assertEquals(signature.inputs(), rebound.functionSourceDocument().signature().inputs());
        assertEquals(signature.outputs(), rebound.functionSourceDocument().signature().outputs());
        assertEquals(signature.unknown(), rebound.functionSourceDocument().signature().unknown());
        assertEquals(function.unknown(), rebound.functionSourceDocument().unknown());
        assertEquals(ResourceActivationState.INACTIVE, rebound.envelope().assetActivationState());
    }

    @Test
    void admitsChangedCatalogContentOnlyForAForwardGeneration() {
        ServerResourceLocator resource = resource("flow", "incompatible");
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 2L, SOURCE, Set.of(), List.of(),
            List.of(), List.of(), List.of(), OpaqueData.empty());
        CoreGraphStorageBoundary.Decoded source = decoded(graph, "flow", SOURCE_MUTATION);

        assertFalse(CoreCatalogCompatibilityRebind.eligible(source, SOURCE));
        assertFalse(CoreCatalogCompatibilityRebind.eligible(source,
            new CatalogBinding(53L, TARGET_CHECKSUM, new ContentHash("e".repeat(64)))));
        assertTrue(CoreCatalogCompatibilityRebind.eligible(source,
            new CatalogBinding(55L, new ContentHash("e".repeat(64)), new ContentHash("f".repeat(64)))));
        assertThrows(IllegalArgumentException.class, () -> CoreCatalogCompatibilityRebind.project(source,
            new CatalogBinding(53L, new ContentHash("e".repeat(64)), new ContentHash("f".repeat(64))),
            REBIND_MUTATION));
    }

    @Test
    void exactDependencyProjectionPreservesParametersDefaultsAndOpaqueValues() {
        ServerResourceLocator resource = resource("flow", "parent");
        ServerResourceLocator child = resource("function", "child");
        TypeExpr text = TypeExpr.named(new TypeReference("builtin", "text"));
        FunctionParameter parameter = new FunctionParameter(new FunctionParameterId(UUID.randomUUID()), "message", text,
            "Provides the message passed to this function.", TypedValue.value(text, "default"));
        FunctionBinding dependency = new FunctionBinding(child, 5L, List.of(parameter), List.of(),
            OpaqueData.of(Map.of("catalogRevision", 5L, "preserve", List.of("original", true))));
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 1L, SOURCE, Set.of(), List.of(),
            List.of(), List.of(), List.of(), List.of(dependency), OpaqueData.of(Map.of("body", "unchanged")));
        CoreGraphStorageBoundary.Decoded source = decoded(graph, "flow", SOURCE_MUTATION);
        Map<ServerResourceLocator, Long> revisions = Map.of(child, 6L);
        UUID mutation = CoreCatalogCompatibilityRebind.mutationId(resource, source, TARGET, revisions);
        CoreGraphStorageBoundary.Decoded projected = CoreCatalogCompatibilityRebind.project(source, TARGET, mutation, revisions);
        FunctionBinding pin = projected.graphDocument().functions().getFirst();

        assertEquals(6L, pin.revision());
        assertEquals(source.graphDocument().functions().getFirst().inputs(), pin.inputs());
        assertEquals(source.graphDocument().functions().getFirst().outputs(), pin.outputs());
        assertEquals(source.graphDocument().functions().getFirst().unknown().get("preserve"), pin.unknown().get("preserve"));
        assertEquals("6", pin.unknown().get("catalogRevision").toString());
        assertEquals(source.graphDocument().unknown(), projected.graphDocument().unknown());
        assertNotEquals(CoreCatalogCompatibilityRebind.mutationId(resource, source, TARGET), mutation);
        assertThrows(IllegalArgumentException.class, () -> CoreCatalogCompatibilityRebind.project(source, TARGET, mutation, Map.of(child, 4L)));
        assertThrows(IllegalArgumentException.class, () -> CoreCatalogCompatibilityRebind.project(source, TARGET, mutation,
            Map.of(resource("function", "undeclared"), 6L)));
    }

    @Test
    void aFractionalRevisionCannotBeUsedAsCatalogEvidence() {
        ServerResourceLocator resource = resource("flow", "parent");
        ServerResourceLocator child = resource("function", "child");
        FunctionBinding dependency = new FunctionBinding(child, 5L, List.of(), List.of(),
            OpaqueData.of(Map.of("catalogRevision", new BigDecimal("5.5"))));
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 1L, SOURCE, Set.of(), List.of(),
            List.of(), List.of(), List.of(), List.of(dependency), OpaqueData.empty());
        CoreGraphStorageBoundary.Decoded source = decoded(graph, "flow", SOURCE_MUTATION);

        assertThrows(IllegalArgumentException.class, () -> CoreCatalogCompatibilityRebind.project(source, TARGET,
            REBIND_MUTATION, Map.of(child, 6L)));
    }

    @Test
    void upgradesScoreboardObjectiveHandleWithTheSameNodeAndConnection() {
        ServerResourceLocator resource = resource("flow", "scoreboard");
        PinId objective = PinId.of("objective_id");
        NodeInstanceId scoreboardId = NodeInstanceId.random();
        NodeInstanceId startId = NodeInstanceId.random();
        OwnerId owner = OwnerId.of("restudio.resync");
        GraphNode start = new GraphNode(startId, ContractRef.of(owner, NodeId.of("function_start")), 2, Map.of());
        GraphConnection flow = new GraphConnection(ConnectionId.random(), new GraphEndpoint(startId, PinId.of("flow")),
            new GraphEndpoint(scoreboardId, PinId.of("flow")));
        var scoreboard = ContractRef.of(owner, NodeId.of("scoreboard_add_score"));
        TypeExpr oldType = TypeExpr.resource(TypeReference.of("restudio.resync", "scoreboard"));
        var sources = List.of(SERVER, ServerId.deterministic("foreign-scoreboard"));
        String registration = CoreCatalogCompatibilityRebind.STRING_HANDLE_REGISTRATION;
        for (ServerId server : sources) {
            ServerResourceLocator locator = new ServerResourceLocator(server, ContractRef.of(owner, ResourceTypeId.of("scoreboard")), "points");
            GraphNode node = new GraphNode(scoreboardId, scoreboard, 2,
                Map.of(objective, new PinValue(objective, TypedValue.locator(oldType, locator))));
            GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 1L, SOURCE, Set.of(),
                List.of(start, node), List.of(flow), List.of(), List.of(), OpaqueData.empty());
            var source = decoded(graph, "flow", SOURCE_MUTATION);
            UUID mutationId = CoreCatalogCompatibilityRebind.mutationId(resource, source, TARGET, Map.of(), registration);
            if (!SERVER.equals(server)) {
                assertThrows(IllegalArgumentException.class, () ->
                    CoreCatalogCompatibilityRebind.project(source, TARGET, mutationId, Map.of(), registration));
                continue;
            }
            GraphDocument projected = CoreCatalogCompatibilityRebind.project(source, TARGET, mutationId, Map.of(), registration).graphDocument();
            GraphNode updated = projected.nodes().stream().filter(value -> scoreboardId.equals(value.instanceId())).findFirst().orElseThrow();
            assertEquals(3, updated.definitionVersion());
            assertEquals(TypedValue.value(StringTemplatePins.STRING, "points"), updated.values().get(objective).value());
            assertEquals(List.of(flow), projected.connections());
            assertNotEquals(CoreCatalogCompatibilityRebind.mutationId(resource, source, TARGET), mutationId);
        }
    }

    private static CoreGraphStorageBoundary.Decoded decoded(GraphDocument graph, String type, UUID mutationId) {
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        return boundary.decode(boundary.encode(graph, new CoreGraphStorageBoundary.AssetMetadata(type,
            graph.revision(), mutationId), graph.resource()), graph.resource());
    }

    private static ServerResourceLocator resource(String type, String id) {
        return new ServerResourceLocator(SERVER,
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(type)), id);
    }
}
