package restudio.resync.flow.diagnostics;

import restudio.flow.data.FlowConnection;
import restudio.flow.data.FlowGraph;
import restudio.flow.data.FlowNode;
import restudio.resync.flow.FlowRuntime;
import restudio.resync.flow.graph.CompiledExecutionPlan;
import restudio.resync.flow.graph.CompiledExecutionRunner;
import restudio.resync.flow.graph.CompiledExecutionStep;
import restudio.resync.flow.graph.GraphConnection;
import restudio.resync.flow.identity.CorrelationId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.runtime.CompiledRuntimeContext;
import restudio.resync.flow.runtime.RuntimeCancellationToken;
import restudio.resync.flow.runtime.RuntimeResult;
import restudio.resync.flow.type.TypedValue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

public class FlowDebugService implements CompiledExecutionRunner.Observer, AutoCloseable {
    private static final long AUTO_RESUME_SECONDS = 60L;
    private final FlowTraceService traceService;
    private final BiPredicate<CompiledRuntimeContext, CorrelationId> liveEvent;
    private final Map<String, FlowDebugSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> breakpointsByGraph = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "ReSyncFlow-Debugger");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean enabled;
    private volatile boolean pauseAll;

    public FlowDebugService(FlowTraceService traceService) {
        this(traceService, (context, invocation) -> false);
    }

    public FlowDebugService(FlowTraceService traceService, BiPredicate<CompiledRuntimeContext, CorrelationId> liveEvent) {
        this.traceService = traceService;
        this.liveEvent = liveEvent;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public CompletionStage<Void> before(CompiledExecutionPlan plan, CorrelationId invocation, CompiledExecutionStep step,
                                        Map<PinId, TypedValue> inputs, RuntimeCancellationToken cancellation,
                                        CompiledRuntimeContext runtimeContext) {
        if (!enabled) {
            return CompletableFuture.completedFuture(null);
        }
        String id = invocation.canonicalText();
        FlowDebugSession session = sessions.computeIfAbsent(id, ignored -> new FlowDebugSession(id, plan.graph().id(),
            id, plan.graph().resourceType().canonicalText(), plan.graphRevision(), cancellation::cancel));
        String nodeId = step.nodeId().canonicalText();
        CompletableFuture<Void> gate = enter(session, session.getGraphId(), nodeId,
            step.definition().canonicalText(), 0, summarize(inputs), liveEvent.test(runtimeContext, invocation));
        if (!gate.isDone()) {
            var registration = cancellation.onCancel(() -> completePause(session, "cancelled", "Run Cancelled"));
            gate.whenComplete((ignored, failure) -> registration.close());
        }
        return gate;
    }

    @Override
    public void after(CompiledExecutionPlan plan, CorrelationId invocation, CompiledExecutionStep step, RuntimeResult result) {
        FlowDebugSession session = sessions.get(invocation.canonicalText());
        if (!enabled || session == null) {
            return;
        }
        FlowTraceRecord record = baseRecord(session, session.getGraphId(), step.definition().canonicalText(),
            step.nodeId().canonicalText(), 0, "nodeExited", result.successful() ? "success" : "failure", "");
        record.setOutputSummary(summarize(result.outputs()));
        if (result.failure() != null) {
            record.setErrorCode(result.failure().diagnostic().code());
            record.setErrorText(result.failure().diagnostic().message());
            record.setRemediation(result.failure().diagnostic().remediation());
        }
        trace(record);
    }

    @Override
    public void traversed(CompiledExecutionPlan plan, CorrelationId invocation, GraphConnection connection) {
        FlowDebugSession session = sessions.get(invocation.canonicalText());
        if (!enabled || session == null) {
            return;
        }
        FlowTraceRecord record = baseRecord(session, session.getGraphId(), "", "", 0, "connection", "running", "");
        record.setSourceNodeId(connection.source().nodeId().canonicalText());
        record.setSourcePin(connection.source().pinId().canonicalText());
        record.setTargetNodeId(connection.target().nodeId().canonicalText());
        record.setTargetPin(connection.target().pinId().canonicalText());
        trace(record);
    }

    @Override
    public void finished(CompiledExecutionPlan plan, CorrelationId invocation, Throwable failure) {
        FlowDebugSession session = sessions.remove(invocation.canonicalText());
        if (session != null) {
            session.setStatus(session.isStopRequested() ? "stopped" : failure == null ? "completed" : "failed");
            emitSession(session, "runFinished", failure == null ? session.getStatus() : clipped(failure.getMessage()));
        }
    }

    @Override
    public void close() {
        for (FlowDebugSession session : sessions.values()) {
            stop(session.getSessionId());
        }
        setEnabled(false);
        scheduler.shutdownNow();
        sessions.clear();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (traceService != null) {
            traceService.setEnabled(enabled);
        }
        if (!enabled) {
            pauseAll = false;
            for (FlowDebugSession session : sessions.values()) {
                resume(session.getSessionId(), "Disabled", "");
            }
        }
        emitState("state", enabled ? "Enabled" : "Disabled");
    }

    public void setBreakpoints(String graphId, Set<String> nodeIds) {
        setBreakpoints("", graphId, nodeIds);
    }

    public void setBreakpoints(String resourceType, String graphId, Set<String> nodeIds) {
        if (graphId == null || graphId.isBlank()) {
            return;
        }
        String key = graphKey(resourceType, graphId);
        if (nodeIds == null || nodeIds.isEmpty()) {
            breakpointsByGraph.remove(key);
        } else {
            breakpointsByGraph.put(key, Set.copyOf(nodeIds));
        }
        emitState("breakpoints", graphId);
    }

    public Set<String> getBreakpoints(String graphId) {
        return Set.copyOf(breakpointsByGraph.getOrDefault(graphId, Set.of()));
    }

    public void pauseAll() {
        pauseAll = true;
        emitState("state", "Pause Requested");
    }

    public void resume(String sessionId, String reason, String nextStepMode) {
        FlowDebugSession session = sessions.get(sessionId);
        if (session == null) {
            return;
        }
        session.setStepMode(nextStepMode);
        session.setStepDepth(session.getCurrentDepth());
        completePause(session, "resumed", reason != null ? reason : "Resumed");
    }

    public void resumeAll(String reason) {
        pauseAll = false;
        for (FlowDebugSession session : sessions.values()) {
            resume(session.getSessionId(), reason, "");
        }
    }

    public void stop(String sessionId) {
        FlowDebugSession session = sessions.get(sessionId);
        if (session == null) {
            return;
        }
        session.setStopRequested(true);
        session.cancel();
        completePause(session, "stopped", "Stopped");
    }

    public void clear() {
        if (traceService != null) {
            traceService.clear();
        }
        emitState("cleared", "");
    }

    public CompletableFuture<Void> beforeNode(FlowRuntime runtime, FlowGraph graph, FlowNode node, String nodeId, int depth, String inputSummary) {
        if (!enabled || runtime == null || graph == null || nodeId == null) {
            return CompletableFuture.completedFuture(null);
        }

        return enter(sessionFor(runtime, graph), graph.getId(), nodeId, node != null ? node.getType() : "",
            depth, inputSummary, false);
    }

    private CompletableFuture<Void> enter(FlowDebugSession session, String graphId, String nodeId, String nodeType,
                                          int depth, String inputSummary, boolean live) {
        session.setCurrentGraphId(graphId);
        session.setCurrentNodeId(nodeId);
        session.setCurrentNodeType(nodeType);
        session.setCurrentDepth(depth);
        session.setStatus("running");
        FlowTraceRecord entered = baseRecord(session, graphId, nodeType, nodeId, depth, "nodeEntered", "running", "");
        entered.setInputSummary(inputSummary);
        trace(entered);

        if (session.isStopRequested()) {
            return CompletableFuture.failedFuture(new FlowDebugStoppedException(nodeId));
        }

        CompletableFuture<Void> pause = new CompletableFuture<>();
        synchronized (session) {
            String reason = pauseReason(session, graphId, nodeId, depth);
            if (!enabled || reason.isBlank()) {
                return CompletableFuture.completedFuture(null);
            }
            if (live) {
                emitSession(session, "breakpointSkipped", "The Minecraft Event Must Finish Synchronously");
                return CompletableFuture.completedFuture(null);
            }
            session.setPauseFuture(pause);
            session.setStatus("paused");
            session.setReason(reason);
            session.setAutoResumeTask(scheduler.schedule(() -> completePause(session, "autoResumed", "Auto Resumed"),
                AUTO_RESUME_SECONDS, TimeUnit.SECONDS));
            emitSession(session, "paused", reason);
        }
        return pause.thenCompose(ignored -> session.isStopRequested() ? CompletableFuture.failedFuture(new FlowDebugStoppedException(nodeId)) : CompletableFuture.completedFuture(null));
    }

    public void afterNode(FlowRuntime runtime, FlowGraph graph, FlowNode node, String nodeId, int depth, String status, String reason, String inputSummary, String outputSummary) {
        if (!enabled || runtime == null || graph == null || nodeId == null) {
            return;
        }
        FlowDebugSession session = sessionFor(runtime, graph);
        emitNode(session, graph, node, nodeId, depth, "nodeExited", status, reason, inputSummary, outputSummary);
    }

    public void connectionTraversed(FlowRuntime runtime, FlowGraph graph, FlowConnection connection, int depth) {
        if (!enabled || runtime == null || graph == null || connection == null) {
            return;
        }
        FlowDebugSession session = sessionFor(runtime, graph);
        FlowTraceRecord record = baseRecord(session, graph, null, null, depth, "connection", "running", "");
        record.setSourceNodeId(connection.getSourceNodeId());
        record.setSourcePin(connection.getSourcePin());
        record.setTargetNodeId(connection.getTargetNodeId());
        record.setTargetPin(connection.getTargetPin());
        trace(record);
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("type", "snapshot");
        snapshot.put("enabled", enabled);
        snapshot.put("pauseAll", pauseAll);
        snapshot.put("breakpoints", breakpointsByGraph);
        List<Map<String, Object>> sessionData = new ArrayList<>();
        for (FlowDebugSession session : sessions.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sessionId", session.getSessionId());
            item.put("executionId", session.getExecutionId());
            item.put("graphId", session.getGraphId());
            item.put("resourceType", session.getResourceType());
            item.put("graphRevision", Long.toString(session.getRevision()));
            item.put("currentGraphId", session.getCurrentGraphId());
            item.put("currentNodeId", session.getCurrentNodeId());
            item.put("currentNodeType", session.getCurrentNodeType());
            item.put("status", session.getStatus());
            item.put("reason", session.getReason());
            item.put("depth", session.getCurrentDepth());
            item.put("updatedAt", session.getUpdatedAt());
            sessionData.add(item);
        }
        snapshot.put("sessions", sessionData);
        snapshot.put("metrics", traceService != null ? traceService.metricsSnapshot(50) : List.of());
        return snapshot;
    }

    private FlowDebugSession sessionFor(FlowRuntime runtime, FlowGraph graph) {
        String sessionId = runtime.getDebugSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = UUID.randomUUID().toString();
            runtime.setDebugSessionId(sessionId);
        }
        String graphId = graph != null && graph.getId() != null ? graph.getId() : "";
        String id = sessionId;
        return sessions.computeIfAbsent(id, ignored -> new FlowDebugSession(id, graphId, runtime.getExecutionId()));
    }

    private String pauseReason(FlowDebugSession session, String graphId, String nodeId, int depth) {
        if (pauseAll) {
            return "Paused";
        }
        String key = graphKey(session.getResourceType(), graphId);
        if (breakpointsByGraph.getOrDefault(key, Set.of()).contains(nodeId)) {
            return "Breakpoint";
        }
        return switch (session.getStepMode()) {
            case "into" -> "Step";
            case "over" -> depth <= session.getStepDepth() ? "Step" : "";
            case "out" -> depth < session.getStepDepth() ? "Step" : "";
            default -> "";
        };
    }

    private void completePause(FlowDebugSession session, String eventType, String reason) {
        if (session == null) {
            return;
        }
        CompletableFuture<Void> pause;
        synchronized (session) {
            var task = session.getAutoResumeTask();
            if (task != null) {
                task.cancel(false);
                session.setAutoResumeTask(null);
            }
            pause = session.getPauseFuture();
            session.setPauseFuture(null);
            if (pause == null) {
                return;
            }
            session.setStatus("running");
            session.setReason(reason);
            emitSession(session, eventType, reason);
        }
        pause.complete(null);
    }

    private void emitNode(FlowDebugSession session, FlowGraph graph, FlowNode node, String nodeId, int depth, String eventType, String status, String reason, String inputSummary, String outputSummary) {
        FlowTraceRecord record = baseRecord(session, graph, node, nodeId, depth, eventType, status, reason);
        record.setInputSummary(inputSummary != null ? inputSummary : "");
        record.setOutputSummary(outputSummary != null ? outputSummary : "");
        trace(record);
    }

    private void emitSession(FlowDebugSession session, String eventType, String reason) {
        FlowTraceRecord record = new FlowTraceRecord();
        record.setDebugSessionId(session.getSessionId());
        record.setExecutionId(session.getExecutionId());
        record.setGraphId(session.getCurrentGraphId());
        record.setResourceType(session.getResourceType());
        record.setGraphRevision(Long.toString(session.getRevision()));
        record.setNodeId(session.getCurrentNodeId());
        record.setNodeType(session.getCurrentNodeType());
        record.setExecutionDepth(session.getCurrentDepth());
        record.setEventType(eventType);
        record.setStatus(session.getStatus());
        record.setReason(reason);
        trace(record);
    }

    private void emitState(String eventType, String reason) {
        FlowTraceRecord record = new FlowTraceRecord();
        record.setEventType(eventType);
        record.setStatus(enabled ? "enabled" : "disabled");
        record.setReason(reason);
        trace(record);
    }

    private FlowTraceRecord baseRecord(FlowDebugSession session, FlowGraph graph, FlowNode node, String nodeId, int depth, String eventType, String status, String reason) {
        return baseRecord(session, graph != null ? graph.getId() : "", node != null ? node.getType() : "",
            nodeId, depth, eventType, status, reason);
    }

    private FlowTraceRecord baseRecord(FlowDebugSession session, String graphId, String nodeType, String nodeId,
                                       int depth, String eventType, String status, String reason) {
        FlowTraceRecord record = new FlowTraceRecord();
        record.setDebugSessionId(session.getSessionId());
        record.setExecutionId(session.getExecutionId());
        record.setGraphId(graphId);
        record.setResourceType(session.getResourceType());
        record.setGraphRevision(Long.toString(session.getRevision()));
        record.setNodeId(nodeId != null ? nodeId : "");
        record.setNodeType(nodeType);
        record.setExecutionDepth(depth);
        record.setEventType(eventType);
        record.setStatus(status);
        record.setReason(reason != null ? reason : "");
        return record;
    }

    private static String graphKey(String resourceType, String graphId) {
        return resourceType == null || resourceType.isBlank() ? graphId : resourceType + "/" + graphId;
    }

    private static String summarize(Map<PinId, TypedValue> values) {
        return values.entrySet().stream().sorted(Map.Entry.comparingByKey()).limit(12)
            .map(entry -> {
                String name = entry.getKey().canonicalText();
                TypedValue value = entry.getValue();
                Object content = value.value();
                String display = name.matches("(?i).*(token|secret|password|credential|header|api.?key).*") ? "Redacted"
                    : content instanceof List<?> list ? list.size() + " Items"
                    : content instanceof Map<?, ?> map ? map.size() + " Entries"
                    : content instanceof String || content instanceof Number || content instanceof Boolean ? clipped(content.toString())
                    : value.state().name();
                return name + " = " + display;
            }).collect(Collectors.joining(", "));
    }

    private static String clipped(String value) {
        if (value == null) {
            return "";
        }
        return value.substring(0, Math.min(80, value.length())).replace('\n', ' ').replace('\r', ' ');
    }

    private void trace(FlowTraceRecord record) {
        if (traceService != null) {
            traceService.record(record);
        }
    }

    public static class FlowDebugStoppedException extends RuntimeException {
        private final String nodeId;

        public FlowDebugStoppedException(String nodeId) {
            super("Flow debug session stopped");
            this.nodeId = nodeId;
        }

        public String getNodeId() {
            return nodeId;
        }
    }
}
