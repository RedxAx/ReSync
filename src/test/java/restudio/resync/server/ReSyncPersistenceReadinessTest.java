package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.migration.PersistenceRootReadiness;
import restudio.resync.migration.RebindablePersistenceParticipant;
import restudio.resync.migration.ReSyncPersistenceCoordinator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReSyncPersistenceReadinessTest {
    @TempDir
    Path temporary;

    @Test
    void recordsTheExactRequiredGapWithoutClaimingTheWholeRoot() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        Path diagnosticsRoot = Files.createDirectory(dataRoot.resolve("diagnostics"));
        Path networkRoot = Files.createDirectory(dataRoot.resolve("network"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.requiredForRestore("resync.diagnostics", diagnosticsRoot, restoreSafe("resync.diagnostics", dataRoot, diagnosticsRoot)),
                ReSyncPersistenceTopology.unavailable("resync.network", networkRoot, "Network state is not rebound atomically")));

        PersistenceRootReadiness readiness = registration.readiness();
        assertFalse(registration.sealed());
        assertFalse(readiness.complete());
        assertEquals(List.of("resync.network"), readiness.requiredGaps().stream().map(PersistenceRootReadiness.Owner::owner).toList());
        assertEquals("Network state is not rebound atomically", readiness.owner("resync.network").reason());
        assertEquals(diagnosticsRoot, readiness.owner("resync.diagnostics").root());
        assertNotNull(readiness.payload().get("owners"));
        Map<String, Object> capability = ReSyncServer.persistenceCapability(coordinator, registration);
        Map<?, ?> capabilityReadiness = (Map<?, ?>) capability.get("rootReadiness");
        assertEquals(false, capabilityReadiness.get("complete"));
        assertEquals(List.of("resync.network"), capabilityReadiness.get("requiredGaps"));
    }

    @Test
    void preservesASpecificLocalUnavailableBlockerWithoutAnAggregateRootFallback() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-specific-local-blocker"));
        Path networkRoot = Files.createDirectory(dataRoot.resolve("network"));
        String reason = "Network adapter has no restore-safe participant identity";
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(coordinator, dataRoot, List.of(ReSyncPersistenceTopology.unavailable("resync.network", networkRoot, reason)));

        assertFalse(registration.sealed());
        assertEquals(List.of("resync.network"), registration.unavailableOwners());
        assertEquals(reason, registration.unavailableReasons().get("resync.network"));
        assertEquals(List.of("resync.network"), registration.readiness().requiredGaps().stream()
            .map(PersistenceRootReadiness.Owner::owner).toList());

        assertTrue(registration.readiness().unavailableOwners().stream()
            .noneMatch(owner -> owner.owner().equals("resync.root")));
        assertEquals(false, ReSyncServer.persistenceCapability(coordinator, registration).get("snapshot"));
    }

    @Test
    void optionalMissingOwnersDoNotHideRequiredReadiness() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-optional"));
        Path requiredRoot = Files.createDirectory(dataRoot.resolve("required"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.requiredForRestore("required", requiredRoot, restoreSafe("required", dataRoot, requiredRoot)),
                ReSyncPersistenceTopology.optional("optional", dataRoot.resolve("optional"), null)));

        assertTrue(registration.sealed());
        assertTrue(registration.readiness().complete());
        assertEquals(List.of("optional"), registration.readiness().unavailableOwners().stream()
            .map(PersistenceRootReadiness.Owner::owner).toList());
        assertTrue(registration.readiness().requiredGaps().isEmpty());
    }

    @Test
    void boundedAssetOwnerRemainsVisibleWhileWholeRootIsUnavailable() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-assets"));
        Path diagnosticsRoot = Files.createDirectory(dataRoot.resolve("diagnostics"));
        Path assetsRoot = Files.createDirectory(dataRoot.resolve("assets"));
        Path networkRoot = Files.createDirectory(dataRoot.resolve("network"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.requiredForRestore(
                    "resync.diagnostics", diagnosticsRoot, restoreSafe("resync.diagnostics", dataRoot, diagnosticsRoot)),
                ReSyncPersistenceTopology.requiredForRestore(
                    "resync.assets", assetsRoot, restoreSafe("resync.assets", dataRoot, assetsRoot)),
                ReSyncPersistenceTopology.unavailable(
                    "resync.network", networkRoot, "Network persistence ownership is not proven")));

        assertFalse(registration.sealed());
        assertEquals(List.of("resync.assets", "resync.diagnostics"), registration.registeredOwners());
        assertEquals(List.of("resync.network"), registration.unavailableOwners());
        assertEquals(List.of("resync.network"), registration.readiness().requiredGaps().stream()
            .map(PersistenceRootReadiness.Owner::owner).toList());
        assertEquals(List.of("resync.assets", "resync.diagnostics"), coordinator.registeredParticipants().stream()
            .map(participant -> participant.owner()).sorted().toList());

        Map<String, Object> capability = ReSyncServer.persistenceCapability(coordinator, registration);
        assertEquals(List.of("resync.assets", "resync.diagnostics"), capability.get("registeredOwners"));
        assertEquals(List.of("resync.network"), capability.get("unavailableOwners"));
        assertEquals(false, capability.get("available"));
        assertEquals(false, capability.get("snapshot"));
        assertEquals(false, capability.get("restore"));
    }

    @Test
    void topologyFallbackPublishesAnExplicitRootGap() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-fallback"));

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.failClosed(
            dataRoot, "Topology registration failed before participant inventory was complete");

        assertFalse(registration.sealed());
        assertEquals(List.of("resync.root"), registration.unavailableOwners());
        assertEquals("Topology registration failed before participant inventory was complete",
            registration.unavailableReasons().get("resync.root"));
        assertEquals(List.of("resync.root"), registration.readiness().requiredGaps().stream()
            .map(PersistenceRootReadiness.Owner::owner).toList());
        assertFalse(registration.readiness().complete());
    }


    @Test
    void shutdownRemovesPersistenceCapabilityAfterTheFenceBoundary() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-shutdown"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.requiredForRestore("state", stateRoot, restoreSafe("state", dataRoot, stateRoot))));

        assertTrue(registration.sealed());
        assertTrue((Boolean) ReSyncServer.persistenceCapability(coordinator, registration).get("available"));

        coordinator.close();

        Map<String, Object> capability = ReSyncServer.persistenceCapability(coordinator, registration);
        assertFalse((Boolean) capability.get("available"));
        assertFalse((Boolean) capability.get("restoreReady"));
        assertEquals(false, capability.get("snapshot"));
        assertEquals("CLOSED", ((Map<?, ?>) capability.get("shutdown")).get("state"));
    }

    @Test
    void productionAuthorityExportRequiresCurrentRestoreReadyPersistence() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-authority-export-readiness"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.requiredForRestore("state", stateRoot, restoreSafe("state", dataRoot, stateRoot))));

        assertTrue(registration.sealed());
        assertTrue(coordinator.restoreReady());

        coordinator.beginShutdown();

        assertThrows(IOException.class,
            () -> ReSyncServer.requireProductionAuthorityExportReady(coordinator, registration));
    }

    private ReSyncPersistenceCoordinator coordinator(Path dataRoot) throws IOException {
        return new ReSyncPersistenceCoordinator(dataRoot, false);
    }

    private RebindablePersistenceParticipant restoreSafe(String owner, Path dataRoot, Path initialRoot) {
        Path relative = dataRoot.toAbsolutePath().normalize().relativize(initialRoot.toAbsolutePath().normalize());
        return new RebindablePersistenceParticipant() {
            private Path activeRoot = initialRoot;

            @Override
            public String owner() {
                return owner;
            }

            @Override
            public Path root() {
                return activeRoot;
            }

            @Override
            public void flush() {
            }

            @Override
            public void quiesce() {
            }

            @Override
            public void resume() {
            }

            @Override
            public void rebind(Path activeRoot) {
                this.activeRoot = activeRoot.resolve(relative).normalize();
            }

            @Override
            public void healthCheck() {
            }
        };
    }
}
