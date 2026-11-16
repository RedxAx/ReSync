package restudio.resync.worldgen.generator;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.WorldInfo;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.TerrainPipelineHolder;

import java.util.List;

public class NodeGraphBiomeProvider extends BiomeProvider {
    private final TerrainPipelineHolder pipelineHolder;
    private final List<Biome> biomes;

    public NodeGraphBiomeProvider(TerrainPipeline pipeline) {
        this(new TerrainPipelineHolder(pipeline));
    }

    public NodeGraphBiomeProvider(TerrainPipelineHolder pipelineHolder) {
        this.pipelineHolder = pipelineHolder;
        this.biomes = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME).stream().toList();
    }

    @Override
    public Biome getBiome(WorldInfo worldInfo, int x, int y, int z) {
        return pipelineHolder.get().getBiome(x, y, z, worldInfo.getSeed(), worldInfo);
    }

    @Override
    public List<Biome> getBiomes(WorldInfo worldInfo) {
        return biomes;
    }
}
