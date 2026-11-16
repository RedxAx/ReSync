package restudio.resync.worldgen.pipeline;

public record BiomeChoice(String biomeId, boolean keepVanillaFeatures, boolean keepVanillaStructures, boolean keepVanillaSpawns,
                          String baseBiome) {
    public BiomeChoice(String biomeId, boolean keepVanillaFeatures, boolean keepVanillaStructures, boolean keepVanillaSpawns) {
        this(biomeId, keepVanillaFeatures, keepVanillaStructures, keepVanillaSpawns, biomeId);
    }
}
