package restudio.resync.worldgen.pipeline;

import restudio.resync.worldgen.data.WorldGenNode;

import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class SurfaceNodes {
    private SurfaceNodes() {
    }

    public static PipelineNode compile(String type, WorldGenNode node) {
        Map<String, Object> values = Collections.unmodifiableMap(new HashMap<>(node.getInputValues()));
        return switch (type) {
            case "surface_height" -> (context, upstreams) -> surface(upstreams, context).surfaceHeight();
            case "surface_depth" -> (context, upstreams) -> surface(upstreams, context).depth();
            case "surface_slope" -> (context, upstreams) -> surface(upstreams, context).slope();
            case "surface_normal" -> normal(values);
            case "fluid_depth" -> (context, upstreams) -> surface(upstreams, context).fluidDepth();
            case "surface_biome" -> (context, upstreams) -> surface(upstreams, context).biomeId();
            case "biome_filter" -> biomeFilter(values);
            case "block_state" -> blockState(values);
            case "surface_rule" -> layers(values);
            case "material_layer" -> layer(values);
            case "height_band" -> (context, upstreams) -> between(context.y(), number(values, upstreams, "min", 0f), number(values, upstreams, "max", 320f));
            case "slope_mask" -> (context, upstreams) -> between(surface(upstreams, context).slope(), number(values, upstreams, "min", 0f), number(values, upstreams, "max", 1f));
            case "beach_rule" -> beach(values);
            case "underwater_rule" -> underwater(values);
            case "snow_rule" -> snow(values);
            case "output_block" -> output(values);
            default -> null;
        };
    }

    private static PipelineNode normal(Map<String, Object> values) {
        String resident = axis(values.getOrDefault("axis", "y"));
        return (context, upstreams) -> {
            String axis = upstreams.containsKey("axis") ? axis(input(values, upstreams, "axis", "y")) : resident;
            SurfaceContext surface = surface(upstreams, context);
            return switch (axis) {
                case "x" -> surface.normalX();
                case "y" -> surface.normalY();
                case "z" -> surface.normalZ();
                default -> throw new IllegalStateException("Surface Normal Axis Must Be X, Y Or Z");
            };
        };
    }

    private static PipelineNode biomeFilter(Map<String, Object> values) {
        String resident = biomeId(values.getOrDefault("biome", "minecraft:plains"));
        return (context, upstreams) -> {
            String expected = upstreams.containsKey("biome") ? biomeId(input(values, upstreams, "biome", resident)) : resident;
            return expected.equals(surface(upstreams, context).biomeId());
        };
    }

    private static PipelineNode blockState(Map<String, Object> values) {
        SurfaceRule block = SurfaceRule.block(values.getOrDefault("block", "minecraft:stone"));
        return (context, upstreams) -> {
            if (upstreams.containsKey("block")) {
                throw new IllegalStateException("Block State Requires A Literal Block State. Select Between Compiled Block State Nodes");
            }
            return block;
        };
    }

    private static PipelineNode layers(Map<String, Object> values) {
        SurfaceRule top = literal(values, "top", "minecraft:grass_block");
        SurfaceRule filler = literal(values, "filler", "minecraft:dirt");
        SurfaceRule resident = SurfaceRule.layers(top, filler, depth(values, Map.of(), 3));
        return (context, upstreams) -> upstreams.containsKey("top") || upstreams.containsKey("filler") || upstreams.containsKey("depth")
                ? SurfaceRule.layers(block(upstreams, "top", top), block(upstreams, "filler", filler), depth(values, upstreams, 3)) : resident;
    }

    private static PipelineNode layer(Map<String, Object> values) {
        SurfaceRule block = literal(values, "block", "minecraft:stone");
        SurfaceRule resident = SurfaceRule.layer(block, depth(values, Map.of(), 3));
        return (context, upstreams) -> layer(values, upstreams, "block", block, resident, 3);
    }

    private static PipelineNode beach(Map<String, Object> values) {
        SurfaceRule sand = literal(values, "sand", "minecraft:sand");
        SurfaceRule resident = SurfaceRule.layer(sand, depth(values, Map.of(), 3));
        return (context, upstreams) -> {
            SurfaceContext surface = surface(upstreams, context);
            boolean match = between(surface.surfaceHeight(), number(values, upstreams, "min_y", 61f), number(values, upstreams, "max_y", 65f))
                    && surface.fluidDepth() <= number(values, upstreams, "max_fluid_depth", 2f);
            return match ? layer(values, upstreams, "sand", sand, resident, 3) : SurfaceRule.NONE;
        };
    }

    private static PipelineNode underwater(Map<String, Object> values) {
        SurfaceRule block = literal(values, "block", "minecraft:gravel");
        SurfaceRule resident = SurfaceRule.layer(block, depth(values, Map.of(), 3));
        return (context, upstreams) -> surface(upstreams, context).fluidDepth() >= number(values, upstreams, "min_fluid_depth", 1f)
                ? layer(values, upstreams, "block", block, resident, 3) : SurfaceRule.NONE;
    }

    private static PipelineNode snow(Map<String, Object> values) {
        SurfaceRule block = literal(values, "block", "minecraft:snow_block");
        SurfaceRule resident = SurfaceRule.layer(block, depth(values, Map.of(), 1));
        return (context, upstreams) -> {
            SurfaceContext surface = surface(upstreams, context);
            String biome = surface.biomeId();
            boolean match = surface.surfaceHeight() >= number(values, upstreams, "min_y", 120f)
                    || biome.contains("snow") || biome.contains("frozen") || biome.contains("ice");
            return match ? layer(values, upstreams, "block", block, resident, 1) : SurfaceRule.NONE;
        };
    }

    private static PipelineNode output(Map<String, Object> values) {
        Object y = values.getOrDefault("y", 0f);
        if (!(y instanceof Number number) || !Float.isFinite(number.floatValue()) || number.floatValue() != 0f) {
            throw new CompilationException("Output Block Supports Y Zero Only. Vertical Placement Requires A Placement Stage");
        }
        SurfaceRule block = literal(values, "block", null);
        return (context, upstreams) -> {
            if (upstreams.containsKey("y")) {
                throw new IllegalStateException("Output Block Does Not Support A Connected Y. Vertical Placement Requires A Placement Stage");
            }
            return number(values, upstreams, "replace", 1f) > 0f ? block(upstreams, "block", block) : SurfaceRule.NONE;
        };
    }

    private static SurfaceRule literal(Map<String, Object> values, String pin, Object fallback) {
        return SurfaceRule.block(values.getOrDefault(pin, fallback));
    }

    private static SurfaceRule layer(Map<String, Object> values, Map<String, PipelineNode> upstreams, String pin,
                                     SurfaceRule fallback, SurfaceRule resident, int depth) {
        return upstreams.containsKey(pin) || upstreams.containsKey("depth")
                ? SurfaceRule.layer(block(upstreams, pin, fallback), depth(values, upstreams, depth)) : resident;
    }

    private static SurfaceRule block(Map<String, PipelineNode> upstreams, String pin, SurfaceRule fallback) {
        Object value = TerrainPipeline.input(upstreams, pin, fallback);
        if (value instanceof SurfaceRule rule) return rule;
        if (value == null) return SurfaceRule.NONE;
        throw new IllegalStateException("Surface Block Input Requires A Compiled Block State Or Surface Rule: " + pin);
    }

    private static SurfaceContext surface(Map<String, PipelineNode> upstreams, EvalContext context) {
        return TerrainPipeline.surfaceContext(upstreams, context);
    }

    private static Object input(Map<String, Object> values, Map<String, PipelineNode> upstreams, String pin, Object fallback) {
        return TerrainPipeline.input(upstreams, pin, values.getOrDefault(pin, fallback));
    }

    private static float number(Map<String, Object> values, Map<String, PipelineNode> upstreams, String pin, float fallback) {
        Object value = input(values, upstreams, pin, fallback);
        if (!(value instanceof Number number) || !Float.isFinite(number.floatValue())) {
            throw new IllegalStateException("Surface Input Requires A Finite Number: " + pin);
        }
        return number.floatValue();
    }

    private static int depth(Map<String, Object> values, Map<String, PipelineNode> upstreams, int fallback) {
        return Math.max(0, Math.round(number(values, upstreams, "depth", fallback)));
    }

    private static boolean between(float value, float minimum, float maximum) {
        return value >= minimum && value <= maximum;
    }

    private static String axis(Object value) {
        String axis = String.valueOf(value).toLowerCase(Locale.ROOT);
        if (!axis.equals("x") && !axis.equals("y") && !axis.equals("z")) {
            throw new CompilationException("Surface Normal Axis Must Be X, Y Or Z");
        }
        return axis;
    }

    private static String biomeId(Object value) {
        return TerrainPipeline.normalizeBiomeId(value instanceof BiomeChoice choice ? choice.biomeId() : value);
    }
}
