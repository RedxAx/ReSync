package restudio.resync.velocity;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import restudio.resync.network.NetworkCredentials;
import restudio.resync.network.NetworkAuthentication;
import restudio.resync.network.NetworkAuthenticationCodec;
import restudio.resync.network.NetworkChannels;
import restudio.resync.network.NetworkPlayerLifecycle;
import restudio.resync.network.NetworkPlayerLifecycleType;
import restudio.resync.network.NetworkRequestContext;
import restudio.resync.network.NetworkFrame;
import restudio.resync.network.NetworkFrameCodec;
import restudio.resync.network.NetworkFrameType;

import java.net.ServerSocket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class NetworkEnrollmentRecoveryTest {
    @TempDir
    Path directory;

    @Test
    void persistedCredentialRecoversLostAdmissionAcrossHubRestartWithoutReplayingToken() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        VelocityNetworkConfig.EnrollmentNode node = new VelocityNetworkConfig.EnrollmentNode("backend", "Backend", "BACKEND",
            NetworkCredentials.hash("token"), System.currentTimeMillis() + 60_000, Set.of("node.heartbeat"));
        VelocityNetworkConfig config = new VelocityNetworkConfig(true, "network", "proxy", "Proxy", "127.0.0.1", port,
            directory.resolve("hub.db"), 1_048_576, 500_000, 15_000, 86_400_000, 3,
            VelocityNetworkConfig.Tls.disabled(), Map.of("backend", node), Map.of(), "", List.of(), directory);
        Files.writeString(directory.resolve("network.properties"), "network.enabled=true\nnetwork.id=network\nnetwork.node-id=proxy\nhub.bind-host=127.0.0.1\nhub.port=" + port
            + "\nnodes=backend\nnode.backend.enrollment-token-hash=" + Base64.getUrlEncoder().withoutPadding().encodeToString(NetworkCredentials.hash("token")) + "\n");
        String durable = NetworkCredentials.generate();
        ReSyncVelocityHub hub = new ReSyncVelocityHub(config, LoggerFactory.getLogger(getClass()), null);
        try {
            hub.startHub();
            try (Client enrollment = new Client(port, Map.of("X-ReSync-Enrollment", "token", "X-ReSync-Enrollment-Credential", durable), true)) {
                assertTrue(enrollment.connectBlocking(5, TimeUnit.SECONDS));
                NetworkFrame accepted = enrollment.frames.poll(5, TimeUnit.SECONDS);
                assertNotNull(accepted, () -> "Enrollment Closed: " + enrollment.closed.peek());
                assertEquals(NetworkFrameType.ENROLL_ACK, accepted.type());
            }
            hub.stopHub();
            hub = new ReSyncVelocityHub(config, LoggerFactory.getLogger(getClass()), null);
            hub.startHub();
            try (Client recovered = new Client(port, Map.of("X-ReSync-Credential", durable))) {
                assertTrue(recovered.connectBlocking(5, TimeUnit.SECONDS));
                NetworkFrame accepted = recovered.frames.poll(5, TimeUnit.SECONDS);
                assertNotNull(accepted);
                assertEquals(NetworkFrameType.RESPONSE, accepted.type());
                assertFalse(accepted.context().authorizationScopes().contains("editors.open"));
            }
            try (Client replay = new Client(port, Map.of("X-ReSync-Enrollment", "token", "X-ReSync-Enrollment-Credential", NetworkCredentials.generate()))) {
                replay.connectBlocking(5, TimeUnit.SECONDS);
                assertEquals("Enrollment Token Rejected", replay.closed.poll(5, TimeUnit.SECONDS));
            }
            Files.writeString(directory.resolve("network.properties"), Files.readString(directory.resolve("network.properties")) + "node.backend.capabilities=presence,editors\n");
            try (Client recovered = new Client(port, Map.of("X-ReSync-Credential", durable))) {
                recovered.connectBlocking(5, TimeUnit.SECONDS);
                NetworkFrame accepted = recovered.frames.poll(5, TimeUnit.SECONDS);
                assertNotNull(accepted);
                assertTrue(accepted.context().authorizationScopes().contains("editors.open"));
            }
        } finally {
            hub.stopHub();
        }
    }

    @Test
    void operatorsShareOneIdentityUntilRevokedWhileBackendsRemainExclusive() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(NetworkCredentials.hash("token"));
        String settings = "network.enabled=true\nnetwork.id=network\nnetwork.node-id=proxy\nhub.port=" + port
            + "\nnode.backend.enrollment-token-hash=" + token + "\nnode.operator.role=OPERATOR\nnode.operator.capabilities=events\nnode.operator.enrollment-token-hash=" + token;
        Path file = directory.resolve("network.properties");
        Files.writeString(file, settings + "\nnodes=backend,operator\n");
        ReSyncVelocityHub hub = new ReSyncVelocityHub(VelocityNetworkConfigLoader.load(directory), LoggerFactory.getLogger(getClass()), null);
        String operator = NetworkCredentials.generate();
        String backend = NetworkCredentials.generate();
        try {
            hub.startHub();
            try (Client desktop = new Client(port, "operator", operator, false);
                 Client mod = new Client(port, "operator", operator, false);
                 Client original = new Client(port, "backend", backend, true);
                 Client replacement = new Client(port, "backend", backend, false)) {
                String pending;
                try (Client initial = new Client(port, "operator", operator, true)) {
                    initial.accept(NetworkFrameType.ENROLL_ACK);
                    desktop.accept(NetworkFrameType.RESPONSE);
                    initial.heartbeat("initial");
                    hub.publishPlayerLifecycle(new NetworkPlayerLifecycle(NetworkPlayerLifecycleType.JOINED, UUID.randomUUID(), "Player", "", "lobby", "", System.currentTimeMillis()));
                    pending = initial.receive(NetworkFrameType.EVENT_DELIVERY).context().requestId();
                    desktop.heartbeat("desktop");
                }
                assertEquals(pending, desktop.receive(NetworkFrameType.EVENT_DELIVERY).context().requestId());
                mod.accept(NetworkFrameType.RESPONSE);
                mod.heartbeat("mod");
                original.accept(NetworkFrameType.ENROLL_ACK);
                Files.writeString(file, settings + "\nnodes=backend\n");
                replacement.accept(NetworkFrameType.RESPONSE);
                assertEquals("Network Node Reconnected", original.closed.poll(5, TimeUnit.SECONDS));
                assertEquals("Network Node Removed", desktop.closed.poll(5, TimeUnit.SECONDS));
                assertEquals("Network Node Removed", mod.closed.poll(5, TimeUnit.SECONDS));
            }
        } finally {
            hub.stopHub();
        }
    }

    @Test
    void rejectedLegacyStoreShutsDownCleanly() throws Exception {
        Files.writeString(directory.resolve("network.properties"), "network.enabled=true\nnetwork.id=network\nnetwork.node-id=proxy\nhub.database=network/network.json\n");
        Path legacy = Files.writeString(Files.createDirectory(directory.resolve("network")).resolve("network.db"), "SQLite format 3\0");
        ReSyncVelocityHub hub = new ReSyncVelocityHub(VelocityNetworkConfigLoader.load(directory), LoggerFactory.getLogger(getClass()), null);
        try {
            CompletionException failure = assertThrows(CompletionException.class, hub::startHub);
            assertTrue(failure.getCause().getCause().getMessage().contains("Legacy Network Database"));
        } finally {
            hub.stopHub();
        }
        assertEquals("SQLite format 3\0", Files.readString(legacy));
        assertFalse(Files.exists(directory.resolve("network/network.json")));
    }

    @Test
    void occupiedHubPortFailsStartup() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            VelocityNetworkConfig config = new VelocityNetworkConfig(true, "network", "proxy", "Proxy", "127.0.0.1", socket.getLocalPort(),
                directory.resolve("hub.db"), 1_048_576, 500_000, 15_000, 86_400_000, 3,
                VelocityNetworkConfig.Tls.disabled(), Map.of(), Map.of(), "", List.of(), directory);
            ReSyncVelocityHub hub = new ReSyncVelocityHub(config, LoggerFactory.getLogger(getClass()), null);
            try { assertThrows(Exception.class, hub::startHub); }
            finally { hub.stopHub(); }
        }
    }

    private static final class Client extends WebSocketClient implements AutoCloseable {
        private final ArrayBlockingQueue<NetworkFrame> frames = new ArrayBlockingQueue<>(16);
        private final CountDownLatch stopped = new CountDownLatch(1);
        private final ArrayBlockingQueue<String> closed = new ArrayBlockingQueue<>(1);
        private final NetworkFrameCodec codec = new NetworkFrameCodec(1_048_576, 500_000);
        private final NetworkAuthentication authentication;

        private Client(int port, Map<String, String> auth) {
            this(port, auth, false);
        }

        private Client(int port, Map<String, String> auth, boolean binary) {
            this(port, auth, binary, "backend");
        }

        private Client(int port, String node, String credential, boolean enroll) {
            this(port, enroll ? Map.of("X-ReSync-Enrollment", "token", "X-ReSync-Enrollment-Credential", credential)
                : Map.of("X-ReSync-Credential", credential), true, node);
        }

        private Client(int port, Map<String, String> auth, boolean binary, String node) {
            super(URI.create("ws://127.0.0.1:" + port), binary ? Map.of() : auth);
            authentication = binary ? new NetworkAuthentication("network", node, auth.getOrDefault("X-ReSync-Credential", ""),
                auth.getOrDefault("X-ReSync-Enrollment", ""), auth.getOrDefault("X-ReSync-Enrollment-Credential", "")) : null;
            if (!binary) {
                addHeader("X-ReSync-Network", "network");
                addHeader("X-ReSync-Node", node);
            }
        }

        private void accept(NetworkFrameType type) throws InterruptedException {
            assertTrue(connectBlocking(5, TimeUnit.SECONDS));
            receive(type);
        }

        private NetworkFrame receive(NetworkFrameType type) throws InterruptedException {
            NetworkFrame response = frames.poll(5, TimeUnit.SECONDS);
            assertNotNull(response, closed::peek);
            assertEquals(type, response.type());
            return response;
        }

        private void heartbeat(String id) throws InterruptedException {
            NetworkRequestContext context = new NetworkRequestContext(1, "network", authentication.nodeId(), id, System.currentTimeMillis() + 10_000, Set.of());
            send(codec.encode(new NetworkFrame(context, NetworkChannels.CONTROL, NetworkFrameType.HEARTBEAT, new byte[0])));
            assertEquals(id, receive(NetworkFrameType.RESPONSE).context().requestId());
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
            if (authentication != null) {
                NetworkRequestContext context = new NetworkRequestContext(1, "network", authentication.nodeId(), "authentication", System.currentTimeMillis() + 10_000, Set.of());
                send(codec.encode(new NetworkFrame(context, NetworkChannels.CONTROL, NetworkFrameType.ENROLL, NetworkAuthenticationCodec.encode(authentication))));
            }
        }
        @Override
        public void onMessage(String message) {}
        @Override
        public void onMessage(ByteBuffer bytes) {
            byte[] value = new byte[bytes.remaining()];
            bytes.get(value);
            frames.offer(codec.decode(value));
        }
        @Override
        public void onClose(int code, String reason, boolean remote) { closed.offer(reason); stopped.countDown(); }
        @Override
        public void onError(Exception failure) {}
        @Override
        public void close() { super.close(); try { stopped.await(5, TimeUnit.SECONDS); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); } }
    }
}
