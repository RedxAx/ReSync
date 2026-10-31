package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.flow.handler.generic.ManagedFlowFileCapability;
import restudio.resync.flow.handler.generic.ManagedFlowFilePersistenceParticipant;
import restudio.resync.flow.handler.generic.FileManagedFlowFileCapability;
import restudio.resync.migration.ReSyncPersistenceCoordinator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedFlowFilePersistenceTopologyTest {
    @TempDir
    Path temporary;

    @Test
    void registersTheExactStoreAndClosesItThroughTheCoordinator() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        FileManagedFlowFileCapability capability = new FileManagedFlowFileCapability(dataRoot);
        ManagedFlowFilePersistenceParticipant participant = new ManagedFlowFilePersistenceParticipant(dataRoot, capability);
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(coordinator, dataRoot, List.of(ReSyncPersistenceTopology.requiredForRestore(
                ManagedFlowFilePersistenceParticipant.OWNER, participant.root(), participant)));

        assertTrue(registration.sealed());
        assertEquals(List.of(ManagedFlowFilePersistenceParticipant.OWNER), registration.registeredOwners());
        assertTrue(registration.readiness().complete());
        assertTrue(registration.readiness().uncoveredWriterIds().isEmpty());

        coordinator.close();
        assertFalse(capability.available());
    }

    @Test
    void restoreRebindMovesTheExactStoreOnlyToAnExistingValidatedDatabase() throws Exception {
        Path sourceRoot = Files.createDirectory(temporary.resolve("source"));
        Path targetRoot = Files.createDirectory(temporary.resolve("target"));
        try (FileManagedFlowFileCapability target = new FileManagedFlowFileCapability(targetRoot)) {
            target.write("from-target.txt", "target");
        }
        FileManagedFlowFileCapability source = new FileManagedFlowFileCapability(sourceRoot);
        ManagedFlowFilePersistenceParticipant participant = new ManagedFlowFilePersistenceParticipant(sourceRoot, source);
        ReSyncPersistenceCoordinator coordinator = coordinator(sourceRoot);
        ReSyncPersistenceTopology.register(coordinator, sourceRoot, List.of(ReSyncPersistenceTopology.requiredForRestore(
                ManagedFlowFilePersistenceParticipant.OWNER, participant.root(), participant)));

        coordinator.participants().quiesceAll();
        coordinator.participants().rebindAll(targetRoot);
        coordinator.participants().resumeAll();

        assertEquals(targetRoot.resolve(ManagedFlowFileCapability.ROOT_DIRECTORY).toAbsolutePath().normalize(), source.persistenceRoot());
        assertEquals("target", source.read("from-target.txt"));
        coordinator.close();
    }

    @Test
    void stagedParticipantClosesWhenModuleInitializationAborts() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("module-failure"));
        FileManagedFlowFileCapability capability = new FileManagedFlowFileCapability(dataRoot);
        ManagedFlowFilePersistenceParticipant participant = new ManagedFlowFilePersistenceParticipant(dataRoot, capability);
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        coordinator.register(participant);

        try {
            throw new IllegalStateException("module initialization failed");
        } catch (IllegalStateException ignored) {
            assertEquals("CLOSED", coordinator.close().payload().get("state"));
        }

        try (FileManagedFlowFileCapability reopened = new FileManagedFlowFileCapability(dataRoot)) {
            assertTrue(reopened.available());
        }
    }

    private ReSyncPersistenceCoordinator coordinator(Path dataRoot) throws Exception {
        return new ReSyncPersistenceCoordinator(dataRoot, false);
    }
}
