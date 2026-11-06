package restudio.resync.hologram;

import restudio.resync.hologram.HologramDefinition.TextAnimation;
import restudio.resync.hologram.HologramDefinition.Transform;
import restudio.resync.hologram.HologramDefinition.Vector;

import java.util.Objects;

public final class HologramGlyphMotion {
    private HologramGlyphMotion() {}

    public static Transform sample(TextAnimation animation, int index, int count, double tick) {
        Objects.requireNonNull(animation);
        if (count < 1 || index < 0 || index >= count) throw new IllegalArgumentException("Character index must belong to the text");
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Character motion time must be finite");
        if (!animation.spatial()) return Transform.IDENTITY;
        double cycle = Math.max(8, animation.frameMillis() * 0.4);
        double phase = ((tick % cycle) + cycle) % cycle / cycle * Math.PI * 2 - index * Math.PI / 5;
        double offset = Math.sin(phase);
        if (animation.motion().equals("bounce")) {
            double hop = Math.max(0, offset);
            return new Transform(new Vector(0, hop * 0.14, 0), Vector.ZERO, Vector.ONE);
        }
        return new Transform(new Vector(0, offset * 0.1, 0), new Vector(0, 0, offset * 4), Vector.ONE);
    }

    public static double cycleTicks(TextAnimation animation) {
        return Math.max(8, animation.frameMillis() * 0.4);
    }
}
