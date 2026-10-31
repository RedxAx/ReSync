package restudio.resync.flow.handler.generic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileHandlerPathPolicyTest {
    @TempDir
    Path root;

    @Test
    void resolvesNormalizedLogicalPathsWithoutHostPathResolution() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            FileHandler handler = new FileHandler(capability);
            assertEquals("flows/output.txt", handler.resolveSafePath("flows/./output.txt"));
            assertEquals(root.resolve(ManagedFlowFileCapability.ROOT_DIRECTORY).normalize(), capability.persistenceRoot());
        }
    }

    @Test
    void rejectsTraversalAndAbsolutePaths() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.write("../outside.txt", "blocked"));
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.write("/absolute.txt", "blocked"));
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.write("C:/absolute.txt", "blocked"));
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.write("nested\\outside.txt", "blocked"));
            assertFalse(Files.exists(root.resolve("outside.txt")));
        }
    }

    @Test
    void rejectsCrossRootSourcesAndTargets() throws Exception {
        Path outside = Files.writeString(root.getParent().resolve("outside-flow-file.txt"), "outside");
        try (ManagedFlowFileCapability capability = capability()) {
            capability.write("source.txt", "source");
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.copy(outside.toString(), "copied.txt"));
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.move("source.txt", outside.toString()));
            assertEquals("source", capability.read("source.txt"));
            assertEquals("outside", Files.readString(outside));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void legacyPhysicalFilesRemainUntouchedAndAreNotImported() throws Exception {
        Path legacy = Files.createDirectories(root.resolve("legacy")).resolve("value.txt");
        Files.writeString(legacy, "legacy");
        try (ManagedFlowFileCapability capability = capability()) {
            assertFalse(capability.exists("legacy/value.txt"));
            capability.write("legacy/value.txt", "managed");
            assertEquals("legacy", Files.readString(legacy));
            assertEquals("managed", capability.read("legacy/value.txt"));
        }
    }

    @Test
    void createsExplicitDirectoryRowsAndListsDeterministically() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            capability.createDirectory("nested/deeper");
            capability.write("nested/deeper/value.txt", "value");
            capability.write("nested/other.txt", "other");
            assertEquals(List.of("deeper", "other.txt"), capability.list("nested"));
            assertEquals(List.of("nested"), capability.list("."));
            assertThrows(ManagedFlowFileCapability.AccessException.class, () -> capability.delete("nested"));
            assertEquals("FILE_DIRECTORY_NOT_EMPTY",
                assertThrows(ManagedFlowFileCapability.AccessException.class,
                    () -> capability.delete("nested")).code());
        }
    }

    @Test
    void supportsReadWriteAppendCopyMoveSizeAndDelete() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            capability.createDirectory("nested");
            capability.write("nested/value.txt", "one\ntwo");
            capability.append("nested/value.txt", "\nthree");
            assertEquals("one\ntwo\nthree", capability.read("nested/value.txt"));
            assertEquals(List.of("one", "two", "three"), capability.readLines("nested/value.txt"));
            assertEquals(13L, capability.size("nested/value.txt"));
            assertTrue(capability.exists("nested/value.txt"));

            capability.copy("nested/value.txt", "copy.txt");
            capability.move("copy.txt", "moved.txt");
            assertFalse(capability.exists("copy.txt"));
            assertEquals("one\ntwo\nthree", capability.read("moved.txt"));
            assertEquals(List.of("moved.txt", "nested"), capability.list("."));
            assertTrue(capability.delete("moved.txt"));
            assertFalse(capability.exists("moved.txt"));
            assertTrue(capability.delete("nested/value.txt"));
            assertTrue(capability.delete("nested"));
        }
    }

    @Test
    void copyAndMoveFailuresRollbackTheirTransactions() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            capability.write("source.txt", "source");
            capability.write("blocked", "not-a-directory");
            assertEquals("PATH_NOT_DIRECTORY",
                assertThrows(ManagedFlowFileCapability.AccessException.class,
                    () -> capability.copy("source.txt", "blocked/copy.txt")).code());
            assertEquals("PATH_NOT_DIRECTORY",
                assertThrows(ManagedFlowFileCapability.AccessException.class,
                    () -> capability.move("source.txt", "blocked/moved.txt")).code());
            assertEquals("source", capability.read("source.txt"));
            assertFalse(capability.exists("blocked/copy.txt"));
            assertFalse(capability.exists("blocked/moved.txt"));
        }
    }

    @Test
    void survivesCloseAndReopenWithDurableContent() throws Exception {
        Path file;
        try (ManagedFlowFileCapability capability = capability()) {
            file = capability.root().resolve("durable/value.txt");
            capability.createDirectory("durable");
            capability.write("durable/value.txt", "persisted");
        }
        assertTrue(Files.isRegularFile(file));
        try (ManagedFlowFileCapability reopened = capability()) {
            assertEquals("persisted", reopened.read("durable/value.txt"));
            assertEquals(List.of("value.txt"), reopened.list("durable"));
        }
    }

    @Test
    void warmReadsObserveExternalContentAndRejectReplacedRoot() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            capability.write("value.txt", "original");
            assertEquals("original", capability.read("value.txt"));
            Files.writeString(capability.root().resolve("value.txt"), "external");
            assertEquals("external", capability.read("value.txt"));
            Files.move(capability.root(), root.resolve("previous-files"));
            Files.createDirectory(capability.root());
            assertThrows(IOException.class, () -> capability.read("value.txt"));
            assertFalse(capability.available());
        }
    }

    @Test
    void serializesConcurrentOperationsWithoutLostWrites() throws Exception {
        try (ManagedFlowFileCapability capability = capability();
             ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<?>> writes = new ArrayList<>();
            for (int index = 0; index < 24; index++) {
                int value = index;
                writes.add(executor.submit(() -> {
                    try {
                        capability.write("concurrent/" + value + ".txt", Integer.toString(value));
                    } catch (IOException exception) {
                        throw new IllegalStateException(exception);
                    }
                }));
            }
            for (Future<?> write : writes) {
                write.get();
            }
            assertEquals(24, capability.list("concurrent").size());
            assertEquals("17", capability.read("concurrent/17.txt"));
        }
    }

    @Test
    void physicalSymlinksCannotInfluenceLogicalOperations() throws Exception {
        Path outside = Files.createTempDirectory(root.getParent(), "resync-flow-file-outside-");
        Path legacyLink = root.resolve("legacy-link");
        try {
            try {
                Files.createSymbolicLink(legacyLink, outside);
            } catch (UnsupportedOperationException | IOException exception) {
                return;
            }
            try (ManagedFlowFileCapability capability = capability()) {
                capability.write("legacy-link/secret.txt", "managed");
                assertFalse(Files.exists(outside.resolve("secret.txt")));
                assertEquals("managed", capability.read("legacy-link/secret.txt"));
            }
        } finally {
            Files.deleteIfExists(legacyLink);
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void fileHandlerStartsWithoutSecureDirectoryStream() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            FileHandler handler = new FileHandler(capability);
            assertTrue(capability.available());
            assertEquals(root.resolve(ManagedFlowFileCapability.ROOT_DIRECTORY).normalize(), capability.persistenceRoot());
        }
    }

    @Test
    void corruptStorageDegradesOnlyFileCapability() throws Exception {
        try (ManagedFlowFileCapability capability = ManagedFlowFileCapability.unavailable(root,
            new IllegalStateException("corrupt managed flow-file database"))) {
            FileHandler handler = new FileHandler(capability);
            assertFalse(capability.available());
            assertEquals(root.resolve(ManagedFlowFileCapability.ROOT_DIRECTORY).normalize(), capability.persistenceRoot());
            FileHandler.FileOperationException failure = assertThrows(FileHandler.FileOperationException.class,
                () -> handler.resolveSafePath("value.txt"));
            assertEquals("FILE_CAPABILITY_UNAVAILABLE", failure.code());
            assertEquals("Managed flow-file storage is unavailable", failure.getMessage());
        }
    }

    @Test
    void quiesceAndRebindLifecycleUsesWholePersistenceRoot() throws Exception {
        Path reboundDataRoot = Files.createTempDirectory(root.getParent(), "rebound-data-");
        Path reboundPersistenceRoot = Files.createDirectory(reboundDataRoot.resolve(ManagedFlowFileCapability.ROOT_DIRECTORY));
        try (FileManagedFlowFileCapability ignored = new FileManagedFlowFileCapability(reboundDataRoot)) {
        }
        try (FileManagedFlowFileCapability capability = new FileManagedFlowFileCapability(root)) {
            capability.quiesce();
            assertThrows(ManagedFlowFileCapability.AccessException.class,
                () -> capability.write("blocked.txt", "blocked"));
            capability.rebind(reboundPersistenceRoot);
            assertEquals(reboundPersistenceRoot, capability.persistenceRoot());
            capability.resume();
            capability.write("rebound.txt", "rebound");
        }
        try (ManagedFlowFileCapability reopened = new FileManagedFlowFileCapability(reboundDataRoot)) {
            assertEquals("rebound", reopened.read("rebound.txt"));
        }
    }

    @Test
    void resumeIsTheOnlyTransitionOutOfQuiescedState() throws Exception {
        try (ManagedFlowFileCapability capability = capability()) {
            capability.quiesce();
            ManagedFlowFileCapability.AccessException blocked = assertThrows(
                ManagedFlowFileCapability.AccessException.class,
                () -> capability.write("blocked.txt", "blocked"));
            assertEquals("FILE_CAPABILITY_QUIESCED", blocked.code());
            capability.resume();
            capability.write("resumed.txt", "resumed");
            assertEquals("resumed", capability.read("resumed.txt"));
        }
    }

    private ManagedFlowFileCapability capability() {
        return new FileManagedFlowFileCapability(root);
    }
}
