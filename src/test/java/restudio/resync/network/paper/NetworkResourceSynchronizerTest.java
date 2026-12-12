package restudio.resync.network.paper;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import restudio.resync.migration.MigrationFence;
import restudio.resync.modules.flow.FlowResourceAdapter;
import restudio.resync.modules.flow.FlowResourcePacketRouter;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.migration.LegacyRuntimeActivationGate;
import restudio.resync.network.FileNetworkHubStore;
import restudio.resync.network.NetworkPayloads;
import restudio.resync.network.NetworkResource;
import restudio.resync.network.NetworkResourceMutation;
import restudio.resync.network.NetworkResourcePage;
import restudio.resync.network.NetworkResourceQuery;
import restudio.resync.storage.AssetPersistenceGate;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.network.paper.ReSyncNetworkAgentConfig.ResourceConflictPolicy;
import restudio.resync.network.paper.ReSyncNetworkAgentConfig.ResourcePolicy;
import restudio.resync.network.paper.ReSyncNetworkAgentConfig.SelectionMode;
import restudio.resync.resources.ReSyncManagedResource;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.storage.AssetTransactionCoordinator;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkResourceSynchronizerTest {
    @TempDir
    Path temporary;

    @Test
    void reconnectDoesNotRepublishAnOfflineEditAfterTheHubDeletionWins() throws Exception {
        String type = ReSyncResourceCatalog.GUI;
        var adapter = new FlowResourceAdapter<String>() {
            private String value = "offline";
            public ReSyncManagedResource descriptor() { return ReSyncResourceCatalog.byType(type); }
            public String get(String id) { return value; }
            public List<String> listIds() { return value == null ? List.of() : List.of("menu"); }
            public String id(String value) { return "menu"; }
            public String deserialize(String json) { return json; }
            public void save(String value) { this.value = value; }
            public void delete(String id) { value = null; }
        };
        FlowResourceRegistry registry = new FlowResourceRegistry();
        registry.register(adapter);
        Properties settings = new Properties();
        settings.setProperty("network.id", "network");
        settings.setProperty("network.node-id", "paper");
        var config = ReSyncNetworkAgentConfig.load(temporary, temporary, settings);
        try (var hub = new FileNetworkHubStore(temporary.resolve("hub.json"))) {
            hub.open().join();
            var winner = hub.compareAndSetResource("network", "peer", NetworkResourceMutation.delete(type, "menu", 0), 1).join();
            var agent = new ReSyncNetworkAgent(null, config, new MigrationFence()) {
                boolean online;
                public boolean connected() { return online; }
                public CompletableFuture<NetworkResourcePage> listResources(NetworkResourceQuery query) { return hub.listResources(networkId(), query); }
                public CompletableFuture<Optional<NetworkResource>> getResource(String type, String id) { return hub.getResource(networkId(), type, id); }
                public CompletableFuture<NetworkResource> setResource(NetworkResourceMutation change) {
                    return hub.compareAndSetResource(networkId(), nodeId(), change, 2);
                }
            };
            var server = MockBukkit.mock();
            var plugin = MockBukkit.loadSimple(ReSyncNetworkAgentTest.TestReSync.class);
            ResourcePolicy policy = new ResourcePolicy(true, SelectionMode.ALL, Set.of(), ResourceConflictPolicy.NETWORK_WINS);
            var sync = new NetworkResourceSynchronizer(plugin, agent, registry, policy, temporary, null);
            try {
                sync.start();
                sync.saved(type, "menu", adapter.serializeNetwork(adapter.get("menu")));
                agent.online = true;
                sync.onConnected();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (agent.persistenceDrain().activeLeaseCount() > 0 && System.nanoTime() < deadline) {
                    server.getScheduler().performOneTick();
                    Thread.sleep(5);
                }
                assertEquals(0, agent.persistenceDrain().activeLeaseCount());
                assertNull(adapter.get("menu"));
                assertEquals(winner, hub.getResource("network", type, "menu").join().orElseThrow());
            } finally {
                sync.shutdown();
                agent.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void incompleteLocalSnapshotCannotBeReconciledAsDeletions() {
        FlowResourceRegistry registry = new FlowResourceRegistry();
        registry.register(new FlowResourceAdapter<String>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.GUI);
            }

            @Override
            public String get(String id) {
                if ("second".equals(id)) throw new IllegalStateException("Read Failed");
                return id;
            }

            @Override
            public List<String> listIds() {
                return List.of("first", "second");
            }

            @Override
            public String deserialize(String json) {
                return json;
            }

            @Override
            public String id(String value) {
                return value;
            }

            @Override
            public void save(String value) {
            }

            @Override
            public void delete(String id) {
            }
        });
        ResourcePolicy policy = new ResourcePolicy(true, SelectionMode.ALL, Set.of(), ResourceConflictPolicy.NETWORK_WINS);
        NetworkResourceSynchronizer synchronizer = new NetworkResourceSynchronizer(null, null, registry, policy, temporary, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, synchronizer::scanLocalResources);
        assertTrue(failure.getMessage().contains(ReSyncResourceCatalog.GUI));
    }

    @Test
    void projectMetadataStaysLocalDuringSharedResourceSync() throws Exception {
        ServerId server = new ServerId(UUID.randomUUID());
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(temporary.resolve("assets"), new Gson())) {
            FlowStorage storage = new FlowStorage(temporary.toFile(), LegacyRuntimeActivationGate.runtime(temporary),
                new AssetPersistenceGate(temporary), server, coordinator);
            storage.saveProjectMetadata("{\"serverId\":\"project\",\"resources\":[]}", UUID.randomUUID(), 0L);
            FlowResourceRegistry registry = new FlowResourceRegistry();
            new FlowResourcePacketRouter(storage, null, null, null, null, null, null, registry, ignored -> {
            });
            registry.adapters().stream().map(adapter -> adapter.descriptor().typeId()).toList().stream()
                .filter(type -> !ReSyncResourceCatalog.PROJECT_METADATA.equals(type)).forEach(registry::unregister);
            ResourcePolicy policy = new ResourcePolicy(true, SelectionMode.ALL, Set.of(), ResourceConflictPolicy.NETWORK_WINS);
            NetworkResourceSynchronizer synchronizer = new NetworkResourceSynchronizer(null, null, registry, policy, temporary, null);
            String retained = storage.getProjectMetadata("project");
            assertTrue(synchronizer.scanLocalResources().isEmpty());
            String foreign = UUID.randomUUID().toString();
            byte[] payload = ("{\"serverId\":\"" + foreign + "\",\"resources\":[]}").getBytes(StandardCharsets.UTF_8);
            synchronizer.onResourceChanged(new NetworkResource("network", ReSyncResourceCatalog.PROJECT_METADATA,
                foreign, 1L, NetworkPayloads.sha256(payload), payload, false, "other-node", 1L));
            synchronizer.saved(ReSyncResourceCatalog.PROJECT_METADATA, server.canonicalText(), retained);
            synchronizer.deleted(ReSyncResourceCatalog.PROJECT_METADATA, server.canonicalText());
            assertEquals(retained, storage.getProjectMetadata("project"));
        }
    }

    @Test
    void scanIdentityTracksLiveDeletionAndRecreation() throws Exception {
        Path root = temporary.resolve("assets");
        AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey("flow", "one");
        Path path = Path.of("Blueprints/Flows/one.json");
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, new Gson())) {
            AssetTransactionCoordinator.ExpectedProject project = coordinator.read(AssetTransactionCoordinator.Snapshot::project);
            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(UUID.randomUUID(), project,
                List.of(AssetTransactionCoordinator.AssetDelta.write(key, path,
                    AssetTransactionCoordinator.Missing.INSTANCE, "first".getBytes(StandardCharsets.UTF_8))), List.of()));
            AssetTransactionCoordinator.Snapshot live = coordinator.read(snapshot -> snapshot);
            AssetTransactionCoordinator.CommittedAsset first = NetworkResourceSynchronizer.snapshotIdentity(live, key);
            assertEquals(coordinator.committedAsset(key).orElseThrow(), first);

            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(UUID.randomUUID(), live.project(),
                List.of(AssetTransactionCoordinator.AssetDelta.delete(key, path, live.states().get(key))), List.of()));
            AssetTransactionCoordinator.Snapshot deleted = coordinator.read(snapshot -> snapshot);
            AssetTransactionCoordinator.CommittedAsset tombstone = NetworkResourceSynchronizer.snapshotIdentity(deleted, key);
            assertEquals(coordinator.committedAsset(key).orElseThrow(), tombstone);
            assertNotEquals(first, tombstone);

            coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(UUID.randomUUID(), deleted.project(),
                List.of(AssetTransactionCoordinator.AssetDelta.write(key, path, deleted.states().get(key),
                    "second".getBytes(StandardCharsets.UTF_8))), List.of()));
            AssetTransactionCoordinator.Snapshot recreated = coordinator.read(snapshot -> snapshot);
            assertEquals(coordinator.committedAsset(key).orElseThrow(), NetworkResourceSynchronizer.snapshotIdentity(recreated, key));
            assertNotEquals(tombstone, NetworkResourceSynchronizer.snapshotIdentity(recreated, key));
        }
    }
}
