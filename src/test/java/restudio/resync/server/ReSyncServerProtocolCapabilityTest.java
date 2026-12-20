package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.migration.PersistenceParticipant;
import restudio.resync.migration.ReSyncPersistenceCoordinator;
import restudio.resync.server.ReSyncPersistenceTopology.Registration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReSyncServerProtocolCapabilityTest {
    @TempDir
    Path temporary;

    @Test
    void handshakePublishesCanonicalServerIdentityBeforeAuthorityCapabilities() {
        ServerId serverId = ServerId.of(UUID.fromString("11111111-1111-4111-8111-111111111111"));

        Map<String, Object> capabilities = ReSyncServer.identityFirstCapabilities(serverId, Map.of("authorityEpoch", 7L));

        assertEquals(List.of("serverId", "authorityEpoch"), List.copyOf(capabilities.keySet()));
        assertEquals(serverId.canonicalText(), capabilities.get("serverId"));
    }

    @Test
    void handshakeFailsClosedWithoutCanonicalServerIdentity() {
        assertThrows(IllegalArgumentException.class,
            () -> ReSyncServer.identityFirstCapabilities(null, Map.of("authorityEpoch", 7L)));
    }

    @Test
    void publishesEnvelopeAuthorityOnlyWhenDispatchIsAvailable() {
        Map<String, Object> supported = ReSyncServer.protocolEnvelopeCapability(true);

        assertEquals(true, supported.get("supported"));
        assertEquals("PROTOCOL_ENVELOPE", supported.get("messageType"));
        assertEquals("MESSAGE_PROTOCOL_ENVELOPE", supported.get("id"));
        assertEquals("generic-envelope", supported.get("authority"));
    }

    @Test
    void failsClosedWhenDispatchIsUnavailable() {
        assertTrue(ReSyncServer.protocolEnvelopeCapability(false).isEmpty());
    }

    @Test
    void advertisesMutationAuthorityOnlyWhenDurableAuthorityIsInitialized() {
        Map<String, Object> unavailable = ReSyncServer.protocolEnvelopeCapability(true, false);
        Map<?, ?> unavailableAuthority = (Map<?, ?>) unavailable.get("mutationAuthority");
        assertEquals(false, unavailableAuthority.get("supported"));
        assertEquals(false, unavailableAuthority.get("durable"));
        assertEquals("blocked", unavailableAuthority.get("legacyResourceMutations"));

        Map<String, Object> available = ReSyncServer.protocolEnvelopeCapability(true, true);
        Map<?, ?> mutationAuthority = (Map<?, ?>) available.get("mutationAuthority");
        assertEquals(true, mutationAuthority.get("supported"));
        assertEquals(true, mutationAuthority.get("durable"));
        assertEquals("blocked", mutationAuthority.get("legacyResourceMutations"));
    }

    @Test
    void doesNotAdvertiseSnapshotOrRestoreBeforeParticipantSealing() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        ReSyncPersistenceCoordinator persistence = new ReSyncPersistenceCoordinator(dataRoot, false);

        Map<String, Object> capability = ReSyncServer.persistenceCapability(persistence);

        assertEquals(false, capability.get("available"));
        assertEquals(false, capability.get("snapshot"));
        assertEquals(false, capability.get("restore"));
    }

    @Test
    void doesNotAdvertiseRestoreWhenARequiredParticipantIsUnavailable() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-unavailable"));
        ReSyncPersistenceCoordinator persistence = new ReSyncPersistenceCoordinator(dataRoot, false);
        Registration registration = ReSyncPersistenceTopology.register(
            persistence,
            dataRoot,
            List.of(ReSyncPersistenceTopology.unavailable(
                "runtime.state", dataRoot.resolve("missing"), "Runtime State Is Unavailable")));

        Map<String, Object> capability = ReSyncServer.persistenceCapability(persistence, registration);

        assertEquals(false, registration.sealed());
        assertEquals(false, capability.get("available"));
        assertEquals(false, capability.get("snapshot"));
        assertEquals(false, capability.get("restore"));
    }

    @Test
    void doesNotAdvertiseRestoreForASealedCoordinatorWithoutAnActiveRebindableRoot() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-sealed"));
        ReSyncPersistenceCoordinator persistence = new ReSyncPersistenceCoordinator(dataRoot, false);
        persistence.register(new PersistenceParticipant() {
            @Override
            public String owner() {
                return "snapshot-only";
            }

            @Override
            public Path root() {
                return dataRoot;
            }
        });
        persistence.seal();

        Map<String, Object> capability = ReSyncServer.persistenceCapability(persistence);

        assertEquals(true, capability.get("available"));
        assertEquals(false, capability.get("snapshot"));
        assertEquals(false, capability.get("restoreReady"));
        assertEquals(false, capability.get("restore"));
    }

}
