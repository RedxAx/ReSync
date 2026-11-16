package restudio.resync.worldgen.pipeline;

import java.util.function.Supplier;

public record SurfaceContext(float surfaceHeight, float depth, float fluidDepth, String biomeId,
                             Supplier<Gradient> gradient) {
    public SurfaceContext(float surfaceHeight, float depth, float slope, float normalX, float normalY, float normalZ,
                          float fluidDepth, String biomeId) {
        this(surfaceHeight, depth, fluidDepth, biomeId, () -> new Gradient(slope, normalX, normalY, normalZ));
    }

    public float slope() {
        return gradient.get().slope();
    }

    public float normalX() {
        return gradient.get().normalX();
    }

    public float normalY() {
        return gradient.get().normalY();
    }

    public float normalZ() {
        return gradient.get().normalZ();
    }

    public record Gradient(float slope, float normalX, float normalY, float normalZ) {
    }
}
