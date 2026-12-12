package restudio.resync.modules.flow;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import restudio.flow.data.CustomContentDefinition;
import restudio.flow.data.FlowGraph;
import restudio.flow.data.FlowOperationResult;
import restudio.flow.data.FlowSerializer;
import restudio.flow.data.GuiDefinition;
import restudio.flow.data.ScoreboardDefinition;
import restudio.flow.data.TabDefinition;
import restudio.resync.api.Hologram;
import restudio.resync.core.Session;
import restudio.resync.customization.ReSyncJsonResourceStorage;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.customcontent.CustomContentStorage;
import restudio.resync.customcontent.CustomContentTransfer;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.customcontent.CustomContentValidator;
import restudio.resync.customcontent.ItemAttributeSchemaService;
import restudio.resync.customcontent.ItemAttributeValidationException;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.CompiledGraphMetadataProvider;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.CoreGraphTransfer;
import restudio.resync.flow.FlowContext;
import restudio.resync.flow.GuiManager;
import restudio.resync.flow.ScoreboardTemplateManager;
import restudio.resync.flow.TabListService;
import restudio.resync.flow.automation.ScheduleDefinition;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.migration.LegacyRuntimeActivationGate;
import restudio.resync.flow.protocol.ResourcePresentationIntent;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.messages.MessageLogService;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.protocol.ReSyncProtocolContract;
import restudio.resync.resources.AssetFileFormat;
import restudio.resync.resources.JsonAssetStore;
import restudio.resync.resources.ReSyncManagedResource;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.runtime.JsonRuntimeResourceValidator;
import restudio.resync.server.AggregateResourceCreateStorage;
import restudio.resync.server.AuthorityEpoch;
import restudio.resync.server.GraphAuthoringDiagnostics;
import restudio.resync.server.TemporaryLifecycleDiagnostics;
import restudio.resync.storage.ProjectMetadataLineage;
import restudio.resync.structure.StructureLibrary;
import restudio.resync.world.WorldManagementService;
import restudio.resync.world.WorldRegistryEntry;
import restudio.resync.world.WorldSnapshot;
import restudio.resync.worldgen.WorldGenProjectStorage;
import restudio.resync.worldgen.contract.WorldGenNodeIdentity;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenStage;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.data.WorldGenSerializer;
import restudio.resync.worldgen.pipeline.PipelineCompiler;
import restudio.resync.worldgen.pipeline.WorldGenCompileDiagnostics;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

public class FlowResourcePacketRouter {
    private static final Pattern CANONICAL_PAYLOAD_HASH = Pattern.compile("[0-9a-f]{64}");
    private final List<FlowResourcePacketHandler<?>> handlers = new ArrayList<>();
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final MessageLogService messageLogService;
    private final FlowPacketSender sender;
    private final Runnable customContentCatalogRefresh;
    private final FlowResourceRegistry resourceRegistry;
    private final Consumer<String> resourceCatalogRefresh;
    private final JsonRuntimeResourceValidator jsonResourceValidator;
    private final FlowResourceProtocolAuthority protocolAuthority;
    private final AuthorityEpoch authorityEpoch;
    private final Predicate<Session> legacyCompatibility;

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, FlowPacketSender sender) {
        this(storage, customContentStorage, null, null, sender, null, null);
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender) {
        this(storage, customContentStorage, null, jsonResourceStorage, sender, null, null);
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService) {
        this(storage, customContentStorage, null, jsonResourceStorage, sender, messageLogService, null);
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh) {
        this(storage, customContentStorage, null, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh);
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh) {
        this(storage, customContentStorage, customContentService, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh, new FlowResourceRegistry());
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh,
                                    FlowResourceRegistry resourceRegistry) {
        this(storage, customContentStorage, customContentService, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh, resourceRegistry, ignored -> {
        });
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh,
                                    FlowResourceRegistry resourceRegistry, Consumer<String> resourceCatalogRefresh) {
        this(storage, customContentStorage, customContentService, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh, resourceRegistry,
            resourceCatalogRefresh, new ItemAttributeSchemaService());
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh,
                                    FlowResourceRegistry resourceRegistry, Consumer<String> resourceCatalogRefresh, ItemAttributeSchemaService itemAttributeSchemaService) {
        this(storage, customContentStorage, customContentService, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh,
            resourceRegistry, resourceCatalogRefresh, itemAttributeSchemaService, FlowResourceProtocolAuthority.shared(), requireExplicitAuthorityEpoch(sender),
            FlowMutationPayloadReader::legacyCompatible);
    }

    public FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh,
                                    FlowResourceRegistry resourceRegistry, Consumer<String> resourceCatalogRefresh, ItemAttributeSchemaService itemAttributeSchemaService,
                                    AuthorityEpoch authorityEpoch, Predicate<Session> legacyCompatibility) {
        this(storage, customContentStorage, customContentService, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh,
            resourceRegistry, resourceCatalogRefresh, itemAttributeSchemaService, FlowResourceProtocolAuthority.shared(), authorityEpoch,
            legacyCompatibility);
    }

    FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh,
                             FlowResourceRegistry resourceRegistry, Consumer<String> resourceCatalogRefresh, ItemAttributeSchemaService itemAttributeSchemaService,
                             FlowResourceProtocolAuthority protocolAuthority) {
        this(storage, customContentStorage, customContentService, jsonResourceStorage, sender, messageLogService, customContentCatalogRefresh,
            resourceRegistry, resourceCatalogRefresh, itemAttributeSchemaService, protocolAuthority, requireExplicitAuthorityEpoch(sender),
            FlowMutationPayloadReader::legacyCompatible);
    }

    FlowResourcePacketRouter(FlowStorage storage, CustomContentStorage customContentStorage, CustomContentService customContentService, ReSyncJsonResourceStorage jsonResourceStorage, FlowPacketSender sender, MessageLogService messageLogService, Runnable customContentCatalogRefresh,
                             FlowResourceRegistry resourceRegistry, Consumer<String> resourceCatalogRefresh, ItemAttributeSchemaService itemAttributeSchemaService,
                             FlowResourceProtocolAuthority protocolAuthority, AuthorityEpoch authorityEpoch,
                             Predicate<Session> legacyCompatibility) {
        this.sender = sender;
        this.messageLogService = messageLogService;
        this.customContentCatalogRefresh = customContentCatalogRefresh;
        this.resourceRegistry = resourceRegistry != null ? resourceRegistry : new FlowResourceRegistry();
        this.resourceCatalogRefresh = resourceCatalogRefresh != null ? resourceCatalogRefresh : ignored -> {
        };
        this.protocolAuthority = Objects.requireNonNull(protocolAuthority, "Protocol authority is required");
        if (authorityEpoch != null && authorityEpoch.current() < 1L) {
            throw new IllegalArgumentException("Authority epoch must be positive");
        }
        if (sender != null && authorityEpoch == null) {
            throw new IllegalStateException("Authority epoch is required when packet handling is enabled");
        }
        this.authorityEpoch = authorityEpoch;
        Predicate<Session> configuredLegacyCompatibility = Objects.requireNonNull(legacyCompatibility,
            "Legacy compatibility policy is required");
        this.legacyCompatibility = session -> configuredLegacyCompatibility.test(session)
            && FlowMutationPayloadReader.legacyCompatible(session);
        this.jsonResourceValidator = new JsonRuntimeResourceValidator(customContentService, null,
            storage != null ? storage.legacyRuntimeGate() : null);
        if (storage != null) {
            registerLifecycle(graphAdapter(storage, ReSyncResourceCatalog.FLOW));
            register(graphAdapter(storage, ReSyncResourceCatalog.FUNCTION));
            register(graphAdapter(storage, ReSyncResourceCatalog.COMMAND));
        }
        register(guiAdapter(storage, sender));
        register(scoreboardAdapter(storage, sender));
        register(tabAdapter(storage, sender));
        register(customContentAdapter(storage, customContentStorage, customContentService, sender,
            itemAttributeSchemaService != null ? itemAttributeSchemaService : new ItemAttributeSchemaService()));
        register(projectMetadataAdapter(storage, sender));
        registerLifecycle(ReSyncResourceCatalog.STRUCTURE_OWNER, new StructureResourceAdapter(StructureLibrary::active));
        if (jsonResourceStorage != null) {
            for (String type : jsonResourceStorage.resourceTypes()) {
                register(jsonAdapter(jsonResourceStorage, type, sender));
            }
        }
    }

    public FlowResourceRegistry getResourceRegistry() {
        return resourceRegistry;
    }

    public void registerExternalLifecycle(WorldGenProjectStorage worldGenStorage, WorldManagementService worldManagementService) {
        if (worldGenStorage != null) {
            registerLifecycle(worldGenAdapter(worldGenStorage));
        }
        if (worldManagementService != null) {
            registerLifecycle(worldAdapter(worldManagementService));
        }
    }

    private <T> void register(FlowResourceAdapter<T> adapter) {
        protocolAuthority.validateDescriptor(adapter.descriptor());
        if (resourceRegistry.get(adapter.descriptor().typeId()) == null) {
            resourceRegistry.register(adapter);
        }
        if (sender != null) {
            handlers.add(new FlowResourcePacketHandler<>(adapter, sender, resourceRegistry, protocolAuthority,
                authorityEpoch, legacyCompatibility));
        }
    }

    private void registerLifecycle(FlowResourceAdapter<?> adapter) {
        registerLifecycle("builtin", adapter);
    }

    private void registerLifecycle(String owner, FlowResourceAdapter<?> adapter) {
        protocolAuthority.validateDescriptor(adapter.descriptor());
        if (resourceRegistry.get(adapter.descriptor().typeId()) == null) {
            resourceRegistry.register(owner, adapter);
        }
    }

    private FlowResourceAdapter<FlowGraph> graphAdapter(FlowStorage storage, String resourceType) {
        ReSyncManagedResource descriptor = ReSyncResourceCatalog.byType(resourceType);
        return new FlowResourceAdapter<>() {
            private final Map<String, NetworkGraph> networkGraphs = new LinkedHashMap<>(16, 0.75f, true);
            private long networkBytes;

            private record NetworkGraph(CoreGraphStorageBoundary.AssetEnvelope stamp, String payload, long bytes) {}

            private final class NetworkGraphValue extends FlowGraph {
                private final CoreGraphStorageBoundary.Decoded source;

                private NetworkGraphValue(CoreGraphStorageBoundary.Decoded source) {
                    this.source = source;
                    setId(source.graphDocument() == null ? source.functionSourceDocument().graph().resource().id()
                        : source.graphDocument().resource().id());
                    setResourceType(resourceType);
                    setFunction("function".equals(resourceType));
                }
            }

            private FlowGraph transfer(CoreGraphStorageBoundary.Decoded source) {
                return new NetworkGraphValue(source);
            }

            private CoreGraphStorageBoundary.Decoded transferSource(FlowGraph value) {
                if (value instanceof NetworkGraphValue network) {
                    return network.source;
                }
                throw new IllegalArgumentException("Shared graph requires a typed Core payload");
            }

            private ServerResourceLocator localResource(String id) {
                return new ServerResourceLocator(ServerId.parseCanonicalText(storage.projectMetadataResourceId()),
                    ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(resourceType)), id);
            }

            private synchronized String sharedPayload(CoreGraphStorageBoundary.Decoded source) {
                String id = source.graphDocument() == null ? source.functionSourceDocument().graph().resource().id()
                    : source.graphDocument().resource().id();
                NetworkGraph resident = networkGraphs.get(id);
                if (resident != null && resident.stamp().equals(source.envelope())) {
                    return resident.payload();
                }
                String payload = CoreGraphTransfer.serialize(source);
                if (resident != null) {
                    networkGraphs.remove(id);
                    networkBytes -= resident.bytes();
                }
                long bytes = (long) payload.length() * Character.BYTES;
                if (bytes <= 32L * 1024 * 1024) {
                    networkGraphs.put(id, new NetworkGraph(source.envelope(), payload, bytes));
                    networkBytes += bytes;
                }
                while (networkGraphs.size() > 128 || networkBytes > 32L * 1024 * 1024) {
                    networkBytes -= networkGraphs.remove(networkGraphs.keySet().iterator().next()).bytes();
                }
                return payload;
            }

            @Override
            public ReSyncManagedResource descriptor() {
                return descriptor;
            }

            @Override
            public FlowGraph get(String id) {
                return storage.getGraph(resourceType, id);
            }

            @Override
            public FlowGraph getNetwork(String id) {
                return storage.getCoreGraph(resourceType, id).map(this::transfer).orElse(null);
            }

            @Override
            public FlowGraph deserializeNetwork(String json) {
                return transfer(CoreGraphTransfer.decode(json, resourceType));
            }

            @Override
            public String serializeNetwork(FlowGraph value) {
                return sharedPayload(transferSource(value));
            }

            @Override
            public String networkPayload(String payload) {
                JsonObject document = JsonParser.parseString(payload).getAsJsonObject();
                String id;
                if (document.has(CoreGraphStorageBoundary.CORE_PAYLOAD_KIND)) {
                    CoreGraphStorageBoundary.Decoded source = new CoreGraphStorageBoundary().decodeText(payload);
                    id = source.graphDocument() == null ? source.functionSourceDocument().graph().resource().id()
                        : source.graphDocument().resource().id();
                } else {
                    id = document.has("id") ? document.get("id").getAsString() : "";
                }
                CoreGraphStorageBoundary.Decoded current = storage.getCoreGraph(resourceType, id)
                    .orElseThrow(() -> new IllegalStateException("Committed Core graph is unavailable for network synchronization"));
                return sharedPayload(current);
            }

            @Override
            public void saveNetwork(FlowGraph value) {
                CoreGraphStorageBoundary.Decoded source = transferSource(value);
                resourceRegistry.saveNetworkCoreGraph(localResource(value.getId()), source);
            }

            @Override
            public void deleteNetwork(String id) {
                resourceRegistry.deleteNetworkCoreGraph(localResource(id));
                synchronized (this) {
                    NetworkGraph removed = networkGraphs.remove(id);
                    if (removed != null) {
                        networkBytes -= removed.bytes();
                    }
                }
            }

            @Override
            public boolean conflicts(String id) {
                return storage.readGraphIdentity(resourceType, id) != null;
            }

            @Override
            public List<String> listIds() {
                return storage.listGraphIds(resourceType);
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return storage.coordinatedNetworkScanAvailable();
            }


            @Override
            public FlowGraph deserialize(String json) {
                FlowGraph graph = FlowSerializer.deserialize(json);
                requireGraphIdentity(storage, graph, resourceType);
                return graph;
            }

            @Override
            public String serialize(FlowGraph value) {
                return FlowSerializer.serialize(value);
            }

            @Override
            public String id(FlowGraph value) {
                return value != null ? value.getId() : "";
            }

            @Override
            public void save(FlowGraph value) {
                requireGraphIdentity(storage, value, resourceType);
                storage.saveGraph(value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null;
            }

            @Override
            public void save(FlowGraph value, UUID mutationId, long expectedRevision) {
                requireGraphIdentity(storage, value, resourceType);
                storage.saveGraph(value, mutationId, expectedRevision);
            }

            @Override
            public void delete(String id) {
                if (storage.getGraph(resourceType, id) == null) {
                    throw new IllegalArgumentException(descriptor.displayName() + " not found: " + id);
                }
                storage.deleteGraph(resourceType, id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                storage.deleteGraph(resourceType, id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                return graphMutationStamp(storage.readGraphIdentity(resourceType, id), resourceType, id);
            }

            @Override
            public void validate(FlowGraph value) {
                requireGraphIdentity(storage, value, resourceType);
                storage.requireValidGraph(value);
            }

            @Override
            public FlowGraph duplicate(FlowGraph value, String targetId) {
                FlowGraph copy = FlowSerializer.deserialize(FlowSerializer.serialize(value));
                copy.setId(targetId);
                return copy;
            }

            @Override
            public FlowGraph reload(String id) {
                return storage.reloadGraph(resourceType, id);
            }

            @Override
            public void sendData(Session session, FlowGraph value) {
                sender.sendJsonResourceData(session, protocolAuthority.requireFlowPackets(descriptor.typeId()).data(), serialize(value), descriptor.displayName());
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendJsonResourceList(session, protocolAuthority.requireFlowPackets(descriptor.typeId()).list(), ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendJsonResourceSaveAck(session, protocolAuthority.requireFlowPackets(descriptor.typeId()).saveAck(), id);
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                FlowGraph saved = storage.getGraph(resourceType, id);
                if (saved == null) {
                    sender.sendGraphSaveAck(session, resourceType, id, requestId);
                    return;
                }
                sender.sendGraphSaveAck(session, resourceType, id, requestId, saved.getResourceRevision(), saved.getResourceHash());
            }

            @Override
            public Set<String> supportedOperations() {
                return Set.of("discover", "query", "get", "create", "validate", "save", "update", "duplicate", "reload", "delete");
            }

            @Override
            public String identityRules() {
                return "stable_graph_id_and_resource_type";
            }

            @Override
            public String authoritativeService() {
                return "FlowStorage";
            }

            @Override
            public boolean changeEvents() {
                return true;
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }
        };
    }

    private void requireGraphIdentity(FlowStorage storage, FlowGraph graph, String resourceType) {
        if (graph == null) {
            return;
        }
        String declaredType = graph.getResourceType();
        if (!declaredType.isBlank() && !resourceType.equals(declaredType)) {
            throw new IllegalArgumentException("Expected " + resourceType + " graph but received " + declaredType);
        }
        FlowGraph computed = graph.copy();
        computed.setResourceType("");
        String computedType = storage.graphResourceType(computed);
        if (!resourceType.equals(computedType)) {
            throw new IllegalArgumentException("Expected " + resourceType + " graph but received " + computedType);
        }
    }

    private FlowResourceAdapter<WorldGenProject> worldGenAdapter(WorldGenProjectStorage storage) {
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.WORLDGEN);
            }

            @Override
            public WorldGenProject get(String id) {
                return storage.getProject(id);
            }

            @Override
            public List<String> listIds() {
                return storage.listProjectIds();
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return true;
            }

            @Override
            public WorldGenProject deserialize(String json) {
                return WorldGenSerializer.deserializeProjectForAuthoring(json);
            }

            @Override
            public WorldGenProject deserializeNetwork(String json) {
                JsonObject payload = JsonParser.parseString(json).getAsJsonObject();
                if (!payload.has("id") || !payload.get("id").isJsonPrimitive()
                    || !payload.getAsJsonPrimitive("id").isString()) {
                    throw new IllegalArgumentException("WorldGen network resource must contain a text ID");
                }
                jsonResourceValidator.validate(ReSyncResourceCatalog.WORLDGEN, payload);
                WorldGenProject project = deserialize(json);
                if (storage.legacyCompatibilityEnabled()) {
                    return project;
                }
                boolean legacy = false;
                for (WorldGenStage stage : WorldGenStage.values()) {
                    WorldGenGraph graph = project.graph(stage);
                    if (graph == null || graph.getNodes() == null) {
                        continue;
                    }
                    for (WorldGenNode node : graph.getNodes().values()) {
                        if (node == null) {
                            throw new IllegalArgumentException("WorldGen node is required");
                        }
                        WorldGenNodeIdentity.canonical(node.getType(), true);
                        legacy |= node.getType().indexOf(':') < 0;
                    }
                }
                if (!legacy) {
                    return project;
                }
                if (!payload.has("version") || !payload.get("version").isJsonPrimitive()
                    || !payload.getAsJsonPrimitive("version").isNumber()
                    || payload.get("version").getAsBigDecimal().intValueExact() != WorldGenProject.CURRENT_VERSION) {
                    throw new IllegalArgumentException("Unsupported WorldGen Version. Upgrade The Project To Version " + WorldGenProject.CURRENT_VERSION + " And Share It Again");
                }
                WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project, true);
                if (!diagnostics.isSuccess()) {
                    String message = diagnostics.getDiagnostics().isEmpty() ? "WorldGen Compile Failed"
                        : diagnostics.getDiagnostics().getFirst().message();
                    throw new IllegalArgumentException(message);
                }
                throw new FlowResourceAdapter.BlockedNetworkResource(ReSyncResourceCatalog.WORLDGEN, project.getId(),
                    "Legacy WorldGen Node Types Require An Upgrade. Qualify Each Type Like worldgen:simplex");
            }

            @Override
            public String serialize(WorldGenProject value) {
                return WorldGenSerializer.serializeProject(value);
            }

            @Override
            public String id(WorldGenProject value) {
                return value != null ? value.getId() : "";
            }

            @Override
            public void save(WorldGenProject value) {
                storage.saveProject(value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null;
            }

            @Override
            public void save(WorldGenProject value, UUID mutationId, long expectedRevision) {
                storage.saveProject(value, mutationId, expectedRevision);
            }

            @Override
            public void save(WorldGenProject value, UUID mutationId, long expectedRevision, String expectedPayloadHash) {
                storage.saveExactProject(value, mutationId, expectedRevision, expectedPayloadHash);
            }

            @Override
            public String projectedSavePayload(String previous, String requested) {
                WorldGenProject project = WorldGenSerializer.deserializeProjectForAuthoring(requested);
                JsonObject baseline = previous == null ? new JsonObject() : JsonParser.parseString(previous).getAsJsonObject();
                JsonObject serialized = JsonParser.parseString(WorldGenSerializer.serializeProjectOwned(project)).getAsJsonObject();
                return WorldGenSerializer.mergeProjectPayload(project, baseline, serialized).toString();
            }

            @Override
            public boolean supportsAggregateCreate() {
                return supportsAuthoritativeMutationIdentity();
            }

            @Override
            @SuppressWarnings("unchecked")
            public AggregateResourceCreateStorage.Result createAggregate(ServerResourceLocator resource,
                                                                          WorldGenProject value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
                requireAuthoritativeMutationIdentity(supportsAggregateCreate());
                requireWorldGenPresentation(resource, presentation);
                Map<String, Object> requestedPayload = gson.fromJson(serialize(value), Map.class);
                String requestedHash = ResourcePayloadCodecs.json().hashPayload(requestedPayload).canonicalText();
                if (!requestedHash.equals(context.expectedPayloadHash())) {
                    throw new IllegalArgumentException("WorldGen aggregate create payload does not match the exact mutation context");
                }
                JsonAssetStore.AggregateCreateResult created = createWorldGenAggregate(storage, value, context, presentation);
                FlowResourceMutationStamp primaryStamp = mutationStamp(created.primaryStamp());
                storage.completePostCommitRecovery(resource.id(), context.exactMutationId(), primaryStamp.revision(), false);
                FlowResourceMutationStamp metadataStamp = mutationStamp(created.projectMetadataStamp());
                Map<String, Object> primaryPayload = gson.fromJson(created.canonicalPayloadJson(), Map.class);
                Map<String, Object> metadataPayload = gson.fromJson(created.canonicalProjectMetadataJson(), Map.class);
                ServerResourceLocator metadataResource = new ServerResourceLocator(resource.serverId(),
                    ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(ReSyncResourceCatalog.PROJECT_METADATA)),
                    metadataStamp.id());
                return new AggregateResourceCreateStorage.Result(
                    new AggregateResourceCreateStorage.ResourceState(resource, primaryStamp, primaryPayload),
                    new AggregateResourceCreateStorage.ResourceState(metadataResource, metadataStamp, metadataPayload));
            }

            @Override
            public void delete(String id) {
                storage.deleteProject(id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                storage.deleteProject(id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                return storage.readMutationStamp(id);
            }

            @Override
            public void completePostCommitRecovery(String id, UUID mutationId, long revision, boolean deleted) {
                storage.completePostCommitRecovery(id, mutationId, revision, deleted);
            }

            @Override
            public void validate(WorldGenProject value) {
                WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(value, storage.legacyCompatibilityEnabled());
                if (!diagnostics.isSuccess()) {
                    String message = diagnostics.getDiagnostics().isEmpty() ? "WorldGen Compile Failed" : diagnostics.getDiagnostics().getFirst().message();
                    throw new IllegalArgumentException(message);
                }
            }

            @Override
            public AuthoringValidation inspectAuthoring(WorldGenProject value) {
                WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(value, storage.legacyCompatibilityEnabled());
                String message = diagnostics.isSuccess() || diagnostics.getDiagnostics().isEmpty() ? ""
                    : diagnostics.getDiagnostics().getFirst().message();
                return new AuthoringValidation(diagnostics.isSuccess(), message, diagnostics.toMap());
            }

            @Override
            public WorldGenProject duplicate(WorldGenProject value, String targetId) {
                JsonObject payload = JsonAssetStore.logicalPayload(
                    JsonParser.parseString(WorldGenSerializer.serializeProject(value)).getAsJsonObject());
                payload.addProperty("id", targetId);
                return WorldGenSerializer.deserializeProject(payload.toString());
            }

            @Override
            public WorldGenProject reload(String id) {
                return storage.reloadProject(id, this::validate);
            }

            @Override
            public Set<String> supportedOperations() {
                return resourceOperationsWithDuplicateAndReload();
            }

            @Override
            public String authoritativeService() {
                return "WorldGenProjectStorage";
            }

            @Override
            public boolean changeEvents() {
                return true;
            }
        };
    }

    private FlowResourceAdapter<WorldRegistryEntry> worldAdapter(WorldManagementService service) {
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.WORLD);
            }

            @Override
            public WorldRegistryEntry get(String id) {
                if (id == null || id.isBlank()) {
                    return null;
                }
                return snapshot().getWorlds().stream()
                    .filter(value -> value != null && id.equalsIgnoreCase(value.getWorldName()))
                    .findFirst()
                    .map(WorldRegistryEntry::copy)
                    .orElse(null);
            }

            @Override
            public List<String> listIds() {
                return snapshot().getWorlds().stream()
                    .filter(value -> value != null && value.getWorldName() != null && !value.getWorldName().isBlank())
                    .map(WorldRegistryEntry::getWorldName)
                    .distinct()
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
            }

            @Override
            public WorldRegistryEntry deserialize(String json) {
                throw new UnsupportedOperationException("World resources are managed through WorldManagementService operations");
            }

            @Override
            public String id(WorldRegistryEntry value) {
                return value != null ? value.getWorldName() : "";
            }

            @Override
            public void save(WorldRegistryEntry value) {
                throw new UnsupportedOperationException("World resources are managed through WorldManagementService operations");
            }

            @Override
            public void delete(String id) {
                throw new UnsupportedOperationException("World resources are managed through WorldManagementService operations");
            }

            @Override
            public Set<String> supportedOperations() {
                return Set.of("discover", "query", "get");
            }

            @Override
            public String identityRules() {
                return "case_insensitive_world_name";
            }

            @Override
            public String lifecycle() {
                return "runtime_managed";
            }

            @Override
            public String authoritativeService() {
                return "WorldManagementService";
            }

            @Override
            public boolean changeEvents() {
                return true;
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }

            private WorldSnapshot snapshot() {
                WorldSnapshot snapshot = service.createSnapshot();
                return snapshot != null ? snapshot : new WorldSnapshot();
            }
        };
    }

    public boolean handle(Session session, byte packetId, ByteBuffer buffer) {
        if (packetId == ReSyncProtocolContract.MESSAGE_LOG_PACKET_REQUEST) {
            handleMessageLogRequest(session, buffer);
            return true;
        }
        for (FlowResourcePacketHandler<?> handler : handlers) {
            if (handler.handle(session, packetId, buffer)) {
                return true;
            }
        }
        return false;
    }

    private void handleMessageLogRequest(Session session, ByteBuffer buffer) {
        JsonObject payload;
        try {
            JsonObject request = readJsonObject(buffer);
            int page = intValue(request, "page", 0);
            int pageSize = intValue(request, "pageSize", 20);
            String query = stringValue(request, "query");
            String source = stringValue(request, "source");
            payload = messageLogService != null ? messageLogService.page(page, pageSize, query, source) : emptyMessageLogPage(page, pageSize, query, source);
        } catch (IllegalArgumentException exception) {
            payload = emptyMessageLogPage(0, 20, "", "");
            payload.addProperty("success", false);
            payload.addProperty("errorCode", "MESSAGE_LOG_REQUEST_INVALID");
            payload.addProperty("message", exception.getMessage());
        }
        sender.sendJsonPayload(session, ReSyncProtocolContract.MESSAGE_LOG_PACKET_RESPONSE, gson.toJson(payload), "MESSAGE_LOG_TOO_LARGE", "Message log page exceeds maximum size");
    }

    private JsonObject readJsonObject(ByteBuffer buffer) {
        if (buffer == null || !buffer.hasRemaining()) {
            return new JsonObject();
        }
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        String json = new String(bytes, StandardCharsets.UTF_8);
        if (json.isBlank()) {
            return new JsonObject();
        }
        try {
            return JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Message log request must be a JSON object", exception);
        }
    }

    private int intValue(JsonObject json, String key, int fallback) {
        if (json == null || key == null || !json.has(key) || json.get(key).isJsonNull()) {
            return fallback;
        }
        try {
            return json.get(key).getAsInt();
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Message log field must be an integer: " + key, exception);
        }
    }

    private String stringValue(JsonObject json, String key) {
        if (json == null || key == null || !json.has(key) || json.get(key).isJsonNull()) {
            return "";
        }
        try {
            return json.get(key).getAsString();
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Message log field must be text: " + key, exception);
        }
    }

    private JsonObject emptyMessageLogPage(int page, int pageSize, String query, String source) {
        JsonObject payload = new JsonObject();
        payload.addProperty("page", Math.max(0, page));
        payload.addProperty("pageSize", Math.max(1, pageSize));
        payload.addProperty("total", 0);
        payload.addProperty("query", query != null ? query : "");
        payload.addProperty("source", source != null ? source : "");
        payload.add("entries", new JsonArray());
        return payload;
    }

    private FlowResourceAdapter<GuiDefinition> guiAdapter(FlowStorage storage, FlowPacketSender sender) {
        return new FlowResourceAdapter<>() {
            @Override
            public AuthoringSchema authoringSchema() {
                return ResourceAuthoringSchemas.schema(ReSyncResourceCatalog.GUI);
            }

            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.GUI);
            }

            @Override
            public GuiDefinition get(String id) {
                return storage.getGui(id);
            }

            @Override
            public List<String> listIds() {
                return storage.listGuiIds();
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return storage.coordinatedNetworkScanAvailable();
            }

            @Override
            public GuiDefinition deserialize(String json) {
                return FlowSerializer.deserializeGui(json);
            }

            @Override
            public String serialize(GuiDefinition value) {
                return FlowSerializer.serializeGui(value);
            }

            @Override
            public String id(GuiDefinition value) {
                return value.getId();
            }

            @Override
            public void save(GuiDefinition value) {
                storage.saveGui(value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null;
            }

            @Override
            public void save(GuiDefinition value, UUID mutationId, long expectedRevision) {
                storage.saveGui(value, mutationId, expectedRevision);
            }

            @Override
            public boolean supportsAggregateCreate() {
                return supportsAuthoritativeMutationIdentity();
            }

            @Override
            public AggregateResourceCreateStorage.Result createAggregate(ServerResourceLocator resource,
                                                                          GuiDefinition value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
                requireAuthoritativeMutationIdentity(supportsAggregateCreate());
                return typedAggregateResult(resource, storage.createGui(value, context.exactMutationId(),
                    context.expectedRevision(), presentation, context.expectedPayloadHash()));
            }

            @Override
            public void delete(String id) {
                storage.deleteGui(id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                storage.deleteGui(id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                return resourceMutationStamp(storage.readResourceIdentity("gui", id), "gui", id);
            }

            @Override
            public GuiDefinition duplicate(GuiDefinition value, String targetId) {
                GuiDefinition copy = value.copy();
                copy.setId(targetId);
                return copy;
            }

            @Override
            public Set<String> supportedOperations() {
                return resourceOperationsWithDuplicateAndApply();
            }

            @Override
            public Object apply(GuiDefinition value, Object context) {
                if (!(context instanceof FlowContext flowContext) || flowContext.getPlayer() == null) {
                    throw new IllegalArgumentException("GUI application requires a player context");
                }
                GuiManager manager = GuiManager.activeManager();
                if (manager == null) {
                    throw new IllegalStateException("GUI runtime is unavailable");
                }
                manager.openGui(flowContext.getPlayer(), value);
                return value.getId().equals(manager.getOpenGuiId(flowContext.getPlayer()));
            }

            @Override
            public void sendData(Session session, GuiDefinition value) {
                sender.sendGuiData(session, value);
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendGuiList(session, ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendGuiSaveAck(session, id);
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                sender.sendGuiSaveAck(session, id, requestId);
            }

            @Override
            public void afterSave(GuiDefinition value) {
                GuiManager.refreshOpenGuis(value);
            }

            @Override
            public void afterSave(Session session, GuiDefinition value) {
                afterSave(value);
                if (session != null) {
                    GuiManager.refreshSessionGui(session, value);
                }
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }

            @Override
            public String saveAction() {
                return "saveGui";
            }

            @Override
            public String deleteAction() {
                return "deleteGui";
            }
        };
    }

    private FlowResourceAdapter<ScoreboardDefinition> scoreboardAdapter(FlowStorage storage, FlowPacketSender sender) {
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.SCOREBOARD);
            }

            @Override
            public ScoreboardDefinition get(String id) {
                return storage.getScoreboard(id);
            }

            @Override
            public List<String> listIds() {
                return storage.listScoreboardIds();
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return storage.coordinatedNetworkScanAvailable();
            }


            @Override
            public ScoreboardDefinition deserialize(String json) {
                return FlowSerializer.deserializeScoreboard(json);
            }

            @Override
            public String serialize(ScoreboardDefinition value) {
                return FlowSerializer.serializeScoreboard(value);
            }

            @Override
            public String id(ScoreboardDefinition value) {
                return value.getId();
            }

            @Override
            public void save(ScoreboardDefinition value) {
                storage.saveScoreboard(value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null;
            }

            @Override
            public void save(ScoreboardDefinition value, UUID mutationId, long expectedRevision) {
                storage.saveScoreboard(value, mutationId, expectedRevision);
            }

            @Override
            public boolean supportsAggregateCreate() {
                return supportsAuthoritativeMutationIdentity();
            }

            @Override
            public AggregateResourceCreateStorage.Result createAggregate(ServerResourceLocator resource,
                                                                          ScoreboardDefinition value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
                requireAuthoritativeMutationIdentity(supportsAggregateCreate());
                return typedAggregateResult(resource, storage.createScoreboard(value, context.exactMutationId(),
                    context.expectedRevision(), presentation, context.expectedPayloadHash()));
            }

            @Override
            public void delete(String id) {
                storage.deleteScoreboard(id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                storage.deleteScoreboard(id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                return resourceMutationStamp(storage.readResourceIdentity("scoreboard", id), "scoreboard", id);
            }

            @Override
            public ScoreboardDefinition duplicate(ScoreboardDefinition value, String targetId) {
                ScoreboardDefinition copy = gson.fromJson(gson.toJson(value), ScoreboardDefinition.class);
                copy.setId(targetId);
                return copy;
            }

            @Override
            public Set<String> supportedOperations() {
                return resourceOperationsWithDuplicateAndApply();
            }

            @Override
            public Object apply(ScoreboardDefinition value, Object context) {
                if (!(context instanceof FlowContext flowContext) || flowContext.getPlayer() == null) {
                    throw new IllegalArgumentException("Scoreboard application requires a player context");
                }
                if (value == null || !ScoreboardTemplateManager.showTemplate(flowContext.getPlayer(), value.getId(), true)) {
                    throw new IllegalStateException("Scoreboard could not be applied");
                }
                return true;
            }

            @Override
            public void sendData(Session session, ScoreboardDefinition value) {
                sender.sendScoreboardData(session, value);
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendScoreboardList(session, ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendScoreboardSaveAck(session, id);
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                sender.sendScoreboardSaveAck(session, id, requestId);
            }

            @Override
            public void afterSave(ScoreboardDefinition value) {
                ScoreboardTemplateManager.refreshActiveTemplates(storage, value.getId());
            }

            @Override
            public void afterDelete(String id) {
                ScoreboardTemplateManager.clearActiveTemplateReferences(id, true);
                String defaultId = storage.getDefaultScoreboardId();
                if (defaultId != null && defaultId.equalsIgnoreCase(id)) {
                    storage.clearDefaultScoreboard();
                }
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }
        };
    }

    private FlowResourceAdapter<TabDefinition> tabAdapter(FlowStorage storage, FlowPacketSender sender) {
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.TAB);
            }

            @Override
            public TabDefinition get(String id) {
                return storage.getTab(id);
            }

            @Override
            public List<String> listIds() {
                return storage.listTabIds();
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return storage.coordinatedNetworkScanAvailable();
            }


            @Override
            public TabDefinition deserialize(String json) {
                return FlowSerializer.deserializeTab(json);
            }

            @Override
            public String serialize(TabDefinition value) {
                return FlowSerializer.serializeTab(value);
            }

            @Override
            public String id(TabDefinition value) {
                return value.getId();
            }

            @Override
            public void save(TabDefinition value) {
                storage.saveTab(value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null;
            }

            @Override
            public void save(TabDefinition value, UUID mutationId, long expectedRevision) {
                storage.saveTab(value, mutationId, expectedRevision);
            }

            @Override
            public boolean supportsAggregateCreate() {
                return supportsAuthoritativeMutationIdentity();
            }

            @Override
            public AggregateResourceCreateStorage.Result createAggregate(ServerResourceLocator resource,
                                                                          TabDefinition value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
                requireAuthoritativeMutationIdentity(supportsAggregateCreate());
                return typedAggregateResult(resource, storage.createTab(value, context.exactMutationId(),
                    context.expectedRevision(), presentation, context.expectedPayloadHash()));
            }

            @Override
            public void delete(String id) {
                storage.deleteTab(id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                storage.deleteTab(id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                return resourceMutationStamp(storage.readResourceIdentity("tab", id), "tab", id);
            }

            @Override
            public TabDefinition duplicate(TabDefinition value, String targetId) {
                TabDefinition copy = gson.fromJson(gson.toJson(value), TabDefinition.class);
                copy.setId(targetId);
                return copy;
            }

            @Override
            public Set<String> supportedOperations() {
                return resourceOperationsWithDuplicateAndApply();
            }

            @Override
            public Object apply(TabDefinition value, Object context) {
                if (!(context instanceof FlowContext flowContext) || flowContext.getPlayer() == null) {
                    throw new IllegalArgumentException("Tab application requires a player context");
                }
                if (!TabListService.applyTemplate(flowContext.getPlayer(), value, true)) {
                    throw new IllegalStateException("Tab profile could not be applied");
                }
                return true;
            }

            @Override
            public void sendData(Session session, TabDefinition value) {
                sender.sendTabData(session, value);
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendTabList(session, ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendTabSaveAck(session, id);
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                sender.sendTabSaveAck(session, id, requestId);
            }

            @Override
            public void afterSave(TabDefinition value) {
                TabListService.refreshActiveTabs(storage, value.getId());
            }

            @Override
            public void afterDelete(String id) {
                TabListService.clearActiveTabReferences(id, true);
                String defaultId = storage.getDefaultTabId();
                if (defaultId != null && defaultId.equalsIgnoreCase(id)) {
                    storage.clearDefaultTab();
                }
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }
        };
    }

    private FlowResourceAdapter<CustomContentDefinition> customContentAdapter(FlowStorage flowStorage, CustomContentStorage storage, CustomContentService service, FlowPacketSender sender,
                                                                                ItemAttributeSchemaService attributeSchemaService) {
        CustomContentValidator validator = new CustomContentValidator();
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.CUSTOM_CONTENT);
            }

            @Override
            public CustomContentDefinition get(String id) {
                return storage.get(id);
            }

            @Override
            public List<String> listIds() {
                return storage.listIds();
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return true;
            }

            @Override
            public CustomContentDefinition deserialize(String json) {
                return storage.repairMalformedFlowIdentity(FlowSerializer.deserializeCustomContent(json));
            }

            @Override
            public String serialize(CustomContentDefinition value) {
                return FlowSerializer.serializeCustomContent(value);
            }

            @Override
            public String id(CustomContentDefinition value) {
                return value.getId();
            }

            @Override
            public void validate(CustomContentDefinition value) {
                List<String> errors = validator.validate(value);
                if (!errors.isEmpty()) {
                    throw new IllegalArgumentException(String.join("; ", errors));
                }
                List<Map<String, Object>> componentErrors = attributeSchemaService.validate(value.getMaterial(), value.getComponents());
                if (!componentErrors.isEmpty()) {
                    throw new ItemAttributeValidationException(componentErrors);
                }
            }

            @Override
            public AuthoringValidation inspectAuthoring(CustomContentDefinition value) {
                validate(value);
                try {
                    var warnings = GraphAuthoringDiagnostics.warnings(storage.validateGraph(value));
                    return new AuthoringValidation(true, "", warnings.isEmpty() ? Map.of() : Map.of("diagnostics", warnings));
                } catch (IllegalArgumentException failure) {
                    if (!(failure.getCause() instanceof CompiledGraphMetadataProvider.UnsupportedGraphException rejected)) throw failure;
                    return new AuthoringValidation(false, failure.getMessage(),
                        Map.of("diagnostics", GraphAuthoringDiagnostics.project(rejected.diagnostics())));
                }
            }

            @Override
            public void save(CustomContentDefinition value) {
                storage.save(value);
            }

            @Override
            public String serializeNetwork(CustomContentDefinition value) {
                return CustomContentTransfer.serialize(value);
            }

            @Override
            public String networkPayload(String payload) {
                return serializeNetwork(deserialize(payload));
            }

            @Override
            public void saveNetwork(CustomContentDefinition value) {
                storage.saveNetwork(value, ServerId.parseCanonicalText(flowStorage.projectMetadataResourceId()));
            }

            @Override
            public void prepareNetworkMutation(CustomContentDefinition value, long revision) {
                value.setComponents(attributeSchemaService.customComponentsForMaterial(value.getMaterial(), value.getComponents()));
                CustomContentTransfer.bind(value, ServerId.parseCanonicalText(flowStorage.projectMetadataResourceId()), revision);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null && storage.supportsAuthoritativeMutationIdentity();
            }

            @Override
            public void save(CustomContentDefinition value, UUID mutationId, long expectedRevision) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                storage.save(value, mutationId, expectedRevision);
            }

            @Override
            public void save(CustomContentDefinition value, UUID mutationId, long expectedRevision, String expectedPayloadHash) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                storage.save(value, mutationId, expectedRevision, expectedPayloadHash);
            }

            @Override
            public boolean supportsAggregateCreate() {
                return supportsAuthoritativeMutationIdentity();
            }

            @Override
            @SuppressWarnings("unchecked")
            public AggregateResourceCreateStorage.Result createAggregate(ServerResourceLocator resource,
                                                                          CustomContentDefinition value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
                requireAuthoritativeMutationIdentity(supportsAggregateCreate());
                JsonAssetStore.AggregateCreateResult created = storage.create(value, context.exactMutationId(),
                    context.expectedRevision(), presentation, context.expectedPayloadHash());
                FlowResourceMutationStamp primaryStamp = mutationStamp(created.primaryStamp());
                FlowResourceMutationStamp metadataStamp = mutationStamp(created.projectMetadataStamp());
                Map<String, Object> primaryPayload = gson.fromJson(created.canonicalPayloadJson(), Map.class);
                Map<String, Object> metadataPayload = gson.fromJson(created.canonicalProjectMetadataJson(), Map.class);
                ServerResourceLocator metadataResource = new ServerResourceLocator(resource.serverId(),
                    ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(ReSyncResourceCatalog.PROJECT_METADATA)),
                    metadataStamp.id());
                return new AggregateResourceCreateStorage.Result(
                    new AggregateResourceCreateStorage.ResourceState(resource, primaryStamp, primaryPayload),
                    new AggregateResourceCreateStorage.ResourceState(metadataResource, metadataStamp, metadataPayload));
            }

            @Override
            public void delete(String id) {
                storage.delete(id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                storage.delete(id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                return storage.readMutationStamp(id);
            }

            @Override
            public boolean matchesCommittedPayloadRecovery(CustomContentDefinition previous, CustomContentDefinition requested,
                                                           CustomContentDefinition actual) {
                return storage.matchesCommittedPayloadRecovery(previous, requested, actual);
            }

            @Override
            public CustomContentDefinition duplicate(CustomContentDefinition value, String targetId) {
                CustomContentDefinition copy = gson.fromJson(gson.toJson(value), CustomContentDefinition.class);
                copy.setId(targetId);
                return copy;
            }

            @Override
            public void sendData(Session session, CustomContentDefinition value) {
                sender.sendCustomContentData(session, value);
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendCustomContentList(session, ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendCustomContentSaveAck(session, id);
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                sender.sendCustomContentSaveAck(session, id, requestId);
            }

            @Override
            public String saveErrorCode() {
                return "CONTENT_SAVE_FAILED";
            }

            @Override
            public String deleteErrorCode() {
                return "CONTENT_DELETE_FAILED";
            }

            @Override
            public void afterSave(CustomContentDefinition value) {
                if (service != null) {
                    service.reconcileContentItems(value.getId());
                }
                refreshCustomContentCatalogs();
            }

            @Override
            public void afterDelete(String id) {
                if (service != null) {
                    service.clearContentItems(id);
                }
                refreshCustomContentCatalogs();
            }

            @Override
            public Set<String> supportedOperations() {
                return resourceOperationsWithDuplicate();
            }

            @Override
            public String authoritativeService() {
                return "CustomContentService";
            }

            @Override
            public boolean changeEvents() {
                return true;
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }
        };
    }

    private void refreshCustomContentCatalogs() {
        if (customContentCatalogRefresh != null) {
            customContentCatalogRefresh.run();
        }
    }

    private void refreshResourceCatalog(String type) {
        resourceCatalogRefresh.accept("server:resync:" + type);
    }

    private FlowResourceAdapter<String> projectMetadataAdapter(FlowStorage storage, FlowPacketSender sender) {
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(ReSyncResourceCatalog.PROJECT_METADATA);
            }

            @Override
            public boolean supportsNetworkSync() {
                return false;
            }

            @Override
            public String get(String id) {
                return storage.getProjectMetadata(id);
            }

            @Override
            public List<String> listIds() {
                return storage.listProjectMetadataIds();
            }

            @Override
            public String deserialize(String json) {
                return projectMetadataCodec(storage, json, "deserialize");
            }

            @Override
            public String serialize(String value) {
                return projectMetadataCodec(storage, value, "serialize");
            }

            @Override
            public String id(String value) {
                return storage.projectMetadataResourceId();
            }

            @Override
            public void save(String value) {
                storage.saveProjectMetadata(value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return true;
            }

            @Override
            public boolean supportsProjectResourceRename() {
                return storage != null;
            }

            @Override
            public void renameProjectResource(ServerResourceLocator resource, String displayName, UUID mutationId, long expectedRevision) {
                storage.renameProjectResource(resource, displayName, mutationId, expectedRevision);
            }

            @Override
            public void save(String value, UUID mutationId, long expectedRevision) {
                storage.saveProjectMetadata(value, mutationId, expectedRevision);
            }

            @Override
            public void delete(String id) {
                storage.deleteProjectMetadata(id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                storage.deleteProjectMetadata(id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                return resourceMutationStamp(storage.readProjectMetadataIdentity(id),
                    ReSyncResourceCatalog.PROJECT_METADATA, storage.projectMetadataResourceId());
            }

            @Override
            public MutationObservation readMutationObservation(String id) {
                FlowStorage.ProjectMetadataObservation observation = storage.readProjectMetadataObservation(id);
                if (observation == null || observation.identity() == null) {
                    return null;
                }
                FlowResourceMutationStamp stamp = resourceMutationStamp(observation.identity(),
                    ReSyncResourceCatalog.PROJECT_METADATA, storage.projectMetadataResourceId());
                return new MutationObservation(stamp, observation.projectRevision(), observation.projectHash(),
                    observation.persistenceGeneration());
            }

            @Override
            public FlowResourceMutationStamp recoverProjectMetadataLineage(UUID sourceMutationId, String sourceType,
                                                                            String sourceId, long sourceRevision,
                                                                            String sourceHash,
                                                                            long previousMetadataRevision,
                                                                            UUID previousMetadataMutationId,
                                                                            String previousMetadataHash) {
                return resourceMutationStamp(storage.recoverProjectMetadataLineage(sourceMutationId, sourceType,
                        sourceId, sourceRevision, sourceHash, previousMetadataRevision,
                        previousMetadataMutationId, previousMetadataHash),
                    ReSyncResourceCatalog.PROJECT_METADATA, storage.projectMetadataResourceId());
            }

            @Override
            public FlowResourceMutationStamp recoverUnreceiptedProjectMetadataLineage(long previousMetadataRevision,
                                                                                       UUID previousMetadataMutationId,
                                                                                       String previousMetadataHash) {
                return resourceMutationStamp(storage.recoverUnreceiptedProjectMetadataLineage(previousMetadataRevision,
                        previousMetadataMutationId, previousMetadataHash),
                    ReSyncResourceCatalog.PROJECT_METADATA, storage.projectMetadataResourceId());
            }

            @Override
            public void sendData(Session session, String value) {
                sender.sendProjectMetadataData(session, value);
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendProjectMetadataList(session, ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendProjectMetadataSaveAck(session, storage.projectMetadataResourceId());
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                sender.sendProjectMetadataSaveAck(session, storage.projectMetadataResourceId(), requestId);
            }

            @Override
            public String requestMissingMessage() {
                return "Project Metadata ID not provided";
            }

            @Override
            public String identityRules() {
                return "singleton:" + storage.projectMetadataResourceId();
            }

            @Override
            public String defaultRequestId() {
                return storage.projectMetadataResourceId();
            }

            @Override
            public String saveErrorCode() {
                return "PROJECT_METADATA_SAVE_FAILED";
            }

            @Override
            public String deleteErrorCode() {
                return "PROJECT_METADATA_DELETE_FAILED";
            }

            @Override
            public boolean changeEvents() {
                return true;
            }

            @Override
            public boolean activeRefresh() {
                return true;
            }
        };
    }

    private JsonAssetStore.AggregateCreateResult createWorldGenAggregate(WorldGenProjectStorage storage,
                                                                          WorldGenProject value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
        synchronized (storage) {
            FlowResourceMutationStamp existing = storage.readMutationStamp(value.getId());
            if (existing != null && !existing.deleted() && !context.exactMutationId().equals(existing.mutationId())) {
                throw new IllegalStateException("WorldGen aggregate create target already has durable lineage");
            }
            try {
                return storage.withCurrentCoordinator(coordinator -> {
                    Path assetsRoot = storage.getAssetsPath();
                    Path activeRoot = assetsRoot.getParent();
                    if (activeRoot == null) {
                        throw new IllegalStateException("WorldGen active asset root has no persistence scope");
                    }
                    try (JsonAssetStore<WorldGenProject> aggregateStore = new JsonAssetStore<>(
                        assetsRoot,
                        activeRoot.resolve("worldgen-projects"),
                        ReSyncResourceCatalog.WORLDGEN,
                        ReSyncResourceCatalog.defaultFolder(ReSyncResourceCatalog.WORLDGEN),
                        WorldGenSerializer::deserializeProject,
                        WorldGenSerializer::serializeProjectOwned,
                        WorldGenProject::getId,
                        null,
                        LegacyRuntimeActivationGate.runtime(activeRoot),
                        coordinator,
                        () -> true,
                        () -> () -> {
                        },
                        WorldGenSerializer::mergeProjectPayload,
                        ProjectMetadataLineage.writerIfPresent(assetsRoot, gson))) {
                        return aggregateStore.create(value, Map.of(), context.exactMutationId(),
                            context.expectedRevision(), presentation);
                    }
                });
            } catch (IOException exception) {
                throw new IllegalStateException("WorldGen aggregate create storage is unavailable", exception);
            }
        }
    }

    private void requireWorldGenPresentation(ServerResourceLocator resource, ResourcePresentationIntent presentation) {
        Objects.requireNonNull(resource, "WorldGen aggregate resource is required");
        Objects.requireNonNull(presentation, "WorldGen aggregate presentation is required");
        String fileName = AssetFileFormat.idOnlyFileName(resource.id());
        String path = presentation.path();
        if (!path.equals(fileName) && !path.endsWith('/' + fileName)) {
            throw new IllegalArgumentException("WorldGen aggregate create path must end with " + fileName);
        }
    }

    private FlowResourceAdapter<JsonObject> jsonAdapter(ReSyncJsonResourceStorage storage, String type, FlowPacketSender sender) {
        return new FlowResourceAdapter<>() {
            @Override
            public ReSyncManagedResource descriptor() {
                return ReSyncResourceCatalog.byType(type);
            }

            @Override
            public JsonObject get(String id) {
                return storage.get(type, id);
            }

            @Override
            public List<String> listIds() {
                return storage.listIds(type);
            }

            @Override
            public boolean coordinatedNetworkScan() {
                return true;
            }

            @Override
            public JsonObject deserialize(String json) {
                JsonObject value = gson.fromJson(json, JsonObject.class);
                if (ReSyncResourceCatalog.SCHEDULE_DEFINITION.equals(type)) {
                    ScheduleDefinition.from(value, id(value));
                }
                return value;
            }

            @Override
            public JsonObject deserializeNetwork(String json) {
                JsonObject value = deserialize(json);
                jsonResourceValidator.validateNetwork(type, value);
                return value;
            }

            @Override
            public String id(JsonObject value) {
                if (value == null || !value.has("id") || value.get("id").isJsonNull()) {
                    return "";
                }
                return value.get("id").getAsString();
            }

            @Override
            public void save(JsonObject value) {
                storage.save(type, value);
            }

            @Override
            public boolean supportsAuthoritativeMutationIdentity() {
                return storage != null && storage.supportsAuthoritativeMutationIdentity();
            }

            @Override
            public void save(JsonObject value, UUID mutationId, long expectedRevision) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                storage.save(type, value, mutationId, expectedRevision);
            }

            @Override
            public void save(JsonObject value, UUID mutationId, long expectedRevision, String expectedPayloadHash) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                storage.save(type, value, mutationId, expectedRevision, expectedPayloadHash);
            }

            @Override
            public boolean supportsAggregateCreate() {
                return supportsAuthoritativeMutationIdentity();
            }

            @Override
            @SuppressWarnings("unchecked")
            public AggregateResourceCreateStorage.Result createAggregate(ServerResourceLocator resource,
                                                                          JsonObject value,
                                                                          FlowResourceMutationContext context,
                                                                          ResourcePresentationIntent presentation) {
                requireAuthoritativeMutationIdentity(supportsAggregateCreate());
                JsonAssetStore.AggregateCreateResult created = storage.create(type, value,
                    context.exactMutationId(), context.expectedRevision(), presentation,
                    context.expectedPayloadHash());
                FlowResourceMutationStamp primaryStamp = mutationStamp(created.primaryStamp());
                FlowResourceMutationStamp metadataStamp = mutationStamp(created.projectMetadataStamp());
                Map<String, Object> primaryPayload = gson.fromJson(created.canonicalPayloadJson(), Map.class);
                Map<String, Object> metadataPayload = gson.fromJson(created.canonicalProjectMetadataJson(), Map.class);
                ServerResourceLocator metadataResource = new ServerResourceLocator(resource.serverId(),
                    ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of("project_metadata")), metadataStamp.id());
                return new AggregateResourceCreateStorage.Result(
                    new AggregateResourceCreateStorage.ResourceState(resource, primaryStamp, primaryPayload),
                    new AggregateResourceCreateStorage.ResourceState(metadataResource, metadataStamp, metadataPayload));
            }

            @Override
            public void validate(JsonObject value) {
                jsonResourceValidator.validate(type, value);
            }

            @Override
            public void delete(String id) {
                storage.delete(type, id);
            }

            @Override
            public void delete(String id, UUID mutationId, long expectedRevision) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                storage.delete(type, id, mutationId, expectedRevision);
            }

            @Override
            public FlowResourceMutationStamp readMutationStamp(String id) {
                requireAuthoritativeMutationIdentity(supportsAuthoritativeMutationIdentity());
                return storage.readMutationStamp(type, id);
            }

            @Override
            public boolean matchesCommittedPayloadRecovery(JsonObject previous, JsonObject requested, JsonObject actual) {
                return storage.matchesCommittedPayloadRecovery(type, previous, requested, actual);
            }

            @Override
            public void completePostCommitRecovery(String id, UUID mutationId, long revision, boolean deleted) {
                storage.completePostCommitRecovery(type, id, mutationId, revision, deleted);
            }

            @Override
            public JsonObject duplicate(JsonObject value, String targetId) {
                JsonObject copy = value.deepCopy();
                copy.addProperty("id", targetId);
                return copy;
            }

            @Override
            public Set<String> supportedOperations() {
                return ReSyncResourceCatalog.HOLOGRAM_DEFINITION.equals(type)
                    ? Set.of("discover", "query", "get", "create", "validate", "save", "update", "duplicate", "delete", "reload", "apply")
                    : resourceOperationsWithDuplicateAndReload();
            }

            @Override
            public String runtimeId(Object value) {
                return ReSyncResourceCatalog.HOLOGRAM_DEFINITION.equals(type) && value instanceof HologramDefinition definition
                    ? definition.id() : FlowResourceAdapter.super.runtimeId(value);
            }

            @Override
            public FlowOperationResult<Object> applyResult(JsonObject value, Object context) {
                return ReSyncResourceCatalog.HOLOGRAM_DEFINITION.equals(type) ? applyValue(value, context)
                    : FlowResourceAdapter.super.applyResult(value, context);
            }

            @Override
            public FlowOperationResult<Object> applyValue(Object value, Object context) {
                if (!ReSyncResourceCatalog.HOLOGRAM_DEFINITION.equals(type)) {
                    return FlowResourceAdapter.super.applyValue(value, context);
                }
                HologramDefinition requested;
                try {
                    requested = value instanceof HologramDefinition definition ? definition
                        : value instanceof JsonObject json ? HologramDefinition.from(json) : HologramDefinition.fromValue(value);
                } catch (IllegalArgumentException exception) {
                    return FlowOperationResult.failure("HOLOGRAM_DEFINITION_INVALID", exception.getMessage(), Map.of());
                }
                if (!(context instanceof FlowContext flow) || flow.getPlayer() == null) {
                    return FlowOperationResult.failure("NAMETAG_INVALID_TARGET", "Hologram application requires a player context", Map.of());
                }
                if (!Bukkit.isPrimaryThread()) {
                    return FlowOperationResult.failure("NAMETAG_WRONG_THREAD", "Hologram operations require the Bukkit primary thread", Map.of());
                }
                Hologram service = Bukkit.getServicesManager().load(Hologram.class);
                if (service == null) {
                    return FlowOperationResult.failure("NAMETAG_SERVICE_UNAVAILABLE", "Hologram service is unavailable", Map.of());
                }
                Hologram.DefinitionResult current = service.definition(requested.id());
                if (!current.successful()) {
                    return FlowOperationResult.failure("NAMETAG_" + current.failure().name(), current.detail(), Map.of());
                }
                if (!current.value().equals(requested)) {
                    return FlowOperationResult.failure("HOLOGRAM_DEFINITION_STALE", "Reload the committed Hologram Definition before applying it", Map.of());
                }
                Hologram.Result result = service.attach(flow.getPlayer(), current.value().id());
                return result.successful() ? FlowOperationResult.success(result.attached())
                    : new FlowOperationResult<>(false, null, "NAMETAG_" + result.failure().name(), result.detail(), Map.of("attached", result.attached()),
                        result.attached() ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
            }

            @Override
            public JsonObject reload(String id) {
                JsonObject value = storage.reload(type, id);
                if (value != null) {
                    refreshResourceCatalog(type);
                }
                return value;
            }

            @Override
            public void sendData(Session session, JsonObject value) {
                sender.sendJsonResourceData(session, protocolAuthority.requireFlowPackets(descriptor().typeId()).data(), gson.toJson(value), descriptor().displayName());
            }

            @Override
            public void sendList(Session session, List<String> ids) {
                sender.sendJsonResourceList(session, protocolAuthority.requireFlowPackets(descriptor().typeId()).list(), ids);
            }

            @Override
            public void sendSaveAck(Session session, String id) {
                sender.sendJsonResourceSaveAck(session, protocolAuthority.requireFlowPackets(descriptor().typeId()).saveAck(), id);
            }

            @Override
            public void sendSaveAck(Session session, String id, String requestId) {
                sender.sendJsonResourceSaveAck(session, protocolAuthority.requireFlowPackets(descriptor().typeId()).saveAck(), id, requestId);
            }

            @Override
            public void afterSave(JsonObject value) {
                refreshResourceCatalog(type);
            }

            @Override
            public void afterDelete(String id) {
                refreshResourceCatalog(type);
            }

            @Override
            public String authoritativeService() {
                return switch (type) {
                    case ReSyncResourceCatalog.RECIPE_DEFINITION -> "RecipeModule";
                    case ReSyncResourceCatalog.ADVANCEMENT_TREE -> "AdvancementModule";
                    case ReSyncResourceCatalog.DIALOG -> "DialogService";
                    case ReSyncResourceCatalog.TRADE_PROFILE -> "TradeProfileService";
                    case ReSyncResourceCatalog.NPC_DEFINITION -> "NpcService";
                    case ReSyncResourceCatalog.HOLOGRAM_DEFINITION -> "HologramService";
                    case ReSyncResourceCatalog.LOOT_TABLE -> "LootTableService";
                    case ReSyncResourceCatalog.TEXT_TEMPLATE -> "ReTextService";
                    default -> "ReSyncJsonResourceStorage:" + type;
                };
            }

            @Override
            public boolean activeRefresh() {
                return Set.of(ReSyncResourceCatalog.TRADE_PROFILE, ReSyncResourceCatalog.NPC_DEFINITION, ReSyncResourceCatalog.RECIPE_DEFINITION,
                    ReSyncResourceCatalog.ADVANCEMENT_TREE, ReSyncResourceCatalog.TEXT_TEMPLATE, ReSyncResourceCatalog.HOLOGRAM_DEFINITION).contains(type);
            }
        };
    }

    private Set<String> resourceOperationsWithDuplicate() {
        return Set.of("discover", "query", "get", "create", "validate", "save", "update", "duplicate", "delete");
    }

    private Set<String> resourceOperationsWithDuplicateAndApply() {
        return Set.of("discover", "query", "get", "create", "validate", "save", "update", "duplicate", "delete", "apply");
    }

    private Set<String> resourceOperationsWithDuplicateAndReload() {
        return Set.of("discover", "query", "get", "create", "validate", "save", "update", "duplicate", "delete", "reload");
    }

    private String projectMetadataCodec(FlowStorage storage, String value, String operation) {
        long started = TemporaryLifecycleDiagnostics.start();
        try {
            String normalized = storage.normalizeProjectMetadataPayload(value);
            TemporaryLifecycleDiagnostics.event("project_metadata_adapter_codec", started,
                TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(null,
                    ReSyncResourceCatalog.PROJECT_METADATA + ":" + storage.projectMetadataResourceId(), null, null,
                    null, null, authorityEpoch, null), "outcome", "complete", "operation", operation,
                    "inputChars", value == null ? 0 : value.length(), "outputChars", normalized.length()));
            return normalized;
        } catch (RuntimeException exception) {
            TemporaryLifecycleDiagnostics.event("project_metadata_adapter_codec", started,
                TemporaryLifecycleDiagnostics.with(TemporaryLifecycleDiagnostics.identity(null,
                    ReSyncResourceCatalog.PROJECT_METADATA + ":" + storage.projectMetadataResourceId(), null, null,
                    null, null, authorityEpoch, null), "outcome", "failed", "operation", operation,
                    "inputChars", value == null ? 0 : value.length(), "failure", exception.getClass().getSimpleName()));
            throw exception;
        }
    }

    private void requireAuthoritativeMutationIdentity(boolean supported) {
        if (!supported) {
            throw new IllegalStateException(FlowResourceAdapter.AUTHORITATIVE_MUTATION_IDENTITY_UNAVAILABLE);
        }
    }

    private static AuthorityEpoch requireExplicitAuthorityEpoch(FlowPacketSender sender) {
        if (sender == null) {
            return null;
        }
        throw new IllegalStateException("Authority epoch is required; use the bound-epoch constructor");
    }

    private FlowResourceMutationStamp graphMutationStamp(FlowStorage.GraphIdentity identity, String expectedType, String expectedId) {
        if (identity == null) {
            return null;
        }
        return mutationStamp(identity.type(), identity.id(), identity.revision(), identity.mutationId(),
            identity.payloadHash(), identity.deleted(), expectedType, expectedId);
    }

    private FlowResourceMutationStamp resourceMutationStamp(FlowStorage.ResourceIdentity identity, String expectedType,
                                                             String expectedId) {
        if (identity == null) {
            return null;
        }
        return mutationStamp(identity.type(), identity.id(), identity.revision(), identity.mutationId(),
            identity.payloadHash(), identity.deleted(), expectedType, expectedId);
    }

    @SuppressWarnings("unchecked")
    private AggregateResourceCreateStorage.Result typedAggregateResult(ServerResourceLocator resource,
                                                                        FlowStorage.TypedAggregateCreate created) {
        FlowResourceMutationStamp primaryStamp = resourceMutationStamp(created.primaryIdentity(),
            resource.resourceType().value(), resource.id());
        FlowResourceMutationStamp metadataStamp = resourceMutationStamp(created.projectMetadataIdentity(),
            ReSyncResourceCatalog.PROJECT_METADATA, created.projectMetadataIdentity().id());
        Map<String, Object> primaryPayload = gson.fromJson(created.canonicalPayloadJson(), Map.class);
        Map<String, Object> metadataPayload = gson.fromJson(created.canonicalProjectMetadataJson(), Map.class);
        ServerResourceLocator metadataResource = new ServerResourceLocator(resource.serverId(),
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(ReSyncResourceCatalog.PROJECT_METADATA)),
            metadataStamp.id());
        return new AggregateResourceCreateStorage.Result(
            new AggregateResourceCreateStorage.ResourceState(resource, primaryStamp, primaryPayload),
            new AggregateResourceCreateStorage.ResourceState(metadataResource, metadataStamp, metadataPayload));
    }

    private FlowResourceMutationStamp mutationStamp(JsonAssetStore.AssetStamp stamp) {
        Objects.requireNonNull(stamp, "Asset mutation stamp is required");
        return mutationStamp(stamp.type(), stamp.id(), stamp.revision(), stamp.mutationValue(),
            stamp.payloadHash(), stamp.deleted(), stamp.type(), stamp.id());
    }

    private FlowResourceMutationStamp mutationStamp(String type, String id, long revision, String mutationValue,
                                                     String payloadHash, boolean deleted, String expectedType,
                                                     String expectedId) {
        if (!expectedType.equals(type) || !expectedId.equals(id)) {
            throw new IllegalStateException("Resource mutation identity does not match the requested typed resource");
        }
        if (revision < 1L || mutationValue == null || mutationValue.isBlank()
            || !CANONICAL_PAYLOAD_HASH.matcher(payloadHash).matches()) {
            throw new IllegalStateException("Resource mutation identity is incomplete");
        }
        UUID mutationId;
        try {
            mutationId = UUID.fromString(mutationValue);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Resource mutation identity has an invalid mutation ID", exception);
        }
        if (!mutationId.toString().equalsIgnoreCase(mutationValue)) {
            throw new IllegalStateException("Resource mutation identity has a non-canonical mutation ID");
        }
        return new FlowResourceMutationStamp(type, id, revision, mutationId, payloadHash, deleted);
    }
}
