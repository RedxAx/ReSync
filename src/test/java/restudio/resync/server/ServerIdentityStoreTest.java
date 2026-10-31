package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ServerIdentityStoreTest {

    @Test
    void preservesIdentityAcrossReopenAndDataRootMove(@TempDir Path temporary) throws Exception {
        Path originalRoot = Files.createDirectory(temporary.resolve("original"));
        ServerIdentityStore original = ServerIdentityStore.open(originalRoot.resolve("server-id"));
        ServerIdentityStore reopened = ServerIdentityStore.open(originalRoot.resolve("server-id"));
        Path movedRoot = Files.move(originalRoot, temporary.resolve("moved"));
        ServerIdentityStore moved = ServerIdentityStore.open(movedRoot.resolve("server-id"));

        assertEquals(original.serverId(), reopened.serverId());
        assertEquals(original.serverId(), moved.serverId());
        assertTrue(original.freshInstall());
        assertFalse(reopened.freshInstall());
        assertFalse(moved.freshInstall());
    }

    @Test
    void rejectsInvalidPersistedIdentityWithoutReplacingIt(@TempDir Path temporary) throws Exception {
        Path identity = temporary.resolve("server-id");
        Files.writeString(identity, "invalid");

        assertThrows(IOException.class, () -> ServerIdentityStore.open(identity));
        assertEquals("invalid", Files.readString(identity));
    }

    @Test
    void missingIdentityInAnExistingDataRootFailsClosed(@TempDir Path temporary) throws Exception {
        Files.writeString(temporary.resolve("config.properties"), "enabled=true\n");
        Files.createDirectories(temporary.resolve("assets"));
        Files.writeString(temporary.resolve("assets/content.json"), "{}");

        assertThrows(IOException.class, () -> ServerIdentityStore.open(temporary.resolve("server-id")));
    }

    @Test
    void rejectsSymlinkProjectionWithoutReadingOutsideRoot(@TempDir Path temporary) throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("symlink-projection"));
        Path outside = temporary.resolve("outside");
        Files.writeString(outside, "outside");
        Path identity = dataRoot.resolve(ServerIdentityStore.FILE_NAME);
        try {
            Files.createSymbolicLink(identity, outside);
        } catch (UnsupportedOperationException | IOException exception) {
            return;
        }

        assertThrows(Exception.class, () -> ServerIdentityStore.open(identity));
        assertEquals("outside", Files.readString(outside));
    }

    @Test
    void rejectsEverySymlinkAuthorityArtifactWithoutReadingOutsideRoot(@TempDir Path temporary) throws Exception {
        List<String> names = List.of(ServerIdentityStore.AUTHORITY_FILE);
        for (int index = 0; index < names.size(); index++) {
            Path dataRoot = Files.createDirectory(temporary.resolve("symlink-authority-" + index));
            ServerIdentityStore store = ServerIdentityStore.open(dataRoot.resolve(ServerIdentityStore.FILE_NAME));
            Path outside = Files.writeString(temporary.resolve("outside-authority-" + index), "outside");
            Path artifact = dataRoot.resolve(names.get(index));
            Files.deleteIfExists(artifact);
            try {
                Files.createSymbolicLink(artifact, outside);
            } catch (UnsupportedOperationException | IOException exception) {
                return;
            }

            assertThrows(IOException.class, () -> ServerIdentityStore.open(store.path()), names.get(index));
            assertEquals("outside", Files.readString(outside));
        }
    }

}
