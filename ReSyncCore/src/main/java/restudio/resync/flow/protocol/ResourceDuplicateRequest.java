package restudio.resync.flow.protocol;

import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.graph.CoreResourceCopies;

import java.util.Objects;
import java.util.Map;
import java.util.UUID;

public record ResourceDuplicateRequest(ServerResourceLocator source, ServerResourceLocator target, long expectedRevision, UUID mutationId,
                                       ResourcePresentationIntent presentation, Map<ServerResourceLocator, ServerResourceLocator> copies)
    implements ResourceOperation {
    public static final ContractRef<CapabilityId> COPY_CAPABILITY =
        ContractRef.of(OwnerId.of("restudio.resync"), CapabilityId.of("resource_copy_identity"));

    public ResourceDuplicateRequest {
        source = Objects.requireNonNull(source, "source");
        target = Objects.requireNonNull(target, "target");
        if (!source.serverId().equals(target.serverId()) || !source.type().equals(target.type())) {
            throw new IllegalArgumentException("Duplicate source and target must share server and resource type");
        }
        if (source.id().equals(target.id())) {
            throw new IllegalArgumentException("Duplicate target must differ from source");
        }
        expectedRevision = ProtocolValues.revision(expectedRevision, "expectedRevision");
        mutationId = Objects.requireNonNull(mutationId, "mutationId");
        copies = Map.copyOf(Objects.requireNonNull(copies, "copies"));
        if (!copies.isEmpty()) {
            copies = CoreResourceCopies.identities(source, target, copies);
        }
    }

    public ResourceDuplicateRequest(ServerResourceLocator source, ServerResourceLocator target, long expectedRevision, UUID mutationId) {
        this(source, target, expectedRevision, mutationId, null, Map.of());
    }

    @Override
    public ResourceOperationKind kind() {
        return ResourceOperationKind.DUPLICATE;
    }
}
