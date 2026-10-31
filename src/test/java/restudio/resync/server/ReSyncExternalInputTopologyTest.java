package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.migration.PersistenceExternalInput;
import restudio.resync.migration.PersistenceParticipant;
import restudio.resync.migration.ReSyncPersistenceCoordinator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReSyncExternalInputTopologyTest {
    @TempDir
    Path temporary;

    @Test
    void topologyRegistersInputsWithoutTurningThemIntoWriters() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("resync"));
        Path owned = Files.writeString(root.resolve("owned.json"), "{}");
        ReSyncPersistenceCoordinator coordinator = new ReSyncPersistenceCoordinator(root, false);
        PersistenceParticipant participant = new PersistenceParticipant() {
            @Override
            public String owner() {
                return "owned";
            }

            @Override
            public Path root() {
                return owned;
            }
        };

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(coordinator, root, List.of(ReSyncPersistenceTopology.safeNoOp("owned", owned, participant)));

        assertTrue(registration.sealed());
        assertEquals(List.of("dataRoot/nodes", "resync.properties"), registration.readiness().externalInputs().stream()
            .map(PersistenceExternalInput.Input::id).toList());
        assertEquals(List.of("dataRoot/nodes", "resync.properties"), coordinator.participants().externalInputs().stream()
            .map(PersistenceExternalInput.Input::id).toList());
    }

}
