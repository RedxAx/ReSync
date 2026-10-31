package restudio.resync.flow.handler.generic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ManagedFlowFilePersistenceParticipantTest {
    @TempDir
    Path temporary;

    @Test
    void rejectsSecondOwnerAndPreservesAppendsAcrossReopen() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("managed"));
        try (FileManagedFlowFileCapability source = new FileManagedFlowFileCapability(dataRoot)) {
            source.write("shared.txt", "A");
            assertThrows(IllegalArgumentException.class, () -> new FileManagedFlowFileCapability(dataRoot));
            source.append("shared.txt", "B");
            source.quiesce();
            source.rebind(source.root());
            source.resume();
            assertEquals("AB", source.read("shared.txt"));
        }
        try (FileManagedFlowFileCapability reopened = new FileManagedFlowFileCapability(dataRoot)) {
            assertEquals("AB", reopened.read("shared.txt"));
        }
    }
}
