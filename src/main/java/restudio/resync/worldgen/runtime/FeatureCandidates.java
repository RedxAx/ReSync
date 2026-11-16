package restudio.resync.worldgen.runtime;

import org.bukkit.Material;
import org.bukkit.generator.WorldInfo;

import restudio.resync.worldgen.pipeline.EvalContext;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.runtime.FeaturePlacement.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class FeatureCandidates {
    public interface Terrain {
        int surface(int x, int z);
        Material block(int x, int y, int z);
        boolean inside(int x, int y, int z);

        default double slope(int x, int z) {
            int height = surface(x, z);
            int difference = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (Math.abs(dx) + Math.abs(dz) != 1) continue;
                    int neighbor = surface(x + dx, z + dz);
                    if (!inside(x + dx, neighbor, z + dz)) return Double.NaN;
                    difference = Math.max(difference, Math.abs(neighbor - height));
                }
            }
            return Math.toDegrees(Math.atan(difference));
        }
    }

    public record Candidate(FeaturePlacement placement, int x, int y, int z, int minY, int maxY, long seed) {
    }

    private record Origin(int x, int z, long seed) {
    }

    private FeatureCandidates() {
    }

    public static void plan(TerrainPipeline pipeline, WorldInfo world, int chunkX, int chunkZ, Terrain terrain,
                            BooleanSupplier cancelled, Consumer<Candidate> output) {
        int startX = chunkX << 4;
        int startZ = chunkZ << 4;
        List<FeaturePlacement> placements = pipeline.getFeaturePlacements(startX + 8, terrain.surface(startX + 8, startZ + 8), startZ + 8, world.getSeed(), world);
        for (int index = 0; index < placements.size() && !cancelled.getAsBoolean(); index++) {
            FeaturePlacement placement = placements.get(index);
            long salt = mix(placement.salt() ^ index * 0x9e3779b97f4a7c15L);
            int spacing = Math.max(placement.spacing(), placement.rules().minSpacing() == 0 ? 0
                : placement.rules().minSpacing() + (int) Math.ceil(placement.rules().clusterRadius() * 2 * Math.sqrt(2)));
            if (spacing > 0) {
                List<Origin> origins = new ArrayList<>();
                for (int cellX = Math.floorDiv(startX, spacing); cellX <= Math.floorDiv(startX + 15, spacing) && !cancelled.getAsBoolean(); cellX++) {
                    for (int cellZ = Math.floorDiv(startZ, spacing); cellZ <= Math.floorDiv(startZ + 15, spacing) && !cancelled.getAsBoolean(); cellZ++) {
                        long seed = mix(world.getSeed() ^ salt ^ cellX * 341873128712L ^ cellZ * 132897987541L);
                        Random random = new Random(seed);
                        int x = cellX * spacing + random.nextInt(spacing);
                        int z = cellZ * spacing + random.nextInt(spacing);
                        if (x >= startX && x < startX + 16 && z >= startZ && z < startZ + 16
                            && spaced(world.getSeed(), salt, cellX, cellZ, x, z, spacing)) {
                            origins.add(new Origin(x, z, seed));
                        }
                    }
                }
                origins.sort((a, b) -> Long.compareUnsigned(a.seed(), b.seed()));
                int attempts = placement.spacing() > 0 ? origins.size()
                    : Math.min(origins.size(), placement.rules().fields().containsKey("count") ? 64 : placement.count());
                for (int attempt = 0; attempt < attempts && !cancelled.getAsBoolean(); attempt++) {
                    Origin origin = origins.get(attempt);
                    cluster(pipeline, world, terrain, placement, origin.x(), origin.z(), origin.seed(),
                        placement.spacing() > 0 ? -1 : attempt, cancelled, output);
                }
            } else {
                Random random = new Random(mix(world.getSeed() ^ salt ^ chunkX * 341873128712L ^ chunkZ * 132897987541L));
                int attempts = placement.rules().fields().containsKey("count") ? 64 : placement.count();
                for (int attempt = 0; attempt < attempts && !cancelled.getAsBoolean(); attempt++) {
                    int x = startX + random.nextInt(16);
                    int z = startZ + random.nextInt(16);
                    cluster(pipeline, world, terrain, placement, x, z, random.nextLong(), attempt, cancelled, output);
                }
            }
        }
    }

    private static void cluster(TerrainPipeline pipeline, WorldInfo world, Terrain terrain, FeaturePlacement placement, int x, int z,
                                long seed, int attempt, BooleanSupplier cancelled, Consumer<Candidate> output) {
        List<Candidate> admitted = new ArrayList<>();
        for (int member = 0; member < placement.rules().clusterSize() && !cancelled.getAsBoolean(); member++) {
            long candidateSeed = mix(seed ^ member * 0x9e3779b97f4a7c15L);
            Random random = new Random(candidateSeed);
            int radius = placement.rules().clusterRadius();
            int px = x + (member == 0 || radius == 0 ? 0 : random.nextInt(radius * 2 + 1) - radius);
            int pz = z + (member == 0 || radius == 0 ? 0 : random.nextInt(radius * 2 + 1) - radius);
            int top = terrain.surface(px, pz);
            int minY = Math.max(world.getMinHeight(), placement.minY());
            int maxY = Math.min(world.getMaxHeight() - 1, placement.maxY());
            if (minY > maxY) continue;
            boolean above = placement.feature().kind() == Kind.TREE || placement.feature().kind() == Kind.PATCH && !placement.feature().block().isSolid();
            int y = top + (above ? 1 : 0);
            if (placement.rules().anchor() == PlacementRules.Anchor.UNDERGROUND || placement.feature().kind() == Kind.ORE
                && placement.rules().anchor() == PlacementRules.Anchor.AUTO) {
                int ceiling = Math.min(maxY, placement.rules().anchor() == PlacementRules.Anchor.UNDERGROUND ? top - 1 : maxY);
                if (ceiling < minY) continue;
                y = minY + random.nextInt(ceiling - minY + 1);
                if (placement.feature().kind() != Kind.ORE) {
                    while (y > minY && (!terrain.inside(px, y, pz) || !terrain.inside(px, y - 1, pz)
                        || !terrain.block(px, y, pz).isAir() || !terrain.block(px, y - 1, pz).isSolid())) y--;
                    if (!terrain.inside(px, y, pz) || !terrain.inside(px, y - 1, pz)
                        || !terrain.block(px, y, pz).isAir() || !terrain.block(px, y - 1, pz).isSolid()) continue;
                    if (!above) y--;
                }
            }
            EvalContext context = new EvalContext(px, y, pz, world.getSeed(), world);
            minY = Math.max(world.getMinHeight(), Math.round(placement.rules().number("min_y", pipeline, context, placement.minY())));
            maxY = Math.min(world.getMaxHeight() - 1, Math.round(placement.rules().number("max_y", pipeline, context, placement.maxY())));
            if (minY > maxY) continue;
            if (attempt >= 0 && attempt >= Math.clamp(Math.round(placement.rules().number("count", pipeline, context, placement.count())), 0, 64)) continue;
            float chance = Math.clamp(placement.rules().number("chance", pipeline, context, placement.chance()), 0, 1);
            if (random.nextFloat() >= chance || !accepts(pipeline, world, terrain, placement, px, y, pz, minY, maxY, candidateSeed)) continue;
            boolean nearby = false;
            for (Candidate other : admitted) {
                long dx = (long) px - other.x();
                long dz = (long) pz - other.z();
                if (dx * dx + dz * dz < (long) placement.rules().minSpacing() * placement.rules().minSpacing()) nearby = true;
            }
            if (nearby) continue;
            Candidate candidate = new Candidate(placement, px, y, pz, minY, maxY, candidateSeed);
            admitted.add(candidate);
            output.accept(candidate);
        }
    }

    public static boolean accepts(TerrainPipeline pipeline, WorldInfo world, Terrain terrain, FeaturePlacement placement,
                                  int x, int y, int z, int minY, int maxY, long seed) {
        if (y < minY || y > maxY || !terrain.inside(x, y, z)) return false;
        boolean above = placement.feature().kind() == Kind.TREE || placement.feature().kind() == Kind.PATCH && !placement.feature().block().isSolid();
        int groundY = above ? y - 1 : y;
        if (!terrain.inside(x, groundY, z)) return false;
        if (placement.rules().anchor() == PlacementRules.Anchor.SUBMERGED
            && (!terrain.inside(x, groundY + 1, z) || terrain.block(x, groundY + 1, z) != Material.WATER)) return false;
        EvalContext context = new EvalContext(x, y, z, world.getSeed(), world);
        if (y < placement.rules().number("min_y", pipeline, context, minY) || y > placement.rules().number("max_y", pipeline, context, maxY)) return false;
        if (!placement.rules().matches(pipeline, context, () -> terrain.slope(x, z), terrain.block(x, groundY, z))
            || new Random(mix(seed ^ 0x517cc1b727220a95L)).nextFloat() >= placement.rules().density(pipeline, context)) return false;
        Object biome = placement.rules().value("biome", pipeline, context, placement.biome());
        String biomeId = PlacementRules.biomeId(biome);
        return biomeId.isBlank() || biomeId.equalsIgnoreCase(pipeline.getBiomeChoice(x, y, z, world.getSeed(), world).biomeId());
    }

    private static boolean spaced(long seed, long salt, int cellX, int cellZ, int x, int z, int spacing) {
        long priority = mix(seed ^ salt ^ cellX * 341873128712L ^ cellZ * 132897987541L);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                long neighbor = mix(seed ^ salt ^ (cellX + dx) * 341873128712L ^ (cellZ + dz) * 132897987541L);
                int order = Long.compareUnsigned(neighbor, priority);
                if (order > 0 || order == 0 && (dx > 0 || dx == 0 && dz > 0)) continue;
                Random random = new Random(neighbor);
                long distanceX = (long) (cellX + dx) * spacing + random.nextInt(spacing) - x;
                long distanceZ = (long) (cellZ + dz) * spacing + random.nextInt(spacing) - z;
                if (distanceX * distanceX + distanceZ * distanceZ < (long) spacing * spacing) return false;
            }
        }
        return true;
    }

    private static long mix(long value) {
        value = (value ^ value >>> 30) * 0xbf58476d1ce4e5b9L;
        value = (value ^ value >>> 27) * 0x94d049bb133111ebL;
        return value ^ value >>> 31;
    }
}
