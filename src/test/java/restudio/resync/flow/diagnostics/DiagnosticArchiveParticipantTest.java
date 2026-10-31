package restudio.resync.flow.diagnostics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiagnosticArchiveParticipantTest {
    @TempDir
    Path temporary;

    @Test
    void rebindsRetainedArchive() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        Path sourceDiagnostics = Files.createDirectory(source.resolve("diagnostics"));
        DiagnosticArchiveParticipant participant = new DiagnosticArchiveParticipant(source, sourceDiagnostics);
        Path target = Files.createDirectory(temporary.resolve("target"));
        Path targetDiagnostics = Files.createDirectory(target.resolve("diagnostics"));

        participant.quiesce();
        participant.rebind(target);
        participant.resume();

        assertEquals(targetDiagnostics, participant.root());
    }

}
