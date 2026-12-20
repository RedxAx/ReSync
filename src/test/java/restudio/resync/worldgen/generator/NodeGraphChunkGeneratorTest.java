package restudio.resync.worldgen.generator;

import org.bukkit.FeatureFlag;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.junit.jupiter.api.Test;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenGraph;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.pipeline.CompiledBiomePolicy;
import restudio.resync.worldgen.pipeline.PipelineCompiler;
import restudio.resync.worldgen.pipeline.PipelineNode;
import restudio.resync.worldgen.pipeline.StructureTerrainPolicy;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.TerrainPipelineHolder;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeGraphChunkGeneratorTest {
    private final WorldInfo worldInfo = new TestWorldInfo();

    @Test
    void placesCustomBouldersOnBasaltWhenVanillaDecorationsAreDisabled() {
        WorldGenProject project = new WorldGenProject();
        project.getSettings().setTargetVersion("26.2");
        project.getSettings().setVanillaFeaturesEnabled(false);
        WorldGenGraph terrain = new WorldGenGraph();
        terrain.setNodes(Map.of("out", new WorldGenNode("worldgen:output_height", 0, 0, Map.of("height", 80))));
        project.setTerrainGraph(terrain);
        WorldGenGraph features = new WorldGenGraph();
        features.setNodes(Map.of(
            "boulder", new WorldGenNode("worldgen:boulder", 0, 0, Map.of("block", "minecraft:tuff")),
            "scatter", new WorldGenNode("worldgen:scatter", 0, 0, Map.of("count", 4, "chance", 1, "min_y", 48, "max_y", 246)),
            "out", new WorldGenNode("worldgen:output_features", 0, 0, Map.of())));
        features.setConnections(List.of(new WorldGenConnection("boulder", "feature", "scatter", "feature"),
            new WorldGenConnection("scatter", "placement", "out", "placements")));
        project.setFeatureGraph(features);
        TerrainPipeline pipeline = PipelineCompiler.compileProject(project);
        Map<List<Integer>, Material> blocks = new HashMap<>();
        LimitedRegion region = (LimitedRegion) Proxy.newProxyInstance(LimitedRegion.class.getClassLoader(), new Class<?>[]{LimitedRegion.class},
            (proxy, method, args) -> {
                return switch (method.getName()) {
                    case "isInRegion" -> {
                        int x = (int) args[0];
                        int y = (int) args[1];
                        int z = (int) args[2];
                        yield x >= -16 && x < 32 && z >= -16 && z < 32 && y >= -64 && y < 320;
                    }
                    case "getHighestBlockYAt" -> 80;
                    case "getType" -> blocks.getOrDefault(List.of((int) args[0], (int) args[1], (int) args[2]),
                        (int) args[1] <= 80 ? Material.BASALT : Material.AIR);
                    case "setType" -> {
                        blocks.put(List.of((int) args[0], (int) args[1], (int) args[2]), (Material) args[3]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            });

        new FeaturePopulator(new TerrainPipelineHolder(pipeline)).populate(worldInfo, new Random(1), 0, 0, region);

        assertTrue(blocks.entrySet().stream().anyMatch(entry -> entry.getKey().get(1) > 80 && entry.getValue() == Material.TUFF));
    }

    @Test
    void reportsGeneratedTerrainHeightForVanillaStructurePlacement() {
        PipelineNode height = (context, upstreams) -> 92f;
        NodeGraphChunkGenerator generator = new NodeGraphChunkGenerator(pipeline(height, null, 63));

        assertEquals(92, generator.getBaseHeight(worldInfo, new Random(1), 32, -16, HeightMap.OCEAN_FLOOR_WG));
        assertEquals(92, generator.getBaseHeight(worldInfo, new Random(1), 32, -16, HeightMap.WORLD_SURFACE_WG));
    }

    @Test
    void reportsSeaLevelOnlyForHeightMapsThatIncludeFluid() {
        PipelineNode height = (context, upstreams) -> 40f;
        NodeGraphChunkGenerator generator = new NodeGraphChunkGenerator(pipeline(height, null, 63));

        assertEquals(40, generator.getBaseHeight(worldInfo, new Random(1), 0, 0, HeightMap.OCEAN_FLOOR_WG));
        assertEquals(63, generator.getBaseHeight(worldInfo, new Random(1), 0, 0, HeightMap.WORLD_SURFACE_WG));
    }

    @Test
    void findsTheGeneratedSurfaceForDensityTerrain() {
        PipelineNode density = (context, upstreams) -> context.y() <= 88 ? 1f : -1f;
        NodeGraphChunkGenerator generator = new NodeGraphChunkGenerator(pipeline(null, density, 63));

        assertEquals(88, generator.getBaseHeight(worldInfo, new Random(1), 0, 0, HeightMap.OCEAN_FLOOR_WG));
    }

    private TerrainPipeline pipeline(PipelineNode height, PipelineNode density, int seaLevel) {
        PipelineNode output = height != null ? height : density;
        return new TerrainPipeline(Map.of("output", output), Map.of(), List.of(output), height, density, null, null, null, null, null, null,
            null, null, null, null, null, null, new CompiledBiomePolicy(false, true, false, Map.of(), Map.of(), Map.of()), seaLevel,
            Material.STONE, Material.WATER, List.of(), StructureTerrainPolicy.DEFAULT);
    }

    private static final class TestWorldInfo implements WorldInfo {
        @Override
        public String getName() {
            return "worldgen-test";
        }

        @Override
        public UUID getUID() {
            return new UUID(0, 1);
        }

        @Override
        public World.Environment getEnvironment() {
            return World.Environment.NORMAL;
        }

        @Override
        public long getSeed() {
            return 42;
        }

        @Override
        public int getMinHeight() {
            return -64;
        }

        @Override
        public int getMaxHeight() {
            return 320;
        }

        @Override
        public BiomeProvider vanillaBiomeProvider() {
            return null;
        }

        @Override
        public Set<FeatureFlag> getFeatureFlags() {
            return Set.of();
        }
    }
}
