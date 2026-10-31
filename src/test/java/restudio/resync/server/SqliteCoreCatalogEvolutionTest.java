package restudio.resync.server;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import restudio.resync.core.ConnectionInfo;
import restudio.resync.core.ConnectionState;
import restudio.resync.core.Session;
import restudio.resync.customcontent.CustomContentStorage;
import restudio.resync.customcontent.ItemAttributeSchemaService;
import restudio.resync.customization.ReSyncJsonResourceStorage;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.command.CommandGraphContract;
import restudio.resync.flow.diagnostics.DiagnosticArchiveParticipant;
import restudio.resync.flow.function.FunctionLocator;
import restudio.resync.flow.function.FunctionRevision;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.OpaqueData;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.migration.LegacyRuntimeActivationGate;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.ProtocolEnvelope;
import restudio.resync.flow.protocol.ResourceActivateRequest;
import restudio.resync.flow.protocol.ResourceActivationState;
import restudio.resync.flow.protocol.ResourceCreateRequest;
import restudio.resync.flow.protocol.ResourceOperation;
import restudio.resync.flow.protocol.ResourcePresentationIntent;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.PersistenceParticipant;
import restudio.resync.migration.ReSyncPersistenceCoordinator;
import restudio.resync.migration.RebindablePersistenceParticipant;
import restudio.resync.modules.flow.CoreResourceMutationTransition;
import restudio.resync.modules.flow.FlowCollaborationService;
import restudio.resync.modules.flow.FlowPacketSender;
import restudio.resync.modules.flow.FlowResourcePacketRouter;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.protocol.FrameSender;
import restudio.resync.protocol.ReSyncProtocolContract;
import restudio.resync.security.ClientIdentity;
import restudio.resync.storage.AssetPersistenceGate;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.storage.AssetsPersistenceParticipant;
import restudio.resync.storage.ProjectMetadataLineage;
import restudio.resync.storage.StorageSafety;
import restudio.resync.worldgen.WorldGenProjectStorage;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SqliteCoreCatalogEvolutionTest {


    private static Map<String, List<Object>> receiptRows(Path database) throws Exception {
        Map<String, List<Object>> rows = new LinkedHashMap<>();
        for (JsonElement element : readAuthority(database).getAsJsonArray("mutations")) {
            JsonObject receipt = element.getAsJsonObject();
            rows.put(receipt.get("mutationId").getAsString(), List.of(receipt.deepCopy()));
        }
        return rows;
    }

    @Test
    void recoversStructureEvolutionUsingItsOwnRegistrationAfterAssetWrite(@TempDir Path root) throws Exception {
        CoreCatalogEvolution.Proof structure = CoreCatalogEvolutionTest.structureProof();
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
        }
        fixture.core().proof = structure;
        fixture.core().activate();
        fixture.core().failureStage = 2;
        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(8L, fixture.core().current.get(fixture.resource()).envelope().assetRevision());
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        fixture.core().failureStage = 0;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            authority.settleCatalogBinding(structure.target());
            assertTrue(authority.durable());
            assertEquals(8L, authority.load(fixture.resource()).revision());
        }
        assertEquals(2, fixture.core().saves);
        assertEquals(0, fixture.core().repairs);
        assertEquals(0L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        assertEquals(2L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
    }

    @Test
    void preservesHistoricalReceiptsAcrossStructureEvolutionAndRepeatedRestart(@TempDir Path root) throws Exception {
        CoreCatalogEvolution.Proof structure = CoreCatalogEvolutionTest.structureProof();
        Fixture fixture = fixture(root, List.of("flow", "function", "command"), true);
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
            assertTrue(authority.durable());
        }
        assertEquals(3L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
        fixture.core().proof = structure;
        fixture.core().activate();
        for (int attempt = 0; attempt < 3; attempt++) {
            try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
                authority.settleCatalogBinding(structure.target());
                assertTrue(authority.durable());
                for (ServerResourceLocator resource : fixture.core().current.keySet()) {
                    assertEquals(8L, authority.load(resource).revision());
                    assertEquals(structure.target(), CoreCatalogCompatibilityRebind.graph(fixture.core().current.get(resource)).catalogBinding());
                }
            }
            assertEquals(6, fixture.core().saves);
            assertEquals(6L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
            assertEquals(3L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));
            assertEquals(3L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v2".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));
        }
    }

    @Test
    void settlesResourceDeclarationsAfterRestrictedRebindWithoutRewritingHistoricalReceipts(@TempDir Path root)
        throws Exception {
        CoreCatalogEvolution.Proof rebind = CoreCatalogEvolutionTest.rebindProof();
        CoreCatalogEvolution.Proof declarations = CoreCatalogEvolutionTest.resourceDeclarationProof();
        TestCoreAuthority core = new TestCoreAuthority(rebind);
        core.active = CoreCatalogEvolutionTest.REBIND_SOURCE;
        Map<ServerResourceLocator, CoreGraphStorageBoundary.Decoded> originals = new LinkedHashMap<>();
        for (String type : List.of("flow", "command", "function")) {
            CoreGraphStorageBoundary.Decoded source = CoreCatalogEvolutionTest.source(type,
                "resource-declaration-" + type, false, CoreCatalogEvolutionTest.REBIND_SOURCE);
            ServerResourceLocator resource = CoreCatalogCompatibilityRebind.graph(source).resource();
            originals.put(resource, source);
            core.current.put(resource, source);
        }
        Fixture fixture = new Fixture(root.resolve("runtime/resource-mutations.json"), core);
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            for (ServerResourceLocator resource : originals.keySet()) {
                assertEquals(6L, authority.load(resource).revision());
            }
        }
        seedSourceReceipts(fixture);
        Map<String, List<Object>> syntheticReceipts = receiptRows(fixture.database());

        core.activate();
        try (FileProtocolResourceMutationAuthority authority = fixture.open(
            FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
            authority.settleCatalogBinding(CoreCatalogEvolutionTest.REBIND_TARGET);
            assertTrue(authority.durable());
        }
        Map<String, List<Object>> rebindReceipts = receiptRows(fixture.database());
        syntheticReceipts.forEach((id, row) -> assertEquals(row, rebindReceipts.get(id), id));
        assertEquals(3L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v3".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));

        core.proof = declarations;
        core.activate();
        for (int attempt = 0; attempt < 3; attempt++) {
            try (FileProtocolResourceMutationAuthority authority = fixture.open(
                FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                authority.settleCatalogBinding(CoreCatalogEvolutionTest.RESOURCE_DECLARATION_TARGET);
                assertTrue(authority.durable());
                for (Map.Entry<ServerResourceLocator, CoreGraphStorageBoundary.Decoded> entry : originals.entrySet()) {
                    CoreGraphStorageBoundary.Decoded current = core.current.get(entry.getKey());
                    GraphDocument before = CoreCatalogCompatibilityRebind.graph(entry.getValue());
                    GraphDocument after = CoreCatalogCompatibilityRebind.graph(current);
                    JsonObject original = JsonParser.parseString(before.canonicalJson()).getAsJsonObject();
                    JsonObject normalized = JsonParser.parseString(after.canonicalJson()).getAsJsonObject();
                    normalized.add("catalogBinding", original.get("catalogBinding"));
                    normalized.add("revision", original.get("revision"));
                    assertEquals(original, normalized, entry.getKey().canonicalText());
                    assertEquals(8L, authority.load(entry.getKey()).revision());
                    assertEquals(CoreCatalogEvolutionTest.RESOURCE_DECLARATION_TARGET, after.catalogBinding());
                    assertEquals(entry.getValue().envelope().assetActivationState(), current.envelope().assetActivationState());
                }
            }
            assertEquals(6, core.saves);
            Map<String, List<Object>> currentReceipts = receiptRows(fixture.database());
            rebindReceipts.forEach((id, row) -> assertEquals(row, currentReceipts.get(id), id));
            assertEquals(6L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
            assertEquals(3L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v3".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));
            assertEquals(3L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v4".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));
            assertEquals(0L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        }
    }

    @Test
    void replaysAppliedAggregatePublicationAfterRepeatedFailureWithoutRecreatingOrRewinding(@TempDir Path root)
        throws Exception {
        for (boolean superseded : List.of(false, true)) {
            try (StorageFixture fixture = new StorageFixture(root.resolve(superseded ? "superseded" : "current"))) {
                fixture.core.failAggregatePublication = true;
                fixture.createSources(1, superseded);
                ServerResourceLocator resource = fixture.core.current.keySet().iterator().next();
                long sourceRevision = superseded ? 2L : 1L;
                assertEquals(sourceRevision, fixture.core.load(resource).orElseThrow().envelope().assetRevision());
                assertEquals(1, fixture.core.creates);
                assertEquals(0L, receipts(fixture.database, (row, document) -> "PENDING".equals(row.get("status").getAsString())));
                assertEquals(1L, receipts(fixture.database, (row, document) -> "APPLIED".equals(row.get("status").getAsString()) &&
            "CREATE".equals(row.get("operation").getAsString()) &&
            document.getAsJsonArray("aggregates").asList().stream().map(JsonElement::getAsJsonObject).anyMatch(aggregate -> aggregate.get("mutationId").equals(row.get("mutationId"))) &&
            !document.getAsJsonArray("aggregatePublished").contains(row.get("mutationId"))));
                long sequence = fixture.coordinator.read(value -> value.rootSequence());
                String metadata = fixture.storage.getProjectMetadata(CoreCatalogEvolutionTest.SERVER.canonicalText());
                fixture.core.activate();
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                        assertFalse(authority.durable());
                        assertFalse(authority.authoritativeCoreReads());
                        assertThrows(IllegalStateException.class, () -> authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET));
                    }
                    assertEquals(sequence, fixture.coordinator.read(value -> value.rootSequence()).longValue());
                    assertEquals(metadata, fixture.storage.getProjectMetadata(CoreCatalogEvolutionTest.SERVER.canonicalText()));
                    assertEquals(1, fixture.core.creates);
                    assertEquals(0, fixture.core.saves);
                }
                fixture.core.failAggregatePublication = false;
                try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                    assertEquals(sourceRevision, fixture.core.aggregatePublishedRevisions.getLast());
                    assertEquals(sequence, fixture.coordinator.read(value -> value.rootSequence()).longValue());
                    assertEquals(metadata, fixture.storage.getProjectMetadata(CoreCatalogEvolutionTest.SERVER.canonicalText()));
                    authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                    assertTrue(authority.durable());
                    assertEquals(sourceRevision + 1L, authority.load(resource).revision());
                }
                int publications = fixture.core.aggregatePublications;
                try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                    authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                    assertTrue(authority.durable());
                }
                assertEquals(publications, fixture.core.aggregatePublications);
                assertEquals(1, fixture.core.creates);
                assertEquals(1, fixture.core.saves);
                assertEquals(0, fixture.core.repairs);
            }
        }
    }

    @Test
    void deferredStartupSealsPersistenceAndSettlesEighteenMixedPublishedSourcesExactlyOnce(@TempDir Path root)
        throws Exception {
        try (StorageFixture initial = new StorageFixture(root)) {
            try (FileProtocolResourceMutationAuthority authority = initial.open(FileProtocolResourceMutationAuthority.CatalogStartup.IMMEDIATE)) {
                ReSyncPersistenceTopology.Registration registration = initial.seal(authority);
                initial.persistence.completeStartupActivation(registration.readiness());
                initial.createSources(authority, 18, false);
                assertEquals(12, initial.transitionEvents.size());
                initial.persistence.shutdown();
            }
        }
        try (StorageFixture fixture = new StorageFixture(root)) {
            assertEquals(6L, receipts(fixture.database, (row, document) -> "CREATE".equals(row.get("operation").getAsString()) &&
            document.getAsJsonArray("states").asList().stream().map(JsonElement::getAsJsonObject).anyMatch(state -> state.has("corePayloadKind") && state.get("mutationId").equals(row.get("mutationId")))));
            assertEquals(12L, receipts(fixture.database, (row, document) -> "ACTIVATE".equals(row.get("operation").getAsString()) &&
            published(document, row) &&
            !row.has("resultPayload")));
            assertEquals(0, fixture.transitionEvents.size());
            fixture.core.activate();
            try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                assertFalse(authority.durable());
                assertFalse(authority.authoritativeCoreReads());
                assertEquals(0, fixture.core.saves);
                assertThrows(IllegalStateException.class, () -> authority.load(CoreCatalogEvolutionTest.resource("flow", "mixed-0")));
                assertFalse(mutate(authority, metadataCreate()).handled());
                FileProtocolResourceMutationPersistenceParticipant participant =
                    new FileProtocolResourceMutationPersistenceParticipant(fixture.activeRoot, authority);
                ReSyncPersistenceCoordinator persistence = fixture.persistence;
                List<ReSyncPersistenceTopology.Binding> bindings = fixture.persistenceBindings(participant, true);
                ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(persistence, fixture.activeRoot,
                    bindings);
                assertTrue(registration.sealed(), fixture.persistenceStatus(authority, registration));
                fixture.configuration.activateAndFlush();
                assertEquals(authority.databasePath(), fixture.database);
                assertEquals(fixture.activeRoot.resolve(ConfigurationPersistenceParticipant.FILE_NAME), fixture.configuration.root());
                assertEquals(fixture.activeRoot.resolve("diagnostics"), fixture.diagnostics.root());
                assertTrue(persistence.currentValidatedReadinessProof(registration.readiness()).isPresent());
                participant.healthCheck();
                authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                assertTrue(authority.authoritativeCoreReads());
                assertTrue(authority.durable());
                assertEquals(18, fixture.core.saves);
                assertEquals(18, fixture.transitionEvents.size());
                for (CoreGraphStorageBoundary.Decoded value : fixture.core.current.values()) {
                    assertEquals(CoreCatalogEvolutionTest.TARGET, CoreCatalogCompatibilityRebind.graph(value).catalogBinding());
                }
                authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                assertEquals(18, fixture.core.saves);
                authority.closeMutationAdmission();
                assertThrows(IllegalStateException.class, () -> authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET));
                assertFalse(authority.durable());
            }
            try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                assertTrue(authority.durable());
            }
            assertEquals(18, fixture.core.saves);
            assertEquals(18L, readAuthority(fixture.database).getAsJsonObject("evolutions").size());
            assertEquals(6L, receipts(fixture.database, (row, document) -> "CREATE".equals(row.get("operation").getAsString()) &&
            !published(document, row) &&
            !transition(document, row).has("envelope") &&
            !transition(document, row).has("hash") &&
            row.has("resultPayload") &&
            document.getAsJsonArray("aggregates").asList().stream().map(JsonElement::getAsJsonObject).anyMatch(aggregate -> aggregate.get("mutationId").equals(row.get("mutationId"))) &&
            document.getAsJsonArray("aggregatePublished").contains(row.get("mutationId")) &&
            document.getAsJsonObject("evolutions").entrySet().stream().map(entry -> JsonParser.parseString(entry.getValue().getAsJsonObject().get("sourceEnvelope").getAsString()).getAsJsonObject()).anyMatch(source -> source.get("assetMutationId").equals(row.get("mutationId")))));
        }
    }

    @Test
    void constructorOnlyServicesSealAndRestartWithoutUserResources(@TempDir Path root) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            try (StorageFixture fixture = new StorageFixture(root)) {
                fixture.core.activate();
                try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                    ReSyncPersistenceTopology.Registration registration = fixture.seal(authority);
                    assertFalse(authority.durable());
                    assertTrue(fixture.persistence.currentValidatedReadinessProof(registration.readiness()).isPresent());
                    authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                    fixture.persistence.completeStartupActivation(registration.readiness());
                    assertTrue(authority.durable());
                    assertEquals(0L, receipts(fixture.database, (row, document) -> true));
                    assertEquals(0, fixture.core.saves);
                    fixture.persistence.shutdown();
                }
            }
        }
    }


    @Test
    void aggregateSourceRequiresPublishedCanonicalPrimaryMetadataAndOriginalFingerprint(@TempDir Path root) throws Exception {
        for (int index = 0; index < 5; index++) {
            try (StorageFixture fixture = new StorageFixture(root.resolve("case-" + index))) {
                fixture.createSources(1);
                JsonObject document = readAuthority(fixture.database);
                JsonObject aggregate = document.getAsJsonArray("aggregates").get(0).getAsJsonObject();
                JsonObject receipt = authorityRow(document, "mutations", "mutationId", aggregate.get("mutationId").getAsString());
                switch (index) {
                    case 0 -> {
                        aggregate.getAsJsonObject("metadata").addProperty("payload", "{}");
                        aggregate.getAsJsonObject("metadata").addProperty("payloadHash",
                            ResourcePayloadCodecs.json().canonicalize(Map.of()).checksum().canonicalText());
                    }
                    case 1 -> aggregate.getAsJsonObject("metadata").addProperty("mutationId", "00000000-0000-4000-8000-000000000001");
                    case 2 -> aggregate.getAsJsonObject("presentation").addProperty("displayName", "Altered");
                    case 3 -> receipt.addProperty("resultPayload", "{}");
                    case 4 -> receipt.addProperty("fingerprint", "0".repeat(64));
                    default -> throw new IllegalStateException("Unexpected corruption");
                }
                writeAuthority(fixture.database, document);
                fixture.core.activate();
                assertThrows(RuntimeException.class, () -> {
                    try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
                        authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET);
                    }
                });
                assertEquals(0, fixture.core.saves);
                assertEquals(0, fixture.core.repairs);
                assertEquals(0L, readAuthority(fixture.database).getAsJsonObject("evolutions").size());
            }
        }
    }

    @Test
    void evolvesEveryGraphFamilyOnceWithOneRevisionAndDurableProof(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow", "function", "command"), true);
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            for (ServerResourceLocator resource : fixture.core().current.keySet()) {
                assertEquals(7L, authority.load(resource).revision());
                assertEquals(ResourceActivationState.INACTIVE, authority.load(resource).activationState());
                assertEquals(CoreCatalogEvolutionTest.TARGET,
                    CoreCatalogCompatibilityRebind.graph(fixture.core().current.get(resource)).catalogBinding());
            }
        }
        assertEquals(3, fixture.core().saves);
        assertEquals(3L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
        assertEquals(3L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row) &&
            !transition(document, row).has("envelope")));
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
        }
        assertEquals(3, fixture.core().saves);
    }

    @Test
    void failedEvolutionWriteLeavesNoPendingReceiptOrAssetChange(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        byte[] committed = Files.readAllBytes(fixture.database());
        try (FileProtocolResourceMutationAuthority authority = fixture.open(FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
            Files.delete(fixture.database());
            Files.createDirectory(fixture.database());
            try {
                assertThrows(IllegalStateException.class, () -> authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET));
            } finally {
                Files.delete(fixture.database());
                AtomicFiles.write(fixture.database(), committed);
            }
        }
        assertEquals(0L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        assertEquals(0L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
        assertEquals(0, fixture.core().saves);
        assertEquals(6L, fixture.core().current.get(fixture.resource()).envelope().assetRevision());
    }

    @Test
    void recoversPendingBeforeAssetWriteUsingTheSameProofAndMutation(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("command"), true);
        fixture.core().activate();
        fixture.core().failureStage = 1;
        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(1L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        assertEquals(6L, fixture.core().current.values().iterator().next().envelope().assetRevision());
        fixture.core().failureStage = 0;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(fixture.resource()).revision());
        }
        assertEquals(1L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
        assertEquals(0L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
    }

    @Test
    void reopensAProvenEvolutionRejectedByAnEarlierStartup(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("command"), true);
        fixture.core().activate();
        fixture.core().failureStage = 1;
        assertThrows(IllegalStateException.class, fixture::open);
        rejectEvolution(fixture.database());
        fixture.core().failureStage = 0;

        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(fixture.resource()).revision());
        }

        assertEquals(1L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));
        assertEquals(0L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
    }

    @Test
    void rejectedEvolutionWithTamperedProofCannotBeReopened(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("command"), true);
        fixture.core().activate();
        fixture.core().failureStage = 1;
        assertThrows(IllegalStateException.class, fixture::open);
        rejectEvolution(fixture.database());
        corruptEvolution(fixture.database(), "proofHash");
        fixture.core().failureStage = 0;

        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(6L, fixture.core().current.get(fixture.resource()).envelope().assetRevision());
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "REJECTED".equals(row.get("status").getAsString())));
    }

    @Test
    void acceptsAnAlreadyAppliedAssetOnlyAfterAuthenticatingThePendingProof(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failureStage = 2;
        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(7L, fixture.core().current.get(fixture.resource()).envelope().assetRevision());
        fixture.core().failureStage = 0;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(fixture.resource()).revision());
        }
        assertEquals(1, fixture.core().saves);
    }

    @Test
    void missingProofBlocksPendingEvenWhenTheAssetAlreadyMatches(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failureStage = 2;
        assertThrows(IllegalStateException.class, fixture::open);
        clearEvolutions(fixture.database());
        fixture.core().failureStage = 0;
        ContentHash appliedAssetHash = fixture.core().current.get(fixture.resource()).envelope().assetHash();
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertFalse(authority.durable());
        }
        assertEquals(1, fixture.core().saves);
        assertEquals(0, fixture.core().repairs);
        assertEquals(appliedAssetHash, fixture.core().current.get(fixture.resource()).envelope().assetHash());
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        assertEquals(0L, receipts(fixture.database(), (row, document) -> "core-revision-repair".equals(row.get("actorId").getAsString())));
    }

    @Test
    void divergentSourceBlocksRecoveryWithoutRevisionRepairOrOverwrite(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failureStage = 1;
        assertThrows(IllegalStateException.class, fixture::open);
        CoreGraphStorageBoundary.Decoded source = fixture.core().current.get(fixture.resource());
        GraphDocument graph = source.graphDocument();
        GraphDocument divergent = new GraphDocument(graph.schemaVersion(), graph.resource(), graph.revision(), graph.catalogBinding(),
            graph.requiredCapabilities(), graph.nodes(), graph.connections(), graph.variables(), graph.functions(),
            OpaqueData.of(Map.of("external-edit", true)));
        CoreGraphStorageBoundary.Decoded changed = CoreCatalogEvolutionTest.BOUNDARY.decode(
            CoreCatalogEvolutionTest.BOUNDARY.encode(divergent, new CoreGraphStorageBoundary.AssetMetadata("flow", graph.revision(),
                UUID.fromString(source.envelope().assetMutationId()), source.envelope().assetActivationState()), graph.resource()), graph.resource());
        fixture.core().current.put(fixture.resource(), changed);
        fixture.core().failureStage = 0;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertFalse(authority.durable());
        }
        assertEquals(changed.envelope().assetHash(), fixture.core().current.get(fixture.resource()).envelope().assetHash());
        assertEquals(1, fixture.core().saves);
        assertEquals(0, fixture.core().repairs);
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
    }

    @Test
    void publicationFailureStopsBeforeTheNextPendingResource(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow", "function"), true);
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority ignored = fixture.open()) {
        }
        rewindEvolutionsAsPending(fixture);
        fixture.core().saves = 0;
        fixture.core().failPublication = true;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertFalse(authority.durable());
        }
        assertEquals(1, fixture.core().saves);
        assertEquals(0, fixture.core().repairs);
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            !published(document, row)));
        assertEquals(List.of(6L, 7L), fixture.core().current.values().stream()
            .map(value -> value.envelope().assetRevision()).sorted().toList());
        fixture.core().failPublication = false;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
        }
        assertEquals(2, fixture.core().saves);
        assertEquals(0L, receipts(fixture.database(), (row, document) -> "PENDING".equals(row.get("status").getAsString())));
        assertEquals(2L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            published(document, row)));
    }

    @Test
    void pendingRecoveryPublicationFailureRemainsBlockedAcrossAnotherRestart(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failureStage = 1;
        assertThrows(IllegalStateException.class, fixture::open);
        fixture.core().failureStage = 0;
        fixture.core().failPublication = true;
        for (int attempt = 0; attempt < 2; attempt++) {
            try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
                assertFalse(authority.durable());
            }
        }
        assertEquals(2, fixture.core().saves);
        assertEquals(0, fixture.core().repairs);
        fixture.core().failPublication = false;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
        }
        assertEquals(2, fixture.core().saves);
    }

    @Test
    void changedActiveManifestDoesNotRetargetPendingEvidence(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failureStage = 1;
        assertThrows(IllegalStateException.class, fixture::open);
        fixture.core().failureStage = 0;
        fixture.core().active = new CatalogBinding(56L, CoreCatalogEvolutionTest.TARGET.catalogChecksum(),
            new ContentHash("7".repeat(64)));
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertFalse(authority.durable());
        }
        assertEquals(6L, fixture.core().current.get(fixture.resource()).envelope().assetRevision());
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
            assertEquals(7L, authority.load(fixture.resource()).revision());
        }
    }

    @Test
    void publicationFailureKeepsAppliedProofAndReplaysOnlyTheOutbox(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failPublication = true;
        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            "APPLIED".equals(row.get("status").getAsString()) &&
            !published(document, row) &&
            transition(document, row).has("envelope")));
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertFalse(authority.durable());
        }
        assertEquals(1, fixture.core().saves);
        assertEquals(0, fixture.core().repairs);
        fixture.core().failPublication = false;
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertTrue(authority.durable());
        }
        assertEquals(1, fixture.core().saves);
        assertEquals(1L, receipts(fixture.database(), (row, document) -> "core-catalog-evolution-v1".equals(row.get("actorId").getAsString()) &&
            published(document, row) &&
            !transition(document, row).has("envelope")));
    }

    @Test
    void corruptAppliedProofBlocksBeforeOutboxPublication(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().failPublication = true;
        assertThrows(IllegalStateException.class, fixture::open);
        corruptEvolution(fixture.database(), "proofHash");
        fixture.core().failPublication = false;
        int publications = fixture.core().publications;
        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(publications, fixture.core().publications);
    }

    @Test
    void corruptPublishedProofBlocksBeforeRestoringHighWater(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority ignored = fixture.open()) {
        }
        corruptEvolution(fixture.database(), "resultAssetHash");
        int publications = fixture.core().publications;
        assertThrows(IllegalStateException.class, fixture::open);
        assertEquals(publications, fixture.core().publications);
    }

    @Test
    void unreceiptedSourceIsLeftUntouched(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), false);
        fixture.core().activate();
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            assertEquals(6L, authority.load(fixture.resource()).revision());
        }
        assertEquals(0, fixture.core().saves);
        assertEquals(0L, readAuthority(fixture.database()).getAsJsonObject("evolutions").size());
    }

    @Test
    void finalSettlementRejectsAStoredHeadOmittedFromTheResourceList(@TempDir Path root) throws Exception {
        Fixture fixture = fixture(root, List.of("flow"), true);
        fixture.core().activate();
        fixture.core().omitFromList = true;
        try (FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(new FlowResourceRegistry(), CoreCatalogEvolutionTest.SERVER, fixture.database(), fixture.core(), ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), AggregateResourceCreateStorage.unavailable(), FileProtocolResourceMutationAuthority.CatalogStartup.DEFERRED)) {
            assertThrows(IllegalStateException.class, () -> authority.settleCatalogBinding(CoreCatalogEvolutionTest.TARGET));
            assertFalse(authority.durable());
            assertEquals(0, fixture.core().saves);
        }
    }

    private static Fixture fixture(Path root, List<String> types, boolean receipt) throws Exception {
        TestCoreAuthority core = new TestCoreAuthority(CoreCatalogEvolutionTest.proof());
        for (String type : types) {
            CoreGraphStorageBoundary.Decoded source = CoreCatalogEvolutionTest.source(type, type, "command".equals(type));
            core.current.put(CoreCatalogCompatibilityRebind.graph(source).resource(), source);
        }
        Fixture fixture = new Fixture(root.resolve("runtime/resource-mutations.json"), core);
        try (FileProtocolResourceMutationAuthority authority = fixture.open()) {
            for (ServerResourceLocator resource : core.current.keySet()) {
                authority.load(resource);
            }
        }
        if (receipt) {
            seedSourceReceipts(fixture);
        }
        return fixture;
    }

    private static void seedSourceReceipts(Fixture fixture) throws Exception {
        JsonObject document = readAuthority(fixture.database());
        long sequence = document.get("mutationSequence").getAsLong();
        for (CoreGraphStorageBoundary.Decoded source : fixture.core().current.values()) {
            ServerResourceLocator resource = CoreCatalogCompatibilityRebind.graph(source).resource();
            JsonObject state = authorityRow(document, "states", "resource", resource.canonicalText());
            String mutationId = state.get("mutationId").getAsString();
            JsonObject receipt = new JsonObject();
            receipt.addProperty("mutationId", mutationId);
            receipt.addProperty("actorId", "fixture");
            receipt.addProperty("fingerprint", StorageSafety.sha256("fixture:" + mutationId));
            receipt.addProperty("operation", "SAVE");
            receipt.addProperty("requestedResource", resource.canonicalText());
            receipt.addProperty("responseResource", resource.canonicalText());
            receipt.addProperty("targetResource", resource.canonicalText());
            receipt.addProperty("expectedRevision", state.get("revision").getAsLong() - 1L);
            receipt.addProperty("preconditionHash", "");
            receipt.addProperty("status", "APPLIED");
            receipt.add("resultRevision", state.get("revision").deepCopy());
            receipt.addProperty("resultMutationId", mutationId);
            receipt.add("resultHash", state.get("payloadHash").deepCopy());
            receipt.addProperty("resultDeleted", false);
            receipt.add("resultActivationState", state.get("activationState").deepCopy());
            receipt.add("resultAssetHash", state.get("assetHash").deepCopy());
            receipt.add("resultCorePayloadHash", state.get("corePayloadHash").deepCopy());
            receipt.add("resultCorePayloadKind", state.get("corePayloadKind").deepCopy());
            receipt.addProperty("sequence", ++sequence);
            receipt.addProperty("errorCode", "");
            receipt.addProperty("errorMessage", "");
            receipt.addProperty("createdAt", 1L);
            receipt.addProperty("updatedAt", 1L);
            document.getAsJsonArray("mutations").add(receipt);
            CoreResourceMutationTransition transition = new CoreResourceMutationTransition(resource,
                source.envelope().assetRevision(), UUID.fromString(mutationId), false,
                source.envelope().assetActivationState(), "fixture",
                new String(CoreCatalogEvolutionTest.BOUNDARY.encode(source), StandardCharsets.UTF_8));
            JsonObject proof = new JsonObject();
            proof.addProperty("hash", transition.checkpoint().canonicalEnvelopeHash().canonicalText());
            proof.addProperty("published", true);
            document.getAsJsonObject("transitions").add(mutationId, proof);
        }
        document.addProperty("mutationSequence", sequence);
        writeAuthority(fixture.database(), document);
    }

    @SuppressWarnings("unchecked")
    private static void rewindEvolutionsAsPending(Fixture fixture) throws Exception {
        Map<ServerResourceLocator, CoreGraphStorageBoundary.Decoded> sources = new LinkedHashMap<>();
        JsonObject document = readAuthority(fixture.database());
        for (Map.Entry<String, JsonElement> entry : document.getAsJsonObject("evolutions").entrySet()) {
            String mutationId = entry.getKey();
            CoreGraphStorageBoundary.Decoded candidate = fixture.core().current.values().stream()
                .filter(value -> mutationId.equals(value.envelope().assetMutationId())).findFirst().orElseThrow();
            ServerResourceLocator resource = CoreCatalogCompatibilityRebind.graph(candidate).resource();
            CoreGraphStorageBoundary.Decoded source = CoreCatalogEvolutionTest.BOUNDARY.decodeText(
                entry.getValue().getAsJsonObject().get("sourceEnvelope").getAsString(), resource);
            Map<String, Object> sourcePayload = (Map<String, Object>) CanonicalJson.parse(CoreCatalogEvolutionTest.BOUNDARY.encode(source));
            Map<String, Object> candidatePayload = (Map<String, Object>) CanonicalJson.parse(CoreCatalogEvolutionTest.BOUNDARY.encode(candidate));
            JsonObject state = authorityRow(document, "states", "resource", resource.canonicalText());
            state.addProperty("revision", source.envelope().assetRevision());
            state.addProperty("mutationId", source.envelope().assetMutationId());
            state.addProperty("payloadHash", ResourcePayloadCodecs.json().canonicalize(sourcePayload).checksum().canonicalText());
            state.addProperty("assetHash", source.envelope().assetHash().canonicalText());
            state.addProperty("corePayloadHash", source.graphDocument() != null ? source.graphDocument().checksum().canonicalText()
                : source.functionSourceDocument().checksum().canonicalText());
            state.addProperty("corePayloadKind", source.corePayloadKind());
            state.addProperty("activationState", source.envelope().assetActivationState().name());
            state.addProperty("deleted", false);
            state.remove("payload");
            JsonObject receipt = authorityRow(document, "mutations", "mutationId", mutationId);
            assertEquals("APPLIED", receipt.get("status").getAsString());
            receipt.addProperty("status", "PENDING");
            receipt.addProperty("sequence", 0L);
            receipt.addProperty("resultPayload", ResourcePayloadCodecs.json().canonicalInput(candidatePayload));
            document.getAsJsonObject("transitions").remove(mutationId);
            document.getAsJsonObject("proofs").remove(mutationId);
            sources.put(resource, source);
        }
        writeAuthority(fixture.database(), document);
        assertEquals(2, sources.size());
        fixture.core().current.putAll(sources);
    }



    private record Fixture(Path database, TestCoreAuthority core, ServerId server) {
        private Fixture(Path database, TestCoreAuthority core) {
            this(database, core, CoreCatalogEvolutionTest.SERVER);
        }

        private ServerResourceLocator resource() {
            return core.current.keySet().iterator().next();
        }

        private FileProtocolResourceMutationAuthority open() {
            return open(FileProtocolResourceMutationAuthority.CatalogStartup.IMMEDIATE);
        }

        private FileProtocolResourceMutationAuthority open(FileProtocolResourceMutationAuthority.CatalogStartup mode) {
            FlowResourceRegistry registry = new FlowResourceRegistry();
            registry.addCoreMutationListener(transition -> {
                core.publications++;
                if (core.failPublication) {
                    throw new IllegalStateException("Injected publication failure");
                }
            });
            return new FileProtocolResourceMutationAuthority(registry, server, database, core, ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), registry, mode);
        }
    }

    private static final class TestCoreAuthority implements CoreGraphResourceAuthority {
        private final Map<ServerResourceLocator, CoreGraphStorageBoundary.Decoded> current = new LinkedHashMap<>();
        private CoreCatalogEvolution.Proof proof;
        private CatalogBinding active = CoreCatalogEvolutionTest.SOURCE;
        private int saves;
        private int repairs;
        private int publications;
        private int failureStage;
        private boolean failPublication;
        private boolean omitFromList;
        private boolean failAggregatePublication;
        private int creates;
        private int aggregatePublications;
        private final List<Long> aggregatePublishedRevisions = new ArrayList<>();
        private FlowStorageCoreGraphResourceAuthority backing;

        private TestCoreAuthority(CoreCatalogEvolution.Proof proof) {
            this.proof = proof;
        }

        private void activate() {
            active = proof.target();
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public Optional<CoreGraphStorageBoundary.Decoded> load(ServerResourceLocator resource) {
            return backing == null ? Optional.ofNullable(current.get(resource)) : backing.load(resource);
        }

        @Override
        public Optional<CatalogBinding> activeCatalogBinding() {
            return Optional.of(active);
        }

        @Override
        public Optional<CoreCatalogEvolution.Proof> activeCatalogEvolution() {
            return active.equals(proof.target()) ? Optional.of(proof) : Optional.empty();
        }

        @Override
        public List<CoreGraphResourceState> list(String type) {
            if (omitFromList) {
                return List.of();
            }
            if (backing != null) {
                return backing.list(type);
            }
            return current.values().stream().filter(source -> type.equals(source.envelope().resourceType()))
                .map(CoreGraphResourceState::live).toList();
        }

        @Override
        public Optional<CoreGraphResourceState> state(ServerResourceLocator resource) {
            return load(resource).map(CoreGraphResourceState::live);
        }

        @Override
        public void validateSave(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded candidate) {
            if (!active.equals(CoreCatalogCompatibilityRebind.graph(candidate).catalogBinding())) {
                throw new IllegalArgumentException("Candidate does not match the active test authority");
            }
        }

        @Override
        public CoreGraphStorageBoundary.Decoded save(ServerResourceLocator resource, byte[] envelope, UUID mutationId,
                                                      long expectedRevision, ContentHash payloadChecksum) {
            saves++;
            if (failureStage == 1) {
                throw new IllegalStateException("Injected failure before asset write");
            }
            CoreGraphStorageBoundary.Decoded candidate = CoreCatalogEvolutionTest.BOUNDARY.decode(envelope, resource);
            validateSave(resource, candidate);
            assertEquals(expectedRevision, load(resource).orElseThrow().envelope().assetRevision());
            assertEquals(expectedRevision + 1L, candidate.envelope().assetRevision());
            assertEquals(mutationId.toString(), candidate.envelope().assetMutationId());
            assertEquals(payloadChecksum, candidate.envelope().assetHash());
            if (backing != null) {
                candidate = backing.save(resource, envelope, mutationId, expectedRevision, payloadChecksum);
            }
            current.put(resource, candidate);
            if (failureStage == 2) {
                throw new IllegalStateException("Injected failure after asset write");
            }
            return candidate;
        }

        @Override
        public Optional<CoreRevisionRepairResult> repairRevisionSkew(ServerResourceLocator resource,
                                                                     CoreRevisionRepairSource source, UUID mutationId) {
            repairs++;
            throw new IllegalStateException("Evolution recovery must not invoke revision repair");
        }

        @Override
        public CoreGraphStorageBoundary.CoreGraphTombstone delete(ServerResourceLocator resource, UUID mutationId,
                                                                   long expectedRevision, ContentHash payloadChecksum) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CoreGraphStorageBoundary.Decoded activate(ServerResourceLocator resource,
                                                          ResourceActivationState activationState, UUID mutationId,
                                                          long expectedRevision, ContentHash payloadChecksum) {
            if (backing == null) {
                throw new UnsupportedOperationException();
            }
            CoreGraphStorageBoundary.Decoded result = backing.activate(resource, activationState, mutationId,
                expectedRevision, payloadChecksum);
            current.put(resource, result);
            return result;
        }

        @Override
        public boolean supportsAggregateCreate() {
            return backing != null;
        }

        @Override
        public CoreGraphCreateResult create(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source,
                                            UUID mutationId, long expectedRevision, ResourcePresentationIntent presentation) {
            creates++;
            CoreGraphCreateResult result = backing.create(resource, source, mutationId, expectedRevision, presentation);
            current.put(resource, result.primary());
            return result;
        }

        @Override
        public void publishCommitted(ServerResourceLocator resource, UUID mutationId) {
            if (backing != null) {
                aggregatePublications++;
                if (failAggregatePublication) {
                    throw new IllegalStateException("Injected aggregate publication failure");
                }
                aggregatePublishedRevisions.add(backing.load(resource).orElseThrow().envelope().assetRevision());
                backing.publishCommitted(resource, mutationId);
            }
        }
    }

    private static final class StorageFixture implements AutoCloseable {
        private Path activeRoot;
        private Path database;
        private final AssetPersistenceGate gate;
        private AssetTransactionCoordinator coordinator;
        private final ReSyncPersistenceCoordinator persistence;
        private final FlowResourceRegistry registry = new FlowResourceRegistry();
        private final TestCoreAuthority core = new TestCoreAuthority(CoreCatalogEvolutionTest.proof());
        private final FlowStorage storage;
        private final ConfigurationPersistenceParticipant configuration;
        private final DiagnosticArchiveParticipant diagnostics;
        private AssetsPersistenceParticipant assets;
        private final List<String> transitionEvents = new ArrayList<>();

        private StorageFixture(Path root) throws Exception {
            Files.createDirectories(root);
            persistence = new ReSyncPersistenceCoordinator(root, false);
            activeRoot = root;
            database = activeRoot.resolve("runtime/resource-mutations.json");
            gate = new AssetPersistenceGate(activeRoot);
            coordinator = AssetTransactionCoordinator.open(activeRoot.resolve("assets"), new Gson());
            AssetTransactionCoordinator.Snapshot snapshot = coordinator.read(value -> value);
            if (!snapshot.metadata().document().has("serverId")) {
                assertEquals(0L, snapshot.rootSequence());
                UUID bootstrap = UUID.randomUUID();
                List<AssetTransactionCoordinator.ProjectDelta> changes = List.of(AssetTransactionCoordinator.ProjectDelta.set(
                    List.of("serverId"), new JsonPrimitive(CoreCatalogEvolutionTest.SERVER.canonicalText())));
                AssetTransactionCoordinator.AssetDelta lineage = ProjectMetadataLineage.writer(coordinator.canonicalRoot(),
                    new Gson()).write(snapshot, changes, bootstrap);
                coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(bootstrap, snapshot.project(),
                    List.of(lineage), changes));
            } else {
                assertEquals(CoreCatalogEvolutionTest.SERVER.canonicalText(), snapshot.metadata().document().get("serverId").getAsString());
            }
            configuration = ConfigLoader.load(activeRoot).getPersistenceParticipant();
            diagnostics = new DiagnosticArchiveParticipant(activeRoot, Files.createDirectories(activeRoot.resolve("diagnostics")));
            storage = new FlowStorage(activeRoot.toFile(), LegacyRuntimeActivationGate.runtime(activeRoot), gate,
                configuration, CoreCatalogEvolutionTest.SERVER, coordinator);
            core.backing = new FlowStorageCoreGraphResourceAuthority(storage, CoreCatalogEvolutionTest.SERVER);
            new FlowResourcePacketRouter(storage, null, null, null, null, null, null, registry, ignored -> {
            });
            registry.bindCoreGraphResourceAuthority(core);
            ConnectionInfo observerConnection = connection(null, 1);
            observerConnection.setClientCapabilities(Set.of("resource_events"));
            Session observer = new Session("catalog-observer", "catalog-observer", observerConnection);
            Set<Session> observers = Set.of(observer);
            FlowCollaborationService collaboration = new FlowCollaborationService(observers,
                new FlowPacketSender(null, 1, observers) {
                    @Override
                    public void sendResourceChanged(Session session, String json) {
                        assertEquals(observer, session);
                        transitionEvents.add(json);
                    }
                });
            registry.addCoreMutationListener(transition -> {
                CoreGraphStorageBoundary.Decoded current = core.load(transition.locator()).orElseThrow();
                assertEquals(current.envelope().assetRevision(), transition.revision());
                assertEquals(current.envelope().assetMutationId(), transition.mutationId().toString());
                assertEquals(new String(CoreCatalogEvolutionTest.BOUNDARY.encode(current), StandardCharsets.UTF_8),
                    transition.canonicalEnvelope());
                collaboration.publishCoreMutation(transition);
            });
        }

        private AssetsPersistenceParticipant assetsParticipant() throws Exception {
            MockBukkit.mock();
            var plugin = MockBukkit.createMockPlugin();
            LegacyRuntimeActivationGate runtime = LegacyRuntimeActivationGate.runtime(activeRoot);
            ReSyncJsonResourceStorage json = new ReSyncJsonResourceStorage(plugin, runtime, gate, coordinator);
            CustomContentStorage custom = new CustomContentStorage(plugin, activeRoot, new ItemAttributeSchemaService(),
                runtime, gate, coordinator);
            WorldGenProjectStorage worldGen = new WorldGenProjectStorage(activeRoot.toFile(), runtime, gate, coordinator);
            assets = new AssetsPersistenceParticipant(activeRoot, gate, coordinator, new Gson(), rebound -> {
                coordinator = rebound;
                activeRoot = rebound.canonicalRoot().getParent();
                database = activeRoot.resolve("runtime/resource-mutations.json");
            }, storage, json, custom, worldGen);
            return assets;
        }

        private List<ReSyncPersistenceTopology.Binding> persistenceBindings(
            FileProtocolResourceMutationPersistenceParticipant mutations, boolean includeDiagnostics) throws Exception {
            AssetsPersistenceParticipant assetOwner = assetsParticipant();
            List<PersistenceParticipant> participants = new ArrayList<>(List.of(configuration, assetOwner, mutations));
            if (includeDiagnostics) {
                participants.add(diagnostics);
            }
            participants.forEach(persistence::register);
            return participants.stream().map(participant -> ReSyncPersistenceTopology.requiredForRestore(
                participant.owner(), participant.root(), participant)).toList();
        }

        private ReSyncPersistenceTopology.Registration seal(FileProtocolResourceMutationAuthority authority) throws Exception {
            FileProtocolResourceMutationPersistenceParticipant mutations =
                new FileProtocolResourceMutationPersistenceParticipant(activeRoot, authority);
            List<ReSyncPersistenceTopology.Binding> bindings = persistenceBindings(mutations, true);
            ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(persistence, activeRoot, bindings);
            assertTrue(registration.sealed(), persistenceStatus(authority, registration));
            configuration.activateAndFlush();
            return registration;
        }

        private String persistenceStatus(FileProtocolResourceMutationAuthority authority,
                                         ReSyncPersistenceTopology.Registration registration) {
            return Map.of("unavailable", registration.unavailableReasons(), "rebind", persistence.participants().rebindStatus().payload(),
                "dataRoot", persistence.dataRoot().toString(), "fixtureRoot", activeRoot.toString(),
                "database", authority.databasePath().toString(), "owners", persistence.registeredParticipants().stream()
                    .map(participant -> Map.of("owner", participant.owner(), "root", participant.root().toString(),
                        "scope", participant instanceof RebindablePersistenceParticipant rebindable
                            ? rebindable.rebindScope().toString() : "not rebindable")).toList()).toString();
        }

        private FileProtocolResourceMutationAuthority open(FileProtocolResourceMutationAuthority.CatalogStartup mode) {
            return new FileProtocolResourceMutationAuthority(registry, CoreCatalogEvolutionTest.SERVER, database, core, ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1L), registry, mode);
        }

        private void createSources(int total) {
            createSources(total, false);
        }

        private void createSources(int total, boolean advanceUnpublished) {
            try (FileProtocolResourceMutationAuthority authority = open(FileProtocolResourceMutationAuthority.CatalogStartup.IMMEDIATE)) {
                createSources(authority, total, advanceUnpublished);
            }
        }

        private void createSources(FileProtocolResourceMutationAuthority authority, int total, boolean advanceUnpublished) {
            List<CatalogBinding> bindings = CoreCatalogEvolution.load().sources().stream().sorted().toList();
            for (int index = 0; index < total; index++) {
                core.active = bindings.get(total == 18 && index >= 16 ? 1 : 0);
                String type = index < 12 && total == 18 ? List.of("flow", "command", "function").get(index % 3)
                    : index == 12 ? "flow" : "command";
                CoreGraphStorageBoundary.Decoded source = initialSource(type, "mixed-" + index, core.active);
                ServerResourceLocator resource = CoreCatalogCompatibilityRebind.graph(source).resource();
                ResourcePresentationIntent presentation = new ResourcePresentationIntent("Mixed " + index,
                    "Blueprints/" + type + "/" + resource.id() + ".json", index);
                ResourceCreateRequest<Map<String, Object>> request = new ResourceCreateRequest<>(resource,
                    ResourcePayloadCodecs.json().canonicalize(payload(source)),
                    UUID.fromString(source.envelope().assetMutationId()), presentation);
                ProtocolEnvelopeDispatchResult result = mutate(authority, request);
                if (core.failAggregatePublication) {
                    assertFalse(result.handled());
                    assertEquals("RESOURCE_MUTATION_PENDING", result.code());
                } else {
                    assertTrue(result.handled(), result.code() + ": " + result.message());
                    ProtocolEnvelopeDispatchResult replay = mutate(authority, request);
                    assertTrue(replay.handled(), replay.code() + ": " + replay.message());
                }
                if (total == 18 && index < 12 || advanceUnpublished) {
                    ProtocolEnvelopeDispatchResult activated = mutate(authority,
                        new ResourceActivateRequest(resource, 1L, ResourceActivationState.INACTIVE, UUID.randomUUID()));
                    assertTrue(activated.handled(), activated.code() + ": " + activated.message());
                }
            }
        }

        @Override
        public void close() throws Exception {
            configuration.quiesce();
            if (assets != null) {
                try {
                    if (!persistence.shutdownStarted()) {
                        assets.quiesce();
                        assets.close();
                    }
                } finally {
                    MockBukkit.unmock();
                }
            } else {
                gate.quiesce();
                coordinator.close();
            }
        }
    }

    private static CoreGraphStorageBoundary.Decoded initialSource(String type, String id, CatalogBinding binding) {
        CoreGraphStorageBoundary.Decoded source = CoreCatalogEvolutionTest.source(type, id, false, binding);
        GraphDocument previous = CoreCatalogCompatibilityRebind.graph(source);
        GraphDocument graph = new GraphDocument(previous.schemaVersion(), previous.resource(), 1L, binding,
            previous.requiredCapabilities(), "command".equals(type) ? List.of(new GraphNode(NodeInstanceId.deterministic(id),
                CommandGraphContract.CANONICAL_START, 2, Map.of())) : previous.nodes(), previous.connections(),
            previous.variables(), previous.functions(), previous.unknown());
        CoreGraphStorageBoundary.AssetMetadata metadata = new CoreGraphStorageBoundary.AssetMetadata(type, 1L,
            UUID.fromString(source.envelope().assetMutationId()), ResourceActivationState.ACTIVE);
        byte[] bytes = "function".equals(type)
            ? CoreCatalogEvolutionTest.BOUNDARY.encode(new FunctionSourceDocument(new FunctionSignature(
                new FunctionLocator(graph.resource()), new FunctionRevision(1L), List.of(), List.of(), Map.of()), graph),
                metadata, graph.resource())
            : CoreCatalogEvolutionTest.BOUNDARY.encode(graph, metadata, graph.resource());
        return CoreCatalogEvolutionTest.BOUNDARY.decode(bytes, graph.resource());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(CoreGraphStorageBoundary.Decoded source) {
        return (Map<String, Object>) CanonicalJson.parse(CoreCatalogEvolutionTest.BOUNDARY.encode(source));
    }

    private static ResourceCreateRequest<Map<String, Object>> metadataCreate() {
        ServerResourceLocator resource = CoreCatalogEvolutionTest.resource("project_metadata", CoreCatalogEvolutionTest.SERVER.canonicalText());
        return new ResourceCreateRequest<>(resource, ResourcePayloadCodecs.json().canonicalize(
            Map.of("serverId", CoreCatalogEvolutionTest.SERVER.canonicalText(), "resources", List.of())), UUID.randomUUID());
    }

    private static ProtocolEnvelopeDispatchResult mutate(FileProtocolResourceMutationAuthority authority, ResourceOperation operation) {
        OwnerId owner = OwnerId.of("restudio.resync");
        ServerResourceLocator resource = operation instanceof ResourceCreateRequest<?> create ? create.resource()
            : ((ResourceActivateRequest) operation).resource();
        UUID mutationId = operation instanceof ResourceCreateRequest<?> create ? create.mutationId()
            : ((ResourceActivateRequest) operation).mutationId();
        long revision = operation instanceof ResourceCreateRequest<?> ? 0L : ((ResourceActivateRequest) operation).expectedRevision();
        Set<ContractRef<CapabilityId>> capabilities = operation instanceof ResourceCreateRequest<?> create && create.presentation() != null
            ? Set.of(ContractRef.of(owner, CapabilityId.of("resources")), ReSyncProtocolContract.RESOURCE_CREATE_PRESENTATION_CAPABILITY)
            : operation instanceof ResourceActivateRequest
                ? Set.of(ContractRef.of(owner, CapabilityId.of("resources")), ReSyncProtocolContract.RESOURCE_ACTIVATION_CAPABILITY)
                : Set.of(ContractRef.of(owner, CapabilityId.of("resources")));
        ProtocolEnvelope<Map<String, Object>> request = new ProtocolEnvelope<>(ProtocolEnvelope.Kind.REQUEST,
            new CatalogVersion(1, operation instanceof ResourceActivateRequest ? 1 : 2), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), CoreCatalogEvolutionTest.SERVER, resource, revision, 1L, mutationId,
            ContractRef.of(owner, OperationId.of("resource." + operation.kind().name().toLowerCase())), capabilities,
            ContractRef.of(owner, ResourceTypeId.of("resource.document")), null,
            operation instanceof ResourceCreateRequest<?> create ? create.payloadHash() : null, false,
            null, null, null, null, null, 0, ProtocolEnvelope.Status.ACCEPTED, List.of(), Map.of(),
            new ProtocolBody.ResourceRequest(operation));
        ConnectionInfo connection = connection(null, new FrameSender() {
            @Override
            public void send(byte[] frame) {
            }

            @Override
            public void close(int code, String reason) {
            }
        }, 1);
        connection.setClientId("catalog-create-test");
        connection.setClientVersion("2.1.0");
        connection.setState(ConnectionState.AUTHENTICATED);
        connection.setProtocolResourceAccess(true);
        Session session = new Session("catalog-create-session", "catalog-create-test", connection,
            new ClientIdentity("catalog-create-test", "2.1.0"));
        return authority.mutate(connection, session, request, operation);
    }

    private static ConnectionInfo connection(Object... arguments) {
        for (Constructor<?> constructor : ConnectionInfo.class.getConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == arguments.length && types[0].getSimpleName().equals("WebSocket")
                && types[types.length - 1] == int.class) {
                try {
                    return (ConnectionInfo) constructor.newInstance(arguments);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError("The packaged connection fixture could not be constructed", failure);
                }
            }
        }
        throw new AssertionError("The packaged connection constructor is unavailable");
    }

    private static long receipts(Path database, BiPredicate<JsonObject, JsonObject> predicate) throws Exception {
        JsonObject document = readAuthority(database);
        return document.getAsJsonArray("mutations").asList().stream().map(JsonElement::getAsJsonObject)
            .filter(row -> predicate.test(row, document)).count();
    }

    private static JsonObject transition(JsonObject document, JsonObject row) {
        JsonObject proof = document.getAsJsonObject("transitions").getAsJsonObject(row.get("mutationId").getAsString());
        return proof == null ? new JsonObject() : proof;
    }

    private static boolean published(JsonObject document, JsonObject row) {
        JsonObject proof = transition(document, row);
        return proof.has("published") && proof.get("published").getAsBoolean();
    }

    private static void rejectEvolution(Path database) throws Exception {
        JsonObject document = readAuthority(database);
        for (JsonElement element : document.getAsJsonArray("mutations")) {
            JsonObject row = element.getAsJsonObject();
            if ("core-catalog-evolution-v1".equals(row.get("actorId").getAsString())) {
                row.addProperty("status", "REJECTED");
                row.addProperty("errorCode", "PROTO.RESOURCE_OPERATION_FAILED");
                row.addProperty("errorMessage", "CATALOG.SELECTOR_UNRESOLVED");
            }
        }
        writeAuthority(database, document);
    }

    private static void corruptEvolution(Path database, String field) throws Exception {
        JsonObject document = readAuthority(database);
        for (Map.Entry<String, JsonElement> entry : document.getAsJsonObject("evolutions").entrySet()) {
            entry.getValue().getAsJsonObject().addProperty(field, "0".repeat(64));
        }
        writeAuthority(database, document);
    }

    private static void clearEvolutions(Path database) throws Exception {
        JsonObject document = readAuthority(database);
        document.add("evolutions", new JsonObject());
        document.add("proofs", new JsonObject());
        writeAuthority(database, document);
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
