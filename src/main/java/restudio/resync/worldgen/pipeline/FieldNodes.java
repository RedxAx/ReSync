package restudio.resync.worldgen.pipeline;

import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.noise.FastNoiseLite;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class FieldNodes {
    private static final ThreadLocal<LinkedHashMap<WarpKey, FastNoiseLite>> WARPS = ThreadLocal.withInitial(() -> new LinkedHashMap<>(32, 0.75f, true));
    private static final ThreadLocal<LinkedHashMap<CellKey, List<CellCenter>>> CELLS = ThreadLocal.withInitial(() -> new LinkedHashMap<>(32, 0.75f, true));

    private FieldNodes() {
    }

    public static PipelineNode compile(String type, WorldGenNode node) {
        Config config = new Config(node.getInputValues());
        return switch (type) {
            case "world_x" -> (context, upstreams) -> context.x();
            case "world_y" -> (context, upstreams) -> context.y();
            case "world_z" -> (context, upstreams) -> context.z();
            case "named_field" -> named(config);
            case "seed_offset" -> seedOffset(config);
            case "output_field" -> {
                Input value = config.number("value", 0f);
                yield (context, upstreams) -> value.get(upstreams);
            }
            case "sample_2d", "sample_3d", "sample_field" -> sample(config, type.equals("sample_2d"));
            case "coordinate_scale", "coordinate_offset", "coordinate_rotate" -> transform(config, type);
            case "domain_warp_gradient", "domain_warp_simplex" -> warp(config, type.equals("domain_warp_gradient"));
            case "spaced_centers" -> centers(config);
            case "curve", "spline" -> curve(config, type.equals("spline"));
            case "smoothstep" -> smoothstep(config);
            case "lerp" -> lerp(config);
            case "power" -> binary(config, "base", "exponent", 0f, 1f, (a, b, upstreams) -> (float) Math.pow(a, b));
            case "divide" -> binary(config, "a", "b", 0f, 1f, (a, b, upstreams) -> b == 0f ? 0f : a / b);
            case "smooth_min", "smooth_max" -> smooth(config, type.equals("smooth_max"), false);
            case "threshold" -> threshold(config);
            case "range" -> range(config);
            case "and", "or" -> logic(config, type.equals("and"));
            case "not" -> {
                Input value = config.input("in", false);
                yield (context, upstreams) -> !truth(value.value(upstreams));
            }
            case "select_float", "select_density", "select_block", "select_surface", "select_biome" -> select(config, type.substring(7));
            case "ordered_rules_float", "ordered_rules_density", "ordered_rules_block", "ordered_rules_surface", "ordered_rules_biome" -> rules(config, type.substring(14));
            case "density_union" -> binary(config, "a", "b", 0f, 0f, (a, b, upstreams) -> Math.max(a, b));
            case "density_intersection" -> binary(config, "a", "b", 0f, 0f, (a, b, upstreams) -> Math.min(a, b));
            case "density_subtract" -> binary(config, "a", "b", 0f, 0f, (a, b, upstreams) -> Math.min(a, -b));
            case "density_smooth_union" -> smooth(config, true, false);
            case "density_smooth_intersection" -> smooth(config, false, false);
            case "density_smooth_subtract" -> smooth(config, false, true);
            default -> null;
        };
    }

    private static PipelineNode named(Config config) {
        Object value = config.values.get("name");
        if (!(value instanceof String name) || name.isBlank()) throw new IllegalArgumentException("Named Field Requires A Literal Name");
        return (context, upstreams) -> {
            if (upstreams.containsKey("name")) throw new IllegalArgumentException("Named Field Name Must Be Literal Configuration");
            return TerrainPipeline.namedField(upstreams, context, name, 0f);
        };
    }

    private static PipelineNode seedOffset(Config config) {
        Input source = config.number("in", 0f);
        Input offset = config.integer("offset", 0L);
        return (context, upstreams) -> source.sample(upstreams, new EvalContext(context.x(), context.y(), context.z(), context.seed() + offset.longValue(upstreams), context.worldInfo()));
    }

    private static PipelineNode sample(Config config, boolean planar) {
        Input source = config.number("source", 0f);
        Input x = config.optionalNumber("x");
        Input y = config.optionalNumber("y");
        Input z = config.optionalNumber("z");
        return (context, upstreams) -> source.sample(upstreams, at(context, x.get(upstreams, context.x()), planar ? 0f : y.get(upstreams, context.y()), z.get(upstreams, context.z())));
    }

    private static PipelineNode transform(Config config, String type) {
        Input source = config.number("source", 0f);
        boolean scale = type.equals("coordinate_scale");
        boolean rotate = type.equals("coordinate_rotate");
        String prefix = scale ? "scale_" : rotate ? "angle_" : "offset_";
        Input x = config.number(prefix + "x", scale ? 1f : 0f);
        Input y = config.number(prefix + "y", scale ? 1f : 0f);
        Input z = config.number(prefix + "z", scale ? 1f : 0f);
        return (context, upstreams) -> {
            float px = context.x();
            float py = context.y();
            float pz = context.z();
            if (scale) {
                px *= x.get(upstreams);
                py *= y.get(upstreams);
                pz *= z.get(upstreams);
            } else if (rotate) {
                double ax = Math.toRadians(x.get(upstreams));
                double ay = Math.toRadians(y.get(upstreams));
                double az = Math.toRadians(z.get(upstreams));
                float ry = (float) (py * Math.cos(ax) - pz * Math.sin(ax));
                pz = (float) (py * Math.sin(ax) + pz * Math.cos(ax));
                py = ry;
                float rx = (float) (px * Math.cos(ay) + pz * Math.sin(ay));
                pz = (float) (-px * Math.sin(ay) + pz * Math.cos(ay));
                px = rx;
                rx = (float) (px * Math.cos(az) - py * Math.sin(az));
                py = (float) (px * Math.sin(az) + py * Math.cos(az));
                px = rx;
            } else {
                px += x.get(upstreams);
                py += y.get(upstreams);
                pz += z.get(upstreams);
            }
            return source.sample(upstreams, at(context, px, py, pz));
        };
    }

    private static PipelineNode warp(Config config, boolean gradient) {
        Input source = config.number("source", 0f);
        Input frequency = config.number("frequency", 0.01f);
        Input amplitude = config.number("amplitude", 1f);
        Input seed = config.seed();
        FastNoiseLite.DomainWarpType algorithm = gradient ? FastNoiseLite.DomainWarpType.BasicGrid : FastNoiseLite.DomainWarpType.OpenSimplex2;
        return (context, upstreams) -> {
            int noiseSeed = Long.hashCode(context.seed() + seed.longValue(upstreams));
            float rate = frequency.get(upstreams);
            float strength = amplitude.get(upstreams);
            requireFinite(rate, "Frequency");
            requireFinite(strength, "Amplitude");
            WarpKey key = new WarpKey(noiseSeed, Float.floatToIntBits(rate), Float.floatToIntBits(strength), algorithm);
            LinkedHashMap<WarpKey, FastNoiseLite> samplers = WARPS.get();
            FastNoiseLite sampler = samplers.get(key);
            if (sampler == null) {
                sampler = new FastNoiseLite(noiseSeed);
                sampler.SetFrequency(rate);
                sampler.SetDomainWarpAmp(strength);
                sampler.SetDomainWarpType(algorithm);
                samplers.put(key, sampler);
                if (samplers.size() > 64) samplers.pollFirstEntry();
            }
            FastNoiseLite.Vector3 point = new FastNoiseLite.Vector3(context.x(), context.y(), context.z());
            sampler.DomainWarp(point);
            return source.sample(upstreams, at(context, point.x, point.y, point.z));
        };
    }

    private static PipelineNode centers(Config config) {
        Input spacing = config.number("spacing", 64f);
        Input jitter = config.number("jitter", 1f);
        Input seed = config.seed();
        Input chance = config.number("chance", 1f);
        return (context, upstreams) -> {
            float size = spacing.get(upstreams);
            float spread = jitter.get(upstreams);
            float probability = chance.get(upstreams);
            requireFinite(size, "Spacing");
            requireFinite(spread, "Jitter");
            requireFinite(probability, "Chance");
            if (size <= 0f) throw new IllegalArgumentException("Spacing Must Be Positive");
            if (spread < 0f || spread > 1f) throw new IllegalArgumentException("Jitter Must Be Between 0 And 1");
            long cellX = cell(context.x(), size);
            long cellZ = cell(context.z(), size);
            long salt = context.seed() + seed.longValue(upstreams);
            CellKey key = new CellKey(salt, Float.floatToIntBits(size), Float.floatToIntBits(spread), cellX, cellZ);
            List<CellCenter> neighborhood = neighborhood(key, size, spread);
            double best = Double.POSITIVE_INFINITY;
            CellCenter nearest = neighborhood.getFirst();
            for (CellCenter center : neighborhood) {
                double deltaX = center.x - context.x();
                double deltaZ = center.z - context.z();
                double distance = deltaX * deltaX + deltaZ * deltaZ;
                if (distance < best) {
                    best = distance;
                    nearest = center;
                }
            }
            return new FieldCell((float) nearest.x, (float) nearest.z, (float) Math.sqrt(best), nearest.id, nearest.random, nearest.random < probability);
        };
    }

    private static List<CellCenter> neighborhood(CellKey key, float size, float spread) {
        LinkedHashMap<CellKey, List<CellCenter>> cache = CELLS.get();
        List<CellCenter> cached = cache.get(key);
        if (cached != null) return cached;
        List<CellCenter> centers = new ArrayList<>(25);
        String prefix = Long.toHexString(key.seed) + ":" + Integer.toHexString(key.spacing) + ":" + Integer.toHexString(key.jitter) + ":";
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                long cx = key.x + dx;
                long cz = key.z + dz;
                long hash = mix(key.seed ^ mix(cx) ^ Long.rotateLeft(mix(cz), 29));
                double px = (cx + 0.5d + (unit(hash) - 0.5d) * spread) * size;
                double pz = (cz + 0.5d + (unit(mix(hash)) - 0.5d) * spread) * size;
                float random = (mix(hash ^ 0x6a09e667f3bcc909L) >>> 40) * 0x1.0p-24f;
                centers.add(new CellCenter(px, pz, prefix + cx + ":" + cz, random));
            }
        }
        List<CellCenter> admitted = List.copyOf(centers);
        cache.put(key, admitted);
        if (cache.size() > 256) cache.pollFirstEntry();
        return admitted;
    }

    private static PipelineNode curve(Config config, boolean spline) {
        Input value = config.number("in", 0f);
        Curve curve = Curve.compile(config.values.getOrDefault("points", List.of(List.of(0f, 0f), List.of(1f, 1f))), spline);
        return (context, upstreams) -> {
            if (upstreams.containsKey("points")) throw new IllegalArgumentException("Curve Points Must Be Literal Configuration");
            return curve.sample(value.get(upstreams));
        };
    }

    private static PipelineNode smoothstep(Config config) {
        Input value = config.number("in", 0f);
        Input min = config.number("min", 0f);
        Input max = config.number("max", 1f);
        return (context, upstreams) -> {
            float low = min.get(upstreams);
            float high = max.get(upstreams);
            float x = value.get(upstreams);
            float t = high == low ? x >= high ? 1f : 0f : clamp((x - low) / (high - low));
            return t * t * (3f - 2f * t);
        };
    }

    private static PipelineNode lerp(Config config) {
        Input t = config.number("t", 0.5f);
        return binary(config, "a", "b", 0f, 1f, (a, b, upstreams) -> a + (b - a) * t.get(upstreams));
    }

    private static PipelineNode threshold(Config config) {
        Input value = config.number("in", 0f);
        Input threshold = config.number("threshold", 0f);
        return (context, upstreams) -> value.get(upstreams) >= threshold.get(upstreams);
    }

    private static PipelineNode range(Config config) {
        Input value = config.number("in", 0f);
        Input min = config.number("min", 0f);
        Input max = config.number("max", 1f);
        return (context, upstreams) -> {
            float number = value.get(upstreams);
            return number >= min.get(upstreams) && number <= max.get(upstreams);
        };
    }

    private static PipelineNode logic(Config config, boolean and) {
        Input a = config.input("a", false);
        Input b = config.input("b", false);
        return (context, upstreams) -> and ? truth(a.value(upstreams)) && truth(b.value(upstreams)) : truth(a.value(upstreams)) || truth(b.value(upstreams));
    }

    private static PipelineNode select(Config config, String type) {
        Input mask = config.input("mask", false);
        Input yes = config.typed("true_value", type);
        Input no = config.typed("false_value", type);
        return (context, upstreams) -> truth(mask.value(upstreams)) ? yes.sample(upstreams, context) : no.sample(upstreams, context);
    }

    private static PipelineNode rules(Config config, String type) {
        List<Rule> rules = new ArrayList<>();
        for (int i = 1; i <= 4; i++) rules.add(new Rule(config.input("mask_" + i, false), config.typed("value_" + i, type)));
        List<Rule> compiled = List.copyOf(rules);
        Input fallback = config.typed("fallback", type);
        return (context, upstreams) -> {
            if (type.equals("surface")) {
                List<SurfaceRule> surfaces = new ArrayList<>(5);
                for (Rule rule : compiled) {
                    if (truth(rule.mask.value(upstreams))) surfaces.add(surface(rule.value.sample(upstreams, context)));
                }
                surfaces.add(surface(fallback.sample(upstreams, context)));
                return SurfaceRule.sequence(surfaces);
            }
            for (Rule rule : compiled) {
                if (truth(rule.mask.value(upstreams))) return rule.value.sample(upstreams, context);
            }
            return fallback.sample(upstreams, context);
        };
    }

    private static SurfaceRule surface(Object value) {
        if (value instanceof SurfaceRule rule) return rule;
        throw new IllegalArgumentException("Surface Branch Requires A Compiled Surface Rule");
    }

    private static PipelineNode smooth(Config config, boolean max, boolean subtract) {
        Input width = config.number("smoothness", 1f);
        return binary(config, "a", "b", 0f, 0f, (a, b, upstreams) -> {
            float k = Math.max(0f, width.get(upstreams));
            if (subtract) b = -b;
            if (max) return -smoothMin(-a, -b, k);
            return smoothMin(a, b, k);
        });
    }

    private static PipelineNode binary(Config config, String aPin, String bPin, float aFallback, float bFallback, Binary function) {
        Input a = config.number(aPin, aFallback);
        Input b = config.number(bPin, bFallback);
        return (context, upstreams) -> function.apply(a.get(upstreams), b.get(upstreams), upstreams);
    }

    private static float smoothMin(float a, float b, float width) {
        if (width == 0f) return Math.min(a, b);
        float h = clamp(0.5f + 0.5f * (b - a) / width);
        return b + (a - b) * h - width * h * (1f - h);
    }

    private static EvalContext at(EvalContext context, float x, float y, float z) {
        requireFinite(x, "X");
        requireFinite(y, "Y");
        requireFinite(z, "Z");
        return new EvalContext(x, y, z, context.seed(), context.worldInfo());
    }

    private static boolean truth(Object value) {
        if (value instanceof Boolean bool) return bool;
        throw new IllegalArgumentException("Mask Requires A Boolean Value");
    }

    private static float clamp(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private static void requireFinite(float value, String name) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException(name + " Must Be Finite");
    }

    private static long cell(float coordinate, float spacing) {
        requireFinite(coordinate, "Coordinate");
        double value = Math.floor((double) coordinate / spacing);
        if (value <= Long.MIN_VALUE + 4d || value >= Long.MAX_VALUE - 4d) throw new IllegalArgumentException("Cell Coordinate Exceeds Supported Range");
        return (long) value;
    }

    private static long mix(long value) {
        value = (value ^ value >>> 30) * 0xbf58476d1ce4e5b9L;
        value = (value ^ value >>> 27) * 0x94d049bb133111ebL;
        return value ^ value >>> 31;
    }

    private static double unit(long value) {
        return (value >>> 11) * 0x1.0p-53;
    }

    private interface Binary {
        float apply(float a, float b, Map<String, PipelineNode> upstreams);
    }

    private record Rule(Input mask, Input value) {
    }

    private record WarpKey(int seed, int frequency, int amplitude, FastNoiseLite.DomainWarpType type) {
    }

    private record CellKey(long seed, int spacing, int jitter, long x, long z) {
    }

    private record CellCenter(double x, double z, String id, float random) {
    }

    private record Input(String pin, Object literal) {
        Object value(Map<String, PipelineNode> upstreams) {
            return TerrainPipeline.input(upstreams, pin, literal);
        }

        float get(Map<String, PipelineNode> upstreams, float fallback) {
            Object value = value(upstreams);
            if (value == null) return fallback;
            if (!(value instanceof Number number)) throw new IllegalArgumentException(pin + " Requires A Number");
            return number.floatValue();
        }

        float get(Map<String, PipelineNode> upstreams) {
            return get(upstreams, 0f);
        }

        long longValue(Map<String, PipelineNode> upstreams) {
            Object value = value(upstreams);
            if (!(value instanceof Number number)) throw new IllegalArgumentException(pin + " Requires A Numeric Seed");
            return number.longValue();
        }

        Object sample(Map<String, PipelineNode> upstreams, EvalContext context) {
            return TerrainPipeline.sample(upstreams, pin, context, literal);
        }
    }

    private static final class Config {
        private final Map<String, Object> values;

        private Config(Map<String, Object> values) {
            this.values = values == null ? Map.of() : new HashMap<>(values);
        }

        private Input input(String pin, Object fallback) {
            Object literal = values.get(pin);
            return new Input(pin, literal == null ? fallback : literal);
        }

        private Input number(String pin, float fallback) {
            Object literal = values.get(pin);
            return new Input(pin, literal == null ? fallback : number(literal, pin));
        }

        private Input optionalNumber(String pin) {
            Object literal = values.get(pin);
            return new Input(pin, literal == null ? null : number(literal, pin));
        }

        private Input seed() {
            return integer("seed", 0L);
        }

        private Input integer(String pin, long fallback) {
            Object literal = values.get(pin);
            if (literal == null) return new Input(pin, fallback);
            if (literal instanceof Number number) return new Input(pin, number.longValue());
            try {
                return new Input(pin, Long.parseLong(String.valueOf(literal)));
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException(pin + " Requires An Integer", exception);
            }
        }

        private Input typed(String pin, String type) {
            if (type.equals("float") || type.equals("density")) return number(pin, 0f);
            Object value = values.get(pin);
            if (value == null) value = type.equals("biome") ? "minecraft:plains" : "minecraft:stone";
            if (type.equals("surface") || type.equals("block")) value = SurfaceRule.block(value);
            if (type.equals("biome") && !(value instanceof BiomeChoice)) value = new BiomeChoice(TerrainPipeline.normalizeBiomeId(value), false, false, false);
            return new Input(pin, value);
        }

        private static float number(Object value, String pin) {
            float parsed;
            if (value instanceof Number number) parsed = number.floatValue();
            else {
                try {
                    parsed = Float.parseFloat(String.valueOf(value));
                } catch (NumberFormatException exception) {
                    throw new IllegalArgumentException(pin + " Requires A Number", exception);
                }
            }
            requireFinite(parsed, pin);
            return parsed;
        }
    }

    private record Curve(float[] x, float[] y, float[] slopes, boolean spline) {
        private static Curve compile(Object raw, boolean spline) {
            List<float[]> points = new ArrayList<>();
            if (raw instanceof String text) {
                if (text.length() > 65536) throw new IllegalArgumentException("Curve Point Configuration Is Too Large");
                for (String pair : text.split(",")) {
                    String[] values = pair.trim().split(":");
                    if (values.length != 2) throw new IllegalArgumentException("Curve Points Require X:Y Pairs");
                    points.add(new float[]{Config.number(values[0], "Curve X"), Config.number(values[1], "Curve Y")});
                }
            } else if (raw instanceof List<?> list) {
                if (list.size() < 2 || list.size() > 1024) throw new IllegalArgumentException("Curve Requires Between 2 And 1024 Points");
                for (Object item : list) {
                    if (item instanceof List<?> pair && pair.size() == 2) points.add(new float[]{Config.number(pair.get(0), "Curve X"), Config.number(pair.get(1), "Curve Y")});
                    else if (item instanceof Map<?, ?> pair && pair.containsKey("x") && pair.containsKey("y")) points.add(new float[]{Config.number(pair.get("x"), "Curve X"), Config.number(pair.get("y"), "Curve Y")});
                    else throw new IllegalArgumentException("Curve Points Require X And Y");
                }
            } else {
                throw new IllegalArgumentException("Curve Points Must Be A Literal List Or X:Y Pairs");
            }
            if (points.size() < 2 || points.size() > 1024) throw new IllegalArgumentException("Curve Requires Between 2 And 1024 Points");
            points.sort((a, b) -> Float.compare(a[0], b[0]));
            float[] x = new float[points.size()];
            float[] y = new float[points.size()];
            float[] slopes = new float[points.size()];
            for (int i = 0; i < points.size(); i++) {
                x[i] = points.get(i)[0];
                y[i] = points.get(i)[1];
                if (i > 0 && x[i] <= x[i - 1]) throw new IllegalArgumentException("Curve X Values Must Be Distinct");
            }
            for (int i = 0; i < x.length; i++) {
                int left = Math.max(0, i - 1);
                int right = Math.min(x.length - 1, i + 1);
                slopes[i] = (y[right] - y[left]) / (x[right] - x[left]);
                if (spline) requireFinite(slopes[i], "Curve Slope");
            }
            return new Curve(x, y, slopes, spline);
        }

        private float sample(float value) {
            requireFinite(value, "Curve Input");
            if (value <= x[0]) return y[0];
            if (value >= x[x.length - 1]) return y[y.length - 1];
            int found = Arrays.binarySearch(x, value);
            if (found >= 0) return y[found];
            int right = -found - 1;
            int left = right - 1;
            float width = x[right] - x[left];
            float t = (value - x[left]) / width;
            if (!spline) return y[left] + (y[right] - y[left]) * t;
            float square = t * t;
            float cube = square * t;
            return (2f * cube - 3f * square + 1f) * y[left] + (cube - 2f * square + t) * width * slopes[left]
                + (-2f * cube + 3f * square) * y[right] + (cube - square) * width * slopes[right];
        }
    }
}
