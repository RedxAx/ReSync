package restudio.resync.worldgen.datapack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.worldgen.contract.WorldGenGenerationMode;
import restudio.resync.worldgen.contract.WorldGenTargetVersion;
import restudio.resync.worldgen.data.WorldGenBiomeProfile;
import restudio.resync.worldgen.data.WorldGenConnection;
import restudio.resync.worldgen.data.WorldGenNode;
import restudio.resync.worldgen.data.WorldGenProject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldGenDatapackCompilerTest {
    @TempDir
    Path output;

    @Test
    void writesLegacyPackMetadataFor1218() throws IOException {
        WorldGenDatapackBuild build = compile(project("1.21.8", false));
        JsonObject pack = json(build.getFolder().resolve("pack.mcmeta")).getAsJsonObject("pack");

        assertEquals(81, pack.get("pack_format").getAsInt());
        assertFalse(pack.has("min_format"));
        assertEquals("81", build.getDatapackVersion());
    }

    @Test
    void writesVersionedPackMetadataFor262() throws IOException {
        WorldGenDatapackBuild build = compile(project("26.2", false));
        JsonObject pack = json(build.getFolder().resolve("pack.mcmeta")).getAsJsonObject("pack");

        assertEquals(107, pack.getAsJsonArray("min_format").get(0).getAsInt());
        assertEquals(1, pack.getAsJsonArray("min_format").get(1).getAsInt());
        assertEquals(pack.get("min_format"), pack.get("max_format"));
        assertFalse(pack.has("pack_format"));
        assertEquals("107.1", build.getDatapackVersion());
    }

    @Test
    void connectsGeneratedFeaturesAndBiomeParameters() throws IOException {
        WorldGenDatapackBuild build = compile(project("26.2", true));
        Path worldgen = build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen");
        JsonObject parameters = json(worldgen.resolve("multi_noise_biome_source_parameter_list").resolve("worldgen.json"));
        JsonArray values = parameters.getAsJsonArray("values");
        JsonObject biome = json(worldgen.resolve("biome").resolve("plains.json"));
        JsonArray vegetation = biome.getAsJsonArray("features").get(9).getAsJsonArray();
        JsonObject placed = json(worldgen.resolve("placed_feature").resolve("feature_0.json"));

        assertEquals("resync_worldgen:plains", values.get(0).getAsJsonObject().get("biome").getAsString());
        assertTrue(Files.exists(worldgen.resolve("placed_feature").resolve("feature_0.json")));
        assertFalse(Files.exists(worldgen.resolve("configured_feature").resolve("feature_0.json")));
        assertEquals("minecraft:birch", placed.get("feature").getAsString());
        assertTrue(vegetation.asList().stream().anyMatch(value -> "resync_worldgen:feature_0".equals(value.getAsString())));
    }

    @Test
    void preservesExactVanillaBiomePipeline() throws IOException {
        WorldGenProject project = project("26.2", false);
        project.getSettings().setVanillaFeaturesEnabled(true);
        project.getSettings().setVanillaSpawnsEnabled(true);
        WorldGenDatapackBuild build = compile(project);
        JsonObject actual = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen").resolve("biome").resolve("plains.json"));
        JsonObject vanilla = WorldGenVanillaCatalog.load(WorldGenTargetVersion.MINECRAFT_26_2).biome("minecraft:plains");

        assertEquals(vanilla.get("carvers"), actual.get("carvers"));
        assertEquals(vanilla.get("features"), actual.get("features"));
        assertEquals(vanilla.get("spawners"), actual.get("spawners"));
    }

    @Test
    void usesProjectHeightBoundsForFeatures() throws IOException {
        WorldGenProject project = project("26.2", true);
        project.getSettings().setMinY(-32);
        project.getSettings().setMaxY(96);
        WorldGenDatapackBuild build = compile(project);
        JsonObject placed = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen").resolve("placed_feature").resolve("feature_0.json"));
        JsonObject height = placed.getAsJsonArray("placement").get(2).getAsJsonObject().getAsJsonObject("height");

        assertEquals(-32, height.getAsJsonObject("min_inclusive").get("absolute").getAsInt());
        assertEquals(95, height.getAsJsonObject("max_inclusive").get("absolute").getAsInt());
    }

    @Test
    void placesCustomOresInUndergroundOresStage() throws IOException {
        WorldGenProject project = project("26.2", false);
        project.getFeatureGraph().setNodes(new LinkedHashMap<>(Map.of(
            "ore", new WorldGenNode("worldgen:ore_vein", 0, 0, Map.of("block", "minecraft:diamond_ore"))
        )));
        WorldGenDatapackBuild build = compile(project);
        JsonArray features = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen").resolve("biome").resolve("plains.json"))
            .getAsJsonArray("features");

        assertTrue(features.get(6).getAsJsonArray().asList().stream().anyMatch(value -> "resync_worldgen:feature_0".equals(value.getAsString())));
        assertFalse(features.get(9).getAsJsonArray().asList().stream().anyMatch(value -> "resync_worldgen:feature_0".equals(value.getAsString())));
    }

    @Test
    void compilesConnectedFeaturePlacementControls() throws IOException {
        WorldGenProject project = project("26.2", false);
        LinkedHashMap<String, WorldGenNode> nodes = new LinkedHashMap<>();
        nodes.put("ore", new WorldGenNode("worldgen:ore_vein", 0, 0, Map.of("block", "minecraft:diamond_ore", "size", 5)));
        nodes.put("scatter", new WorldGenNode("worldgen:scatter", 0, 0, Map.of(
            "count", 2, "chance", 0.5f, "min_y", -32, "max_y", 48, "biome", "minecraft:plains", "generation_step", "underground_ores")));
        nodes.put("output", new WorldGenNode("worldgen:output_features", 0, 0, Map.of()));
        project.getFeatureGraph().setNodes(nodes);
        project.getFeatureGraph().setConnections(List.of(
            new WorldGenConnection("ore", "feature", "scatter", "feature"),
            new WorldGenConnection("scatter", "placement", "output", "placements")));

        WorldGenDatapackBuild build = compile(project);
        JsonObject configured = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen").resolve("configured_feature").resolve("feature_0.json"));
        JsonObject placed = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen").resolve("placed_feature").resolve("feature_0.json"));
        JsonArray placement = placed.getAsJsonArray("placement");

        assertEquals(5, configured.getAsJsonObject("config").get("size").getAsInt());
        assertEquals(2, placement.get(0).getAsJsonObject().get("chance").getAsInt());
        assertEquals(2, placement.get(1).getAsJsonObject().get("count").getAsInt());
        JsonObject range = placement.get(3).getAsJsonObject().getAsJsonObject("height");
        assertEquals(-32, range.getAsJsonObject("min_inclusive").get("absolute").getAsInt());
        assertEquals(48, range.getAsJsonObject("max_inclusive").get("absolute").getAsInt());
    }

    @Test
    void compilesVanillaProjectsAsGameOwnedDimensions() throws IOException {
        WorldGenProject project = project("26.2", false);
        project.getSettings().setGenerationMode(WorldGenGenerationMode.VANILLA.id());
        project.getSettings().setTerrainTemplate("amplified");
        project.getTerrainGraph().getNodes().clear();

        WorldGenDatapackBuild build = compile(project);
        Path data = build.getFolder().resolve("data");
        JsonObject dimension = json(data.resolve("resync_worldgen").resolve("dimension").resolve("worldgen_test_1.json"));

        assertEquals(WorldGenGenerationMode.VANILLA.id(), build.getGenerationMode());
        assertEquals("resync_worldgen:worldgen_test_1", build.getDimensionKey());
        assertEquals("minecraft:amplified", dimension.getAsJsonObject("generator").get("settings").getAsString());
        assertTrue(Files.exists(data.resolve("minecraft").resolve("worldgen").resolve("biome").resolve("plains.json")));
        assertFalse(Files.exists(data.resolve("resync_worldgen").resolve("worldgen").resolve("noise_settings").resolve("worldgen.json")));
    }

    @Test
    void rejectsRuntimeTerrainGraphsInVanillaProjects() {
        WorldGenProject project = project("26.2", false);
        project.getSettings().setGenerationMode(WorldGenGenerationMode.VANILLA.id());

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> compile(project));

        assertTrue(exception.getMessage().contains("Terrain Graph Isn't Available In Vanilla Mode"));
    }

    @Test
    void padsMissingVanillaStagesOnlyForCustomFeatures() throws IOException {
        WorldGenProject project = project("26.2", true);
        WorldGenBiomeProfile profile = new WorldGenBiomeProfile();
        profile.setId("resync:nether");
        profile.setVanillaBaseBiome("minecraft:basalt_deltas");
        profile.setKeepVanillaFeatures(true);
        project.setBiomeProfiles(List.of(profile));
        WorldGenDatapackBuild build = compile(project);
        JsonArray features = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("worldgen").resolve("biome").resolve("nether.json"))
            .getAsJsonArray("features");

        assertEquals(10, features.size());
        assertTrue(features.get(9).getAsJsonArray().asList().stream().anyMatch(value -> "resync_worldgen:feature_0".equals(value.getAsString())));
    }

    @Test
    void validatesVanillaIdsAgainstTargetRegistry() {
        WorldGenProject oldTarget = project("26.1.2", false);
        oldTarget.getSettings().setDefaultBlock("minecraft:sulfur");
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> compile(oldTarget));

        assertTrue(exception.getMessage().contains("Does Not Exist In Minecraft 26.1.2"));

        WorldGenProject currentTarget = project("26.2", false);
        currentTarget.getSettings().setDefaultBlock("minecraft:sulfur");
        compile(currentTarget);
    }

    @Test
    void loadsAuthoritativeCatalogForEveryTarget() {
        for (WorldGenTargetVersion target : WorldGenTargetVersion.values()) {
            WorldGenVanillaCatalog catalog = WorldGenVanillaCatalog.load(target);

            assertEquals(40, catalog.serverSha1().length());
            assertTrue(catalog.biome("minecraft:plains").has("features"));
        }
    }

    @Test
    void exports263FeaturesWithCurrentRegistryFormat() throws IOException {
        WorldGenProject project = project("26.3", false);
        project.getSpawnGraph().setNodes(new LinkedHashMap<>(Map.of(
            "spawn", new WorldGenNode("worldgen:spawn_rule", 0, 0, Map.of("entity", "minecraft:zombie", "min_group", 2, "max_group", 4, "override_vanilla", true))
        )));
        WorldGenDatapackBuild build = compile(project);
        Path worldgen = build.getFolder().resolve("data/resync_worldgen/worldgen");
        JsonObject feature = json(worldgen.resolve("feature/short_grass.json"));
        JsonObject pack = json(build.getFolder().resolve("pack.mcmeta")).getAsJsonObject("pack");

        assertEquals("121.0", build.getDatapackVersion());
        assertEquals(121, pack.getAsJsonArray("min_format").get(0).getAsInt());
        assertEquals("minecraft:simple_block", feature.get("type").getAsString());
        assertEquals("minecraft:short_grass", feature.getAsJsonObject("to_place").get("id").getAsString());
        assertFalse(feature.has("config"));
        assertFalse(Files.exists(worldgen.resolve("configured_feature")));
        JsonObject noise = json(worldgen.resolve("noise_settings/worldgen.json"));
        assertTrue(noise.has("material_rule"));
        assertTrue(noise.has("aquifers"));
        assertFalse(noise.has("surface_rule"));
        assertFalse(noise.has("aquifers_enabled"));
        JsonObject biomeSource = json(worldgen.resolve("world_preset/worldgen.json")).getAsJsonObject("dimensions")
            .getAsJsonObject("minecraft:overworld").getAsJsonObject("generator").getAsJsonObject("biome_source");
        assertEquals("resync_worldgen:plains", biomeSource.getAsJsonArray("biomes").get(0).getAsJsonObject().get("biome").getAsString());
        assertFalse(Files.exists(worldgen.resolve("multi_noise_biome_source_parameter_list/worldgen.json")));
        JsonObject biome = json(worldgen.resolve("biome/plains.json"));
        JsonObject spawn = biome.getAsJsonObject("attributes").getAsJsonObject("minecraft:gameplay/natural_mob_spawns")
            .getAsJsonObject("spawns_by_category").getAsJsonArray("monster").get(0).getAsJsonObject();
        assertEquals("minecraft:zombie", spawn.get("type").getAsString());
        assertEquals(2, spawn.getAsJsonObject("count").get("min_inclusive").getAsInt());
        assertEquals(4, spawn.getAsJsonObject("count").get("max_inclusive").getAsInt());
        assertFalse(biome.has("spawners"));
        assertTrue(WorldGenVanillaCatalog.load(WorldGenTargetVersion.MINECRAFT_26_3).treeTypes().contains("TREE"));

        project.getSettings().setDefaultBlock("minecraft:polished_calcite_bricks");
        for (String version : List.of("26.4-rc-2", "26.4")) {
            project.getSettings().setTargetVersion(version);
            WorldGenDatapackBuild drop = new WorldGenDatapackCompiler(null).compile(project, output.resolve(version), 1L);
            JsonObject dropNoise = json(drop.getFolder().resolve("data/resync_worldgen/worldgen/noise_settings/worldgen.json"));
            assertEquals("129.0", drop.getDatapackVersion());
            assertFalse(dropNoise.has("default_block"));
            assertEquals("minecraft:polished_calcite_bricks", dropNoise.getAsJsonObject("material_rule").getAsJsonArray("sequence")
                .get(1).getAsJsonObject().getAsJsonObject("result_state").get("id").getAsString());
        }
    }

    @Test
    void compilesWithAnExactCatalogRecipe() throws IOException {
        WorldGenProject project = project("26.2", false);
        WorldGenBuildRecipe recipe = WorldGenBuildRecipe.capture(project);

        assertEquals(40, recipe.catalogSha1().length());
        WorldGenDatapackBuild build = new WorldGenDatapackCompiler(null).compile(project, output, recipe);

        assertEquals(recipe.revision(), build.getRevision());
        assertEquals(recipe.minecraftVersion(), build.getMinecraftVersion());
        assertThrows(IllegalArgumentException.class, () -> new WorldGenDatapackCompiler(null)
            .compile(project, output, new WorldGenBuildRecipe(recipe.revision() + 1, recipe.minecraftVersion(), recipe.catalogSha1())));
    }

    @Test
    void writesLegacyWorldgenSchemaFor1211() throws IOException {
        WorldGenDatapackBuild build = compile(project("1.21.1", false));
        Path data = build.getFolder().resolve("data").resolve("resync_worldgen");
        JsonObject dimension = json(data.resolve("dimension_type").resolve("worldgen.json"));
        JsonObject biome = json(data.resolve("worldgen").resolve("biome").resolve("plains.json"));
        JsonObject router = json(data.resolve("worldgen").resolve("noise_settings").resolve("worldgen.json")).getAsJsonObject("noise_router");

        assertTrue(dimension.has("natural"));
        assertFalse(dimension.has("attributes"));
        assertTrue(biome.get("carvers").isJsonObject());
        assertTrue(biome.getAsJsonObject("effects").has("fog_color"));
        assertTrue(router.has("preliminary_surface_level"));
        assertFalse(router.has("initial_density_without_jaggedness"));
    }

    @Test
    void writesEnvironmentAttributesFor12111() throws IOException {
        WorldGenDatapackBuild build = compile(project("1.21.11", false));
        Path data = build.getFolder().resolve("data").resolve("resync_worldgen");
        JsonObject dimension = json(data.resolve("dimension_type").resolve("worldgen.json"));
        JsonObject biome = json(data.resolve("worldgen").resolve("biome").resolve("plains.json"));

        assertFalse(dimension.has("natural"));
        assertFalse(dimension.has("default_clock"));
        assertTrue(dimension.getAsJsonObject("attributes").has("minecraft:gameplay/bed_rule"));
        assertTrue(biome.get("carvers").isJsonArray());
        assertTrue(biome.getAsJsonObject("attributes").has("minecraft:visual/sky_color"));
        assertFalse(biome.getAsJsonObject("effects").has("fog_color"));
        assertEquals("#3f76e4", biome.getAsJsonObject("effects").get("water_color").getAsString());
    }

    @Test
    void writesWorldClockDimensionFieldsFor2612() throws IOException {
        WorldGenDatapackBuild build = compile(project("26.1.2", false));
        JsonObject dimension = json(build.getFolder().resolve("data").resolve("resync_worldgen").resolve("dimension_type").resolve("worldgen.json"));

        assertEquals("minecraft:overworld", dimension.get("default_clock").getAsString());
        assertFalse(dimension.get("has_ender_dragon_fight").getAsBoolean());
        assertEquals("#0a0a0a", dimension.getAsJsonObject("attributes").get("minecraft:visual/ambient_light_color").getAsString());
    }

    private WorldGenDatapackBuild compile(WorldGenProject project) {
        return new WorldGenDatapackCompiler(null).compile(project, output, 1L);
    }

    private WorldGenProject project(String target, boolean feature) {
        WorldGenProject project = new WorldGenProject();
        project.setId("test");
        project.getSettings().setTargetVersion(target);
        project.getTerrainGraph().setNodes(new LinkedHashMap<>(Map.of(
            "height", new WorldGenNode("worldgen:output_height", 0, 0, Map.of("height", 64f))
        )));
        if (feature) {
            project.getFeatureGraph().setNodes(new LinkedHashMap<>(Map.of(
                "tree", new WorldGenNode("worldgen:tree_feature", 0, 0, Map.of("tree", "BIRCH"))
            )));
        }
        return project;
    }

    private JsonObject json(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }
}
