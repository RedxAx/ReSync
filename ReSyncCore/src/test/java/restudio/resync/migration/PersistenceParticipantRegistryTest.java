package restudio.resync.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceParticipantRegistryTest {
    @TempDir
    Path temporary;

    @Test
    void compensatesQuiescedParticipantsAfterUncheckedFailureAndRetainsResumeFailures() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("quiesce-source"));
        Path firstRoot = Files.createDirectory(source.resolve("first"));
        Path secondRoot = Files.createDirectory(source.resolve("second"));
        List<String> calls = new ArrayList<>();
        RuntimeException quiesceFailure = new IllegalStateException("quiesce failed");
        IOException resumeFailure = new IOException("resume failed");
        PersistenceParticipantRegistry registry = new PersistenceParticipantRegistry(source);
        registry.register(quiesceParticipant("first", firstRoot, calls, null, resumeFailure, Set.of("second")));
        registry.register(quiesceParticipant("second", secondRoot, calls, quiesceFailure, null, Set.of()));

        IllegalStateException failure = assertThrows(IllegalStateException.class, registry::quiesceAll);

        assertSame(quiesceFailure, failure);
        assertEquals(List.of("first:quiesce", "second:quiesce", "first:resume"), calls);
        assertEquals(1, failure.getSuppressed().length);
        assertSame(resumeFailure, failure.getSuppressed()[0]);
    }

    private static PersistenceParticipant quiesceParticipant(String owner, Path root, List<String> calls,
                                                             RuntimeException quiesceFailure, IOException resumeFailure, Set<String> dependencies) {
        return new PersistenceParticipant() {
            @Override
            public String owner() {
                return owner;
            }

            @Override
            public Path root() {
                return root;
            }

            @Override
            public Set<String> resumeDependencies() {
                return dependencies;
            }

            @Override
            public void quiesce() throws IOException {
                calls.add(owner + ":quiesce");
                if (quiesceFailure != null) {
                    throw quiesceFailure;
                }
            }

            @Override
            public void resume() throws IOException {
                calls.add(owner + ":resume");
                if (resumeFailure != null) {
                    throw resumeFailure;
                }
            }
        };
    }

}
