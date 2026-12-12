package restudio.resync.network;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FileNetworkHubStoreTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void exchangesEnrollmentTokensOnceAndRevokesNodeCredentials() {
        try (FileNetworkHubStore store = store()) {
            long now = 500;
            String token = NetworkCredentials.generate();
            String credential = NetworkCredentials.generate();
            NetworkNode node = new NetworkNode("network", "lobby", "Lobby", "BACKEND", Set.of("presence"), NetworkNodeStatus.OFFLINE, now, 0);
            store.registerNode(node).join();
            store.seedEnrollment("network", "lobby", NetworkCredentials.hash(token), now + 60_000, now).join();

            assertTrue(store.enrollNode("network", "lobby", NetworkCredentials.hash(token), NetworkCredentials.hash(credential), now + 1).join());
            assertTrue(store.authenticateNode("network", "lobby", NetworkCredentials.hash(credential)).join());
            assertFalse(store.enrollNode("network", "lobby", NetworkCredentials.hash(token), NetworkCredentials.hash(NetworkCredentials.generate()), now + 2).join());

            store.revokeNode("network", "lobby", now + 3).join();
            assertFalse(store.authenticateNode("network", "lobby", NetworkCredentials.hash(credential)).join());
        }
    }

    @Test
    void drainsAcceptedWritesWhenClosingAFullQueue() throws Exception {
        Path database = temporaryDirectory.resolve("close-full.json");
        List<CompletableFuture<Void>> writes = new ArrayList<>();
        try (FileNetworkHubStore store = new FileNetworkHubStore(database, 32)) {
            store.open().join();
            var field = FileNetworkHubStore.class.getDeclaredField("executor");
            field.setAccessible(true);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ((Executor) field.get(store)).execute(() -> {
                entered.countDown();
                try { release.await(); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try {
                for (int index = 0; index < 34; index++) {
                    CompletableFuture<Void> write = store.appendAudit("network", "operator", "proxy.command", "proxy", "sha256:abc", index);
                    if (write.isCompletedExceptionally()) {
                        CompletionException failure = assertThrows(CompletionException.class, write::join);
                        assertEquals("Append Network Audit Queue Is Full", failure.getCause().getMessage());
                        break;
                    }
                    writes.add(write);
                }
                assertTrue(writes.size() >= 32 && writes.size() < 34);
                CompletableFuture<Void> closing = CompletableFuture.runAsync(store::close);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                String rejection;
                do {
                    CompletionException failure = assertThrows(CompletionException.class, () -> store.pendingEvents("network", "lobby", 1, 0).join());
                    rejection = failure.getCause().getMessage();
                } while (!"Network Store Is Closing".equals(rejection) && System.nanoTime() < deadline);
                assertEquals("Network Store Is Closing", rejection);
                release.countDown();
                CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
                closing.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertEquals(writes.size(), JsonParser.parseString(Files.readString(database)).getAsJsonObject()
            .getAsJsonArray("audits").size());
    }

    @Test
    void appendsRedactedOperatorAuditRecords() throws Exception {
        Path database = temporaryDirectory.resolve("audit.json");
        try (FileNetworkHubStore store = new FileNetworkHubStore(database)) {
            store.open().join();
            store.appendAudit("network", "operator", "proxy.command", "proxy", "sha256:abc", 500).join();
        }
        JsonObject audit = JsonParser.parseString(Files.readString(database)).getAsJsonObject()
            .getAsJsonArray("audits").get(0).getAsJsonObject();
        assertEquals("network", audit.get("networkId").getAsString());
        assertEquals("operator", audit.get("actorNodeId").getAsString());
        assertEquals("proxy.command", audit.get("action").getAsString());
        assertEquals("sha256:abc", audit.get("detail").getAsString());
    }

    @Test
    void storesCompareAndSetVariablesAndDurableEvents() {
        try (FileNetworkHubStore store = store()) {
            long now = 1_000;
            NetworkVariable first = new NetworkVariable("network", NetworkVariableScope.NETWORK, "", "maintenance", NetworkVariableType.BOOLEAN, bytes("false"), 0, 0, "proxy", now);
            NetworkVariable saved = store.compareAndSetVariable(first, 0).join();

            assertEquals(1, saved.revision());
            assertArrayEquals(bytes("false"), store.getVariable("network", NetworkVariableScope.NETWORK, "", "maintenance", now).join().orElseThrow().value());

            CompletionException conflict = assertThrows(CompletionException.class, () -> store.compareAndSetVariable(first, 0).join());
            assertInstanceOf(NetworkVariableConflictException.class, conflict.getCause());

            NetworkEvent event = new NetworkEvent("event-one", "network", NetworkChannels.EVENTS, "maintenance.changed", bytes("{}"), "proxy", now, now + 60_000);
            store.publishEvent(event).join();
            NetworkEvent pending = store.pendingEvents("network", "lobby", 10, now).join().getFirst();
            assertEquals(event.eventId(), pending.eventId());
            assertArrayEquals(event.payload(), pending.payload());
            store.acknowledgeEvent(event.eventId(), "lobby", now + 1).join();
            assertTrue(store.pendingEvents("network", "lobby", 10, now + 2).join().isEmpty());
            assertEquals(event.eventId(), store.pendingEvents("network", "survival", 10, now + 2).join().getFirst().eventId());
        }
    }

    @Test
    void storesRevisionedResourcesAndDurableTombstones() {
        try (FileNetworkHubStore store = store()) {
            byte[] firstPayload = bytes("{\"id\":\"welcome\"}");
            NetworkResource first = store.compareAndSetResource("network", "lobby", NetworkResourceMutation.save("function", "welcome", 0, firstPayload), 1_000).join();

            assertEquals(1, first.revision());
            assertArrayEquals(firstPayload, store.getResource("network", "function", "welcome").join().orElseThrow().payload());
            assertEquals(first.metadata(), store.listResources("network", NetworkResourceQuery.firstPage()).join().resources().getFirst());

            CompletionException conflict = assertThrows(CompletionException.class, () -> store.compareAndSetResource("network", "survival", NetworkResourceMutation.save("function", "welcome", 0, bytes("{}")), 1_001).join());
            assertInstanceOf(NetworkResourceConflictException.class, conflict.getCause());

            NetworkResource deleted = store.compareAndSetResource("network", "lobby", NetworkResourceMutation.delete("function", "welcome", first.revision()), 1_002).join();
            assertEquals(2, deleted.revision());
            assertTrue(deleted.deleted());
            assertArrayEquals(new byte[0], deleted.payload());
            assertTrue(store.getResource("network", "function", "welcome").join().orElseThrow().deleted());
        }
    }

    @Test
    void fencesStateAndCommitsOwnershipOnlyAfterApplyAcknowledgement() {
        try (FileNetworkHubStore store = store()) {
            UUID playerId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            PlayerTransfer transfer = store.beginTransfer("transfer-one", "network", playerId, "lobby", "survival", now + 30_000, now).join();
            assertEquals(playerId, store.listLeases("network").join().getFirst().playerId());
            byte[] payload = bytes("compressed-state");
            PlayerStateSnapshot snapshot = new PlayerStateSnapshot("snapshot-one", "network", playerId, transfer.fenceEpoch(), "survival-shared", payload, NetworkPayloads.sha256(payload), 1, 1, "lobby", now + 1, false);

            store.commitSnapshot(transfer.transferId(), snapshot).join();
            store.markTargetReady(transfer.transferId(), now + 2).join();
            store.markConnected(transfer.transferId(), now + 3).join();
            assertEquals(NetworkTransferStatus.CONNECTED, store.markTargetReady(transfer.transferId(), now + 3).join().status());
            assertEquals(snapshot, store.commitSnapshot(transfer.transferId(), snapshot).join());
            store.acknowledgeApplied(transfer.transferId(), snapshot.snapshotId(), now + 4).join();
            PlayerTransfer committed = store.commitTransfer(transfer.transferId(), now + 5).join();
            assertEquals(NetworkTransferStatus.COMMITTED, store.acknowledgeApplied(transfer.transferId(), snapshot.snapshotId(), now + 6).join().status());

            assertEquals(NetworkTransferStatus.COMMITTED, committed.status());
            PlayerLease lease = store.getLease("network", playerId).join().orElseThrow();
            assertEquals("survival", lease.ownerNodeId());
            assertEquals("", lease.pendingNodeId());
            assertEquals(transfer.fenceEpoch(), lease.fenceEpoch());
            PlayerStateSnapshot storedSnapshot = store.listSnapshots("network", playerId, 10).join().getFirst();
            assertEquals(snapshot.snapshotId(), storedSnapshot.snapshotId());
            assertArrayEquals(snapshot.payload(), storedSnapshot.payload());

            PlayerTransfer returning = store.beginTransfer("transfer-two", "network", playerId, "survival", "lobby", now + 60_000, now + 10).join();
            assertTrue(returning.fenceEpoch() > transfer.fenceEpoch());
            PlayerStateSnapshot stale = new PlayerStateSnapshot("snapshot-stale", "network", playerId, transfer.fenceEpoch(), "survival-shared", payload, NetworkPayloads.sha256(payload), 1, 1, "survival", now + 11, false);
            assertThrows(CompletionException.class, () -> store.commitSnapshot(returning.transferId(), stale).join());
        }
    }

    @Test
    void rejectsSnapshotsWithForgedPayloadHashes() {
        try (FileNetworkHubStore store = store()) {
            long now = System.currentTimeMillis();
            UUID playerId = UUID.randomUUID();
            PlayerTransfer transfer = store.beginTransfer("transfer-forged", "network", playerId, "lobby", "survival", now + 30_000, now).join();
            PlayerStateSnapshot forged = new PlayerStateSnapshot("snapshot-forged", "network", playerId, transfer.fenceEpoch(), "survival-shared", bytes("state"), NetworkPayloads.sha256(bytes("different")), 1, 1, "lobby", now + 1, false);

            assertThrows(CompletionException.class, () -> store.commitSnapshot(transfer.transferId(), forged).join());
            assertEquals(NetworkTransferStatus.SOURCE_LEASED, store.getTransfer(transfer.transferId()).join().orElseThrow().status());
        }
    }

    @Test
    void savesOwnedDisconnectSnapshotsAndStartsFencedRestores() {
        try (FileNetworkHubStore store = store()) {
            long now = System.currentTimeMillis();
            UUID playerId = UUID.randomUUID();
            PlayerLease lease = store.claimOwnership("network", playerId, "survival-one", now).join();
            byte[] payload = bytes("logout-state");
            PlayerStateSnapshot snapshot = new PlayerStateSnapshot("logout-snapshot", "network", playerId, lease.fenceEpoch(), "survival/custom", payload, NetworkPayloads.sha256(payload), 1, 1, "survival-one", now + 1, false);

            assertEquals(snapshot, store.saveOwnerSnapshot(snapshot).join());
            assertEquals(snapshot, store.latestSnapshot("network", playerId, snapshot.family()).join().orElseThrow());
            PlayerTransfer restore = store.beginRestore("restore-one", "network", playerId, "survival-two", snapshot.snapshotId(), now + 30_000, now + 2).join();

            assertEquals(NetworkTransferStatus.SNAPSHOT_COMMITTED, restore.status());
            assertTrue(restore.fenceEpoch() > lease.fenceEpoch());
            assertEquals("survival-two", store.getLease("network", playerId).join().orElseThrow().pendingNodeId());
            assertEquals(restore.snapshotId(), store.getSnapshot(restore.snapshotId()).join().orElseThrow().snapshotId());
        }
    }

    @Test
    void restoresHistoricalSnapshotsAndRetainsPinnedHistory() {
        try (FileNetworkHubStore store = store()) {
            long now = System.currentTimeMillis();
            UUID playerId = UUID.randomUUID();
            PlayerLease lease = store.claimOwnership("network", playerId, "survival-one", now).join();
            byte[] oldPayload = bytes("old-state");
            PlayerStateSnapshot oldSnapshot = new PlayerStateSnapshot("old-snapshot", "network", playerId, lease.fenceEpoch(), "survival/custom", oldPayload, NetworkPayloads.sha256(oldPayload), 1, 1, "survival-one", now + 1, true);
            store.saveOwnerSnapshot(oldSnapshot).join();
            store.pinSnapshot(oldSnapshot.snapshotId(), true).join();

            byte[] currentPayload = bytes("current-state");
            PlayerStateSnapshot currentSnapshot = new PlayerStateSnapshot("current-snapshot", "network", playerId, lease.fenceEpoch(), "survival/custom", currentPayload, NetworkPayloads.sha256(currentPayload), 1, 1, "survival-one", now + 2, false);
            store.saveOwnerSnapshot(currentSnapshot).join();
            PlayerTransfer restore = store.beginRestore("historical-restore", "network", playerId, "survival-one", oldSnapshot.snapshotId(), now + 30_000, now + 3).join();

            assertEquals(NetworkTransferStatus.SNAPSHOT_COMMITTED, restore.status());
            assertArrayEquals(oldPayload, store.getSnapshot(restore.snapshotId()).join().orElseThrow().payload());
            assertEquals(1, store.purgeSnapshots("network", now + 10, 1, now + 4).join());
            assertTrue(store.getSnapshot(oldSnapshot.snapshotId()).join().isPresent());
        }
    }

    @Test
    void expiresTransfersAndCreatesConsistentBackups() throws Exception {
        Path backup = temporaryDirectory.resolve("backup.json");
        try (FileNetworkHubStore store = store()) {
            long now = System.currentTimeMillis();
            UUID playerId = UUID.randomUUID();
            store.beginTransfer("transfer-one", "network", playerId, "lobby", "survival", now + 30_000, now).join();

            assertEquals(1, store.expireTransfers("network", now + 30_001).join());
            assertEquals(NetworkTransferStatus.TIMED_OUT, store.getTransfer("transfer-one").join().orElseThrow().status());
            assertEquals("", store.getLease("network", playerId).join().orElseThrow().pendingNodeId());
            assertEquals(backup, store.backup(backup).join());
        }

        assertTrue(Files.size(backup) > 0);
    }

    private FileNetworkHubStore store() {
        FileNetworkHubStore store = new FileNetworkHubStore(temporaryDirectory.resolve(UUID.randomUUID() + ".json"));
        store.open().join();
        return store;
    }

    private byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
