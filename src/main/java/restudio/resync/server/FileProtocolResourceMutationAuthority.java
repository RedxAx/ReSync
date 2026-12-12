package restudio.resync.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import restudio.flow.data.FlowOperationResult;
import restudio.resync.Log;
import restudio.resync.contract.identity.IdentityCodec;
import restudio.resync.core.ConnectionInfo;
import restudio.resync.core.Session;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.CoreGraphTransfer;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.function.FunctionLocator;
import restudio.resync.flow.function.FunctionParameterContract;
import restudio.resync.flow.function.FunctionRevision;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.graph.CoreResourceCopies;
import restudio.resync.flow.catalog.CatalogSnapshot;
import restudio.resync.flow.graph.FunctionBinding;
import restudio.resync.flow.graph.FunctionParameter;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.protocol.CanonicalPayload;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.ProtocolEnvelope;
import restudio.resync.flow.protocol.ProtocolRejectionCode;
import restudio.resync.flow.protocol.ResourceActivateRequest;
import restudio.resync.flow.protocol.ResourceActivationState;
import restudio.resync.flow.protocol.ResourceAuthoringQuery;
import restudio.resync.flow.protocol.ResourceCreateRequest;
import restudio.resync.flow.protocol.ResourceCreateResult;
import restudio.resync.flow.protocol.ResourceDeleteRequest;
import restudio.resync.flow.protocol.ResourceDocument;
import restudio.resync.flow.protocol.ResourceDuplicateRequest;
import restudio.resync.flow.protocol.ResourceLoadRequest;
import restudio.resync.flow.protocol.ResourceOperation;
import restudio.resync.flow.protocol.ResourceOperationKind;
import restudio.resync.flow.protocol.ResourcePresentationIntent;
import restudio.resync.flow.protocol.ResourceRenameRequest;
import restudio.resync.flow.ResourceRevisionConflictException;
import restudio.resync.flow.protocol.ResourceSaveRequest;
import restudio.resync.flow.protocol.ResourceUsagePage;
import restudio.resync.flow.resource.ResourcePayloadCodec;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.LegacySqliteDatabase;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.modules.flow.CoreResourceMutationBus;
import restudio.resync.modules.flow.CoreResourceMutationCheckpoint;
import restudio.resync.modules.flow.CoreResourceMutationTransition;
import restudio.resync.modules.flow.FlowResourceAdapter;
import restudio.resync.modules.flow.FlowResourceKey;
import restudio.resync.modules.flow.FlowResourceMutationAdmission;
import restudio.resync.modules.flow.FlowResourceMutationContext;
import restudio.resync.modules.flow.FlowResourceMutationLease;
import restudio.resync.modules.flow.FlowResourceMutationStamp;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.network.paper.NetworkResourceManifestStore;
import restudio.resync.protocol.ReSyncProtocolContract;
import restudio.resync.resources.AssetFileFormat;
import restudio.resync.resources.JsonAssetStore;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.storage.AssetMutationEffect;
import restudio.resync.storage.AssetProjectMetadata;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.storage.AssetTransactionCoordinator.AdoptionChange;
import restudio.resync.storage.AssetTransactionCoordinator.AdoptionStamp;
import restudio.resync.storage.AssetTransactionCoordinator.AssetKey;
import restudio.resync.storage.AssetTransactionCoordinator.AssetMutationId;
import restudio.resync.storage.AssetTransactionCoordinator.Deleted;
import restudio.resync.storage.AssetTransactionCoordinator.ExpectedState;
import restudio.resync.storage.AssetTransactionCoordinator.Live;
import restudio.resync.storage.AssetTransactionCoordinator.MutationView;
import restudio.resync.storage.AssetTransactionCoordinator.StartupAdoption;
import restudio.resync.storage.StorageSafety;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import static restudio.resync.server.GraphAuthoringDiagnostics.boundedAuthoringText;

public final class FileProtocolResourceMutationAuthority implements ProtocolResourceMutationAuthority, AutoCloseable {
    static final String SCHEMA = "resource-mutation-authority-v2";
    private static final String EVOLUTION_PROOF_VERSION = "1";
    static final String LEGACY_ACTOR = "legacy-unattributed";
    private static final String CORE_REVISION_REPAIR_ACTOR = "core-revision-repair";
    private static final String NETWORK_ACTOR = "network-sync";
    private static final String STARTUP_ACTOR = "startup-adoption";
    static final String ACTOR_CONFLICT_CODE = ProtocolRejectionCode.RESOURCE_MUTATION_ACTOR_CONFLICT.legacyValue();
    private static final OwnerId PROTOCOL_OWNER = new OwnerId("restudio.resync");
    private static final Set<String> CORE_RESOURCE_TYPES = Set.of("flow", "function", "command");
    private static final String PROJECT_METADATA_TYPE = "project_metadata";
    private static final String PROJECT_METADATA_LINEAGE_TYPE = "project_metadata.lineage";
    private static final String PROJECT_METADATA_LINEAGE_ID = "project";
    private static final Gson PRETTY_LINEAGE_GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final ContractRef<ResourceTypeId> DOCUMENT_TYPE = ContractRef.of(PROTOCOL_OWNER, new ResourceTypeId("resource.document"));
    private static final Set<String> SUPPORTED_CAPABILITIES = Set.of(
        "resources", "resource_revisions", "resource_events", "opaque_resources", "authorization", "asset_integrity",
        "transaction_recovery", "deltas", "diagnostics", "resource_activation", "resource_create_presentation", "resource_copy_identity", ResourceRenameRequest.CAPABILITY.id().value()
    );
    private final FlowResourceRegistry registry;
    private final ServerId serverId;
    private final ProtocolResourceAuthorizer authorizer;
    private final CoreGraphResourceAuthority coreAuthority;
    private final AuthorityEpoch authorityEpoch;
    private final AggregateResourceCreateStorage aggregateCreateStorage;
    private final AssetTransactionCoordinator coordinator;
    private final ReentrantLock catalogMutationFence = new ReentrantLock();
    private final Path scopeRoot;
    private final Path relativeDatabasePath;
    private Path activeScopeRoot;
    private Path databasePath;
    private AuthorityFile storage;
    private final Gson gson = new Gson();
    private long genericRecoveryCursor;
    private final CoreGraphStorageBoundary coreBoundary = new CoreGraphStorageBoundary();
    private final ResourcePayloadCodec<Map<String, Object>> payloadCodec = ResourcePayloadCodecs.json();
    private final Map<UUID, State> coupledProjectMetadataRepairs = new LinkedHashMap<>();
    private final Map<ServerResourceLocator, CorePublication> corePublications = new LinkedHashMap<>();
    private final Map<ServerResourceLocator, CoreCanonical> coreValues = new LinkedHashMap<>();
    private long coreValueBytes;
    private final Map<ServerResourceLocator, GenericPublication> genericPublications = new LinkedHashMap<>();
    private final Map<UUID, GenericPublication> genericReceipts = new LinkedHashMap<>();
    private final Map<ServerResourceLocator, StatePayload> statePayloads = new LinkedHashMap<>();
    private final Map<UUID, ReceiptPayload> receiptPayloads = new LinkedHashMap<>();
    private ProjectMetadataCache projectMetadataCache;
    private NetworkCoreCache networkCoreCache;
    private long networkGeneration;
    private boolean recoveryBlocked;
    private String recoveryReason = "";
    private boolean mutationAdmissionClosed;
    private boolean catalogRecoveryRequired;
    private final Map<UUID, String> settledEvolutionProofs = new HashMap<>();
    private final Map<UUID, String> unsavedEvolutionProofs = new HashMap<>();
    private boolean settledEvolutionProofsLoaded;
    private boolean coreReadAuthorityReady;
    private boolean catalogSettlementPending;
    private PersistenceState persistenceState = PersistenceState.OPEN;
    private volatile boolean durableCapability;
    private ResourceUsageIndex usageIndex;
    private AuthorityFile usageStorage;
    private long usageEpoch;
    private long usageGeneration;

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath) {
        this(registry, serverId, databasePath, CoreGraphResourceAuthority.unavailable(),
            ProtocolResourceAuthorizer.serverGranted(), requireExplicitAuthorityEpoch());
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   ProtocolResourceAuthorizer authorizer) {
        this(registry, serverId, databasePath, CoreGraphResourceAuthority.unavailable(), authorizer, requireExplicitAuthorityEpoch());
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority) {
        this(registry, serverId, databasePath, coreAuthority, ProtocolResourceAuthorizer.serverGranted(), requireExplicitAuthorityEpoch());
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority,
                                                   ProtocolResourceAuthorizer authorizer) {
        this(registry, serverId, databasePath, coreAuthority, authorizer, requireExplicitAuthorityEpoch());
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority, AuthorityEpoch authorityEpoch) {
        this(registry, serverId, databasePath, coreAuthority, ProtocolResourceAuthorizer.serverGranted(), authorityEpoch);
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority,
                                                   ProtocolResourceAuthorizer authorizer, AuthorityEpoch authorityEpoch) {
        this(registry, serverId, databasePath, coreAuthority, authorizer, authorityEpoch,
            AggregateResourceCreateStorage.unavailable());
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority,
                                                   ProtocolResourceAuthorizer authorizer, AuthorityEpoch authorityEpoch,
                                                   AggregateResourceCreateStorage aggregateCreateStorage) {
        this(registry, serverId, databasePath, coreAuthority, authorizer, authorityEpoch, aggregateCreateStorage,
            CatalogStartup.IMMEDIATE);
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority,
                                                   ProtocolResourceAuthorizer authorizer, AuthorityEpoch authorityEpoch,
                                                   AggregateResourceCreateStorage aggregateCreateStorage,
                                                   CatalogStartup catalogStartup) {
        this(registry, serverId, databasePath, coreAuthority, authorizer, authorityEpoch, aggregateCreateStorage,
            catalogStartup, null);
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   CoreGraphResourceAuthority coreAuthority,
                                                   ProtocolResourceAuthorizer authorizer, AuthorityEpoch authorityEpoch,
                                                   AggregateResourceCreateStorage aggregateCreateStorage,
                                                   CatalogStartup catalogStartup,
                                                   AssetTransactionCoordinator coordinator) {
        this(registry, serverId, databasePath, coreAuthority, authorizer, authorityEpoch, aggregateCreateStorage,
            catalogStartup, coordinator, null);
    }

    FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                          CoreGraphResourceAuthority coreAuthority,
                                          ProtocolResourceAuthorizer authorizer, AuthorityEpoch authorityEpoch,
                                          AggregateResourceCreateStorage aggregateCreateStorage,
                                          CatalogStartup catalogStartup, AssetTransactionCoordinator coordinator,
                                          JournalLoad journal) {
        this.registry = Objects.requireNonNull(registry, "Resource registry is required");
        this.serverId = Objects.requireNonNull(serverId, "Server ID is required");
        this.coreAuthority = coreAuthority == null ? CoreGraphResourceAuthority.unavailable() : coreAuthority;
        this.authorizer = ProtocolResourceAuthorizer.require(authorizer);
        this.aggregateCreateStorage = Objects.requireNonNull(aggregateCreateStorage, "Aggregate create storage is required");
        this.coordinator = coordinator;
        this.catalogSettlementPending = Objects.requireNonNull(catalogStartup, "Catalog startup mode is required")
            == CatalogStartup.DEFERRED;
        AuthorityEpoch boundAuthorityEpoch = Objects.requireNonNull(authorityEpoch, "Authority epoch is required");
        if (boundAuthorityEpoch.current() < 1L) {
            throw new IllegalArgumentException("Authority epoch must be positive");
        }
        this.authorityEpoch = boundAuthorityEpoch;
        this.databasePath = requireDatabasePath(databasePath);
        Path parent = this.databasePath.getParent();
        if (parent == null || parent.getParent() == null) {
            throw new IllegalArgumentException("Resource mutation authority must be below a persistence scope root");
        }
        this.scopeRoot = MigrationPaths.requirePath(parent.getParent(), "scopeRoot");
        this.relativeDatabasePath = scopeRoot.relativize(this.databasePath);
        this.activeScopeRoot = scopeRoot;
        try {
            Path databaseParent = this.databasePath.getParent();
            Files.createDirectories(databaseParent);
            MigrationPaths.requireDirectory(databaseParent, "resource mutation authority root");
            MigrationPaths.requireNoSymlinkTraversal(scopeRoot, this.databasePath);
            this.storage = new AuthorityFile(this.databasePath, journal);
            reconcileStartupAdoptions(coordinator);
            restoreCommittedCoreTransitionHighWater();
            recoverStartupPublications();
            recoverCommittedAggregateCreates();
            if (!recoveryBlocked) {
                Set<ServerResourceLocator> blockedTransitions = recoverCommittedCoreTransitions();
                recoverPending(blockedTransitions);
                recoverCommittedCoreTransitions();
            }
            if (!recoveryBlocked) {

                recoverCoreRevisionSkews();
                reconcileProjectMetadataState();
                if (!catalogSettlementPending) {
                    migrateCompatibleCoreCatalogBindings();
                    evolveCoreCatalogBindings();
                }
            }
            coreReadAuthorityReady = !catalogSettlementPending && !recoveryBlocked && establishCoreReadAuthority();
            publishDurability();
        } catch (Exception exception) {
            closeQuietly(storage);
            throw new IllegalStateException("Failed To Initialize Durable Resource Mutation Authority", exception);
        }
    }

    public FileProtocolResourceMutationAuthority(FlowResourceRegistry registry, ServerId serverId, Path databasePath,
                                                   ProtocolResourceAuthorizer authorizer,
                                                   CoreGraphResourceAuthority coreAuthority) {
        this(registry, serverId, databasePath, coreAuthority, authorizer, requireExplicitAuthorityEpoch());
    }

    @Override
    public synchronized ProtocolEnvelopeDispatchResult mutate(ConnectionInfo connectionInfo, Session session,
                                                               ProtocolEnvelope<Map<String, Object>> envelope, ResourceOperation operation) {
        long mutationStarted = TemporaryLifecycleDiagnostics.start();
        String clientId = ProtocolRequestAuthority.trustedClientId(connectionInfo, session);
        if (clientId == null || !validResourceEnvelope(envelope, operation)
            || !ProtocolRequestAuthority.owns(serverId, envelope, operation)) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.AUTHORIZATION_DENIED,
                "Protocol resource mutation is not authorized");
        }
        if (!authorizer.authorize(connectionInfo, session, envelope, operation)) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.AUTHORIZATION_DENIED,
                "Protocol resource mutation is not authorized");
        }
        return mutateAdmitted(clientId, connectionInfo.getConnectionId(), envelope, operation, mutationStarted);
    }

    @Override
    public synchronized ProtocolEnvelopeDispatchResult mutateOperator(ProtocolRequestAuthority.OperatorGrant grant,
                                                                       ProtocolEnvelope<Map<String, Object>> envelope,
                                                                       ResourceOperation operation) {
        if (grant == null || !validResourceEnvelope(envelope, operation)
            || !ProtocolRequestAuthority.owns(serverId, envelope, operation) || !grant.matches(serverId, envelope)) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.AUTHORIZATION_DENIED,
                "Local operator resource mutation is not authorized");
        }
        if (!authorityEpoch.acceptsTyped(envelope.authorityEpoch())) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_REVISION_CONFLICT,
                "Protocol envelope authority epoch is stale");
        }
        if (!grant.claim(serverId, envelope)) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.AUTHORIZATION_DENIED,
                "Local operator resource admission was already consumed");
        }
        return mutateAdmitted(grant.actorId(), null, envelope, operation, TemporaryLifecycleDiagnostics.start());
    }

    public synchronized FlowResourceRegistry.NetworkCoreMutations networkCoreMutations() {
        requireReadable();
        requireCoreReadable();
        long epoch = authorityEpoch.current();
        if (networkCoreCache != null && networkCoreCache.epoch() == epoch
            && networkCoreCache.storage() == storage && networkCoreCache.generation() == networkGeneration) {
            return networkCoreCache.mutations();
        }
        AuthorityFile boundStorage = storage;
        long generation = networkGeneration;
        FlowResourceRegistry.NetworkCoreMutations mutations = new FlowResourceRegistry.NetworkCoreMutations() {
            @Override
            public void save(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source) {
                saveNetworkCore(resource, source, epoch, boundStorage, generation);
            }

            @Override
            public void delete(ServerResourceLocator resource) {
                deleteNetworkCore(resource, epoch, boundStorage, generation);
            }

            @Override
            public void apply(ContractRef<ResourceTypeId> type, String id, Object value, boolean deleted) {
                applyNetworkResource(new ServerResourceLocator(serverId, type, id), value, deleted, epoch, boundStorage, generation);
            }
        };
        networkCoreCache = new NetworkCoreCache(epoch, boundStorage, generation, mutations);
        return mutations;
    }

    private synchronized void applyNetworkResource(ServerResourceLocator resource, Object value, boolean deleted,
                                                   long epoch, AuthorityFile boundStorage, long generation) {
        requireNetworkAuthority(resource, epoch, boundStorage, generation, false);
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null || !adapter.supportsNetworkSync() || !adapter.supportsAuthoritativeMutationIdentity()
            || isProjectMetadata(resource) || !ownsType(resource.type())) {
            throw new IllegalStateException("Shared resource authority is unavailable");
        }
        State current = synchronize(resource);
        long revision = current == null ? 0L : current.revision();
        UUID mutationId = UUID.randomUUID();
        if (deleted) {
            if (current != null && !current.deleted()) {
                mutateNetwork(resource, new ResourceDeleteRequest(resource, revision, mutationId), revision, mutationId, null, epoch);
            }
            return;
        }
        adapter.prepareNetworkMutation(value, resultRevision(revision));
        CanonicalPayload<Map<String, Object>> payload = canonical(adapter.serialize(value));
        if (current != null && !current.deleted() && payload.checksum().canonicalText().equals(current.payloadHash())) {
            return;
        }
        ResourceOperation operation = current == null || current.deleted()
            ? new ResourceCreateRequest<>(resource, payload, mutationId)
            : new ResourceSaveRequest<>(resource, revision, payload, mutationId);
        mutateNetwork(resource, operation, revision, mutationId, payload.checksum(), epoch);
    }

    private synchronized void saveNetworkCore(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source,
                                               long epoch, AuthorityFile boundStorage, long generation) {
        requireNetworkAuthority(resource, epoch, boundStorage, generation, true);
        Objects.requireNonNull(source, "Shared Core graph is required");
        CoreState current = synchronizeCore(resource);
        if (current != null && !current.deleted()
            && CoreGraphTransfer.serialize(current.decoded()).equals(CoreGraphTransfer.serialize(source))) {
            return;
        }
        long revision = current == null ? 0L : current.revision();
        UUID mutationId = UUID.randomUUID();
        CatalogBinding binding = coreAuthority.activeCatalogBinding()
            .orElseThrow(() -> new IllegalStateException("Shared Core resource catalog is unavailable"));
        CoreGraphStorageBoundary.Decoded candidate = CoreGraphTransfer.bind(source, resource, resultRevision(revision), mutationId, binding);
        CanonicalPayload<Map<String, Object>> payload = payloadCodec.canonicalize(corePayload(candidate));
        ResourceOperation operation = current == null || current.deleted()
            ? new ResourceCreateRequest<>(resource, payload, mutationId)
            : new ResourceSaveRequest<>(resource, revision, payload, mutationId);
        mutateNetwork(resource, operation, revision, mutationId, payload.checksum(), epoch);
    }

    private synchronized void deleteNetworkCore(ServerResourceLocator resource, long epoch, AuthorityFile boundStorage, long generation) {
        requireNetworkAuthority(resource, epoch, boundStorage, generation, true);
        CoreState current = synchronizeCore(resource);
        if (current == null || current.deleted()) {
            return;
        }
        UUID mutationId = UUID.randomUUID();
        ResourceOperation operation = new ResourceDeleteRequest(resource, current.revision(), mutationId);
        mutateNetwork(resource, operation, current.revision(), mutationId, null, epoch);
    }

    private void requireNetworkAuthority(ServerResourceLocator resource, long epoch, AuthorityFile boundStorage, long generation, boolean core) {
        requireReadable();
        requireCoreReadable();
        if (mutationAdmissionClosed || !authorityEpoch.acceptsTyped(epoch)
            || storage != boundStorage || networkGeneration != generation
            || resource == null || !serverId.equals(resource.serverId()) || isCoreResource(resource) != core) {
            throw new IllegalStateException("Shared resource authority is unavailable or changed");
        }
    }

    private void invalidateNetworkCore() {
        networkCoreCache = null;
        networkGeneration++;
    }

    private void mutateNetwork(ServerResourceLocator resource, ResourceOperation operation, long revision,
                                   UUID mutationId, ContentHash payloadHash, long epoch) {
        long expectedRevision = operation instanceof ResourceCreateRequest<?> ? 0L : revision;
        ProtocolEnvelope<Map<String, Object>> envelope = new ProtocolEnvelope<>(ProtocolEnvelope.Kind.REQUEST,
            ReSyncProtocolContract.GENERIC_RESOURCE_CONTRACT_VERSION, UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), serverId, resource, expectedRevision, epoch, mutationId,
            ContractRef.of(PROTOCOL_OWNER, new OperationId("resource." + operation.kind().name().toLowerCase(Locale.ROOT))),
            Set.of(ContractRef.of(PROTOCOL_OWNER, new CapabilityId("resources")), ReSyncProtocolContract.RESOURCE_ACTIVATION_CAPABILITY),
            DOCUMENT_TYPE, null, payloadHash, false, null, null, null, null, null, 0L,
            ProtocolEnvelope.Status.ACCEPTED, List.of(), Map.of(), new ProtocolBody.ResourceRequest(operation));
        ProtocolEnvelopeDispatchResult result = mutateAdmitted(NETWORK_ACTOR, null, envelope, operation,
            TemporaryLifecycleDiagnostics.start());
        if (!result.handled() || result.response() == null || result.response().status() != ProtocolEnvelope.Status.OK) {
            throw new IllegalStateException(result.message());
        }
    }

    private ProtocolEnvelopeDispatchResult mutateAdmitted(String clientId, Integer connectionId,
                                                            ProtocolEnvelope<Map<String, Object>> envelope,
                                                            ResourceOperation operation, long mutationStarted) {
        if (!catalogMutationFence.tryLock()) {
            return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_QUIESCED,
                "Resource catalog replacement is in progress");
        }
        try {
            return mutateCurrentCatalog(clientId, connectionId, envelope, operation, mutationStarted);
        } finally {
            catalogMutationFence.unlock();
        }
    }

    private ProtocolEnvelopeDispatchResult mutateCurrentCatalog(String clientId, Integer connectionId,
                                                                ProtocolEnvelope<Map<String, Object>> envelope,
                                                                ResourceOperation operation, long mutationStarted) {
        if (requiresMutationEpoch(operation) && !authorityEpoch.acceptsTyped(envelope.authorityEpoch())) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_REVISION_CONFLICT,
                "Protocol envelope authority epoch is stale");
        }
        if (catalogSettlementPending) {
            return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                "Resource catalog startup is not settled");
        }
        if (recoveryBlocked) {
            return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                "Resource mutation recovery is blocked");
        }
        if (persistenceState != PersistenceState.OPEN) {
            return unavailable(persistenceState == PersistenceState.CLOSED
                    ? ProtocolRejectionCode.RESOURCE_AUTHORITY_CLOSED : ProtocolRejectionCode.RESOURCE_MUTATION_QUIESCED,
                persistenceState == PersistenceState.CLOSED
                    ? "Resource mutation authority is closed" : "Resource mutation authority is quiesced");
        }
        if (!supports(operation)) {
            return rejectUnsupported(operation);
        }
        ServerResourceLocator operationResource = operationResource(operation);
        if (isCoreResource(operationResource) && coreAuthority.available() && !authoritativeCoreReads()) {
            return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                "Core resource authority is not ready");
        }
        if (!validMutationLocator(operation)) {
            return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_OPERATION_FAILED,
                "Project metadata resource ID is not authoritative");
        }
        try {
            Command command = command(envelope, operation);
            if (!command.copies().isEmpty() && !isCoreResource(command.responseResource())) {
                return rejectUnsupported(ResourceOperationKind.DUPLICATE);
            }
            if (command.presentation() != null && !aggregateCreateStorage.available(command.responseResource())) {
                return unavailable(ProtocolRejectionCode.RESOURCE_DURABILITY_UNAVAILABLE,
                    "Aggregate resource create storage is unavailable");
            }
            Map<String, Object> diagnosticIdentity = diagnosticIdentity(command, envelope,
                connectionId);
            TemporaryLifecycleDiagnostics.event("authority_admission", mutationStarted,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "operation", command.operationName(), "outcome", "accepted"));
            try {
                long recoveryStarted = TemporaryLifecycleDiagnostics.start();
                Set<ServerResourceLocator> blockedTransitions = recoverCommittedCoreTransitions();
                TemporaryLifecycleDiagnostics.event("transition_recovery_check", recoveryStarted,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "blockedCount", blockedTransitions.size()));
                if (blockedTransitions.contains(command.responseResource()) || !deliverAggregatePublications(command.responseResource())
                    || command.aggregate() && !deliverAggregatePublications(projectMetadataResource())
                    || !deliverGenericPublications(command.responseResource())) {
                    return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                        "An earlier Core resource transition is awaiting delivery");
                }
            } catch (StorageFailure | RuntimeException exception) {
                blockRecovery("Committed Core resource transition recovery failed: " + exception.getMessage());
                return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                    "Resource mutation recovery is blocked");
            }
            if (!ownsType(command.responseResource().type())
                || command.source() != null && !ownsType(command.source().type())) {
                return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.AUTHORIZATION_DENIED,
                    "Protocol resource type is not authorized");
            }
            if (isCoreResource(command.responseResource()) && !coreAuthority.available()) {
                return unavailable(ProtocolRejectionCode.RESOURCE_DURABILITY_UNAVAILABLE,
                    "Core graph resource authority is unavailable");
            }
            long receiptStarted = TemporaryLifecycleDiagnostics.start();
            MutationRow previous = mutation(command.mutationId());
            TemporaryLifecycleDiagnostics.event("mutation_receipt_read", receiptStarted,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "outcome", previous == null ? "absent" : "found",
                    "receiptStatus", previous == null ? null : previous.status()));
            if (previous != null && !sameReplayActor(previous.actorId(), clientId)) {
                TemporaryLifecycleDiagnostics.event("mutation_conflict", 0L,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "conflict", "actor"));
                return actorConflict();
            }
            if (previous != null && ResourceAuthoringQuery.NO_ADMISSION.equals(previous.errorCode())) {
                if (!matchesNoAdmission(previous, envelope, clientId)) {
                    return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_IDEMPOTENCY_CONFLICT,
                        "Original mutation request differs from its closed identity");
                }
                return storedResponse(envelope, command.kind(), previous);
            }
            String requestFingerprint = fingerprint(command, clientId);
            if (previous != null && !previous.fingerprint().equals(requestFingerprint)) {
                TemporaryLifecycleDiagnostics.event("mutation_conflict", 0L,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "conflict", "idempotency",
                        "authoritativeRevision", previous.resultRevision()));
                if (command.renameName() != null) {
                    return unavailable(ProtocolRejectionCode.RESOURCE_IDEMPOTENCY_CONFLICT,
                        "Original mutation request differs from its closed identity");
                }
                return conflict(envelope, command.kind(), command.responseResource(), document(state(command.responseResource())));
            }
            if (previous != null && previous.status() != Status.PENDING && previous.fingerprint().equals(requestFingerprint)) {
                TemporaryLifecycleDiagnostics.event("mutation_replay", 0L,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "outcome", previous.status(),
                        "authoritativeRevision", previous.resultRevision()));
                return storedResponse(envelope, command.kind(), previous);
            }
            if (isCoreResource(command.responseResource()) && !command.aggregate()) {
                return mutateCore(envelope, command, clientId, previous, requestFingerprint);
            }
            FlowResourceAdapter<Object> adapter = adapter(command.resource());
            if (!command.aggregate() && (adapter == null || !adapter.durable() || !supportsExactMutation(command))) {
                return unavailable(ProtocolRejectionCode.RESOURCE_DURABILITY_UNAVAILABLE,
                    "Resource adapter does not expose an authoritative durable " + command.operationName() + " boundary");
            }
            List<FlowResourceKey> mutationKeys = mutationKeys(command);
            if (mutationKeys.isEmpty() || hasDuplicateKeys(mutationKeys)) {
                return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_FAILED,
                    "The resource mutation key set must contain unique typed resource keys");
            }
            Optional<FlowResourceMutationLease> acquired = registry.mutationAdmission().tryAcquire(mutationKeys,
                command.mutationId().toString(), FlowResourceMutationAdmission.AdmissionKind.NEW);
            if (acquired.isEmpty()) {
                TemporaryLifecycleDiagnostics.event("mutation_admission", 0L,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "outcome", "busy", "keyCount", mutationKeys.size()));
                return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                    "The resource mutation is already admitted");
            }
            TemporaryLifecycleDiagnostics.event("mutation_admission", 0L,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "outcome", "acquired", "keyCount", mutationKeys.size()));
            FlowResourceMutationLease lease = acquired.get();
            try {
                if (previous != null && previous.fingerprint().equals(requestFingerprint)) {
                    if (previous.status() == Status.PENDING) {
                        return reconcilePending(envelope, command, previous, lease);
                    }
                    return storedResponse(envelope, command.kind(), previous);
                }
                if (hasOtherPendingMutation(command)) {
                    return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                        "An earlier mutation for this resource is awaiting durable recovery");
                }
                if (!command.aggregate()) {
                    validatePayloadIdentity(command, adapter);
                }
                if (!isProjectMetadata(command.responseResource()) && adapter(projectMetadataResource()) != null) {
                    synchronize(projectMetadataResource());
                }
                State requestedState = isCoreResource(command.resource()) ? coreStateOrNull(command.resource()) : synchronize(command.resource());
                State sourceState = command.source() == null ? null : resourceState(command.source());
                State targetState = command.target() == null || command.target().equals(command.resource())
                    ? requestedState : isCoreResource(command.target()) ? coreStateOrNull(command.target())
                    : synchronize(command.target());
                String preconditionHash = preconditionHash(command, requestedState, sourceState, targetState);
                Command appliedCommand = normalizeAggregateCoreCreate(command, requestedState);
                Outcome outcome = projectWorldGenWrite(appliedCommand, requestedState, outcome(appliedCommand, requestedState, sourceState, targetState));
                if (appliedCommand.presentation() != null && "DUPLICATE".equals(appliedCommand.operationName())
                    && outcome.status() == Status.PENDING) {
                    appliedCommand = new Command(appliedCommand.operationName(), appliedCommand.resource(), appliedCommand.source(),
                        appliedCommand.responseResource(), appliedCommand.mutationId(), appliedCommand.expectedRevision(),
                        outcome.resultPayload(), outcome.resultHash(), appliedCommand.activationState(), appliedCommand.presentation(),
                        appliedCommand.copies());
                }
                TemporaryLifecycleDiagnostics.event("resource_mutation_state", TemporaryLifecycleDiagnostics.start(),
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "operation", command.operationName(),
                        "storedState", requestedState == null ? "missing" : "present", "validated", true,
                        "outcome", outcome.status()));
                if (legacyInactive(envelope, outcome.resultActivationState(), outcome.resultDeleted())) {
                    return rejectInactiveLegacyResource();
                }
                if (outcome.status() != Status.PENDING) {
                    MutationRow terminal = insertTerminal(appliedCommand, clientId, requestFingerprint, preconditionHash, outcome);
                    TemporaryLifecycleDiagnostics.event("resource_mutation_terminal", 0L,
                        TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "operation", command.operationName(),
                            "outcome", terminal.status(), "receiptPersisted", true,
                            "responsePrepared", true, "resultRevision", terminal.resultRevision()));
                    return storedResponse(envelope, command.kind(), terminal);
                }
                MutationRow pending = appliedCommand.aggregate()
                    ? insertAggregatePending(appliedCommand, clientId, requestFingerprint, preconditionHash, outcome)
                    : insertPending(appliedCommand, clientId, requestFingerprint, preconditionHash, outcome);
                if (appliedCommand.aggregate()) {
                    try {
                        AggregateCreateState aggregate = applyAggregate(appliedCommand, outcome, clientId, lease);
                        verifyPostApplyPrecondition(appliedCommand, pending);
                        MutationRow committed = commitAggregateApplied(pending, aggregate);
                        cacheProjectMetadataAfterCommit(aggregate.projectMetadata());
                        TemporaryLifecycleDiagnostics.event("resource_mutation_commit", 0L,
                            TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "operation", command.operationName(),
                                "outcome", "committed", "durableCommitted", true, "receiptPersisted", true,
                                "responsePrepared", true, "resultRevision", committed.resultRevision()));
                        return storedResponse(envelope, command.kind(), committed);
                    } catch (ResourceRevisionConflictException conflict) {
                        if (appliedCommand.renameName() == null) throw conflict;
                        return settleRenameConflict(envelope, appliedCommand, pending);
                    } catch (AggregateResourceCreateStorage.PreCommitRejection rejection) {
                        MutationRow rejected = finishRejected(pending, rejection.errorCode(), rejection.getMessage());
                        TemporaryLifecycleDiagnostics.event("resource_mutation_terminal", 0L,
                            TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "operation", command.operationName(),
                                "outcome", rejected.status(), "receiptPersisted", true,
                                "responsePrepared", true, "resultRevision", rejected.resultRevision()));
                        return storedResponse(envelope, command.kind(), rejected);
                    } catch (RuntimeException exception) {
                        Log.error("Aggregate resource mutation " + pending.mutationId()
                            + " requires durable recovery: " + safeMessage(exception), exception);
                        return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                            "Resource mutation is awaiting durable recovery");
                    }
                }
                FlowOperationResult<?> result;
                try {
                    result = applyExternal(command, outcome, clientId, lease);
                } catch (RuntimeException exception) {
                    Log.error("Resource mutation " + pending.mutationId() + " requires durable recovery after "
                        + command.operationName() + " " + command.responseResource().canonicalText() + ": " + safeMessage(exception), exception);
                    return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                        "Resource mutation is awaiting durable recovery");
                }
                if (!result.success()) {
                    if (mayHaveAppliedExternally(result)) {
                        Log.error("Resource mutation " + pending.mutationId() + " requires durable recovery after "
                            + command.operationName() + " " + command.responseResource().canonicalText() + ": "
                            + result.errorCode() + " " + result.message());
                        return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                            "Resource mutation is awaiting durable recovery");
                    }
                    MutationRow rejected = finishRejected(pending, result.errorCode(), result.message());
                    return storedResponse(envelope, command.kind(), rejected);
                }
                try {
                    State after = synchronizeExternal(command.responseResource(), command.mutationId(), outcome.resultRevision(),
                        outcome.resultHash(), outcome.resultDeleted(), outcome.resultPayload(), outcome.resultActivationState());
                    completePostCommitRecovery(command.responseResource(), command.mutationId(), outcome.resultRevision(),
                        outcome.resultDeleted());
                    verifyPostApplyPrecondition(command, pending);
                    MutationRow committed = commitApplied(pending, after);
                    TemporaryLifecycleDiagnostics.event("resource_mutation_commit", 0L,
                        TemporaryLifecycleDiagnostics.with(diagnosticIdentity, "operation", command.operationName(),
                            "outcome", "committed", "durableCommitted", true, "receiptPersisted", true,
                            "responsePrepared", true, "resultRevision", committed.resultRevision()));
                    return storedResponse(envelope, command.kind(), committed);
                } catch (RuntimeException exception) {
                    blockResourceRecovery(pending, "Resource mutation " + pending.mutationId() + " cannot be committed: " + safeMessage(exception));
                    Log.error("Original resource mutation remains pending: " + pending.mutationId(), exception);
                    return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                        "Resource mutation recovery is blocked");
                }
            } finally {
                lease.close();
            }
        } catch (RuntimeException exception) {
            if (envelope.mutationId() != null) {
                try {
                    MutationRow stored = mutation(envelope.mutationId());
                    if (stored != null && sameReplayActor(stored.actorId(), clientId)) {
                        return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING, "Original Mutation Status Is Available By Its Mutation ID");
                    }
                } catch (RuntimeException receiptFailure) {
                    return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING, "Original Mutation Status Could Not Be Read. Retry The Original Request");
                }
            }
            if (exception instanceof CoreGraphMutationValidationException validationFailure) {
                return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_OPERATION_FAILED,
                    validationFailure.actionableMessage());
            }
            Log.error("Resource mutation failed: " + safeMessage(exception), exception);
            return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_FAILED, "Resource mutation failed");
        }
    }

    @Override
    public synchronized Map<String, Object> inspectAuthoring(ConnectionInfo connectionInfo, Session session,
                                                              ProtocolEnvelope<Map<String, Object>> envelope,
                                                              ResourceAuthoringQuery query) {
        String actor = ProtocolRequestAuthority.trustedClientId(connectionInfo, session);
        if (actor == null || !connectionInfo.hasProtocolResourceAccess()
            || !connectionInfo.hasNegotiatedFlowCapability(ResourceAuthoringQuery.CAPABILITY.id().value())
            || query.kind() == ResourceAuthoringQuery.Kind.SCHEMA
                && (!connectionInfo.hasNegotiatedFlowCapability(ResourceAuthoringQuery.SCHEMA_CAPABILITY.id().value())
                    || !envelope.capabilities().contains(ResourceAuthoringQuery.SCHEMA_CAPABILITY))
            || query.kind() == ResourceAuthoringQuery.Kind.USAGES
                && (!connectionInfo.hasNegotiatedFlowCapability(ResourceAuthoringQuery.USAGES_CAPABILITY.id().value())
                    || !envelope.capabilities().contains(ResourceAuthoringQuery.USAGES_CAPABILITY))
            || envelope.kind() != ProtocolEnvelope.Kind.REQUEST
            || !ReSyncProtocolContract.supportsGenericResourceContract(envelope.contractVersion())
            || !ResourceAuthoringQuery.OPERATION.equals(envelope.operation()) || !ResourceAuthoringQuery.TYPE.equals(envelope.payloadType())
            || !envelope.capabilities().contains(ResourceAuthoringQuery.CAPABILITY)
            || !serverId.equals(query.resource().serverId()) || envelope.resource() != null || envelope.mutationId() != null
            || envelope.revision() != 0L || !(envelope.body() instanceof ProtocolBody.ControlRequest body)
            || !query.equals(ResourceAuthoringQuery.decode(body))
            || !serverId.equals(envelope.serverId()) || !authorityEpoch.acceptsTyped(envelope.authorityEpoch())
            || query.kind() != ResourceAuthoringQuery.Kind.RESOLVE && query.kind() != ResourceAuthoringQuery.Kind.USAGES
                && !ownsType(query.resource().type())
            || persistenceState != PersistenceState.OPEN || storage == null
            || !authorizer.authorize(connectionInfo, session, envelope, new ResourceLoadRequest(query.resource()))) {
            throw new SecurityException("Resource authoring authority is unavailable");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resource", query.resource().canonicalText());
        result.put("mutationId", query.mutationId().toString());
        result.put("authorityEpoch", Long.toString(authorityEpoch.current()));
        if (query.kind() == ResourceAuthoringQuery.Kind.USAGES) {
            ResourceUsageIndex index = resourceUsages();
            String stamp = index.stamp(query.resource());
            int start = 0;
            if (!query.page().cursor().isEmpty()) {
                String prefix = stamp + "/";
                if (!query.page().cursor().startsWith(prefix)) throw new IllegalStateException("Resource Usages Changed. Reload The List");
                start = Integer.parseInt(query.page().cursor().substring(prefix.length()));
            }
            List<ResourceUsagePage.Entry> visible = index.incoming(query.resource()).stream()
                .filter(usage -> authorizer.authorize(connectionInfo, session, envelope, new ResourceLoadRequest(usage.source()))).toList();
            if (start < 0 || start > visible.size()) throw new IllegalArgumentException("Invalid resource usage cursor");
            int end = start;
            int bytes = 0;
            while (end < visible.size() && end - start < query.page().limit()) {
                int next = CanonicalJson.canonicalBytes(visible.get(end).value()).length;
                if (bytes + next > 49152) {
                    if (end == start) throw new IllegalStateException("Resource Usage Path Is Too Large");
                    break;
                }
                bytes += next;
                end++;
            }
            result.putAll(new ResourceUsagePage(query.resource(), stamp, visible.subList(start, end),
                end < visible.size() ? stamp + "/" + end : "", visible.size()).values());
            return Map.copyOf(result);
        }
        if (query.kind() == ResourceAuthoringQuery.Kind.STATUS || query.kind() == ResourceAuthoringQuery.Kind.RESOLVE) {
            try {
                MutationRow row = query.kind() == ResourceAuthoringQuery.Kind.RESOLVE
                    ? resolveUnadmitted(connectionInfo, session, envelope, query, actor) : mutation(query.mutationId());
                if (row == null) {
                    result.put("status", "unknown");
                    result.put("settled", false);
                    result.put("reason", "No accepted mutation with this identity was found");
                } else {
                    if (!sameReplayActor(row.actorId(), actor) || !query.resource().canonicalText().equals(row.responseResource())) {
                        throw new SecurityException("Mutation identity belongs to a different actor or resource");
                    }
                    if (catalogMutationFence.tryLock()) {
                        try {
                            row = recoverInspectedMutation(row);
                        } finally {
                            catalogMutationFence.unlock();
                        }
                    }
                    CoreTransitionProof proof = coreTransitionProof(row.mutationId());
                    AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
                    boolean deliveryPending = row.status() == Status.APPLIED
                        && (aggregate != null ? !aggregatePublished(row.mutationId())
                            : isCoreResource(query.resource()) ? proof == null || !proof.published()
                            : !genericPublished(row.mutationId()));
                    result.put("status", deliveryPending ? "pending" : row.status().name().toLowerCase(Locale.ROOT));
                    result.put("settled", row.status() != Status.PENDING && !deliveryPending);
                    result.put("revision", Long.toString(row.resultRevision()));
                    String hash = isCoreResource(query.resource()) && row.resultDeleted()
                        ? row.resultCorePayloadHash() : row.resultHash();
                    result.put("payloadHash", hash == null ? "" : hash);
                    result.put("deleted", row.resultDeleted());
                    result.put("reason", row.status() == Status.PENDING || deliveryPending
                        ? "Durable mutation recovery or publication is pending. Reconnect and query this mutation again"
                        : row.errorMessage() == null ? "" : boundedAuthoringText(row.errorMessage()));
                }
            } catch (StorageFailure failure) {
                throw new IllegalStateException("The durable mutation receipt could not be read", failure);
            }
            return Map.copyOf(result);
        }
        if (isCoreResource(query.resource()) && !authoritativeCoreReads()) {
            throw new IllegalStateException("Resource validation is awaiting durable recovery");
        }
        ResourceDocument<Map<String, Object>> current = load(query.resource());
        long revision = current == null ? 0L : current.revision();
        result.put("revision", Long.toString(revision));
        if (query.kind() == ResourceAuthoringQuery.Kind.SCHEMA) {
            FlowResourceAdapter<Object> adapter = adapter(query.resource());
            FlowResourceAdapter.AuthoringSchema schema = adapter == null ? null : adapter.authoringSchema();
            boolean found = current != null && !current.deleted();
            boolean conflict = revision != query.expectedRevision();
            result.put("status", conflict ? "conflict" : schema == null ? "unsupported" : "available");
            result.put("exists", found);
            result.put("definition", query.resource().type().canonicalText());
            result.put("definitionRevision", schema == null ? "0" : Long.toString(schema.revision()));
            result.put("descriptor", schema == null ? "" : schema.document());
            result.put("reason", conflict ? "The resource revision changed before schema inspection"
                : schema == null ? "This resource type has no registered authoring schema" : "");
            return Map.copyOf(result);
        }
        result.put("payloadHash", query.payload().checksum().canonicalText());
        List<Map<String, Object>> diagnostics = new ArrayList<>();
        boolean conflict = revision != query.expectedRevision()
            || query.kind() == ResourceAuthoringQuery.Kind.CREATE && current != null && !current.deleted()
            || query.kind() == ResourceAuthoringQuery.Kind.SAVE && (current == null || current.deleted());
        boolean invalid = conflict;
        if (conflict) {
            diagnostics.add(Map.of("code", "RESOURCE.REVISION_CONFLICT", "message", "The authoritative resource head differs from the proposed baseline"));
        } else {
            try {
                ResourceOperation operation = query.kind() == ResourceAuthoringQuery.Kind.CREATE
                    ? new ResourceCreateRequest<>(query.resource(), query.payload(), query.mutationId(), query.presentation())
                    : new ResourceSaveRequest<>(query.resource(), query.expectedRevision(), query.payload(), query.mutationId());
                Command proposed = command(envelope, operation);
                if (!supports(operation)) {
                    throw new IllegalArgumentException(unsupportedOperationReason(operation));
                }
                if (query.presentation() != null) {
                    if (!query.presentation().equals(proposed.presentation())) {
                        throw new IllegalArgumentException("Creation path must be beneath the resource's default folder and end with its exact ID and .json");
                    }
                    if (!aggregateCreateStorage.available(query.resource())) {
                        throw new IllegalArgumentException("Aggregate resource create storage is unavailable");
                    }
                } else if (!isCoreResource(query.resource()) && !supportsExactMutation(proposed)) {
                    throw new IllegalArgumentException("Resource adapter does not expose an authoritative durable " + proposed.operationName() + " boundary");
                }
                if (isCoreResource(query.resource())) {
                    CoreGraphStorageBoundary.Decoded decoded = decodeCorePayload(proposed, revision);
                    GraphDocument graph = decoded.graphDocument() != null ? decoded.graphDocument() : decoded.functionSourceDocument().graph();
                    diagnostics.addAll(GraphAuthoringDiagnostics.warnings(graph));
                } else {
                    FlowResourceAdapter<Object> adapter = adapter(query.resource());
                    if (adapter == null) throw new IllegalArgumentException("The resource type has no registered adapter");
                    Object value;
                    try {
                        value = adapter.deserializeNetwork(CanonicalJson.canonicalize(query.payload().value()));
                    } catch (RuntimeException failure) {
                        throw new IllegalArgumentException("Resource document could not be decoded: " + boundedAuthoringText(failure.getMessage()), failure);
                    }
                    if (value == null || !query.resource().id().equals(adapter.id(value))) {
                        throw new IllegalArgumentException("Resource payload ID does not match its typed locator");
                    }
                    if (query.kind() == ResourceAuthoringQuery.Kind.CREATE) {
                        CanonicalPayload<Map<String, Object>> stored = canonical(adapter.serialize(value));
                        if (!stored.checksum().equals(query.payload().checksum())) {
                            String field = changedAuthoringField(query.payload().value(), stored.value());
                            throw new IllegalArgumentException("Create document field " + field + " is not preserved by this resource's serializer. Use the resource schema template and keep folder placement in the plan path");
                        }
                    }
                    FlowOperationResult<?> validation = registry.validate(query.resource().resourceType().value(), value);
                    invalid = !validation.success();
                    if (!validation.details().isEmpty()) {
                        result.put("validation", validation.details());
                        Object reported = validation.details().get("diagnostics");
                        if (reported instanceof List<?> entries) {
                            for (Object entry : entries.stream().limit(50).toList()) {
                                if (entry instanceof Map<?, ?> diagnostic) {
                                    Map<String, Object> item = new LinkedHashMap<>();
                                    for (String field : List.of("stage", "severity", "code", "message", "remediation", "nodeId", "pinId", "elementId")) {
                                        if (diagnostic.get(field) instanceof String text) item.put(field, boundedAuthoringText(text));
                                    }
                                    if (!item.isEmpty()) diagnostics.add(Map.copyOf(item));
                                }
                            }
                        }
                    }
                    if (!validation.success() && diagnostics.isEmpty()) diagnostics.add(Map.of("code",
                        validation.errorCode().isBlank() ? "RESOURCE.INVALID_PAYLOAD" : validation.errorCode(),
                        "message", boundedAuthoringText(validation.message())));
                }
            } catch (CoreGraphMutationValidationException failure) {
                invalid = true;
                diagnostics.addAll(GraphAuthoringDiagnostics.project(failure.diagnostics()));
            } catch (IllegalArgumentException failure) {
                invalid = true;
                diagnostics.add(Map.of("code", "RESOURCE.INVALID_PAYLOAD", "message", boundedAuthoringText(failure.getMessage())));
            }
        }
        result.put("status", conflict ? "conflict" : invalid ? "invalid" : "valid");
        result.put("valid", !invalid);
        result.put("diagnostics", List.copyOf(diagnostics));
        return Map.copyOf(result);
    }

    private String changedAuthoringField(Map<String, Object> requested, Map<String, Object> stored) {
        for (String key : requested.keySet()) if (!stored.containsKey(key)) return "$." + key;
        for (String key : stored.keySet()) if (!requested.containsKey(key)) return "$." + key;
        for (String key : requested.keySet()) {
            if (!CanonicalJson.canonicalize(requested.get(key)).equals(CanonicalJson.canonicalize(stored.get(key)))) return "$." + key;
        }
        return "$";
    }

    private MutationRow resolveUnadmitted(ConnectionInfo connectionInfo, Session session,
                                          ProtocolEnvelope<Map<String, Object>> envelope,
                                          ResourceAuthoringQuery query, String actor) throws StorageFailure {
        ResourceAuthoringQuery.Resolution resolution = Objects.requireNonNull(query.resolution());
        if (!actor.equals(resolution.clientId()) || !serverId.equals(resolution.catalogKey().serverId())
            || !validProjectMetadataLocator(query.resource()) || resolution.source() != null
                && (!serverId.equals(resolution.source().serverId()) || !PROTOCOL_OWNER.equals(resolution.source().owner())
                    || !validProjectMetadataLocator(resolution.source())
                    || !authorizer.authorize(connectionInfo, session, envelope, new ResourceLoadRequest(resolution.source())))) {
            throw new SecurityException("Original mutation authority is unavailable");
        }
        String proof = CanonicalJson.canonicalize(query.body().values());
        if (!storage.idle()) throw new IllegalStateException("Mutation receipt transaction is already active");
        try {
            storage.begin();
            MutationRow previous = mutation(query.mutationId());
            if (previous != null) {
                if (!sameReplayActor(previous.actorId(), resolution.clientId())
                    || !query.resource().canonicalText().equals(previous.responseResource())
                    || !resolution.operation().name().equals(previous.operation()) || query.expectedRevision() != previous.expectedRevision()
                    || !Objects.equals(resolution.source() == null ? null : resolution.source().canonicalText(), previous.sourceResource())
                    || resolution.activationState() != previous.targetActivationState()
                    || ResourceAuthoringQuery.NO_ADMISSION.equals(previous.errorCode())
                        && (!resolution.fingerprint().canonicalText().equals(previous.fingerprint()) || !proof.equals(previous.preconditionHash()))) {
                    throw new SecurityException("Original mutation identity differs");
                }
                storage.commit();
                return previous;
            }
            if (mutationAdmissionClosed || recoveryBlocked || catalogSettlementPending || persistenceState != PersistenceState.OPEN
                || !authorityEpoch.acceptsTyped(envelope.authorityEpoch())
                || !actor.equals(ProtocolRequestAuthority.trustedClientId(connectionInfo, session))) {
                throw new IllegalStateException("Mutation receipt authority is unavailable");
            }
            long now = Instant.now().toEpochMilli();
            MutationRow rejected = new MutationRow(query.mutationId(), resolution.clientId(), resolution.fingerprint().canonicalText(), resolution.operation().name(),
                query.resource().canonicalText(), query.resource().canonicalText(),
                resolution.source() == null ? null : resolution.source().canonicalText(), query.resource().canonicalText(),
                resolution.activationState(), query.expectedRevision(), proof, Status.REJECTED, 0L, query.mutationId().toString(),
                "", false, null, null, 0L, ResourceAuthoringQuery.NO_ADMISSION,
                "Original Resource Change Was Not Admitted. Its Request Is Closed", now, now);
            writeMutation(rejected, false);
            if (!authorityEpoch.acceptsTyped(envelope.authorityEpoch())
                || !actor.equals(ProtocolRequestAuthority.trustedClientId(connectionInfo, session))) {
                throw new IllegalStateException("Mutation receipt authority changed");
            }
            storage.commit();
            return rejected;
        } catch (StorageFailure | RuntimeException failure) {
            rollback();
            throw failure;
        } finally {
            endTransaction();
        }
    }

    private boolean matchesNoAdmission(MutationRow row, ProtocolEnvelope<Map<String, Object>> original, String actor) {
        ResourceAuthoringQuery proof = ResourceAuthoringQuery.decode(new ProtocolBody.ControlRequest("resolve", payload(CanonicalJson.parse(row.preconditionHash()))));
        ResourceAuthoringQuery.Resolution resolution = proof.resolution();
        return row.status() == Status.REJECTED && row.actorId().equals(actor) && resolution.clientId().equals(actor)
            && proof.resource().equals(original.resource()) && proof.mutationId().equals(original.mutationId())
            && proof.expectedRevision() == original.revision() && row.fingerprint().equals(resolution.fingerprint().canonicalText())
            && resolution.equals(ResourceAuthoringQuery.Resolution.from(original, actor, resolution.catalogKey().canonicalText()));
    }

    @Override
    public boolean durable() {
        return durableCapability;
    }

    private void publishDurability() {
        durableCapability = !catalogSettlementPending && !recoveryBlocked && persistenceState == PersistenceState.OPEN;
    }

    @Override
    public boolean supports(ResourceOperation operation) {
        ServerResourceLocator resource = operationResource(operation);
        if (operation instanceof ResourceRenameRequest) {
            return registry.supportsResourceRename(resource);
        }
        if (isCoreResource(resource)) {
            return operation.kind() == ResourceOperationKind.CREATE || operation.kind() == ResourceOperationKind.SAVE
                || operation.kind() == ResourceOperationKind.DELETE || operation.kind() == ResourceOperationKind.DUPLICATE
                || operation.kind() == ResourceOperationKind.ACTIVATE;
        }
        return operation instanceof ResourceCreateRequest<?> || operation instanceof ResourceSaveRequest<?>
            || operation instanceof ResourceDeleteRequest || operation instanceof ResourceDuplicateRequest
            || operation instanceof ResourceActivateRequest;
    }

    @Override
    public boolean supportsActivation() {
        return true;
    }

    @Override
    public synchronized boolean authoritativeReads() {
        if (catalogSettlementPending || recoveryBlocked || persistenceState != PersistenceState.OPEN || storage == null) {
            return false;
        }
        try {
            return !storage.isClosed() && storage.available();
        } catch (StorageFailure exception) {
            return false;
        }
    }

    @Override
    public synchronized boolean authoritativeCoreReads() {
        return authoritativeReads() && coreReadAuthorityReady && coreAuthority.available();
    }

    @Override
    public synchronized boolean allowLegacyReads() {
        return false;
    }

    @Override
    public synchronized ResourceDocument<Map<String, Object>> load(ServerResourceLocator resource) {
        long started = TemporaryLifecycleDiagnostics.start();
        if (resource == null || !serverId.equals(resource.serverId()) || !ownsType(resource.type())) {
            TemporaryLifecycleDiagnostics.event("authority_load", started,
                TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId,
                    resource == null ? null : resource.canonicalText(), null, null, null, null, authorityEpoch.current(), null),
                    "outcome", "rejected"));
            return null;
        }
        requireReadable();
        ServerResourceLocator canonical = canonicalResource(resource);
        if (isCoreResource(canonical)) {
            requireCoreReadable();
        }
        ResourceDocument<Map<String, Object>> document = isCoreResource(canonical)
            ? document(synchronizeCore(canonical)) : document(synchronize(canonical));
        TemporaryLifecycleDiagnostics.event("authority_load", started,
            TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, canonical.canonicalText(),
                document == null ? null : document.mutationId(), null, null, document == null ? null : document.revision(),
                authorityEpoch.current(), null), "outcome", document == null ? "missing" : "loaded"));
        return document;
    }

    @Override
    public synchronized List<ResourceDocument<Map<String, Object>>> list(ServerId requestedServerId,
                                                                           ContractRef<ResourceTypeId> type,
                                                                           String search) {
        long started = TemporaryLifecycleDiagnostics.start();
        if (requestedServerId == null || !serverId.equals(requestedServerId) || !ownsType(type)) {
            TemporaryLifecycleDiagnostics.event("authority_list", started,
                TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId,
                    type == null ? null : type.id().value(), null, null, null, null, authorityEpoch.current(), null),
                    "outcome", "rejected", "count", 0));
            return List.of();
        }
        requireReadable();
        ServerResourceLocator probe = new ServerResourceLocator(serverId, type, "protocol-read");
        if (isCoreResource(probe)) {
            requireCoreReadable();
            List<ResourceDocument<Map<String, Object>>> result = listCore(type, search);
            TemporaryLifecycleDiagnostics.event("authority_list", started,
                TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, type.id().value(), null,
                    null, null, null, authorityEpoch.current(), null), "outcome", "listed", "count", result.size()));
            return result;
        }
        FlowResourceAdapter<Object> adapter = adapter(probe);
        if (adapter == null || (!adapter.supportedOperations().contains("discover") && !adapter.supportedOperations().contains("query"))) {
            TemporaryLifecycleDiagnostics.event("authority_list", started,
                TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, type.id().value(), null,
                    null, null, null, authorityEpoch.current(), null), "outcome", "unsupported", "count", 0));
            return List.of();
        }
        String normalizedSearch = search == null ? "" : search.strip().toLowerCase(Locale.ROOT);
        List<String> ids = adapter.listIds().stream()
            .filter(id -> id != null && (normalizedSearch.isBlank() || id.toLowerCase(Locale.ROOT).contains(normalizedSearch)))
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
        List<ResourceDocument<Map<String, Object>>> documents = new ArrayList<>();
        for (String id : ids) {
            State state = synchronize(new ServerResourceLocator(serverId, type, id));
            if (state != null && !state.deleted()) {
                documents.add(document(state));
            }
        }
        List<ResourceDocument<Map<String, Object>>> result = List.copyOf(documents);
        TemporaryLifecycleDiagnostics.event("authority_list", started,
            TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, type.id().value(), null,
                null, null, null, authorityEpoch.current(), null), "outcome", "listed", "count", result.size()));
        return result;
    }

    private List<ResourceDocument<Map<String, Object>>> listCore(ContractRef<ResourceTypeId> type, String search) {
        if (!coreAuthority.available()) {
            throw new IllegalStateException(CoreGraphResourceAuthority.UNAVAILABLE_MESSAGE);
        }
        String normalizedSearch = search == null ? "" : search.strip().toLowerCase(Locale.ROOT);
        Map<String, ServerResourceLocator> resources = new LinkedHashMap<>();
        for (CoreGraphResourceAuthority.CoreGraphResourceState state : coreAuthority.list(type.id().value())) {
            ServerResourceLocator resource = state.resource();
            if (!serverId.equals(resource.serverId()) || !type.equals(resource.type()) || !isCoreResource(resource)) {
                throw new IllegalStateException("Core graph list returned a resource outside its requested authority");
            }
            if (resources.putIfAbsent(resource.id(), resource) != null) {
                throw new IllegalStateException("Core graph list returned a duplicate resource ID: " + resource.id());
            }
        }
        return resources.values().stream()
            .filter(resource -> normalizedSearch.isBlank() || resource.id().toLowerCase(Locale.ROOT).contains(normalizedSearch))
            .sorted(Comparator.comparing(ServerResourceLocator::id, String.CASE_INSENSITIVE_ORDER))
            .map(this::synchronizeCore)
            .filter(Objects::nonNull)
            .filter(state -> !state.deleted())
            .map(this::document)
            .toList();
    }

    @Override
    public String unsupportedOperationReason(ResourceOperation operation) {
        if (operation == null) {
            return "The durable resource authority requires a typed resource operation";
        }
        return switch (operation.kind()) {
            case RENAME -> "Resource adapters do not expose a durable presentation rename transaction";
            case MOVE -> "Resource adapters do not expose a durable presentation move transaction";
            case SUBSCRIBE -> "The protocol authority does not expose a session-bound durable resource subscription";
            default -> "The durable resource authority does not expose this resource operation";
        };
    }

    public synchronized Path databasePath() {
        return databasePath;
    }

    @Override
    public synchronized void close() {
        if (persistenceState == PersistenceState.CLOSED) {
            return;
        }
        invalidateNetworkCore();
        projectMetadataCache = null;

        corePublications.clear();
        coreValues.clear();
        usageIndex = null;
        usageStorage = null;
        coreValueBytes = 0L;
        genericPublications.clear();
        genericReceipts.clear();
        statePayloads.clear();
        receiptPayloads.clear();
        if (storage == null) {
            persistenceState = PersistenceState.CLOSED;
            publishDurability();
            return;
        }
        RuntimeException failure = null;
        try {
            flushPersistence();
        } catch (IOException | RuntimeException exception) {
            failure = exception instanceof RuntimeException runtime ? runtime : new IllegalStateException(exception);
        }
        try {
            storage.close();
        } catch (StorageFailure exception) {
            if (failure == null) {
                failure = new IllegalStateException("Failed To Close Durable Resource Mutation Authority", exception);
            } else {
                failure.addSuppressed(exception);
            }
        } finally {
            projectMetadataCache = null;
            coreReadAuthorityReady = false;
            persistenceState = PersistenceState.CLOSED;
            publishDurability();
        }
        if (failure != null) {
            throw failure;
        }
    }

    synchronized void flushPersistence() throws IOException {
        requireStorage();
        try {
            if (!storage.idle()) {
                throw new IOException("Resource mutation transaction is still active");
            }
            AtomicFiles.force(databasePath);
            StorageSafety.forceDirectory(databasePath.getParent());
        } catch (StorageFailure exception) {
            throw new IOException("Failed To Flush Resource Mutation Authority", exception);
        }
    }

    synchronized void closeMutationAdmission() {
        mutationAdmissionClosed = true;
        if (persistenceState == PersistenceState.OPEN) {
            persistenceState = PersistenceState.ADMISSION_CLOSED;
            publishDurability();
        }
    }

    synchronized void quiescePersistence() throws IOException {
        if (persistenceState == PersistenceState.CLOSED) {
            throw new IOException("Resource mutation authority is closed");
        }
        if (persistenceState == PersistenceState.QUIESCED) {
            return;
        }
        flushPersistence();
        invalidateNetworkCore();
        coreReadAuthorityReady = false;
        persistenceState = PersistenceState.QUIESCED;
        publishDurability();
    }

    synchronized void resumePersistence() throws IOException {
        if (persistenceState == PersistenceState.CLOSED) {
            throw new IOException("Resource mutation authority is closed");
        }
        if (catalogRecoveryRequired) {
            try {
                restoreCommittedCoreTransitionHighWater();
                recoverCommittedAggregateCreates();
                if (recoveryBlocked) {
                    throw new IOException("Aggregate create publication recovery is blocked");
                }
                Set<ServerResourceLocator> blockedTransitions = recoverCommittedCoreTransitions();
                recoverPending(blockedTransitions);
                recoverCommittedCoreTransitions();
                if (recoveryBlocked) {
                    throw new IOException("Resource mutation recovery is blocked: " + recoveryReason);
                }

                if (!catalogSettlementPending) {
                    migrateCompatibleCoreCatalogBindings();
                    evolveCoreCatalogBindings();
                }
                recoverCoreRevisionSkews();
                reconcileProjectMetadataState();
                recoverCommittedCoreTransitions();

                catalogRecoveryRequired = false;
            } catch (StorageFailure | IOException | RuntimeException exception) {
                throw new IOException("Resource mutation catalog recovery after rebind failed", exception);
            }
        }
        healthCheckPersistence();

        coreReadAuthorityReady = !catalogSettlementPending && establishCoreReadAuthority();
        if (!catalogSettlementPending && !coreReadAuthorityReady && coreAuthority.available()) {
            throw new IOException("Core resource authority is not ready");
        }
        persistenceState = mutationAdmissionClosed ? PersistenceState.ADMISSION_CLOSED : PersistenceState.OPEN;
        publishDurability();
    }

    synchronized void rebindPersistence(Path activeRoot) throws IOException {
        if (persistenceState != PersistenceState.QUIESCED) {
            throw new IOException("Resource Mutation Authority Must Be Paused Before Binding");
        }
        Path root = MigrationPaths.requireDirectory(activeRoot, "dataRoot");
        if (!scopeRoot.equals(root)) {
            throw new IOException("Resource Mutation Authority Uses A Fixed Data Folder");
        }
        healthCheckPersistence();
    }

    synchronized void healthCheckPersistence() throws IOException {
        requireStorage();
        MigrationPaths.requireDirectory(databasePath.getParent(), "resource mutation authority root");
        MigrationPaths.requireNoSymlinkTraversal(activeScopeRoot, databasePath);
        requireRegularFile(databasePath);
        if (!Files.isRegularFile(databasePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Resource mutation authority file is missing");
        }
        if (recoveryBlocked) {
            throw new IOException("Resource mutation recovery is blocked: " + recoveryReason);
        }
    }

    synchronized boolean isQuiesced() {
        return persistenceState == PersistenceState.QUIESCED;
    }

    public synchronized Path rebindScope() {
        return scopeRoot;
    }

    private void requireStorage() throws IOException {
        if (storage == null || persistenceState == PersistenceState.CLOSED) {
            throw new IOException("Resource mutation authority is closed");
        }
        try {
            if (!storage.available()) {
                throw new IOException("Resource mutation authority storage is closed");
            }
        } catch (StorageFailure exception) {
            throw new IOException("Failed To Inspect Resource Mutation Authority", exception);
        }
    }

    private void requireReadable() {
        if (catalogSettlementPending) {
            throw new IllegalStateException("Resource catalog startup is not settled");
        }
        if (recoveryBlocked) {
            throw new IllegalStateException("Resource mutation recovery is blocked: " + recoveryReason);
        }
        if (persistenceState != PersistenceState.OPEN) {
            throw new IllegalStateException(persistenceState == PersistenceState.CLOSED
                ? "Resource mutation authority is closed" : "Resource mutation authority is quiesced");
        }
        if (storage == null) {
            throw new IllegalStateException("Resource mutation authority is unavailable");
        }
        try {
            if (storage.isClosed() || !storage.available()) {
                throw new IllegalStateException("Resource mutation authority storage is unavailable");
            }
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Check Resource Mutation Authority", exception);
        }
    }

    private void requireCoreReadable() {
        if (!coreReadAuthorityReady || !coreAuthority.available()) {
            throw new IllegalStateException("Core resource authority is not ready");
        }
    }

    private boolean establishCoreReadAuthority() throws IOException {
        requireStorage();
        return coreAuthority.available();
    }

    Optional<Boolean> tryReplaceCatalog(BooleanSupplier replacement) {
        if (!catalogMutationFence.tryLock()) {
            return Optional.empty();
        }
        try {
            return Optional.of(replacement.getAsBoolean());
        } finally {
            catalogMutationFence.unlock();
        }
    }

    public synchronized void settleCatalogBinding(CatalogBinding expected) {
        Objects.requireNonNull(expected, "Final catalog binding is required");
        try {
            requireStorage();
            if (recoveryBlocked || persistenceState != PersistenceState.OPEN
                || !expected.equals(coreAuthority.activeCatalogBinding().orElse(null))) {
                throw new IllegalStateException("Final catalog authority is unavailable or changed");
            }
            coreReadAuthorityReady = false;
            catalogSettlementPending = true;
            publishDurability();
            recoverCommittedAggregateCreates();
            if (recoveryBlocked) {
                throw new IllegalStateException("Final aggregate create publication recovery is blocked");
            }
            Set<ServerResourceLocator> blockedTransitions = recoverCommittedCoreTransitions();
            recoverPending(blockedTransitions);
            recoverCommittedCoreTransitions();
            if (recoveryBlocked) {
                throw new IllegalStateException("Final catalog recovery is blocked");
            }
            if (!storage.read().startupPending.isEmpty()) {
                throw new IllegalStateException("Startup adoption publication is awaiting retry before catalog settlement");
            }
            migrateCompatibleCoreCatalogBindings();
            evolveCoreCatalogBindings();
            Set<ServerResourceLocator> storedResources = new LinkedHashSet<>();
            for (State state : storage.read().states.values()) {
                if (!state.deleted() && state.corePayloadKind() != null && isCoreResource(state.resource())) {
                    storedResources.add(state.resource());
                }
            }
            for (String type : CORE_RESOURCE_TYPES.stream().sorted().toList()) {
                for (CoreGraphResourceAuthority.CoreGraphResourceState listed : coreAuthority.list(type)) {
                    if (listed.deleted()) {
                        continue;
                    }
                    CoreState current = synchronizeCore(listed.resource());
                    MutationRow receipt = current == null ? null : mutation(current.mutationId());
                    if (current == null || !sameCoreState(current, coreState(listed.envelope()))) {
                        throw new IllegalStateException("A live Core resource does not match durable mutation state: "
                            + listed.resource().canonicalText());
                    }
                    CatalogBinding bound = CoreCatalogCompatibilityRebind.graph(current.decoded()).catalogBinding();
                    if (!expected.equals(bound)) {
                        throw new IllegalStateException("A live Core resource is not bound to the final catalog: "
                            + listed.resource().canonicalText() + " expected " + expected.canonicalText()
                            + " bound " + bound.canonicalText());
                    }
                    if (!provenCoreCatalogSource(current, receipt)) {
                        throw new IllegalStateException("A live Core resource does not prove the final catalog binding: "
                            + listed.resource().canonicalText());
                    }
                    try {
                        coreAuthority.validateCatalogBinding(listed.resource(), current.decoded());
                    } catch (CoreGraphMutationValidationException failure) {
                        if (!failure.diagnostics().stream().allMatch(diagnostic -> "GRAPH.LOOP_CYCLE".equals(diagnostic.code()))) throw failure;
                        Log.warn("Committed graph is unavailable for execution: " + listed.resource().canonicalText()
                            + ": " + failure.actionableMessage());
                    }
                    storedResources.remove(listed.resource());
                }
            }
            if (!storedResources.isEmpty()) {
                throw new IllegalStateException("Stored Core resource heads are missing from final catalog inventory");
            }
            if (recoveryBlocked || !expected.equals(coreAuthority.activeCatalogBinding().orElse(null))
                || !establishCoreReadAuthority()) {
                throw new IllegalStateException("Final Core catalog authority did not settle");
            }
            coreReadAuthorityReady = true;
            catalogSettlementPending = false;
            publishDurability();
        } catch (StorageFailure | IOException failure) {
            throw new IllegalStateException("Failed To Settle Final Core Catalog Authority", failure);
        }
    }

    public enum CatalogStartup {
        IMMEDIATE,
        DEFERRED
    }

    public static void migrateLegacy(Path root) throws IOException {
        Path runtime = root.resolve("runtime");
        Path database = runtime.resolve("resource-mutations.db");
        Path target = runtime.resolve("resource-mutations.json");
        LegacySqliteDatabase.migrate(database, connection -> {
            ServerId serverId = ServerIdentityStore.open(root.resolve(ServerIdentityStore.FILE_NAME)).serverId();
            MigrationPaths.requireNoSymlinkTraversal(root, target);
            requireRegularFile(target);
            AuthorityCodec codec = new AuthorityCodec(serverId);
            AuthorityState state;
            try {
                state = LegacyAuthority.read(connection, serverId);
            } catch (IllegalArgumentException | ArithmeticException exception) {
                throw new IOException("Legacy Resource Mutation Authority Contains Invalid Data", exception);
            }
            byte[] bytes = codec.write(state);
            codec.read(bytes, new HashMap<>());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!Arrays.equals(bytes, codec.readBytes(target))) {
                    throw new IOException("Resource Mutation Migration Conflicts With Existing File Authority: " + target);
                }
            } else {
                AtomicFiles.writeNew(target, bytes);
            }
        });
    }

    private static Path requireDatabasePath(Path databasePath) {
        Path normalized = MigrationPaths.requirePath(databasePath, "databasePath");
        if (normalized.getFileName() == null || normalized.getParent() == null) {
            throw new IllegalArgumentException("Resource mutation authority path must have a parent and file name");
        }
        String name = normalized.getFileName().toString();
        if (!name.endsWith(".json")) {
            for (Path legacy : List.of(normalized, normalized.resolveSibling(name + "-wal"), normalized.resolveSibling(name + "-shm"))) {
                if (Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Legacy resource mutation database requires explicit offline recovery. "
                        + "Recover pending mutations and undelivered publications before opening the JSON authority. Existing files were preserved: " + legacy);
                }
            }
        }
        return name.endsWith(".json") ? normalized : normalized.resolveSibling(
            name.endsWith(".db") ? name.substring(0, name.length() - 3) + ".json" : name + ".json");
    }

    private static void requireRegularFile(Path databasePath) throws IOException {
        if (Files.exists(databasePath, LinkOption.NOFOLLOW_LINKS)
            && (Files.isSymbolicLink(databasePath) || !Files.isRegularFile(databasePath, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Resource mutation authority must be a regular non-symbolic-link file: " + databasePath);
        }
    }

    private static void closeQuietly(AuthorityFile storage) {
        if (storage == null) {
            return;
        }
        try {
            storage.close();
        } catch (StorageFailure ignored) {
        }
    }

    private void reconcileStartupAdoptions(AssetTransactionCoordinator coordinator) throws IOException, StorageFailure {
        if (coordinator == null) return;
        long generation = coordinator.committedSequence();
        long epoch = authorityEpoch.current();
        List<StartupAdoption> proofs = coordinator.startupAdoptions();
        Map<ServerResourceLocator, List<AdoptionStep>> chains = new LinkedHashMap<>();
        long previousSequence = 0L;
        for (StartupAdoption proof : proofs) {
            if (proof.rootSequence() <= previousSequence || proof.rootSequence() > generation) {
                throw new IOException("Startup adoption proof sequence is invalid");
            }
            previousSequence = proof.rootSequence();
            for (Map.Entry<AssetTransactionCoordinator.AssetKey, AdoptionChange> entry : proof.assets().entrySet()) {
                String type = entry.getKey().type();
                if (!CORE_RESOURCE_TYPES.contains(type) && registry.get(type) == null) continue;
                ServerResourceLocator resource = canonicalResource(new ServerResourceLocator(serverId,
                    ContractRef.of(PROTOCOL_OWNER, new ResourceTypeId(type)), entry.getKey().id()));
                chains.computeIfAbsent(resource, ignored -> new ArrayList<>())
                    .add(new AdoptionStep(proof.rootSequence(), entry.getValue()));
            }
        }
        collectSharedAdoptions(chains);
        Map<ServerResourceLocator, StartupPlan> plans = new LinkedHashMap<>();
        Map<UUID, MutationRow> applied = new LinkedHashMap<>();
        for (Map.Entry<ServerResourceLocator, List<AdoptionStep>> entry : chains.entrySet()) {
            ServerResourceLocator resource = entry.getKey();
            State before = state(resource);
            State current = startupCurrent(resource, before);
            if (current == null || sameResourceState(before, current)) continue;
            List<AdoptionStep> chain = entry.getValue();
            AdoptionStamp finalStamp = chain.getLast().change().after();
            if (!matchesAdoption(current, finalStamp)) continue;
            if (!isProjectMetadata(resource)) {
                AssetTransactionCoordinator.CommittedAsset asset = coordinator.committedAsset(
                    new AssetTransactionCoordinator.AssetKey(resource.resourceType().value(), resource.id())).orElse(null);
                if (asset == null || !asset.state().equals(finalStamp.state()) || !asset.mutationId().equals(finalStamp.mutationId())) {
                    throw new IOException("Startup adoption proof no longer matches the asset authority");
                }
            }
            int start = chain.size() - 1;
            while (start > 0 && !matchesAdoption(before, chain.get(start).change().before())
                && chain.get(start - 1).change().after().equals(chain.get(start).change().before())) start--;
            AdoptionChange firstChange = chain.get(start).change();
            if (!matchesAdoption(before, firstChange.before())
                && !matchesLegacyCoreRepresentation(before, current, firstChange)) {
                AdoptionStamp baseline = firstChange.before();
                MutationRow pending = startupAppliedPending(resource, before, baseline);
                if (pending == null && before != null) {
                    long successor = worldGenSuccessor(before, baseline.state(), baseline.mutationId());
                    if (successor == 0L || successor >= chain.get(start).rootSequence()) {
                        throw new IOException("Startup adoption does not extend the saved protocol resource head: " + resource.canonicalText());
                    }
                }
                if (pending != null) applied.put(pending.mutationId(), pending);
            }
            for (int index = start + 1; index < chain.size(); index++) {
                if (!chain.get(index - 1).change().after().equals(chain.get(index).change().before())) {
                    throw new IOException("Startup adoption resource chain is incomplete");
                }
            }
            CoreResourceMutationTransition transition = isCoreResource(resource)
                ? startupCoreTransition(current) : null;
            plans.put(resource, new StartupPlan(before, current, List.copyOf(chain.subList(start, chain.size())), transition));
        }
        if (coordinator.committedSequence() != generation || authorityEpoch.current() != epoch) {
            throw new IOException("Startup adoption authority changed during admission");
        }
        if (plans.isEmpty()) return;
        Map<UUID, AggregateReceipt> aggregateProofs = new LinkedHashMap<>();
        for (MutationRow row : applied.values()) {
            AssetTransactionCoordinator.MutationView receipt = coordinator.mutation(row.mutationId())
                .orElseThrow(() -> new IOException("An applied pending mutation requires its original coordinator receipt"));
            StartupPlan primary = plans.get(locator(row.responseResource()));
            ServerResourceLocator resource = locator(row.responseResource());
            AssetTransactionCoordinator.AssetKey key = new AssetTransactionCoordinator.AssetKey(resource.resourceType().value(), resource.id());
            AssetTransactionCoordinator.ExpectedState original = receipt.result().states().get(key);
            if (primary == null) {
                AssetTransactionCoordinator.CommittedAsset current = coordinator.committedAsset(key).orElse(null);
                if (current == null || !current.state().equals(original)
                    || !row.mutationId().equals(current.mutationId().uuid().orElse(null))
                    || !sameResourceState(startupPendingState(row), startupCurrent(resource, state(resource)))) {
                    throw new IOException("Pending mutation application is not proven by the coordinator receipt");
                }
            } else if (!primary.chain().getFirst().change().before().state().equals(original)) {
                throw new IOException("Pending mutation application is not proven by the coordinator receipt");
            }
            StartupPlan metadataProof = plans.get(projectMetadataResource());
            if (metadataProof != null) {
                AdoptionStamp stamp = metadataProof.chain().getFirst().change().before();
                if (stamp.mutationId() != null && row.mutationId().equals(stamp.mutationId().uuid().orElse(null))) {
                    CanonicalPayload<Map<String, Object>> originalMetadata = canonicalMutationPayload(projectMetadataResource(),
                        payload(gson.fromJson(receipt.projectAfter().serializedJson(), Map.class)));
                    if (!originalMetadata.checksum().canonicalText().equals(stamp.payloadHash())) {
                        throw new IOException("Pending metadata outcome differs from its coordinator receipt");
                    }
                }
            }
            AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
            if (aggregate != null) {
                StartupPlan metadata = plans.get(projectMetadataResource());
                State actualMetadata = metadata == null ? startupCurrent(projectMetadataResource(), state(projectMetadataResource())) : null;
                AdoptionStamp stamp = metadata == null ? null : metadata.chain().getFirst().change().before();
                CanonicalPayload<Map<String, Object>> payload = canonicalMutationPayload(projectMetadataResource(),
                    payload(gson.fromJson(receipt.projectAfter().serializedJson(), Map.class)));
                long revision = stamp == null ? actualMetadata == null ? 0L : actualMetadata.revision() : stamp.state().revision();
                UUID mutationId = stamp == null ? actualMetadata == null ? null : actualMetadata.mutationId()
                    : stamp.mutationId() == null ? null : stamp.mutationId().uuid().orElse(null);
                String hash = stamp == null ? actualMetadata == null ? null : actualMetadata.payloadHash() : stamp.payloadHash();
                if (revision < 1L || !row.mutationId().equals(mutationId) || !payload.checksum().canonicalText().equals(hash)) {
                    throw new IOException("Pending aggregate metadata application is not proven by startup adoption");
                }
                State originalMetadata = new State(projectMetadataResource(), revision, row.mutationId(), hash,
                    false, canonicalInput(payload), ResourceActivationState.ACTIVE);
                aggregateProofs.put(row.mutationId(), new AggregateReceipt(row.mutationId(), aggregate.presentation(),
                    projectMetadataResource(), originalMetadata, aggregate.renameName()));
            }
        }
        storage.begin();
        try {
            for (MutationRow row : List.copyOf(storage.read().pending)) {
                List<FlowResourceKey> keys = mutationKeys(command(row));
                boolean affected = keys.stream().anyMatch(key -> plans.keySet().stream()
                    .anyMatch(resource -> resource.resourceType().value().equals(key.type()) && resource.id().equals(key.id())));
                if (!affected) continue;
                if (applied.containsKey(row.mutationId())) {
                    long sequence = Math.addExact(storage.read().mutationSequence, 1L);
                    writeMutation(startupTerminal(row, Status.APPLIED, sequence, "", ""), true);
                    AggregateReceipt aggregate = aggregateProofs.get(row.mutationId());
                    if (aggregate != null) {
                        writeAggregateReceipt(aggregate);
                        if (!plans.containsKey(projectMetadataResource())) writeState(aggregate.metadata());
                    }
                    if (!plans.containsKey(locator(row.responseResource()))) writeState(startupPendingState(row));
                    if (isCoreResource(locator(row.responseResource()))) {
                        State original = startupPendingState(row);
                        CoreState core = original.deleted() ? coreState(original)
                            : coreState(coreBoundary.decodeText(row.resultPayload(), original.resource()));
                        writeCoreTransitionOutbox(row.mutationId(), coreTransition(core, row.actorId()));
                    } else {
                        storage.update(candidate -> candidate.genericPending.add(row.mutationId()));
                    }
                } else {
                    if (plans.keySet().stream().anyMatch(resource -> ReSyncResourceCatalog.WORLDGEN.equals(resource.resourceType().value())
                        && keys.contains(new FlowResourceKey(resource.resourceType().value(), resource.id())))
                        && coordinator.mutation(row.mutationId()).isPresent()) {
                        throw new IOException("A pending WorldGen mutation already has a coordinator receipt: " + row.mutationId());
                    }
                    writeMutation(startupTerminal(row, Status.REJECTED, 0L,
                        ProtocolRejectionCode.RESOURCE_REVISION_CONFLICT.legacyValue(),
                        "Resource Changed At Startup. Reload Before Retrying"), true);
                }
            }
            for (Map.Entry<ServerResourceLocator, StartupPlan> entry : plans.entrySet()) {
                StartupPlan plan = entry.getValue();
                CoreTransitionProof publication = plan.transition() == null ? null : new CoreTransitionProof(
                    plan.transition().canonicalEnvelope(), plan.transition().checkpoint().canonicalEnvelopeHash().canonicalText(), false);
                writeAdoptedHead(plan.before(), plan.after(), plan.chain().getFirst().change().before().state().revision(),
                    plan.chain().getLast().rootSequence(), publication);
            }
            if (coordinator.committedSequence() != generation || authorityEpoch.current() != epoch) {
                throw new IOException("Startup adoption authority changed before commit");
            }
            storage.commit();
        } catch (IOException | StorageFailure | RuntimeException failure) {
            rollback();
            throw failure;
        } finally {
            endTransaction();
        }
    }

    private StartupSettlement writeAdoptedHead(State before, State after, long coveredRevision, long rootSequence,
                                               CoreTransitionProof publication) throws StorageFailure {
        AuthorityState candidate = storage.read();
        Set<UUID> covered = new LinkedHashSet<>();
        StartupSettlement previous = candidate.startup.get(after.resource());
        if (previous != null) covered.addAll(previous.covered());
        for (MutationRow row : candidate.mutations.values()) {
            if (row.status() == Status.APPLIED && row.sequence() > 0L
                && after.resource().canonicalText().equals(row.responseResource())
                && row.resultRevision() <= coveredRevision) covered.add(row.mutationId());
        }
        long sequence = Math.addExact(candidate.mutationSequence, 1L);
        StartupSettlement settlement = new StartupSettlement(before, after, sequence, rootSequence,
            Set.copyOf(covered), publication, false);
        writeState(after);
        storage.update(value -> {
            value.startup.put(after.resource(), settlement);
            value.mutationSequence = sequence;
        });
        return settlement;
    }

    private void collectSharedAdoptions(Map<ServerResourceLocator, List<AdoptionStep>> chains) throws IOException {
        Map<AssetKey, String> shared;
        try {
            shared = NetworkResourceManifestStore.sharedPayloads(activeScopeRoot);
        } catch (IOException | RuntimeException failure) {
            Log.warn("ReSync shared resource recovery evidence is unavailable: " + failure.getMessage());
            return;
        }
        if (shared.isEmpty()) return;
        State metadata = state(projectMetadataResource());
        FlowResourceAdapter<Object> metadataAdapter = adapter(projectMetadataResource());
        boolean metadataChanged = metadata != null && metadataAdapter != null && !hasPendingMutation(metadata.resource())
            && !matchesStamp(metadata, readStamp(metadata.resource(), metadataAdapter));
        for (var entry : shared.entrySet()) {
            AssetKey key = entry.getKey();
            if (ReSyncResourceCatalog.byType(key.type()) == null || CORE_RESOURCE_TYPES.contains(key.type())
                || PROJECT_METADATA_TYPE.equals(key.type()) || !registry.hasAuthoritativeAdapter(PROTOCOL_OWNER.canonicalText(), key.type())) continue;
            var asset = coordinator.committedAsset(key).orElse(null);
            if (asset == null || (asset.state() instanceof Deleted) != entry.getValue().isEmpty()) continue;
            UUID id = asset.mutationId().uuid().orElse(null);
            if (id == null || mutation(id) != null) continue;
            ServerResourceLocator resource;
            try {
                resource = new ServerResourceLocator(serverId, ContractRef.of(PROTOCOL_OWNER, ResourceTypeId.of(key.type())), key.id());
            } catch (IllegalArgumentException unsupported) {
                continue;
            }
            FlowResourceAdapter<Object> adapter = adapter(resource);
            if (adapter == null || !adapter.supportsNetworkSync() || !adapter.supportsAuthoritativeMutationIdentity()
                || hasPendingMutation(resource)) continue;
            State before = state(resource);
            boolean coupled = metadataChanged && !metadata.mutationId().equals(id);
            if (!coupled && (before == null || before.revision() >= asset.state().revision())) continue;
            MutationView receipt = coordinator.mutation(id).orElse(null);
            if (receipt == null || !asset.state().equals(receipt.result().states().get(key))) continue;
            JsonObject scope = receipt.intent().getAsJsonObject("scope");
            if (scope == null || !scope.has("resourceSemantics") || !scope.getAsJsonObject("resourceSemantics").has(key.canonical())) continue;
            JsonObject semantic = JsonAssetStore.semanticIntent(receipt, key);
            boolean deleted = asset.state() instanceof Deleted;
            if (!key.type().equals(string(semantic, "type")) || !(deleted ? "delete" : "save").equals(string(semantic, "operation"))
                || !deleted && (!key.id().equals(string(semantic, "id")) || !entry.getValue().equals(string(semantic, "payloadHash")))) continue;
            State current = startupCurrent(resource, before);
            if (current == null || !current.mutationId().equals(id) || current.revision() != asset.state().revision()
                || current.deleted() != deleted || !deleted && !entry.getValue().equals(StorageSafety.sha256(current.payload()))) continue;
            if (before != null && !sameResourceState(before, current)) {
                if (verifiedSuccessor(before, asset.state(), asset.mutationId()) == 0L) continue;
                addSharedAdoption(chains, before, current, asset.state(), receipt.result().rootSequence());
            }
            if (coupled && receipt.result().states().containsKey(new AssetKey(PROJECT_METADATA_LINEAGE_TYPE, PROJECT_METADATA_LINEAGE_ID))) {
                State after = historicalCoupledProjectMetadataState(resource, id, current.revision());
                if (after != null) addSharedAdoption(chains, metadata, after, new Live(after.revision(), after.payloadHash()), receipt.result().rootSequence());
            }
        }
    }

    private void addSharedAdoption(Map<ServerResourceLocator, List<AdoptionStep>> chains, State before, State after,
                                   ExpectedState head, long sequence) {
        ExpectedState previous = before.deleted() ? new Deleted(before.revision(), before.payloadHash()) : new Live(before.revision(), before.payloadHash());
        AdoptionStamp old = new AdoptionStamp(previous, AssetMutationId.of(before.mutationId()), before.payloadHash());
        AdoptionStamp next = new AdoptionStamp(head, AssetMutationId.of(after.mutationId()), after.payloadHash());
        List<AdoptionStep> chain = chains.computeIfAbsent(after.resource(), ignored -> new ArrayList<>());
        chain.add(new AdoptionStep(sequence, new AdoptionChange(old, next)));
        chain.sort(Comparator.comparingLong(AdoptionStep::rootSequence));
    }

    private long worldGenSuccessor(State before, ExpectedState expectedHead, AssetMutationId headMutation) throws IOException {
        if (coordinator == null || !ReSyncResourceCatalog.WORLDGEN.equals(before.resource().resourceType().value())
            || expectedHead == null || expectedHead.revision() <= before.revision() || headMutation == null) return 0L;
        return verifiedSuccessor(before, expectedHead, headMutation);
    }

    private long verifiedSuccessor(State before, ExpectedState expectedHead, AssetMutationId headMutation) throws IOException {
        AssetKey key = new AssetKey(before.resource().resourceType().value(), before.resource().id());
        MutationView base = coordinator.mutation(before.mutationId()).orElse(null);
        ExpectedState previous = base == null ? null : base.result().states().get(key);
        long baseSequence = base == null ? 0L : base.result().rootSequence();
        if (previous == null) {
            for (StartupAdoption proof : coordinator.startupAdoptions()) {
                AdoptionChange change = proof.assets().get(key);
                if (change != null && matchesAdoption(before, change.after())) {
                    previous = change.after().state();
                    baseSequence = proof.rootSequence();
                }
            }
        }
        if (previous == null || previous.revision() != before.revision() || (previous instanceof Deleted) != before.deleted()) return 0L;
        long baselineSequence = baseSequence;
        List<MutationView> changes = coordinator.retainedMutations().stream()
            .filter(receipt -> receipt.result().rootSequence() > baselineSequence
                && receipt.result().states().containsKey(key))
            .sorted(Comparator.comparingLong(receipt -> receipt.result().rootSequence()))
            .toList();
        for (MutationView receipt : changes) {
            ExpectedState next = receipt.result().states().get(key);
            JsonObject intent = receipt.intent();
            JsonObject delta = null;
            for (JsonElement element : intent.getAsJsonArray("assets")) {
                JsonObject asset = element.getAsJsonObject();
                if (key.canonical().equals(asset.get("key").getAsString())) {
                    delta = asset;
                    break;
                }
            }
            if (delta == null) return 0L;
            String assetOperation = delta.get("operation").getAsString();
            JsonObject baseline = delta.getAsJsonObject("expected");
            if (!previous.kind().equals(baseline.get("kind").getAsString())
                || previous.revision() != baseline.get("revision").getAsLong()
                || !previous.hash().equals(baseline.get("hash").getAsString())) return 0L;
            if (next.equals(previous) && "RELOCATE".equals(assetOperation)) continue;
            if (next.revision() > expectedHead.revision() || next.revision() != Math.addExact(previous.revision(), 1L)
                || mutation(receipt.mutationId()) != null || !(next instanceof Deleted ? "DELETE" : "WRITE").equals(assetOperation)) return 0L;
            JsonObject scope = intent.getAsJsonObject("scope");
            if (scope == null || !scope.has("resourceSemantics")) return 0L;
            String operation = next instanceof Deleted ? "delete" : "save";
            JsonObject semantic = JsonAssetStore.semanticIntent(receipt, key);
            if (!operation.equals(semantic.get("operation").getAsString())
                || !key.type().equals(semantic.get("type").getAsString())
                || ("save".equals(operation) && !key.id().equals(semantic.get("id").getAsString()))) return 0L;
            if (next.equals(expectedHead) && headMutation.value().equals(receipt.mutationId().toString())) {
                return receipt.result().rootSequence();
            }
            previous = next;
        }
        return 0L;
    }

    private boolean matchesAdoption(State state, AdoptionStamp stamp) {
        if (state == null) return stamp.state() instanceof AssetTransactionCoordinator.Missing;
        return !(stamp.state() instanceof AssetTransactionCoordinator.Missing) && stamp.mutationId() != null
            && state.revision() == stamp.state().revision() && state.mutationId().equals(stamp.mutationId().uuid().orElse(null))
            && state.deleted() == (stamp.state() instanceof AssetTransactionCoordinator.Deleted)
            && Objects.equals(isCoreResource(state.resource()) ? state.corePayloadHash() : state.payloadHash(), stamp.payloadHash());
    }

    private boolean matchesLegacyCoreRepresentation(State previous, State current, AdoptionChange change) {
        AdoptionStamp baseline = change.before();
        if (previous == null || previous.deleted() || !isCoreResource(previous.resource())
            || !(baseline.state() instanceof AssetTransactionCoordinator.Live live) || !baseline.payloadHash().isEmpty()
            || live.revision() != previous.revision() || baseline.mutationId() == null
            || !previous.mutationId().equals(baseline.mutationId().uuid().orElse(null))
            || !matchesAdoption(previous, change.after()) || !matchesAdoption(current, change.after())
            || previous.activationState() != current.activationState() || !previous.corePayloadKind().equals(current.corePayloadKind())) {
            return false;
        }
        return coreAuthority.load(current.resource())
            .filter(decoded -> sameCoreState(current, corePersistedState(coreState(decoded))))
            .flatMap(decoded -> coreBoundary.legacyRepresentation(decoded, new ContentHash(previous.assetHash())))
            .filter(bytes -> live.hash().equals(StorageSafety.sha256(bytes)))
            .map(bytes -> CanonicalJson.sha256Canonical(ResourcePayloadCodec.RESOURCE_PAYLOAD_HASH_DOMAIN, bytes))
            .filter(previous.payloadHash()::equals)
            .isPresent();
    }

    private State startupCurrent(ServerResourceLocator resource, State previous) {
        if (isCoreResource(resource)) {
            CoreGraphResourceAuthority.CoreGraphResourceState current = coreAuthority.state(resource).orElse(null);
            if (current == null) {
                if (coordinator == null) return null;
                AssetTransactionCoordinator.CommittedAsset asset = coordinator.committedAsset(
                    new AssetTransactionCoordinator.AssetKey(resource.resourceType().value(), resource.id())).orElse(null);
                if (asset == null || !(asset.state() instanceof AssetTransactionCoordinator.Deleted)) return null;
                try {
                    CoreGraphStorageBoundary.CoreGraphTombstone tombstone = coreBoundary.decodeTombstone(coordinator.evidenceAsset(
                        new AssetTransactionCoordinator.AssetKey(resource.resourceType().value() + ".tombstone", resource.id())), resource);
                    if (tombstone.revision() != asset.state().revision()
                        || !tombstone.mutationId().equals(asset.mutationId().uuid().orElse(null))) {
                        throw new IllegalStateException("Adopted Core tombstone differs from its coordinator stamp");
                    }
                    return startupDeleted(resource, tombstone.revision(), tombstone.mutationId(),
                        tombstone.priorPayloadHash().canonicalText(), previous);
                } catch (IOException failure) {
                    throw new IllegalStateException("Adopted Core tombstone is unavailable", failure);
                }
            }
            if (!current.deleted()) return corePersistedState(coreState(current.envelope()));
            return startupDeleted(resource, current.revision(), current.mutationId(), current.corePayloadChecksum().canonicalText(), previous);
        }
        FlowResourceAdapter<Object> adapter = adapter(resource);
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        if (stamp == null) return null;
        if (stamp.deleted()) return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), true, null, null);
        CanonicalPayload<Map<String, Object>> payload = adapterPayload(resource, adapter, stamp);
        if (payload == null) throw new IllegalStateException("Adopted resource payload is unavailable");
        verifyStamp(resource, stamp, stamp.revision(), stamp.mutationId(), payload.checksum(), false);
        return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), false, canonicalInput(payload),
            activationState(payload.value(), ResourceActivationState.ACTIVE));
    }

    private State startupDeleted(ServerResourceLocator resource, long revision, UUID mutationId, String hash, State previous) {
        return new State(resource, revision, mutationId, previous == null ? hash : previous.payloadHash(), true, null, null,
            previous == null ? hash : previous.assetHash(), hash, previous == null
                ? "function".equals(resource.resourceType().value()) ? "function-source" : "graph-document" : previous.corePayloadKind());
    }

    private MutationRow startupAppliedPending(ServerResourceLocator resource, State before, AdoptionStamp stamp) throws StorageFailure {
        for (MutationRow row : storage.read().pending) {
            if (isProjectMetadata(resource) && stamp.mutationId() != null
                && row.mutationId().equals(stamp.mutationId().uuid().orElse(null))
                && startupBaseline(row, state(locator(row.responseResource())))
                && (before == null ? stamp.state().revision() >= 1L : stamp.state().revision() == Math.addExact(before.revision(), 1L))) {
                return row;
            }
            if (!resource.canonicalText().equals(row.responseResource()) || !startupBaseline(row, before)) continue;
            State result = startupPendingState(row);
            if (matchesAdoption(result, stamp)) return row;
        }
        return null;
    }

    private boolean startupBaseline(MutationRow row, State before) {
        if ("CREATE".equals(row.operation())) return (before == null || before.deleted()) && row.expectedRevision() == 0L
            && Objects.equals(row.preconditionHash(), currentHash(before));
        if ("DUPLICATE".equals(row.operation())) {
            State source = row.sourceResource() == null ? null : state(locator(row.sourceResource()));
            return before == null && source != null && !source.deleted() && source.revision() == row.expectedRevision()
                && Objects.equals(source.payloadHash(), row.preconditionHash());
        }
        return before != null && !before.deleted() && before.revision() == row.expectedRevision()
            && Objects.equals(before.payloadHash(), row.preconditionHash())
            && (!isCoreResource(before.resource()) || Objects.equals(before.assetHash(), row.preconditionAssetHash())
                && Objects.equals(before.corePayloadHash(), row.preconditionCorePayloadHash())
                && Objects.equals(before.corePayloadKind(), row.preconditionCorePayloadKind()));
    }

    private State startupPendingState(MutationRow row) {
        ServerResourceLocator resource = locator(row.responseResource());
        State result = new State(resource, row.resultRevision(), UUID.fromString(row.resultMutationId()), row.resultHash(),
            row.resultDeleted(), isCoreResource(resource) ? null : row.resultPayload(), row.resultActivationState(),
            row.resultAssetHash(), row.resultCorePayloadHash(), row.resultCorePayloadKind());
        if (!row.resultDeleted()) {
            if (isCoreResource(resource)) {
                State decoded = corePersistedState(coreState(coreBoundary.decodeText(row.resultPayload(), resource)));
                if (row.resultAssetHash() == null && aggregateReceipt(row.mutationId()) != null) {
                    if (!matchesOutcome(decoded, row)) throw new IllegalStateException("Pending aggregate Core adoption result differs from its receipt");
                    return decoded;
                }
                if (!sameCoreState(result, decoded)) throw new IllegalStateException("Pending Core adoption result differs from its receipt");
            } else statePayload(result);
        }
        return result;
    }

    private MutationRow startupTerminal(MutationRow row, Status status, long sequence, String code, String message) {
        State result = status == Status.APPLIED ? startupPendingState(row) : null;
        return new MutationRow(row.mutationId(), row.actorId(), row.fingerprint(), row.operation(), row.requestedResource(),
            row.responseResource(), row.sourceResource(), row.targetResource(), row.targetActivationState(), row.expectedRevision(),
            row.preconditionHash(), status, row.resultRevision(), row.resultMutationId(), row.resultHash(), row.resultDeleted(),
            row.resultActivationState(), row.resultPayload(), sequence, code, message, row.createdAt(), Instant.now().toEpochMilli(),
            row.preconditionAssetHash(), row.preconditionCorePayloadHash(), row.preconditionCorePayloadKind(),
            result == null ? row.resultAssetHash() : result.assetHash(), result == null ? row.resultCorePayloadHash() : result.corePayloadHash(), result == null ? row.resultCorePayloadKind() : result.corePayloadKind());
    }

    private CoreResourceMutationTransition startupCoreTransition(State state) {
        return startupCoreTransition(state, STARTUP_ACTOR);
    }

    private CoreResourceMutationTransition startupCoreTransition(State state, String actor) {
        if (state.deleted()) return coreTransition(coreState(state), actor);
        CoreState current = coreState(coreBoundary.decodeText(state.payload() == null
            ? new String(coreBoundary.encode(coreAuthority.load(state.resource()).orElseThrow()), StandardCharsets.UTF_8)
            : state.payload(), state.resource()));
        if (!sameCoreState(state, corePersistedState(current))) {
            throw new IllegalStateException("Adopted Core publication differs from its committed state");
        }
        return coreTransition(current, actor);
    }

    private boolean recoverStartupPublications() throws StorageFailure {
        for (StartupSettlement settlement : List.copyOf(storage.read().startupPending.values())) {
            ServerResourceLocator resource = settlement.after().resource();
            if (coordinatedWorldGen(resource)) {
                try {
                    State current = synchronize(resource);
                    if (!sameResourceState(settlement.after(), current)) {
                        if (storage.read().startupPending.containsKey(resource)) return false;
                        continue;
                    }
                } catch (RuntimeException failure) {
                    Log.warn("WorldGen publication is awaiting recovery: " + safeMessage(failure));
                    return false;
                }
            }
            if (!publishStartup(settlement)) return false;
        }
        return true;
    }

    private boolean publishStartup(StartupSettlement settlement) {
        try {
            State after = settlement.after();
            State current = state(after.resource());
            if (!sameResourceState(after, current)) throw new IllegalStateException("Adopted publication has no current authoritative head");
            long epoch = authorityEpoch.current();
            State verified = startupCurrent(after.resource(), after);
            if (!sameResourceState(after, verified)) throw new IllegalStateException("Adopted publication no longer matches live authority");
            CoreTransitionProof proof = settlement.transition();
            if (proof == null) publishGenericState(after);
            else {
                CoreResourceMutationTransition transition = new CoreResourceMutationTransition(after.resource(), after.revision(),
                    after.mutationId(), after.deleted(), after.activationState(), STARTUP_ACTOR, proof.envelope());
                if (!transition.checkpoint().canonicalEnvelopeHash().canonicalText().equals(proof.hash())) {
                    throw new IllegalStateException("Adopted Core publication proof is invalid");
                }
                CoreResourceMutationBus.Publication result = registry.publishCommittedCoreMutation(transition);
                if (result != CoreResourceMutationBus.Publication.PUBLISHED && result != CoreResourceMutationBus.Publication.REPLAY) return false;
            }
            if (!isProjectMetadata(after.resource()) && adapter(projectMetadataResource()) != null) {
                State metadata = coordinatedWorldGen(after.resource()) ? synchronizeProjectMetadata(projectMetadataResource())
                    : state(projectMetadataResource());
                if (metadata != null) publishGenericState(metadata);
            }
            if (epoch != authorityEpoch.current() || !sameResourceState(after, state(after.resource()))) {
                throw new IllegalStateException("Adopted publication authority changed");
            }
            storage.update(candidate -> candidate.startup.put(after.resource(), new StartupSettlement(settlement.before(), after,
                settlement.sequence(), settlement.rootSequence(), settlement.covered(), proof == null ? null
                    : new CoreTransitionProof(null, proof.hash(), true), true)));
            return true;
        } catch (RuntimeException | StorageFailure failure) {
            Log.warn("Startup adoption publication is awaiting retry: " + failure.getMessage());
            return false;
        }
    }

    private boolean startupSettled(UUID mutationId) throws StorageFailure {
        return storage.read().settledStartup.contains(mutationId);
    }

    private boolean startupCoreSource(CoreState state) {
        if (state == null) return false;
        try {
            StartupSettlement settlement = storage.read().startup.get(state.resource());
            return settlement != null && sameCoreState(corePersistedState(state), settlement.after());
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Startup adoption source is unavailable", failure);
        }
    }

    private record AdoptionStep(long rootSequence, AdoptionChange change) {
    }

    private record StartupPlan(State before, State after, List<AdoptionStep> chain, CoreResourceMutationTransition transition) {
    }

    private record StartupSettlement(State before, State after, long sequence, long rootSequence,
                                     Set<UUID> covered, CoreTransitionProof transition, boolean published) {
    }

    private void recoverPending(Set<ServerResourceLocator> blockedTransitions) throws StorageFailure {
        if (recoveryBlocked) {
            return;
        }
        long started = TemporaryLifecycleDiagnostics.start();
        List<MutationRow> pending = storage.read().pending;
        int recovered = 0;
        int skipped = 0;
        for (MutationRow row : pending) {
            if (recoveryBlocked) {
                return;
            }
            FlowResourceMutationLease lease = null;
            try {
                Command command = command(row);
                if (blockedTransitions.contains(command.responseResource())) {
                    skipped++;
                    continue;
                }
                List<FlowResourceKey> keys = mutationKeys(command);
                if (keys.isEmpty() || hasDuplicateKeys(keys)) {
                    throw new IllegalStateException("Pending resource mutation does not have a unique typed key set");
                }
                lease = registry.mutationAdmission().tryAcquire(keys, row.mutationId().toString(),
                    FlowResourceMutationAdmission.AdmissionKind.NEW).orElseThrow(
                        () -> new IllegalStateException("Pending resource mutation is already admitted"));
                if (isCoreResource(command.responseResource()) && !command.aggregate()) {
                    recoverCore(row, lease);
                } else {
                    recover(row, lease);
                }
                recovered++;
            } catch (RuntimeException exception) {
                if (rejectProvenUnappliedCreate(row, exception)) {
                    recovered++;
                    continue;
                }
                blockResourceRecovery(row, "Pending resource mutation " + row.mutationId() + " cannot be reconciled: " + safeMessage(exception));
                TemporaryLifecycleDiagnostics.event("pending_receipt_recovery", started,
                    TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, null, null, null,
                        null, null, authorityEpoch.current(), null), "outcome", "blocked", "pendingCount", pending.size(),
                        "recoveredCount", recovered, "skippedCount", skipped, "failure", exception.getClass().getSimpleName()));
                skipped++;
            } finally {
                if (lease != null) {
                    lease.close();
                }
            }
        }
        TemporaryLifecycleDiagnostics.event("pending_receipt_recovery", started,
            TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, null, null, null,
                null, null, authorityEpoch.current(), null), "outcome", "complete", "pendingCount", pending.size(),
                "recoveredCount", recovered, "skippedCount", skipped));
    }

    private boolean rejectProvenUnappliedCreate(MutationRow row, RuntimeException failure) {
        try {
            Command command = command(row);
            if (!"CREATE".equals(command.operationName()) || row.expectedRevision() != 0L
                || row.preconditionHash() != null && !row.preconditionHash().isBlank()
                || state(command.responseResource()) != null) {
                return false;
            }
            FlowResourceAdapter<Object> adapter = adapter(command.responseResource());
            if (adapter == null || readStamp(command.responseResource(), adapter) != null) {
                return false;
            }
            if (command.presentation() != null) {
                AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
                if (aggregate == null || aggregate.metadata() != null) {
                    return false;
                }
            } else if (adapter.get(command.responseResource().id()) != null) {
                return false;
            }
            finishRejected(row, "RESOURCE_PAYLOAD_INVALID", safeMessage(failure));
            TemporaryLifecycleDiagnostics.event("pending_receipt_recovery", 0L,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "rejected",
                    "failure", failure.getClass().getSimpleName()));
            return true;
        } catch (RuntimeException proofFailure) {
            return false;
        }
    }

    private void migrateCompatibleCoreCatalogBindings() throws StorageFailure {
        if (!storage.read().startupPending.isEmpty()) return;
        if (!coreAuthority.available() || recoveryBlocked) {
            return;
        }
        CatalogBinding target = coreAuthority.activeCatalogBinding().orElse(null);
        if (target == null) {
            return;
        }
        long started = TemporaryLifecycleDiagnostics.start();
        int inspected = 0;
        int rebound = 0;
        int rejected = 0;
        for (CoreGraphResourceAuthority.CoreGraphResourceState listed : compatibleCatalogOrder()) {
            if (recoveryBlocked) {
                break;
            }
            if (listed.deleted()) {
                continue;
            }
            CoreGraphStorageBoundary.Decoded source = listed.envelope();
            if (target.equals(CoreCatalogCompatibilityRebind.graph(source).catalogBinding())) {
                continue;
            }
            inspected++;
            if (!CoreCatalogCompatibilityRebind.eligible(source, target)) {
                rejected++;
                continue;
            }
            ServerResourceLocator resource = listed.resource();
            CoreState before = synchronizeCore(resource);
            CoreState listedState = coreState(source);
            MutationRow sourceReceipt = before == null ? null : mutation(before.mutationId());
            if (before == null || !sameCoreState(before, listedState)
                || !compatibleCoreCatalogSource(before, sourceReceipt)) {
                rejected++;
                continue;
            }
            Map<ServerResourceLocator, Long> dependencies;
            CoreGraphStorageBoundary.Decoded candidate;
            UUID mutationId;
            String registration = CoreCatalogCompatibilityRebind.REGISTRATION;
            try {
                dependencies = compatibleCatalogDependencies(source, target, 0L, true, new LinkedHashSet<>());
                mutationId = CoreCatalogCompatibilityRebind.mutationId(resource, source, target, dependencies);
                candidate = CoreCatalogCompatibilityRebind.project(source, target, mutationId, dependencies);
                try {
                    coreAuthority.validateCatalogBinding(resource, candidate);
                } catch (RuntimeException incompatible) {
                    registration = CoreStringHandles.applies(CoreCatalogCompatibilityRebind.graph(source))
                        ? CoreCatalogCompatibilityRebind.STRING_HANDLE_REGISTRATION
                        : CoreCatalogCompatibilityRebind.RESOURCE_REGISTRATION;
                    try {
                        mutationId = CoreCatalogCompatibilityRebind.mutationId(resource, source, target, dependencies, registration);
                        candidate = CoreCatalogCompatibilityRebind.project(source, target, mutationId, dependencies, registration);
                        coreAuthority.validateCatalogBinding(resource, candidate);
                    } catch (RuntimeException unsupported) {
                        IllegalStateException failure = new IllegalStateException(incompatible.getMessage()
                            + " | Legacy catalog projection: " + unsupported.getMessage(), incompatible);
                        failure.addSuppressed(unsupported);
                        throw failure;
                    }
                }
            } catch (RuntimeException incompatible) {
                CatalogBinding currentTarget = coreAuthority.activeCatalogBinding().orElse(null);
                if (!target.equals(currentTarget)) {
                    throw new IllegalStateException("Active Core catalog binding changed during compatibility rebind", incompatible);
                }
                String reason = incompatible.getMessage() == null ? incompatible.getClass().getSimpleName() : incompatible.getMessage();
                Log.warn("Core catalog compatibility rejected " + resource.canonicalText() + ": " + reason.substring(0, Math.min(reason.length(), 1024)));
                rejected++;
                continue;
            }
            if (mutation(mutationId) != null) {
                throw new IllegalStateException("Compatible Core catalog rebind mutation ID is already registered: "
                    + resource.canonicalText());
            }
            Map<String, Object> payload = corePayload(candidate);
            ContentHash payloadHash = payloadCodec.canonicalize(payload).checksum();
            Command command = new Command("SAVE", resource, null, resource, mutationId,
                source.envelope().assetRevision(), payload, payloadHash,
                source.envelope().assetActivationState(), null);
            CoreOutcome outcome = corePending(command, before, coreState(candidate));
            MutationRow pending = insertCatalogPending(command, CoreCatalogCompatibilityRebind.PROOF_ACTOR,
                compatibleCoreCatalogFingerprint(source, target, mutationId), registration,
                source, target, candidate, outcome);
            CoreGraphStorageBoundary.Decoded saved = saveCatalogProjection(pending, candidate);
            CoreState after = coreState(saved);
            verifyCorePostApply(command, outcome, after);
            commitCoreApplied(pending, after);
            rebound++;
        }
        if (!target.equals(coreAuthority.activeCatalogBinding().orElse(null))) {
            throw new IllegalStateException("Active Core catalog binding changed during compatibility rebind");
        }
        TemporaryLifecycleDiagnostics.event("core_catalog_compatibility_rebind", started,
            TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, null, null, null,
                null, null, authorityEpoch.current(), null), "outcome", "complete", "targetBinding",
                target.canonicalText(), "inspectedCount", inspected, "reboundCount", rebound, "rejectedCount",
                rejected));
    }

    private CoreGraphStorageBoundary.Decoded saveCatalogProjection(MutationRow row, CoreGraphStorageBoundary.Decoded candidate) {
        row = Objects.requireNonNull(mutation(row.mutationId()), "Catalog Projection Pending Receipt Is Required");
        if (row.status() != Status.PENDING || !CoreCatalogCompatibilityRebind.PROOF_ACTOR.equals(row.actorId())) {
            throw new IllegalStateException("Catalog Projection Requires Its Pending Proof Receipt");
        }
        EvolutionReceipt evidence = Objects.requireNonNull(evolutionReceipt(row.mutationId()), "Catalog Projection Evidence Is Required");
        CoreGraphStorageBoundary.Decoded verified = verifyCompatibleCatalogProjection(row, evidence, true, new LinkedHashSet<>());
        String canonical = new String(coreBoundary.encode(verified), StandardCharsets.UTF_8);
        if (!canonical.equals(new String(coreBoundary.encode(candidate), StandardCharsets.UTF_8))) {
            throw new IllegalStateException("Catalog Projection Does Not Match Its Durable Proof");
        }
        Command command = command(row);
        verifyCoreExternalPrecondition(command, validateStoredCorePrecondition(command, row));
        CoreGraphStorageBoundary.Decoded source = coreBoundary.decodeText(evidence.sourceEnvelope(), command.responseResource());
        try (CatalogProjection projection = new CatalogProjection(this, source, verified)) {
            return coreAuthority.saveCatalogProjection(command.responseResource(), candidate, row.mutationId(),
                row.expectedRevision(), candidate.envelope().assetHash(), projection);
        }
    }

    public static final class CatalogProjection implements CoreGraphResourceAuthority.CatalogProjection, AutoCloseable {
        private final FileProtocolResourceMutationAuthority owner;
        private final ServerResourceLocator resource;
        private final UUID mutationId;
        private final long expectedRevision;
        private final ContentHash checksum;
        private final CatalogBinding target;
        private final long epoch;
        private final String source;
        private final String candidate;
        private volatile boolean open = true;

        private CatalogProjection(FileProtocolResourceMutationAuthority owner,
                CoreGraphStorageBoundary.Decoded source, CoreGraphStorageBoundary.Decoded candidate) {
            this.owner = owner;
            this.resource = CoreCatalogCompatibilityRebind.graph(candidate).resource();
            this.mutationId = UUID.fromString(candidate.envelope().assetMutationId());
            this.expectedRevision = source.envelope().assetRevision();
            this.checksum = candidate.envelope().assetHash();
            this.target = CoreCatalogCompatibilityRebind.graph(candidate).catalogBinding();
            this.epoch = owner.authorityEpoch.current();
            this.source = new String(owner.coreBoundary.encode(source), StandardCharsets.UTF_8);
            this.candidate = new String(owner.coreBoundary.encode(candidate), StandardCharsets.UTF_8);
        }

        @Override
        public void requireCurrent(CoreGraphResourceAuthority authority, ServerResourceLocator resource,
                CoreGraphStorageBoundary.Decoded candidate, UUID mutationId, long expectedRevision, ContentHash checksum) {
            if (!open || authority != owner.coreAuthority || owner.storage == null || owner.recoveryBlocked
                || owner.persistenceState != PersistenceState.OPEN || owner.mutationAdmissionClosed
                || epoch != owner.authorityEpoch.current() || !this.resource.equals(resource)
                || !this.mutationId.equals(mutationId) || this.expectedRevision != expectedRevision
                || !this.checksum.equals(checksum) || candidate == null
                || !this.candidate.equals(new String(owner.coreBoundary.encode(candidate), StandardCharsets.UTF_8))
                || !target.equals(authority.activeCatalogBinding().orElse(null))) {
                throw new IllegalStateException("Catalog Projection Admission Is Stale Or Does Not Match The Save");
            }
            CoreGraphStorageBoundary.Decoded current = authority.load(resource)
                .orElseThrow(() -> new IllegalStateException("Catalog Projection Source Is No Longer Available"));
            if (!source.equals(new String(owner.coreBoundary.encode(current), StandardCharsets.UTF_8))) {
                throw new IllegalStateException("Catalog Projection Source Changed Before The Save");
            }
        }

        @Override
        public void close() {
            open = false;
        }
    }

    private List<CoreGraphResourceAuthority.CoreGraphResourceState> compatibleCatalogOrder() {
        Map<ServerResourceLocator, CoreGraphResourceAuthority.CoreGraphResourceState> sources = new LinkedHashMap<>();
        CORE_RESOURCE_TYPES.stream().sorted().forEach(type -> coreAuthority.list(type).stream()
            .filter(state -> !state.deleted()).sorted(Comparator.comparing(CoreGraphResourceAuthority.CoreGraphResourceState::resource))
            .forEach(state -> sources.put(state.resource(), state)));
        List<CoreGraphResourceAuthority.CoreGraphResourceState> ordered = new ArrayList<>();
        Set<ServerResourceLocator> complete = new LinkedHashSet<>();
        Set<ServerResourceLocator> invalid = new LinkedHashSet<>();
        for (ServerResourceLocator resource : sources.keySet()) {
            orderCompatibleCatalog(resource, sources, new LinkedHashSet<>(), complete, invalid, ordered);
        }
        return List.copyOf(ordered);
    }

    private void orderCompatibleCatalog(ServerResourceLocator resource,
            Map<ServerResourceLocator, CoreGraphResourceAuthority.CoreGraphResourceState> sources,
            Set<ServerResourceLocator> path, Set<ServerResourceLocator> complete, Set<ServerResourceLocator> invalid,
            List<CoreGraphResourceAuthority.CoreGraphResourceState> ordered) {
        if (complete.contains(resource)) {
            return;
        }
        if (path.size() >= 64 || !path.add(resource)) {
            invalid.addAll(path);
            invalid.add(resource);
            return;
        }
        CoreGraphResourceAuthority.CoreGraphResourceState state = sources.get(resource);
        if (state == null) {
            invalid.add(resource);
        } else {
            for (FunctionBinding binding : CoreCatalogCompatibilityRebind.graph(state.envelope()).functions()) {
                orderCompatibleCatalog(binding.function(), sources, path, complete, invalid, ordered);
                if (invalid.contains(binding.function())) {
                    invalid.add(resource);
                }
            }
        }
        path.remove(resource);
        complete.add(resource);
        if (state != null && !invalid.contains(resource)) {
            ordered.add(state);
        }
    }

    private void evolveCoreCatalogBindings() throws StorageFailure {
        if (!storage.read().startupPending.isEmpty()) return;
        if (!coreAuthority.available() || recoveryBlocked) {
            return;
        }
        CoreCatalogEvolution.Proof proof = coreAuthority.activeCatalogEvolution().orElse(null);
        if (proof == null) {
            return;
        }
        for (String type : CORE_RESOURCE_TYPES.stream().sorted().toList()) {
            for (CoreGraphResourceAuthority.CoreGraphResourceState listed : coreAuthority.list(type)) {
                if (listed.deleted() || proof.target().equals(
                    CoreCatalogCompatibilityRebind.graph(listed.envelope()).catalogBinding())) {
                    continue;
                }
                CoreGraphStorageBoundary.Decoded source = listed.envelope();
                if (!proof.eligible(source)) {
                    continue;
                }
                ServerResourceLocator resource = listed.resource();
                CoreState before = synchronizeCore(resource);
                MutationRow sourceReceipt = before == null ? null : mutation(before.mutationId());
                if (before == null || !sameCoreState(before, coreState(source))
                    || !provenCoreCatalogSource(before, sourceReceipt)
                    || proof.evolution().requiresSourceReceipt() && !validEvolutionSourceReceipt(before, sourceReceipt)) {
                    continue;
                }
                UUID mutationId = proof.mutationId(source);
                MutationRow registered = mutation(mutationId);
                if (registered != null) {
                    if (registered.status() == Status.REJECTED && CoreCatalogEvolution.isActor(registered.actorId())) {
                        rearmRejectedEvolution(registered);
                        recoverPending(Set.of());
                        recoverCommittedCoreTransitions();
                        MutationRow recovered = mutation(mutationId);
                        if (recoveryBlocked || recovered == null || recovered.status() != Status.APPLIED
                            || !publishedCoreReceipt(recovered)) {
                            throw new IllegalStateException("Core catalog evolution recovery is incomplete: "
                                + resource.canonicalText());
                        }
                        continue;
                    }
                    throw new IllegalStateException("Core catalog evolution has an unresolved registered mutation: "
                        + resource.canonicalText());
                }
                CoreGraphStorageBoundary.Decoded candidate = proof.project(source, mutationId);
                coreAuthority.validateCatalogBinding(resource, candidate);
                if (coreAuthority.activeCatalogEvolution().orElse(null) != proof
                    || !proof.target().equals(coreAuthority.activeCatalogBinding().orElse(null))) {
                    throw new IllegalStateException("Active Core catalog changed before evolution admission");
                }
                Map<String, Object> payload = corePayload(candidate);
                Command command = new Command("SAVE", resource, null, resource, mutationId,
                    source.envelope().assetRevision(), payload, payloadCodec.canonicalize(payload).checksum(),
                    source.envelope().assetActivationState(), null);
                CoreOutcome outcome = corePending(command, before, coreState(candidate));
                MutationRow pending = insertEvolutionPending(command, proof, source, candidate, outcome);
                verifyEvolutionReceipt(pending, true);
                CoreGraphStorageBoundary.Decoded saved = coreAuthority.save(resource, candidate, mutationId,
                    source.envelope().assetRevision(), candidate.envelope().assetHash());
                CoreState after = coreState(saved);
                verifyCorePostApply(command, outcome, after);
                MutationRow committed = commitCoreApplied(pending, after);
                if (recoveryBlocked || !publishedCoreReceipt(committed)) {
                    throw new IllegalStateException("Core catalog evolution is awaiting committed transition recovery");
                }
            }
        }
        if (coreAuthority.activeCatalogEvolution().orElse(null) != proof
            || !proof.target().equals(coreAuthority.activeCatalogBinding().orElse(null))) {
            throw new IllegalStateException("Active Core catalog changed during evolution");
        }
    }

    private void rearmRejectedEvolution(MutationRow rejected) {
        MutationRow pending = new MutationRow(rejected.mutationId(), rejected.actorId(), rejected.fingerprint(),
            rejected.operation(), rejected.requestedResource(), rejected.responseResource(), rejected.sourceResource(),
            rejected.targetResource(), rejected.targetActivationState(), rejected.expectedRevision(),
            rejected.preconditionHash(), Status.PENDING, rejected.resultRevision(), rejected.resultMutationId(),
            rejected.resultHash(), rejected.resultDeleted(), rejected.resultActivationState(), rejected.resultPayload(),
            rejected.sequence(), "", "", rejected.createdAt(), Instant.now().toEpochMilli(),
            rejected.preconditionAssetHash(), rejected.preconditionCorePayloadHash(), rejected.preconditionCorePayloadKind(),
            rejected.resultAssetHash(), rejected.resultCorePayloadHash(), rejected.resultCorePayloadKind());
        verifyEvolutionReceipt(pending, true);
        try {
            storage.begin();
            writeMutation(pending, true);
            storage.commit();
        } catch (StorageFailure | RuntimeException failure) {
            rollback();
            throw new IllegalStateException("Failed To Reopen A Proven Core Catalog Evolution", failure);
        } finally {
            endTransaction();
        }
    }

    private MutationRow insertEvolutionPending(Command command, CoreCatalogEvolution.Proof proof,
                                                CoreGraphStorageBoundary.Decoded source,
                                                CoreGraphStorageBoundary.Decoded candidate, CoreOutcome outcome) {
        return insertCatalogPending(command, proof.evolution().id(), proof.fingerprint(source, command.mutationId()),
            proof.evolution().registrationHash().canonicalText(), source, proof.target(), candidate, outcome);
    }

    private MutationRow insertCatalogPending(Command command, String actor, String fingerprint, String registrationHash,
            CoreGraphStorageBoundary.Decoded source, CatalogBinding target,
            CoreGraphStorageBoundary.Decoded candidate, CoreOutcome outcome) {
        String envelope = new String(coreBoundary.encode(source), StandardCharsets.UTF_8);
        String resultHash = candidate.envelope().assetHash().canonicalText();
        String evidenceHash = evolutionEvidenceHash(command.mutationId(), registrationHash, envelope,
            target.canonicalText(), resultHash);
        try {
            storage.begin();
            MutationRow pending = insertCorePending(command, actor, fingerprint, outcome);
            storage.update(candidateState -> {
                if (candidateState.evolutions.putIfAbsent(command.mutationId(), new EvolutionReceipt(registrationHash,
                    envelope, target.canonicalText(), resultHash, evidenceHash)) != null) {
                    throw new IllegalStateException("Core catalog evolution proof already exists");
                }
            });
            storage.commit();
            return pending;
        } catch (StorageFailure | RuntimeException failure) {
            rollback();
            throw new IllegalStateException("Failed To Persist Core Catalog Evolution Proof", failure);
        } finally {
            endTransaction();
        }
    }

    private EvolutionReceipt verifyEvolutionReceipt(MutationRow row, boolean requireActive) {
        EvolutionReceipt evidence = evolutionReceipt(row.mutationId());
        if (evidence == null) {
            if (CoreCatalogEvolution.isActor(row.actorId()) || CoreCatalogCompatibilityRebind.PROOF_ACTOR.equals(row.actorId())) {
                throw new IllegalStateException("Core catalog evolution receipt has no durable proof");
            }
            return null;
        }
        String stamp = !requireActive && row.status() == Status.APPLIED ? evolutionProofStamp(row, evidence) : null;
        if (stamp != null && stamp.equals(settledEvolutionProofs.get(row.mutationId()))) {
            return evidence;
        }
        proveEvolutionReceipt(row, evidence, requireActive);
        if (stamp != null) {
            settledEvolutionProofs.put(row.mutationId(), stamp);
            unsavedEvolutionProofs.put(row.mutationId(), stamp);
        }
        return evidence;
    }

    private String evolutionProofStamp(MutationRow row, EvolutionReceipt evidence) {
        if (!evolutionEvidenceHash(row.mutationId(), evidence.registrationHash(), evidence.sourceEnvelope(),
            evidence.targetBinding(), evidence.resultAssetHash()).equals(evidence.proofHash())) {
            return null;
        }
        return StorageSafety.sha256(String.join("\n", EVOLUTION_PROOF_VERSION, evidence.proofHash(), row.fingerprint(),
            row.requestedResource(), row.responseResource(), row.preconditionHash(), row.resultHash(), row.resultAssetHash(),
            row.resultCorePayloadHash(), Long.toString(row.expectedRevision()), Long.toString(row.sequence()),
            Long.toString(row.resultRevision())));
    }

    private void loadSettledEvolutionProofs() throws StorageFailure {
        if (!settledEvolutionProofsLoaded) {
            settledEvolutionProofs.putAll(storage.read().proofs);
            settledEvolutionProofsLoaded = true;
        }
    }

    private void saveSettledEvolutionProofs() throws StorageFailure {
        if (unsavedEvolutionProofs.isEmpty() || !storage.idle()) return;
        storage.update(candidate -> candidate.proofs.putAll(unsavedEvolutionProofs));
        unsavedEvolutionProofs.clear();
    }

    private void proveEvolutionReceipt(MutationRow row, EvolutionReceipt evidence, boolean requireActive) {
        if (CoreCatalogCompatibilityRebind.registered(evidence.registrationHash())) {
            verifyCompatibleCatalogProjection(row, evidence, requireActive, new LinkedHashSet<>());
            return;
        }
        CoreCatalogEvolution evolution = CoreCatalogEvolution.registered(evidence.registrationHash());
        ServerResourceLocator resource = locator(row.responseResource());
        CoreGraphStorageBoundary.Decoded source = coreBoundary.decodeText(evidence.sourceEnvelope(), resource);
        CatalogBinding target = CatalogBinding.parseCanonicalText(evidence.targetBinding());
        CoreState sourceState = coreState(source);
        UUID expectedId = evolution.mutationId(source, target);
        CoreGraphStorageBoundary.Decoded projected = evolution.projectReceipt(source, target, expectedId);
        CoreState expected = coreState(projected);
        MutationRow sourceReceipt = mutation(sourceState.mutationId());
        if (!evolution.id().equals(row.actorId()) || !"SAVE".equals(row.operation())
            || row.status() != Status.PENDING && row.status() != Status.APPLIED
            || !evolution.registrationHash().canonicalText().equals(evidence.registrationHash())
            || !expectedId.equals(row.mutationId())
            || !evolution.fingerprint(source, target, expectedId).equals(row.fingerprint())
            || !resource.canonicalText().equals(row.requestedResource())
            || !resource.canonicalText().equals(row.targetResource()) || row.sourceResource() != null
            || row.expectedRevision() != sourceState.revision()
            || !sourceState.protocolHash().equals(row.preconditionHash())
            || !Objects.equals(sourceState.assetHash(), row.preconditionAssetHash())
            || !Objects.equals(sourceState.corePayloadHash(), row.preconditionCorePayloadHash())
            || !Objects.equals(sourceState.corePayloadKind(), row.preconditionCorePayloadKind())
            || row.targetActivationState() != sourceState.activationState()
            || row.resultActivationState() != sourceState.activationState()
            || !provenCoreCatalogSource(sourceState, sourceReceipt)
            || evolution.requiresSourceReceipt() && !validEvolutionSourceReceipt(sourceState, sourceReceipt)
            || row.status() == Status.APPLIED && sourceReceipt != null && row.sequence() <= sourceReceipt.sequence()
            || !matchesCoreOutcome(expected, row) || !expected.assetHash().equals(evidence.resultAssetHash())
            || !evolutionEvidenceHash(row.mutationId(), evidence.registrationHash(), evidence.sourceEnvelope(),
                evidence.targetBinding(), evidence.resultAssetHash()).equals(evidence.proofHash())) {
            throw new IllegalStateException("Core catalog evolution source and result receipt proof is invalid");
        }
        if (row.status() == Status.PENDING) {
            if (row.sequence() != 0L || row.resultPayload() == null
                || !payloadCodec.canonicalize(corePayload(projected)).checksum().canonicalText().equals(row.resultHash())
                || !payloadCodec.canonicalInput(corePayload(projected)).equals(row.resultPayload())) {
                throw new IllegalStateException("Core catalog evolution pending payload proof is invalid");
            }
        } else if (row.resultPayload() != null
            || !validCoreCatalogRebindTransition(target, row, uncheckedCoreTransitionProof(row.mutationId()), expected)) {
            throw new IllegalStateException("Core catalog evolution committed transition proof is invalid");
        }
        if (requireActive) {
            CoreCatalogEvolution.Proof active = coreAuthority.activeCatalogEvolution().orElseThrow(() ->
                new IllegalStateException("Core catalog evolution target authority is unavailable"));
            if (active.evolution() != evolution || !target.equals(active.target())
                || !target.equals(coreAuthority.activeCatalogBinding().orElse(null))
                || !active.eligible(source)) {
                throw new IllegalStateException("Core catalog evolution target authority changed while pending");
            }
            coreAuthority.validateCatalogBinding(resource, projected);
        }
    }

    private CoreGraphStorageBoundary.Decoded verifyCompatibleCatalogProjection(MutationRow row, EvolutionReceipt evidence,
            boolean requireActive, Set<UUID> path) {
        if (path.size() >= 64 || !path.add(row.mutationId())) {
            throw new IllegalStateException("Compatible Catalog Receipt Dependency Is Cyclic Or Too Deep");
        }
        try {
            ServerResourceLocator resource = locator(row.responseResource());
            CoreGraphStorageBoundary.Decoded source = coreBoundary.decodeText(evidence.sourceEnvelope(), resource);
            CatalogBinding target = CatalogBinding.parseCanonicalText(evidence.targetBinding());
            CoreState before = coreState(source);
            Map<ServerResourceLocator, Long> dependencies = compatibleCatalogDependencies(source, target, row.sequence(), requireActive, path);
            String registration = evidence.registrationHash();
            UUID expectedId = CoreCatalogCompatibilityRebind.mutationId(resource, source, target, dependencies, registration);
            CoreGraphStorageBoundary.Decoded projected = CoreCatalogCompatibilityRebind.project(source, target, expectedId, dependencies, registration);
            CoreState expected = coreState(projected);
            MutationRow sourceReceipt = mutation(before.mutationId());
            if (!CoreCatalogCompatibilityRebind.registered(evidence.registrationHash())
                || !CoreCatalogCompatibilityRebind.PROOF_ACTOR.equals(row.actorId()) || !"SAVE".equals(row.operation())
                || row.status() != Status.PENDING && row.status() != Status.APPLIED
                || !expectedId.equals(row.mutationId())
                || !compatibleCoreCatalogFingerprint(source, target, expectedId).equals(row.fingerprint())
                || !resource.canonicalText().equals(row.requestedResource())
                || !resource.canonicalText().equals(row.targetResource()) || row.sourceResource() != null
                || row.expectedRevision() != before.revision() || !before.protocolHash().equals(row.preconditionHash())
                || !Objects.equals(before.assetHash(), row.preconditionAssetHash())
                || !Objects.equals(before.corePayloadHash(), row.preconditionCorePayloadHash())
                || !Objects.equals(before.corePayloadKind(), row.preconditionCorePayloadKind())
                || row.targetActivationState() != before.activationState() || row.resultActivationState() != before.activationState()
                || !compatibleCoreCatalogSource(before, sourceReceipt)
                || row.status() == Status.APPLIED && (row.sequence() < 1L || sourceReceipt != null && row.sequence() <= sourceReceipt.sequence())
                || !matchesCoreOutcome(expected, row) || !expected.assetHash().equals(evidence.resultAssetHash())
                || !evolutionEvidenceHash(row.mutationId(), evidence.registrationHash(), evidence.sourceEnvelope(),
                    evidence.targetBinding(), evidence.resultAssetHash()).equals(evidence.proofHash())) {
                throw new IllegalStateException("Compatible Catalog Source And Result Receipt Proof Is Invalid");
            }
            if (row.status() == Status.PENDING) {
                if (row.sequence() != 0L || row.resultPayload() == null
                    || !payloadCodec.canonicalInput(corePayload(projected)).equals(row.resultPayload())) {
                    throw new IllegalStateException("Compatible Catalog Pending Payload Proof Is Invalid");
                }
            } else if (row.resultPayload() != null
                || !validCoreCatalogRebindTransition(target, row, uncheckedCoreTransitionProof(row.mutationId()), expected)) {
                throw new IllegalStateException("Compatible Catalog Committed Transition Proof Is Invalid");
            }
            if (requireActive) {
                if (!target.equals(coreAuthority.activeCatalogBinding().orElse(null))) {
                    throw new IllegalStateException("Compatible Catalog Target Changed While Pending");
                }
                coreAuthority.validateCatalogBinding(resource, projected);
            }
            return projected;
        } finally {
            path.remove(row.mutationId());
        }
    }

    private Map<ServerResourceLocator, Long> compatibleCatalogDependencies(CoreGraphStorageBoundary.Decoded source,
            CatalogBinding target, long sequence, boolean requireCurrent, Set<UUID> path) {
        Map<ServerResourceLocator, Long> revisions = new LinkedHashMap<>();
        for (FunctionBinding binding : CoreCatalogCompatibilityRebind.graph(source).functions()) {
            ServerResourceLocator resource = binding.function();
            if (!serverId.equals(resource.serverId()) || !OwnerId.of("restudio.resync").equals(resource.owner())
                || !"function".equals(resource.resourceType().value()) || binding.revision() < 1L) {
                throw new IllegalStateException("Compatible Catalog Function Dependency Identity Is Invalid");
            }
            CoreState current = requireCurrent ? synchronizeCore(resource) : null;
            MutationRow selected = requireCurrent ? current == null ? null : mutation(current.mutationId())
                : compatibleCatalogHead(resource, sequence);
            long revision = requireCurrent ? current == null ? -1L : current.revision()
                : selected == null ? binding.revision() : selected.resultRevision();
            if (revision < binding.revision() || requireCurrent && (current.deleted()
                || current.activationState() != ResourceActivationState.ACTIVE
                || current.decoded().functionSourceDocument() == null
                || !target.equals(CoreCatalogCompatibilityRebind.graph(current.decoded()).catalogBinding()))) {
                throw new IllegalStateException("Compatible Catalog Function Dependency Is Not An Active Current Target");
            }
            if (revision == binding.revision()) {
                if (requireCurrent) {
                    requireCompatibleSignature(binding, current.decoded().functionSourceDocument().signature());
                }
                continue;
            }
            CoreGraphStorageBoundary.Decoded previous = null;
            for (MutationRow child : compatibleCatalogChain(resource, binding.revision(), revision, sequence)) {
                EvolutionReceipt proof = evolutionReceipt(child.mutationId());
                if (proof == null || !CoreCatalogCompatibilityRebind.registered(proof.registrationHash())
                    || !publishedCoreReceipt(child)) {
                    throw new IllegalStateException("Function Pin Advancement Requires Durable Catalog Only Source Evidence");
                }
                CoreGraphStorageBoundary.Decoded childSource = coreBoundary.decodeText(proof.sourceEnvelope(), resource);
                if (previous == null) {
                    if (childSource.envelope().assetRevision() != binding.revision()
                        || childSource.functionSourceDocument() == null) {
                        throw new IllegalStateException("Function Pin Source Revision Is Not Proven");
                    }
                    requireCompatibleSignature(binding, childSource.functionSourceDocument().signature());
                } else if (!sameCoreState(coreState(previous), coreState(childSource))) {
                    throw new IllegalStateException("Function Catalog Receipt Chain Is Not Contiguous");
                }
                previous = verifyCompatibleCatalogProjection(child, proof, false, path);
            }
            if (previous == null || previous.envelope().assetRevision() != revision
                || !target.equals(CoreCatalogCompatibilityRebind.graph(previous).catalogBinding())
                || requireCurrent && !sameCoreState(coreState(previous), current)) {
                throw new IllegalStateException("Function Catalog Receipt Chain Does Not Prove The Selected Head");
            }
            requireCompatibleSignature(binding, previous.functionSourceDocument().signature());
            if (revisions.putIfAbsent(resource, revision) != null) {
                throw new IllegalStateException("Compatible Catalog Function Dependency Is Duplicated");
            }
        }
        return Map.copyOf(revisions);
    }

    private static void requireCompatibleSignature(FunctionBinding binding, FunctionSignature signature) {
        if (!binding.function().equals(signature.function().resource())
            || !compatibleParameters(binding.inputs(), signature.inputs()) || !compatibleParameters(binding.outputs(), signature.outputs())) {
            throw new IllegalStateException("Function Pin Parameters Do Not Match The Proven Source Signature");
        }
    }

    private static boolean compatibleParameters(List<FunctionParameter> declared, List<FunctionParameterContract> parameters) {
        return declared.size() == parameters.size() && declared.stream().allMatch(parameter -> parameters.stream()
            .anyMatch(current -> current.id().equals(parameter.parameterId()) && current.type().equals(parameter.type())
                && Objects.equals(current.defaultValue(), parameter.defaultValue())));
    }

    private MutationRow compatibleCatalogHead(ServerResourceLocator resource, long sequence) {
        try {
            return storage.read().mutations.values().stream()
                .filter(row -> resource.canonicalText().equals(row.responseResource()) && row.status() == Status.APPLIED
                    && row.sequence() > 0L && row.sequence() < sequence)
                .max(Comparator.comparingLong(MutationRow::sequence)).orElse(null);
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Failed To Read Historical Function Catalog Head", failure);
        }
    }

    private List<MutationRow> compatibleCatalogChain(ServerResourceLocator resource, long sourceRevision,
            long targetRevision, long sequence) {
        try {
            List<MutationRow> receipts = storage.read().mutations.values().stream()
                .filter(row -> resource.canonicalText().equals(row.responseResource()) && row.status() == Status.APPLIED
                    && row.resultRevision() > sourceRevision && row.resultRevision() <= targetRevision
                    && row.sequence() > 0L && row.sequence() < (sequence == 0L ? Long.MAX_VALUE : sequence))
                .sorted(Comparator.comparingLong(MutationRow::resultRevision).thenComparingLong(MutationRow::sequence)).toList();
            long expectedRevision = Math.addExact(sourceRevision, 1L);
            for (MutationRow row : receipts) {
                if (row.resultRevision() != expectedRevision || row.expectedRevision() != expectedRevision - 1L) {
                    throw new IllegalStateException("Function Catalog Receipt History Has A Gap Or Collision");
                }
                expectedRevision = Math.addExact(expectedRevision, 1L);
            }
            if (expectedRevision != Math.addExact(targetRevision, 1L)) {
                throw new IllegalStateException("Function Catalog Receipt History Is Incomplete");
            }
            return receipts;
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Failed To Read Function Catalog Receipt History", failure);
        }
    }

    private EvolutionReceipt evolutionReceipt(UUID mutationId) {
        try {
            return storage.read().evolutions.get(mutationId);
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Failed To Read Core Catalog Evolution Proof", failure);
        }
    }

    private String evolutionEvidenceHash(UUID mutationId, String registrationHash, String sourceEnvelope,
                                         String targetBinding, String resultAssetHash) {
        String actor = CoreCatalogCompatibilityRebind.registered(registrationHash)
            ? CoreCatalogCompatibilityRebind.PROOF_ACTOR : CoreCatalogEvolution.registered(registrationHash).id();
        return StorageSafety.sha256(String.join("\n", actor, mutationId.toString(),
            registrationHash, sourceEnvelope, targetBinding, resultAssetHash));
    }

    private boolean publishedCoreReceipt(MutationRow row) {
        if (row != null) {
            try {
                if (startupSettled(row.mutationId())) return true;
            } catch (StorageFailure failure) {
                throw new IllegalStateException("Startup publication settlement is unavailable", failure);
            }
        }
        CoreTransitionProof proof = row == null ? null : uncheckedCoreTransitionProof(row.mutationId());
        return proof != null && proof.published() && proof.envelope() == null
            && proof.hash() != null && !proof.hash().isBlank();
    }

    private boolean provenCoreCatalogSource(CoreState source, MutationRow row) {
        return startupCoreSource(source) || validEvolutionSourceReceipt(source, row) || historicalLiveCoreCatalogSource(source, row);
    }

    private boolean compatibleCoreCatalogSource(CoreState source, MutationRow row) {
        return startupCoreSource(source) || (row == null ? historicalLiveCoreCatalogSource(source, row)
            : compatibleCoreCatalogSourceReceipt(source, row));
    }

    private boolean historicalLiveCoreCatalogSource(CoreState source, MutationRow row) {
        return row == null && source != null && !source.deleted() && source.decoded() != null
            && source.decoded().envelope().assetFormatVersion()
            == CoreGraphStorageBoundary.CURRENT_ASSET_FORMAT_VERSION;
    }

    private boolean validEvolutionSourceReceipt(CoreState source, MutationRow row) {
        if (!compatibleCoreCatalogSourceReceipt(source, row)) {
            return false;
        }
        if (publishedCoreReceipt(row)) {
            return validCoreCatalogRebindTransition(CoreCatalogCompatibilityRebind.graph(source.decoded()).catalogBinding(),
                row, uncheckedCoreTransitionProof(row.mutationId()), source);
        }
        return validAggregateEvolutionSource(source, row);
    }

    private boolean validAggregateEvolutionSource(CoreState source, MutationRow row) {
        return ("CREATE".equals(row.operation()) || "DUPLICATE".equals(row.operation()) || "RENAME".equals(row.operation()))
            && aggregateReceipt(row.mutationId()) != null
            && aggregatePublished(row.mutationId()) && validAggregateSource(source, row);
    }

    private boolean validAggregateSource(CoreState source, MutationRow row) {
        if (row != null && "DUPLICATE".equals(row.operation())) return validAggregateDuplicate(source, row);
        if (row != null && "RENAME".equals(row.operation())) {
            AggregateReceipt receipt = aggregateReceipt(row.mutationId());
            return compatibleCoreCatalogSourceReceipt(source, row) && receipt != null && receipt.metadata() != null
                && receipt.renameName() != null && hasDisplayName(receipt.metadata(), source.resource(), receipt.renameName())
                && row.fingerprint().equals(fingerprint(command(row), row.actorId()));
        }
        if (!compatibleCoreCatalogSourceReceipt(source, row)) {
            return false;
        }
        if (!"CREATE".equals(row.operation()) || row.expectedRevision() != 0L || row.resultRevision() < 1L
            || !row.mutationId().equals(source.mutationId()) || !row.requestedResource().equals(row.responseResource())
            || !row.responseResource().equals(row.targetResource()) || row.sourceResource() != null
            || row.targetActivationState() != null || row.preconditionHash() == null
            || (row.resultRevision() == 1L ? !row.preconditionHash().isEmpty()
                : !row.preconditionHash().matches("[0-9a-f]{64}"))
            || row.preconditionAssetHash() != null || row.preconditionCorePayloadHash() != null
            || row.preconditionCorePayloadKind() != null || row.resultPayload() == null) {
            return false;
        }
        AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
        CoreTransitionProof transition = uncheckedCoreTransitionProof(row.mutationId());
        if (aggregate == null || aggregate.metadata() == null
            || !projectMetadataResource().equals(aggregate.metadataResource())
            || transition == null
            || (transition.hash() == null ? transition.published() || transition.envelope() != null
                : !validCoreCatalogRebindTransition(CoreCatalogCompatibilityRebind.graph(source.decoded()).catalogBinding(),
                    row, transition, source))) {
            return false;
        }
        CoreGraphStorageBoundary.Decoded retained = coreBoundary.decode(
            CanonicalJson.canonicalBytes(corePayload(row.resultPayload())), source.resource());
        CanonicalPayload<Map<String, Object>> metadata = payloadCodec.canonicalize(
            payload(gson.fromJson(aggregate.metadata().payload(), Map.class)));
        return sameCoreState(source, coreState(retained))
            && payloadCodec.canonicalInput(corePayload(source.decoded())).equals(row.resultPayload())
            && metadata.checksum().canonicalText().equals(aggregate.metadata().payloadHash())
            && canonicalInput(metadata).equals(aggregate.metadata().payload())
            && row.fingerprint().equals(fingerprint(command(row), row.actorId()));
    }

    private boolean validAggregateDuplicate(CoreState source, MutationRow row) {
        AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
        if (!compatibleCoreCatalogSourceReceipt(source, row) || row.expectedRevision() < 1L || row.resultRevision() != 1L
            || row.sourceResource() == null || row.sourceResource().equals(row.responseResource())
            || !row.requestedResource().equals(row.responseResource()) || !row.responseResource().equals(row.targetResource())
            || row.targetActivationState() != null || row.resultPayload() == null || aggregate == null || aggregate.metadata() == null
            || !row.preconditionHash().matches("[0-9a-f]{64}")) return false;
        CoreState retained = coreState(coreBoundary.decodeText(row.resultPayload(), source.resource()));
        CanonicalPayload<Map<String, Object>> metadata = statePayload(aggregate.metadata());
        return sameCoreState(source, retained) && payloadCodec.canonicalInput(corePayload(retained.decoded())).equals(row.resultPayload())
            && metadata.checksum().canonicalText().equals(aggregate.metadata().payloadHash())
            && row.fingerprint().equals(fingerprint(command(row), row.actorId()))
            && validCoreCatalogRebindTransition(CoreCatalogCompatibilityRebind.graph(source.decoded()).catalogBinding(),
                row, uncheckedCoreTransitionProof(row.mutationId()), source);
    }

    private void recoverCommittedAggregateCreates() throws StorageFailure {
        if (recoveryBlocked) {
            return;
        }
        AuthorityState admitted = storage.read();
        List<MutationRow> unpublished = admitted.aggregateOutbox.values().stream()
            .filter(row -> !admitted.startupPending.containsKey(locator(row.responseResource())))
            .filter(row -> row.resultCorePayloadKind() == null ? "RENAME".equals(row.operation()) : coreAuthority.available()).toList();
        for (MutationRow row : unpublished) {
            try {
                ServerResourceLocator resource = locator(row.responseResource());
                if (isCoreResource(resource)) {
                    if (!validAggregateSource(aggregateCoreState(row), row)) {
                        throw new IllegalStateException("Unpublished aggregate Core receipt evidence is invalid");
                    }
                } else {
                    verifiedGenericReceipt(row);
                }
                if (!publishAggregateCommitted(row)) {
                    throw new IllegalStateException("Committed aggregate Core publication remains pending");
                }
            } catch (RuntimeException failure) {
                blockResourceRecovery(row, "Committed aggregate Core publication recovery failed: " + failure.getClass().getSimpleName());
            }
        }
    }

    private CoreTransitionProof uncheckedCoreTransitionProof(UUID mutationId) {
        try {
            return coreTransitionProof(mutationId);
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Failed To Read Core Transition Proof", failure);
        }
    }

    private record EvolutionReceipt(String registrationHash, String sourceEnvelope, String targetBinding,
                                    String resultAssetHash, String proofHash) {
    }

    private boolean compatibleCoreCatalogSourceReceipt(CoreState source, MutationRow receipt) {
        return receipt != null && receipt.status() == Status.APPLIED && receipt.sequence() > 0L
            && source.resource().canonicalText().equals(receipt.responseResource())
            && receipt.resultRevision() == source.revision()
            && source.mutationId().toString().equals(receipt.resultMutationId())
            && source.protocolHash().equals(receipt.resultHash()) && !receipt.resultDeleted()
            && receipt.resultActivationState() == source.activationState()
            && Objects.equals(source.assetHash(), receipt.resultAssetHash())
            && Objects.equals(source.corePayloadHash(), receipt.resultCorePayloadHash())
            && Objects.equals(source.corePayloadKind(), receipt.resultCorePayloadKind());
    }

    private String compatibleCoreCatalogFingerprint(CoreGraphStorageBoundary.Decoded source, CatalogBinding target,
                                                     UUID mutationId) {
        GraphDocument graph = CoreCatalogCompatibilityRebind.graph(source);
        return StorageSafety.sha256(String.join("\n", CoreCatalogCompatibilityRebind.ID,
            graph.resource().canonicalText(), Long.toString(source.envelope().assetRevision()),
            source.envelope().assetMutationId(), source.envelope().assetHash().canonicalText(),
            graph.catalogBinding().canonicalText(), target.canonicalText(), mutationId.toString()));
    }

    private boolean validCoreCatalogRebindTransition(CatalogBinding target, MutationRow row,
                                                       CoreTransitionProof proof, CoreState exactState) {
        if (proof == null || proof.hash() == null || proof.hash().isBlank()
            || proof.published() && proof.envelope() != null
            || !proof.published() && (proof.envelope() == null || proof.envelope().isBlank())) {
            return false;
        }
        try {
            ContentHash storedHash = new ContentHash(proof.hash());
            if (exactState != null) {
                CoreResourceMutationTransition expected = coreTransition(exactState, row.actorId());
                return expected.checkpoint().canonicalEnvelopeHash().equals(storedHash)
                    && (proof.envelope() == null || expected.canonicalEnvelope().equals(proof.envelope()));
            }
            if (row.resultDeleted()) {
                String envelope = new String(coreBoundary.encodeTombstone(locator(row.responseResource()),
                    row.resultRevision(), row.mutationId(), new ContentHash(row.resultCorePayloadHash())),
                    StandardCharsets.UTF_8);
                CoreResourceMutationTransition expected = new CoreResourceMutationTransition(
                    locator(row.responseResource()), row.resultRevision(), row.mutationId(), true, null,
                    row.actorId(), envelope);
                return expected.checkpoint().canonicalEnvelopeHash().equals(storedHash)
                    && (proof.envelope() == null || expected.canonicalEnvelope().equals(proof.envelope()));
            }
            if (proof.envelope() != null) {
                StoredCoreTransition stored = new StoredCoreTransition(row, proof.envelope(), storedHash);
                CoreResourceMutationTransition transition = storedCoreTransition(stored);
                CoreState state = coreState(coreBoundary.decodeText(transition.canonicalEnvelope(), transition.locator()));
                return matchesCoreOutcome(state, row) && target.equals(
                    CoreCatalogCompatibilityRebind.graph(state.decoded()).catalogBinding());
            }
            return validPublishedLiveReceiptAuthority(row, proof);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private boolean validPublishedLiveReceiptAuthority(MutationRow row, CoreTransitionProof proof) {
        return row.status() == Status.APPLIED && !row.resultDeleted() && row.resultPayload() == null
            && row.mutationId().toString().equals(row.resultMutationId()) && proof.published()
            && proof.envelope() == null;
    }

    private CoreTransitionProof coreTransitionProof(UUID mutationId) throws StorageFailure {
        AuthorityState admitted = storage.read();
        return admitted.mutations.containsKey(mutationId)
            ? admitted.transitions.getOrDefault(mutationId, new CoreTransitionProof(null, null, false)) : null;
    }

    private void recoverCoreRevisionSkews() throws StorageFailure, IOException {
        if (!coreAuthority.available() || recoveryBlocked) {
            return;
        }
        long started = TemporaryLifecycleDiagnostics.start();
        List<State> states = storage.read().states.values().stream()
            .filter(state -> !state.deleted() && state.payload() == null && state.assetHash() != null
                && state.corePayloadHash() != null && state.corePayloadKind() != null && isCoreResource(state.resource()))
            .sorted(Comparator.comparing(state -> state.resource().canonicalText())).toList();
        int repaired = 0;
        for (State source : states) {
            CoreState coordinated = null;
            try {
                coordinated = coreAuthority.load(source.resource()).map(this::coreState).orElse(null);
            } catch (IllegalStateException invalid) {
                coordinated = null;
            }
            if (coordinated != null && sameCoreState(source, corePersistedState(coordinated))) {
                continue;
            }
            if (recoverInactiveActivation(source, coordinated)) {
                repaired++;
                continue;
            }
            MutationRow sourceReceipt = mutation(source.mutationId());
            requireCoreRevisionRepairSourceReceipt(source, sourceReceipt);
            UUID repairMutationId = coreRevisionRepairMutationId(source);
            if (coordinated != null) {
                requireCoreRevisionRepairResult(source, coordinated, repairMutationId);
            }
            MutationRow collision = mutation(repairMutationId);
            if (collision != null) {
                throw new IllegalStateException("Core revision repair mutation ID is already registered");
            }
            CoreGraphResourceAuthority.CoreRevisionRepairSource repairSource =
                new CoreGraphResourceAuthority.CoreRevisionRepairSource(source.revision(), source.mutationId(),
                    new ContentHash(source.assetHash()), new ContentHash(source.corePayloadHash()),
                    source.corePayloadKind(), source.activationState());
            Optional<CoreGraphResourceAuthority.CoreRevisionRepairResult> recovery = coreAuthority.repairRevisionSkew(
                source.resource(), repairSource, repairMutationId);
            if (recovery.isEmpty()) {
                continue;
            }
            CoreState repairedState = coreState(recovery.orElseThrow().repaired());
            requireCoreRevisionRepairResult(source, repairedState, repairMutationId);
            commitCoreRevisionRepair(source, repairedState, repairMutationId);
            repaired++;
        }
        TemporaryLifecycleDiagnostics.event("core_revision_repair", started,
            TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, null, null, null,
                null, null, authorityEpoch.current(), null), "outcome", "complete", "inspectedCount", states.size(),
                "repairedCount", repaired));
    }

    private State activationState(State state, ResourceActivationState activation) {
        return new State(state.resource(), state.revision(), state.mutationId(), state.payloadHash(), state.deleted(),
            state.payload(), activation, state.assetHash(), state.corePayloadHash(), state.corePayloadKind());
    }

    private MutationRow activationReceipt(MutationRow row, ResourceActivationState activation) {
        return new MutationRow(row.mutationId(), row.actorId(), row.fingerprint(), row.operation(), row.requestedResource(),
            row.responseResource(), row.sourceResource(), row.targetResource(), row.targetActivationState(), row.expectedRevision(),
            row.preconditionHash(), row.status(), row.resultRevision(), row.resultMutationId(), row.resultHash(), row.resultDeleted(),
            activation, row.resultPayload(), row.sequence(), row.errorCode(), row.errorMessage(), row.createdAt(), row.updatedAt(),
            row.preconditionAssetHash(), row.preconditionCorePayloadHash(), row.preconditionCorePayloadKind(), row.resultAssetHash(),
            row.resultCorePayloadHash(), row.resultCorePayloadKind());
    }

    private boolean recoverInactiveActivation(State source, CoreState coordinated) throws StorageFailure, IOException {
        if (coordinated == null || coordinated.activationState() != ResourceActivationState.INACTIVE
            || source.activationState() != ResourceActivationState.ACTIVE
            || !sameCoreState(activationState(source, ResourceActivationState.INACTIVE), corePersistedState(coordinated))) {
            return false;
        }
        MutationRow receipt = mutation(source.mutationId());
        requireCoreRevisionRepairSourceReceipt(source, receipt);
        if (!validAggregateSource(coordinated, activationReceipt(receipt, ResourceActivationState.INACTIVE))) {
            return false;
        }
        if (!storage.idle()) {
            throw new StorageFailure("Inactive activation reconciliation requires its own transaction");
        }
        storage.begin();
        Throwable primary = null;
        try {
            if (!sameCoreState(source, state(source.resource()))) {
                throw new IOException("Activation metadata changed before reconciliation");
            }
            if (!receipt.equals(mutation(source.mutationId()))) {
                throw new IOException("Activation evidence changed before reconciliation");
            }
            writeState(activationState(source, ResourceActivationState.INACTIVE));
            writeMutation(activationReceipt(receipt, ResourceActivationState.INACTIVE), true);
            storage.commit();
        } catch (StorageFailure | IOException | RuntimeException | Error failure) {
            primary = failure;
            try {
                storage.rollback();
            } catch (StorageFailure cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        } finally {
            try {
                storage.end();
            } catch (StorageFailure cleanup) {
                if (primary == null) throw cleanup;
                primary.addSuppressed(cleanup);
            }
        }
        Log.warn("Reconciled inconsistent activation to inactive for " + source.resource().canonicalText()
            + " at revision " + source.revision() + ". Original mutation " + source.mutationId() + " was preserved.");
        return true;
    }

    private void requireCoreRevisionRepairSourceReceipt(State source, MutationRow receipt) {
        if (receipt == null || receipt.status() != Status.APPLIED || receipt.sequence() < 1L
            || !source.resource().canonicalText().equals(receipt.responseResource())
            || receipt.resultRevision() != source.revision()
            || !source.mutationId().toString().equals(receipt.resultMutationId())
            || !source.payloadHash().equals(receipt.resultHash()) || receipt.resultDeleted()
            || receipt.resultActivationState() != source.activationState()
            || !Objects.equals(source.assetHash(), receipt.resultAssetHash())
            || !Objects.equals(source.corePayloadHash(), receipt.resultCorePayloadHash())
            || !Objects.equals(source.corePayloadKind(), receipt.resultCorePayloadKind())) {
            throw new IllegalStateException("Core revision repair source is not bound to its exact applied receipt: "
                + source.resource().canonicalText());
        }
    }

    private UUID coreRevisionRepairMutationId(State source) {
        String seed = String.join("\n", serverId.canonicalText(), source.resource().canonicalText(),
            Long.toString(source.revision()), source.mutationId().toString(), source.payloadHash(), source.assetHash(),
            source.corePayloadHash(), source.corePayloadKind(), source.activationState().wireName());
        return IdentityCodec.deterministicUuid("core-revision-skew-repair-v1", seed);
    }

    private void requireCoreRevisionRepairResult(State source, CoreState repaired, UUID repairMutationId) {
        if (!source.resource().equals(repaired.resource())
            || repaired.revision() != Math.addExact(source.revision(), 1L)
            || !repairMutationId.equals(repaired.mutationId()) || repaired.deleted()
            || repaired.activationState() != source.activationState()
            || !source.corePayloadKind().equals(repaired.corePayloadKind())) {
            throw new IllegalStateException("Core revision repair result does not preserve the authoritative payload");
        }
    }

    private void commitCoreRevisionRepair(State source, CoreState repaired, UUID repairMutationId) throws StorageFailure {
        State current = state(source.resource());
        if (!sameCoreState(source, current)) {
            throw new IllegalStateException("Core revision repair source changed before receipt commit");
        }
        long now = Instant.now().toEpochMilli();
        String fingerprint = StorageSafety.sha256(String.join("\n", "core-revision-skew-repair-v1",
            source.resource().canonicalText(), Long.toString(source.revision()), source.mutationId().toString(),
            source.payloadHash(), source.assetHash(), source.corePayloadHash(), repairMutationId.toString()));
        MutationRow row = new MutationRow(repairMutationId, CORE_REVISION_REPAIR_ACTOR, fingerprint, "SAVE",
            source.resource().canonicalText(), source.resource().canonicalText(), null,
            source.resource().canonicalText(), source.activationState(), source.revision(), source.payloadHash(),
            Status.APPLIED, repaired.revision(), repairMutationId.toString(), repaired.protocolHash(), false,
            repaired.activationState(), null, nextSequence(), "", "", now, now, source.assetHash(),
            source.corePayloadHash(), source.corePayloadKind(), repaired.assetHash(), repaired.corePayloadHash(),
            repaired.corePayloadKind());
        storage.begin();
        try {
            writeState(corePersistedState(repaired));
            writeMutation(row, false);
            storage.update(candidate -> candidate.transitions.put(repairMutationId, new CoreTransitionProof(null, null, true)));
            storage.commit();
        } catch (StorageFailure exception) {
            rollback();
            throw exception;
        } finally {
            endTransaction();
        }
    }

    private boolean sameCoreState(State first, State second) {
        return first != null && second != null && first.resource().equals(second.resource())
            && first.revision() == second.revision() && first.mutationId().equals(second.mutationId())
            && first.deleted() == second.deleted() && first.activationState() == second.activationState()
            && Objects.equals(first.payloadHash(), second.payloadHash())
            && Objects.equals(first.assetHash(), second.assetHash())
            && Objects.equals(first.corePayloadHash(), second.corePayloadHash())
            && Objects.equals(first.corePayloadKind(), second.corePayloadKind())
            && Objects.equals(first.payload(), second.payload());
    }

    private Set<ServerResourceLocator> recoverCommittedCoreTransitions() throws StorageFailure {
        long started = TemporaryLifecycleDiagnostics.start();
        List<StoredCoreTransition> unpublished = new ArrayList<>();
        Set<ServerResourceLocator> blocked = new LinkedHashSet<>();
        recoverStartupPublications();
        AuthorityState admitted = storage.read();
        blocked.addAll(admitted.startupPending.keySet());
        for (MutationRow row : admitted.coreOutbox.values()) {
            if (blocked.contains(locator(row.responseResource()))) continue;
            CoreTransitionProof proof = admitted.transitions.get(row.mutationId());
            unpublished.add(new StoredCoreTransition(row, proof.envelope(), new ContentHash(proof.hash())));
        }
        for (StoredCoreTransition stored : unpublished) {
            ServerResourceLocator resource = locator(stored.row().responseResource());
            try {
                verifyEvolutionReceipt(stored.row(), false);
                CoreResourceMutationTransition transition = storedCoreTransition(stored);
                if (blocked.contains(transition.locator())) {
                    continue;
                }
                CoreResourceMutationBus.Publication publication = publishCoreTransition(stored.row(), transition, true);
                if (publication == CoreResourceMutationBus.Publication.FAILED
                    || publication == CoreResourceMutationBus.Publication.STALE) {
                    blocked.add(transition.locator());
                }
            } catch (RuntimeException failure) {
                blocked.add(resource);
                blockResourceRecovery(stored.row(), "Committed Core resource transition is awaiting delivery: " + safeMessage(failure));
            }
        }
        blocked.addAll(recoverCommittedGenericMutations());
        Set<ServerResourceLocator> result = Set.copyOf(blocked);
        TemporaryLifecycleDiagnostics.event("committed_transition_recovery", started,
            TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(serverId, null, null, null,
                null, null, authorityEpoch.current(), null), "outcome", "complete", "unpublishedCount", unpublished.size(),
                "blockedCount", result.size()));
        return result;
    }

    private void restoreCommittedCoreTransitionHighWater() throws StorageFailure {
        loadSettledEvolutionProofs();
        AuthorityState admitted = storage.read();
        for (MutationRow row : orderedMutations(admitted)) {
            CoreTransitionProof proof = admitted.transitions.get(row.mutationId());
            if (row.status() != Status.APPLIED || row.sequence() < 1L || proof == null || !proof.published() || proof.hash() == null) continue;
            StartupSettlement adoption = admitted.startup.get(locator(row.responseResource()));
            if (adoption != null && row.sequence() < adoption.sequence() && row.resultRevision() <= adoption.after().revision()) continue;
            verifyEvolutionReceipt(row, false);
            CoreResourceMutationCheckpoint checkpoint = new CoreResourceMutationCheckpoint(locator(row.responseResource()),
                row.resultRevision(), UUID.fromString(row.resultMutationId()), row.resultDeleted(),
                row.resultDeleted() ? null : row.resultActivationState(), normalizeActor(row.actorId()), new ContentHash(proof.hash()));
            registry.restoreCoreMutationHighWater(checkpoint);
        }
        for (StartupSettlement settlement : admitted.startup.values()) {
            CoreTransitionProof proof = settlement.transition();
            if (!settlement.published() || proof == null) continue;
            State after = settlement.after();
            registry.restoreCoreMutationHighWater(new CoreResourceMutationCheckpoint(after.resource(), after.revision(),
                after.mutationId(), after.deleted(), after.activationState(), STARTUP_ACTOR, new ContentHash(proof.hash())));
        }
        saveSettledEvolutionProofs();
    }

    private CoreResourceMutationTransition storedCoreTransition(StoredCoreTransition stored) {
        MutationRow row = stored.row();
        CorePublicationKey key = corePublicationKey(row, stored.canonicalEnvelopeHash());
        CorePublication cached = corePublications.get(key.resource());
        if (cached != null && cached.key().equals(key)) {
            return cached.transition();
        }
        boolean deleted = row.resultDeleted();
        CoreResourceMutationTransition transition = new CoreResourceMutationTransition(
            locator(row.responseResource()), row.resultRevision(), UUID.fromString(row.resultMutationId()), deleted,
            deleted ? null : row.resultActivationState(), row.actorId(), stored.canonicalEnvelope());
        if (!transition.checkpoint().canonicalEnvelopeHash().equals(stored.canonicalEnvelopeHash())) {
            throw new IllegalStateException("Stored Core resource transition hash does not match its canonical envelope");
        }
        if (!row.mutationId().toString().equals(row.resultMutationId())) {
            throw new IllegalStateException("Stored Core resource transition mutation identity is invalid");
        }
        if (deleted) {
            CoreGraphStorageBoundary.CoreGraphTombstone tombstone = coreBoundary.decodeTombstone(
                transition.canonicalEnvelope().getBytes(StandardCharsets.UTF_8), transition.locator());
            if (!tombstone.payloadHash().canonicalText().equals(row.resultCorePayloadHash())) {
                throw new IllegalStateException("Stored Core resource tombstone differs from its receipt");
            }
        } else if (!matchesCoreOutcome(coreState(coreBoundary.decodeText(transition.canonicalEnvelope(),
            transition.locator())), row)) {
            throw new IllegalStateException("Stored Core resource transition differs from its receipt");
        }
        corePublications.put(key.resource(), new CorePublication(key, transition));
        return transition;
    }

    private CorePublicationKey corePublicationKey(MutationRow row, ContentHash envelopeHash) {
        try {
            return new CorePublicationKey(locator(row.responseResource()), authorityEpoch.current(), dataVersion(),
                row.resultRevision(), row.mutationId(), row.resultDeleted(), row.resultActivationState(),
                normalizeActor(row.actorId()), row.resultHash(), row.resultAssetHash(), row.resultCorePayloadHash(),
                row.resultCorePayloadKind(), envelopeHash);
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Failed To Read Committed Core Publication Identity", failure);
        }
    }

    private void retainCoreTransition(MutationRow row, CoreResourceMutationTransition transition) {
        CorePublicationKey key = corePublicationKey(row, transition.checkpoint().canonicalEnvelopeHash());
        corePublications.put(key.resource(), new CorePublication(key, transition));
    }

    private MutationRow recoverInspectedMutation(MutationRow row) {
        try {
            if (row.status() == Status.PENDING && !recoveryBlocked && !catalogSettlementPending) {
                Command command = command(row);
                List<FlowResourceKey> keys = mutationKeys(command);
                if (!keys.isEmpty() && !hasDuplicateKeys(keys)) {
                    Optional<FlowResourceMutationLease> acquired = registry.mutationAdmission().tryAcquire(keys,
                        row.mutationId().toString(), FlowResourceMutationAdmission.AdmissionKind.NEW);
                    if (acquired.isPresent()) try (FlowResourceMutationLease lease = acquired.orElseThrow()) {
                        if (isCoreResource(command.responseResource()) && !command.aggregate()) recoverCore(row, lease);
                        else recover(row, lease);
                    }
                }
            }
            MutationRow current = mutation(row.mutationId());
            if (current == null) throw new IllegalStateException("Original Mutation Receipt Is Missing");
            if (current.status() == Status.APPLIED) {
                recoverCommittedCoreTransitions();
                if (aggregateReceipt(current.mutationId()) != null) publishAggregateCommitted(current);
            }
            return current;
        } catch (StorageFailure | RuntimeException failure) {
            Log.error("Original resource mutation remains available for recovery: " + row.mutationId(), failure);
            MutationRow current = mutation(row.mutationId());
            return current == null ? row : current;
        }
    }

    private ProtocolEnvelopeDispatchResult reconcilePending(ProtocolEnvelope<Map<String, Object>> envelope, Command command,
                                                              MutationRow row, FlowResourceMutationLease lease) {
        try {
            if (isCoreResource(command.responseResource()) && !command.aggregate()) {
                recoverCore(row, lease);
            } else {
                recover(row, lease);
            }
        } catch (RuntimeException exception) {
            blockResourceRecovery(row, "Pending resource mutation " + row.mutationId() + " cannot be reconciled: " + safeMessage(exception));
            return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                "Resource mutation recovery is blocked");
        }
        MutationRow reconciled = mutation(row.mutationId());
        if (reconciled == null) {
            blockRecovery("Pending resource mutation " + row.mutationId() + " has no durable receipt after recovery");
            return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                "Resource mutation recovery is blocked");
        }
        return storedResponse(envelope, command.kind(), reconciled);
    }

    private ProtocolEnvelopeDispatchResult mutateCore(ProtocolEnvelope<Map<String, Object>> envelope, Command command,
                                                       String clientId, MutationRow previous,
                                                       String requestFingerprint) {
        if (!coreAuthority.available()) {
            return unavailable(ProtocolRejectionCode.RESOURCE_DURABILITY_UNAVAILABLE,
                "Core graph resource authority is unavailable");
        }
        List<FlowResourceKey> keys = mutationKeys(command);
        if (keys.isEmpty() || hasDuplicateKeys(keys)) {
            return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_FAILED,
                "The Core graph mutation key set must contain unique typed resource keys");
        }
        Optional<FlowResourceMutationLease> acquired = registry.mutationAdmission().tryAcquire(keys,
            command.mutationId().toString(), FlowResourceMutationAdmission.AdmissionKind.NEW);
        if (acquired.isEmpty()) {
            TemporaryLifecycleDiagnostics.event("mutation_admission", 0L,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, envelope, null), "outcome", "busy", "keyCount", keys.size()));
            return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                "The resource mutation is already admitted");
        }
        TemporaryLifecycleDiagnostics.event("mutation_admission", 0L,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, envelope, null), "outcome", "acquired", "keyCount", keys.size()));
        FlowResourceMutationLease lease = acquired.get();
        try {
            if (previous != null && previous.fingerprint().equals(requestFingerprint)) {
                if (previous.status() == Status.PENDING) {
                    return reconcilePending(envelope, command, previous, lease);
                }
                return storedResponse(envelope, command.kind(), previous);
            }
            if (hasOtherPendingMutation(command)) {
                return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                    "An earlier mutation for this resource is awaiting durable recovery");
            }
            if (adapter(projectMetadataResource()) != null) {
                synchronize(projectMetadataResource());
            }
            CoreState current = synchronizeCore(command.responseResource());
            CoreOutcome outcome = coreOutcome(command, current);
            if (legacyInactive(envelope, outcome.activationState(), outcome.deleted())) {
                return rejectInactiveLegacyResource();
            }
            if (outcome.status() != Status.PENDING) {
                MutationRow terminal = insertCoreTerminal(command, clientId, requestFingerprint, outcome);
                return storedResponse(envelope, command.kind(), terminal);
            }
            MutationRow pending = insertCorePending(command, clientId, requestFingerprint, outcome);
            try (AssetMutationEffect effect = new AssetMutationEffect()) {
                if (!coreAuthority.tracksMutationEffects()) AssetMutationEffect.entering();
                try {
                    applyCore(command, outcome);
                } catch (RuntimeException failure) {
                    if (effect.possible()) return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                        "Resource mutation is awaiting durable recovery");
                    MutationRow rejected = failure instanceof CoreGraphMutationValidationException validation
                        ? finishCoreValidationRejected(pending, validation)
                        : finishRejected(pending, ProtocolRejectionCode.RESOURCE_MUTATION_FAILED.legacyValue(), safeMessage(failure));
                    return storedResponse(envelope, command.kind(), rejected);
                }
            }
            try {
                CoreState after = coreAppliedState(command, outcome);
                verifyCorePostApply(command, outcome, after);
                MutationRow committed = commitCoreApplied(pending, after);
                return storedResponse(envelope, command.kind(), committed);
            } catch (RuntimeException exception) {
                blockResourceRecovery(pending, "Core graph mutation " + pending.mutationId()
                    + " cannot be committed: " + safeMessage(exception));
                return unavailable(ProtocolRejectionCode.RESOURCE_RECOVERY_BLOCKED,
                    "Resource mutation recovery is blocked");
            }
        } finally {
            lease.close();
        }
    }

    private CoreOutcome coreOutcome(Command command, CoreState current) {
        return switch (command.operationName()) {
            case "CREATE" -> current != null && !current.deleted()
                ? coreTerminal(Status.CONFLICT, current)
                : corePending(command, current, coreState(decodeCorePayload(command, current == null ? 0L : current.revision())));
            case "SAVE" -> current == null || current.deleted()
                ? coreTerminal(Status.NOT_FOUND, current)
                : current.revision() != command.expectedRevision()
                    ? coreTerminal(Status.REVISION_CONFLICT, current)
                    : corePending(command, current, coreState(decodeCorePayload(command, current.revision())));
            case "DELETE" -> current == null || current.deleted()
                ? coreTerminal(Status.NOT_FOUND, current)
                : current.revision() != command.expectedRevision()
                    ? coreTerminal(Status.REVISION_CONFLICT, current)
                    : coreDeletePending(command, current);
            case "ACTIVATE" -> current == null || current.deleted()
                ? coreTerminal(Status.NOT_FOUND, current)
                : current.revision() != command.expectedRevision()
                    ? coreTerminal(Status.REVISION_CONFLICT, current)
                    : current.activationState() == command.activationState()
                        ? coreTerminal(Status.APPLIED, current)
                        : coreActivatePending(command, current);
            case "DUPLICATE" -> coreDuplicateOutcome(command, current);
            default -> throw new IllegalArgumentException("Core graph operation is not supported by the durable authority");
        };
    }

    private CoreOutcome corePending(Command command, CoreState precondition, CoreState desired) {
        if (desired == null || desired.deleted()) {
            throw new IllegalStateException("A Core graph mutation requires a live result");
        }
        return new CoreOutcome(Status.PENDING, precondition, desired, desired.protocolHash(), desired.assetHash(),
            desired.corePayloadHash(), desired.corePayloadKind(), false, desired.revision(), desired.mutationId(),
            desired.activationState(), desired.payload());
    }

    private CoreOutcome coreDeletePending(Command command, CoreState current) {
        CoreState desired = new CoreState(command.responseResource(), resultRevision(current.revision()), command.mutationId(),
            current.protocolHash(), current.assetHash(), current.corePayloadHash(), current.corePayloadKind(), true,
            null, null, null);
        return new CoreOutcome(Status.PENDING, current, desired, desired.protocolHash(), desired.assetHash(),
            desired.corePayloadHash(), desired.corePayloadKind(), true, desired.revision(), desired.mutationId(), null, null);
    }

    private CoreOutcome coreDuplicateOutcome(Command command, CoreState current) {
        CoreState source = synchronizeCore(command.source());
        if (source == null || source.deleted()) {
            return coreTerminal(Status.NOT_FOUND, source);
        }
        if (source.revision() != command.expectedRevision()) {
            return coreTerminal(Status.REVISION_CONFLICT, source);
        }
        if (current != null) {
            return coreTerminal(Status.CONFLICT, current);
        }
        return corePending(command, source, duplicateCoreState(command, source));
    }

    private CoreState duplicateCoreState(Command command, CoreState source) {
        CoreGraphStorageBoundary.Decoded decoded = source.decoded();
        if (decoded == null) {
            decoded = coreAuthority.load(command.source()).orElseThrow(() ->
                new IllegalStateException("The duplicate source Core graph is unavailable"));
        }
        ResourceActivationState activation = decoded.envelope().assetActivationState();
        if (activation == null) {
            activation = ResourceActivationState.ACTIVE;
        }
        CoreGraphStorageBoundary.AssetMetadata metadata = new CoreGraphStorageBoundary.AssetMetadata(
            command.responseResource().resourceType().value(), 1L, command.mutationId(), activation);
        CoreResourceCopies.Callables callables = null;
        CatalogBinding copyBinding = decoded.graphDocument() != null ? decoded.graphDocument().catalogBinding()
            : decoded.functionSourceDocument().graph().catalogBinding();
        if (command.copies().keySet().stream().anyMatch(resource -> "function".equals(resource.resourceType().value()))) {
            CatalogSnapshot catalog = coreAuthority.activeCopyCatalog().orElseThrow(() ->
                new IllegalStateException("Copy Requires The Current Callable Catalog"));
            copyBinding = new CatalogBinding(catalog.generation(), catalog.contentChecksum(), catalog.bindingManifestHash());
            Map<ServerResourceLocator, Long> revisions = new LinkedHashMap<>();
            for (ServerResourceLocator target : command.copies().values()) {
                if ("function".equals(target.resourceType().value())) {
                    coreAuthority.state(target).filter(state -> state.envelope() != null)
                        .ifPresent(state -> revisions.put(target, state.revision()));
                }
            }
            callables = CoreResourceCopies.callables(copyBinding, catalog.canonicalContent(), revisions);
        }
        CoreGraphStorageBoundary.Decoded duplicated;
        if (decoded.graphDocument() != null) {
            GraphDocument graph = command.copies().isEmpty()
                ? rebaseGraphResource(decoded.graphDocument(), command.responseResource(), 1L)
                : CoreResourceCopies.graph(decoded.graphDocument(), command.responseResource(), 1L,
                    copyBinding, command.copies(), callables);
            duplicated = coreBoundary.decode(coreBoundary.encode(graph, metadata, command.responseResource()),
                command.responseResource());
        } else {
            FunctionSourceDocument function = command.copies().isEmpty()
                ? rebaseFunctionResource(decoded.functionSourceDocument(), command.responseResource(), 1L)
                : CoreResourceCopies.function(decoded.functionSourceDocument(), command.responseResource(), 1L,
                    copyBinding, command.copies(), callables);
            duplicated = coreBoundary.decode(coreBoundary.encode(function, metadata, command.responseResource()),
                command.responseResource());
        }
        coreAuthority.validateSave(command.responseResource(), duplicated);
        CoreState desired = coreState(duplicated);
        if (desired.revision() != 1L || !command.mutationId().equals(desired.mutationId())
            || !command.responseResource().equals(desired.resource())) {
            throw new IllegalStateException("The duplicated Core graph did not preserve the requested target identity");
        }
        return desired;
    }

    private CoreOutcome coreActivatePending(Command command, CoreState current) {
        CoreGraphStorageBoundary.Decoded projected = projectCoreActivation(command.responseResource(), current,
            command.activationState(), command.mutationId(), resultRevision(current.revision()));
        CoreState desired = coreState(projected);
        return corePending(command, current, desired);
    }

    private CoreOutcome coreTerminal(Status status, CoreState current) {
        return new CoreOutcome(status, null, current, current == null ? null : current.protocolHash(),
            current == null ? null : current.assetHash(), current == null ? null : current.corePayloadHash(),
            current == null ? null : current.corePayloadKind(), current != null && current.deleted(),
            current == null ? 0L : current.revision(), current == null ? null : current.mutationId(),
            current == null ? null : current.activationState(), null);
    }

    private CoreGraphStorageBoundary.Decoded decodeCorePayload(Command command, long currentRevision) {
        if (command.payload() == null || command.payloadHash() == null) {
            throw new IllegalArgumentException("Core graph payload is required");
        }
        CanonicalPayload<Map<String, Object>> canonical = payloadCodec.canonicalize(command.payload());
        if (!command.payloadHash().equals(canonical.checksum())) {
            throw new IllegalArgumentException("Core graph protocol payload checksum does not match its canonical payload");
        }
        CoreGraphStorageBoundary.Decoded decoded = coreBoundary.decode(CanonicalJson.canonicalBytes(canonical.value()),
            command.responseResource());
        long expectedRevision = resultRevision(currentRevision);
        if (decoded.envelope().assetRevision() != expectedRevision
            || !command.mutationId().toString().equals(decoded.envelope().assetMutationId())) {
            throw new IllegalArgumentException("Core graph envelope revision or mutation ID does not match the request");
        }
        if (!command.responseResource().resourceType().value().equals(decoded.envelope().resourceType())) {
            throw new IllegalArgumentException("Core graph envelope resource type does not match the locator");
        }
        coreAuthority.validateSave(command.responseResource(), decoded);
        return decoded;
    }

    private CoreGraphStorageBoundary.Decoded projectCoreActivation(ServerResourceLocator resource, CoreState current,
                                                                     ResourceActivationState activationState, UUID mutationId,
                                                                     long revision) {
        CoreGraphStorageBoundary.AssetMetadata metadata = new CoreGraphStorageBoundary.AssetMetadata(
            resource.resourceType().value(), revision, mutationId, activationState);
        if (current.decoded().graphDocument() != null) {
            GraphDocument graph = rebaseGraphRevision(current.decoded().graphDocument(), revision);
            return coreBoundary.decode(coreBoundary.encode(graph, metadata, resource), resource);
        }
        FunctionSourceDocument source = rebaseFunctionRevision(current.decoded().functionSourceDocument(), revision);
        return coreBoundary.decode(coreBoundary.encode(source, metadata, resource), resource);
    }

    private Command normalizeAggregateCoreCreate(Command command, State current) {
        if (!"CREATE".equals(command.operationName()) || command.presentation() == null
            || !isCoreResource(command.responseResource()) || current != null && !current.deleted()) {
            return command;
        }
        CanonicalPayload<Map<String, Object>> submitted = payloadCodec.canonicalize(command.payload());
        if (!submitted.checksum().equals(command.payloadHash())) {
            throw new IllegalArgumentException("Core graph protocol payload checksum does not match its canonical payload");
        }
        CoreGraphStorageBoundary.Decoded decoded = coreBoundary.decode(CanonicalJson.canonicalBytes(submitted.value()),
            command.responseResource());
        if (!command.mutationId().toString().equals(decoded.envelope().assetMutationId())) {
            throw new IllegalArgumentException("Core graph envelope mutation ID does not match the request");
        }
        long revision = resultRevision(current == null ? 0L : current.revision());
        CoreGraphStorageBoundary.AssetMetadata metadata = new CoreGraphStorageBoundary.AssetMetadata(
            command.responseResource().resourceType().value(), revision, command.mutationId(),
            decoded.envelope().assetActivationState());
        CoreGraphStorageBoundary.Decoded rebased;
        if (decoded.graphDocument() != null) {
            rebased = coreBoundary.decode(coreBoundary.encode(rebaseGraphRevision(decoded.graphDocument(), revision), metadata,
                command.responseResource()), command.responseResource());
        } else {
            rebased = coreBoundary.decode(coreBoundary.encode(rebaseFunctionRevision(decoded.functionSourceDocument(), revision),
                metadata, command.responseResource()), command.responseResource());
        }
        CanonicalPayload<Map<String, Object>> canonical = payloadCodec.canonicalize(corePayload(rebased));
        return new Command(command.operationName(), command.resource(), command.source(), command.responseResource(),
            command.mutationId(), command.expectedRevision(), canonical.value(), canonical.checksum(),
            command.activationState(), command.presentation());
    }

    private GraphDocument rebaseGraphRevision(GraphDocument graph, long revision) {
        return rebaseGraphResource(graph, graph.resource(), revision);
    }

    private GraphDocument rebaseGraphResource(GraphDocument graph, ServerResourceLocator resource, long revision) {
        return new GraphDocument(graph.schemaVersion(), resource, revision, graph.catalogBinding(),
            graph.requiredCapabilities(), graph.nodes(), graph.connections(), graph.passthroughs(), graph.variables(), graph.functions(),
            graph.unknown());
    }

    private FunctionSourceDocument rebaseFunctionRevision(FunctionSourceDocument source, long revision) {
        return rebaseFunctionResource(source, source.graph().resource(), revision);
    }

    private FunctionSourceDocument rebaseFunctionResource(FunctionSourceDocument source, ServerResourceLocator resource,
                                                          long revision) {
        GraphDocument graph = rebaseGraphResource(source.graph(), resource, revision);
        FunctionSignature signature = source.signature();
        FunctionSignature rebased = new FunctionSignature(new FunctionLocator(resource), new FunctionRevision(revision),
            signature.inputs(), signature.outputs(), signature.unknown());
        return new FunctionSourceDocument(rebased, graph, source.unknown());
    }

    private void applyCore(Command command, CoreOutcome outcome) {
        ServerResourceLocator resource = command.responseResource();
        switch (command.operationName()) {
            case "CREATE", "SAVE", "DUPLICATE" -> coreAuthority.save(resource, CanonicalJson.canonicalBytes(outcome.payload()),
                command.mutationId(), outcome.revision() - 1L, new ContentHash(outcome.assetHash()));
            case "DELETE" -> {
                CoreGraphStorageBoundary.CoreGraphTombstone tombstone = coreAuthority.delete(resource,
                    command.mutationId(), command.expectedRevision(), new ContentHash(outcome.assetHash()));
                verifyCoreTombstone(tombstone, outcome);
            }
            case "ACTIVATE" -> coreAuthority.activate(resource, command.activationState(), command.mutationId(),
                command.expectedRevision(), new ContentHash(outcome.precondition().assetHash()));
            default -> throw new IllegalArgumentException("Core graph operation is not supported by the durable authority");
        }
    }

    private CoreState coreAppliedState(Command command, CoreOutcome outcome) {
        if ("DELETE".equals(command.operationName())) {
            return outcome.desired();
        }
        return coreAuthority.load(command.responseResource()).map(this::coreState)
            .orElseThrow(() -> new IllegalStateException("The Core graph mutation did not publish its resource"));
    }

    private void verifyCoreTombstone(CoreGraphStorageBoundary.CoreGraphTombstone tombstone, CoreOutcome outcome) {
        if (!outcome.resource().equals(tombstone.resource()) || tombstone.revision() != outcome.revision()
            || !outcome.mutationId().equals(tombstone.mutationId()) || !tombstone.deleted()
            || !new ContentHash(outcome.corePayloadHash()).equals(tombstone.priorPayloadHash())) {
            throw new IllegalStateException("Core graph tombstone does not match the durable mutation outcome");
        }
    }

    private void verifyCorePostApply(Command command, CoreOutcome outcome, CoreState after) {
        if (after == null || !outcome.resource().equals(after.resource()) || after.revision() != outcome.revision()
            || !outcome.mutationId().equals(after.mutationId())
            || !Objects.equals(outcome.protocolHash(), after.protocolHash())
            || !Objects.equals(outcome.assetHash(), after.assetHash())
            || !Objects.equals(outcome.corePayloadHash(), after.corePayloadHash())
            || !Objects.equals(outcome.corePayloadKind(), after.corePayloadKind())
            || outcome.deleted() != after.deleted()
            || !Objects.equals(outcome.activationState(), after.activationState())) {
            throw new IllegalStateException("Core graph mutation result does not match the requested outcome");
        }
    }

    private void recoverCore(MutationRow row, FlowResourceMutationLease lease) {
        if (!coreAuthority.available()) {
            throw new IllegalStateException("Core graph resource authority is unavailable");
        }
        verifyEvolutionReceipt(row, true);
        Command command = command(row);
        CoreState precondition = validateStoredCorePrecondition(command, row);
        CoreState externallyApplied = externallyAppliedCore(command, row, precondition);
        if (externallyApplied != null) {
            verifyCorePostApply(command, coreOutcome(row, precondition), externallyApplied);
            commitCoreApplied(row, externallyApplied);
            return;
        }
        verifyCoreExternalPrecondition(command, precondition);
        CoreOutcome outcome = coreOutcome(row, precondition);
        try (AssetMutationEffect effect = new AssetMutationEffect()) {
            if (!coreAuthority.tracksMutationEffects()) AssetMutationEffect.entering();
            try {
                if (compatibleCatalogActor(row)) {
                    CoreGraphStorageBoundary.Decoded candidate = coreBoundary.decode(CanonicalJson.canonicalBytes(outcome.payload()), command.responseResource());
                    saveCatalogProjection(row, candidate);
                } else {
                    applyCore(command, outcome);
                }
            } catch (RuntimeException failure) {
                if (effect.possible() || CoreCatalogEvolution.isActor(row.actorId()) || compatibleCatalogActor(row)) throw failure;
                if (failure instanceof CoreGraphMutationValidationException validation) finishCoreValidationRejected(row, validation);
                else finishRejected(row, ProtocolRejectionCode.RESOURCE_MUTATION_FAILED.legacyValue(), safeMessage(failure));
                return;
            }
        }
        CoreState after = coreAppliedState(command, outcome);
        verifyCorePostApply(command, outcome, after);
        commitCoreApplied(row, after);
    }

    private MutationRow finishCoreValidationRejected(MutationRow pending,
                                                       CoreGraphMutationValidationException rejection) {
        MutationRow rejected = finishRejected(pending, ProtocolRejectionCode.RESOURCE_OPERATION_FAILED.legacyValue(),
            rejection.actionableMessage());
        TemporaryLifecycleDiagnostics.event("resource_mutation_terminal", 0L,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(pending), "operation", pending.operation(),
                "outcome", rejected.status(), "receiptPersisted", true, "responsePrepared", true,
                "resultRevision", rejected.resultRevision(), "failure", rejection.getClass().getSimpleName()));
        return rejected;
    }

    private CoreState externallyAppliedCore(Command command, MutationRow row, CoreState precondition) {
        if ("DELETE".equals(command.operationName())) {
            if (coreAuthority.load(command.responseResource()).isPresent()) {
                return null;
            }
            CoreGraphStorageBoundary.CoreGraphTombstone tombstone = coreAuthority.delete(command.responseResource(),
                row.mutationId(), row.expectedRevision(), new ContentHash(precondition.assetHash()));
            CoreOutcome outcome = coreOutcome(row, precondition);
            verifyCoreTombstone(tombstone, outcome);
            CoreState deleted = outcome.desired();
            return matchesCoreOutcome(deleted, row) ? deleted : null;
        }
        Optional<CoreGraphStorageBoundary.Decoded> loaded = coreAuthority.load(command.responseResource());
        if (loaded.isEmpty()) {
            return null;
        }
        CoreState state = coreState(loaded.get());
        return matchesCoreOutcome(state, row) ? state : null;
    }

    private void verifyCoreExternalPrecondition(Command command, CoreState precondition) {
        if ("CREATE".equals(command.operationName()) || "DUPLICATE".equals(command.operationName())) {
            if (coreAuthority.load(command.responseResource()).isPresent()) {
                throw new IllegalStateException("The Core graph mutation target changed while pending");
            }
            if ("DUPLICATE".equals(command.operationName()) && !sameCoreState(synchronizeCore(command.source()), precondition)) {
                throw new IllegalStateException("The duplicate source Core graph changed while pending");
            }
            return;
        }
        CoreState current = synchronizeCore(command.responseResource());
        if (!sameCoreState(current, precondition)) {
            throw new IllegalStateException("The Core graph resource changed while pending");
        }
    }

    private CoreState validateStoredCorePrecondition(Command command, MutationRow row) {
        State persistedState = state(command.responseResource());
        CoreState current = persistedState == null ? null : coreState(persistedState);
        return validateStoredCorePrecondition(command, row, current);
    }

    private CoreState validateStoredCorePrecondition(Command command, MutationRow row, CoreState current) {
        if ("CREATE".equals(command.operationName())) {
            if (current != null && !current.deleted() || row.expectedRevision() != 0
                || !Objects.equals(current == null ? "" : current.protocolHash(), row.preconditionHash())) {
                throw new IllegalStateException("The durable Core graph create precondition is invalid");
            }
        } else if ("DUPLICATE".equals(command.operationName())) {
            if (current != null) {
                throw new IllegalStateException("The durable Core graph duplicate target already has authoritative state");
            }
            CoreState source = synchronizeCore(command.source());
            if (source == null || source.deleted() || source.assetHash() == null || source.assetHash().isBlank()
                || source.corePayloadHash() == null || source.corePayloadHash().isBlank()
                || source.corePayloadKind() == null || source.corePayloadKind().isBlank()
                || source.revision() != row.expectedRevision()
                || !Objects.equals(source.protocolHash(), row.preconditionHash())
                || !Objects.equals(source.assetHash(), row.preconditionAssetHash())
                || !Objects.equals(source.corePayloadHash(), row.preconditionCorePayloadHash())
                || !Objects.equals(source.corePayloadKind(), row.preconditionCorePayloadKind())) {
                throw new IllegalStateException("The durable Core graph duplicate source precondition no longer matches");
            }
            current = source;
        } else if (current == null || current.deleted() || current.payload() != null || current.assetHash() == null
            || current.assetHash().isBlank() || current.corePayloadHash() == null || current.corePayloadHash().isBlank()
            || current.corePayloadKind() == null || current.corePayloadKind().isBlank()
            || current.revision() != row.expectedRevision()
            || !Objects.equals(current.protocolHash(), row.preconditionHash())
            || !Objects.equals(current.assetHash(), row.preconditionAssetHash())
            || !Objects.equals(current.corePayloadHash(), row.preconditionCorePayloadHash())
            || !Objects.equals(current.corePayloadKind(), row.preconditionCorePayloadKind())) {
            throw new IllegalStateException("The durable Core graph mutation precondition no longer matches");
        }
        long expectedResultRevision = "DUPLICATE".equals(command.operationName()) ? 1L
            : "CREATE".equals(command.operationName())
            ? resultRevision(current == null ? 0L : current.revision()) : resultRevision(row.expectedRevision());
        if (row.resultRevision() != expectedResultRevision || row.resultHash() == null || row.resultHash().isBlank()
            || row.resultMutationId() == null || !row.mutationId().toString().equals(row.resultMutationId())
            || row.resultAssetHash() == null || row.resultAssetHash().isBlank()
            || row.resultCorePayloadHash() == null || row.resultCorePayloadHash().isBlank()
            || row.resultCorePayloadKind() == null || row.resultCorePayloadKind().isBlank()) {
            throw new IllegalStateException("The durable Core graph mutation result metadata is invalid");
        }
        return current;
    }

    private CoreOutcome coreOutcome(MutationRow row, CoreState precondition) {
        if (row.resultDeleted()) {
            CoreState desired = new CoreState(locator(row.responseResource()), row.resultRevision(), row.mutationId(),
                row.resultHash(), row.resultAssetHash(), row.resultCorePayloadHash(), row.resultCorePayloadKind(), true,
                null, null, null);
            return new CoreOutcome(Status.PENDING, precondition, desired, row.resultHash(), row.resultAssetHash(),
                row.resultCorePayloadHash(), row.resultCorePayloadKind(), true, row.resultRevision(), row.mutationId(),
                null, null);
        }
        if (row.resultPayload() == null || row.resultPayload().isBlank()) {
            throw new IllegalStateException("The pending Core graph request payload is missing");
        }
        CoreGraphStorageBoundary.Decoded decoded = coreBoundary.decode(CanonicalJson.canonicalBytes(corePayload(row.resultPayload())),
            locator(row.responseResource()));
        CoreState desired = coreState(decoded);
        if (!matchesCoreMetadata(desired, row)) {
            throw new IllegalStateException("The pending Core graph request metadata is invalid");
        }
        return new CoreOutcome(Status.PENDING, precondition, desired, row.resultHash(), row.resultAssetHash(),
            row.resultCorePayloadHash(), row.resultCorePayloadKind(), false, row.resultRevision(), row.mutationId(),
            row.resultActivationState(), corePayload(row.resultPayload()));
    }

    private boolean matchesCoreMetadata(CoreState state, MutationRow row) {
        return state.revision() == row.resultRevision() && state.mutationId().equals(row.mutationId())
            && state.protocolHash().equals(row.resultHash()) && state.assetHash().equals(row.resultAssetHash())
            && state.corePayloadHash().equals(row.resultCorePayloadHash())
            && state.corePayloadKind().equals(row.resultCorePayloadKind())
            && state.activationState() == row.resultActivationState();
    }

    private boolean matchesCoreOutcome(CoreState state, MutationRow row) {
        return state != null && state.resource().equals(locator(row.responseResource()))
            && state.revision() == row.resultRevision()
            && row.mutationId().equals(state.mutationId()) && state.protocolHash().equals(row.resultHash())
            && Objects.equals(state.assetHash(), row.resultAssetHash())
            && Objects.equals(state.corePayloadHash(), row.resultCorePayloadHash())
            && Objects.equals(state.corePayloadKind(), row.resultCorePayloadKind())
            && state.deleted() == row.resultDeleted()
            && Objects.equals(state.activationState(), row.resultActivationState());
    }

    private boolean sameCoreState(CoreState first, CoreState second) {
        return first != null && second != null && first.resource().equals(second.resource())
            && first.revision() == second.revision() && first.mutationId().equals(second.mutationId())
            && first.protocolHash().equals(second.protocolHash()) && first.assetHash().equals(second.assetHash())
            && first.corePayloadHash().equals(second.corePayloadHash())
            && first.corePayloadKind().equals(second.corePayloadKind()) && first.deleted() == second.deleted()
            && first.activationState() == second.activationState();
    }

    private CoreState synchronizeCore(ServerResourceLocator resource) {
        if (!coreAuthority.available()) {
            throw new IllegalStateException("Core graph resource authority is unavailable");
        }
        State persisted = state(resource);
        Optional<CoreGraphStorageBoundary.Decoded> loaded = coreAuthority.load(resource);
        if (loaded.isPresent()) {
            CoreState current = coreState(loaded.get());
            if (!resource.equals(current.resource())) {
                throw new IllegalStateException("The Core graph authority returned a different resource locator");
            }
            if (persisted == null) {
                bootstrapState(corePersistedState(current));
                return current;
            }
            verifyCorePersistedState(persisted, current);
            return current;
        }
        if (persisted == null) {
            return null;
        }
        if (!persisted.deleted() || persisted.payloadHash() == null || persisted.payloadHash().isBlank()
            || persisted.assetHash() == null || persisted.assetHash().isBlank()
            || persisted.corePayloadHash() == null || persisted.corePayloadHash().isBlank()
            || persisted.corePayloadKind() == null || persisted.corePayloadKind().isBlank() || persisted.payload() != null) {
            throw new IllegalStateException("The Core graph authority is missing a durable resource state");
        }
        return coreState(persisted);
    }

    private CoreState coreState(CoreGraphStorageBoundary.Decoded decoded) {
        Objects.requireNonNull(decoded, "Core graph payload is required");
        Object payload = decoded.payload();
        ServerResourceLocator resource = payload instanceof GraphDocument graph
            ? graph.resource() : ((FunctionSourceDocument) payload).graph().resource();
        if (!isCoreResource(resource)) {
            throw new IllegalStateException("The Core graph payload locator is not authoritative");
        }
        long epoch = authorityEpoch == null ? 0L : authorityEpoch.current();
        CoreCanonical resident = coreValues.get(resource);
        if (resident != null && resident.key().envelope().equals(decoded.envelope())
            && resident.key().epoch() == epoch && resident.key().generation() == networkGeneration) {
            return resident.state();
        }
        String corePayloadHash = payload instanceof GraphDocument graph
            ? graph.checksum().canonicalText()
            : ((FunctionSourceDocument) payload).checksum().canonicalText();
        CoreValueKey key = new CoreValueKey(decoded.envelope(), corePayloadHash,
            epoch, networkGeneration);
        byte[] encoded = coreBoundary.encode(decoded);
        Object parsed = CanonicalJson.parse(encoded);
        if (!(parsed instanceof Map<?, ?> map)) throw new IllegalStateException("The Core graph envelope is not a JSON object");
        CanonicalPayload<Map<String, Object>> canonical = payloadCodec.canonicalize(stringMap(map));
        CoreState admitted = new CoreState(resource, decoded.envelope().assetRevision(),
            UUID.fromString(decoded.envelope().assetMutationId()), canonical.checksum().canonicalText(),
            decoded.envelope().assetHash().canonicalText(), corePayloadHash, decoded.corePayloadKind(), false,
            decoded.envelope().assetActivationState(), decoded, canonical.value());
        long bytes = Math.multiplyExact((long) encoded.length, 4L);
        CoreCanonical previous = coreValues.remove(resource);
        if (previous != null) coreValueBytes -= previous.bytes();
        if (bytes <= 32L * 1024 * 1024) {
            coreValues.put(resource, new CoreCanonical(key, admitted, canonical, bytes));
            coreValueBytes += bytes;
            while (coreValues.size() > 128 || coreValueBytes > 32L * 1024 * 1024) {
                CoreCanonical removed = coreValues.remove(coreValues.keySet().iterator().next());
                coreValueBytes -= removed.bytes();
            }
        }
        return admitted;
    }

    private CoreState coreState(State persisted) {
        return new CoreState(persisted.resource(), persisted.revision(), persisted.mutationId(), persisted.payloadHash(),
            persisted.assetHash(), persisted.corePayloadHash(), persisted.corePayloadKind(), persisted.deleted(),
            persisted.activationState(), null, null);
    }

    private State corePersistedState(CoreState state) {
        return new State(state.resource(), state.revision(), state.mutationId(), state.protocolHash(), state.deleted(), null,
            state.activationState(), state.assetHash(), state.corePayloadHash(), state.corePayloadKind());
    }

    private void verifyCorePersistedState(State persisted, CoreState current) {
        if (persisted.deleted() || persisted.revision() != current.revision()
            || !persisted.mutationId().equals(current.mutationId())
            || !Objects.equals(persisted.payloadHash(), current.protocolHash())
            || !Objects.equals(persisted.assetHash(), current.assetHash())
            || !Objects.equals(persisted.corePayloadHash(), current.corePayloadHash())
            || !Objects.equals(persisted.corePayloadKind(), current.corePayloadKind())
            || persisted.activationState() != current.activationState() || persisted.payload() != null) {
            throw new IllegalStateException("The authoritative Core graph state differs from durable metadata");
        }
    }

    private Map<String, Object> corePayload(CoreGraphStorageBoundary.Decoded decoded) {
        return coreState(decoded).payload();
    }

    private Map<String, Object> corePayload(String serialized) {
        Object parsed = CanonicalJson.parse(serialized);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalStateException("The pending Core graph envelope is not a JSON object");
        }
        return stringMap(map);
    }

    private Map<String, Object> stringMap(Map<?, ?> source) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalStateException("Core graph envelope keys must be strings");
            }
            result.put(key, entry.getValue());
        }
        return payloadCodec.normalize(result);
    }

    private ResourceDocument<Map<String, Object>> document(CoreState state) {
        if (state == null) {
            return null;
        }
        if (state.deleted()) {
            return ResourceDocument.tombstone(state.resource(), state.revision(), state.mutationId(),
                new ContentHash(state.corePayloadHash()), "server");
        }
        CoreCanonical resident = coreValues.get(state.resource());
        CanonicalPayload<Map<String, Object>> payload = resident != null
            && resident.key().epoch() == (authorityEpoch == null ? 0L : authorityEpoch.current())
            && resident.key().generation() == networkGeneration && sameCoreState(state, resident.state())
            ? resident.payload() : payloadCodec.canonicalize(state.payload());
        return ResourceDocument.live(state.resource(), state.revision(), state.mutationId(),
            payload, state.activationState(), "server");
    }

    private MutationRow insertCorePending(Command command, String actorId, String fingerprint, CoreOutcome outcome) {
        long started = TemporaryLifecycleDiagnostics.start();
        long now = Instant.now().toEpochMilli();
        MutationRow row = coreRow(command, actorId, fingerprint, outcome, Status.PENDING,
            outcome.payload() == null ? null : payloadCodec.canonicalInput(outcome.payload()), 0L, "", "", now, now);
        writeMutation(row, false, command);
        TemporaryLifecycleDiagnostics.event("mutation_receipt_commit", started,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, null, null), "receiptStatus", row.status(),
                "resultRevision", row.resultRevision(), "core", true));
        return row;
    }

    private MutationRow insertCoreTerminal(Command command, String actorId, String fingerprint, CoreOutcome outcome) {
        long started = TemporaryLifecycleDiagnostics.start();
        long now = Instant.now().toEpochMilli();
        MutationRow row = coreRow(command, actorId, fingerprint, outcome, outcome.status(), null, 0L,
            errorCode(outcome.status()), errorMessage(outcome.status()), now, now);
        writeMutation(row, false, command);
        TemporaryLifecycleDiagnostics.event("mutation_receipt_commit", started,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, null, null), "receiptStatus", row.status(),
                "resultRevision", row.resultRevision(), "core", true));
        return row;
    }

    private MutationRow coreRow(Command command, String actorId, String fingerprint, CoreOutcome outcome,
                                Status status, String resultPayload, long sequence, String errorCode,
                                String errorMessage, long createdAt, long updatedAt) {
        CoreState precondition = outcome.precondition();
        return new MutationRow(command.mutationId(), actorId, fingerprint, command.operationName(),
            command.resource().canonicalText(), command.responseResource().canonicalText(),
            command.source() == null ? null : command.source().canonicalText(),
            command.target() == null ? null : command.target().canonicalText(), command.activationState(), command.expectedRevision(),
            precondition == null ? "" : precondition.protocolHash(), status, outcome.revision(),
            outcome.mutationId() == null ? command.mutationId().toString() : outcome.mutationId().toString(),
            outcome.protocolHash() == null ? "" : outcome.protocolHash(), outcome.deleted(), outcome.activationState(),
            resultPayload, sequence, errorCode, errorMessage, createdAt, updatedAt,
            precondition == null ? null : precondition.assetHash(), precondition == null ? null : precondition.corePayloadHash(),
            precondition == null ? null : precondition.corePayloadKind(), outcome.assetHash(), outcome.corePayloadHash(),
            outcome.corePayloadKind());
    }

    private MutationRow commitCoreApplied(MutationRow pending, CoreState state) {
        long started = TemporaryLifecycleDiagnostics.start();
        long sequence = nextSequence();
        CoreResourceMutationTransition transition = coreTransition(state, pending.actorId());
        State coupledProjectMetadata = coupledProjectMetadataState(pending);
        MutationRow row = new MutationRow(pending.mutationId(), pending.actorId(), pending.fingerprint(), pending.operation(),
            pending.requestedResource(), pending.responseResource(), pending.sourceResource(), pending.targetResource(),
            pending.targetActivationState(), pending.expectedRevision(), pending.preconditionHash(), Status.APPLIED,
            state.revision(), state.mutationId().toString(), state.protocolHash(), state.deleted(), state.activationState(), null,
            sequence, "", "", pending.createdAt(), Instant.now().toEpochMilli(), pending.preconditionAssetHash(),
            pending.preconditionCorePayloadHash(), pending.preconditionCorePayloadKind(), state.assetHash(),
            state.corePayloadHash(), state.corePayloadKind());
        try {
            storage.begin();
            writeState(corePersistedState(state));
            if (coupledProjectMetadata != null) {
                writeState(coupledProjectMetadata);
            }
            writeMutation(row, true);
            writeCoreTransitionOutbox(row.mutationId(), transition);
            storage.commit();
            TemporaryLifecycleDiagnostics.event("storage_metadata_commit", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "committed", "core", true,
                    "metadataCoupled", coupledProjectMetadata != null, "sequence", sequence));
        } catch (StorageFailure exception) {
            rollback();
            TemporaryLifecycleDiagnostics.event("storage_metadata_commit", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "failed", "core", true,
                    "failure", exception.getClass().getSimpleName()));
            throw new IllegalStateException("Failed To Commit Core Graph Mutation", exception);
        } finally {
            endTransaction();
        }
        retainCoreTransition(row, transition);
        publishCoreTransition(row, transition, false);
        return row;
    }

    private CoreResourceMutationBus.Publication publishCoreTransition(MutationRow row,
                                                                       CoreResourceMutationTransition transition,
                                                                       boolean recovery) {
        long started = TemporaryLifecycleDiagnostics.start();
        if (usageIndexCurrent()) usageIndex.admit(document(row));
        CoreResourceMutationBus.Publication publication = registry.publishCommittedCoreMutation(transition);
        if (publication == CoreResourceMutationBus.Publication.STALE) {
            publication = publishCoreSuccessor(row, transition);
        }
        TemporaryLifecycleDiagnostics.event("transition_dispatch", started,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", publication, "recovery", recovery));
        if (publication == CoreResourceMutationBus.Publication.FAILED
            || publication == CoreResourceMutationBus.Publication.STALE) {
            if (CoreCatalogEvolution.isActor(row.actorId()) || compatibleCatalogActor(row)) {
                blockRecovery("Core catalog evolution " + row.mutationId()
                    + " is awaiting committed transition publication");
            }
            TemporaryLifecycleDiagnostics.event("mutation_receipt_publication", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", publication,
                    "transitionPublished", false, "receiptPersisted", false, "recovery", recovery));
            return publication;
        }
        try {
            storage.update(candidate -> {
                CoreTransitionProof proof = candidate.transitions.get(row.mutationId());
                if (candidate.mutations.get(row.mutationId()).status() != Status.APPLIED || proof == null || proof.published()) {
                    throw new IllegalStateException("Committed Core resource transition marker was not updated");
                }
                candidate.transitions.put(row.mutationId(), new CoreTransitionProof(null, proof.hash(), true));
            });
            TemporaryLifecycleDiagnostics.event("mutation_receipt_publication", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "marked",
                    "transitionPublished", true, "receiptPersisted", true, "recovery", recovery));
        } catch (StorageFailure exception) {
            if (recovery) {
                throw new IllegalStateException("Failed To Mark Recovered Core Resource Transition", exception);
            }
            blockResourceRecovery(row, "Core resource mutation " + row.mutationId()
                + " transition marker cannot be committed: " + exception.getMessage());
            TemporaryLifecycleDiagnostics.event("mutation_receipt_publication", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "failed",
                    "transitionPublished", false, "receiptPersisted", false, "recovery", recovery,
                    "failure", exception.getClass().getSimpleName()));
        }
        return publication;
    }

    private CoreResourceMutationBus.Publication publishCoreSuccessor(MutationRow original,
                                                                      CoreResourceMutationTransition transition) {
        try {
            ServerResourceLocator resource = transition.locator();
            State persisted = state(resource);
            MutationRow successor = persisted == null ? null : mutation(persisted.mutationId());
            if (successor == null || successor.status() != Status.APPLIED || successor.sequence() <= original.sequence()
                || !original.responseResource().equals(successor.responseResource())
                || persisted.revision() <= original.resultRevision()) return CoreResourceMutationBus.Publication.STALE;
            CoreState current = synchronizeCore(resource);
            CoreTransitionProof proof = uncheckedCoreTransitionProof(successor.mutationId());
            if (proof == null || proof.hash() == null || !matchesCoreOutcome(current, successor)
                || !sameCoreState(current, coreState(persisted))) return CoreResourceMutationBus.Publication.STALE;
            CoreResourceMutationTransition latest = coreTransition(current, successor.actorId());
            if (!latest.checkpoint().canonicalEnvelopeHash().equals(new ContentHash(proof.hash()))) {
                return CoreResourceMutationBus.Publication.STALE;
            }
            long epoch = authorityEpoch.current();
            if (usageIndexCurrent()) usageIndex.admit(document(current));
            CoreResourceMutationBus.Publication admitted = registry.publishCommittedCoreMutation(latest);
            if (authorityEpoch.current() != epoch || !sameResourceState(persisted, state(resource))) {
                return CoreResourceMutationBus.Publication.FAILED;
            }
            return admitted;
        } catch (RuntimeException failure) {
            return CoreResourceMutationBus.Publication.FAILED;
        }
    }

    private boolean compatibleCatalogActor(MutationRow row) {
        return CoreCatalogCompatibilityRebind.PROOF_ACTOR.equals(row.actorId());
    }

    private void writeCoreTransitionOutbox(UUID mutationId, CoreResourceMutationTransition transition) throws StorageFailure {
        storage.update(candidate -> {
            MutationRow row = candidate.mutations.get(mutationId);
            if (row == null || row.status() != Status.APPLIED) {
                throw new IllegalStateException("Core resource transition outbox has no applied receipt");
            }
            candidate.transitions.put(mutationId, new CoreTransitionProof(transition.canonicalEnvelope(),
                transition.checkpoint().canonicalEnvelopeHash().canonicalText(), false));
        });
    }

    private CoreResourceMutationTransition coreTransition(CoreState state, String author) {
        byte[] canonicalEnvelope = state.deleted()
            ? coreBoundary.encodeTombstone(state.resource(), state.revision(), state.mutationId(),
                new ContentHash(state.corePayloadHash()))
            : CanonicalJson.canonicalBytes(state.payload());
        return new CoreResourceMutationTransition(state.resource(), state.revision(), state.mutationId(),
            state.deleted(), state.activationState(), normalizeActor(author),
            new String(canonicalEnvelope, StandardCharsets.UTF_8));
    }

    private long resultRevision(long expectedRevision) {
        try {
            return Math.addExact(expectedRevision, 1L);
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Expected resource revision is too large", exception);
        }
    }

    private void recover(MutationRow row, FlowResourceMutationLease lease) {
        Command command = command(row);
        if (reconcileWorldGenRecovery(command.responseResource(), row)
            || reconcileWorldGenRecovery(command.source(), row)) return;
        State target = state(command.responseResource());
        if (("CREATE".equals(command.operationName()) || "DUPLICATE".equals(command.operationName()))
            && target != null && (!"CREATE".equals(command.operationName()) || !target.deleted())) {
            finishTerminal(row, new Outcome(Status.CONFLICT, command.responseResource(), hash(target),
                target.deleted(), payload(target), target, target.activationState()));
            return;
        }
        State precondition = validateStoredPrecondition(command, row);
        if (command.aggregate()) {
            Outcome outcome = recoveryOutcome(command, row, precondition);
            AggregateCreateState aggregate;
            try {
                aggregate = applyAggregate(command, outcome, row.actorId(), lease);
            } catch (AggregateResourceCreateStorage.PreCommitRejection rejection) {
                finishRejected(row, rejection.errorCode(), rejection.getMessage());
                TemporaryLifecycleDiagnostics.event("pending_receipt_recovery", 0L,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "rejected",
                        "failure", rejection.getClass().getSimpleName()));
                return;
            } catch (ResourceRevisionConflictException conflict) {
                if (command.renameName() == null) throw conflict;
                finishRenameConflict(command, row);
                return;
            }
            verifyPostApplyPrecondition(command, row);
            publishAggregateCommitted(commitAggregateApplied(row, aggregate));
            return;
        }
        State externallyApplied = externallyApplied(command.responseResource(), row, precondition);
        if (externallyApplied != null) {
            completePostCommitRecovery(command.responseResource(), row.mutationId(), externallyApplied.revision(), externallyApplied.deleted());
            recoverCoupledProjectMetadataLineage(row, externallyApplied);
            verifyPostApplyPrecondition(command, row);
            commitApplied(row, externallyApplied);
            return;
        }
        verifyExternalPrecondition(command, row, precondition);
        Outcome outcome = projectWorldGenWrite(command, precondition, recoveryOutcome(command, row, precondition));
        FlowOperationResult<?> result = applyExternal(command, outcome, row.actorId(), lease);
        if (!result.success()) {
            if (!mayHaveAppliedExternally(result)) {
                finishRejected(row, result.errorCode(), result.message());
            }
            return;
        }
        State after = synchronizeExternal(command.responseResource(), row.mutationId(), outcome.resultRevision(), outcome.resultHash(),
            outcome.resultDeleted(), outcome.resultPayload(), outcome.resultActivationState());
        completePostCommitRecovery(command.responseResource(), row.mutationId(), outcome.resultRevision(), outcome.resultDeleted());
        verifyPostApplyPrecondition(command, row);
        commitApplied(row, after);
    }

    private boolean reconcileWorldGenRecovery(ServerResourceLocator resource, MutationRow row) {
        if (!coordinatedWorldGen(resource)) return false;
        State before = state(resource);
        if (before == null) return false;
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) return false;
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        if (stamp == null || stamp.revision() <= before.revision() || row.mutationId().equals(stamp.mutationId())) return false;
        State adopted = reconcileWorldGenHead(before, stamp, adapter);
        return adopted != null && mutation(row.mutationId()).status() != Status.PENDING;
    }

    private State externallyApplied(ServerResourceLocator resource, MutationRow row, State precondition) {
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + resource.resourceType().value());
        }
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        if (stamp == null || !row.mutationId().equals(stamp.mutationId()) || row.resultRevision() != stamp.revision()
            || row.resultDeleted() != stamp.deleted()) {
            return null;
        }
        if (stamp.deleted()) {
            if (row.resultActivationState() != null || row.resultHash() == null || !row.resultHash().equals(stamp.payloadHash())) {
                return null;
            }
            State state = new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), true, null, null);
            return matchesOutcome(state, row) ? state : null;
        }
        CanonicalPayload<Map<String, Object>> canonical = adapterPayload(resource, adapter, stamp);
        if (canonical == null) {
            return null;
        }
        if (!canonical.checksum().canonicalText().equals(stamp.payloadHash())) {
            return null;
        }
        ResourceActivationState currentActivation = activationState(canonical.value(), ResourceActivationState.ACTIVE);
        if (row.resultActivationState() != null && currentActivation != row.resultActivationState()) {
            return null;
        }
        State state = new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), false, canonicalInput(canonical), currentActivation);
        return matchesOutcome(state, row) || matchesCommittedNormalization(adapter, precondition, state, row) ? state : null;
    }

    private boolean matchesCommittedNormalization(FlowResourceAdapter<Object> adapter, State precondition,
                                                  State state, MutationRow row) {
        if (adapter == null || precondition == null || precondition.payload() == null || state == null
            || state.deleted() || row.resultDeleted() || row.resultPayload() == null
            || row.resultHash() == null || row.resultHash().isBlank() || state.payload() == null) {
            return false;
        }
        if (coordinatedWorldGen(state.resource()) && "SAVE".equals(row.operation())) {
            CanonicalPayload<Map<String, Object>> requested = canonical(row.resultPayload());
            if (!row.resultHash().equals(requested.checksum().canonicalText())) return false;
            String projected = adapter.projectedSavePayload(precondition.payload(), row.resultPayload());
            return projected != null && canonicalInput(canonical(projected)).equals(state.payload());
        }
        Object previous = adapter.deserialize(precondition.payload());
        Object requested = adapter.deserialize(row.resultPayload());
        Object actual = adapter.deserialize(state.payload());
        return adapter.matchesCommittedPayloadRecovery(previous, requested, actual);
    }

    private Outcome projectWorldGenWrite(Command command, State before, Outcome outcome) {
        if (!coordinatedWorldGen(outcome.resource()) || outcome.status() != Status.PENDING || command.presentation() != null
            || !("SAVE".equals(command.operationName()) || "CREATE".equals(command.operationName()))) return outcome;
        String projected = adapter(outcome.resource()).projectedSavePayload(before == null ? null : before.payload(),
            payloadCodec.canonicalInput(outcome.resultPayload()));
        if (projected == null) return outcome;
        CanonicalPayload<Map<String, Object>> canonical = canonical(projected);
        return new Outcome(outcome.status(), outcome.resource(), canonical.checksum(), false, canonical.value(), outcome.current(),
            outcome.resultRevision(), activationState(canonical.value(), outcome.resultActivationState()));
    }

    private State validateStoredPrecondition(Command command, MutationRow row) {
        if ("ACTIVATE".equals(command.operationName()) && command.activationState() == null) {
            throw new IllegalStateException("The durable activation target is missing");
        }
        boolean targetAbsent = "CREATE".equals(command.operationName()) || "DUPLICATE".equals(command.operationName());
        State response = state(command.responseResource());
        if (targetAbsent && response != null && (!"CREATE".equals(command.operationName()) || !response.deleted())) {
            throw new IllegalStateException("The durable mutation target already has authoritative state");
        }
        State precondition = "DUPLICATE".equals(command.operationName()) ? state(command.source()) : response;
        if ("CREATE".equals(command.operationName())) {
            if (row.expectedRevision() != 0
                || !Objects.equals(precondition == null ? "" : precondition.payloadHash(), row.preconditionHash())) {
                throw new IllegalStateException("The durable create precondition is invalid");
            }
        } else {
            if (precondition == null || precondition.deleted() || precondition.revision() != row.expectedRevision()
                || !Objects.equals(precondition.payloadHash(), row.preconditionHash())) {
                throw new IllegalStateException("The durable mutation precondition no longer matches");
            }
        }
        long expectedResultRevision = "DUPLICATE".equals(command.operationName()) ? 1L
            : resultRevision(precondition == null ? 0L : precondition.revision());
        if (row.resultRevision() != expectedResultRevision || row.resultHash() == null || row.resultHash().isBlank()
            || row.resultMutationId() == null || !row.mutationId().toString().equals(row.resultMutationId())) {
            throw new IllegalStateException("The durable mutation result revision is invalid");
        }
        return precondition;
    }

    private void verifyExternalPrecondition(Command command, MutationRow row, State precondition) {
        if ("CREATE".equals(command.operationName()) && precondition != null) {
            if (!sameState(resourceState(command.responseResource()), precondition)) {
                throw new IllegalStateException("The deleted create target changed while a durable mutation was pending");
            }
        } else if ("CREATE".equals(command.operationName()) || "DUPLICATE".equals(command.operationName())) {
            if (resourceState(command.responseResource()) != null) {
                throw new IllegalStateException("The mutation target changed while a durable mutation was pending");
            }
        } else {
            State current = resourceState(command.responseResource());
            if (!sameState(current, precondition)) {
                throw new IllegalStateException("The resource changed while a durable mutation was pending");
            }
        }
        if ("DUPLICATE".equals(command.operationName())) {
            State source = resourceState(command.source());
            if (!sameState(source, precondition)) {
                throw new IllegalStateException("The duplicate source changed while a durable mutation was pending");
            }
        }
    }

    private Outcome recoveryOutcome(Command command, MutationRow row, State precondition) {
        ContentHash resultHash = row.resultHash() == null || row.resultHash().isBlank() ? null : new ContentHash(row.resultHash());
        Map<String, Object> resultPayload = row.resultPayload() == null ? null : payload(gson.fromJson(row.resultPayload(), Map.class));
        ResourceActivationState resultActivationState = row.resultActivationState();
        if ("ACTIVATE".equals(command.operationName()) && (resultHash == null || resultPayload == null)) {
            CanonicalPayload<Map<String, Object>> projected = projectedActivation(precondition, command.activationState());
            resultHash = projected.checksum();
            resultPayload = projected.value();
            resultActivationState = command.activationState();
        }
        return new Outcome(Status.PENDING, command.responseResource(), resultHash, row.resultDeleted(), resultPayload, precondition,
            row.resultRevision(), resultActivationState);
    }

    private void verifyPostApplyPrecondition(Command command, MutationRow row) {
        State precondition = validateStoredPrecondition(command, row);
        if ("DUPLICATE".equals(command.operationName())) {
            State source = resourceState(command.source());
            if (!sameState(source, precondition)) {
                throw new IllegalStateException("The duplicate source changed during the mutation");
            }
        }
    }

    private boolean sameState(State first, State second) {
        return first != null && second != null && first.revision() == second.revision()
            && Objects.equals(first.mutationId(), second.mutationId())
            && Objects.equals(first.payloadHash(), second.payloadHash())
            && first.deleted() == second.deleted()
            && first.activationState() == second.activationState();
    }

    private Command command(ProtocolEnvelope<Map<String, Object>> envelope, ResourceOperation operation) {
        if (operation instanceof ResourceCreateRequest<?> create) {
            ServerResourceLocator resource = canonicalResource(create.resource());
            CanonicalPayload<Map<String, Object>> canonical = canonicalMutationPayload(resource, payload(create.payload()));
            return new Command("CREATE", resource, null, resource, create.mutationId(), 0,
                canonical.value(), canonical.checksum(), null,
                canonicalCreatePresentation(resource, create.presentation()));
        }
        if (operation instanceof ResourceSaveRequest<?> save) {
            ServerResourceLocator resource = canonicalResource(save.resource());
            CanonicalPayload<Map<String, Object>> canonical = canonicalMutationPayload(resource, payload(save.payload()));
            return new Command("SAVE", resource, null, resource, save.mutationId(), save.expectedRevision(),
                canonical.value(), canonical.checksum(), null, null);
        }
        if (operation instanceof ResourceDeleteRequest delete) {
            ServerResourceLocator resource = canonicalResource(delete.resource());
            return new Command("DELETE", resource, null, resource, delete.mutationId(), delete.expectedRevision(),
                null, null, null, null);
        }
        if (operation instanceof ResourceDuplicateRequest duplicate) {
            ServerResourceLocator source = canonicalResource(duplicate.source());
            ServerResourceLocator target = canonicalResource(duplicate.target());
            return new Command("DUPLICATE", target, source, target, duplicate.mutationId(), duplicate.expectedRevision(),
                null, null, null, canonicalCreatePresentation(target, duplicate.presentation()), duplicate.copies());
        }
        if (operation instanceof ResourceRenameRequest rename) {
            return new Command("RENAME", rename.resource(), null, rename.resource(), rename.mutationId(), rename.expectedRevision(),
                null, null, null, null, Map.of(), rename.newName());
        }
        if (operation instanceof ResourceActivateRequest activate) {
            ServerResourceLocator resource = canonicalResource(activate.resource());
            return new Command("ACTIVATE", resource, null, resource, activate.mutationId(), activate.expectedRevision(),
                null, null, activate.targetState(), null);
        }
        throw new IllegalArgumentException("Resource operation is not supported by the durable authority");
    }

    private ServerResourceLocator canonicalResource(ServerResourceLocator resource) {
        if (resource == null || !PROJECT_METADATA_TYPE.equals(resource.resourceType().value())) {
            return resource;
        }
        return new ServerResourceLocator(resource.serverId(), resource.type(), serverId.canonicalText());
    }

    static ResourcePresentationIntent canonicalCreatePresentation(ServerResourceLocator resource,
                                                                   ResourcePresentationIntent presentation) {
        if (resource == null || presentation == null) {
            return presentation;
        }
        String type = resource.resourceType().value();
        var managed = ReSyncResourceCatalog.byType(type);
        if (managed == null || managed.defaultFolder().isBlank()) {
            return presentation;
        }
        String fileName = AssetFileFormat.idOnlyFileName(resource.id());
        String path = presentation.path().replace('\\', '/');
        String folder = path;
        if (path.toLowerCase(Locale.ROOT).endsWith(".json")) {
            int separator = path.lastIndexOf('/');
            fileName = path.substring(separator + 1);
            folder = separator < 0 ? "" : path.substring(0, separator);
        }
        String root = managed.defaultFolder();
        if (folder.isBlank() || !folder.equals(root) && !folder.startsWith(root + "/")) {
            folder = root;
        }
        return new ResourcePresentationIntent(presentation.displayName(), folder + "/" + fileName,
            presentation.sortOrder());
    }

    private CanonicalPayload<Map<String, Object>> canonicalMutationPayload(ServerResourceLocator resource,
                                                                             Map<String, Object> payload) {
        if (resource == null || !PROJECT_METADATA_TYPE.equals(resource.resourceType().value())) {
            return payloadCodec.canonicalize(payload);
        }
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalArgumentException("Project metadata resource adapter is unavailable");
        }
        Object value = adapter.deserialize(gson.toJson(payload));
        if (value == null) {
            throw new IllegalArgumentException("Project metadata payload is required");
        }
        return canonical(adapter.serialize(value));
    }

    private Command command(MutationRow row) {
        AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
        return new Command(row.operation(), locator(row.responseResource()), row.sourceResource() == null ? null : locator(row.sourceResource()),
            locator(row.responseResource()), row.mutationId(), row.expectedRevision(),
            row.resultPayload() == null ? null : payload(gson.fromJson(row.resultPayload(), Map.class)),
            row.resultHash() == null || row.resultHash().isBlank() ? null : new ContentHash(row.resultHash()), row.targetActivationState(),
            aggregate == null ? null : aggregate.presentation(), mutationCopies(row.mutationId()),
            aggregate == null ? null : aggregate.renameName());
    }

    private Map<String, Object> payload(Object value) {
        return payload(payloadCodec, value);
    }

    private static Map<String, Object> payload(ResourcePayloadCodec<Map<String, Object>> payloadCodec, Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Durable resource payload must be an object");
        }
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("Durable resource payload keys must be strings");
            }
            copy.put(key, entry.getValue());
        }
        return payloadCodec.normalize(copy);
    }

    private Map<String, Object> payload(State state) {
        return state == null || state.payload() == null ? null : statePayload(state).value();
    }

    private ResourceActivationState activationState(String serialized, ResourceActivationState fallback) {
        return serialized == null ? fallback : activationState(payload(gson.fromJson(serialized, Map.class)), fallback);
    }

    private ResourceActivationState activationState(Map<String, Object> payload, ResourceActivationState fallback) {
        if (payload == null || !payload.containsKey("enabled")) {
            return fallback == null ? ResourceActivationState.ACTIVE : fallback;
        }
        Object enabled = payload.get("enabled");
        if (enabled instanceof Boolean value) {
            return value ? ResourceActivationState.ACTIVE : ResourceActivationState.INACTIVE;
        }
        return fallback == null ? ResourceActivationState.ACTIVE : fallback;
    }

    private static ResourceActivationState parseActivationState(String value) {
        return ResourceActivationState.fromWireName(value == null || value.isBlank() ? ResourceActivationState.ACTIVE.wireName() : value);
    }

    private static ResourceActivationState parseNullableActivationState(String value) {
        return value == null || value.isBlank() ? null : parseActivationState(value);
    }

    private Outcome outcome(Command command, State requested, State source, State target) {
        return switch (command.operationName()) {
            case "CREATE" -> requested != null && !requested.deleted()
                ? new Outcome(Status.CONFLICT, command.responseResource(), hash(requested), requested.deleted(), payload(requested), requested,
                    requested.activationState())
                : pending(command, command.payload(), false, resultRevision(requested == null ? 0L : requested.revision()), command.payloadHash(),
                    activationState(command.payload(), ResourceActivationState.ACTIVE));
            case "SAVE" -> requested == null || requested.deleted() && !PROJECT_METADATA_TYPE.equals(command.responseResource().type().id().value())
                ? new Outcome(Status.NOT_FOUND, command.responseResource(), hash(requested), requested != null && requested.deleted(), payload(requested), requested,
                    requested == null ? null : requested.activationState())
                : requested.revision() != command.expectedRevision()
                    ? new Outcome(Status.REVISION_CONFLICT, command.responseResource(), hash(requested), requested.deleted(), payload(requested), requested,
                        requested.activationState())
                    : pending(command, command.payload(), false, requested.revision() + 1, command.payloadHash(),
                        activationState(command.payload(), requested.activationState()));
            case "RENAME" -> requested == null || requested.deleted()
                ? new Outcome(Status.NOT_FOUND, command.responseResource(), hash(requested), requested != null && requested.deleted(),
                    payload(requested), requested, requested == null ? null : requested.activationState())
                : requested.revision() != command.expectedRevision()
                    ? new Outcome(Status.REVISION_CONFLICT, command.responseResource(), hash(requested), false,
                        renamePrimaryPayload(requested), requested, requested.activationState())
                    : pendingRename(command, requested);
            case "DELETE" -> requested == null || requested.deleted()
                ? new Outcome(Status.NOT_FOUND, command.responseResource(), hash(requested), requested != null && requested.deleted(), payload(requested), requested,
                    requested == null ? null : requested.activationState())
                : requested.revision() != command.expectedRevision()
                    ? new Outcome(Status.REVISION_CONFLICT, command.responseResource(), hash(requested), requested.deleted(), payload(requested), requested,
                        requested.activationState())
                    : pending(command, null, true, requested.revision() + 1, hash(requested), null);
            case "DUPLICATE" -> source == null || source.deleted()
                ? new Outcome(Status.NOT_FOUND, command.responseResource(), hash(source), source != null && source.deleted(), payload(source), source,
                    source == null ? null : source.activationState())
                : source.revision() != command.expectedRevision()
                    ? new Outcome(Status.REVISION_CONFLICT, command.responseResource(), hash(source), source.deleted(), payload(source), source,
                        source.activationState())
                    : target != null
                        ? new Outcome(Status.CONFLICT, command.responseResource(), hash(target), target.deleted(), payload(target), target,
                            target.activationState())
                        : pendingDuplicate(command);
            case "ACTIVATE" -> requested == null || requested.deleted()
                ? new Outcome(Status.NOT_FOUND, command.responseResource(), hash(requested), requested != null && requested.deleted(), payload(requested), requested,
                    requested == null ? null : requested.activationState())
                : requested.revision() != command.expectedRevision()
                    ? new Outcome(Status.REVISION_CONFLICT, command.responseResource(), hash(requested), requested.deleted(), payload(requested), requested,
                        requested.activationState())
                    : requested.activationState() == command.activationState()
                        ? new Outcome(Status.APPLIED, command.responseResource(), hash(requested), false, payload(requested), requested,
                            requested.activationState())
                        : activationOutcome(command, requested);
            default -> throw new IllegalArgumentException("Resource operation is not supported by the durable authority");
        };
    }

    private Outcome activationOutcome(Command command, State requested) {
        CanonicalPayload<Map<String, Object>> projected = projectedActivation(requested, command.activationState());
        return pending(command, projected.value(), false, requested.revision() + 1, projected.checksum(), command.activationState());
    }

    private Outcome pendingRename(Command command, State requested) {
        long revision = resultRevision(requested.revision());
        Map<String, Object> payload = renamePrimaryPayload(requested);
        if (isCoreResource(requested.resource())) {
            String encoded = AssetFileFormat.withResourceIdentity(CanonicalJson.canonicalize(payload),
                requested.resource().resourceType().value(), revision, command.mutationId().toString());
            CanonicalPayload<Map<String, Object>> canonical = canonical(encoded);
            coreBoundary.decode(CanonicalJson.canonicalBytes(canonical.value()), requested.resource());
            return pending(command, canonical.value(), false, revision, canonical.checksum(), requested.activationState());
        }
        return pending(command, payload, false, revision, hash(requested), requested.activationState());
    }

    private Map<String, Object> renamePrimaryPayload(State state) {
        return isCoreResource(state.resource()) ? synchronizeCore(state.resource()).payload() : payload(state);
    }

    private ProtocolEnvelopeDispatchResult settleRenameConflict(ProtocolEnvelope<Map<String, Object>> envelope,
                                                                 Command command, MutationRow pending) {
        return storedResponse(envelope, command.kind(), finishRenameConflict(command, pending));
    }

    private MutationRow finishRenameConflict(Command command, MutationRow pending) {
        ServerResourceLocator resource = command.responseResource();
        State current;
        Map<String, Object> payload;
        if (isCoreResource(resource)) {
            CoreState core = coreAuthority.load(resource).map(this::coreState).orElse(null);
            current = core == null ? null : corePersistedState(core);
            payload = core == null ? null : core.payload();
        } else {
            current = authoritativeState(resource);
            payload = payload(current);
        }
        if (current == null || current.deleted()) {
            return finishRejected(pending, ProtocolRejectionCode.RESOURCE_NOT_FOUND.legacyValue(), "Resource was not found");
        }
        return finishTerminal(pending, new Outcome(Status.REVISION_CONFLICT, resource, hash(current), false,
            payload, current, current.activationState()));
    }

    private CanonicalPayload<Map<String, Object>> projectedActivation(State current, ResourceActivationState target) {
        if (current == null || current.deleted()) {
            throw new IllegalStateException("An activation result requires a live resource");
        }
        LinkedHashMap<String, Object> projected = new LinkedHashMap<>(payload(current));
        projected.put("enabled", target == ResourceActivationState.ACTIVE);
        return payloadCodec.canonicalize(projected);
    }

    private Outcome pendingDuplicate(Command command) {
        if (isCoreResource(command.source())) {
            CoreState source = synchronizeCore(command.source());
            CoreState target = duplicateCoreState(command, source);
            return pending(command, target.payload(), false, target.revision(), new ContentHash(target.protocolHash()), target.activationState());
        }
        FlowResourceAdapter<Object> adapter = adapter(command.source());
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + command.source().resourceType().value());
        }
        Object value = adapter.get(command.source().id());
        if (value == null) {
            throw new IllegalStateException("The duplicate source resource is unavailable");
        }
        Object duplicate = adapter.duplicate(value, command.responseResource().id());
        if (duplicate == null || !command.responseResource().id().equals(adapter.id(duplicate))) {
            throw new IllegalStateException("The duplicate adapter did not produce the requested target resource");
        }
        CanonicalPayload<Map<String, Object>> canonical = canonical(adapter.serialize(duplicate));
        return pending(command, canonical.value(), false, 1, canonical.checksum(),
            activationState(canonical.value(), ResourceActivationState.ACTIVE));
    }

    private Outcome pending(Command command, Map<String, Object> payload, boolean deleted, long revision, ContentHash hash,
                            ResourceActivationState activationState) {
        return new Outcome(Status.PENDING, command.responseResource(), hash, deleted, payload, null, revision, activationState);
    }

    private String preconditionHash(Command command, State requested, State source, State target) {
        if ("DUPLICATE".equals(command.operationName())) {
            return currentHash(source);
        }
        return currentHash(requested);
    }

    private String fingerprint(Command command, String actorId) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("actorId", actorId);
        values.put("operation", command.operationName());
        values.put("resource", command.resource().canonicalText());
        values.put("responseResource", command.responseResource().canonicalText());
        values.put("source", command.source() == null ? "" : command.source().canonicalText());
        values.put("targetActivationState", command.activationState() == null ? "" : command.activationState().wireName());
        values.put("expectedRevision", command.expectedRevision());
        values.put("payload", "DUPLICATE".equals(command.operationName()) || command.renameName() != null || command.payload() == null
            ? "" : payloadCodec.canonicalInput(command.payload()));
        values.put("presentation", command.presentation() == null ? Map.of() : Map.of(
            "displayName", command.presentation().displayName(), "path", command.presentation().path(),
            "sortOrder", command.presentation().sortOrder()));
        if (command.renameName() != null) values.put("displayName", command.renameName());
        if (!command.copies().isEmpty()) values.put("copies", command.copies().entrySet().stream()
            .sorted(Map.Entry.comparingByKey()).map(entry -> Map.of("source", entry.getKey().canonicalText(),
                "target", entry.getValue().canonicalText())).toList());
        return CanonicalJson.sha256(ResourcePayloadCodec.MUTATION_FINGERPRINT_HASH_DOMAIN, values);
    }

    private MutationRow insertAggregatePending(Command command, String actorId, String fingerprint,
                                               String preconditionHash, Outcome outcome) {
        long started = TemporaryLifecycleDiagnostics.start();
        long now = Instant.now().toEpochMilli();
        State renameBaseline = command.renameName() == null ? null : state(command.responseResource());
        MutationRow row = new MutationRow(command.mutationId(), actorId, fingerprint, command.operationName(),
            command.resource().canonicalText(), command.responseResource().canonicalText(),
            command.source() == null ? null : command.source().canonicalText(),
            command.responseResource().canonicalText(), null, command.expectedRevision(), preconditionHash == null ? "" : preconditionHash,
            Status.PENDING, outcome.resultRevision(), command.mutationId().toString(),
            outcome.resultHash().canonicalText(), false, outcome.resultActivationState(),
            payloadCodec.canonicalInput(outcome.resultPayload()), 0L, "", "", now, now,
            renameBaseline == null ? null : renameBaseline.assetHash(), renameBaseline == null ? null : renameBaseline.corePayloadHash(),
            renameBaseline == null ? null : renameBaseline.corePayloadKind(), null, null, null);
        try {
            storage.begin();
            writeMutation(row, false, command);
            writeAggregateReceipt(new AggregateReceipt(command.mutationId(), command.presentation(),
                projectMetadataResource(), null, command.renameName()));
            storage.commit();
            TemporaryLifecycleDiagnostics.event("aggregate_create_receipt", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, null, null), "outcome", "pending"));
            return row;
        } catch (StorageFailure exception) {
            rollback();
            throw new IllegalStateException("Failed To Persist Aggregate Resource Create Receipt", exception);
        } catch (RuntimeException exception) {
            rollback();
            throw exception;
        } finally {
            endTransaction();
        }
    }

    private AggregateCreateState applyAggregate(Command command, Outcome outcome, String clientId,
                                                FlowResourceMutationLease lease) {
        if (command.renameName() == null) {
            return applyAggregateCreate(command, outcome, clientId, lease);
        }
        ServerResourceLocator resource = command.responseResource();
        registry.renameResource(resource, command.renameName(), command.mutationId(), command.expectedRevision(), lease);
        State primary;
        String primaryPayload;
        if (isCoreResource(resource)) {
            CoreState core = coreState(coreAuthority.load(resource).orElseThrow());
            primary = corePersistedState(core);
            primaryPayload = payloadCodec.canonicalInput(core.payload());
        } else {
            primary = authoritativeState(resource);
            primaryPayload = primary == null ? null : primary.payload();
        }
        State metadata = authoritativeState(projectMetadataResource());
        State previousMetadata = state(projectMetadataResource());
        long metadataRevision = resultRevision(previousMetadata == null ? 0L : previousMetadata.revision());
        if (primary == null || primary.deleted() || !command.mutationId().equals(primary.mutationId())
            || primary.revision() != outcome.resultRevision() || !outcome.resultHash().canonicalText().equals(primary.payloadHash())
            || primary.activationState() != outcome.resultActivationState()
            || metadata == null || metadata.deleted() || !command.mutationId().equals(metadata.mutationId())
            || metadata.revision() != metadataRevision || !hasDisplayName(metadata, resource, command.renameName())) {
            throw new IllegalStateException("Committed rename differs from its typed mutation");
        }
        if (!isCoreResource(resource)) {
            completePostCommitRecovery(resource, primary.mutationId(), primary.revision(), false);
        }
        return new AggregateCreateState(primary, metadata, primaryPayload);
    }

    private boolean hasDisplayName(State metadata, ServerResourceLocator resource, String displayName) {
        Object resources = payload(metadata).get("resources");
        if (!(resources instanceof List<?> entries)) {
            return false;
        }
        return entries.stream().anyMatch(entry -> entry instanceof Map<?, ?> fields
            && resource.resourceType().value().equals(fields.get("type")) && resource.id().equals(fields.get("id"))
            && displayName.equals(fields.get("displayName")));
    }

    private AggregateCreateState applyAggregateCreate(Command command, Outcome outcome, String clientId,
                                                      FlowResourceMutationLease lease) {
        FlowResourceMutationContext context = new FlowResourceMutationContext("protocol", "", "", clientId, lease,
            command.mutationId(), outcome.resultRevision() - 1L, outcome.resultHash().canonicalText());
        Object value = aggregateCreateValue(command);
        long started = TemporaryLifecycleDiagnostics.start();
        AggregateResourceCreateStorage.Result result = aggregateCreateStorage.create(command.responseResource(), value,
            context, command.presentation());
        AggregateCreateState aggregate = validateAggregateResult(command, outcome, result);
        TemporaryLifecycleDiagnostics.event("aggregate_create_storage", started,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, null, null), "outcome", "committed",
                "primaryRevision", aggregate.primary().revision(), "metadataRevision", aggregate.projectMetadata().revision()));
        return aggregate;
    }

    private Object aggregateCreateValue(Command command) {
        try {
            if (isCoreResource(command.responseResource())) {
                return coreBoundary.decode(CanonicalJson.canonicalBytes(command.payload()), command.responseResource());
            }
            FlowResourceAdapter<Object> adapter = adapter(command.responseResource());
            if (adapter == null) {
                throw new IllegalStateException("Resource adapter is unavailable");
            }
            Object value = adapter.deserialize(CanonicalJson.canonicalize(command.payload()));
            String payloadId = value == null ? null : adapter.id(value);
            if (!command.responseResource().id().equals(payloadId)) {
                throw new IllegalArgumentException("Resource payload ID does not match its typed locator");
            }
            adapter.validate(value);
            return value;
        } catch (AggregateResourceCreateStorage.PreCommitRejection rejection) {
            throw rejection;
        } catch (RuntimeException rejection) {
            String message = rejection instanceof CoreGraphMutationValidationException validationFailure
                ? validationFailure.actionableMessage() : safeMessage(rejection);
            throw AggregateResourceCreateStorage.rejectBeforeCommit(
                ProtocolRejectionCode.RESOURCE_OPERATION_FAILED.legacyValue(), message, rejection);
        }
    }

    private AggregateCreateState validateAggregateResult(Command command, Outcome outcome, AggregateResourceCreateStorage.Result result) {
        Objects.requireNonNull(result, "Aggregate create result is required");
        CanonicalPayload<Map<String, Object>> primaryPayload = payloadCodec.canonicalize(result.primary().canonicalPayload());
        CanonicalPayload<Map<String, Object>> metadataPayload = payloadCodec.canonicalize(result.projectMetadata().canonicalPayload());
        boolean core = isCoreResource(result.primary().resource());
        State primary = aggregateState(result.primary(), primaryPayload, !core);
        State metadata = aggregateState(result.projectMetadata(), metadataPayload, true);
        State metadataBaseline = state(projectMetadataResource());
        long metadataRevision;
        try {
            metadataRevision = metadataBaseline == null ? 1L : Math.addExact(metadataBaseline.revision(), 1L);
        } catch (ArithmeticException exception) {
            throw new IllegalStateException("Project metadata revision is exhausted", exception);
        }
        if (!command.responseResource().equals(primary.resource()) || !projectMetadataResource().equals(metadata.resource())
            || !command.mutationId().equals(primary.mutationId()) || !command.mutationId().equals(metadata.mutationId())
            || primary.revision() != outcome.resultRevision() || !command.payloadHash().canonicalText().equals(primary.payloadHash())
            || !payloadCodec.canonicalInput(command.payload()).equals(canonicalInput(primaryPayload))
            || primary.deleted() || metadata.deleted() || metadata.activationState() != ResourceActivationState.ACTIVE
            || metadata.revision() != metadataRevision || core != (primary.assetHash() != null) || metadata.assetHash() != null) {
            throw new IllegalStateException("Aggregate create storage returned a non-authoritative result");
        }
        return new AggregateCreateState(primary, metadata, canonicalInput(primaryPayload));
    }

    private State aggregateState(AggregateResourceCreateStorage.ResourceState resourceState,
                                 CanonicalPayload<Map<String, Object>> canonical, boolean persistPayload) {
        FlowResourceMutationStamp stamp = resourceState.stamp();
        if (!canonical.checksum().canonicalText().equals(stamp.payloadHash())) {
            throw new IllegalStateException("Aggregate create state payload does not match its authoritative stamp");
        }
        if (isCoreResource(resourceState.resource())) {
            State state = corePersistedState(coreState(coreBoundary.decode(
                CanonicalJson.canonicalBytes(canonical.value()), resourceState.resource())));
            FlowResourceMutationStamp actual = new FlowResourceMutationStamp(state.resource().resourceType().value(),
                state.resource().id(), state.revision(), state.mutationId(), state.payloadHash(), state.deleted());
            if (!stamp.equals(actual) || !Objects.equals(resourceState.assetHash(), state.assetHash())
                || !Objects.equals(resourceState.corePayloadHash(), state.corePayloadHash())
                || !Objects.equals(resourceState.corePayloadKind(), state.corePayloadKind())) {
                throw new IllegalStateException("Aggregate Core create state differs from its authoritative identity");
            }
            return state;
        }
        ResourceActivationState activation = activationState(canonical.value(), ResourceActivationState.ACTIVE);
        return new State(resourceState.resource(), stamp.revision(), stamp.mutationId(), stamp.payloadHash(), false,
            persistPayload ? canonicalInput(canonical) : null, activation, resourceState.assetHash(), resourceState.corePayloadHash(),
            resourceState.corePayloadKind());
    }

    private MutationRow commitAggregateApplied(MutationRow pending, AggregateCreateState aggregate) {
        long started = TemporaryLifecycleDiagnostics.start();
        long sequence = nextSequence();
        State primary = aggregate.primary();
        MutationRow row = new MutationRow(pending.mutationId(), pending.actorId(), pending.fingerprint(), pending.operation(),
            pending.requestedResource(), pending.responseResource(), pending.sourceResource(), pending.targetResource(),
            pending.targetActivationState(), pending.expectedRevision(), pending.preconditionHash(), Status.APPLIED,
            primary.revision(), primary.mutationId().toString(), primary.payloadHash(), false, primary.activationState(),
            aggregate.primaryReceiptPayload(), sequence, "", "", pending.createdAt(), Instant.now().toEpochMilli(),
            pending.preconditionAssetHash(), pending.preconditionCorePayloadHash(), pending.preconditionCorePayloadKind(),
            primary.assetHash(), primary.corePayloadHash(), primary.corePayloadKind());
        CoreResourceMutationTransition transition = isCoreResource(primary.resource())
            ? coreTransition(aggregateCoreState(row), row.actorId()) : null;
        AggregateReceipt pendingReceipt = aggregateReceipt(row.mutationId());
        if (pendingReceipt == null) {
            throw new IllegalStateException("Aggregate resource create receipt is missing");
        }
        AggregateReceipt receipt = new AggregateReceipt(row.mutationId(), pendingReceipt.presentation(),
            aggregate.projectMetadata().resource(), aggregate.projectMetadata(), pendingReceipt.renameName());
        try {
            storage.begin();
            writeState(primary);
            writeState(aggregate.projectMetadata());
            writeMutation(row, true);
            writeAggregateReceipt(receipt);
            if (transition != null) {
                writeCoreTransitionOutbox(row.mutationId(), transition);
            }
            storage.commit();
            if (transition != null) {
                retainCoreTransition(row, transition);
            }
            TemporaryLifecycleDiagnostics.event("aggregate_create_authority_commit", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "committed", "sequence", sequence,
                    "primaryRevision", primary.revision(), "metadataRevision", aggregate.projectMetadata().revision()));
            return row;
        } catch (StorageFailure exception) {
            rollback();
            throw new IllegalStateException("Failed To Commit Aggregate Resource Create", exception);
        } catch (RuntimeException exception) {
            rollback();
            throw exception;
        } finally {
            endTransaction();
        }
    }

    private MutationRow insertPending(Command command, String actorId, String fingerprint, String preconditionHash, Outcome outcome) {
        long started = TemporaryLifecycleDiagnostics.start();
        long now = Instant.now().toEpochMilli();
        MutationRow row = new MutationRow(command.mutationId(), actorId, fingerprint, command.operationName(), command.resource().canonicalText(),
            command.responseResource().canonicalText(), command.source() == null ? null : command.source().canonicalText(),
            command.target() == null ? null : command.target().canonicalText(), command.activationState(), command.expectedRevision(),
            preconditionHash == null ? "" : preconditionHash,
            Status.PENDING, outcome.resultRevision(), command.mutationId().toString(), outcome.resultHash() == null ? "" : outcome.resultHash().canonicalText(), outcome.resultDeleted(),
            outcome.resultActivationState(), outcome.resultPayload() == null ? null : payloadCodec.canonicalInput(outcome.resultPayload()), 0, "", "", now, now);
        writeMutation(row, false, command);
        TemporaryLifecycleDiagnostics.event("mutation_receipt_commit", started,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, null, null), "receiptStatus", row.status(),
                "resultRevision", row.resultRevision(), "core", false));
        return row;
    }

    private MutationRow insertTerminal(Command command, String actorId, String fingerprint, String preconditionHash, Outcome outcome) {
        long started = TemporaryLifecycleDiagnostics.start();
        long now = Instant.now().toEpochMilli();
        MutationRow row = new MutationRow(command.mutationId(), actorId, fingerprint, command.operationName(), command.resource().canonicalText(),
            command.responseResource().canonicalText(), command.source() == null ? null : command.source().canonicalText(),
            command.target() == null ? null : command.target().canonicalText(), command.activationState(), command.expectedRevision(),
            preconditionHash == null ? "" : preconditionHash,
            outcome.status(), outcome.resultRevision(), outcome.current() == null ? command.mutationId().toString() : outcome.current().mutationId().toString(),
            outcome.resultHash() == null ? "" : outcome.resultHash().canonicalText(), outcome.resultDeleted(),
            outcome.resultActivationState(), outcome.resultPayload() == null ? null : payloadCodec.canonicalInput(outcome.resultPayload()), 0,
            errorCode(outcome.status()), errorMessage(outcome.status()), now, now);
        writeMutation(row, false, command);
        TemporaryLifecycleDiagnostics.event("mutation_receipt_commit", started,
            TemporaryLifecycleDiagnostics.with(diagnosticIdentity(command, null, null), "receiptStatus", row.status(),
                "resultRevision", row.resultRevision(), "core", false));
        return row;
    }

    private void writeMutation(MutationRow row, boolean update) {
        writeMutation(row, update, null);
    }

    private void writeMutation(MutationRow row, boolean update, Command command) {
        try {
            storage.update(candidate -> {
                if (candidate.mutations.containsKey(row.mutationId()) != update) {
                    throw new IllegalStateException(update ? "Resource mutation receipt is missing" : "Resource mutation ID is already registered");
                }
                candidate.mutations.put(row.mutationId(), row);
                if (command != null && !command.copies().isEmpty()) candidate.copies.put(row.mutationId(), command.copies());
                candidate.mutationResources.computeIfAbsent(row.mutationId(), ignored -> locator(row.responseResource()));
                candidate.mutationSequence = Math.max(candidate.mutationSequence, row.sequence());
            });
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Persist Resource Mutation Receipt", exception);
        }
    }

    private Map<ServerResourceLocator, ServerResourceLocator> mutationCopies(UUID mutationId) {
        try {
            return storage.read().copies.getOrDefault(mutationId, Map.of());
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Copied resource identities are unavailable", failure);
        }
    }

    private AggregateReceipt aggregateReceipt(UUID mutationId) {
        try {
            return storage.read().aggregates.get(mutationId);
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Read Aggregate Resource Create Receipt", exception);
        }
    }

    private void writeAggregateReceipt(AggregateReceipt receipt) throws StorageFailure {
        storage.update(candidate -> {
            AggregateReceipt previous = candidate.aggregates.get(receipt.mutationId());
            if (previous != null && (!Objects.equals(previous.presentation(), receipt.presentation())
                || !Objects.equals(previous.renameName(), receipt.renameName()))) {
                throw new IllegalStateException("Aggregate resource presentation intent changed");
            }
            candidate.aggregates.put(receipt.mutationId(), receipt);
        });
    }

    private ServerResourceLocator projectMetadataResource() {
        return projectMetadataResource(serverId);
    }

    private static ServerResourceLocator projectMetadataResource(ServerId serverId) {
        return new ServerResourceLocator(serverId,
            ContractRef.of(PROTOCOL_OWNER, new ResourceTypeId(PROJECT_METADATA_TYPE)), serverId.canonicalText());
    }

    private MutationRow finishRejected(MutationRow pending, String code, String message) {
        ProtocolRejectionCode rejection = ProtocolRejectionCode.fromResourceError(code);
        MutationRow row = new MutationRow(pending.mutationId(), pending.actorId(), pending.fingerprint(), pending.operation(), pending.requestedResource(), pending.responseResource(),
            pending.sourceResource(), pending.targetResource(), pending.targetActivationState(), pending.expectedRevision(), pending.preconditionHash(), Status.REJECTED,
            pending.resultRevision(), pending.resultMutationId(), pending.resultHash(), pending.resultDeleted(), pending.resultActivationState(), pending.resultPayload(), 0,
            rejection.legacyValue(), message == null || message.isBlank() ? rejection.legacyValue() : message,
            pending.createdAt(), Instant.now().toEpochMilli());
        try {
            storage.begin();
            writeMutation(row, true);
            storage.commit();
            return row;
        } catch (StorageFailure exception) {
            rollback();
            throw new IllegalStateException("Failed To Persist Resource Mutation Failure", exception);
        } finally {
            endTransaction();
        }
    }

    private MutationRow finishTerminal(MutationRow pending, Outcome outcome) {
        if (outcome.status() == Status.PENDING || outcome.current() == null) {
            throw new IllegalArgumentException("A pending mutation requires an authoritative terminal state");
        }
        MutationRow row = new MutationRow(pending.mutationId(), pending.actorId(), pending.fingerprint(),
            pending.operation(), pending.requestedResource(), pending.responseResource(), pending.sourceResource(),
            pending.targetResource(), pending.targetActivationState(), pending.expectedRevision(),
            pending.preconditionHash(), outcome.status(), outcome.resultRevision(),
            outcome.current().mutationId().toString(),
            outcome.resultHash() == null ? "" : outcome.resultHash().canonicalText(), outcome.resultDeleted(),
            outcome.resultActivationState(),
            outcome.resultPayload() == null ? null : payloadCodec.canonicalInput(outcome.resultPayload()), 0,
            errorCode(outcome.status()), errorMessage(outcome.status()), pending.createdAt(),
            Instant.now().toEpochMilli());
        try {
            storage.begin();
            writeMutation(row, true);
            storage.commit();
            return row;
        } catch (StorageFailure exception) {
            rollback();
            throw new IllegalStateException("Failed To Persist Resource Mutation Terminal State", exception);
        } finally {
            endTransaction();
        }
    }

    private MutationRow commitApplied(MutationRow pending, State state) {
        long started = TemporaryLifecycleDiagnostics.start();
        long sequence = nextSequence();
        State coupledProjectMetadata = coupledProjectMetadataState(pending);
        MutationRow row = new MutationRow(pending.mutationId(), pending.actorId(), pending.fingerprint(), pending.operation(), pending.requestedResource(), pending.responseResource(),
            pending.sourceResource(), pending.targetResource(), pending.targetActivationState(), pending.expectedRevision(), pending.preconditionHash(), Status.APPLIED,
            state.revision(), state.mutationId().toString(), state.payloadHash(), state.deleted(), state.activationState(), state.payload(), sequence, "", "",
            pending.createdAt(), Instant.now().toEpochMilli());
        try {
            storage.begin();
            writeState(state);
            if (coupledProjectMetadata != null) {
                writeState(coupledProjectMetadata);
            }
            writeMutation(row, true);
            storage.update(candidate -> candidate.genericPending.add(row.mutationId()));
            storage.commit();
            coupledProjectMetadataRepairs.remove(pending.mutationId());
            retainGenericPublication(state);
            if (coupledProjectMetadata != null) {
                retainGenericPublication(coupledProjectMetadata);
            }
            TemporaryLifecycleDiagnostics.event("storage_metadata_commit", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "committed", "core", false,
                    "metadataCoupled", coupledProjectMetadata != null, "sequence", sequence));
            return row;
        } catch (StorageFailure exception) {
            rollback();
            TemporaryLifecycleDiagnostics.event("storage_metadata_commit", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "failed", "core", false,
                    "failure", exception.getClass().getSimpleName()));
            throw new IllegalStateException("Failed To Commit Resource Mutation", exception);
        } finally {
            endTransaction();
        }
    }

    private long nextSequence() {
        try {
            return Math.addExact(storage.read().mutationSequence, 1L);
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Allocate Resource Mutation Sequence", exception);
        }
    }

    private void writeState(State state) throws StorageFailure {
        storage.update(candidate -> candidate.states.put(state.resource(), state));
    }

    private MutationRow mutation(UUID mutationId) {
        try {
            return storage.read().mutations.get(mutationId);
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Read Resource Mutation Receipt", exception);
        }
    }

    private State state(ServerResourceLocator resource) {
        try {
            return resource == null ? null : storage.read().states.get(resource);
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Read Resource Mutation State", exception);
        }
    }

    private long dataVersion() throws StorageFailure {
        return storage.read().sequence;
    }

    private State synchronize(ServerResourceLocator resource) {
        ServerResourceLocator canonical = canonicalResource(resource);
        if (isProjectMetadata(canonical)) {
            return synchronizeProjectMetadata(canonical);
        }
        State persisted = state(resource);
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + resource.resourceType().value());
        }
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        if (persisted == null) {
            if (stamp != null && coordinatedWorldGen(resource)) {
                return bootstrapState(authoritativeState(resource, adapter));
            }
            if (stamp == null) {
                Object value = adapter.get(resource.id());
                if (value != null) {
                    throw new IllegalStateException("A live resource has no authoritative mutation stamp");
                }
                return null;
            }
            if (stamp.deleted()) {
                return bootstrap(resource, stamp, null);
            }
            Object value = adapter.get(resource.id());
            if (value == null) {
                throw new IllegalStateException("An authoritative live resource is missing from its adapter");
            }
            return bootstrap(resource, stamp, value, adapter);
        }
        if (stamp != null && stamp.revision() > persisted.revision() && coordinatedWorldGen(resource)) {
            State adopted = reconcileWorldGenHead(persisted, stamp, adapter);
            if (adopted != null) return adopted;
        }
        verifyStamp(resource, stamp, persisted.revision(), persisted.mutationId(), new ContentHash(persisted.payloadHash()), persisted.deleted());
        if (coordinatedWorldGen(resource)) {
            return persisted;
        }
        if (persisted.deleted()) {
            return persisted;
        }
        Object value = adapter.get(resource.id());
        if (value == null) {
            throw new IllegalStateException("A durable live resource is missing from its authoritative adapter");
        }
        String hash = canonical(adapter.serialize(value)).checksum().canonicalText();
        if (!persisted.payloadHash().equals(hash) || !persisted.activationState().equals(activationState(adapter.serialize(value), persisted.activationState()))) {
            throw new IllegalStateException("The authoritative adapter changed outside the durable resource boundary");
        }
        return persisted;
    }

    private State reconcileWorldGenHead(State before, FlowResourceMutationStamp stamp, FlowResourceAdapter<Object> adapter) {
        ServerResourceLocator resource = before.resource();
        AssetKey key = new AssetKey(resource.resourceType().value(), resource.id());
        long epoch = authorityEpoch.current();
        long generation = coordinator.committedSequence();
        var asset = coordinator.committedAsset(key).orElse(null);
        if (asset == null || asset.state().revision() != stamp.revision()
            || (asset.state() instanceof Deleted) != stamp.deleted()
            || !asset.mutationId().value().equals(stamp.mutationId().toString())) return null;
        try {
            long rootSequence = worldGenSuccessor(before, asset.state(), asset.mutationId());
            if (rootSequence == 0L) return null;
            State after = authoritativeState(resource, adapter);
            if (after == null || !matchesAdoption(after, new AdoptionStamp(asset.state(), asset.mutationId(), stamp.payloadHash()))) {
                throw new IllegalStateException("WorldGen authority changed during resource recovery");
            }
            FlowResourceKey mutationKey = new FlowResourceKey(key.type(), key.id());
            List<MutationRow> superseded = new ArrayList<>();
            for (MutationRow pending : storage.read().pending) {
                if (!mutationKeys(command(pending)).contains(mutationKey)) continue;
                if (coordinator.mutation(pending.mutationId()).isPresent()) return null;
                ServerResourceLocator target = locator(pending.responseResource());
                if (!resource.equals(target) && !worldGenRecoveryTargetUnchanged(target)) return null;
                superseded.add(pending);
            }
            StartupSettlement settlement = coordinator.read(snapshot -> {
                if (authorityEpoch.current() != epoch || generation != snapshot.rootSequence() || !asset.state().equals(snapshot.states().get(key))
                    || !asset.mutationId().equals(snapshot.lineages().get(key))) {
                    throw new IllegalStateException("WorldGen authority changed before resource recovery committed");
                }
                try {
                    storage.begin();
                    for (MutationRow pending : superseded) {
                        writeMutation(startupTerminal(pending, Status.REJECTED, 0L, ProtocolRejectionCode.RESOURCE_REVISION_CONFLICT.legacyValue(),
                            "WorldGen Project Changed. Reload Before Retrying"), true);
                    }
                    StartupSettlement adopted = writeAdoptedHead(before, after, before.revision(), rootSequence, null);
                    storage.commit();
                    return adopted;
                } catch (StorageFailure | RuntimeException failure) {
                    rollback();
                    throw new IllegalStateException("Failed To Commit WorldGen Resource Recovery", failure);
                } finally {
                    endTransaction();
                }
            });
            publishStartup(settlement);
            return after;
        } catch (IOException | StorageFailure failure) {
            throw new IllegalStateException("Failed To Verify WorldGen Resource Recovery", failure);
        }
    }

    private boolean worldGenRecoveryTargetUnchanged(ServerResourceLocator target) {
        FlowResourceAdapter<Object> targetAdapter = adapter(target);
        if (targetAdapter == null) return false;
        State baseline = state(target);
        FlowResourceMutationStamp observed = readStamp(target, targetAdapter);
        if (baseline == null) return observed == null;
        return matchesStamp(baseline, observed);
    }

    private boolean coordinatedWorldGen(ServerResourceLocator resource) {
        return coordinator != null && resource != null && ReSyncResourceCatalog.WORLDGEN.equals(resource.resourceType().value());
    }

    private CanonicalPayload<Map<String, Object>> adapterPayload(ServerResourceLocator resource, FlowResourceAdapter<Object> adapter,
                                                                  FlowResourceMutationStamp stamp) {
        if (coordinatedWorldGen(resource)) {
            try {
                byte[] bytes = coordinator.evidenceAsset(new AssetKey(stamp.type(), stamp.id()));
                JsonObject payload = JsonAssetStore.logicalPayload(JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject());
                CanonicalPayload<Map<String, Object>> canonical = canonical(payload.toString());
                verifyStamp(resource, readStamp(resource, adapter), stamp.revision(), stamp.mutationId(), canonical.checksum(), false);
                return canonical;
            } catch (IOException failure) {
                throw new IllegalStateException("Failed To Read Committed WorldGen Payload", failure);
            }
        }
        Object value = adapter.get(resource.id());
        return value == null ? null : canonical(adapter.serialize(value));
    }

    private State resourceState(ServerResourceLocator resource) {
        return isCoreResource(resource) ? coreStateOrNull(resource) : synchronize(resource);
    }

    private State coreStateOrNull(ServerResourceLocator resource) {
        CoreState current = synchronizeCore(resource);
        return current == null ? null : corePersistedState(current);
    }

    private State synchronizeProjectMetadata(ServerResourceLocator resource) {
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + resource.resourceType().value());
        }
        State persisted = state(resource);
        FlowResourceAdapter.MutationObservation observation = adapter.readMutationObservation(resource.id());
        ProjectMetadataCache cached = projectMetadataCache;
        if (cached != null && cached.adapter() == adapter && cached.observation().equals(observation)
            && sameResourceState(cached.state(), persisted) && matchesProjectMetadataObservation(persisted, observation)) {
            return persisted;
        }
        State reconciled = synchronizeProjectMetadataFull(resource, adapter, persisted);
        cacheProjectMetadata(adapter, reconciled);
        return reconciled;
    }

    private State synchronizeProjectMetadataFull(ServerResourceLocator resource, FlowResourceAdapter<Object> adapter,
                                                 State persisted) {
        State current = authoritativeState(resource, adapter);
        if (current == null) {
            if (persisted != null) {
                throw new IllegalStateException("The project metadata authority is missing a durable resource");
            }
            return null;
        }
        if (persisted == null) {
            return bootstrapState(current);
        }
        if (sameResourceState(persisted, current)) {
            return persisted;
        }
        State recovered = recoverUnreceiptedProjectMetadataState(persisted, current, adapter);
        if (recovered != null) {
            persistReconciledProjectMetadata(recovered);
            return recovered;
        }
        requireForwardProjectMetadataState(persisted, current);
        persistReconciledProjectMetadata(current);
        return current;
    }

    private void cacheProjectMetadataAfterCommit(State state) {
        try {
            cacheProjectMetadata(adapter(projectMetadataResource()), state);
        } catch (RuntimeException exception) {
            projectMetadataCache = null;
            Log.warn("Project metadata observation was unavailable after commit: " + safeMessage(exception));
        }
    }

    private void cacheProjectMetadata(FlowResourceAdapter<Object> adapter, State state) {
        projectMetadataCache = null;
        if (adapter == null || state == null) {
            return;
        }
        FlowResourceAdapter.MutationObservation observation = adapter.readMutationObservation(state.resource().id());
        if (matchesProjectMetadataObservation(state, observation)) {
            projectMetadataCache = new ProjectMetadataCache(adapter, observation, state);
        }
    }

    private boolean matchesProjectMetadataObservation(State state, FlowResourceAdapter.MutationObservation observation) {
        return observation != null && matchesStamp(state, observation.stamp());
    }

    private boolean matchesStamp(State state, FlowResourceMutationStamp stamp) {
        return state != null && stamp != null
            && state.resource().resourceType().value().equals(stamp.type()) && state.resource().id().equals(stamp.id())
            && state.revision() == stamp.revision() && state.mutationId().equals(stamp.mutationId())
            && state.payloadHash().equals(stamp.payloadHash()) && state.deleted() == stamp.deleted();
    }

    private State authoritativeState(ServerResourceLocator resource) {
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + resource.resourceType().value());
        }
        return authoritativeState(resource, adapter);
    }

    private State authoritativeState(ServerResourceLocator resource, FlowResourceAdapter<Object> adapter) {
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        if (stamp == null) {
            Object value = adapter.get(resource.id());
            if (value != null) {
                throw new IllegalStateException("A live resource has no authoritative mutation stamp");
            }
            return null;
        }
        if (stamp.deleted()) {
            return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), true, null, null);
        }
        CanonicalPayload<Map<String, Object>> canonical = adapterPayload(resource, adapter, stamp);
        if (canonical == null) {
            throw new IllegalStateException("An authoritative live resource is missing from its adapter");
        }
        ContentHash hash = canonical.checksum();
        if (isProjectMetadata(resource) && !stamp.payloadHash().equals(hash.canonicalText())) {
            State repaired = new State(resource, stamp.revision(), stamp.mutationId(), hash.canonicalText(), false,
                canonicalInput(canonical), activationState(canonical.value(), ResourceActivationState.ACTIVE));
            State recovered = recoverUnreceiptedProjectMetadataState(state(resource), repaired, adapter);
            if (recovered != null) {
                return recovered;
            }
            requireProjectMetadataAdvanceReceipt(repaired);
            return repaired;
        }
        verifyStamp(resource, stamp, stamp.revision(), stamp.mutationId(), hash, false);
        return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), false,
            canonicalInput(canonical), activationState(canonical.value(), ResourceActivationState.ACTIVE));
    }

    private void requireForwardProjectMetadataState(State persisted, State current) {
        if (current.deleted()) {
            throw new IllegalStateException("Project metadata deletion cannot be reconciled from a side effect");
        }
        if (current.revision() < persisted.revision()) {
            throw new IllegalStateException("The project metadata authority moved backwards");
        }
        if (current.revision() == persisted.revision()) {
            throw new IllegalStateException("The project metadata authority changed identity at the same revision");
        }
        requireProjectMetadataAdvanceReceipt(current);
    }

    private void requireProjectMetadataAdvanceReceipt(State current) {
        if (hasPendingMutation(current.resource())) {
            throw new IllegalStateException("A project metadata mutation is still pending");
        }
        MutationRow row = mutation(current.mutationId());
        if (row == null || row.status() != Status.APPLIED) {
            throw new IllegalStateException("Project metadata advanced without an applied durable mutation receipt");
        }
        ServerResourceLocator primary = locator(row.responseResource());
        if (!serverId.equals(primary.serverId()) || isProjectMetadata(primary)
            || !Objects.equals(row.resultMutationId(), current.mutationId().toString())) {
            throw new IllegalStateException("Project metadata advance is not bound to an applied payload mutation");
        }
    }

    private void persistReconciledProjectMetadata(State current) {
        try {
            storage.begin();
            writeState(current);
            storage.commit();
        } catch (StorageFailure exception) {
            rollback();
            throw new IllegalStateException("Failed To Reconcile Project Metadata State", exception);
        } finally {
            endTransaction();
        }
    }

    private State recoverUnreceiptedProjectMetadataState(State persisted, State current,
                                                           FlowResourceAdapter<Object> adapter) {
        if (persisted == null || current == null || persisted.deleted() || current.deleted()
            || hasPendingMutation(persisted.resource())) {
            return null;
        }
        long revision;
        try {
            revision = Math.addExact(persisted.revision(), 1L);
        } catch (ArithmeticException exception) {
            throw new IllegalStateException("Project metadata lineage revision is exhausted", exception);
        }
        boolean baselinePayloadDrift = current.revision() == persisted.revision()
            && current.mutationId().equals(persisted.mutationId())
            && !current.payloadHash().equals(persisted.payloadHash());
        boolean committedRepair = current.revision() > persisted.revision();
        if (!baselinePayloadDrift && !committedRepair) {
            return null;
        }
        FlowResourceMutationStamp recovered = adapter.recoverUnreceiptedProjectMetadataLineage(
            persisted.revision(), persisted.mutationId(), persisted.payloadHash());
        if (recovered == null) {
            return null;
        }
        FlowResourceMutationStamp published = readStamp(persisted.resource(), adapter);
        Object value = adapter.get(persisted.resource().id());
        if (published == null || published.deleted() || recovered.deleted() || value == null
            || recovered.revision() <= persisted.revision() || published.revision() != recovered.revision()
            || recovered.revision() != (baselinePayloadDrift ? revision : current.revision())
            || !published.mutationId().equals(recovered.mutationId())
            || !published.payloadHash().equals(recovered.payloadHash())) {
            throw new IllegalStateException("Unreceipted project metadata lineage recovery is not authoritative");
        }
        CanonicalPayload<Map<String, Object>> canonical = canonical(adapter.serialize(value));
        String hash = canonical.checksum().canonicalText();
        if (!hash.equals(recovered.payloadHash())) {
            throw new IllegalStateException("Unreceipted project metadata lineage recovery payload is not canonical");
        }
        return new State(persisted.resource(), recovered.revision(), recovered.mutationId(), hash, false,
            canonicalInput(canonical), activationState(canonical.value(), ResourceActivationState.ACTIVE));
    }

    private boolean exactLineageAsset(JsonObject asset, AssetTransactionCoordinator.Live expected,
                                      AssetTransactionCoordinator.Live result, String payloadHash) {
        if (!"WRITE".equals(string(asset, "operation")) || !payloadHash.equals(string(asset, "payloadHash"))
            || !asset.has("expected") || !asset.get("expected").isJsonObject()) {
            return false;
        }
        JsonObject value = asset.getAsJsonObject("expected");
        return "LIVE".equals(string(value, "kind")) && value.has("revision")
            && value.get("revision").getAsLong() == expected.revision()
            && expected.hash().equals(string(value, "hash")) && result.hash().equals(payloadHash);
    }

    private boolean matchesProjectMetadataLineageHash(String hash, long revision, UUID mutationId, String payloadHash) {
        JsonObject lineage = projectMetadataLineage(revision, mutationId, payloadHash);
        return hash.equals(StorageSafety.sha256(gson.toJson(lineage).getBytes(StandardCharsets.UTF_8)))
            || hash.equals(StorageSafety.sha256(PRETTY_LINEAGE_GSON.toJson(lineage).getBytes(StandardCharsets.UTF_8)));
    }

    private JsonObject projectMetadataLineage(long revision, UUID mutationId, String payloadHash) {
        JsonObject lineage = new JsonObject();
        lineage.addProperty("format", "project-metadata-lineage-v1");
        lineage.addProperty("type", PROJECT_METADATA_TYPE);
        lineage.addProperty("id", serverId.canonicalText());
        lineage.addProperty("revision", revision);
        lineage.addProperty("mutationId", mutationId.toString());
        lineage.addProperty("payloadHash", payloadHash);
        lineage.addProperty("deleted", false);
        return lineage;
    }

    private static String string(JsonObject value, String name) {
        return value != null && value.has(name) && value.get(name).isJsonPrimitive() ? value.get(name).getAsString() : null;
    }

    private static Optional<UUID> uuid(String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private State coupledProjectMetadataState(MutationRow pending) {
        ServerResourceLocator primary = locator(pending.responseResource());
        if (isProjectMetadata(primary)) {
            return null;
        }
        ServerResourceLocator resource = projectMetadataResource();
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            return null;
        }
        State current = authoritativeState(resource, adapter);
        if (current == null) {
            return null;
        }
        if (current.deleted()) {
            throw new IllegalStateException("Project metadata deletion cannot accompany a resource mutation");
        }
        State persisted = state(current.resource());
        if (persisted != null && sameResourceState(persisted, current)) {
            return null;
        }
        if (persisted != null && (!pending.mutationId().equals(current.mutationId())
            || current.revision() > Math.addExact(persisted.revision(), 1L))) {
            State historical = historicalCoupledProjectMetadataState(pending);
            if (historical != null) {
                return historical;
            }
        }
        if (pending.mutationId().equals(current.mutationId())) {
            if (persisted == null) {
                if (current.revision() != 1L) {
                    throw new IllegalStateException("The coupled project metadata baseline is unavailable");
                }
            } else {
                try {
                    if (current.revision() != Math.addExact(persisted.revision(), 1L)) {
                        throw new IllegalStateException("The coupled project metadata revision did not advance exactly once");
                    }
                } catch (ArithmeticException exception) {
                    throw new IllegalStateException("The coupled project metadata revision is exhausted", exception);
                }
            }
            return current;
        }
        State repaired = coupledProjectMetadataRepairs.get(pending.mutationId());
        if (repaired != null) {
            if (!sameResourceState(repaired, current) || persisted == null
                || current.revision() != Math.addExact(persisted.revision(), 1L)) {
                throw new IllegalStateException("The coupled project metadata repair does not match durable authority");
            }
            return current;
        }
        if (persisted == null) {
            requireProjectMetadataAdvanceReceipt(current);
            return current;
        }
        requireForwardProjectMetadataState(persisted, current);
        return current;
    }

    private State historicalCoupledProjectMetadataState(MutationRow pending) {
        return historicalCoupledProjectMetadataState(locator(pending.responseResource()), pending.mutationId(), pending.resultRevision());
    }

    private State historicalCoupledProjectMetadataState(ServerResourceLocator primary, UUID mutationId, long resultRevision) {
        State baseline = state(projectMetadataResource());
        Path assetsRoot = activeScopeRoot.resolve("assets").toAbsolutePath().normalize();
        if (baseline == null || baseline.deleted() || baseline.payload() == null || isProjectMetadata(primary)
            || !Files.isDirectory(assetsRoot.resolve(".store"), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(assetsRoot, gson)) {
            AssetTransactionCoordinator.MutationView committed = coordinator.mutation(mutationId).orElse(null);
            if (committed == null) {
                return null;
            }
            AssetTransactionCoordinator.AssetKey primaryKey = new AssetTransactionCoordinator.AssetKey(
                primary.resourceType().value(), primary.id());
            AssetTransactionCoordinator.AssetKey lineageKey = new AssetTransactionCoordinator.AssetKey(
                PROJECT_METADATA_LINEAGE_TYPE, PROJECT_METADATA_LINEAGE_ID);
            AssetTransactionCoordinator.Snapshot snapshot = coordinator.read(Function.identity());
            AssetTransactionCoordinator.ExpectedState primaryState = committed.result().states().get(primaryKey);
            AssetTransactionCoordinator.ExpectedState lineageState = committed.result().states().get(lineageKey);
            if (primaryState == null || primaryState.revision() != resultRevision
                || !primaryState.equals(snapshot.states().get(primaryKey))
                || !snapshot.mutationValue(primaryKey).filter(mutationId.toString()::equals).isPresent()
                || !(lineageState instanceof AssetTransactionCoordinator.Live lineage)) {
                return null;
            }
            JsonObject intent = committed.intent();
            JsonObject expectedProject = intent.getAsJsonObject("expectedProject");
            AssetProjectMetadata previousProject = AssetProjectMetadata.of(JsonParser.parseString(baseline.payload()).getAsJsonObject());
            if (expectedProject == null || !expectedProject.has("revision")) {
                return null;
            }
            String expectedProjectHash = string(expectedProject, "hash");
            boolean unchangedProject = committed.result().project().hash().equals(expectedProjectHash)
                && committed.result().project().revision() == expectedProject.get("revision").getAsLong()
                && committed.projectAfter().canonicalJson().equals(previousProject.canonicalJson());
            if (!previousProject.hash().equals(expectedProjectHash) && !unchangedProject) {
                return null;
            }
            long revision = Math.addExact(baseline.revision(), 1L);
            CanonicalPayload<Map<String, Object>> payload = canonical(gson.toJson(committed.projectAfter().document()));
            String hash = payload.checksum().canonicalText();
            if (!matchesProjectMetadataLineageHash(lineage.hash(), revision, mutationId, hash)) {
                return null;
            }
            JsonArray assets = intent.getAsJsonArray("assets");
            if (assets == null) {
                return null;
            }
            for (JsonElement element : assets) {
                JsonObject asset = element.getAsJsonObject();
                if (!lineageKey.type().equals(string(asset, "type")) || !lineageKey.id().equals(string(asset, "id"))) {
                    continue;
                }
                JsonObject expected = asset.getAsJsonObject("expected");
                if (expected == null || !"LIVE".equals(string(expected, "kind")) || !expected.has("revision")) {
                    return null;
                }
                long expectedRevision = expected.get("revision").getAsLong();
                String expectedHash = string(expected, "hash");
                if (expectedHash == null || lineage.revision() != Math.addExact(expectedRevision, 1L)
                    || !matchesProjectMetadataLineageHash(expectedHash, baseline.revision(), baseline.mutationId(), baseline.payloadHash())
                    || !exactLineageAsset(asset, new AssetTransactionCoordinator.Live(expectedRevision, expectedHash), lineage, lineage.hash())) {
                    return null;
                }
                return new State(baseline.resource(), revision, mutationId, hash, false,
                    canonicalInput(payload), ResourceActivationState.ACTIVE);
            }
            return null;
        } catch (IOException exception) {
            throw new IllegalStateException("Failed To Read Coupled Resource Mutation History", exception);
        }
    }

    private void recoverCoupledProjectMetadataLineage(MutationRow pending, State applied) {
        if (historicalCoupledProjectMetadataState(pending) != null) {
            return;
        }
        ServerResourceLocator primary = locator(pending.responseResource());
        if (isProjectMetadata(primary) || applied == null || applied.deleted() || applied.payloadHash() == null) {
            return;
        }
        ServerResourceLocator resource = projectMetadataResource();
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            return;
        }
        State persisted = state(resource);
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        if (persisted == null || stamp == null || stamp.deleted()) {
            return;
        }
        Object value = adapter.get(resource.id());
        if (value == null) {
            throw new IllegalStateException("Project metadata payload is unavailable during lineage recovery");
        }
        CanonicalPayload<Map<String, Object>> canonical = canonical(adapter.serialize(value));
        String currentHash = canonical.checksum().canonicalText();
        if (currentHash.equals(persisted.payloadHash())) {
            return;
        }
        long revision;
        try {
            revision = Math.addExact(persisted.revision(), 1L);
        } catch (ArithmeticException exception) {
            throw new IllegalStateException("Project metadata lineage revision is exhausted", exception);
        }
        boolean baseline = stamp.revision() == persisted.revision()
            && stamp.mutationId().equals(persisted.mutationId())
            && stamp.payloadHash().equals(persisted.payloadHash());
        boolean committedRepair = stamp.revision() == revision && stamp.payloadHash().equals(currentHash);
        if (!baseline && !committedRepair) {
            throw new IllegalStateException("Project metadata lineage recovery candidate is ambiguous");
        }
        FlowResourceMutationStamp repairedStamp = adapter.recoverProjectMetadataLineage(pending.mutationId(),
            primary.resourceType().value(), primary.id(), applied.revision(), applied.payloadHash(),
            persisted.revision(), persisted.mutationId(), persisted.payloadHash());
        if (repairedStamp == null || repairedStamp.deleted() || repairedStamp.revision() != revision
            || !repairedStamp.payloadHash().equals(currentHash)) {
            throw new IllegalStateException("Project metadata lineage recovery did not publish exact authority");
        }
        State repaired = authoritativeState(resource, adapter);
        if (repaired == null || repaired.deleted() || repaired.revision() != revision
            || !repaired.mutationId().equals(repairedStamp.mutationId())
            || !repaired.payloadHash().equals(currentHash)) {
            throw new IllegalStateException("Project metadata lineage recovery is not authoritative");
        }
        coupledProjectMetadataRepairs.put(pending.mutationId(), repaired);
    }

    private void reconcileProjectMetadataState() {
        ServerResourceLocator resource = projectMetadataResource();
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            return;
        }
        State current = authoritativeState(resource, adapter);
        State persisted = state(resource);
        if (current == null) {
            if (persisted != null) {
                throw new IllegalStateException("The project metadata authority is missing a durable resource");
            }
            return;
        }
        if (persisted == null) {
            bootstrapState(current);
            return;
        }
        if (sameResourceState(persisted, current)) {
            return;
        }
        State recovered = recoverUnreceiptedProjectMetadataState(persisted, current, adapter);
        if (recovered != null) {
            persistReconciledProjectMetadata(recovered);
            return;
        }
        requireForwardProjectMetadataState(persisted, current);
        persistReconciledProjectMetadata(current);
    }

    private boolean hasPendingMutation(ServerResourceLocator resource) {
        String canonical = resource.canonicalText();
        try {
            return storage.read().pending.stream().anyMatch(row -> canonical.equals(row.requestedResource())
                || canonical.equals(row.responseResource()) || canonical.equals(row.sourceResource()) || canonical.equals(row.targetResource()));
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Read Pending Resource Mutation", exception);
        }
    }

    private boolean sameResourceState(State first, State second) {
        return first != null && second != null && first.resource().equals(second.resource()) && sameState(first, second)
            && Objects.equals(first.payload(), second.payload());
    }

    private boolean isProjectMetadata(ServerResourceLocator resource) {
        return resource != null && PROJECT_METADATA_TYPE.equals(resource.resourceType().value());
    }

    private State synchronizeExternal(ServerResourceLocator resource, UUID mutationId, long expectedRevision,
                                      ContentHash expectedHash, boolean deleted, Map<String, Object> expectedPayload,
                                      ResourceActivationState expectedActivationState) {
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + resource.resourceType().value());
        }
        FlowResourceMutationStamp stamp = readStamp(resource, adapter);
        verifyStamp(resource, stamp, expectedRevision, mutationId, expectedHash, deleted);
        if (deleted) {
            return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), true, null, null);
        }
        CanonicalPayload<Map<String, Object>> canonical = adapterPayload(resource, adapter, stamp);
        if (canonical == null) {
            throw new IllegalStateException("The mutation boundary did not publish its resource");
        }
        if (expectedHash != null && !expectedHash.equals(canonical.checksum())) {
            throw new IllegalStateException("The authoritative adapter published a different resource payload");
        }
        ResourceActivationState activationState = activationState(canonical.value(), expectedActivationState == null
            ? ResourceActivationState.ACTIVE : expectedActivationState);
        if (expectedActivationState != null && activationState != expectedActivationState) {
            throw new IllegalStateException("The mutation boundary did not publish its requested activation state");
        }
        if (!stamp.payloadHash().equals(canonical.checksum().canonicalText())) {
            throw new IllegalStateException("The authoritative mutation stamp does not match its serialized resource");
        }
        return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), false, canonicalInput(canonical), activationState);
    }

    private void completePostCommitRecovery(ServerResourceLocator resource, UUID mutationId, long revision, boolean deleted) {
        FlowResourceAdapter<Object> adapter = adapter(resource);
        if (adapter == null) {
            throw new IllegalStateException("Resource adapter is unavailable: " + resource.resourceType().value());
        }
        adapter.completePostCommitRecovery(resource.id(), mutationId, revision, deleted);
    }

    private State bootstrap(ServerResourceLocator resource, FlowResourceMutationStamp stamp, Object value,
                            FlowResourceAdapter<Object> adapter) {
        CanonicalPayload<Map<String, Object>> canonical = canonical(adapter.serialize(value));
        if (!stamp.payloadHash().equals(canonical.checksum().canonicalText())) {
            throw new IllegalStateException("The authoritative mutation stamp does not match the live resource");
        }
        State state = new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), false, canonicalInput(canonical),
            activationState(canonical.value(), ResourceActivationState.ACTIVE));
        return bootstrapState(state);
    }

    private State bootstrap(ServerResourceLocator resource, FlowResourceMutationStamp stamp, Object value) {
        State state = new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), true, null, null);
        return bootstrapState(state);
    }

    private State bootstrapState(State state) {
        try {
            storage.begin();
            writeState(state);
            storage.commit();
            return state;
        } catch (StorageFailure exception) {
            rollback();
            throw new IllegalStateException("Failed To Bootstrap Durable Resource State", exception);
        } finally {
            endTransaction();
        }
    }

    private void validatePayloadIdentity(Command command, FlowResourceAdapter<Object> adapter) {
        if (!"CREATE".equals(command.operationName()) && !"SAVE".equals(command.operationName())) {
            return;
        }
        if (command.payload() == null) {
            throw new IllegalArgumentException("Resource payload is required");
        }
        Object value = adapter.deserialize(CanonicalJson.canonicalize(command.payload()));
        String payloadId = value == null ? null : adapter.id(value);
        if (payloadId == null || !command.responseResource().id().equals(payloadId)) {
            throw new IllegalArgumentException("Resource payload ID does not match its typed locator");
        }
    }

    private FlowOperationResult<?> applyExternal(Command command, Outcome outcome, String clientId,
                                                 FlowResourceMutationLease lease) {
        FlowResourceMutationContext context = new FlowResourceMutationContext("protocol", "", "", clientId, lease,
            command.mutationId(), "CREATE".equals(command.operationName()) ? outcome.resultRevision() - 1L : command.expectedRevision(),
            outcome.resultHash() == null ? "" : outcome.resultHash().canonicalText());
        String type = command.responseResource().resourceType().value();
        if ("CREATE".equals(command.operationName())) {
            ExternalPayload payload = deserializeExternalPayload(command, outcome);
            if (payload.failure() != null) {
                return payload.failure();
            }
            return registry.create(type, payload.value(), context);
        }
        if ("SAVE".equals(command.operationName())) {
            ExternalPayload payload = deserializeExternalPayload(command, outcome);
            if (payload.failure() != null) {
                return payload.failure();
            }
            return registry.update(type, payload.value(), context);
        }
        if ("DELETE".equals(command.operationName())) {
            return registry.delete(type, command.responseResource().id(), context);
        }
        if ("ACTIVATE".equals(command.operationName())) {
            try {
                String serialized = registry.setEnabledAuthoritative(context, type, command.responseResource().id(),
                    command.activationState() == ResourceActivationState.ACTIVE);
                return FlowOperationResult.success(serialized);
            } catch (FlowResourceAdapter.PreCommitRejection rejection) {
                return FlowOperationResult.failure("RESOURCE_ACTIVATION_REJECTED", safeMessage(rejection), Map.of("resourceType", type));
            }
        }
        return registry.duplicate(type, command.source().id(), command.responseResource().id(), context);
    }

    private ExternalPayload deserializeExternalPayload(Command command, Outcome outcome) {
        try {
            return new ExternalPayload(adapter(command.responseResource()).deserialize(CanonicalJson.canonicalize(outcome.resultPayload())), null);
        } catch (RuntimeException failure) {
            return new ExternalPayload(null, FlowOperationResult.failure("RESOURCE_PAYLOAD_INVALID", safeMessage(failure),
                Map.of("failureType", failure.getClass().getSimpleName())));
        }
    }

    private record ExternalPayload(Object value, FlowOperationResult<?> failure) {
    }

    private String registryOperation(Command command) {
        return switch (command.operationName()) {
            case "SAVE" -> "update";
            case "ACTIVATE" -> "save";
            default -> command.operationName().toLowerCase(Locale.ROOT);
        };
    }

    private boolean supportsExactMutation(Command command) {
        FlowResourceAdapter<Object> responseAdapter = adapter(command.responseResource());
        if (!supportsExactAdapter(responseAdapter, registryOperation(command))) {
            return false;
        }
        if ("DUPLICATE".equals(command.operationName())) {
            FlowResourceAdapter<Object> sourceAdapter = adapter(command.source());
            return supportsExactAdapter(sourceAdapter, "duplicate");
        }
        return true;
    }

    private boolean supportsExactAdapter(FlowResourceAdapter<Object> adapter, String operation) {
        return adapter != null && adapter.durable() && adapter.supportsAuthoritativeMutationIdentity()
            && adapter.supportedOperations().contains(operation);
    }

    private List<FlowResourceKey> mutationKeys(Command command) {
        try {
            List<FlowResourceKey> keys = new ArrayList<>();
            if (command.source() != null) {
                keys.add(new FlowResourceKey(command.source().resourceType().value(), command.source().id()));
            }
            keys.add(new FlowResourceKey(command.responseResource().resourceType().value(), command.responseResource().id()));
            FlowResourceAdapter<Object> responseAdapter = adapter(command.responseResource());
            if (command.aggregate() || "DUPLICATE".equals(command.operationName())
                && responseAdapter != null && responseAdapter.supportsAggregateCreate()) {
                keys.add(new FlowResourceKey(PROJECT_METADATA_TYPE, serverId.canonicalText()));
            }
            return keys.stream().sorted().toList();
        } catch (RuntimeException exception) {
            return List.of();
        }
    }

    private boolean hasDuplicateKeys(List<FlowResourceKey> keys) {
        return keys.size() != new LinkedHashSet<>(keys).size();
    }

    private boolean hasOtherPendingMutation(Command command) {
        Set<String> resources = new LinkedHashSet<>();
        resources.add(command.resource().canonicalText());
        resources.add(command.responseResource().canonicalText());
        if (command.source() != null) resources.add(command.source().canonicalText());
        if (command.target() != null) resources.add(command.target().canonicalText());
        boolean metadata = mutationKeys(command).contains(new FlowResourceKey(PROJECT_METADATA_TYPE, serverId.canonicalText()));
        if (metadata) resources.add(projectMetadataResource().canonicalText());
        try {
            AuthorityState admitted = storage.read();
            for (MutationRow row : admitted.pending) {
                if (command.mutationId().equals(row.mutationId())) continue;
                if (resources.contains(row.requestedResource()) || resources.contains(row.responseResource())
                    || row.sourceResource() != null && resources.contains(row.sourceResource())
                    || row.targetResource() != null && resources.contains(row.targetResource())
                    || admitted.aggregates.containsKey(row.mutationId()) && (metadata || isProjectMetadata(command.responseResource()))) return true;
                if (metadata && "DUPLICATE".equals(row.operation())) {
                    FlowResourceAdapter<Object> adapter = adapter(locator(row.responseResource()));
                    if (adapter != null && adapter.supportsAggregateCreate()) return true;
                }
            }
            return false;
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Inspect Pending Resource Mutations", exception);
        }
    }

    private ProtocolEnvelopeDispatchResult storedResponse(ProtocolEnvelope<Map<String, Object>> envelope,
                                                           ResourceOperationKind kind, MutationRow row) {
        if (row.status() == Status.REVISION_CONFLICT || row.status() == Status.CONFLICT || row.status() == Status.IDEMPOTENCY_CONFLICT) {
            return conflict(envelope, kind, locator(row.responseResource()), document(row));
        }
        if (row.status() == Status.NOT_FOUND) {
            return unavailable(ProtocolRejectionCode.RESOURCE_NOT_FOUND, "Resource was not found");
        }
        if (row.status() == Status.REJECTED) {
            return unavailable(ResourceAuthoringQuery.NO_ADMISSION.equals(row.errorCode())
                ? ProtocolRejectionCode.RESOURCE_REVISION_CONFLICT : ProtocolRejectionCode.fromResourceError(row.errorCode()), row.errorMessage());
        }
        if (row.status() == Status.PENDING) {
            return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                "Resource mutation is awaiting durable recovery");
        }
        ResourceDocument<Map<String, Object>> document = document(row);
        if (legacyInactive(envelope, document)) {
            return rejectInactiveLegacyResource();
        }
        AggregateReceipt aggregate = aggregateReceipt(row.mutationId());
        if (aggregate != null) {
            if (kind != ResourceOperationKind.CREATE && kind != ResourceOperationKind.DUPLICATE
                && kind != ResourceOperationKind.RENAME || aggregate.metadata() == null) {
                throw new IllegalStateException("Aggregate resource create receipt is incomplete");
            }
            if (!publishAggregateCommitted(row)) {
                return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                    "Resource mutation publication is awaiting retry");
            }
            if (kind == ResourceOperationKind.DUPLICATE || kind == ResourceOperationKind.RENAME) {
                return ProtocolEnvelopeDispatchResult.handled(response(envelope, kind, document, ProtocolEnvelope.Kind.ACK,
                    ProtocolEnvelope.Status.OK, new ProtocolBody.ResourceDocumentResponse(kind, document, bodyUnknown(envelope))));
            }
            ResourceCreateResult result = new ResourceCreateResult(document, document(aggregate.metadata()), aggregate.presentation());
            return ProtocolEnvelopeDispatchResult.handled(response(envelope, kind, document, ProtocolEnvelope.Kind.ACK,
                ProtocolEnvelope.Status.OK, new ProtocolBody.ResourceCreateResponse(result, bodyUnknown(envelope))));
        }
        if (isCoreResource(document.resource()) && row.sequence() > 0L && !publishedCoreReceipt(row)
            || !isCoreResource(document.resource()) && !publishGenericCommitted(row)) {
            return unavailable(ProtocolRejectionCode.RESOURCE_MUTATION_PENDING,
                "Resource mutation publication is awaiting retry");
        }
        return ProtocolEnvelopeDispatchResult.handled(response(envelope, kind, document, ProtocolEnvelope.Kind.ACK,
            ProtocolEnvelope.Status.OK, new ProtocolBody.ResourceDocumentResponse(kind, document, bodyUnknown(envelope))));
    }

    private boolean deliverAggregatePublications(ServerResourceLocator resource) throws StorageFailure {
        AuthorityState admitted = storage.read();
        List<MutationRow> pending = admitted.aggregateByResource.getOrDefault(resource, List.of());
        for (MutationRow row : pending) if (!publishAggregateCommitted(row)) return false;
        return true;
    }

    private boolean publishAggregateCommitted(MutationRow row) {
        long started = TemporaryLifecycleDiagnostics.start();
        try {
            if (aggregatePublished(row.mutationId())) {
                TemporaryLifecycleDiagnostics.event("aggregate_create_publication", started,
                    TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "already_published"));
                return true;
            }
            if (isCoreResource(locator(row.responseResource()))) {
                CoreTransitionProof proof = uncheckedCoreTransitionProof(row.mutationId());
                if (proof == null) {
                    throw new IllegalStateException("Aggregate Core publication receipt is missing");
                }
                if (proof.hash() == null) {
                    CoreState original = aggregateCoreState(row);
                    if (!validAggregateSource(original, row)) {
                        throw new IllegalStateException("Aggregate Core publication evidence is invalid");
                    }
                    CoreResourceMutationTransition transition = coreTransition(original, row.actorId());
                    writeCoreTransitionOutbox(row.mutationId(), transition);
                    retainCoreTransition(row, transition);
                    proof = uncheckedCoreTransitionProof(row.mutationId());
                }
                if (!proof.published()) {
                    CoreResourceMutationTransition transition = storedCoreTransition(new StoredCoreTransition(row,
                        proof.envelope(), new ContentHash(proof.hash())));
                    publishCoreTransition(row, transition, false);
                    if (!publishedCoreReceipt(row)) {
                        return false;
                    }
                }
            }
            if ("RENAME".equals(row.operation())) {
                registry.publishRenameCommitted(locator(row.responseResource()), row.mutationId(), row.actorId(), authorityEpoch.current());
                if (usageIndexCurrent() && !isCoreResource(locator(row.responseResource()))) {
                    usageIndex.admit(document(row));
                }
            } else {
                aggregateCreateStorage.publishCommitted(locator(row.responseResource()), row.mutationId());
            }
            markAggregatePublished(row.mutationId());
            TemporaryLifecycleDiagnostics.event("aggregate_create_publication", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "published"));
            return true;
        } catch (StorageFailure | RuntimeException exception) {
            TemporaryLifecycleDiagnostics.event("aggregate_create_publication", started,
                TemporaryLifecycleDiagnostics.with(diagnosticIdentity(row), "outcome", "deferred",
                    "failure", exception.getClass().getSimpleName()));
            return false;
        }
    }

    private CoreState aggregateCoreState(MutationRow row) {
        CoreState original = coreState(coreBoundary.decode(CanonicalJson.canonicalBytes(corePayload(row.resultPayload())),
            locator(row.responseResource())));
        if (!matchesCoreOutcome(original, row)) {
            throw new IllegalStateException("Aggregate Core envelope differs from its committed receipt");
        }
        return original;
    }

    private Set<ServerResourceLocator> recoverCommittedGenericMutations() throws StorageFailure {
        AuthorityState admitted = storage.read();
        List<MutationRow> pending = admitted.genericOutbox.tailMap(genericRecoveryCursor, false).values().stream().limit(32).toList();
        if (pending.isEmpty()) genericRecoveryCursor = 0L;
        Set<ServerResourceLocator> blocked = new LinkedHashSet<>();
        long started = System.nanoTime();
        for (MutationRow row : pending) {
            ServerResourceLocator resource = locator(row.responseResource());
            if (!blocked.contains(resource) && !publishGenericCommitted(row)) {
                blocked.add(resource);
            }
            genericRecoveryCursor = row.sequence();
            if (System.nanoTime() - started >= 5_000_000L) break;
        }
        return blocked;
    }

    private boolean deliverGenericPublications(ServerResourceLocator resource) throws StorageFailure {
        AuthorityState admitted = storage.read();
        List<MutationRow> pending = admitted.genericByResource.getOrDefault(resource, List.of()).stream().limit(33).toList();
        for (int index = 0; index < Math.min(32, pending.size()); index++) {
            if (!publishGenericCommitted(pending.get(index))) return false;
        }
        return pending.size() <= 32;
    }

    private boolean publishGenericCommitted(MutationRow row) {
        try {
            if (genericPublished(row.mutationId())) {
                return true;
            }
            ServerResourceLocator resource = locator(row.responseResource());
            if (row.status() != Status.APPLIED || row.sequence() < 1L || isCoreResource(resource)
                || !row.mutationId().toString().equals(row.resultMutationId())) {
                throw new IllegalStateException("Committed resource publication receipt is invalid");
            }
            State original = verifiedGenericReceipt(row);
            State current = state(resource);
            if (current != null && coordinatedWorldGen(resource)) {
                FlowResourceAdapter<Object> adapter = adapter(resource);
                FlowResourceMutationStamp stamp = readStamp(resource, adapter);
                if (stamp != null && stamp.revision() > current.revision()) {
                    State adopted = reconcileWorldGenHead(current, stamp, adapter);
                    if (adopted != null) return genericPublished(row.mutationId());
                }
            }
            if (!sameResourceState(current, original)) {
                MutationRow successor = current == null ? null : mutation(current.mutationId());
                if (current == null || current.revision() <= original.revision() || successor == null
                    || successor.status() != Status.APPLIED || successor.sequence() <= row.sequence()
                    || !row.responseResource().equals(successor.responseResource())
                    || !sameResourceState(current, verifiedGenericReceipt(successor))) {
                    throw new IllegalStateException("Committed resource publication has no authoritative successor receipt");
                }
            }
            long epoch = authorityEpoch.current();
            publishGenericState(current);
            if (!isProjectMetadata(resource) && adapter(projectMetadataResource()) != null) {
                State metadata = state(projectMetadataResource());
                if (metadata != null) {
                    publishGenericState(metadata);
                }
            }
            if (authorityEpoch.current() != epoch || !sameResourceState(current, state(resource))) {
                throw new IllegalStateException("Committed resource publication authority changed during admission");
            }
            FlowResourceAdapter<Object> adapter = adapter(resource);
            if (adapter == null) {
                throw new IllegalStateException("Committed resource publication adapter is unavailable");
            }
            verifyStamp(resource, readStamp(resource, adapter), current.revision(), current.mutationId(),
                new ContentHash(current.payloadHash()), current.deleted());
            storage.update(candidate -> {
                if (!candidate.genericPending.remove(row.mutationId())) {
                    throw new IllegalStateException("Committed resource publication marker was not advanced");
                }
            });
            genericReceipts.remove(row.mutationId());
            genericReceipts.remove(current.mutationId());
            return true;
        } catch (StorageFailure | RuntimeException failure) {
            Log.warn("Committed resource publication is awaiting retry: " + row.mutationId() + ": " + failure.getMessage());
            return false;
        }
    }

    private State verifiedGenericReceipt(MutationRow row) throws StorageFailure {
        ServerResourceLocator resource = locator(row.responseResource());
        if (row.status() != Status.APPLIED || row.sequence() < 1L || isCoreResource(resource) || !ownsType(resource.type())
            || !row.mutationId().toString().equals(row.resultMutationId())
            || (row.resultDeleted() ? row.resultPayload() != null || row.resultActivationState() != null
                || !"DELETE".equals(row.operation()) || !Objects.equals(row.preconditionHash(), row.resultHash())
                : row.resultActivationState() == null)) {
            throw new IllegalStateException("Committed resource receipt identity is invalid");
        }
        FlowResourceMutationStamp stamp = new FlowResourceMutationStamp(resource.resourceType().value(), resource.id(),
            row.resultRevision(), row.mutationId(), row.resultHash(), row.resultDeleted());
        long epoch = authorityEpoch.current();
        long version = dataVersion();
        GenericPublication cached = genericReceipts.get(row.mutationId());
        if (cached == null) {
            cached = genericPublications.get(resource);
        }
        if (cached == null || cached.epoch() != epoch || cached.version() != version || !cached.stamp().equals(stamp)
            || cached.activationState() != row.resultActivationState()) {
            if (!row.resultDeleted()) {
                CanonicalPayload<Map<String, Object>> canonical = canonical(row.resultPayload());
                if (!canonical.checksum().canonicalText().equals(row.resultHash())
                    || !canonicalInput(canonical).equals(row.resultPayload())
                    || activationState(canonical.value(), row.resultActivationState()) != row.resultActivationState()) {
                    throw new IllegalStateException("Committed resource receipt payload is not canonical");
                }
            }
            cached = new GenericPublication(epoch, version, stamp, row.resultActivationState(), row.resultPayload());
            genericReceipts.put(row.mutationId(), cached);
        }
        return new State(resource, stamp.revision(), stamp.mutationId(), stamp.payloadHash(), stamp.deleted(),
            cached.payload(), cached.activationState());
    }

    private void publishGenericState(State state) throws StorageFailure {
        FlowResourceAdapter<Object> adapter = adapter(state.resource());
        if (adapter == null) {
            throw new IllegalStateException("Committed resource publication adapter is unavailable");
        }
        FlowResourceMutationStamp stamp = readStamp(state.resource(), adapter);
        verifyStamp(state.resource(), stamp, state.revision(), state.mutationId(), new ContentHash(state.payloadHash()),
            state.deleted());
        long epoch = authorityEpoch.current();
        long version = dataVersion();
        GenericPublication cached = genericPublications.get(state.resource());
        if (cached == null || cached.epoch() != epoch || cached.version() != version || !cached.stamp().equals(stamp)
            || cached.activationState() != state.activationState()) {
            if (coordinatedWorldGen(state.resource())) {
                if (!state.deleted()) statePayload(state);
            } else if (state.deleted()) {
                Object value = adapter.get(state.resource().id());
                if (value != null) {
                    throw new IllegalStateException("Committed resource tombstone has a live publication payload");
                }
            } else {
                Object value = adapter.get(state.resource().id());
                if (value == null) {
                    throw new IllegalStateException("Committed resource publication payload is unavailable");
                }
                CanonicalPayload<Map<String, Object>> canonical = canonical(adapter.serialize(value));
                if (!canonical.checksum().canonicalText().equals(stamp.payloadHash())
                    || !canonicalInput(canonical).equals(state.payload())
                    || activationState(canonical.value(), state.activationState()) != state.activationState()) {
                    throw new IllegalStateException("Committed resource publication payload is not canonical");
                }
            }
            cached = new GenericPublication(epoch, version, stamp, state.activationState(), state.payload());
        }
        genericPublications.put(state.resource(), cached);
        if (usageIndexCurrent()) usageIndex.admit(document(state));
        registry.publishCommittedMutation(state.resource(), epoch, cached.stamp(), cached.payload());
    }

    private boolean usageIndexCurrent() {
        return usageIndex != null && usageStorage == storage && usageEpoch == authorityEpoch.current() && usageGeneration == networkGeneration;
    }

    private ResourceUsageIndex resourceUsages() {
        requireReadable();
        requireCoreReadable();
        if (usageIndexCurrent()) return usageIndex;
        ResourceUsageIndex index = new ResourceUsageIndex();
        for (String type : registry.typeIds()) {
            if (PROJECT_METADATA_TYPE.equals(type)) continue;
            ContractRef<ResourceTypeId> identity = ContractRef.of(PROTOCOL_OWNER, ResourceTypeId.of(type));
            for (ResourceDocument<Map<String, Object>> document : list(serverId, identity, "")) index.admit(document);
        }
        usageStorage = storage;
        usageEpoch = authorityEpoch.current();
        usageGeneration = networkGeneration;
        usageIndex = index;
        return index;
    }

    private void retainGenericPublication(State state) throws StorageFailure {
        FlowResourceMutationStamp stamp = new FlowResourceMutationStamp(state.resource().resourceType().value(),
            state.resource().id(), state.revision(), state.mutationId(), state.payloadHash(), state.deleted());
        genericPublications.put(state.resource(), new GenericPublication(authorityEpoch.current(), dataVersion(),
            stamp, state.activationState(), state.payload()));
        if (usageIndexCurrent()) usageIndex.admit(document(state));
    }

    private boolean genericPublished(UUID mutationId) {
        try {
            AuthorityState admitted = storage.read();
            if (!admitted.mutations.containsKey(mutationId)) {
                throw new IllegalStateException("Committed resource publication receipt is missing");
            }
            return admitted.settledStartup.contains(mutationId) || !admitted.genericPending.contains(mutationId);
        } catch (StorageFailure failure) {
            throw new IllegalStateException("Failed To Read Committed Resource Publication State", failure);
        }
    }

    private boolean aggregatePublished(UUID mutationId) {
        try {
            AuthorityState admitted = storage.read();
            if (!admitted.aggregates.containsKey(mutationId)) {
                throw new IllegalStateException("Aggregate resource create receipt is missing");
            }
            return admitted.settledStartup.contains(mutationId) || admitted.aggregatePublished.contains(mutationId);
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Read Aggregate Resource Publication State", exception);
        }
    }

    private void markAggregatePublished(UUID mutationId) {
        try {
            storage.update(candidate -> {
                if (!candidate.aggregates.containsKey(mutationId) || !candidate.aggregatePublished.add(mutationId)) {
                    throw new IllegalStateException("Aggregate resource publication state was not advanced");
                }
            });
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Persist Aggregate Resource Publication State", exception);
        }
    }

    private ProtocolEnvelopeDispatchResult conflict(ProtocolEnvelope<Map<String, Object>> envelope, ResourceOperationKind kind,
                                                     ServerResourceLocator resource, ResourceDocument<Map<String, Object>> current) {
        if (legacyInactive(envelope, current)) {
            return rejectInactiveLegacyResource();
        }
        return ProtocolEnvelopeDispatchResult.handled(response(envelope, kind, resource,
            current == null ? 0 : current.revision(), current == null ? null : current.mutationId(), current == null ? null : current.payloadHash(),
            current != null && current.deleted(), ProtocolEnvelope.Kind.CONFLICT, ProtocolEnvelope.Status.CONFLICT,
            new ProtocolBody.ConflictResponse(resource, current, bodyUnknown(envelope))));
    }

    private boolean legacyInactive(ProtocolEnvelope<Map<String, Object>> envelope, ResourceDocument<?> document) {
        return !supportsResourceActivation(envelope) && isInactive(document);
    }

    private boolean legacyInactive(ProtocolEnvelope<Map<String, Object>> envelope, ResourceActivationState activationState,
                                   boolean deleted) {
        return !deleted && !supportsResourceActivation(envelope) && activationState == ResourceActivationState.INACTIVE;
    }

    private boolean supportsResourceActivation(ProtocolEnvelope<?> envelope) {
        return envelope != null && ProtocolEnvelope.supportsResourceActivation(envelope.contractVersion(), envelope.capabilities());
    }

    private boolean isInactive(ResourceDocument<?> document) {
        return document != null && !document.deleted() && document.activationState() == ResourceActivationState.INACTIVE;
    }

    private ProtocolEnvelopeDispatchResult rejectInactiveLegacyResource() {
        return unavailable(ProtocolRejectionCode.RESOURCE_OPERATION_UNSUPPORTED,
            "Inactive resources require generic resource contract 1.1 and resource_activation capability");
    }

    private ProtocolEnvelopeDispatchResult unavailable(ProtocolRejectionCode code, String message) {
        ProtocolRejectionCode rejection = Objects.requireNonNull(code, "Rejection code is required");
        return ProtocolEnvelopeDispatchResult.rejected(rejection,
            message == null || message.isBlank() ? rejection.legacyValue() : message);
    }

    private ProtocolEnvelopeDispatchResult actorConflict() {
        return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_MUTATION_ACTOR_CONFLICT,
            "Mutation ID is already owned by another actor");
    }

    private ProtocolEnvelope<Map<String, Object>> response(ProtocolEnvelope<Map<String, Object>> request, ResourceOperationKind kind,
                                                            ServerResourceLocator resource, long revision, UUID mutationId, ContentHash hash,
                                                            boolean deleted, ProtocolEnvelope.Kind envelopeKind, ProtocolEnvelope.Status status,
                                                            ProtocolBody body) {
        Set<ContractRef<CapabilityId>> capabilities = new LinkedHashSet<>(request.capabilities());
        capabilities.add(ContractRef.of(PROTOCOL_OWNER, new CapabilityId("resources")));
        return new ProtocolEnvelope<>(envelopeKind, request.contractVersion(), UUID.randomUUID(), request.requestId(), request.correlationId(), request.traceId(),
            serverId, resource, revision, authorityEpoch.current(), mutationId, ContractRef.of(PROTOCOL_OWNER, new OperationId("resource." + kind.name().toLowerCase(Locale.ROOT))),
            capabilities, request.payloadType(), null, hash, deleted, null, null, null, null, null, request.sequence(), status, List.of(), request.unknown(), body);
    }

    private boolean requiresMutationEpoch(ResourceOperation operation) {
        return switch (operation.kind()) {
            case CREATE, SAVE, DELETE, DUPLICATE, RENAME, MOVE, ACTIVATE -> true;
            default -> false;
        };
    }

    private ProtocolEnvelope<Map<String, Object>> response(ProtocolEnvelope<Map<String, Object>> request, ResourceOperationKind kind,
                                                            ResourceDocument<Map<String, Object>> document, ProtocolEnvelope.Kind envelopeKind,
                                                            ProtocolEnvelope.Status status, ProtocolBody body) {
        return response(request, kind, document == null ? null : document.resource(), document == null ? 0 : document.revision(),
            document == null ? null : document.mutationId(), document == null ? null : document.payloadHash(), document != null && document.deleted(),
            envelopeKind, status, body);
    }

    private ResourceDocument<Map<String, Object>> document(MutationRow row) {
        ServerResourceLocator resource = locator(row.responseResource());
        if (isCoreResource(resource)) {
            if (row.resultDeleted()) {
                return ResourceDocument.tombstone(resource, row.resultRevision(), UUID.fromString(row.resultMutationId()),
                    new ContentHash(row.resultCorePayloadHash()), "server");
            }
            if (row.resultPayload() != null) {
                return ResourceDocument.live(resource, row.resultRevision(), UUID.fromString(row.resultMutationId()),
                    receiptPayload(row), row.resultActivationState(), "server");
            }
            return document(synchronizeCore(resource));
        }
        ContentHash hash = new ContentHash(row.resultHash());
        if (row.resultDeleted()) {
            return ResourceDocument.tombstone(resource, row.resultRevision(), UUID.fromString(row.resultMutationId()), hash, "server");
        }
        CanonicalPayload<Map<String, Object>> payload = receiptPayload(row);
        return ResourceDocument.live(resource, row.resultRevision(), UUID.fromString(row.resultMutationId()), payload,
            row.resultActivationState() == null ? activationState(payload.value(), ResourceActivationState.ACTIVE) : row.resultActivationState(), "server");
    }

    private ResourceDocument<Map<String, Object>> document(State state) {
        if (state == null) {
            return null;
        }
        if (isCoreResource(state.resource())) {
            if (state.deleted()) {
                return ResourceDocument.tombstone(state.resource(), state.revision(), state.mutationId(),
                    new ContentHash(state.corePayloadHash()), "server");
            }
            CoreState current = synchronizeCore(state.resource());
            return document(current);
        }
        if (state.deleted()) {
            return ResourceDocument.tombstone(state.resource(), state.revision(), state.mutationId(), new ContentHash(state.payloadHash()), "server");
        }
        return ResourceDocument.live(state.resource(), state.revision(), state.mutationId(), statePayload(state), state.activationState(), "server");
    }

    private FlowResourceAdapter<Object> adapter(ServerResourceLocator resource) {
        if (resource == null || !serverId.equals(resource.serverId()) || isCoreResource(resource)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        FlowResourceAdapter<Object> adapter = (FlowResourceAdapter<Object>) registry.get(resource.resourceType().value());
        return adapter;
    }

    private FlowResourceMutationStamp readStamp(ServerResourceLocator resource, FlowResourceAdapter<Object> adapter) {
        if (!adapter.supportsAuthoritativeMutationIdentity()) {
            throw new IllegalStateException(FlowResourceAdapter.AUTHORITATIVE_MUTATION_IDENTITY_UNAVAILABLE);
        }
        FlowResourceMutationStamp stamp = adapter.readMutationStamp(resource.id());
        if (stamp != null && (!resource.resourceType().value().equals(stamp.type()) || !resource.id().equals(stamp.id()))) {
            throw new IllegalStateException("The authoritative mutation stamp does not match the typed resource locator");
        }
        return stamp;
    }

    private void verifyStamp(ServerResourceLocator resource, FlowResourceMutationStamp stamp, long expectedRevision,
                              UUID expectedMutationId, ContentHash expectedHash, boolean expectedDeleted) {
        if (stamp == null) {
            throw new IllegalStateException("The authoritative adapter did not publish a mutation stamp");
        }
        if (!resource.resourceType().value().equals(stamp.type()) || !resource.id().equals(stamp.id())
            || stamp.revision() != expectedRevision || !expectedMutationId.equals(stamp.mutationId())
            || expectedHash == null || !expectedHash.canonicalText().equals(stamp.payloadHash())
            || stamp.deleted() != expectedDeleted) {
            throw new IllegalStateException("The authoritative mutation stamp does not match the durable mutation outcome");
        }
    }

    private boolean ownsType(ContractRef<ResourceTypeId> type) {
        if (type == null || type.id() == null || type.owner() == null) {
            return false;
        }
        if (CORE_RESOURCE_TYPES.contains(type.id().value())) {
            return PROTOCOL_OWNER.equals(type.owner());
        }
        String registeredOwner = registry.owner(type.id().value());
        if (registeredOwner == null || registeredOwner.isBlank()) {
            return false;
        }
        String requestedOwner = type.owner().canonicalText();
        return requestedOwner.equals(registeredOwner)
            || "builtin".equals(registeredOwner) && PROTOCOL_OWNER.canonicalText().equals(requestedOwner);
    }

    private boolean validResourceEnvelope(ProtocolEnvelope<Map<String, Object>> envelope, ResourceOperation operation) {
        if (operation == null || envelope == null || envelope.kind() != ProtocolEnvelope.Kind.REQUEST
            || (operation instanceof ResourceActivateRequest
                ? !ProtocolEnvelope.supportsResourceActivation(envelope.contractVersion(), envelope.capabilities())
                : !ReSyncProtocolContract.supportsGenericResourceContract(envelope.contractVersion()))
            || !DOCUMENT_TYPE.equals(envelope.payloadType())
            || envelope.operation() == null || !PROTOCOL_OWNER.equals(envelope.operation().owner())
            || !(envelope.body() instanceof ProtocolBody.ResourceRequest request)
            || !Objects.equals(request.operation(), operation)
            || !capabilitiesSupported(envelope.capabilities())) {
            return false;
        }
        if (operation instanceof ResourceRenameRequest && !envelope.capabilities().contains(ResourceRenameRequest.CAPABILITY)) {
            return false;
        }
        if (operation instanceof ResourceDuplicateRequest duplicate
            && (duplicate.presentation() != null || !duplicate.copies().isEmpty())
            && !envelope.capabilities().contains(ResourceDuplicateRequest.COPY_CAPABILITY)) return false;
        return ("resource." + operation.kind().name().toLowerCase(Locale.ROOT))
            .equals(envelope.operation().id().value());
    }

    private boolean capabilitiesSupported(Set<ContractRef<CapabilityId>> capabilities) {
        return capabilities != null && capabilities.stream().allMatch(capability -> capability != null
            && PROTOCOL_OWNER.equals(capability.owner()) && SUPPORTED_CAPABILITIES.contains(capability.id().value()));
    }

    private ServerResourceLocator operationResource(ResourceOperation operation) {
        if (operation == null) {
            return null;
        }
        return switch (operation) {
            case ResourceCreateRequest<?> create -> create.resource();
            case ResourceSaveRequest<?> save -> save.resource();
            case ResourceDeleteRequest delete -> delete.resource();
            case ResourceRenameRequest rename -> rename.resource();
            case ResourceDuplicateRequest duplicate -> duplicate.target();
            case ResourceActivateRequest activate -> activate.resource();
            default -> null;
        };
    }

    private boolean validMutationLocator(ResourceOperation operation) {
        if (!validProjectMetadataLocator(operationResource(operation))) {
            return false;
        }
        return !(operation instanceof ResourceDuplicateRequest duplicate)
            || validProjectMetadataLocator(duplicate.source());
    }

    private boolean validProjectMetadataLocator(ServerResourceLocator resource) {
        if (resource == null || !PROJECT_METADATA_TYPE.equals(resource.resourceType().value())) {
            return true;
        }
        return "project".equals(resource.id()) || serverId.canonicalText().equals(resource.id());
    }

    private boolean isCoreResource(ServerResourceLocator resource) {
        return isCoreResource(serverId, resource);
    }

    private static boolean isCoreResource(ServerId serverId, ServerResourceLocator resource) {
        return resource != null && serverId.equals(resource.serverId()) && PROTOCOL_OWNER.equals(resource.owner())
            && CORE_RESOURCE_TYPES.contains(resource.resourceType().value());
    }

    private ProtocolEnvelopeDispatchResult rejectUnsupported(ResourceOperationKind kind) {
        return ProtocolEnvelopeDispatchResult.rejected(ProtocolRejectionCode.RESOURCE_OPERATION_UNSUPPORTED,
            "The Core graph authority does not expose a " + kind.name().toLowerCase(Locale.ROOT) + " boundary");
    }

    private CanonicalPayload<Map<String, Object>> canonical(String serialized) {
        return canonical(gson, payloadCodec, serialized);
    }

    private static CanonicalPayload<Map<String, Object>> canonical(Gson gson, ResourcePayloadCodec<Map<String, Object>> payloadCodec, String serialized) {
        JsonObjectLike parsed = JsonObjectLike.parse(gson, serialized);
        return payloadCodec.canonicalize(parsed.value());
    }

    private String canonicalInput(CanonicalPayload<Map<String, Object>> canonical) {
        return payloadCodec.canonicalInput(canonical.value());
    }

    private ServerResourceLocator locator(String canonical) {
        return locator(serverId, canonical);
    }

    private static ServerResourceLocator locator(ServerId serverId, String canonical) {
        ServerResourceLocator resource = ServerResourceLocator.parseCanonicalText(canonical);
        if (!serverId.equals(resource.serverId())) {
            throw new IllegalArgumentException("Resource locator belongs to a different server");
        }
        return resource;
    }

    private String currentHash(State state) {
        return state == null ? "" : state.payloadHash();
    }

    private ContentHash hash(State state) {
        return state == null || state.payloadHash() == null || state.payloadHash().isBlank() ? null : new ContentHash(state.payloadHash());
    }

    private boolean matchesOutcome(State state, MutationRow row) {
        if (state == null || state.revision() != row.resultRevision()
            || !Objects.equals(state.mutationId().toString(), row.resultMutationId())
            || !Objects.equals(state.payloadHash(), row.resultHash())
            || state.deleted() != row.resultDeleted()) {
            return false;
        }
        ResourceActivationState expected = row.resultActivationState();
        return expected == null ? state.activationState() == null : expected == state.activationState();
    }

    private String errorCode(Status status) {
        return switch (status) {
            case CONFLICT -> "RESOURCE_ALREADY_EXISTS";
            case REVISION_CONFLICT -> "RESOURCE_REVISION_CONFLICT";
            case NOT_FOUND -> "RESOURCE_NOT_FOUND";
            case IDEMPOTENCY_CONFLICT -> "RESOURCE_IDEMPOTENCY_CONFLICT";
            default -> "";
        };
    }

    private String errorMessage(Status status) {
        return switch (status) {
            case CONFLICT -> "Resource already exists";
            case REVISION_CONFLICT -> "Resource revision does not match";
            case NOT_FOUND -> "Resource was not found";
            case IDEMPOTENCY_CONFLICT -> "Mutation ID was reused with different input";
            default -> "";
        };
    }

    private Map<String, Object> bodyUnknown(ProtocolEnvelope<Map<String, Object>> envelope) {
        return envelope.body() instanceof ProtocolBody.ResourceRequest request ? request.unknown() : Map.of();
    }

    private boolean sameReplayActor(String storedActor, String currentActor) {
        String normalized = normalizeActor(storedActor);
        return !LEGACY_ACTOR.equals(normalized) && normalized.equals(currentActor);
    }

    private static String normalizeActor(String actor) {
        return actor == null || actor.isBlank() ? LEGACY_ACTOR : actor;
    }

    private Map<String, Object> diagnosticIdentity(Command command, ProtocolEnvelope<Map<String, Object>> envelope,
                                                   Integer generation) {
        return TemporaryLifecycleDiagnostics.identity(serverId,
            command == null || command.responseResource() == null ? null : command.responseResource().canonicalText(),
            command == null ? null : command.mutationId(), envelope == null ? null : envelope.requestId(),
            envelope == null ? null : envelope.correlationId(), command == null ? null : command.expectedRevision(),
            envelope == null ? authorityEpoch.current() : envelope.authorityEpoch(), generation);
    }

    private Map<String, Object> diagnosticIdentity(MutationRow row) {
        return TemporaryLifecycleDiagnostics.identity(serverId, row == null ? null : row.responseResource(),
            row == null ? null : row.mutationId(), null, null, row == null ? null : row.resultRevision(),
            authorityEpoch.current(), null);
    }

    private String safeMessage(RuntimeException exception) {
        return exception.getMessage() == null || exception.getMessage().isBlank() ? exception.getClass().getSimpleName() : exception.getMessage();
    }

    private static AuthorityEpoch requireExplicitAuthorityEpoch() {
        throw new IllegalStateException("Authority epoch is required; use the bound-epoch constructor");
    }

    private boolean mayHaveAppliedExternally(FlowOperationResult<?> result) {
        return result == null || result.effect() == FlowOperationResult.Effect.POSSIBLE;
    }

    private void blockResourceRecovery(MutationRow row, String reason) {
        if (CoreCatalogEvolution.isActor(row.actorId()) || compatibleCatalogActor(row)) blockRecovery(reason);
        else Log.error(reason);
    }

    private void blockRecovery(String reason) {
        recoveryBlocked = true;
        publishDurability();
        recoveryReason = reason == null || reason.isBlank() ? "Resource mutation recovery is blocked" : reason;
    }

    private void rollback() {

        try {
            storage.rollback();
        } catch (StorageFailure ignored) {
        }
    }

    private void endTransaction() {
        try {
            storage.end();
        } catch (StorageFailure exception) {
            throw new IllegalStateException("Failed To Reset Resource Mutation Transaction", exception);
        }
    }

    private List<MutationRow> orderedMutations(AuthorityState state) {
        return state.mutations.values().stream().sorted(Comparator.comparingLong(MutationRow::sequence)
            .thenComparingLong(MutationRow::createdAt).thenComparing(row -> row.mutationId().toString())).toList();
    }

    private CanonicalPayload<Map<String, Object>> statePayload(State state) {
        StatePayload cached = statePayloads.get(state.resource());
        if (cached != null && cached.state().equals(state)) return cached.payload();
        CanonicalPayload<Map<String, Object>> payload = canonical(state.payload());
        if (!state.payloadHash().equals(payload.checksum().canonicalText())) {
            throw new IllegalStateException("Stored resource state payload does not match its authoritative hash");
        }
        statePayloads.put(state.resource(), new StatePayload(state, payload));
        return payload;
    }

    private CanonicalPayload<Map<String, Object>> receiptPayload(MutationRow row) {
        ReceiptPayload cached = receiptPayloads.get(row.mutationId());
        if (cached != null && cached.row().equals(row)) return cached.payload();
        CanonicalPayload<Map<String, Object>> payload = row.resultPayload() == null
            ? payloadCodec.canonicalize(Map.of()) : canonical(row.resultPayload());
        receiptPayloads.put(row.mutationId(), new ReceiptPayload(row, payload));
        return payload;
    }

    private void invalidateCommittedState(AuthorityState before, AuthorityState after) {
        for (Map.Entry<ServerResourceLocator, State> entry : after.states.entrySet()) {
            if (!entry.getValue().equals(before.states.get(entry.getKey()))) {
                corePublications.remove(entry.getKey());
                genericPublications.remove(entry.getKey());
                statePayloads.remove(entry.getKey());
                if (isProjectMetadata(entry.getKey())) projectMetadataCache = null;
            }
        }
        for (Map.Entry<UUID, MutationRow> entry : after.mutations.entrySet()) {
            if (!entry.getValue().equals(before.mutations.get(entry.getKey()))) receiptPayloads.remove(entry.getKey());
        }
    }

    private record StatePayload(State state, CanonicalPayload<Map<String, Object>> payload) {
    }

    private record ReceiptPayload(MutationRow row, CanonicalPayload<Map<String, Object>> payload) {
    }

    static final class JournalLoad implements AutoCloseable {
        private final Path path;
        private final AuthorityCodec codec;
        private Future<JournalSnapshot> task;

        JournalLoad(Path path, ServerId serverId, ExecutorService executor) {
            this.path = path;
            codec = new AuthorityCodec(serverId);
            task = executor.submit(() -> {
                MigrationPaths.requireNoSymlinkTraversal(path.getParent().getParent(), path);
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
                byte[] bytes = codec.readBytes(path);
                Map<ServerResourceLocator, StatePayload> payloads = new LinkedHashMap<>();
                AuthorityState state = codec.read(bytes, payloads);
                return new JournalSnapshot(bytes, state, payloads);
            });
        }

        private JournalSnapshot take() throws IOException {
            try {
                return task.get();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Resource Mutation Journal Load Interrupted", failure);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof Error error) throw error;
                return null;
            } finally {
                close();
            }
        }

        @Override
        public void close() {
            if (task != null) {
                task.cancel(true);
                task = null;
            }
        }
    }

    private record JournalSnapshot(byte[] bytes, AuthorityState state, Map<ServerResourceLocator, StatePayload> payloads) {
        private boolean matches(Path path) throws IOException {
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[Math.min(65536, bytes.length)];
                for (int offset = 0; offset < bytes.length;) {
                    int count = input.readNBytes(buffer, 0, Math.min(buffer.length, bytes.length - offset));
                    if (count == 0 || !Arrays.equals(bytes, offset, offset + count, buffer, 0, count)) return false;
                    offset += count;
                }
                return input.read() == -1;
            }
        }
    }

    private final class AuthorityFile {
        private final Path path;
        private final AuthorityCodec codec;
        private AuthorityState committed;
        private AuthorityState candidate;
        private boolean closed;
        private boolean failed;
        private FileChannel leaseChannel;
        private FileLock lease;

        private AuthorityFile(Path path, JournalLoad journal) throws IOException {
            this.path = path;
            if (journal != null && (!path.equals(journal.path) || !serverId.equals(journal.codec.serverId))) {
                throw new IOException("Resource Mutation Journal Identity Changed During Startup");
            }
            this.codec = journal == null ? new AuthorityCodec(serverId) : journal.codec;
            JournalSnapshot snapshot = journal == null ? null : journal.take();
            requireSafePath();
            rejectLegacyFile();
            acquireLease();
            try {
                load(snapshot);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    releaseLease();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private void acquireLease() throws IOException {
            Path lock = path.resolveSibling(path.getFileName() + ".lock");
            MigrationPaths.requireNoSymlinkTraversal(path.getParent().getParent(), lock);
            leaseChannel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                lease = leaseChannel.tryLock();
                if (lease == null) {
                    throw new IOException("Resource Mutation Authority Is Already Open: " + path);
                }
            } catch (IOException | OverlappingFileLockException failure) {
                leaseChannel.close();
                throw new IOException("Resource Mutation Authority Is Already Open: " + path, failure);
            }
        }

        private void releaseLease() throws IOException {
            try {
                if (lease != null) {
                    lease.release();
                }
            } finally {
                if (leaseChannel != null) {
                    leaseChannel.close();
                }
            }
        }

        private void load(JournalSnapshot snapshot) throws IOException {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (snapshot != null && snapshot.matches(path)) {
                    committed = snapshot.state();
                    statePayloads.putAll(snapshot.payloads());
                } else {
                    committed = codec.read(codec.readBytes(path), statePayloads);
                }
            } else {
                committed = new AuthorityState();
                try {
                    begin();
                    commit();
                    end();
                } catch (StorageFailure exception) {
                    throw new IOException("Failed To Create Resource Mutation Authority", exception);
                }
            }
        }

        private void requireSafePath() throws IOException {
            Path parent = path.getParent();
            if (parent == null || parent.getParent() == null) throw new IOException("Resource mutation authority has no scope");
            MigrationPaths.requireNoSymlinkTraversal(parent.getParent(), path);
            MigrationPaths.requireDirectory(parent, "resource mutation authority root");
            requireRegularFile(path);
        }

        private void rejectLegacyFile() throws IOException {
            String name = path.getFileName().toString();
            Path legacy = path.resolveSibling(name.substring(0, name.length() - 5) + ".db");
            for (Path old : List.of(legacy, legacy.resolveSibling(legacy.getFileName() + "-wal"),
                legacy.resolveSibling(legacy.getFileName() + "-shm"))) {
                if (Files.exists(old, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Legacy resource mutation database requires explicit offline recovery before file authority admission. "
                        + "Pending mutations and undelivered publications must be recovered. Existing files were preserved: " + old);
                }
            }
        }

        private AuthorityState read() throws StorageFailure {
            requireAvailable();
            AuthorityState state = candidate == null ? committed : candidate;
            state.index();
            return state;
        }

        private boolean idle() throws StorageFailure {
            requireAvailable();
            return candidate == null;
        }

        private boolean isClosed() throws StorageFailure {
            return closed;
        }

        private boolean available() throws StorageFailure {
            return !closed && !failed;
        }

        private void requireAvailable() throws StorageFailure {
            if (closed || failed || lease == null || !lease.isValid()) throw new StorageFailure("Resource mutation authority requires reopening");
        }

        private void begin() throws StorageFailure {
            requireAvailable();
            if (candidate != null) throw new StorageFailure("Resource mutation transaction is already active");
            candidate = new AuthorityState(committed);
        }

        private void update(Consumer<AuthorityState> operation) throws StorageFailure {
            boolean own = idle();
            if (own) begin();
            try {
                operation.accept(candidate);
                candidate.indexed = false;
                if (own) commit();
            } finally {
                if (own) end();
            }
        }

        private void commit() throws StorageFailure {
            requireAvailable();
            if (candidate == null) throw new StorageFailure("Resource mutation transaction is not active");
            candidate.sequence = Math.addExact(committed.sequence, 1L);
            candidate.index();
            try {
                requireSafePath();
                AtomicFiles.write(path, codec.write(candidate));
            } catch (IOException | RuntimeException exception) {
                failed = true;
                discard();
                if (storage == this) blockRecovery("Resource mutation authority write failed. Reopen to recover durable pending work");
                throw new StorageFailure("Failed To Commit Resource Mutation Authority", exception);
            }
            AuthorityState before = committed;
            committed = candidate;
            candidate = null;
            invalidateCommittedState(before, committed);
        }

        private void rollback() throws StorageFailure {
            discard();
        }

        private void end() throws StorageFailure {
            discard();
        }

        private void discard() {
            if (candidate != null) {
                for (Map.Entry<ServerResourceLocator, State> entry : candidate.states.entrySet()) {
                    if (!entry.getValue().equals(committed.states.get(entry.getKey()))) statePayloads.remove(entry.getKey());
                }
                for (Map.Entry<UUID, MutationRow> entry : candidate.mutations.entrySet()) {
                    if (!entry.getValue().equals(committed.mutations.get(entry.getKey()))) receiptPayloads.remove(entry.getKey());
                }
            }
            candidate = null;
        }

        private void close() throws StorageFailure {
            if (closed) return;
            discard();
            closed = true;
            try {
                releaseLease();
            } catch (IOException failure) {
                throw new StorageFailure("Failed To Close Resource Mutation Authority", failure);
            }
        }

    }

    private static final class AuthorityCodec {
        private static final int FORMAT_VERSION = 2;
        private static final int MAX_BYTES = 128 * 1024 * 1024;
        private static final int MAX_ENTRIES = 100_000;
        private static final int MAX_DEPTH = 128;
        private final ServerId serverId;
        private final ResourcePayloadCodec<Map<String, Object>> payloadCodec = ResourcePayloadCodecs.json();
        private final Gson codec;
        private Map<Record, byte[]> encodedRows = Map.of();

        private AuthorityCodec(ServerId serverId) {
            this.serverId = serverId;
            this.codec = new GsonBuilder().registerTypeAdapter(ServerResourceLocator.class, new TypeAdapter<ServerResourceLocator>() {
                @Override
                public void write(JsonWriter writer, ServerResourceLocator value) throws IOException {
                    if (value == null) writer.nullValue();
                    else writer.value(value.canonicalText());
                }

                @Override
                public ServerResourceLocator read(JsonReader reader) throws IOException {
                    if (reader.peek() != JsonToken.STRING) throw new IOException("Resource locator must be canonical text");
                    return locator(serverId, reader.nextString());
                }
            }).create();
        }

        private byte[] readBytes(Path path) throws IOException {
            long size = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size();
            if (size > MAX_BYTES) throw new IOException("Resource mutation authority exceeds the size limit");
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = new byte[(int) size];
                for (int offset = 0; offset < bytes.length;) {
                    int count = input.read(bytes, offset, Math.min(65536, bytes.length - offset));
                    if (count < 0) throw new IOException("Resource mutation authority was truncated while reading");
                    offset += count;
                }
                if (input.read() != -1) throw new IOException("Resource mutation authority grew while reading");
                return bytes;
            }
        }

        private AuthorityState read(byte[] bytes, Map<ServerResourceLocator, StatePayload> payloads) throws IOException {
            if (new String(bytes, 0, Math.min(bytes.length, 15), StandardCharsets.US_ASCII).equals("SQLite format 3")) {
                throw new IOException("Legacy resource mutation database is stored at the JSON authority path");
            }
            try {
                var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
                try (JsonReader reader = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes), decoder))) {
                    reader.setLenient(false);
                    JsonElement value = readJson(reader, 0, new int[1]);
                    if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Resource mutation authority has trailing content");
                    requireDocument(value);
                    return admit(codec.fromJson(value, AuthorityDocument.class), payloads);
                }
            } catch (RuntimeException exception) {
                throw new IOException("Resource mutation authority schema is invalid", exception);
            }
        }

        private byte[] write(AuthorityState state) throws IOException {
            if (state.states.size() > MAX_ENTRIES || state.mutations.size() > MAX_ENTRIES) {
                throw new IOException("Resource mutation authority exceeds the entry limit");
            }
            DocumentWriter writer = new DocumentWriter();
            writer.field("schema", SCHEMA);
            writer.field("version", FORMAT_VERSION);
            writer.field("serverId", serverId.canonicalText());
            writer.field("sequence", state.sequence);
            writer.field("mutationSequence", state.mutationSequence);
            writer.rows("states", state.states.values());
            writer.rows("mutations", state.mutations.values());
            writer.rows("aggregates", state.aggregates.values());
            writer.field("transitions", state.transitions);
            writer.field("genericPending", state.genericPending);
            writer.field("aggregatePublished", state.aggregatePublished);
            writer.evolutions(state.evolutions);
            writer.field("proofs", state.proofs);
            writer.rows("startup", state.startup.values());
            writer.field("copies", state.copies);
            byte[] bytes = writer.finish();
            encodedRows = writer.current;
            return bytes;
        }

        private final class DocumentWriter {
            private static final byte[] COMMA = {','};
            private final List<byte[]> parts = new ArrayList<>();
            private final Map<Record, byte[]> current = new HashMap<>();
            private int size;

            private void add(byte[] bytes) throws IOException {
                if (bytes.length > MAX_BYTES - size) throw new IOException("Resource mutation authority exceeds the size limit");
                parts.add(bytes);
                size += bytes.length;
            }

            private void field(String name, Object value) throws IOException {
                add(((parts.isEmpty() ? "{" : ",") + "\"" + name + "\":").getBytes(StandardCharsets.US_ASCII));
                add(codec.toJson(value).getBytes(StandardCharsets.UTF_8));
            }

            private void row(Record value) throws IOException {
                byte[] bytes = encodedRows.get(value);
                if (bytes == null) bytes = codec.toJson(value).getBytes(StandardCharsets.UTF_8);
                add(bytes);
                current.put(value, bytes);
            }

            private void rows(String name, Iterable<? extends Record> values) throws IOException {
                add((",\"" + name + "\":[").getBytes(StandardCharsets.US_ASCII));
                boolean first = true;
                for (Record value : values) {
                    if (!first) add(COMMA);
                    row(value);
                    first = false;
                }
                add(new byte[]{']'});
            }

            private void evolutions(Map<UUID, EvolutionReceipt> values) throws IOException {
                add(",\"evolutions\":{".getBytes(StandardCharsets.US_ASCII));
                boolean first = true;
                for (Map.Entry<UUID, EvolutionReceipt> entry : values.entrySet()) {
                    if (!first) add(COMMA);
                    add(("\"" + entry.getKey() + "\":").getBytes(StandardCharsets.US_ASCII));
                    row(entry.getValue());
                    first = false;
                }
                add(new byte[]{'}'});
            }

            private byte[] finish() throws IOException {
                add(new byte[]{'}'});
                byte[] bytes = new byte[size];
                int offset = 0;
                for (byte[] part : parts) {
                    System.arraycopy(part, 0, bytes, offset, part.length);
                    offset += part.length;
                }
                return bytes;
            }
        }

        private void requireDocument(JsonElement value) throws IOException {
            Set<String> fields = Set.of("schema", "version", "serverId", "sequence", "mutationSequence", "states", "mutations",
                "aggregates", "transitions", "genericPending", "aggregatePublished", "evolutions", "proofs");
            if (!value.isJsonObject() || !value.getAsJsonObject().keySet().containsAll(fields)
                || value.getAsJsonObject().keySet().stream().anyMatch(name -> !fields.contains(name) && !"startup".equals(name) && !"copies".equals(name))) {
                throw new IOException("Resource mutation authority fields do not match its schema");
            }
            JsonObject object = value.getAsJsonObject();
            if (object.has("startup") && !object.get("startup").isJsonArray()) throw new IOException("Startup settlement collection is invalid");
            if (object.has("copies") && !object.get("copies").isJsonObject()) throw new IOException("Copied resource receipt collection is invalid");
            for (String name : List.of("schema", "serverId")) {
                if (!object.get(name).isJsonPrimitive() || !object.get(name).getAsJsonPrimitive().isString()) {
                    throw new IOException("Resource mutation authority identity is invalid");
                }
            }
            for (String name : List.of("version", "sequence", "mutationSequence")) {
                if (!object.get(name).isJsonPrimitive() || !object.get(name).getAsJsonPrimitive().isNumber()) {
                    throw new IOException("Resource mutation authority sequence is invalid");
                }
            }
            long version = object.get("version").getAsLong();
            if (version != 1L && version != FORMAT_VERSION) throw new IOException("Unsupported resource mutation authority version");
            if (version == FORMAT_VERSION && (!object.has("startup") || !object.has("copies"))) {
                throw new IOException("Resource mutation authority settlement fields are missing");
            }
            for (String name : List.of("states", "mutations", "aggregates", "genericPending", "aggregatePublished")) {
                if (!object.get(name).isJsonArray()) throw new IOException("Resource mutation authority collection is invalid");
            }
            for (String name : List.of("transitions", "evolutions", "proofs")) {
                if (!object.get(name).isJsonObject()) throw new IOException("Resource mutation authority index is invalid");
            }
        }

        private AuthorityState admit(AuthorityDocument document, Map<ServerResourceLocator, StatePayload> payloads) throws IOException {
            if (document == null || !(SCHEMA.equals(document.schema()) && document.version() == FORMAT_VERSION
                    || "resource-mutation-authority-v1".equals(document.schema()) && document.version() == 1)
                || !serverId.canonicalText().equals(document.serverId()) || document.sequence() < 1L
                || document.mutationSequence() < 0L || document.states() == null || document.mutations() == null
                || document.aggregates() == null || document.transitions() == null || document.genericPending() == null
                || document.aggregatePublished() == null || document.evolutions() == null || document.proofs() == null) {
                throw new IOException("Unsupported or incomplete resource mutation authority schema");
            }
            if (document.states().size() > MAX_ENTRIES || document.mutations().size() > MAX_ENTRIES) {
                throw new IOException("Resource mutation authority exceeds the entry limit");
            }
            AuthorityState admitted = new AuthorityState();
            admitted.sequence = document.sequence();
            admitted.mutationSequence = document.mutationSequence();
            Set<Long> sequences = new HashSet<>();
            Map<String, ServerResourceLocator> resources = new HashMap<>();
            Function<String, ServerResourceLocator> parse = text -> locator(serverId, text);
            for (State state : document.states()) {
                validateState(state, payloads);
                if (admitted.states.putIfAbsent(state.resource(), state) != null) throw new IOException("Duplicate typed resource state");
                resources.put(state.resource().canonicalText(), state.resource());
            }
            for (MutationRow row : document.mutations()) {
                validateMutation(row);
                if (row.sequence() > admitted.mutationSequence || row.sequence() > 0L && !sequences.add(row.sequence())
                    || admitted.mutations.putIfAbsent(row.mutationId(), row) != null) {
                    throw new IOException("Duplicate or invalid resource mutation sequence or identity");
                }
                resources.computeIfAbsent(row.requestedResource(), parse);
                admitted.mutationResources.put(row.mutationId(), resources.computeIfAbsent(row.responseResource(), parse));
                if (row.sourceResource() != null) resources.computeIfAbsent(row.sourceResource(), parse);
                if (row.targetResource() != null) resources.computeIfAbsent(row.targetResource(), parse);
            }
            for (AggregateReceipt receipt : document.aggregates()) {
                if (receipt == null || !projectMetadataResource(serverId).equals(receipt.metadataResource())
                    || !admitted.mutations.containsKey(receipt.mutationId())
                    || "RENAME".equals(admitted.mutations.get(receipt.mutationId()).operation()) != (receipt.renameName() != null)
                    || admitted.aggregates.putIfAbsent(receipt.mutationId(), receipt) != null) {
                    throw new IOException("Aggregate resource receipt identity is invalid");
                }
                if (receipt.metadata() != null) validateState(receipt.metadata(), payloads);
            }
            for (Map.Entry<UUID, CoreTransitionProof> entry : document.transitions().entrySet()) {
                MutationRow row = admitted.mutations.get(entry.getKey());
                CoreTransitionProof proof = entry.getValue();
                if (row == null || row.status() != Status.APPLIED || row.sequence() < 1L || proof == null
                    || proof.published() && proof.envelope() != null
                    || !proof.published() && (proof.envelope() == null || proof.hash() == null)) {
                    throw new IOException("Core resource publication state is invalid");
                }
                if (proof.hash() != null) new ContentHash(proof.hash());
                admitted.transitions.put(entry.getKey(), proof);
            }
            for (UUID id : document.genericPending()) {
                MutationRow row = admitted.mutations.get(id);
                if (row == null || row.status() != Status.APPLIED || row.sequence() < 1L || isCoreResource(serverId, locator(serverId, row.responseResource()))) {
                    throw new IOException("Generic resource publication state is invalid");
                }
                admitted.genericPending.add(id);
            }
            for (UUID id : document.aggregatePublished()) {
                MutationRow row = admitted.mutations.get(id);
                AggregateReceipt receipt = admitted.aggregates.get(id);
                if (row == null || row.status() != Status.APPLIED || receipt == null || receipt.metadata() == null) {
                    throw new IOException("Aggregate resource publication state is invalid");
                }
                admitted.aggregatePublished.add(id);
            }
            for (Map.Entry<UUID, EvolutionReceipt> entry : document.evolutions().entrySet()) {
                EvolutionReceipt receipt = entry.getValue();
                if (!admitted.mutations.containsKey(entry.getKey()) || receipt == null || receipt.registrationHash() == null
                    || receipt.sourceEnvelope() == null || receipt.targetBinding() == null || receipt.resultAssetHash() == null
                    || receipt.proofHash() == null) throw new IOException("Catalog evolution evidence is incomplete");
                CatalogBinding.parseCanonicalText(receipt.targetBinding());
                new ContentHash(receipt.resultAssetHash());
                new ContentHash(receipt.proofHash());
                admitted.evolutions.put(entry.getKey(), receipt);
            }
            for (Map.Entry<UUID, String> entry : document.proofs().entrySet()) {
                MutationRow row = admitted.mutations.get(entry.getKey());
                if (row == null || row.status() != Status.APPLIED || !admitted.evolutions.containsKey(entry.getKey())
                    || entry.getValue() == null) throw new IOException("Catalog proof settlement is invalid");
                new ContentHash(entry.getValue());
                admitted.proofs.put(entry.getKey(), entry.getValue());
            }
            if (document.copies() != null) {
                for (Map.Entry<UUID, Map<ServerResourceLocator, ServerResourceLocator>> entry : document.copies().entrySet()) {
                    MutationRow row = admitted.mutations.get(entry.getKey());
                    if (row == null || !"DUPLICATE".equals(row.operation()) || row.sourceResource() == null || entry.getValue() == null
                        || entry.getValue().isEmpty() || !isCoreResource(serverId, locator(serverId, row.responseResource()))) {
                        throw new IOException("Copied resource receipt identity is invalid");
                    }
                    admitted.copies.put(entry.getKey(), CoreResourceCopies.identities(locator(serverId, row.sourceResource()),
                        locator(serverId, row.responseResource()), entry.getValue()));
                }
            }
            if (document.startup() != null) {
                for (StartupSettlement settlement : document.startup()) {
                    if (settlement == null || settlement.after() == null || settlement.covered() == null
                        || settlement.sequence() < 1L || settlement.sequence() > admitted.mutationSequence
                        || !sequences.add(settlement.sequence()) || settlement.rootSequence() < 1L) {
                        throw new IOException("Startup adoption settlement is invalid");
                    }
                    validateState(settlement.after(), payloads);
                    if (settlement.before() != null) {
                        validateState(settlement.before(), payloads);
                        if (!settlement.before().resource().equals(settlement.after().resource())
                            || settlement.before().revision() > settlement.after().revision()) throw new IOException("Startup adoption moved backwards");
                    }
                    if (admitted.startup.putIfAbsent(settlement.after().resource(), settlement) != null) throw new IOException("Duplicate startup adoption head");
                    CoreTransitionProof proof = settlement.transition();
                    if (isCoreResource(serverId, settlement.after().resource()) != (proof != null)
                        || proof != null && (proof.hash() == null || proof.published() != settlement.published()
                            || proof.published() && proof.envelope() != null || !proof.published() && proof.envelope() == null)) {
                        throw new IOException("Startup adoption publication is invalid");
                    }
                    if (proof != null) new ContentHash(proof.hash());
                    for (UUID id : settlement.covered()) {
                        MutationRow row = admitted.mutations.get(id);
                        if (row == null || row.status() != Status.APPLIED || row.sequence() >= settlement.sequence()
                            || row.resultRevision() > settlement.after().revision()
                            || !row.responseResource().equals(settlement.after().resource().canonicalText())) {
                            throw new IOException("Startup adoption publication receipt linkage is invalid");
                        }
                    }
                }
            }
            admitted.index();
            return admitted;
        }

        private void validateState(State state, Map<ServerResourceLocator, StatePayload> payloads) throws IOException {
            if (state == null || state.resource() == null || !serverId.equals(state.resource().serverId())
                || state.revision() < 1L || state.mutationId() == null || state.payloadHash() == null
                || state.deleted() && (state.payload() != null || state.activationState() != null)
                || !state.deleted() && state.activationState() == null) throw new IOException("Resource state is invalid");
            new ContentHash(state.payloadHash());
            if (isCoreResource(serverId, state.resource())) {
                if (state.assetHash() == null || state.corePayloadHash() == null || state.corePayloadKind() == null
                    || state.payload() != null) throw new IOException("Core resource state is incomplete");
                new ContentHash(state.assetHash());
                new ContentHash(state.corePayloadHash());
            } else {
                if (state.assetHash() != null || state.corePayloadHash() != null || state.corePayloadKind() != null) {
                    throw new IOException("Generic resource state contains Core identity");
                }
                if (!state.deleted()) {
                    StatePayload cached = payloads.get(state.resource());
                    if (cached != null && cached.state().equals(state)) return;
                    CanonicalPayload<Map<String, Object>> value = canonical(codec, payloadCodec, state.payload());
                    if (!payloadCodec.canonicalInput(value.value()).equals(state.payload()) || !value.checksum().canonicalText().equals(state.payloadHash())) {
                        throw new IOException("Resource state payload differs from its committed hash");
                    }
                    payloads.putIfAbsent(state.resource(), new StatePayload(state, value));
                }
            }
        }

        private void validateMutation(MutationRow row) throws IOException {
            if (row == null || row.mutationId() == null || row.actorId() == null || row.actorId().isBlank()
                || row.fingerprint() == null || row.operation() == null || row.status() == null
                || row.requestedResource() == null || row.responseResource() == null || row.expectedRevision() < 0L
                || row.preconditionHash() == null || row.resultRevision() < 0L || row.resultMutationId() == null
                || row.resultHash() == null || row.sequence() < 0L || row.errorCode() == null || row.errorMessage() == null
                || row.createdAt() < 0L || row.updatedAt() < 0L
                || row.status() == Status.PENDING && row.sequence() != 0L) throw new IOException("Resource mutation receipt is incomplete");
            new ContentHash(row.fingerprint());
            ResourceOperationKind.valueOf(row.operation());
            UUID.fromString(row.resultMutationId());
            if (!row.resultHash().isEmpty()) new ContentHash(row.resultHash());
            if (row.resultAssetHash() != null) new ContentHash(row.resultAssetHash());
            if (row.resultCorePayloadHash() != null) new ContentHash(row.resultCorePayloadHash());
            if (row.preconditionAssetHash() != null) new ContentHash(row.preconditionAssetHash());
            if (row.preconditionCorePayloadHash() != null) new ContentHash(row.preconditionCorePayloadHash());
        }

        private JsonElement readJson(JsonReader reader, int depth, int[] count) throws IOException {
            if (depth > MAX_DEPTH || ++count[0] > 8_000_000) throw new IOException("Resource mutation authority exceeds JSON limits");
            if ((count[0] & 1023) == 0 && Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Resource Mutation Journal Load Interrupted");
            }
            switch (reader.peek()) {
                case BEGIN_OBJECT -> {
                    JsonObject object = new JsonObject();
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String name = reader.nextName();
                        if (name.length() > 4096 || object.has(name)) throw new IOException("Invalid or duplicate authority field");
                        JsonElement value = readJson(reader, depth + 1, count);
                        if ("sortOrder".equals(name) && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                            || value.getAsLong() < 0L || value.getAsLong() > Integer.MAX_VALUE)) {
                            throw new IOException("Resource presentation order is invalid");
                        }
                        object.add(name, value);
                    }
                    reader.endObject();
                    return object;
                }
                case BEGIN_ARRAY -> {
                    JsonArray array = new JsonArray();
                    reader.beginArray();
                    while (reader.hasNext()) {
                        if (array.size() >= MAX_ENTRIES) throw new IOException("Resource mutation authority array exceeds the entry limit");
                        array.add(readJson(reader, depth + 1, count));
                    }
                    reader.endArray();
                    return array;
                }
                case STRING -> {
                    String value = reader.nextString();
                    if (value.length() > 16 * 1024 * 1024) throw new IOException("Resource mutation authority text exceeds the size limit");
                    return new JsonPrimitive(value);
                }
                case NUMBER -> {
                    try {
                        return new JsonPrimitive(new BigDecimal(reader.nextString()).longValueExact());
                    } catch (ArithmeticException | NumberFormatException exception) {
                        throw new IOException("Resource mutation authority number is invalid", exception);
                    }
                }
                case BOOLEAN -> {
                    return new JsonPrimitive(reader.nextBoolean());
                }
                case NULL -> {
                    reader.nextNull();
                    return JsonNull.INSTANCE;
                }
                default -> throw new IOException("Resource mutation authority JSON is invalid");
            }
        }
    }

    private static final class LegacyAuthority {
        private static final String SCHEMA_BEFORE_GENERIC_OUTBOX = "resource-mutation-authority-v8";
        private static final String SCHEMA_WITH_GENERIC_OUTBOX = "resource-mutation-authority-v9";
        private static final Set<String> TABLES = Set.of("resource_mutation_authority_meta", "resource_mutation_receipt",
            "resource_mutation_state", "resource_create_aggregate_receipt", "core_catalog_rebind_run",
            "core_catalog_rebind_item", "core_catalog_evolution_receipt");

        private static AuthorityState read(Connection connection, ServerId serverId) throws SQLException, IOException {
            String schema = requireSchema(connection);
            AuthorityState state = new AuthorityState();
            state.sequence = 1L;
            readRows(connection, "SELECT * FROM resource_mutation_state ORDER BY resource", row -> {
                ServerResourceLocator resource = locator(serverId, row.getString("resource"));
                boolean deleted = flag(row, "deleted");
                State head = new State(resource, row.getLong("revision"), uuid(row, "mutation_id"), row.getString("payload_hash"),
                    deleted, row.getString("payload"), deleted ? null : parseActivationState(row.getString("activation_state")),
                    row.getString("asset_hash"), row.getString("core_payload_hash"), row.getString("core_payload_kind"));
                if (state.states.putIfAbsent(resource, head) != null) {
                    throw new IOException("Duplicate Legacy Resource Mutation Head");
                }
            });
            readRows(connection, "SELECT * FROM resource_mutation_receipt ORDER BY rowid", row -> {
                MutationRow receipt = mutation(row);
                UUID mutationId = receipt.mutationId();
                if (state.mutations.putIfAbsent(mutationId, receipt) != null) {
                    throw new IOException("Duplicate Legacy Resource Mutation Receipt");
                }
                state.mutationSequence = Math.max(state.mutationSequence, receipt.sequence());
                if (SCHEMA_WITH_GENERIC_OUTBOX.equals(schema) && !flag(row, "generic_published") && receipt.status() == Status.APPLIED) {
                    state.genericPending.add(mutationId);
                }
                String envelope = row.getString("transition_envelope");
                String hash = row.getString("transition_hash");
                boolean published = flag(row, "transition_published");
                boolean core = isCoreResource(serverId, locator(serverId, receipt.responseResource()));
                if (envelope != null || hash != null || published && core) {
                    if (!core || !published && (receipt.resultAssetHash() == null || receipt.resultCorePayloadHash() == null)) {
                        throw new IOException("Legacy Core Mutation Publication Does Not Match Its Receipt");
                    }
                    state.transitions.put(mutationId, new CoreTransitionProof(envelope, hash, published));
                }
            });
            readRows(connection, "SELECT * FROM resource_create_aggregate_receipt ORDER BY rowid", row -> {
                UUID mutationId = uuid(row, "mutation_id");
                ServerResourceLocator resource = locator(serverId, row.getString("metadata_resource"));
                ResourcePresentationIntent presentation = new ResourcePresentationIntent(row.getString("display_name"),
                    row.getString("resource_path"), Math.toIntExact(row.getLong("sort_order")));
                State metadata = row.getString("metadata_revision") == null ? null : new State(resource,
                    row.getLong("metadata_revision"), uuid(row, "metadata_mutation_id"), row.getString("metadata_hash"),
                    false, row.getString("metadata_payload"), ResourceActivationState.ACTIVE);
                if (state.aggregates.putIfAbsent(mutationId, new AggregateReceipt(mutationId, presentation, resource, metadata)) != null) {
                    throw new IOException("Duplicate Legacy Aggregate Mutation Receipt");
                }
                if (flag(row, "published")) {
                    state.aggregatePublished.add(mutationId);
                }
            });
            readRows(connection, "SELECT * FROM core_catalog_evolution_receipt ORDER BY rowid", row -> {
                EvolutionReceipt receipt = new EvolutionReceipt(row.getString("registration_hash"), row.getString("source_envelope"),
                    row.getString("target_binding"), row.getString("result_asset_hash"), row.getString("proof_hash"));
                if (state.evolutions.putIfAbsent(uuid(row, "mutation_id"), receipt) != null) {
                    throw new IOException("Duplicate Legacy Catalog Evolution Receipt");
                }
            });
            return state;
        }

        private static String requireSchema(Connection connection) throws SQLException, IOException {
            Set<String> tables = new HashSet<>();
            readRows(connection, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
                row -> tables.add(row.getString("name")));
            if (!TABLES.equals(tables)) {
                throw new IOException("Legacy Resource Mutation Tables Do Not Match A Supported Schema");
            }
            String schema;
            try (var query = connection.createStatement(); var rows = query.executeQuery(
                "SELECT key, value FROM resource_mutation_authority_meta")) {
                if (!rows.next() || !"schema".equals(rows.getString("key"))) {
                    throw new IOException("Legacy Resource Mutation Authority Has No Schema Version");
                }
                schema = rows.getString("value");
                if (rows.next() || !SCHEMA_WITH_GENERIC_OUTBOX.equals(schema) && !SCHEMA_BEFORE_GENERIC_OUTBOX.equals(schema)) {
                    throw new IOException("Unsupported Legacy Resource Mutation Authority Schema");
                }
            }
            try (var query = connection.createStatement(); var rows = query.executeQuery("""
                SELECT 1 FROM core_catalog_rebind_run WHERE status != 'COMPLETE'
                UNION ALL
                SELECT 1 FROM core_catalog_rebind_item WHERE status NOT IN ('APPLIED', 'REJECTED')
                LIMIT 1
                """)) {
                if (rows.next()) {
                    throw new IOException("Legacy Core Catalog Rebind Must Finish Before Resource Mutation Migration");
                }
            }
            return schema;
        }

        private static MutationRow mutation(ResultSet row) throws SQLException, IOException {
            return new MutationRow(uuid(row, "mutation_id"), normalizeActor(row.getString("actor_id")), row.getString("fingerprint"),
                row.getString("operation"), row.getString("requested_resource"), row.getString("response_resource"),
                row.getString("source_resource"), row.getString("target_resource"),
                parseNullableActivationState(row.getString("target_activation_state")), row.getLong("expected_revision"),
                row.getString("precondition_hash"), Status.valueOf(row.getString("status")), row.getLong("result_revision"),
                row.getString("result_mutation_id"), row.getString("result_hash"), flag(row, "result_deleted"),
                parseNullableActivationState(row.getString("result_activation_state")), row.getString("result_payload"),
                row.getLong("sequence"), row.getString("error_code"), row.getString("error_message"), row.getLong("created_at"),
                row.getLong("updated_at"), row.getString("precondition_asset_hash"), row.getString("precondition_core_payload_hash"),
                row.getString("precondition_core_payload_kind"), row.getString("result_asset_hash"),
                row.getString("result_core_payload_hash"), row.getString("result_core_payload_kind"));
        }

        private static UUID uuid(ResultSet row, String column) throws SQLException, IOException {
            String text = row.getString(column);
            UUID id = text == null ? null : UUID.fromString(text);
            if (id == null || !id.toString().equals(text)) {
                throw new IOException("Legacy Resource Mutation UUID Is Not Canonical: " + column);
            }
            return id;
        }

        private static boolean flag(ResultSet row, String column) throws SQLException, IOException {
            long value = row.getLong(column);
            if (row.wasNull() || value < 0L || value > 1L) {
                throw new IOException("Legacy Resource Mutation Flag Is Invalid: " + column);
            }
            return value == 1L;
        }

        private static void readRows(Connection connection, String sql, RowReader reader) throws SQLException, IOException {
            try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
                int count = 0;
                while (rows.next()) {
                    if (++count > AuthorityCodec.MAX_ENTRIES) {
                        throw new IOException("Legacy Resource Mutation Authority Exceeds The Entry Limit");
                    }
                    reader.read(rows);
                }
            }
        }

        @FunctionalInterface
        private interface RowReader {
            void read(ResultSet row) throws SQLException, IOException;
        }
    }

    private static final class AuthorityState {
        private long sequence;
        private long mutationSequence;
        private final Map<ServerResourceLocator, State> states = new LinkedHashMap<>();
        private final Map<UUID, MutationRow> mutations = new LinkedHashMap<>();
        private final Map<UUID, AggregateReceipt> aggregates = new LinkedHashMap<>();
        private final Map<UUID, CoreTransitionProof> transitions = new LinkedHashMap<>();
        private final Set<UUID> genericPending = new LinkedHashSet<>();
        private final Set<UUID> aggregatePublished = new LinkedHashSet<>();
        private final Map<UUID, EvolutionReceipt> evolutions = new LinkedHashMap<>();
        private final Map<UUID, String> proofs = new LinkedHashMap<>();
        private final Map<UUID, Map<ServerResourceLocator, ServerResourceLocator>> copies = new LinkedHashMap<>();
        private final Map<ServerResourceLocator, StartupSettlement> startup = new LinkedHashMap<>();
        private final Map<ServerResourceLocator, StartupSettlement> startupPending = new LinkedHashMap<>();
        private final Set<UUID> settledStartup = new LinkedHashSet<>();
        private final Map<UUID, ServerResourceLocator> mutationResources = new LinkedHashMap<>();
        private final NavigableMap<Long, MutationRow> coreOutbox = new TreeMap<>();
        private final NavigableMap<Long, MutationRow> genericOutbox = new TreeMap<>();
        private final NavigableMap<Long, MutationRow> aggregateOutbox = new TreeMap<>();
        private final Map<ServerResourceLocator, List<MutationRow>> genericByResource = new LinkedHashMap<>();
        private final Map<ServerResourceLocator, List<MutationRow>> aggregateByResource = new LinkedHashMap<>();
        private List<MutationRow> pending = List.of();
        private boolean indexed;

        private void index() {
            if (indexed) return;
            coreOutbox.clear();
            genericOutbox.clear();
            aggregateOutbox.clear();
            genericByResource.clear();
            aggregateByResource.clear();
            startupPending.clear();
            settledStartup.clear();
            for (StartupSettlement settlement : startup.values()) {
                if (settlement.published()) {
                    for (UUID id : settlement.covered()) {
                        AggregateReceipt aggregate = aggregates.get(id);
                        StartupSettlement metadata = aggregate == null ? null : startup.get(aggregate.metadataResource());
                        if (metadata == null || metadata.published()) settledStartup.add(id);
                    }
                } else startupPending.put(settlement.after().resource(), settlement);
            }
            pending = mutations.values().stream().filter(row -> row.status() == Status.PENDING).toList();
            for (MutationRow row : mutations.values()) {
                if (row.status() != Status.APPLIED || row.sequence() < 1L || settledStartup.contains(row.mutationId())) continue;
                CoreTransitionProof proof = transitions.get(row.mutationId());
                if (row.resultAssetHash() != null && row.resultCorePayloadHash() != null && proof != null
                    && !proof.published() && proof.envelope() != null && proof.hash() != null) {
                    coreOutbox.put(row.sequence(), row);
                }
                if (genericPending.contains(row.mutationId())) genericOutbox.put(row.sequence(), row);
                if (aggregates.containsKey(row.mutationId()) && !aggregatePublished.contains(row.mutationId())) {
                    aggregateOutbox.put(row.sequence(), row);
                }
            }
            for (MutationRow row : genericOutbox.values()) {
                genericByResource.computeIfAbsent(mutationResources.get(row.mutationId()), ignored -> new ArrayList<>()).add(row);
            }
            for (MutationRow row : aggregateOutbox.values()) {
                aggregateByResource.computeIfAbsent(mutationResources.get(row.mutationId()), ignored -> new ArrayList<>()).add(row);
                AggregateReceipt receipt = aggregates.get(row.mutationId());
                aggregateByResource.computeIfAbsent(receipt.metadataResource(), ignored -> new ArrayList<>()).add(row);
            }
            indexed = true;
        }

        private AuthorityState() {
        }

        private AuthorityState(AuthorityState source) {
            sequence = source.sequence;
            mutationSequence = source.mutationSequence;
            states.putAll(source.states);
            mutations.putAll(source.mutations);
            aggregates.putAll(source.aggregates);
            transitions.putAll(source.transitions);
            genericPending.addAll(source.genericPending);
            aggregatePublished.addAll(source.aggregatePublished);
            evolutions.putAll(source.evolutions);
            proofs.putAll(source.proofs);
            copies.putAll(source.copies);
            startup.putAll(source.startup);
            mutationResources.putAll(source.mutationResources);
        }
    }

    private record AuthorityDocument(String schema, int version, String serverId, long sequence, long mutationSequence,
                                     List<State> states, List<MutationRow> mutations, List<AggregateReceipt> aggregates,
                                     Map<UUID, CoreTransitionProof> transitions, Set<UUID> genericPending,
                                     Set<UUID> aggregatePublished, Map<UUID, EvolutionReceipt> evolutions, Map<UUID, String> proofs,
                                     List<StartupSettlement> startup,
                                     Map<UUID, Map<ServerResourceLocator, ServerResourceLocator>> copies) {
    }

    private static final class StorageFailure extends Exception {
        private StorageFailure(String message) {
            super(message);
        }

        private StorageFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private enum Status {
        PENDING,
        APPLIED,
        CONFLICT,
        REVISION_CONFLICT,
        IDEMPOTENCY_CONFLICT,
        NOT_FOUND,
        REJECTED
    }

    private record Command(String operationName, ServerResourceLocator resource, ServerResourceLocator source,
                           ServerResourceLocator responseResource, UUID mutationId, long expectedRevision,
                           Map<String, Object> payload, ContentHash payloadHash, ResourceActivationState activationState,
                           ResourcePresentationIntent presentation, Map<ServerResourceLocator, ServerResourceLocator> copies,
                           String renameName) {
        private Command {
            copies = copies == null || copies.isEmpty() ? Map.of() : CoreResourceCopies.identities(source, responseResource, copies);
        }

        private Command(String operationName, ServerResourceLocator resource, ServerResourceLocator source,
                        ServerResourceLocator responseResource, UUID mutationId, long expectedRevision,
                        Map<String, Object> payload, ContentHash payloadHash, ResourceActivationState activationState,
                        ResourcePresentationIntent presentation, Map<ServerResourceLocator, ServerResourceLocator> copies) {
            this(operationName, resource, source, responseResource, mutationId, expectedRevision, payload, payloadHash,
                activationState, presentation, copies, null);
        }

        private Command(String operationName, ServerResourceLocator resource, ServerResourceLocator source,
                        ServerResourceLocator responseResource, UUID mutationId, long expectedRevision,
                        Map<String, Object> payload, ContentHash payloadHash, ResourceActivationState activationState,
                        ResourcePresentationIntent presentation) {
            this(operationName, resource, source, responseResource, mutationId, expectedRevision, payload, payloadHash,
                activationState, presentation, Map.of());
        }

        private boolean aggregate() {
            return presentation != null || renameName != null;
        }

        private ResourceOperationKind kind() {
            return ResourceOperationKind.valueOf(operationName);
        }

        private ServerResourceLocator target() {
            return responseResource;
        }
    }

    private record Outcome(Status status, ServerResourceLocator resource, ContentHash resultHash, boolean resultDeleted,
                           Map<String, Object> resultPayload, State current, long resultRevision,
                           ResourceActivationState resultActivationState) {
        private Outcome(Status status, ServerResourceLocator resource, ContentHash resultHash, boolean resultDeleted,
                        Map<String, Object> resultPayload, State current, ResourceActivationState resultActivationState) {
            this(status, resource, resultHash, resultDeleted, resultPayload, current, current == null ? 0 : current.revision(), resultActivationState);
        }

        private Outcome(Status status, ServerResourceLocator resource, ContentHash resultHash, boolean resultDeleted,
                        Map<String, Object> resultPayload, State current) {
            this(status, resource, resultHash, resultDeleted, resultPayload, current, current == null ? 0 : current.revision(),
                current == null ? null : current.activationState());
        }
    }

    private record CoreOutcome(Status status, CoreState precondition, CoreState desired, String protocolHash,
                               String assetHash, String corePayloadHash, String corePayloadKind, boolean deleted,
                               long revision, UUID mutationId, ResourceActivationState activationState,
                               Map<String, Object> payload) {
        private ServerResourceLocator resource() {
            return desired != null ? desired.resource() : precondition == null ? null : precondition.resource();
        }
    }

    private record CoreState(ServerResourceLocator resource, long revision, UUID mutationId, String protocolHash,
                             String assetHash, String corePayloadHash, String corePayloadKind, boolean deleted,
                             ResourceActivationState activationState, CoreGraphStorageBoundary.Decoded decoded,
                             Map<String, Object> payload) {
    }

    private record CoreValueKey(CoreGraphStorageBoundary.AssetEnvelope envelope, String checksum, long epoch,
                                long generation) {
    }

    private record CoreCanonical(CoreValueKey key, CoreState state, CanonicalPayload<Map<String, Object>> payload,
                                  long bytes) {
    }

    private record State(ServerResourceLocator resource, long revision, UUID mutationId, String payloadHash,
                         boolean deleted, String payload, ResourceActivationState activationState, String assetHash,
                         String corePayloadHash, String corePayloadKind) {
        private State(ServerResourceLocator resource, long revision, UUID mutationId, String payloadHash,
                      boolean deleted, String payload, ResourceActivationState activationState) {
            this(resource, revision, mutationId, payloadHash, deleted, payload, activationState, null, null, null);
        }
    }

    private record NetworkCoreCache(long epoch, AuthorityFile storage, long generation,
                                    FlowResourceRegistry.NetworkCoreMutations mutations) {
    }

    private record ProjectMetadataCache(FlowResourceAdapter<Object> adapter,
                                        FlowResourceAdapter.MutationObservation observation, State state) {
    }

    private record MutationRow(UUID mutationId, String actorId, String fingerprint, String operation, String requestedResource, String responseResource,
                               String sourceResource, String targetResource, ResourceActivationState targetActivationState, long expectedRevision,
                               String preconditionHash, Status status, long resultRevision, String resultMutationId, String resultHash,
                               boolean resultDeleted, ResourceActivationState resultActivationState, String resultPayload, long sequence,
                               String errorCode, String errorMessage, long createdAt, long updatedAt,
                               String preconditionAssetHash, String preconditionCorePayloadHash, String preconditionCorePayloadKind,
                               String resultAssetHash, String resultCorePayloadHash, String resultCorePayloadKind) {
        private MutationRow(UUID mutationId, String actorId, String fingerprint, String operation, String requestedResource,
                            String responseResource, String sourceResource, String targetResource,
                            ResourceActivationState targetActivationState, long expectedRevision, String preconditionHash,
                            Status status, long resultRevision, String resultMutationId, String resultHash,
                            boolean resultDeleted, ResourceActivationState resultActivationState, String resultPayload,
                            long sequence, String errorCode, String errorMessage, long createdAt, long updatedAt) {
            this(mutationId, actorId, fingerprint, operation, requestedResource, responseResource, sourceResource, targetResource,
                targetActivationState, expectedRevision, preconditionHash, status, resultRevision, resultMutationId,
                resultHash, resultDeleted, resultActivationState, resultPayload, sequence, errorCode, errorMessage,
                createdAt, updatedAt, null, null, null, null, null, null);
        }
    }

    private record AggregateReceipt(UUID mutationId, ResourcePresentationIntent presentation,
                                    ServerResourceLocator metadataResource, State metadata, String renameName) {
        private AggregateReceipt(UUID mutationId, ResourcePresentationIntent presentation,
                                 ServerResourceLocator metadataResource, State metadata) {
            this(mutationId, presentation, metadataResource, metadata, null);
        }

        private AggregateReceipt {
            mutationId = Objects.requireNonNull(mutationId, "mutationId");
            if ((presentation == null) == (renameName == null)) {
                throw new IllegalArgumentException("Aggregate receipt requires one presentation mutation");
            }
            if (renameName != null && !renameName.equals(ResourceRenameRequest.normalizeDisplayName(renameName))) {
                throw new IllegalArgumentException("Aggregate rename display name is not canonical");
            }
            metadataResource = Objects.requireNonNull(metadataResource, "metadataResource");
            if (!PROJECT_METADATA_TYPE.equals(metadataResource.resourceType().value())
                || !PROTOCOL_OWNER.equals(metadataResource.owner())
                || !metadataResource.serverId().canonicalText().equals(metadataResource.id())) {
                throw new IllegalArgumentException("Aggregate receipt metadata locator is not canonical");
            }
            if (metadata != null && (!metadataResource.equals(metadata.resource())
                || !mutationId.equals(metadata.mutationId()) || metadata.revision() < 1L || metadata.deleted()
                || metadata.payload() == null || metadata.activationState() != ResourceActivationState.ACTIVE)) {
                throw new IllegalArgumentException("Aggregate receipt metadata locator does not match its state");
            }
        }
    }

    private record AggregateCreateState(State primary, State projectMetadata, String primaryReceiptPayload) {
        private AggregateCreateState {
            primary = Objects.requireNonNull(primary, "primary");
            projectMetadata = Objects.requireNonNull(projectMetadata, "projectMetadata");
            primaryReceiptPayload = Objects.requireNonNull(primaryReceiptPayload, "primaryReceiptPayload");
        }
    }

    private record StoredCoreTransition(MutationRow row, String canonicalEnvelope,
                                        ContentHash canonicalEnvelopeHash) {
    }

    private record CorePublicationKey(ServerResourceLocator resource, long epoch, long version, long revision,
                                      UUID mutationId, boolean deleted, ResourceActivationState activationState,
                                      String author, String protocolHash, String assetHash, String corePayloadHash,
                                      String corePayloadKind, ContentHash envelopeHash) {
    }

    private record CorePublication(CorePublicationKey key, CoreResourceMutationTransition transition) {
    }

    private record GenericPublication(long epoch, long version, FlowResourceMutationStamp stamp,
                                      ResourceActivationState activationState, String payload) {
    }

    private record CoreTransitionProof(String envelope, String hash, boolean published) {
    }

    private static final class JsonObjectLike {
        private final Map<String, Object> value;

        private JsonObjectLike(Map<String, Object> value) {
            this.value = value;
        }

        private static JsonObjectLike parse(Gson gson, String serialized) {
            Map<?, ?> value = gson.fromJson(serialized, Map.class);
            if (value == null) {
                throw new IllegalArgumentException("Resource payload must be an object");
            }
            LinkedHashMap<String, Object> map = new LinkedHashMap<>();
            value.forEach((key, item) -> {
                if (!(key instanceof String text)) {
                    throw new IllegalArgumentException("Resource payload keys must be strings");
                }
                map.put(text, item);
            });
            return new JsonObjectLike(map);
        }

        private Map<String, Object> value() {
            return value;
        }
    }

    private enum PersistenceState {
        OPEN,
        ADMISSION_CLOSED,
        QUIESCED,
        CLOSED
    }
}
