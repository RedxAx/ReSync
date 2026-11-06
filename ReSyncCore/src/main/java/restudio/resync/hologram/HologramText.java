package restudio.resync.hologram;

import restudio.resync.hologram.HologramDefinition.TextAnimation;

import java.util.List;

public enum HologramText {
    NONE("None", "none", 80),
    TYPEWRITER("Typewriter", "typing", 80),
    RAINBOW("Rainbow", "rainbow", 100),
    SCROLL("Scroll", "scroll", 150),
    COLOR_WAVE("Color Wave", "wave", 150),
    LETTER_BOUNCE("Letter Bounce", "none", 80),
    LETTER_WAVE("Letter Wave", "none", 80),
    RAINBOW_BOUNCE("Rainbow Bounce", "rainbow", 80);

    private final String label;
    private final String mode;
    private final int frameMillis;

    HologramText(String label, String mode, int frameMillis) {
        this.label = label;
        this.mode = mode;
        this.frameMillis = frameMillis;
    }

    public String label() { return label; }
    public String mode() { return mode; }

    public TextAnimation create() {
        return new TextAnimation(mode, frameMillis, 24, this == COLOR_WAVE
            ? List.of("#55FFFF", "#5555FF", "#AA55FF", "#FF55FF", "#FF5555", "#FFAA00", "#FFFF55") : List.of(),
            switch (this) { case LETTER_BOUNCE, RAINBOW_BOUNCE -> "bounce"; case LETTER_WAVE -> "wave"; default -> "none"; });
    }

    public static HologramText match(TextAnimation animation) {
        if (animation.motion().equals("bounce")) return animation.mode().equals("rainbow") ? RAINBOW_BOUNCE : LETTER_BOUNCE;
        if (animation.motion().equals("wave")) return LETTER_WAVE;
        for (HologramText preset : values()) if (preset.mode.equals(animation.mode())) return preset;
        return NONE;
    }
}
