package restudio.resync.worldgen.generator;

import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.TerrainPipelineHolder;

import java.util.List;
import java.util.Random;

public class NodeGraphChunkGenerator extends ChunkGenerator {
    private final TerrainPipelineHolder pipelineHolder;

    public NodeGraphChunkGenerator(TerrainPipeline pipeline) {
        this(new TerrainPipelineHolder(pipeline));
    }

    public NodeGraphChunkGenerator(TerrainPipelineHolder pipelineHolder) {
        this.pipelineHolder = pipelineHolder;
    }

    public TerrainPipeline getPipeline() {
        return pipelineHolder.get();
    }

    public TerrainPipelineHolder getPipelineHolder() {
        return pipelineHolder;
    }

    @Override
    public void generateNoise(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
        TerrainPipeline pipeline = pipelineHolder.get();
        int minHeight = worldInfo.getMinHeight();
        int maxHeight = worldInfo.getMaxHeight();
        long seed = worldInfo.getSeed();
        boolean[] solid = pipeline.hasDensityOutput() ? new boolean[maxHeight - minHeight] : null;
        boolean caves = pipeline.hasCaveOutput();
        boolean surfaceRules = pipeline.hasSurfaceRules();
        for (int localX = 0; localX < 16; localX++) {
            for (int localZ = 0; localZ < 16; localZ++) {
                int worldX = chunkX * 16 + localX;
                int worldZ = chunkZ * 16 + localZ;
                TerrainPipeline.Column column = pipeline.column(worldX, worldZ, seed, worldInfo);
                if (solid != null) {
                    generateDensityColumn(pipeline, column, chunkData, localX, localZ, minHeight, maxHeight, solid, caves, surfaceRules);
                } else {
                    int height = Math.clamp(Math.round(column.height()), minHeight, maxHeight - 1);
                    column.knownSurface(height);
                    if (!caves && !surfaceRules) {
                        if (minHeight < height) {
                            chunkData.setRegion(localX, minHeight, localZ, localX + 1, height, localZ + 1, pipeline.getDefaultBlock());
                        }
                        chunkData.setBlock(localX, height, localZ, pipeline.defaultMaterial(height, height));
                    } else {
                        for (int y = minHeight; y <= height; y++) {
                            if (caves && y < height - 3 && column.caveDensity(y) < -0.38f) {
                                chunkData.setBlock(localX, y, localZ, Material.AIR);
                            } else if (surfaceRules) {
                                chunkData.setBlock(localX, y, localZ, column.blockData(y, height));
                            } else {
                                chunkData.setBlock(localX, y, localZ, pipeline.defaultMaterial(y, height));
                            }
                        }
                    }
                    fillSea(pipeline, chunkData, localX, localZ, height + 1, minHeight, maxHeight);
                }
            }
        }
    }

    private void generateDensityColumn(TerrainPipeline pipeline, TerrainPipeline.Column column, ChunkData chunkData, int localX, int localZ,
                                       int minHeight, int maxHeight, boolean[] solid, boolean caves, boolean surfaceRules) {
        int surface = minHeight - 1;
        for (int y = minHeight; y < maxHeight; y++) {
            float density = column.density(y);
            boolean isSolid = density > 0f && (!caves || column.caveDensity(y) >= -0.38f);
            solid[y - minHeight] = isSolid;
            if (isSolid) {
                surface = y;
            }
        }
        column.knownSurface(surface);
        for (int y = minHeight; y < maxHeight; y++) {
            if (solid[y - minHeight]) {
                if (surfaceRules) {
                    chunkData.setBlock(localX, y, localZ, column.blockData(y, surface));
                } else {
                    chunkData.setBlock(localX, y, localZ, pipeline.defaultMaterial(y, surface));
                }
            } else if (y <= pipeline.getSeaLevel() && y >= surface) {
                chunkData.setBlock(localX, y, localZ, pipeline.getDefaultFluid());
            }
        }
    }

    private void fillSea(TerrainPipeline pipeline, ChunkData chunkData, int localX, int localZ, int startY, int minHeight, int maxHeight) {
        int seaLevel = Math.min(pipeline.getSeaLevel(), maxHeight - 1);
        int bottom = Math.max(startY, minHeight);
        if (bottom <= seaLevel) {
            chunkData.setRegion(localX, bottom, localZ, localX + 1, seaLevel + 1, localZ + 1, pipeline.getDefaultFluid());
        }
    }

    @Override
    public int getBaseHeight(WorldInfo worldInfo, Random random, int x, int z, HeightMap heightMap) {
        TerrainPipeline pipeline = pipelineHolder.get();
        int minHeight = worldInfo.getMinHeight();
        int maxHeight = worldInfo.getMaxHeight();
        int surface = terrainSurface(pipeline, worldInfo, x, z, minHeight, maxHeight);
        if (!pipeline.getDefaultFluid().isAir() && (heightMap == HeightMap.WORLD_SURFACE || heightMap == HeightMap.WORLD_SURFACE_WG
            || heightMap == HeightMap.MOTION_BLOCKING || heightMap == HeightMap.MOTION_BLOCKING_NO_LEAVES)) {
            return Math.max(surface, Math.min(pipeline.getSeaLevel(), maxHeight - 1));
        }
        return surface;
    }

    private int terrainSurface(TerrainPipeline pipeline, WorldInfo worldInfo, int x, int z, int minHeight, int maxHeight) {
        return Math.max(minHeight, pipeline.column(x, z, worldInfo.getSeed(), worldInfo).surfaceHeight());
    }

    @Override
    public void generateSurface(WorldInfo worldInfo, Random random, int chunkX, int chunkZ, ChunkData chunkData) {
        TerrainPipeline pipeline = pipelineHolder.get();
        if (pipeline.hasDensityOutput()) {
            return;
        }
        long seed = worldInfo.getSeed();
        for (int localX = 0; localX < 16; localX++) {
            for (int localZ = 0; localZ < 16; localZ++) {
                int worldX = chunkX * 16 + localX;
                int worldZ = chunkZ * 16 + localZ;
                TerrainPipeline.Column column = pipeline.column(worldX, worldZ, seed, worldInfo);
                int height = Math.round(column.height());
                if (height >= worldInfo.getMinHeight() && height < worldInfo.getMaxHeight()) {
                    column.knownSurface(height);
                    chunkData.setBlock(localX, height, localZ, column.blockData(height, height));
                }
            }
        }
    }

    @Override
    public boolean shouldGenerateNoise() {
        return false;
    }

    @Override
    public boolean shouldGenerateSurface() {
        return true;
    }

    @Override
    public boolean shouldGenerateBedrock() {
        return false;
    }

    @Override
    public boolean shouldGenerateCaves() {
        return false;
    }

    @Override
    public boolean shouldGenerateDecorations() {
        return pipelineHolder.get().hasAnyVanillaFeaturesEnabled();
    }

    @Override
    public boolean shouldGenerateDecorations(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        TerrainPipeline pipeline = pipelineHolder.get();
        long seed = worldInfo != null ? worldInfo.getSeed() : 0L;
        int y = worldInfo != null ? Math.max(worldInfo.getMinHeight(), Math.min(worldInfo.getMaxHeight() - 1, 64)) : 64;
        return pipeline.isVanillaFeaturesEnabled((chunkX << 4) + 8, y, (chunkZ << 4) + 8, seed, worldInfo);
    }

    @Override
    public boolean shouldGenerateMobs() {
        return pipelineHolder.get().hasAnyVanillaSpawnsEnabled();
    }

    @Override
    public boolean shouldGenerateMobs(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        TerrainPipeline pipeline = pipelineHolder.get();
        long seed = worldInfo != null ? worldInfo.getSeed() : 0L;
        int y = worldInfo != null ? Math.max(worldInfo.getMinHeight(), Math.min(worldInfo.getMaxHeight() - 1, 64)) : 64;
        return pipeline.isVanillaSpawnsEnabled((chunkX << 4) + 8, y, (chunkZ << 4) + 8, seed, worldInfo);
    }

    @Override
    public boolean shouldGenerateStructures() {
        return pipelineHolder.get().hasAnyVanillaStructuresEnabled();
    }

    @Override
    public boolean shouldGenerateStructures(WorldInfo worldInfo, Random random, int chunkX, int chunkZ) {
        TerrainPipeline pipeline = pipelineHolder.get();
        long seed = worldInfo != null ? worldInfo.getSeed() : 0L;
        int y = worldInfo != null ? Math.max(worldInfo.getMinHeight(), Math.min(worldInfo.getMaxHeight() - 1, 64)) : 64;
        int x = (chunkX << 4) + 8;
        int z = (chunkZ << 4) + 8;
        return pipeline.isVanillaStructuresEnabled(x, y, z, seed, worldInfo)
            && pipeline.isVanillaStructureTerrainSuitable(x, z, seed, worldInfo);
    }

    @Override
    public List<BlockPopulator> getDefaultPopulators(World world) {
        return List.of(new FeaturePopulator(pipelineHolder), new StructurePopulator(pipelineHolder));
    }

}
