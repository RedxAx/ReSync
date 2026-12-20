package restudio.resync.worldgen.pipeline;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.data.WorldGenSerializer;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldGenCompileDiagnosticsTest {
    @BeforeEach
    void setUp() {
        MockBukkit.mock();
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void validatesSurfaceBlocksAndBiomeOutputsAgainstTheTargetCatalog() {
        for (String block : List.of("minecraft:basalt", "minecraft:not_a_real_block", "minecraft:stick")) {
            WorldGenProject project = projectWithTerrain("worldgen:simplex");
            project.getSettings().setTargetVersion("26.2");
            WorldGenGraph surface = new WorldGenGraph();
            surface.setNodes(Map.of(
                "rule", new WorldGenNode("worldgen:surface_rule", 0, 0, Map.of("top", block, "filler", "minecraft:stone")),
                "out", new WorldGenNode("worldgen:output_block", 200, 0, Map.of())));
            surface.setConnections(List.of(new WorldGenConnection("rule", "surface", "out", "block")));
            project.setSurfaceGraph(surface);
            WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project);
            assertEquals(block.equals("minecraft:basalt"), diagnostics.isSuccess(), diagnostics.getDiagnostics().toString());
            if (!diagnostics.isSuccess()) assertTrue(diagnostics.getDiagnostics().getFirst().message().contains("Node rule input top"));
        }
        for (String biome : List.of("minecraft:plains", "minecraft:not_a_real_biome")) {
            WorldGenProject project = projectWithTerrain("worldgen:simplex");
            project.getSettings().setTargetVersion("26.2");
            WorldGenGraph graph = new WorldGenGraph();
            graph.setNodes(Map.of("out", new WorldGenNode("worldgen:output_biome", 0, 0, Map.of("biome", biome))));
            project.setBiomeGraph(graph);
            WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project);
            assertEquals(biome.equals("minecraft:plains"), diagnostics.isSuccess(), diagnostics.getDiagnostics().toString());
            if (!diagnostics.isSuccess()) assertTrue(diagnostics.getDiagnostics().getFirst().message().contains("Node out input biome"));
        }
    }

    @Test
    void rejectsTheMalformedValuesThatPreviouslyPassedAuthoringAndSave() {
        assertTrue(PipelineCompiler.diagnoseProject(projectWithTerrain("worldgen:simplex")).isSuccess());
        List<Consumer<WorldGenProject>> changes = List.of(
            project -> project.getTerrainGraph().getNodes().get("height").setInputValues(Map.of("height", "not_a_number")),
            project -> { project.getSettings().setMinY(320); project.getSettings().setMaxY(-64); },
            project -> project.getSettings().setSeaLevel(1000),
            project -> project.getSettings().setDefaultBlock("minecraft:not_a_real_block"),
            project -> project.getSettings().setDefaultFluid("minecraft:not_a_real_fluid"),
            project -> project.getSettings().setDatapackNamespace("Bad Namespace!"));
        for (Consumer<WorldGenProject> change : changes) {
            WorldGenProject project = projectWithTerrain("worldgen:simplex");
            change.accept(project);
            WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project);
            assertFalse(diagnostics.isSuccess());
            assertFalse(diagnostics.getDiagnostics().isEmpty());
        }
    }

    @Test
    void identifiesDanglingEndpointsBeforeCheckingForCycles() {
        for (WorldGenConnection connection : List.of(
            new WorldGenConnection("missing_source", "out", "height", "height"),
            new WorldGenConnection("noise", "out", "missing_target", "height"))) {
            WorldGenProject project = projectWithTerrain("worldgen:simplex");
            project.getTerrainGraph().setConnections(List.of(connection));
            WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project);
            assertFalse(diagnostics.isSuccess());
            assertTrue(diagnostics.getDiagnostics().getFirst().message().contains("Node Missing"));
        }
    }

    @Test
    void invalidProjectReportsDiagnostics() {
        WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(null);

        assertFalse(diagnostics.isSuccess());
        assertFalse(diagnostics.getDiagnostics().isEmpty());
    }

    @Test
    void unsupportedTargetFailsBeforeGeneration() {
        JsonObject projectJson = JsonParser.parseString(WorldGenSerializer.serializeProject(new WorldGenProject())).getAsJsonObject();
        projectJson.getAsJsonObject("settings").addProperty("targetVersion", "1.20.6");
        WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(WorldGenSerializer.deserializeProject(projectJson.toString()));

        assertFalse(diagnostics.isSuccess());
        assertTrue(diagnostics.getDiagnostics().getFirst().message().contains("Unsupported Minecraft Version"));
    }

    @Test
    void qualifiedWorldGenNodeIdentityReachesTheCompiler() {
        WorldGenProject project = projectWithTerrain("worldgen:simplex");

        WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project);

        assertTrue(diagnostics.isSuccess(), diagnostics.getDiagnostics().toString());
        assertTrue(PipelineCompiler.compileProject(project) != null);
    }

    @Test
    void unqualifiedIdentityRequiresExplicitCompatibility() {
        WorldGenProject project = projectWithTerrain("simplex");

        assertFalse(PipelineCompiler.diagnoseProject(project).isSuccess());
        assertTrue(PipelineCompiler.diagnoseProject(project, true).isSuccess());
    }

    @Test
    void wrongOwnerIsRejectedEvenInCompatibilityMode() {
        WorldGenProject project = projectWithTerrain("other:simplex");

        assertFalse(PipelineCompiler.diagnoseProject(project).isSuccess());
        assertFalse(PipelineCompiler.diagnoseProject(project, true).isSuccess());
    }

    private WorldGenProject projectWithTerrain(String noiseType) {
        WorldGenProject project = new WorldGenProject();
        WorldGenGraph graph = new WorldGenGraph();
        Map<String, WorldGenNode> nodes = new LinkedHashMap<>();
        nodes.put("noise", new WorldGenNode(noiseType, 0, 0, Map.of("seed", 0, "frequency", 0.01f)));
        nodes.put("height", new WorldGenNode("worldgen:output_height", 160, 0, Map.of()));
        graph.setNodes(nodes);
        graph.setConnections(List.of(new WorldGenConnection("noise", "out", "height", "height")));
        project.setTerrainGraph(graph);
        return project;
    }
}
