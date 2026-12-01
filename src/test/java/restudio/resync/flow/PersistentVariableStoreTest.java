package restudio.resync.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistentVariableStoreTest {
    @TempDir
    Path temporary;

    @Test
    void startupRestoresThePreviousJournalWhenTheCurrentFileIsMissing() throws Exception {
        PersistentVariableStore store = new PersistentVariableStore(temporary);
        store.set("global.score", 4D);
        store.close();
        Path file = store.root();
        String previous = Files.readString(file.resolveSibling(file.getFileName() + ".previous"));
        Files.delete(file);

        PersistentVariableStore reopened = new PersistentVariableStore(temporary);

        assertEquals(Map.of("global.score", 4D), reopened.getAll());
        assertEquals(previous, Files.readString(file));
        reopened.close();
    }

    @Test
    void quiesceResumeAndRebindUseAStagedCandidateAndPreserveTheSourceOnFailure() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        PersistentVariableStore store = new PersistentVariableStore(source);
        store.set("global.score", 4D);
        store.quiesce();
        byte[] sourceBytes = Files.readAllBytes(store.root());

        assertThrows(IllegalStateException.class, () -> store.set("global.score", 5D));

        Path invalid = Files.createDirectory(temporary.resolve("invalid"));
        Files.writeString(invalid.resolve(PersistentVariableStore.FILE_NAME), "{broken");
        assertThrows(IOException.class, () -> store.rebind(invalid));
        assertEquals(source.resolve(PersistentVariableStore.FILE_NAME).toAbsolutePath().normalize(), store.root());
        assertArrayEquals(sourceBytes, Files.readAllBytes(source.resolve(PersistentVariableStore.FILE_NAME)));
        assertEquals(Map.of("global.score", 4D), store.getAll());

        Path candidate = Files.createDirectory(temporary.resolve("candidate"));
        PersistentVariableStore candidateStore = new PersistentVariableStore(candidate);
        candidateStore.set("global.score", 9D);
        candidateStore.set("global.extra", "candidate");
        candidateStore.close();

        store.rebind(candidate);
        assertEquals(candidate.resolve(PersistentVariableStore.FILE_NAME).toAbsolutePath().normalize(), store.root());
        assertEquals(1L, store.generation());
        assertEquals(Map.of("global.score", 9D, "global.extra", "candidate"), store.getAll());

        store.resume();
        store.healthCheck();
        assertFalse(store.isPersistenceQuiesced());
    }

    @Test
    void failedSaveDoesNotAdvanceMemoryAndHealthDetectsExternalDrift() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        PersistentVariableStore store = new PersistentVariableStore(source);
        store.set("global.score", 4D);
        byte[] original = Files.readAllBytes(store.root());

        Files.delete(store.root());
        Files.createDirectory(store.root());
        assertThrows(IllegalStateException.class, () -> store.set("global.score", 8D));
        assertEquals(Map.of("global.score", 4D), store.getAll());

        Files.delete(store.root());
        Files.writeString(store.root(), "{}");
        assertThrows(IOException.class, store::healthCheck);
        assertEquals(Map.of("global.score", 4D), store.getAll());
        assertTrue(original.length > 0);
    }
}
