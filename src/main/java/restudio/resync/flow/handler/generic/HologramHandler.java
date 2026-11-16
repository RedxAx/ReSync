package restudio.resync.flow.handler.generic;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.util.Vector;
import restudio.flow.data.FlowNode;
import restudio.flow.data.FlowNpcHandle;
import restudio.flow.data.FlowOperationResult;
import restudio.flow.data.FlowTypeRef;
import restudio.resync.api.Hologram;
import restudio.resync.flow.FlowContext;
import restudio.resync.flow.handler.HandlerRegistry;
import restudio.resync.flow.handler.NodeHandler;
import restudio.resync.flow.handler.property.PropertyRegistry;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.runtime.NpcService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

public final class HologramHandler implements NodeHandler {
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    private static final ContractRef<ResourceTypeId> TYPE = ContractRef.of(OWNER, ResourceTypeId.of(HologramDefinition.TYPE));
    private static final Set<String> OPERATIONS = Set.of("apply", "remove", "get", "reference", "get_definition", "read_definition", "integrations",
        "switch_page", "next_page", "previous_page", "get_page", "page_playback", "get_object", "edit_object", "set_text", "set_item", "set_block",
        "set_transform", "set_style", "set_animation", "set_interaction", "set_visible", "reset_edits", "properties");
    private static final Map<String, String> PROPERTY_TYPES = Map.ofEntries(
        Map.entry("object", "map<string,any>"), Map.entry("text", "string"), Map.entry("item", "string"), Map.entry("block", "string"),
        Map.entry("projection", "string"), Map.entry("position", "vector"), Map.entry("rotation", "vector"), Map.entry("scale", "vector"),
        Map.entry("transform", "map<string,any>"), Map.entry("style", "map<string,any>"), Map.entry("animation", "map<string,any>"),
        Map.entry("text_animation", "map<string,any>"), Map.entry("interaction", "map<string,any>"), Map.entry("visible", "boolean"),
        Map.entry("edited", "boolean"), Map.entry("page", "string"), Map.entry("page_mode", "string"), Map.entry("page_state", "map<string,any>"),
        Map.entry("next_page", "boolean"), Map.entry("previous_page", "boolean"), Map.entry("reset_edits", "boolean"));
    private static final Set<String> READ_ONLY = Set.of("edited", "page_state");
    private static final Set<String> COMMANDS = Set.of("next_page", "previous_page", "reset_edits");
    private static final Set<String> PAGE_PROPERTIES = Set.of("page", "page_mode", "page_state", "next_page", "previous_page");
    private static final Set<String> PAGE_OPERATIONS = Set.of("switch_page", "next_page", "previous_page", "get_page", "page_playback");
    private static final Set<String> OBJECT_OPERATIONS = Set.of("get_object", "edit_object", "set_text", "set_item", "set_block", "set_transform",
        "set_style", "set_animation", "set_interaction", "set_visible", "reset_edits");
    private final Supplier<Hologram> nametags;
    private final Supplier<NpcService> npcs;
    private final ServerId serverId;

    public HologramHandler(Supplier<Hologram> nametags, Supplier<NpcService> npcs, ServerId serverId) {
        this.nametags = Objects.requireNonNull(nametags, "Hologram service supplier is required");
        this.npcs = Objects.requireNonNull(npcs, "NPC service supplier is required");
        this.serverId = Objects.requireNonNull(serverId, "Server identity is required");
    }

    public void registerTo(HandlerRegistry registry) {
        registry.register("HologramHandler", this);
        registry.register("hologram", this);
    }

    public void registerTo(HandlerRegistry registry, PropertyRegistry properties) {
        registerTo(registry);
        PROPERTY_TYPES.forEach((property, type) -> {
            List<String> actions = COMMANDS.contains(property) ? List.of("do") : READ_ONLY.contains(property) ? List.of("get", "has") : List.of("get", "has", "set");
            properties.registerDescriptor(new PropertyRegistry.PropertyDescriptor("hologram", property, FlowTypeRef.parse(type), actions,
                !COMMANDS.contains(property), !COMMANDS.contains(property) && !READ_ONLY.contains(property), false, COMMANDS.contains(property), OWNER.value()));
        });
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
        if (PAGE_OPERATIONS.contains(operation)) {
            context.setOutput(node, "instance_id", null);
            context.setOutput(node, "page_id", "");
            context.setOutput(node, "target_page_id", "");
            context.setOutput(node, "automatic", false);
            context.setOutput(node, "transitioning", false);
            context.setOutput(node, "transition_progress", 0.0);
        }
        if ("read_definition".equals(operation)) {
            context.setOutput(node, "pages", List.of());
            context.setOutput(node, "page_mode", "");
        }
        if (OBJECT_OPERATIONS.contains(operation)) {
            context.setOutput(node, "instance_id", null);
            context.setOutput(node, "object", Map.of());
            context.setOutput(node, "edited", false);
            context.setOutput(node, "applied", false);
            context.setOutput(node, "object_visible", false);
            context.setOutput(node, "section_id", "");
            context.setOutput(node, "line_id", "");
            context.setOutput(node, "text", "");
            context.setOutput(node, "item", "");
            context.setOutput(node, "block", "");
            context.setOutput(node, "projection", "");
            context.setOutput(node, "transform", Map.of());
            context.setOutput(node, "style", Map.of());
            context.setOutput(node, "animation", Map.of());
            context.setOutput(node, "text_animation", Map.of());
            context.setOutput(node, "interaction", Map.of());
        }
        if (operation.equals("properties")) {
            context.setOutput(node, "has", false);
            context.setOutput(node, "applied", false);
            PROPERTY_TYPES.keySet().forEach(property -> context.setOutput(node, property, null));
        }
        FlowOperationResult<?> result;
        try {
            if (!Bukkit.isPrimaryThread()) {
                throw failure("NAMETAG_WRONG_THREAD", "Hologram operations require the Bukkit primary thread");
            }
            result = switch (operation) {
                case "apply", "remove", "get" -> attachment(context, node, operation, service());
                case "reference", "get_definition" -> definition(context, node, operation, service());
                case "read_definition" -> readDefinition(context, node);
                case "integrations" -> integrations(context, node, service());
                case "switch_page", "next_page", "previous_page", "get_page", "page_playback" -> page(context, node, operation, service());
                case "properties" -> properties(context, node, service());
                case "get_object", "edit_object", "set_text", "set_item", "set_block", "set_transform", "set_style", "set_animation", "set_interaction", "set_visible", "reset_edits" -> object(context, node, operation, service());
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
        if (!operation.equals("properties") || Set.of("set", "do").contains(node.getHandlerConfig().getString("action", "get"))) {
            context.triggerOutput(result.success() ? "flow" : "failed");
        }
    }

    private FlowOperationResult<?> properties(FlowContext context, FlowNode node, Hologram service) {
        String property = context.getInputValue(node, "property", String.class, node.getHandlerConfig().getString("property", "object"));
        String action = context.getInputValue(node, "action", String.class, node.getHandlerConfig().getString("action", "get")).toLowerCase(Locale.ROOT);
        boolean mutation = Set.of("set", "do").contains(node.getHandlerConfig().getString("action", "get"));
        if (mutation ? !Set.of("set", "do").contains(action) : !Set.of("get", "has").contains(action)) {
            throw failure("HOLOGRAM_ACTION_INVALID", "Choose a supported action for this Hologram node");
        }
        if (!PROPERTY_TYPES.containsKey(property)) throw failure("HOLOGRAM_PROPERTY_INVALID", "Choose a supported Hologram property");
        if (COMMANDS.contains(property) ? !action.equals("do") : !Set.of("get", "has", "set").contains(action) || READ_ONLY.contains(property) && action.equals("set")) {
            throw failure("HOLOGRAM_ACTION_INVALID", "Property " + property + " does not support " + action);
        }
        Target target = pageTarget(context, node);
        String section = context.getInputValue(node, "section_id", String.class, "");
        String line = context.getInputValue(node, "line_id", String.class, "");
        if (PAGE_PROPERTIES.contains(property)) return pageProperty(context, node, service, target, property, action);
        if (property.equals("reset_edits")) {
            Hologram.EditResult changed = service.resetEdits(target.id);
            return propertyResult(context, node, service, target, property, action, changed.applied(), true, changed.applied(), changed.failure(), changed.detail());
        }
        if (section.isBlank()) throw failure("HOLOGRAM_SECTION_REQUIRED", "Connect the local section ID from the Hologram Definition");
        Hologram.ObjectResult current = service.object(target.id, section, line);
        Hologram.EditResult changed = null;
        if (action.equals("set") && current.successful()) {
            changed = service.editObject(target.id, section, line, propertyChanges(context, node, property, current.value(), line));
            current = service.object(target.id, section, line);
        }
        Hologram.Failure failure = changed != null && !changed.successful() ? changed.failure() : current.failure();
        String detail = changed != null && !changed.successful() ? changed.detail() : current.detail();
        Object value = objectProperty(current, property);
        if (failure == Hologram.Failure.NONE && value == null && !action.equals("has")) {
            throw failure("HOLOGRAM_PROPERTY_UNAVAILABLE", "Property " + property + " is not available on this section or object");
        }
        context.setOutput(node, "edited", current.edited());
        return propertyResult(context, node, service, target, property, action, value, value != null,
            changed != null && changed.applied(), failure, detail);
    }

    private FlowOperationResult<?> pageProperty(FlowContext context, FlowNode node, Hologram service, Target target, String property, String action) {
        Hologram.Result changed = null;
        if (action.equals("set")) {
            String value = context.getInputValue(node, "value", String.class, "");
            if (property.equals("page")) changed = service.switchPage(target.id, value);
            else {
                if (!Set.of("manual", "automatic").contains(value)) throw failure("HOLOGRAM_PAGE_MODE_INVALID", "Choose manual or automatic page playback");
                changed = service.pagePlayback(target.id, value.equals("automatic"));
            }
        } else if (action.equals("do")) changed = service.stepPage(target.id, property.equals("next_page") ? 1 : -1);
        Hologram.PageState page = service.pageState(target.id).orElse(null);
        Hologram.Attachment attachment = service.query(target.id).orElse(null);
        Hologram.Failure failure = changed != null ? changed.failure() : page != null ? Hologram.Failure.NONE
            : attachment == null ? Hologram.Failure.NOT_ATTACHED : attachment.failure();
        String detail = changed != null ? changed.detail() : attachment == null ? "The target has no Hologram attachment" : attachment.detail();
        if (page == null && failure == Hologram.Failure.NONE) {
            failure = Hologram.Failure.RESOURCES_PENDING;
            detail = "Hologram pages are refreshing";
        }
        Object value = page == null ? null : switch (property) {
            case "page" -> page.targetPageId();
            case "page_mode" -> page.automatic() ? "automatic" : "manual";
            case "page_state" -> Map.of("page_id", page.pageId(), "target_page_id", page.targetPageId(), "automatic", page.automatic(),
                "transitioning", page.transitioning(), "transition_progress", page.progress());
            default -> changed != null && changed.successful();
        };
        return propertyResult(context, node, service, target, property, action, value, value != null,
            changed != null && changed.successful(), failure, detail);
    }

    private FlowOperationResult<?> propertyResult(FlowContext context, FlowNode node, Hologram service, Target target, String property,
                                                  String action, Object value, boolean present, boolean applied, Hologram.Failure failure, String detail) {
        Map<String, Object> result = status(target.id, service.query(target.id).orElse(null));
        result.put("instance_id", target.id);
        result.put("section_id", context.getInputValue(node, "section_id", String.class, ""));
        result.put("line_id", context.getInputValue(node, "line_id", String.class, ""));
        result.put("applied", applied);
        result.put("failure", failure.name());
        if (action.equals("has")) result.put("has", present);
        else if (value != null) {
            result.put("value", value);
            result.put(property, value);
        }
        result.forEach((name, item) -> context.setOutput(node, name, item));
        FlowOperationResult.Effect effect = applied ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE;
        return failure == Hologram.Failure.NONE ? new FlowOperationResult<>(true, result, "", "", Map.of(), effect)
            : new FlowOperationResult<>(false, null, "HOLOGRAM_" + failure.name(), detail, result, effect);
    }

    private Object objectProperty(Hologram.ObjectResult current, String property) {
        if (current.value().isEmpty()) return null;
        if (property.equals("object")) return current.value();
        if (property.equals("edited")) return current.edited();
        if (Set.of("position", "rotation", "scale").contains(property)) {
            Object transform = current.value().get("transform");
            Object value = transform instanceof Map<?, ?> map ? map.get(property.equals("position") ? "translation" : property) : null;
            return value instanceof Map<?, ?> map && map.get("x") instanceof Number x && map.get("y") instanceof Number y && map.get("z") instanceof Number z
                ? new Vector(x.doubleValue(), y.doubleValue(), z.doubleValue()) : null;
        }
        return current.value().get(property.equals("text_animation") ? "textAnimation" : property);
    }

    private Map<String, Object> propertyChanges(FlowContext context, FlowNode node, String property, Map<String, Object> current, String line) {
        if (Set.of("text", "item", "block", "projection", "style", "text_animation").contains(property) && line.isBlank()) {
            throw failure("HOLOGRAM_LINE_REQUIRED", "Connect an object ID when editing " + property);
        }
        if (property.equals("object")) return objectValue(context.getInputValue(node, "value"), "Value");
        Map<String, Object> changes = new LinkedHashMap<>();
        if (Set.of("position", "rotation", "scale").contains(property)) {
            Object raw = context.getInputValue(node, "value");
            Vector value = raw instanceof Vector vector ? vector
                : raw instanceof Map<?, ?> map && map.get("x") instanceof Number x && map.get("y") instanceof Number y && map.get("z") instanceof Number z
                    ? new Vector(x.doubleValue(), y.doubleValue(), z.doubleValue()) : null;
            if (value == null) throw failure("HOLOGRAM_VECTOR_REQUIRED", "Connect a vector to Value");
            changes.put("transform", Map.of(property.equals("position") ? "translation" : property,
                Map.of("x", value.getX(), "y", value.getY(), "z", value.getZ())));
        } else if (Set.of("transform", "style", "animation", "text_animation", "interaction").contains(property)) {
            changes.put(property.equals("text_animation") ? "textAnimation" : property, objectValue(context.getInputValue(node, "value"), "Value"));
        } else if (property.equals("visible")) {
            Boolean value = context.getInputValue(node, "value", Boolean.class, null);
            if (value == null) throw failure("HOLOGRAM_VALUE_REQUIRED", "Connect a boolean to Value");
            changes.put("visible", value);
        } else changes.put(property, context.getInputValue(node, "value", String.class, ""));
        String projection = String.valueOf(current.getOrDefault("projection", ""));
        if (property.equals("text") && !Set.of("text_display", "entity_name").contains(projection)) {
            changes.put("projection", "text_display");
            changes.put("style", Map.of("glow", false));
        } else if (property.equals("item")) {
            if (!Set.of("item_display", "item_entity").contains(projection)) changes.put("projection", "item_display");
            changes.put("textAnimation", null);
        } else if (property.equals("block")) {
            changes.put("projection", "block_display");
            changes.put("textAnimation", null);
        } else if (property.equals("projection")) {
            if (Set.of("text_display", "entity_name").contains(changes.get("projection"))) changes.put("style", Map.of("glow", false));
            else changes.put("textAnimation", null);
        }
        return changes;
    }

    private Hologram service() {
        Hologram service = nametags.get();
        if (service == null) {
            throw failure("NAMETAG_SERVICE_UNAVAILABLE", "Hologram service is unavailable");
        }
        return service;
    }

    private FlowOperationResult<?> attachment(FlowContext context, FlowNode node, String operation, Hologram service) {
        Location location = context.getInputValue(node, "location", Location.class, null);
        Object instance = context.getInputValue(node, "instance_id");
        if (location != null && !"apply".equals(operation)) throw failure("HOLOGRAM_INVALID_TARGET", "Location is only used when placing a hologram");
        UUID instanceId = instance instanceof UUID id ? id : instance instanceof String text && !text.isBlank() ? UUID.fromString(text) : null;
        if (instanceId != null && location == null && "apply".equals(operation)) {
            throw failure("HOLOGRAM_LOCATION_REQUIRED", "Connect Location when placing a world instance");
        }
        if (instanceId != null && (context.getInputValue(node, "entity") != null || context.getInputValue(node, "npc") != null)) {
            throw failure("HOLOGRAM_TARGET_AMBIGUOUS", "Connect an instance ID or an entity target");
        }
        if (location != null && (context.getInputValue(node, "entity") != null || context.getInputValue(node, "npc") != null)) {
            throw failure("HOLOGRAM_TARGET_AMBIGUOUS", "Connect a location or an entity target");
        }
        Target target = location != null ? new Target(null, null, instanceId == null ? UUID.randomUUID() : instanceId)
            : instanceId != null ? new Target(null, null, instanceId) : target(context, node);
        Hologram.Result changed = null;
        if ("apply".equals(operation)) {
            ServerResourceLocator reference = reference(context.getInputValue(node, "nametag"));
            boolean toggle = context.getInputValue(node, "toggle", Boolean.class, false);
            if (toggle && location != null) {
                Hologram.PlacementResult result = service.togglePlacement(instanceId, location, reference.id());
                if (result.instanceId() == null) throw failure(code(result.result().failure()), result.result().detail());
                target = new Target(null, null, result.instanceId());
                changed = result.result();
            } else {
                Hologram.Attachment existing = toggle ? service.query(target.id).orElse(null) : null;
                changed = existing != null && existing.definitionId().equals(reference.id()) ? service.detach(target.id)
                    : location != null ? service.place(target.id, location, reference.id())
                    : target.entity != null ? service.attach(target.entity, reference.id()) : service.attach(target.packet, reference.id());
            }
        } else if ("remove".equals(operation)) {
            changed = service.detach(target.id);
        }
        Hologram.Attachment attachment = service.query(target.id).orElse(null);
        Hologram.Failure failure = changed != null ? changed.failure()
            : attachment != null ? attachment.failure() : Hologram.Failure.NOT_ATTACHED;
        String detail = changed != null ? changed.detail() : attachment != null ? attachment.detail() : "The target has no nametag attachment";
        Map<String, Object> status = status(target.id, attachment);
        status.put("failure", failure.name());
        status.forEach((name, value) -> context.setOutput(node, name, value));
        return failure == Hologram.Failure.NONE ? FlowOperationResult.success(status)
            : new FlowOperationResult<>(false, null, code(failure), detail, status,
                changed != null && changed.attached() ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
    }

    private FlowOperationResult<?> page(FlowContext context, FlowNode node, String operation, Hologram service) {
        Target target = pageTarget(context, node);
        Hologram.Result changed = switch (operation) {
            case "switch_page" -> service.switchPage(target.id, context.getInputValue(node, "page_id", String.class, ""));
            case "next_page" -> service.stepPage(target.id, 1);
            case "previous_page" -> service.stepPage(target.id, -1);
            case "page_playback" -> service.pagePlayback(target.id, context.getInputValue(node, "automatic", Boolean.class, true));
            default -> null;
        };
        Hologram.Attachment attachment = service.query(target.id).orElse(null);
        Hologram.PageState page = service.pageState(target.id).orElse(null);
        Hologram.Failure failure = changed != null ? changed.failure() : page != null ? Hologram.Failure.NONE
            : attachment == null ? Hologram.Failure.NOT_ATTACHED : attachment.failure();
        String detail = changed != null ? changed.detail() : attachment == null ? "The target has no hologram attachment" : attachment.detail();
        if (page == null && failure == Hologram.Failure.NONE) {
            failure = attachment == null ? Hologram.Failure.NOT_ATTACHED : Hologram.Failure.RESOURCES_PENDING;
            detail = attachment == null ? "The target has no hologram attachment" : "Hologram pages are refreshing";
        }
        Map<String, Object> value = status(target.id, attachment);
        value.put("instance_id", target.id);
        value.put("failure", failure.name());
        value.put("page_id", page == null ? "" : page.pageId());
        value.put("target_page_id", page == null ? "" : page.targetPageId());
        value.put("automatic", page != null && page.automatic());
        value.put("transitioning", page != null && page.transitioning());
        value.put("transition_progress", page == null ? 0.0 : page.progress());
        if (page != null) value.put("status", page.transitioning() ? "transitioning" : page.automatic() ? "automatic" : "manual");
        value.forEach((name, item) -> context.setOutput(node, name, item));
        return failure == Hologram.Failure.NONE ? FlowOperationResult.success(value)
            : new FlowOperationResult<>(false, null, "HOLOGRAM_" + failure.name(), detail, value,
                changed != null && changed.successful() ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
    }

    private Target pageTarget(FlowContext context, FlowNode node) {
        Object instance = context.getInputValue(node, "instance_id");
        if (instance == null || instance instanceof String text && text.isBlank()) return target(context, node);
        if (context.getInputValue(node, "entity") != null || context.getInputValue(node, "npc") != null) {
            throw failure("HOLOGRAM_TARGET_AMBIGUOUS", "Connect an instance ID or an entity target");
        }
        try {
            UUID id = instance instanceof UUID value ? value : instance instanceof String text ? UUID.fromString(text) : null;
            if (id == null) throw new IllegalArgumentException("Instance ID must be a UUID");
            return new Target(null, null, id);
        } catch (IllegalArgumentException exception) {
            throw failure("HOLOGRAM_INVALID_TARGET", "Connect the UUID of an existing hologram instance");
        }
    }

    private FlowOperationResult<?> object(FlowContext context, FlowNode node, String operation, Hologram service) {
        Target target = pageTarget(context, node);
        String section = context.getInputValue(node, "section_id", String.class, "");
        String line = context.getInputValue(node, "line_id", String.class, "");
        if (operation.equals("reset_edits")) {
            Hologram.EditResult changed = service.resetEdits(target.id);
            Map<String, Object> value = status(target.id, service.query(target.id).orElse(null));
            value.put("instance_id", target.id);
            value.put("failure", changed.failure().name());
            value.put("applied", changed.applied());
            value.forEach((name, item) -> context.setOutput(node, name, item));
            return changed.successful() ? new FlowOperationResult<>(true, value, "", "", Map.of(), changed.applied() ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE)
                : new FlowOperationResult<>(false, null, "HOLOGRAM_" + changed.failure().name(), changed.detail(), value,
                    changed.applied() ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
        }
        if (section.isBlank()) throw failure("HOLOGRAM_SECTION_REQUIRED", "Connect the local section ID from the Hologram Definition");
        Hologram.ObjectResult before = service.object(target.id, section, line);
        Hologram.ObjectResult current = before;
        Hologram.EditResult changed = null;
        if (!operation.equals("get_object") && !before.value().isEmpty()) {
            changed = service.editObject(target.id, section, line, objectChanges(context, node, operation, before.value(), line));
            current = service.object(target.id, section, line);
        }
        Map<String, Object> value = status(target.id, service.query(target.id).orElse(null));
        value.put("instance_id", target.id);
        value.put("section_id", section);
        value.put("line_id", line);
        value.put("object", current.value());
        value.put("edited", current.edited());
        value.put("applied", changed != null && changed.applied());
        value.put("object_visible", Boolean.TRUE.equals(current.value().get("visible")));
        for (String field : List.of("text", "item", "block", "projection")) value.put(field, current.value().getOrDefault(field, ""));
        for (String field : List.of("transform", "style", "animation", "interaction")) value.put(field, current.value().getOrDefault(field, Map.of()));
        value.put("text_animation", current.value().getOrDefault("textAnimation", Map.of()));
        Hologram.Failure failure = changed != null && !changed.successful() ? changed.failure() : current.failure();
        String detail = changed != null && !changed.successful() ? changed.detail() : current.detail();
        value.put("failure", failure.name());
        value.forEach((name, item) -> context.setOutput(node, name, item));
        boolean applied = changed != null && changed.applied();
        if (failure == Hologram.Failure.NONE) return new FlowOperationResult<>(true, value, "", "", Map.of(), applied ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
        return new FlowOperationResult<>(false, null, "HOLOGRAM_" + failure.name(), detail, value,
            applied ? FlowOperationResult.Effect.APPLIED : FlowOperationResult.Effect.NONE);
    }

    private Map<String, Object> objectChanges(FlowContext context, FlowNode node, String operation, Map<String, Object> current, String line) {
        Map<String, Object> changes = new LinkedHashMap<>();
        if (Set.of("set_text", "set_item", "set_block").contains(operation) && line.isBlank()) {
            throw failure("HOLOGRAM_LINE_REQUIRED", "Connect an object ID when changing text, an item or a block");
        }
        String projection = String.valueOf(current.getOrDefault("projection", ""));
        switch (operation) {
            case "edit_object" -> changes.putAll(objectInput(context, node, "changes"));
            case "set_text" -> {
                changes.put("text", context.getInputValue(node, "text", String.class, ""));
                if (!Set.of("text_display", "entity_name").contains(projection)) {
                    changes.put("projection", "text_display");
                    changes.put("style", Map.of("glow", false));
                }
            }
            case "set_item" -> {
                changes.put("item", context.getInputValue(node, "item", String.class, ""));
                if (!Set.of("item_display", "item_entity").contains(projection)) changes.put("projection", "item_display");
                changes.put("textAnimation", null);
            }
            case "set_block" -> {
                changes.put("block", context.getInputValue(node, "block", String.class, ""));
                changes.put("projection", "block_display");
                changes.put("textAnimation", null);
            }
            case "set_transform" -> {
                Map<String, Object> transform = new LinkedHashMap<>();
                for (String field : List.of("translation", "rotation", "scale")) {
                    Vector vector = context.getInputValue(node, field, Vector.class, null);
                    if (vector != null) transform.put(field, Map.of("x", vector.getX(), "y", vector.getY(), "z", vector.getZ()));
                }
                if (transform.isEmpty()) throw failure("HOLOGRAM_TRANSFORM_REQUIRED", "Connect Position, Rotation or Scale");
                changes.put("transform", transform);
            }
            case "set_style" -> changes.put("style", objectInput(context, node, "style"));
            case "set_animation" -> {
                if (context.getInputValue(node, "animation") != null) changes.put("animation", objectInput(context, node, "animation"));
                if (context.getInputValue(node, "text_animation") != null) changes.put("textAnimation", objectInput(context, node, "text_animation"));
                if (changes.isEmpty()) throw failure("HOLOGRAM_ANIMATION_REQUIRED", "Connect Animation or Text Animation");
            }
            case "set_interaction" -> changes.put("interaction", objectInput(context, node, "interaction"));
            case "set_visible" -> changes.put("visible", context.getInputValue(node, "visible", Boolean.class, true));
            default -> throw failure("HOLOGRAM_EDIT_UNAVAILABLE", "Hologram edit operation is unavailable");
        }
        return changes;
    }

    private Map<String, Object> objectInput(FlowContext context, FlowNode node, String field) {
        return objectValue(context.getInputValue(node, field), field);
    }

    private Map<String, Object> objectValue(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw failure("HOLOGRAM_OBJECT_REQUIRED", "Connect an object map to " + field);
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, entry) -> {
            if (!(key instanceof String name)) throw failure("HOLOGRAM_PROPERTY_INVALID", "Hologram property names must be text");
            result.put(name, entry);
        });
        return result;
    }

    private FlowOperationResult<?> definition(FlowContext context, FlowNode node, String operation, Hologram service) {
        ServerResourceLocator reference = reference(context.getInputValue(node, "nametag"));
        Hologram.DefinitionResult result = service.definition(reference.id());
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
        if (!(raw instanceof HologramDefinition definition)) {
            throw failure("HOLOGRAM_DEFINITION_REQUIRED", "Connect the value from Get Hologram Definition");
        }
        context.setOutput(node, "reference", locator(definition.id()));
        Map<String, Object> details = definition.value();
        context.setOutput(node, "details", details);
        context.setOutput(node, "sections", details.get("sections"));
        context.setOutput(node, "pages", details.getOrDefault("pages", List.of()));
        context.setOutput(node, "page_mode", definition.pageMode());
        context.setOutput(node, "lines", definition.sections().stream().flatMap(section -> section.lines().stream()).map(line -> line.text()).toList());
        context.setOutput(node, "enabled", definition.enabled());
        return FlowOperationResult.success(details);
    }

    private FlowOperationResult<?> integrations(FlowContext context, FlowNode node, Hologram service) {
        Hologram.Integrations integrations = service.integrations();
        Map<String, Object> value = Map.of("retext", integrations.reText(), "placeholder_api_enabled", integrations.placeholderApiEnabled(),
            "luckperms_enabled", integrations.luckPermsEnabled(), "player_context_required", true);
        value.forEach((name, available) -> context.setOutput(node, name, available));
        return FlowOperationResult.success(value);
    }

    private Map<String, Object> status(UUID targetId, Hologram.Attachment attachment) {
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
            Hologram.Target packet = service.nametagTarget(npc);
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
            throw failure("RESOURCE_REFERENCE_INVALID", "Select a typed Hologram Definition reference");
        }
        if (!serverId.equals(reference.serverId())) {
            throw failure("RESOURCE_SERVER_MISMATCH", "Hologram reference belongs to another server");
        }
        if (!OWNER.equals(reference.owner())) {
            throw failure("RESOURCE_OWNER_MISMATCH", "Hologram reference owner does not match its runtime authority");
        }
        if (!TYPE.id().equals(reference.resourceType())) {
            throw failure("RESOURCE_TYPE_MISMATCH", "Hologram reference must identify a Hologram Definition");
        }
        return reference;
    }

    private ServerResourceLocator locator(String id) {
        return new ServerResourceLocator(serverId, TYPE, id);
    }

    private static String code(Hologram.Failure failure) {
        return "NAMETAG_" + failure.name();
    }

    private static NodeFailure failure(String code, String message) {
        return new NodeFailure(code, message);
    }

    private static String message(RuntimeException exception) {
        return exception.getMessage() != null && !exception.getMessage().isBlank() ? exception.getMessage() : "Hologram operation failed";
    }

    private record Target(Entity entity, Hologram.Target packet, UUID id) {
    }

    private static final class NodeFailure extends RuntimeException {
        private final String code;

        private NodeFailure(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
