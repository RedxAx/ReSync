package restudio.resync.flow.handler.generic;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.flow.data.FlowGraph;
import restudio.flow.data.FlowNode;
import restudio.flow.data.FlowOperationResult;
import restudio.resync.flow.FlowContext;
import restudio.resync.flow.FlowExecutor;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.CompiledTriggerExecution;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.FunctionCallSupport;
import restudio.resync.flow.handler.FlowHandlerException;
import restudio.resync.flow.handler.HandlerRegistry;
import restudio.resync.flow.handler.NodeHandler;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.CorrelationId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

public final class ResourceValueHandler implements NodeHandler {
    private static final Gson GSON = new Gson();
    private final ServerId serverId;
    private final Supplier<CompiledTriggerExecution> compiled;
    private final Map<String, BiConsumer<FlowContext, FlowNode>> operations = new LinkedHashMap<>();

    public ResourceValueHandler() {
        this(null, null);
    }

    public ResourceValueHandler(FlowStorage storage, ServerId serverId) {
        this(storage, serverId, () -> null);
    }

    public ResourceValueHandler(FlowStorage storage, ServerId serverId, Supplier<CompiledTriggerExecution> compiled) {
        this.serverId = serverId;
        this.compiled = Objects.requireNonNull(compiled, "Compiled Graph Execution Source Is Required");
        operations.put("run_graph", this::runGraph);
        operations.put("run_graph_id", this::runGraphId);
        operations.put("call_function", this::callFunction);
        operations.put("motd_details", this::motdDetails);
        operations.put("resource_details", this::resourceDetails);
    }

    public void registerTo(HandlerRegistry registry) {
        registry.register("ResourceValueHandler", this);
    }

    @Override
    public Set<String> getSupportedOperations() {
        return Set.copyOf(operations.keySet());
    }

    @Override
    public void execute(FlowContext ctx, FlowNode node) {
        String operation = node.getHandlerConfig().getString("operation", "");
        BiConsumer<FlowContext, FlowNode> action = operations.get(operation);
        if (action == null) {
            throw new IllegalArgumentException("Unknown resource value operation: " + operation);
        }
        action.accept(ctx, node);
        ctx.triggerOutput("flow");
    }

    private void runGraph(FlowContext ctx, FlowNode node) {
        FlowGraph graph = ctx.getInputValue(node, "value", FlowGraph.class, null);
        if (graph == null) {
            throw new FlowHandlerException("GRAPH_VALUE_REQUIRED", "Flow or command value is required",
                "Connect the matching Get Flow or Get Command value");
        }
        executeGraph(ctx, node, new ServerResourceLocator(serverId,
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(graph.getResourceType())), graph.getId()));
    }

    private void runGraphId(FlowContext ctx, FlowNode node) {
        String inputPin = node.getHandlerConfig().getString("resource_pin", "resource");
        String expectedType = node.getHandlerConfig().getString("resource_type", "");
        ServerResourceLocator locator = requireGraphLocator(ctx.getInputValue(node, inputPin), serverId, expectedType);
        executeGraph(ctx, node, locator);
    }

    static ServerResourceLocator requireGraphLocator(Object value, ServerId serverId, String expectedType) {
        if (!(value instanceof ServerResourceLocator locator)) {
            throw new IllegalArgumentException("Flow or command reference must contain server, type, and ID");
        }
        if (serverId == null || !serverId.equals(locator.serverId())) {
            throw new IllegalArgumentException("Flow or command reference server does not match this server");
        }
        if (!OwnerId.of("restudio.resync").equals(locator.owner())) {
            throw new IllegalArgumentException("Flow or command reference owner must be restudio.resync");
        }
        if (!Set.of("flow", "command").contains(expectedType) || !expectedType.equals(locator.resourceType().value())) {
            throw new IllegalArgumentException("Flow or command reference type does not match " + expectedType);
        }
        if (locator.id().isBlank()) {
            throw new IllegalArgumentException("Flow or command reference ID is required");
        }
        return locator;
    }

    private void executeGraph(FlowContext ctx, FlowNode node, ServerResourceLocator locator) {
        CompiledTriggerExecution owner = compiled.get();
        if (owner == null) throw new FlowHandlerException("GRAPH_RUNTIME_UNAVAILABLE", "Compiled graph execution is unavailable",
            "Restore the compiled graph runtime");
        if (ctx.getInvocationId() == null || ctx.getCompiledRuntimeContext() == null || ctx.getRuntimePrincipal() == null) {
            throw new FlowHandlerException("GRAPH_CONTEXT_REQUIRED", "Compiled parent execution context is required",
                "Run the calling graph through the compiled runtime");
        }
        CoreGraphStorageBoundary.Decoded source = owner.source(locator.resourceType().value(), locator.id())
            .orElseThrow(() -> new FlowHandlerException("GRAPH_NOT_FOUND", "Flow or command not found: " + locator.id(),
                "Select an existing Flow or command"));
        if (!locator.equals(source.graphDocument().resource())) throw new FlowHandlerException("GRAPH_IDENTITY_CHANGED",
            "The selected graph identity changed", "Select the Flow or command again");
        CorrelationId invocation = CorrelationId.deterministic(ctx.getInvocationId().value(),
            "resource-graph", ctx.getInvocationKey() + "|" + ctx.resolveNodeId(node) + "|" + locator.canonicalText());
        CompletableFuture<Void> execution = owner.executeChildSource(source, ctx, invocation);
        ctx.awaitBeforeContinuation(execution.thenRun(() ->
            ctx.setOutput(node, "result", FlowOperationResult.success(locator))));
    }

    private void callFunction(FlowContext ctx, FlowNode node) {
        FlowGraph function = ctx.getInputValue(node, "value", FlowGraph.class, null);
        if (function == null || !function.isFunction()) {
            throw new FlowHandlerException("FUNCTION_VALUE_REQUIRED", "Function value is required",
                "Connect the Value output from Get Function");
        }
        Map<String, Object> arguments = FunctionCallSupport.normalizeArguments(function,
            ctx.getInputValue(node, "arguments", Object.class, null));
        FlowExecutor executor = requireExecutor(ctx);
        Map<String, Object> variables = new LinkedHashMap<>(ctx.getRuntime().getEventVariables());
        FlowExecutor.FunctionInvocationContext invocation = functionInvocationContext(ctx, node, function, executor, variables);
        CompletableFuture<Map<String, Object>> execution = invocation == null
            ? executor.executeFunction(function, ctx.getPlayer(), ctx.getEvent(), arguments, variables)
            : executor.executeFunction(function, ctx.getPlayer(), ctx.getEvent(), arguments, variables, invocation);
        ctx.awaitBeforeContinuation(execution.thenAccept(results -> {
            ctx.setOutput(node, "results", results);
            ctx.setOutput(node, "result", FlowOperationResult.success(results));
        }));
    }

    private FlowExecutor.FunctionInvocationContext functionInvocationContext(FlowContext ctx, FlowNode node,
                                                                              FlowGraph function, FlowExecutor executor,
                                                                              Map<String, Object> variables) {
        String nodeId = ctx.resolveNodeId(node);
        String identity = "resource-value|" + (ctx.getInvocationKey() == null ? "" : ctx.getInvocationKey())
            + "|" + (nodeId == null ? node.getType() : nodeId) + "|" + function.getId();
        if (ctx.getRuntimePrincipal() != null && ctx.getInvocationId() != null) {
            return new FlowExecutor.FunctionInvocationContext(ctx.getRuntimePrincipal(), ctx.getInvocationId(),
                ctx.getCompiledRuntimeContext(), ctx.getRequestedDeadlineMillis()).child(identity);
        }
        return executor.defaultFunctionInvocationContext(ctx.getPlayer(), ctx.getEvent(), variables);
    }

    private void motdDetails(FlowContext ctx, FlowNode node) {
        JsonObject profile = ctx.getInputValue(node, "profile", JsonObject.class, null);
        if (profile == null) {
            throw new FlowHandlerException("MOTD_PROFILE_REQUIRED", "MOTD profile is required",
                "Connect the Value output from Get MOTD Profile");
        }
        ctx.setOutput(node, "id", text(profile, "id"));
        ctx.setOutput(node, "line_1", text(profile, "line1"));
        ctx.setOutput(node, "line_2", text(profile, "line2"));
        ctx.setOutput(node, "priority", number(profile, "priority"));
        ctx.setOutput(node, "online_players", number(profile, "onlinePlayers"));
        ctx.setOutput(node, "max_players", number(profile, "maxPlayers"));
    }

    private void resourceDetails(FlowContext ctx, FlowNode node) {
        Object value = ctx.getInputValue(node, "value", Object.class, null);
        if (value == null) {
            throw new FlowHandlerException("RESOURCE_VALUE_REQUIRED", "Loaded value is required",
                "Connect the matching Get node");
        }
        JsonElement serialized = value instanceof JsonElement json ? json.deepCopy() : GSON.toJsonTree(value);
        JsonObject details;
        if (serialized.isJsonObject()) {
            details = serialized.getAsJsonObject();
        } else {
            details = new JsonObject();
            details.add("value", serialized);
        }
        ctx.setOutput(node, "id", resourceId(details));
        ctx.setOutput(node, "details", structuredValue(details));
    }

    private FlowExecutor requireExecutor(FlowContext ctx) {
        FlowExecutor executor = ctx.getExecutor();
        if (executor == null) {
            throw new FlowHandlerException("FLOW_EXECUTOR_UNAVAILABLE", "Flow executor is unavailable",
                "Reload the Flow runtime and retry");
        }
        return executor;
    }

    private String text(JsonObject value, String key) {
        return value.has(key) && !value.get(key).isJsonNull() ? value.get(key).getAsString() : "";
    }

    private double number(JsonObject value, String key) {
        return value.has(key) && !value.get(key).isJsonNull() ? value.get(key).getAsDouble() : 0;
    }

    private String resourceId(JsonObject value) {
        for (String key : List.of("id", "name", "key", "worldName")) {
            if (value.has(key) && value.get(key).isJsonPrimitive()) {
                return value.get(key).getAsString();
            }
        }
        return "";
    }

    private Object structuredValue(JsonElement value) {
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (value.isJsonObject()) {
            Map<String, Object> fields = new LinkedHashMap<>();
            value.getAsJsonObject().entrySet().forEach(entry -> fields.put(entry.getKey(), structuredValue(entry.getValue())));
            return fields;
        }
        if (value.isJsonArray()) {
            return value.getAsJsonArray().asList().stream().map(this::structuredValue).toList();
        }
        if (value.getAsJsonPrimitive().isBoolean()) {
            return value.getAsBoolean();
        }
        if (value.getAsJsonPrimitive().isNumber()) {
            return value.getAsNumber();
        }
        return value.getAsString();
    }
}
