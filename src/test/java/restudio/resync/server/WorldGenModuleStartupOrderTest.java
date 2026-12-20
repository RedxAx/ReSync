package restudio.resync.server;

import org.junit.jupiter.api.Test;
import restudio.resync.flow.handler.HandlerRegistry;
import restudio.resync.flow.registry.NodeDefinition;
import restudio.resync.flow.registry.NodeDefinitionRegistry;
import restudio.resync.modules.FlowRuntimeModule;
import restudio.resync.modules.Module;
import restudio.resync.modules.ModuleRegistry;
import restudio.resync.modules.WorldGenModule;
import restudio.resync.worldgen.registry.WorldGenFlowCatalogContribution;
import restudio.resync.worldgen.registry.WorldGenFlowCatalog;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldGenModuleStartupOrderTest {
    @Test
    void worldGenContributionIsAvailableBeforeFlowRuntimeCatalogActivation() {
        List<Module> modules = ReSyncServer.coreModules();
        ModuleRegistry registry = new ModuleRegistry();
        modules.forEach(registry::registerModule);
        List<String> order = registry.getInitializationOrder();

        assertTrue(order.indexOf("worldGen") >= 0);
        assertTrue(order.indexOf("flow") >= 0);
        assertTrue(order.indexOf("worldGen") < order.indexOf("flow"));

        WorldGenModule worldGen = modules.stream()
            .filter(WorldGenModule.class::isInstance)
            .map(WorldGenModule.class::cast)
            .findFirst()
            .orElseThrow();
        FlowRuntimeModule flow = modules.stream()
            .filter(FlowRuntimeModule.class::isInstance)
            .map(FlowRuntimeModule.class::cast)
            .findFirst()
            .orElseThrow();
        assertFalse(worldGen.getMetadata().dependencies().contains("flow"));
        assertTrue(flow.getMetadata().dependencies().contains("worldGen"));

        HandlerRegistry handlers = new HandlerRegistry();
        NodeDefinitionRegistry staged = new NodeDefinitionRegistry(false);
        WorldGenFlowCatalogContribution contribution = WorldGenFlowCatalogContribution.create();
        contribution.apply(staged, handlers);
        NodeDefinition simplex = staged.get("worldgen", "simplex");
        assertTrue(contribution.definitions().contains(simplex));
        assertEquals("worldgen", simplex.getOwner());
        assertEquals("worldgen", staged.getPluginForNode(simplex));
        assertTrue(handlers.hasOperation(WorldGenFlowCatalog.HANDLER_ID, "worldgen_node_simplex"));
    }
}
