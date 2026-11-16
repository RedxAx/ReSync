package restudio.resync.worldgen.evaluator;

import restudio.resync.worldgen.noise.FastNoiseLite;

import java.util.LinkedHashMap;

public final class NoiseEvaluator {
    private static final int SAMPLER_LIMIT = 128;
    private static final ThreadLocal<LinkedHashMap<NoiseKey, FastNoiseLite>> SAMPLERS = ThreadLocal.withInitial(() -> new LinkedHashMap<>(SAMPLER_LIMIT, 0.75f, true));

    private NoiseEvaluator() {
    }

    public static float evaluateSimplex(float x, float y, float z, int seed, float frequency) {
        FastNoiseLite noise = noise(seed, frequency, FastNoiseLite.NoiseType.OpenSimplex2);
        return noise.GetNoise(x, y, z);
    }

    public static float evaluatePerlin(float x, float y, float z, int seed, float frequency) {
        FastNoiseLite noise = noise(seed, frequency, FastNoiseLite.NoiseType.Perlin);
        return noise.GetNoise(x, y, z);
    }

    public static float evaluateValue(float x, float y, float z, int seed, float frequency) {
        FastNoiseLite noise = noise(seed, frequency, FastNoiseLite.NoiseType.Value);
        return noise.GetNoise(x, y, z);
    }

    public static float evaluateCellular(float x, float y, float z, int seed, float frequency, String distanceFunction) {
        FastNoiseLite.CellularDistanceFunction distance;
        if ("manhattan".equalsIgnoreCase(distanceFunction)) {
            distance = FastNoiseLite.CellularDistanceFunction.Manhattan;
        } else if ("hybrid".equalsIgnoreCase(distanceFunction)) {
            distance = FastNoiseLite.CellularDistanceFunction.Hybrid;
        } else if ("euclidean_sq".equalsIgnoreCase(distanceFunction)) {
            distance = FastNoiseLite.CellularDistanceFunction.EuclideanSq;
        } else {
            distance = FastNoiseLite.CellularDistanceFunction.Euclidean;
        }
        FastNoiseLite noise = noise(seed, frequency, FastNoiseLite.NoiseType.Cellular, distance);
        return noise.GetNoise(x, y, z);
    }

    public static float evaluateWhite(float x, float y, float z, int seed) {
        int hash = seed;
        hash = hash * 31 + Float.floatToIntBits(x);
        hash = hash * 31 + Float.floatToIntBits(y);
        hash = hash * 31 + Float.floatToIntBits(z);
        hash ^= hash >>> 16;
        hash *= 0x7feb352d;
        hash ^= hash >>> 15;
        hash *= 0x846ca68b;
        hash ^= hash >>> 16;
        return ((hash & 0x7fffffff) / (float) Integer.MAX_VALUE) * 2f - 1f;
    }

    private static FastNoiseLite noise(int seed, float frequency, FastNoiseLite.NoiseType noiseType) {
        return noise(seed, frequency, noiseType, FastNoiseLite.CellularDistanceFunction.EuclideanSq);
    }

    private static FastNoiseLite noise(int seed, float frequency, FastNoiseLite.NoiseType noiseType, FastNoiseLite.CellularDistanceFunction distance) {
        LinkedHashMap<NoiseKey, FastNoiseLite> samplers = SAMPLERS.get();
        NoiseKey key = new NoiseKey(seed, Float.floatToIntBits(frequency), noiseType, distance);
        FastNoiseLite cached = samplers.get(key);
        if (cached != null) {
            return cached;
        }
        FastNoiseLite noise = new FastNoiseLite(seed);
        noise.SetFrequency(frequency);
        noise.SetNoiseType(noiseType);
        noise.SetCellularDistanceFunction(distance);
        samplers.put(key, noise);
        if (samplers.size() > SAMPLER_LIMIT) {
            samplers.pollFirstEntry();
        }
        return noise;
    }

    private record NoiseKey(int seed, int frequencyBits, FastNoiseLite.NoiseType noiseType, FastNoiseLite.CellularDistanceFunction distance) {
    }
}
