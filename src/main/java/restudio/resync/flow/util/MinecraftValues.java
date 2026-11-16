package restudio.resync.flow.util;

import org.bukkit.NamespacedKey;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.Sound;

import java.util.Locale;

public final class MinecraftValues {
    private MinecraftValues() { }

    public static Material material(String text) {
        Material material = Material.matchMaterial(required(text, "Material"));
        if (material == null || material.isLegacy()) throw new IllegalArgumentException("Unknown material: " + text);
        return material;
    }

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

    public static Particle particle(String text) {
        String value = required(text, "Particle");
        if (value.contains(":")) {
            NamespacedKey key = NamespacedKey.fromString(value.toLowerCase(Locale.ROOT));
            Particle particle = key == null ? null : Registry.PARTICLE_TYPE.get(key);
            if (particle == null) throw new IllegalArgumentException("Unknown particle: " + text);
            return particle;
        }
        try { return Particle.valueOf(value.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_')); }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("Unknown particle: " + text, failure); }
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value.trim();
    }
}
