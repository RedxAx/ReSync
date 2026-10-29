package restudio.resync.flow.util;

import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;

import java.util.Locale;

public final class MinecraftValues {
    private MinecraftValues() { }

    public static Sound sound(String text) {
        String value = required(text, "Sound");
        if (value.contains(":")) {
            NamespacedKey key = NamespacedKey.fromString(value.toLowerCase(Locale.ROOT));
            Sound sound = key == null ? null : Registry.SOUNDS.get(key);
            if (sound == null) throw new IllegalArgumentException("Unknown sound: " + text);
            return sound;
        }
        try { return Sound.valueOf(value.toUpperCase(Locale.ROOT).replace('.', '_')); }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("Unknown sound: " + text, failure); }
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value.trim();
    }
}
