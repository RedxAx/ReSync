package restudio.resync.flow.handler.generic;

import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import restudio.flow.data.FlowNode;
import restudio.flow.data.FlowNpcHandle;
import restudio.flow.data.FlowOperationResult;
import restudio.resync.api.Nametag;
import restudio.resync.flow.FlowContext;
import restudio.resync.flow.handler.HandlerRegistry;
import restudio.resync.flow.handler.NodeHandler;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.nametag.NametagDefinition;
import restudio.resync.runtime.NpcService;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

public final class NametagHandler implements NodeHandler {
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    private static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(OWNER, ResourceTypeId.of(NametagDefinition.TYPE));
    private static final Set<String> OPERATIONS = Set.of("apply", "remove", "get", "reference", "get_definition", "read_definition", "integrations");
    private final Supplier<Nametag> nametags;
    private final Supplier<NpcService> npcs;
    private final ServerId serverId;

    public NametagHandler(Supplier<Nametag> nametags, Supplier<NpcService> npcs, ServerId serverId) {
        this.nametags = Objects.requireNonNull(nametags, "Nametag service supplier is required");
        this.npcs = Objects.requireNonNull(npcs, "NPC service supplier is required");
        this.serverId = Objects.requireNonNull(serverId, "Server identity is required");
    }

    public void registerTo(HandlerRegistry registry) {
        registry.register("NametagHandler", this);
    }

    @Override
    public Set<String> getSupportedOperations() {
        return OPERATIONS;
    }

    @Override
    public void execute(FlowContext context, FlowNode node) {
        String operation = node.getHandlerConfig().getString("operation", "");
        if (!OPERATIONS.contains(operation)) {
            throw new IllegalArgumentException("Unknown nametag operation: " + operation);
        }
        context.setOutput(node, "reference", null);
        context.setOutput(node, "value", null);
        context.setOutput(node, "status", "unavailable");
        context.setOutput(node, "attached", false);
        context.setOutput(node, "visible", false);
        context.setOutput(node, "native_name_suppressed", false);
        context.setOutput(node, "failure", null);
        FlowOperationResult<?> result;
        try {
            if (!Bukkit.isPrimaryThread()) {
                throw failure("NAMETAG_WRONG_THREAD", "Nametag operations require the Bukkit primary thread");
            }
            result = switch (operation) {
                case "apply", "remove", "get" -> attachment(context, node, operation, service());
                case "reference", "get_definition" -> definition(context, node, operation, service());
                case "read_definition" -> readDefinition(context, node);
                case "integrations" -> integrations(context, node, service());
                default -> throw new IllegalStateException("Unknown nametag operation");
            };
        } catch (NodeFailure failure) {
            result = FlowOperationResult.failure(failure.code, failure.getMessage(), Map.of());
        } catch (RuntimeException failure) {
            result = FlowOperationResult.failure("NAMETAG_OPERATION_FAILED", message(failure), Map.of());
        }
        context.setOutput(node, "result", result);
        context.setOutput(node, "success", result.success());
        context.setOutput(node, "error_code", result.errorCode());
        context.setOutput(node, "message", result.message());
        if (!result.success() && context.getOutput(node, "failure") == null) {
            context.setOutput(node, "failure", result.errorCode());
        }
        context.triggerOutput(result.success() ? "flow" : "failed");
    }

    private Nametag service() {
        Nametag service = nametags.get();
        if (service == null) {
            throw failure("NAMETAG_SERVICE_UNAVAILABLE", "Nametag service is unavailable");
        }
        return service;
    }

    private FlowOperationResult<?> attachment(FlowContext context, FlowNode node, String operation, Nametag service) {
        Target target = target(context, node);
        Nametag.Result changed = null;
        if ("apply".equals(operation)) {
            ServerResourceLocator reference = reference(context.getInputValue(node, "nametag"));
            changed = target.entity != null ? service.attach(target.entity, reference.id()) : service.attach(target.packet, reference.id());
        } else if ("remove".equals(operation)) {
            changed = service.detach(target.id);
        }
        Nametag.Attachment attachment = service.query(target.id).orElse(null);
        Nametag.Failure failure = changed != null ? changed.failure()
            : attachment != null ? attachment.failure() : Nametag.Failure.NOT_ATTACHED;
        String detail = changed != null ? changed.detail() : attachment != null ? attachment.detail() : "The target has no nametag attachment";
        Map<String, Object> status = status(target.id, attachment);
        status.put("failure", failure.name());
        status.forEach((name, value) -> context.setOutput(node, name, value));
        return failure == Nametag.Failure.NONE ? FlowOperationResult.success(status)
            : new FlowOperationResult<>(false, null, code(failure), detail, status,
                changed != null && changed.attached() ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
    }

    private FlowOperationResult<?> definition(FlowContext context, FlowNode node, String operation, Nametag service) {
        ServerResourceLocator reference = reference(context.getInputValue(node, "nametag"));
        Nametag.DefinitionResult result = service.definition(reference.id());
        if (!result.successful()) {
            return FlowOperationResult.failure(code(result.failure()), result.detail(), Map.of("reference", reference));
        }
        context.setOutput(node, "reference", reference);
        if ("reference".equals(operation)) {
            return FlowOperationResult.success(reference);
        }
        context.setOutput(node, "value", result.value());
        return FlowOperationResult.success(result.value());
    }

    private FlowOperationResult<?> readDefinition(FlowContext context, FlowNode node) {
        Object raw = context.getInputValue(node, "value");
        if (!(raw instanceof NametagDefinition definition)) {
            throw failure("NAMETAG_DEFINITION_REQUIRED", "Connect the value from Get Nametag Definition");
        }
        context.setOutput(node, "reference", locator(definition.id()));
        context.setOutput(node, "details", definition.value());
        context.setOutput(node, "lines", definition.lines());
        context.setOutput(node, "enabled", definition.enabled());
        return FlowOperationResult.success(definition.value());
    }

    private FlowOperationResult<?> integrations(FlowContext context, FlowNode node, Nametag service) {
        Nametag.Integrations integrations = service.integrations();
        Map<String, Object> value = Map.of("retext", integrations.reText(), "placeholder_api_enabled", integrations.placeholderApiEnabled(),
            "luckperms_enabled", integrations.luckPermsEnabled(), "player_context_required", true);
        value.forEach((name, available) -> context.setOutput(node, name, available));
        return FlowOperationResult.success(value);
    }

    private Map<String, Object> status(UUID targetId, Nametag.Attachment attachment) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("target_id", targetId);
        status.put("status", attachment == null ? "not_attached" : attachment.visible() ? "visible" : "suspended");
        status.put("attached", attachment != null);
        if (attachment != null) {
            status.put("reference", locator(attachment.definitionId()));
        }
        status.put("visible", attachment != null && attachment.visible());
        status.put("native_name_suppressed", attachment != null && attachment.nativeNameSuppressed());
        status.put("failure", attachment == null ? "NOT_ATTACHED" : attachment.failure().name());
        return status;
    }

    private Target target(FlowContext context, FlowNode node) {
        Entity entity = context.getInputValue(node, "entity", Entity.class, null);
        FlowNpcHandle npc = context.getInputValue(node, "npc", FlowNpcHandle.class, null);
        if (entity != null && npc != null) {
            throw failure("NAMETAG_TARGET_AMBIGUOUS", "Connect either an Entity or an NPC handle");
        }
        if (npc == null) {
            entity = entity != null ? entity : context.getPlayer();
            if (entity == null || !entity.isValid() || entity.isDead()) {
                throw failure("NAMETAG_INVALID_TARGET", "Connect a live Entity, Player or NPC handle");
            }
            return new Target(entity, null, entity.getUniqueId());
        }
        NpcService service = npcs.get();
        if (service == null) {
            throw failure("NPC_SERVICE_UNAVAILABLE", "NPC service is unavailable");
        }
        FlowNpcHandle current = service.handle(npc.definitionId());
        if (current == null || !current.active()) {
            throw failure("NPC_NOT_ACTIVE", "NPC is not active");
        }
        if (!npc.active() || npc.instanceUuid().isBlank() || !npc.instanceUuid().equals(current.instanceUuid())
            || npc.packetBacked() != current.packetBacked() || !npc.entityUuid().equals(current.entityUuid())) {
            throw failure("NPC_HANDLE_STALE", "NPC handle no longer identifies the active instance");
        }
        if (npc.packetBacked()) {
            Nametag.Target packet = service.nametagTarget(npc);
            if (packet == null) {
                throw failure("NAMETAG_TARGET_UNAVAILABLE", "NPC nametag target is unavailable");
            }
            return new Target(null, packet, packet.id());
        }
        entity = service.entity(npc.definitionId());
        if (entity == null || !entity.getUniqueId().toString().equals(npc.entityUuid())) {
            throw failure("NPC_HANDLE_STALE", "NPC handle no longer identifies the active entity");
        }
        return new Target(entity, null, entity.getUniqueId());
    }

    private ServerResourceLocator reference(Object value) {
        if (!(value instanceof ServerResourceLocator reference)) {
            throw failure("RESOURCE_REFERENCE_INVALID", "Select a typed Nametag Definition reference");
        }
        if (!serverId.equals(reference.serverId())) {
            throw failure("RESOURCE_SERVER_MISMATCH", "Nametag reference belongs to another server");
        }
        if (!OWNER.equals(reference.owner())) {
            throw failure("RESOURCE_OWNER_MISMATCH", "Nametag reference owner does not match its runtime authority");
        }
        if (!TYPE.id().equals(reference.resourceType())) {
            throw failure("RESOURCE_TYPE_MISMATCH", "Nametag reference must identify a Nametag Definition");
        }
        return reference;
    }

    private ServerResourceLocator locator(String id) {
        return new ServerResourceLocator(serverId, TYPE, id);
    }

    private static String code(Nametag.Failure failure) {
        return "NAMETAG_" + failure.name();
    }

    private static NodeFailure failure(String code, String message) {
        return new NodeFailure(code, message);
    }

    private static String message(RuntimeException exception) {
        return exception.getMessage() != null && !exception.getMessage().isBlank() ? exception.getMessage() : "Nametag operation failed";
    }

    private record Target(Entity entity, Nametag.Target packet, UUID id) {
    }

    private static final class NodeFailure extends RuntimeException {
        private final String code;

        private NodeFailure(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
