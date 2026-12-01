package restudio.resync.flow.protocol;

import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ServerResourceLocator;

import java.util.Objects;
import java.util.UUID;

public record ResourceRenameRequest(ServerResourceLocator resource, long expectedRevision, String newName, UUID mutationId)
    implements ResourceOperation {
    public static final ContractRef<CapabilityId> CAPABILITY =
        ContractRef.of(OwnerId.of("restudio.resync"), CapabilityId.of("resource_rename"));

    public ResourceRenameRequest {
        resource = Objects.requireNonNull(resource, "resource");
        expectedRevision = ProtocolValues.revision(expectedRevision, "expectedRevision");
        newName = normalizeDisplayName(newName);
        mutationId = Objects.requireNonNull(mutationId, "mutationId");
    }

    public static String normalizeDisplayName(String value) {
        String name = ProtocolValues.requiredText(value == null ? null : value.strip(), "newName", 256);
        if (name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("newName must contain no control characters");
        }
        return name;
    }

    @Override
    public ResourceOperationKind kind() {
        return ResourceOperationKind.RENAME;
    }
}
