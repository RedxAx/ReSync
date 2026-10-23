package restudio.resync.flow.diagnostics;

import restudio.flow.data.FlowGraph;
import restudio.resync.Log;
import restudio.resync.api.OptionCatalogRegistry;
import restudio.resync.flow.registry.NodeDefinitionDiagnostic;
import restudio.resync.flow.validation.FlowGraphDiagnostic;
import restudio.resync.flow.validation.FlowGraphValidationResult;

import java.util.Collection;

public final class FlowDiagnostics {
    public void reportGraphValidation(FlowGraph graph, FlowGraphValidationResult result) {
        if (result == null) return;
        result.diagnostics().stream()
            .filter(value -> value.severity() == FlowGraphDiagnostic.Severity.ERROR)
            .limit(16)
            .forEach(value -> Log.warn("Flow " + (graph == null ? "" : graph.getId()) + " " + value.code() + ": " + value.message()));
    }

    public void reportNodeDefinitionDiagnostics(Collection<NodeDefinitionDiagnostic> diagnostics) {
        if (diagnostics == null) return;
        diagnostics.stream()
            .filter(value -> value != null && value.severity() == NodeDefinitionDiagnostic.Severity.ERROR)
            .limit(16)
            .forEach(value -> Log.warn("Node " + value.nodeId() + " " + value.code() + ": " + value.message()));
    }

    public void reportCatalogDiagnostics(Collection<OptionCatalogRegistry.RegistrationDiagnostic> diagnostics) {
        if (diagnostics == null) return;
        diagnostics.stream().limit(16)
            .forEach(value -> Log.warn("Catalog " + value.sourceId() + " " + value.code() + ": " + value.message()));
    }
}
