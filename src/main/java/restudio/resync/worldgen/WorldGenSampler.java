package restudio.resync.worldgen;

import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.block.data.BlockData;
import org.bukkit.generator.WorldInfo;
import restudio.resync.worldgen.WorldGenSamplingContract.Kind;
import restudio.resync.worldgen.WorldGenSamplingContract.Plane;
import restudio.resync.worldgen.WorldGenSamplingContract.Request;
import restudio.resync.worldgen.WorldGenSamplingContract.Stamp;
import restudio.resync.worldgen.pipeline.BiomeChoice;
import restudio.resync.worldgen.pipeline.SurfaceRule;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.runtime.BlockState;
import restudio.resync.worldgen.runtime.BiomeId;
import restudio.resync.worldgen.runtime.DensityField;
import restudio.resync.worldgen.runtime.FeatureCandidates;
import restudio.resync.worldgen.runtime.FeaturePlacement;
import restudio.resync.worldgen.runtime.HeightField;
import restudio.resync.worldgen.runtime.Mask;
import restudio.resync.worldgen.runtime.SpawnTable;
import restudio.resync.worldgen.runtime.StructurePlacement;
import restudio.resync.worldgen.runtime.SurfaceLayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

public final class WorldGenSampler {
    private static final int MAX_FEATURE_CHUNKS = 70_000;
    private static final int MAX_CANDIDATES = 65_536;
    private static final int OVERVIEW_FEATURE_CHUNKS = 1024;

    public Map<String, Object> sample(TerrainPipeline pipeline, Stamp stamp, Request request, WorldInfo target,
                                      BooleanSupplier cancelled, DoubleConsumer progress) {
        if (pipeline == null || stamp == null || target == null || cancelled == null || progress == null) {
            throw new IllegalArgumentException("Sampling Pipeline, Identity, Target And Job Callbacks Required");
        }
        if (target.getSeed() != request.seed()) {
            throw new IllegalArgumentException("Sampling Target Seed Does Not Match Request");
        }
        long started = System.nanoTime();
        Work work = new Work(started + request.budgetMillis() * 1_000_000, cancelled);
        Map<String, Object> result = metadata(stamp, request, target);
        List<Object> values = new ArrayList<>(request.width() * request.height());
        List<Object> surfaces = new ArrayList<>();
        List<Object> materials = new ArrayList<>();
        List<Object> biomes = new ArrayList<>();
        Map<String, List<Object>> fields = new LinkedHashMap<>();
        if (request.kind() == Kind.OVERVIEW) {
            for (String field : List.of("continentalness", "erosion", "weirdness", "depth", "temperature", "humidity")) {
                fields.put(field, new ArrayList<>());
            }
        }
        Stats stats = new Stats();
        Map<String, Integer> histogram = new LinkedHashMap<>();
        Map<Long, TerrainPipeline.Column> columns = new HashMap<>();
        for (int row = 0; row < request.height(); row++) {
            work.check();
            for (int col = 0; col < request.width(); col++) {
                work.check();
                float x = (float) (request.bounds().minX() + (request.plane() == Plane.ZY ? 0 : col * request.horizontalStep()));
                float z = (float) (request.bounds().minZ() + (request.plane() == Plane.XZ ? row * request.verticalStep()
                    : request.plane() == Plane.ZY ? col * request.horizontalStep() : 0));
                float y = (float) (request.bounds().minY() + (request.plane() == Plane.XZ ? 0 : row * request.verticalStep()));
                long columnKey = (long) Float.floatToIntBits(x) << 32 ^ (Float.floatToIntBits(z) & 0xffffffffL);
                var column = request.plane() == Plane.XZ ? pipeline.column(x, z, request.seed(), target)
                    : columns.computeIfAbsent(columnKey, ignored -> pipeline.column(x, z, request.seed(), target));
                boolean surfaceNeeded = request.atSurface() || request.kind() == Kind.HEIGHTMAP || request.kind() == Kind.OVERVIEW || request.kind() == Kind.FEATURES;
                float surface = surfaceNeeded ? column.surfaceHeight() : y;
                work.check();
                if (request.atSurface()) y = surface;
                Object raw = switch (request.kind()) {
                    case POINT, FIELD -> request.nodeId().isBlank() ? column.sampleField(request.field(), y)
                        : column.sampleNode(request.nodeId(), request.socket(), y);
                    case HEIGHTMAP, OVERVIEW, FEATURES -> surface;
                    case DENSITY -> column.density(y);
                    case MATERIALS -> column.terrainBlock(y);
                    case BIOMES -> pipeline.getBiomeChoice(x, y, z, request.seed(), target).biomeId();
                };
                if (raw instanceof SurfaceRule rule) raw = rule.resolve(column.context(y));
                Object value = json(raw, work);
                values.add(value);
                if (value instanceof Number number) stats.add(number.doubleValue());
                else if (value instanceof String text) histogram.merge(text, 1, Integer::sum);
                if (surfaceNeeded) surfaces.add(surface);
                if (request.kind() == Kind.OVERVIEW) {
                    materials.add(json(column.terrainBlock(surface), work));
                    biomes.add(pipeline.getBiomeChoice(x, surface, z, request.seed(), target).biomeId());
                    for (Map.Entry<String, List<Object>> field : fields.entrySet()) {
                        field.getValue().add(json(column.sampleField(field.getKey(), surface), work));
                    }
                }
            }
            progress.accept(0.85 * (row + 1) / request.height());
        }
        result.put("values", values);
        result.put("statistics", stats.value());
        if (!histogram.isEmpty()) result.put("histogram", histogram);
        if (!surfaces.isEmpty()) result.put("surfaceHeights", surfaces);
        if (request.kind() == Kind.POINT) {
            result.put("value", values.getFirst());
            result.put("coordinate", Map.of("x", request.bounds().minX(), "y", request.atSurface() ? surfaces.getFirst() : request.bounds().minY(),
                "z", request.bounds().minZ()));
        }
        if (request.kind() == Kind.OVERVIEW) {
            result.put("materials", materials);
            result.put("biomes", biomes);
            result.put("fields", fields);
            result.put("heightStatistics", stats.value());
        }
        List<Map<String, Object>> featureCandidates = List.of();
        if (request.kind() == Kind.FEATURES || request.kind() == Kind.OVERVIEW) {
            Features features = features(pipeline, request, target, work);
            featureCandidates = features.candidates();
            result.put("featureCandidates", featureCandidates);
            result.put("featureCoverage", features.coverage());
        }
        if (request.image() && request.kind() != Kind.POINT) {
            work.check();
            result.put("image", Map.of("mimeType", "image/svg+xml", "width", request.width(), "height", request.height(),
                "content", svg(values, request, stats, featureCandidates, work), "label", imageLabel(request),
                "colorScale", stats.value(), "legend", legend(histogram)));
        }
        work.check();
        result.put("elapsedMillis", Math.max(0, (System.nanoTime() - started) / 1_000_000));
        progress.accept(1);
        return result;
    }

    private Map<String, Object> metadata(Stamp stamp, Request request, WorldInfo target) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectId", stamp.projectId());
        result.put("revision", stamp.revision());
        result.put("contentHash", stamp.contentHash());
        result.put("seed", Long.toString(request.seed()));
        result.put("kind", request.kind().name().toLowerCase(Locale.ROOT));
        result.put("field", switch (request.kind()) {
            case POINT, FIELD -> request.field();
            case HEIGHTMAP, FEATURES, OVERVIEW -> "surface_height";
            case DENSITY -> "density";
            case MATERIALS -> "material";
            case BIOMES -> "biome";
        });
        result.put("nodeId", request.nodeId());
        result.put("socket", request.socket());
        result.put("bounds", request.bounds().value());
        result.put("width", request.width());
        result.put("height", request.height());
        result.put("plane", request.plane().name().toLowerCase(Locale.ROOT));
        result.put("layout", "row_major");
        result.put("coordinateUnits", "blocks");
        result.put("horizontalAxis", request.plane() == Plane.ZY ? "z" : "x");
        result.put("verticalAxis", request.plane() == Plane.XZ ? "z" : "y");
        result.put("horizontalStep", request.horizontalStep());
        result.put("verticalStep", request.verticalStep());
        result.put("atSurface", request.atSurface());
        result.put("surfaceDefinition", "top_solid_before_decoration");
        result.put("target", Map.of("name", target.getName(), "uid", target.getUID().toString(),
            "environment", target.getEnvironment().name(), "minY", target.getMinHeight(), "maxY", target.getMaxHeight()));
        result.put("source", "compiled_terrain_pipeline");
        result.put("limitations", List.of("Samples Describe The Compiled Hybrid Evaluator Before Vanilla Decoration And World Mutation"));
        return result;
    }

    private Features features(TerrainPipeline pipeline, Request request, WorldInfo world, Work work) {
        int minChunkX = Math.floorDiv((int) Math.floor(request.bounds().minX()), 16);
        int maxChunkX = Math.floorDiv((int) Math.floor(request.bounds().maxX()), 16);
        int minChunkZ = Math.floorDiv((int) Math.floor(request.bounds().minZ()), 16);
        int maxChunkZ = Math.floorDiv((int) Math.floor(request.bounds().maxZ()), 16);
        long chunks = (long) (maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1);
        if (request.kind() == Kind.FEATURES && chunks > MAX_FEATURE_CHUNKS) {
            throw new IllegalArgumentException("Feature Map Exceeds " + MAX_FEATURE_CHUNKS + " Chunks. Reduce Sampling Bounds");
        }
        int stride = request.kind() == Kind.OVERVIEW ? Math.max(1, (int) Math.ceil(Math.sqrt((double) chunks / OVERVIEW_FEATURE_CHUNKS))) : 1;
        if (request.kind() == Kind.OVERVIEW) {
            while (((long) maxChunkX - minChunkX + stride) / stride * (((long) maxChunkZ - minChunkZ + stride) / stride) > OVERVIEW_FEATURE_CHUNKS) stride *= 2;
        }
        List<Map<String, Object>> candidates = new ArrayList<>();
        Map<Long, TerrainPipeline.Column> columns = new HashMap<>();
        FeatureCandidates.Terrain terrain = new FeatureCandidates.Terrain() {
            private TerrainPipeline.Column column(int x, int z) {
                work.check();
                long key = (long) x << 32 ^ (z & 0xffffffffL);
                return columns.computeIfAbsent(key, ignored -> pipeline.column(x, z, request.seed(), world));
            }

            @Override public int surface(int x, int z) { return column(x, z).surfaceHeight(); }
            @Override public Material block(int x, int y, int z) {
                var column = column(x, z);
                return column.terrainBlock(y).getMaterial();
            }
            @Override public boolean inside(int x, int y, int z) { return y >= world.getMinHeight() && y < world.getMaxHeight(); }
        };
        int sampledChunks = 0;
        for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ += stride) {
            for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX += stride) {
                work.check();
                columns.clear();
                FeatureCandidates.plan(pipeline, world, chunkX, chunkZ, terrain, () -> {
                    work.check();
                    return false;
                }, candidate -> {
                    work.check();
                    if (candidate.x() < request.bounds().minX() || candidate.x() > request.bounds().maxX()
                        || candidate.z() < request.bounds().minZ() || candidate.z() > request.bounds().maxZ()) return;
                    if (candidates.size() >= MAX_CANDIDATES) {
                        throw new IllegalArgumentException("Feature Map Exceeds " + MAX_CANDIDATES + " Candidates. Reduce Sampling Bounds");
                    }
                    Map<String, Object> value = new LinkedHashMap<>(placement(candidate.placement()));
                    value.put("x", candidate.x());
                    value.put("y", candidate.y());
                    value.put("z", candidate.z());
                    value.put("seed", Long.toString(candidate.seed()));
                    candidates.add(value);
                });
                sampledChunks++;
            }
        }
        return new Features(candidates, Map.of("totalChunks", chunks,
            "sampledChunks", sampledChunks, "chunkStride", stride, "complete", stride == 1,
            "minY", world.getMinHeight(), "maxY", world.getMaxHeight(),
            "meaning", "Shared Runtime Placement Candidates Before Feature Geometry And World Mutation"));
    }

    private record Features(List<Map<String, Object>> candidates, Map<String, Object> coverage) {
    }

    private static Object json(Object value, Work work) {
        work.value();
        if (value == null) return null;
        if (value instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) throw new IllegalStateException("Sample Produced A Nonfinite Value");
            return number;
        }
        if (value instanceof Boolean) return value;
        if (value instanceof String text) {
            work.text(text.length());
            return text;
        }
        if (value instanceof Material material) return material.getKey().toString();
        if (value instanceof BlockData block) return block.getAsString();
        if (value instanceof Biome biome) return "minecraft:" + biome.name().toLowerCase(Locale.ROOT);
        if (value instanceof BlockState block) return block.id();
        if (value instanceof BiomeId biome) return biome.id();
        if (value instanceof HeightField height) return json(height.height(), work);
        if (value instanceof DensityField density) return json(density.density(), work);
        if (value instanceof Mask mask) return mask.matches();
        if (value instanceof SurfaceLayer layer) return Map.of("topBlock", layer.topBlock(), "fillerBlock", layer.fillerBlock(), "depth", layer.depth());
        if (value instanceof StructurePlacement structure) return Map.of("structureId", structure.structureId(), "spacing", structure.spacing(),
            "separation", structure.separation(), "salt", structure.salt(), "yOffset", structure.yOffset());
        if (value instanceof SpawnTable spawn) return Map.of("entityType", spawn.entityType(), "weight", spawn.weight(),
            "minGroupSize", spawn.minGroupSize(), "maxGroupSize", spawn.maxGroupSize(), "category", spawn.category());
        if (value instanceof BiomeChoice biome) return Map.of("biomeId", biome.biomeId(), "vanillaFeatures", biome.keepVanillaFeatures(),
            "vanillaStructures", biome.keepVanillaStructures(), "vanillaSpawns", biome.keepVanillaSpawns());
        if (value instanceof FeaturePlacement placement) return placement(placement);
        if (value instanceof FeaturePlacement.Feature feature) return Map.of("kind", feature.kind().name().toLowerCase(Locale.ROOT),
            "block", feature.block() == null ? "" : feature.block().getKey().toString(), "reference", feature.reference() == null ? "" : feature.reference(), "size", feature.size());
        if (value instanceof List<?> list) {
            if (list.size() > MAX_CANDIDATES) throw new IllegalArgumentException("Sample Collection Exceeds Budget");
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) result.add(json(item, work));
            return result;
        }
        if (value instanceof Map<?, ?> map) {
            if (map.size() > MAX_CANDIDATES) throw new IllegalArgumentException("Sample Collection Exceeds Budget");
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> item : map.entrySet()) result.put(String.valueOf(item.getKey()), json(item.getValue(), work));
            return result;
        }
        if (value instanceof Enum<?> enumeration) return enumeration.name().toLowerCase(Locale.ROOT);
        throw new IllegalArgumentException("Sample Value Is Not Serializable: " + value.getClass().getSimpleName());
    }

    private static Map<String, Object> placement(FeaturePlacement value) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", value.feature().kind().name().toLowerCase(Locale.ROOT));
        result.put("block", value.feature().block() == null ? "" : value.feature().block().getKey().toString());
        result.put("reference", value.feature().reference() == null ? "" : value.feature().reference());
        result.put("size", value.feature().size());
        result.put("count", value.count());
        result.put("chance", value.chance());
        result.put("minY", value.minY());
        result.put("maxY", value.maxY());
        result.put("biome", value.biome() == null ? "" : value.biome());
        result.put("generationStep", value.generationStep());
        result.put("spacing", value.spacing());
        result.put("salt", Long.toString(value.salt()));
        result.put("anchor", value.rules().anchor().name().toLowerCase(Locale.ROOT));
        result.put("clusterSize", value.rules().clusterSize());
        result.put("clusterRadius", value.rules().clusterRadius());
        result.put("minSpacing", value.rules().minSpacing());
        result.put("boundFields", value.rules().fields().keySet().stream().sorted().toList());
        return result;
    }

    private static String imageLabel(Request request) {
        return request.kind().name().toLowerCase(Locale.ROOT) + " " + request.plane().name() + " In Blocks";
    }

    private static Map<String, String> legend(Map<String, Integer> histogram) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String category : histogram.keySet()) result.put(category, categoryColor(category));
        return result;
    }

    private static String categoryColor(String key) {
        return String.format(Locale.ROOT, "#%06x", 0x404040 | key.hashCode() & 0xbfbfbf);
    }

    private static String svg(List<Object> values, Request request, Stats stats, List<Map<String, Object>> candidates, Work work) {
        int width = request.width();
        int height = request.height();
        StringBuilder image = new StringBuilder(values.size() * 55);
        image.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width).append("\" height=\"").append(height)
            .append("\" viewBox=\"0 0 ").append(width).append(' ').append(height).append("\" shape-rendering=\"crispEdges\">");
        Map<String, String> colors = new LinkedHashMap<>();
        for (int index = 0; index < values.size(); index++) {
            if (index % width == 0) work.check();
            Object value = values.get(index);
            String color;
            if (value instanceof Number number) {
                double ratio = stats.max == stats.min ? 0.5 : (number.doubleValue() - stats.min) / (stats.max - stats.min);
                int red = (int) Math.round(35 + 210 * ratio);
                int green = (int) Math.round(70 + 135 * (1 - Math.abs(ratio * 2 - 1)));
                int blue = (int) Math.round(225 - 180 * ratio);
                color = String.format(Locale.ROOT, "#%02x%02x%02x", red, green, blue);
            } else {
                String key = value == null ? "null" : String.valueOf(value);
                color = colors.computeIfAbsent(key, WorldGenSampler::categoryColor);
            }
            image.append("<rect x=\"").append(index % width).append("\" y=\"").append(index / width)
                .append("\" width=\"1\" height=\"1\" fill=\"").append(color).append("\"/>");
        }
        double spanX = request.bounds().maxX() - request.bounds().minX();
        double spanZ = request.bounds().maxZ() - request.bounds().minZ();
        if (request.plane() == Plane.XZ && spanX > 0 && spanZ > 0) {
            for (Map<String, Object> candidate : candidates) {
                work.check();
                double x = (((Number) candidate.get("x")).doubleValue() - request.bounds().minX()) / spanX * (width - 1) + 0.5;
                double z = (((Number) candidate.get("z")).doubleValue() - request.bounds().minZ()) / spanZ * (height - 1) + 0.5;
                image.append("<circle cx=\"").append(x).append("\" cy=\"").append(z)
                    .append("\" r=\"0.8\" fill=\"#ffffff\" stroke=\"#101820\" stroke-width=\"0.25\"/>");
            }
        }
        return image.append("</svg>").toString();
    }

    private static final class Work {
        private final long deadline;
        private final BooleanSupplier cancelled;
        private int values = 1_000_000;
        private int characters = 8_000_000;

        private Work(long deadline, BooleanSupplier cancelled) {
            this.deadline = deadline;
            this.cancelled = cancelled;
        }

        private void value() {
            check();
            if (--values < 0) throw new IllegalArgumentException("Sampling Output Exceeds Value Budget. Reduce Resolution Or Bounds");
        }

        private void text(int count) {
            characters -= count;
            if (characters < 0) throw new IllegalArgumentException("Sampling Output Exceeds Text Budget. Reduce Resolution Or Bounds");
        }

        private void check() {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("WorldGen Sampling Cancelled");
            if (System.nanoTime() - deadline >= 0) throw new IllegalStateException("WorldGen Sampling Budget Exceeded. Reduce Resolution Or Bounds");
        }
    }

    private static final class Stats {
        private int count;
        private double min = Double.POSITIVE_INFINITY;
        private double max = Double.NEGATIVE_INFINITY;
        private double mean;

        private void add(double value) {
            min = Math.min(min, value);
            max = Math.max(max, value);
            mean += (value - mean) / ++count;
        }

        private Map<String, Object> value() {
            return count == 0 ? Map.of("count", 0) : Map.of("count", count, "min", min, "max", max, "mean", mean);
        }
    }
}
