package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.core.ConnectionInfo;
import restudio.resync.core.ConnectionState;
import restudio.resync.core.Session;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.ProtocolEnvelope;
import restudio.resync.flow.protocol.ResourceOperation;
import restudio.resync.flow.protocol.ResourceSubscribeRequest;
import restudio.resync.migration.ProductionPersistenceOwners;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.protocol.FrameSender;
import restudio.resync.security.ClientIdentity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileProtocolResourceMutationPersistenceParticipantTest {
    private static final ServerId SERVER = new ServerId(UUID.fromString("11111111-1111-4111-8111-111111111111"));
    private static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(new OwnerId("restudio.resync"), new ResourceTypeId("gui"));

    @TempDir
    Path temporary;

    @Test
    void fencesWritesFlushesAndRejectsAnotherRoot() throws Exception {
        Path source = Files.createDirectories(Files.createDirectories(temporary.resolve("source")).resolve("runtime"));
        Path target = Files.createDirectories(Files.createDirectories(temporary.resolve("target")).resolve("runtime"));
        FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            new FlowResourceRegistry(), SERVER, source.resolve("resource-mutations.json"), CoreGraphResourceAuthority.unavailable(),
            AuthorityEpoch.fixed(1L));
        FileProtocolResourceMutationPersistenceParticipant participant = new FileProtocolResourceMutationPersistenceParticipant(source.getParent(), authority);

        participant.healthCheck();
        participant.flush();
        participant.quiesce();

        ProtocolEnvelope<Map<String, Object>> request = envelope(new ResourceSubscribeRequest(resource(), 0, true));
        ConnectionInfo connection = authenticatedConnection();
        ProtocolEnvelopeDispatchResult result = authority.mutate(connection, session(connection), request, operation(request));
        assertFalse(result.handled());
        assertEquals("RESOURCE_MUTATION_QUIESCED", result.code());
        assertTrue(participant.root().toFile().isFile());

        assertThrows(IOException.class, () -> participant.rebind(target.getParent()));
        assertEquals(source.resolve("resource-mutations.json"), participant.root());
        participant.healthCheck();
        participant.resume();
        assertEquals(FileProtocolResourceMutationPersistenceParticipant.OWNER, participant.owner());
        assertEquals(source.getParent(), participant.rebindScope());
        authority.close();
    }

    @Test
    void failedRebindLeavesTheQuiescedSourceActive() throws Exception {
        Path source = Files.createDirectories(Files.createDirectories(temporary.resolve("source")).resolve("runtime"));
        Path target = Files.createDirectories(Files.createDirectories(temporary.resolve("target")).resolve("runtime"));
        Path invalidDatabase = Files.createDirectory(target.resolve("resource-mutations.json"));
        FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            new FlowResourceRegistry(), SERVER, source.resolve("resource-mutations.json"), CoreGraphResourceAuthority.unavailable(),
            AuthorityEpoch.fixed(1L));
        FileProtocolResourceMutationPersistenceParticipant participant = new FileProtocolResourceMutationPersistenceParticipant(source.getParent(), authority);

        participant.quiesce();
        assertThrows(IOException.class, () -> participant.rebind(target.getParent()));
        assertEquals(source.resolve("resource-mutations.json"), authority.databasePath());
        assertEquals(source.resolve("resource-mutations.json"), participant.root());
        assertTrue(Files.isDirectory(invalidDatabase));
        participant.resume();
        authority.close();
    }

    @Test
    void closesMutationAdmissionBeforeTheDatabaseIsQuiesced() throws Exception {
        Path runtime = Files.createDirectories(temporary.resolve("source").resolve("runtime"));
        FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            new FlowResourceRegistry(), SERVER, runtime.resolve("resource-mutations.json"), CoreGraphResourceAuthority.unavailable(),
            AuthorityEpoch.fixed(1L));
        FileProtocolResourceMutationPersistenceParticipant participant =
            new FileProtocolResourceMutationPersistenceParticipant(runtime.getParent(), authority);

        authority.closeMutationAdmission();
        ProtocolEnvelope<Map<String, Object>> request = envelope(new ResourceSubscribeRequest(resource(), 0, true));
        ConnectionInfo connection = authenticatedConnection();
        ProtocolEnvelopeDispatchResult result = authority.mutate(
            connection, session(connection), request, operation(request));

        assertFalse(result.handled());
        assertEquals("RESOURCE_MUTATION_QUIESCED", result.code());
        assertFalse(authority.durable());
        participant.quiesce();
        participant.resume();
        ProtocolEnvelopeDispatchResult resumed = authority.mutate(connection, session(connection), request, operation(request));
        assertFalse(resumed.handled());
        assertEquals("RESOURCE_MUTATION_QUIESCED", resumed.code());
        authority.close();
        authority.close();
    }

    @Test
    void failedSchemaRebindLeavesTheQuiescedSourceActive() throws Exception {
        Path source = Files.createDirectories(temporary.resolve("source").resolve("runtime"));
        Path target = Files.createDirectories(temporary.resolve("target").resolve("runtime"));
        Path candidate = target.resolve("resource-mutations.json");
        Files.writeString(candidate, "{\"schema\":\"unsupported-schema\"}");
        FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            new FlowResourceRegistry(), SERVER, source.resolve("resource-mutations.json"), CoreGraphResourceAuthority.unavailable(),
            AuthorityEpoch.fixed(1L));
        FileProtocolResourceMutationPersistenceParticipant participant =
            new FileProtocolResourceMutationPersistenceParticipant(source.getParent(), authority);

        participant.quiesce();
        assertThrows(IOException.class, () -> participant.rebind(target.getParent()));
        assertEquals(source.resolve("resource-mutations.json"), authority.databasePath());
        assertEquals(source.resolve("resource-mutations.json"), participant.root());
        participant.resume();
        authority.close();
    }

    @Test
    void rejectsAnAuthorityOutsideTheRuntimeDatabase(@TempDir Path temporary) throws Exception {
        Path scope = Files.createDirectories(temporary.resolve("scope"));
        Path database = Files.createDirectories(scope.resolve("other")).resolve("resource-mutations.json");
        FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(new FlowResourceRegistry(), SERVER,
            database, CoreGraphResourceAuthority.unavailable(), AuthorityEpoch.fixed(1L));

        assertThrows(IllegalArgumentException.class,
            () -> new FileProtocolResourceMutationPersistenceParticipant(scope, authority));
        authority.close();
    }

    @Test
    void declaresSharedAssetsAsItsResumeFoundation() throws Exception {
        Path runtime = Files.createDirectories(temporary.resolve("dependency").resolve("runtime"));
        FileProtocolResourceMutationAuthority authority = new FileProtocolResourceMutationAuthority(
            new FlowResourceRegistry(), SERVER, runtime.resolve("resource-mutations.json"),
            CoreGraphResourceAuthority.unavailable(), AuthorityEpoch.fixed(1L));
        FileProtocolResourceMutationPersistenceParticipant participant =
            new FileProtocolResourceMutationPersistenceParticipant(runtime.getParent(), authority);

        assertEquals(Set.of(ProductionPersistenceOwners.FLOW_ASSETS), participant.resumeDependencies());
        authority.close();
    }

    private static ServerResourceLocator resource() {
        return new ServerResourceLocator(SERVER, TYPE, "lifecycle");
    }

    private static ProtocolEnvelope<Map<String, Object>> envelope(ResourceOperation operation) {
        ServerResourceLocator resource = switch (operation) {
            case ResourceSubscribeRequest subscribe -> subscribe.resource();
            default -> throw new IllegalArgumentException("Unsupported test operation");
        };
        return new ProtocolEnvelope<>(ProtocolEnvelope.Kind.REQUEST, new CatalogVersion(1, 0), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            SERVER, resource, 0, null, ContractRef.of(new OwnerId("restudio.resync"), new OperationId("resource.subscribe")),
            Set.of(ContractRef.of(new OwnerId("restudio.resync"), new CapabilityId("resources"))),
            ContractRef.of(new OwnerId("restudio.resync"), new ResourceTypeId("resource.document")), null, null, false, null, null, null, null, null, 0,
            ProtocolEnvelope.Status.ACCEPTED, List.of(), Map.of(), new ProtocolBody.ResourceRequest(operation));
    }

    private static ResourceOperation operation(ProtocolEnvelope<Map<String, Object>> envelope) {
        return ((ProtocolBody.ResourceRequest) envelope.body()).operation();
    }

    private static ConnectionInfo authenticatedConnection() {
        ConnectionInfo connection = new ConnectionInfo(null, new FrameSender() {
            @Override
            public void send(byte[] frame) {
            }

            @Override
            public void close(int code, String reason) {
            }
        }, 1);
        connection.setClientId("client");
        connection.setClientVersion("2.1.0");
        connection.setState(ConnectionState.AUTHENTICATED);
        connection.setProtocolResourceAccess(true);
        return connection;
    }

    private static Session session(ConnectionInfo connection) {
        return new Session("session", "client", connection, new ClientIdentity("client", "2.1.0"));
    }
}
