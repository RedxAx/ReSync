package restudio.resync.worldgen.runtime;

import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.block.data.BlockData;

import restudio.resync.worldgen.pipeline.BiomeChoice;
import restudio.resync.worldgen.pipeline.EvalContext;
import restudio.resync.worldgen.pipeline.SurfaceRule;
import restudio.resync.worldgen.pipeline.TerrainPipeline;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleSupplier;

public record PlacementRules(Map<String, Field> fields, Anchor anchor, int clusterSize, int clusterRadius, int minSpacing) {
    public static final PlacementRules DEFAULT = new PlacementRules(Map.of(), Anchor.AUTO, 1, 0, 0);

    public PlacementRules {
        Map<String, Field> bound = new HashMap<>(fields);
        Field substrate = bound.get("substrate");
        if (substrate != null) {
            Map<String, Substrate> materials = new ConcurrentHashMap<>();
            bound.put("substrate", (pipeline, context) -> {
                Object value = substrate.sample(pipeline, context);
                if (value instanceof Material material) return new Substrate(true, material);
                if (value instanceof BlockData data) return new Substrate(true, data.getMaterial());
                if (value instanceof SurfaceRule rule) {
                    BlockData data = rule.resolve(pipeline.surfaceContext(context));
                    return new Substrate(true, data == null ? null : data.getMaterial());
                }
                String id = value == null ? "" : String.valueOf(value).trim();
                return materials.computeIfAbsent(id, key -> new Substrate(!key.isEmpty(), key.isEmpty() ? null : Material.matchMaterial(key)));
            });
        }
        fields = Map.copyOf(bound);
        if (anchor == null || clusterSize < 1 || clusterSize > 64 || clusterRadius < 0 || clusterRadius > 64 || minSpacing < 0 || minSpacing > 256) {
            throw new IllegalArgumentException("Invalid Placement Settings");
        }
    }

    public static PlacementRules literals(Map<String, Object> values) {
        Map<String, Field> fields = new HashMap<>();
        values.forEach((pin, value) -> fields.put(pin, (pipeline, context) -> value));
        return configured(fields, values);
    }

    public static PlacementRules configured(Map<String, Field> fields, Map<String, Object> values) {
        Anchor anchor;
        try {
            anchor = Anchor.valueOf(String.valueOf(values.getOrDefault("anchor", "auto")).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Unsupported Placement Anchor");
        }
        return new PlacementRules(fields, anchor, setting(values, "cluster_size", 1), setting(values, "cluster_radius", 0), setting(values, "min_spacing", 0));
    }

    private static int setting(Map<String, Object> values, String pin, int fallback) {
        Object value = values.get(pin);
        if (value == null) return fallback;
        if (!(value instanceof Number number) || !Float.isFinite(number.floatValue())) {
            throw new IllegalArgumentException("Invalid Placement " + pin);
        }
        return Math.round(number.floatValue());
    }

    private record Substrate(boolean required, Material material) {
    }

    @FunctionalInterface
    public interface Field {
        Object sample(TerrainPipeline pipeline, EvalContext context);
    }

    public enum Anchor {
        AUTO, SURFACE, UNDERGROUND, SUBMERGED
    }

    public Object value(String pin, TerrainPipeline pipeline, EvalContext context, Object fallback) {
        Field field = fields.get(pin);
        return field == null ? fallback : field.sample(pipeline, context);
    }

    public float number(String pin, TerrainPipeline pipeline, EvalContext context, float fallback) {
        Object value = value(pin, pipeline, context, fallback);
        if (value instanceof Number number && Float.isFinite(number.floatValue())) {
            return number.floatValue();
        }
        return fallback;
    }

    private boolean enabled(String pin, TerrainPipeline pipeline, EvalContext context, boolean fallback) {
        Object value = value(pin, pipeline, context, fallback);
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number number) return number.doubleValue() > 0;
        return value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }

    public boolean matches(TerrainPipeline pipeline, EvalContext context, double slope, Material substrate) {
        return matches(pipeline, context, () -> slope, substrate);
    }

    public boolean matches(TerrainPipeline pipeline, EvalContext context, DoubleSupplier slope, Material substrate) {
        if (!enabled("mask", pipeline, context, true) || !enabled("filter", pipeline, context, true)
            || enabled("exclusion", pipeline, context, false)) {
            return false;
        }
        float minSlope = number("min_slope", pipeline, context, 0);
        float maxSlope = number("max_slope", pipeline, context, 90);
        if (minSlope > maxSlope) return false;
        if (minSlope > 0 || maxSlope < 90) {
            double measured = slope.getAsDouble();
            if (!Double.isFinite(measured) || measured < minSlope || measured > maxSlope) return false;
        }
        Object required = value("substrate", pipeline, context, "");
        if (required instanceof Substrate condition) return !condition.required() || substrate == condition.material();
        if (required instanceof Material material) return substrate == material;
        String id = required == null ? "" : String.valueOf(required).trim();
        return id.isEmpty() || substrate == Material.matchMaterial(id);
    }

    public static String biomeId(Object value) {
        if (value instanceof BiomeChoice choice) return choice.biomeId();
        if (value instanceof Biome biome) return TerrainPipeline.normalizeBiomeId(biome.name());
        return value == null || String.valueOf(value).isBlank() ? "" : TerrainPipeline.normalizeBiomeId(value);
    }

    public float density(TerrainPipeline pipeline, EvalContext context) {
        return Math.clamp(number("density", pipeline, context, 1), 0, 1);
    }
}
