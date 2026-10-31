package restudio.resync.storage;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssetTransactionCoordinatorTest {
    private static final Gson GSON = new Gson();

    @TempDir
    Path tempDir;

    @Test
    void typedCasSequenceReplayAndListenerIsolationRemainAtomic() throws Exception {
        Path root = tempDir.resolve("assets");
        AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey("flow", "main");
        AtomicInteger delivered = new AtomicInteger();
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            coordinator.addListener(result -> {
                throw new IllegalStateException("listener failure");
            });
            coordinator.addListener(result -> delivered.incrementAndGet());
            UUID mutationId = UUID.fromString("11111111-1111-4111-8111-111111111111");
            AssetTransactionCoordinator.TransactionRequest request = new AssetTransactionCoordinator.TransactionRequest(
                mutationId, project, List.of(AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/main.json"),
                AssetTransactionCoordinator.Missing.INSTANCE, "payload".getBytes(StandardCharsets.UTF_8))), List.of());

            AssetTransactionCoordinator.TransactionResult committed = coordinator.transact(request);
            AssetTransactionCoordinator.TransactionResult replayed = coordinator.transact(request);

            assertEquals(1L, committed.rootSequence());
            assertEquals(committed.rootSequence(), replayed.rootSequence());
            assertTrue(replayed.replay());
            assertEquals(1, delivered.get());
            assertEquals(1, coordinator.listenerFailures().size());
            assertInstanceOf(AssetTransactionCoordinator.Live.class, committed.states().get(key));
            assertEquals("payload", Files.readString(root.resolve("Blueprints/Flows/main.json")));
            assertTrue(Files.isRegularFile(root.resolve(".store/state.json")));
            assertTrue(Files.isRegularFile(root.resolve("project.json")));
            assertThrows(AssetTransactionCoordinator.MutationConflictException.class, () -> coordinator.transact(
                new AssetTransactionCoordinator.TransactionRequest(mutationId, project,
                    List.of(AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/main.json"),
                        AssetTransactionCoordinator.Missing.INSTANCE, "different".getBytes(StandardCharsets.UTF_8))), List.of())));
        }
    }

    @Test
    void fairRootLockAllowsOnlyOneConcurrentMissingCas() throws Exception {
        Path root = tempDir.resolve("concurrent-assets");
        try (AssetTransactionCoordinator first = AssetTransactionCoordinator.open(root, GSON);
             AssetTransactionCoordinator second = AssetTransactionCoordinator.open(root.resolve("."), GSON);
             var executor = Executors.newFixedThreadPool(2)) {
            AssetTransactionCoordinator.ExpectedProject project = first.read(AssetTransactionCoordinator.Snapshot::project);
            AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey("function", "shared");
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> left = executor.submit(() -> compete(first, project, key,
                UUID.fromString("22222222-2222-4222-8222-222222222222"), ready, start));
            Future<Boolean> right = executor.submit(() -> compete(second, project, key,
                UUID.fromString("33333333-3333-4333-8333-333333333333"), ready, start));

            ready.await();
            start.countDown();

            assertTrue(left.get() ^ right.get());
            long rootSequence = first.read(AssetTransactionCoordinator.Snapshot::rootSequence);
            assertEquals(1L, rootSequence);
        }
    }

    @Test
    void projectDeltasMutateTheCanonicalProjectWithoutDroppingUnknownFields() throws Exception {
        Path root = tempDir.resolve("project-assets");
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(
                UUID.fromString("44444444-4444-4444-8444-444444444444"), project, List.of(),
                List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("serverId"), JsonParser.parseString("\"project\"")),
                    AssetTransactionCoordinator.ProjectDelta.set(List.of("unknown"), JsonParser.parseString("{\"keep\":true}")),
                    AssetTransactionCoordinator.ProjectDelta.set(List.of("folders"), JsonParser.parseString("[]")))));
            project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(
                UUID.fromString("55555555-5555-4555-8555-555555555555"), project, List.of(),
                List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("folders"),
                    JsonParser.parseString("[{\"path\":\"Blueprints\"}]")))));

            String projectJson = Files.readString(root.resolve("project.json"));
            assertTrue(projectJson.contains("\"keep\":true"));
            assertTrue(projectJson.contains("\"Blueprints\""));
        }
    }

    @Test
    void deleteRecreateAbaAndSameByteStaleRevisionAreRejected() throws Exception {
        Path root = tempDir.resolve("aba-assets");
        AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey("flow", "aba");
        byte[] payload = "same".getBytes(StandardCharsets.UTF_8);
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            AssetTransactionCoordinator.TransactionResult created = coordinator.transact(request("60000000-0000-4000-8000-000000000001",
                project, AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/aba.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, payload)));
            AssetTransactionCoordinator.Live first = (AssetTransactionCoordinator.Live) created.states().get(key);
            AssetTransactionCoordinator.TransactionResult saved = coordinator.transact(request("60000000-0000-4000-8000-000000000002",
                project, AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/aba.json"), first, payload)));
            AssetTransactionCoordinator.Live second = (AssetTransactionCoordinator.Live) saved.states().get(key);

            assertEquals(first.hash(), second.hash());
            assertEquals(first.revision() + 1L, second.revision());
            assertThrows(AssetTransactionCoordinator.StateConflictException.class, () -> coordinator.transact(request(
                "60000000-0000-4000-8000-000000000003", project,
                AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/aba.json"), first, payload))));

            AssetTransactionCoordinator.TransactionResult deleted = coordinator.transact(request("60000000-0000-4000-8000-000000000004",
                project, AssetTransactionCoordinator.AssetDelta.delete(key, Path.of("Blueprints/Flows/aba.json"), second)));
            AssetTransactionCoordinator.Deleted tombstone = (AssetTransactionCoordinator.Deleted) deleted.states().get(key);
            AssetTransactionCoordinator.TransactionResult recreated = coordinator.transact(request("60000000-0000-4000-8000-000000000005",
                project, AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/aba.json"), tombstone, payload)));

            assertEquals(tombstone.revision() + 1L, recreated.states().get(key).revision());
        }
    }

    @Test
    void restartReplaysTheOriginalMutationAndPreservesRootSequence() throws Exception {
        Path root = tempDir.resolve("restart-assets");
        AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey("flow", "restart");
        AssetTransactionCoordinator.TransactionRequest request;
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            request = request("70000000-0000-4000-8000-000000000001",
                coordinator.read(AssetTransactionCoordinator.Snapshot::project),
                AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Flows/restart.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, "restart".getBytes(StandardCharsets.UTF_8)));
            assertEquals(1L, coordinator.transact(request).rootSequence());
        }

        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            AssetTransactionCoordinator.TransactionResult replay = coordinator.transact(request);
            assertTrue(replay.replay());
            assertEquals(1L, replay.rootSequence());
            long rootSequence = coordinator.read(AssetTransactionCoordinator.Snapshot::rootSequence);
            assertEquals(1L, rootSequence);
        }
    }

    @Test
    void rejectsWritesNestedUnderAnExistingAssetFile() throws Exception {
        Path root = tempDir.resolve("nested-file-parent-assets");
        AssetTransactionCoordinator.AssetKey source = new AssetTransactionCoordinator.AssetKey("advancement_tree", "asd");
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            coordinator.transact(request("72000000-0000-4000-8000-000000000001",
                coordinator.read(AssetTransactionCoordinator.Snapshot::project),
                AssetTransactionCoordinator.AssetDelta.write(source, Path.of("Content/Advancements/asd.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, "source".getBytes(StandardCharsets.UTF_8))));
            AssetTransactionCoordinator.AssetKey copy = new AssetTransactionCoordinator.AssetKey("advancement_tree", "asd_copy");
            assertThrows(IOException.class, () -> coordinator.transact(request("72000000-0000-4000-8000-000000000002",
                coordinator.read(AssetTransactionCoordinator.Snapshot::project),
                AssetTransactionCoordinator.AssetDelta.write(copy, Path.of("Content/Advancements/asd.json/asd_copy.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, "copy".getBytes(StandardCharsets.UTF_8)))));
            assertEquals("source", Files.readString(root.resolve("Content/Advancements/asd.json")));
            assertFalse(Files.exists(root.resolve("Content/Advancements/asd.json/asd_copy.json")));
        }
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            assertEquals("source", Files.readString(root.resolve("Content/Advancements/asd.json")));
            assertEquals(1L, coordinator.read(AssetTransactionCoordinator.Snapshot::rootSequence));
        }
        assertFalse(Files.exists(root.resolve(".store/journal.json")));
        assertFalse(Files.exists(root.resolve(".transactions")));
    }

    @Test
    void normalizedIntentOrderingIsIndependentOfDeltaOrder() throws Exception {
        Path leftRoot = tempDir.resolve("ordered-left");
        Path rightRoot = tempDir.resolve("ordered-right");
        UUID mutationId = UUID.fromString("90000000-0000-4000-8000-000000000001");
        AssetTransactionCoordinator.AssetKey firstKey = new AssetTransactionCoordinator.AssetKey("flow", "first");
        AssetTransactionCoordinator.AssetKey secondKey = new AssetTransactionCoordinator.AssetKey("function", "second");
        String leftHash;
        String rightHash;
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(leftRoot, GSON)) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            leftHash = coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(mutationId, project,
                List.of(AssetTransactionCoordinator.AssetDelta.write(secondKey, Path.of("b.json"), AssetTransactionCoordinator.Missing.INSTANCE,
                        "b".getBytes(StandardCharsets.UTF_8)),
                    AssetTransactionCoordinator.AssetDelta.write(firstKey, Path.of("a.json"), AssetTransactionCoordinator.Missing.INSTANCE,
                        "a".getBytes(StandardCharsets.UTF_8))),
                List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("z"), JsonParser.parseString("1")),
                    AssetTransactionCoordinator.ProjectDelta.set(List.of("a"), JsonParser.parseString("2"))))).intentHash();
        }
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(rightRoot, GSON)) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            rightHash = coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(mutationId, project,
                List.of(AssetTransactionCoordinator.AssetDelta.write(firstKey, Path.of("a.json"), AssetTransactionCoordinator.Missing.INSTANCE,
                        "a".getBytes(StandardCharsets.UTF_8)),
                    AssetTransactionCoordinator.AssetDelta.write(secondKey, Path.of("b.json"), AssetTransactionCoordinator.Missing.INSTANCE,
                        "b".getBytes(StandardCharsets.UTF_8))),
                List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("a"), JsonParser.parseString("2")),
                    AssetTransactionCoordinator.ProjectDelta.set(List.of("z"), JsonParser.parseString("1"))))).intentHash();
        }
        assertEquals(leftHash, rightHash);
    }

    @Test
    void closeWaitsForListenerDeliveryAndFinalCloseReleasesTheOsLock() throws Exception {
        Path root = tempDir.resolve("close-assets");
        AssetTransactionCoordinator first = AssetTransactionCoordinator.open(root, GSON);
        AssetTransactionCoordinator second = AssetTransactionCoordinator.open(root, GSON);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        first.addListener(result -> {
            entered.countDown();
            try {
                if (!release.await(5L, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Listener release timed out");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?> transaction = executor.submit(() -> {
                return first.transact(new AssetTransactionCoordinator.TransactionRequest(
                    UUID.fromString("a0000000-0000-4000-8000-000000000001"),
                    first.read(AssetTransactionCoordinator.Snapshot::project), List.of(),
                    List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("serverId"), JsonParser.parseString("\"project\"")))));
            });
            assertTrue(entered.await(5L, TimeUnit.SECONDS));
            Future<?> closing = executor.submit(() -> {
                first.close();
                return null;
            });
            try {
                assertThrows(TimeoutException.class, () -> closing.get(50L, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
            }
            transaction.get();
            closing.get();
        }

        Path lockPath = root.resolve(".store/root.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.WRITE)) {
            assertThrows(OverlappingFileLockException.class, channel::tryLock);
            second.close();
            try (FileLock lock = channel.tryLock()) {
                assertNotNull(lock);
            }
        } finally {
            second.close();
        }
    }

    @Test
    void listenersKeepRegistrationOrderAndClosedRegistrationsReceiveNothing() throws Exception {
        Path root = tempDir.resolve("listener-order-assets");
        List<Integer> order = new ArrayList<>();
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            coordinator.addListener(result -> order.add(1));
            AssetTransactionCoordinator.ListenerRegistration removed = coordinator.addListener(result -> order.add(2));
            coordinator.addListener(result -> order.add(3));
            removed.close();

            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(
                UUID.fromString("a1000000-0000-4000-8000-000000000001"),
                coordinator.read(AssetTransactionCoordinator.Snapshot::project), List.of(),
                List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("serverId"), JsonParser.parseString("\"project\"")))));

            assertEquals(List.of(1, 3), order);
        }
    }

    @Test
    void listenerTriggeredFinalCloseDefersOsLockReleaseUntilDeliveryCompletes() throws Exception {
        Path root = tempDir.resolve("listener-close-assets");
        AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON);
        AtomicInteger lockChecks = new AtomicInteger();
        coordinator.addListener(result -> {
            try {
                coordinator.close();
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        });
        coordinator.addListener(result -> {
            try (FileChannel channel = FileChannel.open(root.resolve(".store/root.lock"), StandardOpenOption.WRITE)) {
                assertThrows(OverlappingFileLockException.class, channel::tryLock);
                lockChecks.incrementAndGet();
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        });

        coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(
            UUID.fromString("a2000000-0000-4000-8000-000000000001"),
            coordinator.read(AssetTransactionCoordinator.Snapshot::project), List.of(),
            List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("serverId"), JsonParser.parseString("\"project\"")))));

        assertEquals(1, lockChecks.get());
        try (FileChannel channel = FileChannel.open(root.resolve(".store/root.lock"), StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            assertNotNull(lock);
        } finally {
            coordinator.close();
        }
    }

    @Test
    void assetPathsRejectControlCharacters() throws Exception {
        Path root = tempDir.resolve("control-path-assets");
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey("flow", "control");
            assertThrows(IOException.class, () -> coordinator.transact(request("b4000000-0000-4000-8000-000000000001",
                coordinator.read(AssetTransactionCoordinator.Snapshot::project),
                AssetTransactionCoordinator.AssetDelta.write(key, Path.of("bad\u007f.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, new byte[]{1}))));
        }
    }

    @Test
    void relocateAndTransformedReclassificationPreserveAtomicLineage() throws Exception {
        Path root = tempDir.resolve("relocate-reclassify-assets");
        AssetTransactionCoordinator.AssetKey sourceKey = new AssetTransactionCoordinator.AssetKey("legacy-flow", "main");
        AssetTransactionCoordinator.AssetKey targetKey = new AssetTransactionCoordinator.AssetKey("flow", "main");
        byte[] original = "legacy".getBytes(StandardCharsets.UTF_8);
        byte[] normalized = "normalized".getBytes(StandardCharsets.UTF_8);
        byte[] transformed = "typed".getBytes(StandardCharsets.UTF_8);
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, GSON)) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            AssetTransactionCoordinator.Live created = (AssetTransactionCoordinator.Live) coordinator.transact(request(
                "c1000000-0000-4000-8000-000000000001", project,
                AssetTransactionCoordinator.AssetDelta.write(sourceKey, Path.of("legacy/main.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, original))).states().get(sourceKey);
            assertThrows(IllegalArgumentException.class, () -> new AssetTransactionCoordinator.AssetDelta(sourceKey,
                Path.of("canonical/main.json"), Path.of("legacy/main.json"), created,
                "changed".getBytes(StandardCharsets.UTF_8), false, null, null, false));
            AssetTransactionCoordinator.Live relocated = (AssetTransactionCoordinator.Live) coordinator.transact(request(
                "c1000000-0000-4000-8000-000000000002", project,
                AssetTransactionCoordinator.AssetDelta.relocate(sourceKey, Path.of("legacy/main.json"),
                    Path.of("canonical/main.json"), created, original))).states().get(sourceKey);

            assertTrue(Files.notExists(root.resolve("legacy/main.json")));
            assertEquals(root.resolve("canonical/main.json").toAbsolutePath().normalize(),
                coordinator.read(snapshot -> snapshot.path(sourceKey).orElseThrow()));
            AssetTransactionCoordinator.Live normalizedState = (AssetTransactionCoordinator.Live) coordinator.transact(request(
                "c1000000-0000-4000-8000-000000000004", project,
                AssetTransactionCoordinator.AssetDelta.relocateTransformed(sourceKey, Path.of("canonical/main.json"),
                    Path.of("normalized/main.json"), relocated, normalized))).states().get(sourceKey);
            AssetTransactionCoordinator.Reclassification reclassification = AssetTransactionCoordinator.Reclassification.of(
                sourceKey, Path.of("normalized/main.json"), normalizedState, targetKey, Path.of("typed/main.json"),
                AssetTransactionCoordinator.Missing.INSTANCE, transformed);
            AssetTransactionCoordinator.TransactionResult result = coordinator.transact(
                AssetTransactionCoordinator.TransactionRequest.reclassify(
                    UUID.fromString("c1000000-0000-4000-8000-000000000003"), project, reclassification,
                    List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("unknown", "keep"),
                        JsonParser.parseString("true")))));

            assertInstanceOf(AssetTransactionCoordinator.Deleted.class, result.states().get(sourceKey));
            assertEquals(normalizedState.revision() + 1L, result.states().get(targetKey).revision());
            assertEquals("typed", Files.readString(root.resolve("typed/main.json")));
            assertTrue(Files.notExists(root.resolve("normalized/main.json")));
            assertTrue(Files.readString(root.resolve("project.json")).contains("\"keep\":true"));
        }
    }

    private static boolean compete(AssetTransactionCoordinator coordinator,
                                   AssetTransactionCoordinator.ExpectedProject project,
                                   AssetTransactionCoordinator.AssetKey key, UUID mutationId,
                                   CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        start.await();
        try {
            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(mutationId, project,
                List.of(AssetTransactionCoordinator.AssetDelta.write(key, Path.of("Blueprints/Functions/shared.json"),
                    AssetTransactionCoordinator.Missing.INSTANCE, mutationId.toString().getBytes(StandardCharsets.UTF_8))), List.of()));
            return true;
        } catch (AssetTransactionCoordinator.StateConflictException expected) {
            return false;
        } catch (IOException failure) {
            throw failure;
        }
    }

    private static AssetTransactionCoordinator.TransactionRequest request(String mutationId,
                                                                          AssetTransactionCoordinator.ExpectedProject project,
                                                                          AssetTransactionCoordinator.AssetDelta delta) {
        return new AssetTransactionCoordinator.TransactionRequest(UUID.fromString(mutationId), project, List.of(delta), List.of());
    }

}
