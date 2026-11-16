package restudio.resync.worldgen.generator;

import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.TreeType;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;

import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.TerrainPipelineHolder;
import restudio.resync.worldgen.runtime.FeatureCandidates.Candidate;
import restudio.resync.worldgen.runtime.FeatureCandidates;
import restudio.resync.worldgen.runtime.FeaturePlacement.Feature;
import restudio.resync.worldgen.runtime.FeaturePlacement.Kind;
import restudio.resync.worldgen.runtime.FeaturePlacement;
import restudio.resync.worldgen.runtime.PlacementRules;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

public final class FeaturePopulator extends BlockPopulator {
    private static final Set<Material> TERRAIN = EnumSet.of(Material.STONE, Material.GRANITE, Material.DIORITE,
        Material.ANDESITE, Material.DEEPSLATE, Material.TUFF, Material.CALCITE, Material.DIRT, Material.COARSE_DIRT,
        Material.ROOTED_DIRT, Material.GRASS_BLOCK, Material.PODZOL, Material.MYCELIUM, Material.MUD,
        Material.PACKED_MUD, Material.CLAY, Material.SAND, Material.RED_SAND, Material.GRAVEL, Material.SANDSTONE,
        Material.RED_SANDSTONE, Material.NETHERRACK, Material.BASALT, Material.SMOOTH_BASALT, Material.BLACKSTONE,
        Material.END_STONE, Material.SOUL_SAND, Material.SOUL_SOIL, Material.CRIMSON_NYLIUM, Material.WARPED_NYLIUM,
        Material.MAGMA_BLOCK, Material.OBSIDIAN, Material.CRYING_OBSIDIAN, Material.TERRACOTTA,
        Material.SNOW_BLOCK, Material.ICE, Material.PACKED_ICE, Material.BLUE_ICE);
    private static final Map<String, TreeType> TREES = trees();
    private final TerrainPipelineHolder pipelineHolder;

    public FeaturePopulator(TerrainPipelineHolder pipelineHolder) {
        this.pipelineHolder = pipelineHolder;
    }

    @Override
    public void populate(WorldInfo world, Random ignored, int chunkX, int chunkZ, LimitedRegion region) {
        TerrainPipeline pipeline = pipelineHolder.get();
        if (!pipeline.hasFeatureOutput()) {
            return;
        }
        FeatureCandidates.Terrain terrain = new FeatureCandidates.Terrain() {
            @Override
            public int surface(int x, int z) {
                return FeaturePopulator.this.surface(region, x, z, world.getMinHeight(), world.getMaxHeight());
            }

            @Override
            public Material block(int x, int y, int z) {
                return region.getType(x, y, z);
            }

            @Override
            public boolean inside(int x, int y, int z) {
                return y >= world.getMinHeight() && y < world.getMaxHeight() && region.isInRegion(x, y, z);
            }
        };
        FeatureCandidates.plan(pipeline, world, chunkX, chunkZ, terrain, () -> false,
            candidate -> place(world, pipeline, region, terrain, candidate));
    }

    private void place(WorldInfo world, TerrainPipeline pipeline, LimitedRegion region, FeatureCandidates.Terrain terrain, Candidate candidate) {
        FeaturePlacement placement = candidate.placement();
        Feature feature = placement.feature();
        int x = candidate.x();
        int y = candidate.y();
        int z = candidate.z();
        int minY = candidate.minY();
        int maxY = candidate.maxY();
        Random random = new Random(candidate.seed());
        boolean above = feature.kind() == Kind.TREE || feature.kind() == Kind.PATCH && !feature.block().isSolid();
        int groundY = above ? y - 1 : y;
        if (!inside(region, x, groundY, z, world.getMinHeight(), world.getMaxHeight() - 1)
            || !TERRAIN.contains(region.getType(x, groundY, z))) return;
        switch (feature.kind()) {
            case ORE -> ore(region, feature, x, y, z, minY, maxY, random);
            case TREE -> tree(region, feature, x, y, z, minY, maxY, random);
            case PATCH -> patch(world, pipeline, region, terrain, candidate, random);
            case LAKE, DISK, BOULDER -> shape(region, feature, x, y, z, minY, maxY, random);
            case PLACED -> throw new IllegalArgumentException("Catalog Features Require Vanilla Generation");
        }
    }

    private void ore(LimitedRegion region, Feature feature, int x, int y, int z, int minY, int maxY, Random random) {
        int originX = x;
        int originZ = z;
        Set<Long> visited = new HashSet<>();
        int placed = 0;
        for (int step = 0; step < feature.size() * 4 && placed < feature.size(); step++) {
            long position = ((long) x & 0x3ffffffL) << 38 | ((long) z & 0x3ffffffL) << 12 | y & 0xfffL;
            if (visited.add(position) && inside(region, x, y, z, minY, maxY) && TERRAIN.contains(region.getType(x, y, z))) {
                region.setType(x, y, z, feature.block());
                placed++;
            }
            switch (random.nextInt(6)) {
                case 0 -> x++;
                case 1 -> x--;
                case 2 -> y++;
                case 3 -> y--;
                case 4 -> z++;
                default -> z--;
            }
            x = Math.clamp(x, originX - 8, originX + 8);
            z = Math.clamp(z, originZ - 8, originZ + 8);
            y = Math.clamp(y, minY, maxY);
        }
    }

    private void tree(LimitedRegion region, Feature feature, int x, int y, int z, int minY, int maxY, Random random) {
        TreeType type = TREES.get(feature.reference());
        if (type == null) {
            throw new IllegalArgumentException("Unsupported Hybrid Tree " + feature.reference());
        }
        Predicate<BlockState> allowed = state -> inside(region, state.getX(), state.getY(), state.getZ(), minY, maxY);
        region.generateTree(new Location(null, x, y, z), random, type, allowed);
    }

    private void patch(WorldInfo world, TerrainPipeline pipeline, LimitedRegion region, FeatureCandidates.Terrain terrain, Candidate candidate, Random random) {
        Feature feature = candidate.placement().feature();
        int minY = candidate.minY();
        int maxY = candidate.maxY();
        for (int attempt = 0; attempt < 12; attempt++) {
            int px = candidate.x() + random.nextInt(7) - 3;
            int pz = candidate.z() + random.nextInt(7) - 3;
            int top = terrain.surface(px, pz);
            boolean underground = candidate.placement().rules().anchor() == PlacementRules.Anchor.UNDERGROUND;
            int y = underground ? candidate.y() : feature.block().isSolid() ? top : top + 1;
            int groundY = feature.block().isSolid() ? y : y - 1;
            if (!inside(region, px, groundY, pz, world.getMinHeight(), world.getMaxHeight() - 1)
                || !TERRAIN.contains(region.getType(px, groundY, pz))
                || !FeatureCandidates.accepts(pipeline, world, terrain, candidate.placement(), px, y, pz, minY, maxY, candidate.seed() ^ attempt)) {
                continue;
            }
            Material previous = region.getType(px, y, pz);
            if (feature.block().isSolid() ? !TERRAIN.contains(previous) : !previous.isAir()) {
                continue;
            }
            BlockData data = feature.block().createBlockData();
            if (data instanceof Bisected half && !feature.block().isSolid()) {
                if (!inside(region, px, y + 1, pz, minY, maxY) || !region.getType(px, y + 1, pz).isAir()) {
                    continue;
                }
                half.setHalf(Bisected.Half.BOTTOM);
                region.setBlockData(px, y, pz, half);
                Bisected upper = (Bisected) data.clone();
                upper.setHalf(Bisected.Half.TOP);
                region.setBlockData(px, y + 1, pz, upper);
            } else {
                region.setBlockData(px, y, pz, data);
            }
        }
    }

    private void shape(LimitedRegion region, Feature feature, int x, int y, int z, int minY, int maxY, Random random) {
        int radius = feature.size();
        if (feature.kind() == Kind.LAKE && !lakeFits(region, x, y, z, radius, minY, maxY)) {
            return;
        }
        int bottom = feature.kind() == Kind.LAKE ? -2 : -1;
        int top = feature.kind() == Kind.BOULDER ? radius : 1;
        double width = feature.kind() == Kind.BOULDER ? radius + random.nextDouble() * 0.5 : radius;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz > width * width) {
                    continue;
                }
                for (int dy = bottom; dy <= top; dy++) {
                    if (feature.kind() == Kind.LAKE && dy < 0 && dx * dx + dz * dz > radius * radius * (1.0 + dy * 0.25)) {
                        continue;
                    }
                    if (feature.kind() == Kind.BOULDER && dx * dx + dz * dz + dy * dy > width * width) {
                        continue;
                    }
                    int px = x + dx;
                    int py = y + dy;
                    int pz = z + dz;
                    if (!inside(region, px, py, pz, minY, maxY)) {
                        continue;
                    }
                    Material previous = region.getType(px, py, pz);
                    if (!TERRAIN.contains(previous) && (feature.kind() == Kind.DISK || !previous.isAir())) {
                        continue;
                    }
                    region.setType(px, py, pz, feature.kind() == Kind.LAKE && dy > 0 ? Material.AIR : feature.block());
                }
            }
        }
    }

    private boolean lakeFits(LimitedRegion region, int x, int y, int z, int radius, int minY, int maxY) {
        for (int dx = -radius - 1; dx <= radius + 1; dx++) {
            for (int dz = -radius - 1; dz <= radius + 1; dz++) {
                int distance = dx * dx + dz * dz;
                if (distance > (radius + 1) * (radius + 1)) {
                    continue;
                }
                if (!inside(region, x + dx, y - 3, z + dz, minY, maxY)
                    || !TERRAIN.contains(region.getType(x + dx, y - 3, z + dz))) {
                    return false;
                }
                if (distance >= radius * radius && (!inside(region, x + dx, y, z + dz, minY, maxY)
                    || !TERRAIN.contains(region.getType(x + dx, y, z + dz)))) {
                    return false;
                }
            }
        }
        return true;
    }

    private int surface(LimitedRegion region, int x, int z, int minY, int maxY) {
        if (!region.isInRegion(x, minY, z)) return minY - 1;
        int top = Math.min(maxY - 1, region.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR));
        for (int y = top; y >= minY; y--) {
            if (region.getType(x, y, z).isSolid()) return y;
        }
        return minY - 1;
    }

    private boolean inside(LimitedRegion region, int x, int y, int z, int minY, int maxY) {
        return y >= minY && y <= maxY && region.isInRegion(x, y, z);
    }

    private static Map<String, TreeType> trees() {
        Map<String, TreeType> trees = new HashMap<>();
        for (TreeType type : TreeType.values()) {
            trees.put(type.name(), type);
        }
        trees.put("OAK", TreeType.TREE);
        trees.put("SPRUCE", TreeType.REDWOOD);
        return Map.copyOf(trees);
    }

}
