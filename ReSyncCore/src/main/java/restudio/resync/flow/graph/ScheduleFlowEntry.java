package restudio.resync.flow.graph;

import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.ServerResourceLocator;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

public final class ScheduleFlowEntry {
    private static final ContractRef<NodeId> DEFINITION = ContractRef.of(OwnerId.of("restudio.resync"), NodeId.of("event.schedule"));
    private static final PinId SCHEDULE = PinId.of("schedule");

    private ScheduleFlowEntry() {
    }

    public static boolean required(String scheduleId) {
        return !scheduleId.startsWith("migrated.schedule.");
    }

    public static Optional<NodeInstanceId> find(GraphDocument graph, String scheduleId) {
        return entries(graph, scheduleId).findFirst();
    }

    public static List<NodeInstanceId> findAll(GraphDocument graph, String scheduleId) {
        return entries(graph, scheduleId).sorted().toList();
    }

    private static Stream<NodeInstanceId> entries(GraphDocument graph, String scheduleId) {
        return graph.nodes().stream().filter(node -> DEFINITION.equals(node.definition()) && node.branchConflicts().isEmpty()).filter(node -> {
            PinValue pin = node.configuredValues().get(SCHEDULE);
            ServerResourceLocator locator = pin == null ? null : pin.value().locator();
            return locator != null && graph.resource().serverId().equals(locator.serverId())
                && "schedule_definition".equals(locator.resourceType().value()) && scheduleId.equals(locator.id())
                && ("builtin".equals(locator.owner().value()) || "restudio.resync".equals(locator.owner().value()));
        }).map(GraphNode::instanceId);
    }
}
