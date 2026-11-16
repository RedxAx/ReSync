package restudio.resync.worldgen.evaluator;

import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.pipeline.EvalContext;
import restudio.resync.worldgen.pipeline.PipelineNode;
import restudio.resync.worldgen.pipeline.TerrainPipeline;

import java.util.Map;

public final class FractalEvaluator {
    private FractalEvaluator() {
    }

    public static PipelineNode compile(String type, WorldGenNode node) {
        if (!type.equals("fbm") && !type.equals("ridged") && !type.equals("ping_pong")) return null;
        Map<String, Object> values = node.getInputValues();
        Input source = number(values, "source", 0f);
        Input octaves = number(values, "octaves", 4f);
        Input lacunarity = number(values, "lacunarity", 2f);
        Input gain = number(values, "gain", 0.5f);
        Input strength = number(values, "ping_pong_strength", 2f);
        Input seed = seed(values);
        return (context, upstreams) -> {
            int count = Math.max(1, Math.min(16, Math.round(octaves.value(upstreams))));
            float spacing = lacunarity.value(upstreams);
            float persistence = gain.value(upstreams);
            float reflection = type.equals("ping_pong") ? strength.value(upstreams) : 2f;
            if (spacing <= 0f) throw new IllegalArgumentException("Lacunarity Must Be Positive");
            if (persistence < 0f || persistence > 1f) throw new IllegalArgumentException("Gain Must Be Between 0 And 1");
            if (reflection <= 0f) throw new IllegalArgumentException("Ping Pong Strength Must Be Positive");
            long offset = seed.number(upstreams).longValue();
            double value = 0d;
            double amplitude = 1d;
            double frequency = 1d;
            double normalizer = 0d;
            for (int octave = 0; octave < count; octave++) {
                float x = coordinate(context.x(), frequency);
                float y = coordinate(context.y(), frequency);
                float z = coordinate(context.z(), frequency);
                EvalContext target = new EvalContext(x, y, z, context.seed() + offset + octave, context.worldInfo());
                Object sampled = TerrainPipeline.sample(upstreams, "source", target, source.literal());
                if (!(sampled instanceof Number number)) throw new IllegalArgumentException("Source Requires A Number");
                double sample = finite(number.floatValue(), "source");
                if (type.equals("ridged")) sample = 1d - Math.abs(sample);
                else if (type.equals("ping_pong")) {
                    double phase = sample * reflection;
                    sample = Math.abs((phase % 2d + 2d) % 2d - 1d);
                }
                value += sample * amplitude;
                normalizer += amplitude;
                if (persistence == 0f) break;
                frequency *= spacing;
                amplitude *= persistence;
            }
            return (float) (value / normalizer);
        };
    }

    private static float coordinate(float value, double frequency) {
        return finite((float) (value * frequency), "Fractal Coordinate");
    }

    private static Input number(Map<String, Object> values, String pin, float fallback) {
        Object literal = values == null ? null : values.get(pin);
        if (literal == null) return new Input(pin, fallback);
        if (literal instanceof Number number) return new Input(pin, finite(number.floatValue(), pin));
        try {
            return new Input(pin, finite(Float.parseFloat(String.valueOf(literal)), pin));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(pin + " Requires A Number", exception);
        }
    }

    private static Input seed(Map<String, Object> values) {
        Object literal = values == null ? null : values.get("seed");
        if (literal == null) return new Input("seed", 0L);
        if (literal instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) throw new IllegalArgumentException("Seed Must Be Finite");
            return new Input("seed", number.longValue());
        }
        try {
            return new Input("seed", Long.parseLong(String.valueOf(literal)));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Seed Requires An Integer", exception);
        }
    }

    private static float finite(float value, String pin) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException(pin + " Must Be Finite");
        return value;
    }

    private record Input(String pin, Number literal) {
        Number number(Map<String, PipelineNode> upstreams) {
            Object value = TerrainPipeline.input(upstreams, pin, literal);
            if (!(value instanceof Number number)) throw new IllegalArgumentException(pin + " Requires A Number");
            if (!Double.isFinite(number.doubleValue())) throw new IllegalArgumentException(pin + " Must Be Finite");
            return number;
        }

        float value(Map<String, PipelineNode> upstreams) {
            return finite(number(upstreams).floatValue(), pin);
        }
    }
}
