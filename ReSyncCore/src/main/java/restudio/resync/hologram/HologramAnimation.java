package restudio.resync.hologram;

import restudio.resync.hologram.HologramDefinition.Animation;
import restudio.resync.hologram.HologramDefinition.Frame;
import restudio.resync.hologram.HologramDefinition.Transform;
import restudio.resync.hologram.HologramDefinition.Vector;

import java.util.List;

public enum HologramAnimation {
    NONE("None", 80),
    FLOAT("Float", 80),
    SPIN("Spin", 100),
    PULSE("Pulse", 60),
    SWAY("Sway", 80),
    BOUNCE("Bounce", 40);

    private final String label;
    private final int duration;

    HologramAnimation(String label, int duration) {
        this.label = label;
        this.duration = duration;
    }

    public String label() { return label; }
    public int duration() { return duration; }

    public Animation create(int ticks) {
        if (this == NONE) return Animation.NONE;
        if (ticks < 2 || ticks > 72000) throw new IllegalArgumentException("Animation cycle must be between 0.1 and 3600 seconds");
        Transform start = switch (this) {
            case FLOAT -> pose(new Vector(0, -0.15, 0), Vector.ZERO, Vector.ONE);
            case SWAY -> pose(Vector.ZERO, new Vector(0, 0, -10), Vector.ONE);
            default -> Transform.IDENTITY;
        };
        Transform middle = switch (this) {
            case FLOAT -> pose(new Vector(0, 0.15, 0), Vector.ZERO, Vector.ONE);
            case PULSE -> pose(Vector.ZERO, Vector.ZERO, new Vector(1.15, 1.15, 1.15));
            case SWAY -> pose(Vector.ZERO, new Vector(0, 0, 10), Vector.ONE);
            case BOUNCE -> pose(new Vector(0, 0.35, 0), Vector.ZERO, Vector.ONE);
            default -> Transform.IDENTITY;
        };
        if (this == SPIN) return new Animation(ticks, "loop", "linear", List.of(new Frame(0, start),
            new Frame(ticks, pose(Vector.ZERO, new Vector(0, 360, 0), Vector.ONE))));
        return new Animation(ticks, "loop", "smooth", List.of(new Frame(0, start), new Frame(ticks / 2, middle), new Frame(ticks, start)));
    }

    public static HologramAnimation match(Animation animation) {
        if (animation.frames().isEmpty()) return NONE;
        if (animation.durationTicks() < 2) return null;
        for (HologramAnimation preset : values()) if (preset != NONE && preset.create(animation.durationTicks()).equals(animation)) return preset;
        return null;
    }

    private static Transform pose(Vector translation, Vector rotation, Vector scale) {
        return new Transform(translation, rotation, scale);
    }
}
