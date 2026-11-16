package restudio.resync.worldgen.runtime;

import org.bukkit.Material;

public record FeaturePlacement(Feature feature, int count, float chance, int minY, int maxY, String biome,
                               String generationStep, int spacing, long salt, PlacementRules rules) {
    public FeaturePlacement {
        rules = rules == null ? PlacementRules.DEFAULT : rules;
    }

    public FeaturePlacement(Feature feature, int count, float chance, int minY, int maxY, String biome,
                            String generationStep, int spacing, long salt) {
        this(feature, count, chance, minY, maxY, biome, generationStep, spacing, salt, PlacementRules.DEFAULT);
    }

    public record Feature(Kind kind, Material block, String reference, int size) {
    }

    public enum Kind {
        ORE, TREE, PATCH, LAKE, DISK, BOULDER, PLACED
    }

    public static int generationStep(String value) {
        return switch (value) {
            case "raw_generation" -> 0;
            case "lakes" -> 1;
            case "local_modifications" -> 2;
            case "underground_structures" -> 3;
            case "surface_structures" -> 4;
            case "strongholds" -> 5;
            case "underground_ores" -> 6;
            case "underground_decoration" -> 7;
            case "fluid_springs" -> 8;
            case "vegetal_decoration" -> 9;
            case "top_layer_modification" -> 10;
            default -> throw new IllegalArgumentException("Unsupported Feature Generation Step " + value);
        };
    }
}
