package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.world.WorldManagementPersistenceParticipant;
import restudio.resync.world.WorldStateStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldManagementPersistenceParticipantTest {
    @TempDir
    Path temporary;

    @Test
    void quiesceBlocksWorldManagementWritesAndResumeReopensAdmission() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("source"));
        WorldStateStorage storage = new WorldStateStorage(dataRoot);
        WorldManagementPersistenceParticipant participant = participant(dataRoot, storage);

        storage.saveWorlds(List.of());
        participant.quiesce();
        assertThrows(IllegalStateException.class, () -> storage.saveWorlds(List.of()));

        participant.resume();
        storage.saveWorlds(List.of());
        assertTrue(Files.exists(storage.getRootPath().resolve("worlds.json")));
    }

    @Test
    void rebindRequiresQuiescenceAndKeepsThePreviousRootOnFailure() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("source"));
        WorldStateStorage storage = new WorldStateStorage(dataRoot);
        WorldManagementPersistenceParticipant participant = participant(dataRoot, storage);
        Path previousRoot = participant.root();
        Path replacement = temporary.resolve("replacement");
        Files.createDirectories(replacement.resolve("world-management"));

        assertThrows(IOException.class, () -> participant.rebind(replacement));
        participant.quiesce();
        assertThrows(IOException.class, () -> participant.rebind(temporary.resolve("missing")));
        assertEquals(previousRoot, participant.root());
        participant.rebind(replacement);
        assertEquals(replacement.resolve("world-management").toAbsolutePath().normalize(), participant.root());
        participant.resume();
    }


    private WorldManagementPersistenceParticipant participant(Path dataRoot, WorldStateStorage storage) {
        return new WorldManagementPersistenceParticipant(dataRoot, new WorldManagementPersistenceParticipant.Controller() {
            @Override
            public Path persistenceRoot() {
                return storage.getRootPath();
            }

            @Override
            public void flushPersistence() throws IOException {
                storage.flushPersistence();
            }

            @Override
            public void quiescePersistence() throws IOException {
                storage.quiescePersistence();
            }

            @Override
            public void resumePersistence() throws IOException {
                storage.resumePersistence();
            }

            @Override
            public void rebindPersistence(Path activeRoot) throws IOException {
                storage.rebindPersistence(activeRoot);
            }

            @Override
            public void healthCheckPersistence() throws IOException {
                storage.healthCheckPersistence();
            }
        });
    }
}
