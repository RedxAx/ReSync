package restudio.resync.worldgen.registry;

import restudio.flow.data.FlowDataType;

import java.util.List;
import java.util.Map;

final class WorldGenExtendedNodes {
    private WorldGenExtendedNodes() {
    }

    static void register(WorldGenNodeRegistry registry) {
        for (String axis : List.of("x", "y", "z")) {
            register(registry, node("world_" + axis, "World " + axis.toUpperCase()).output("value", FlowDataType.FLOAT));
        }
        for (String id : List.of("sample_2d", "sample_3d", "sample_field")) {
            WorldGenNodeDefinition.Builder node = node(id, id.equals("sample_2d") ? "Sample 2D" : id.equals("sample_3d") ? "Sample 3D" : "Sample Field");
            number(node, "source", 0f);
            number(node, "x", null);
            if (!id.equals("sample_2d")) number(node, "y", null);
            number(node, "z", null);
            register(registry, node.output("value", FlowDataType.FLOAT));
        }
        for (String operation : List.of("scale", "offset", "rotate")) {
            WorldGenNodeDefinition.Builder node = node("coordinate_" + operation, "Coordinate " + title(operation));
            number(node, "source", 0f);
            String prefix = operation.equals("rotate") ? "angle" : operation;
            for (String axis : List.of("x", "y", "z")) number(node, prefix + "_" + axis, operation.equals("scale") ? 1f : 0f);
            register(registry, node.output("value", FlowDataType.FLOAT));
        }
        WorldGenNodeDefinition.Builder centers = node("spaced_centers", "Spaced Centers");
        number(centers, "spacing", 64f);
        number(centers, "jitter", 1f);
        centers.input("seed", FlowDataType.SEED, 0, "number");
        number(centers, "chance", 1f);
        centers.output("center_x", FlowDataType.FLOAT).output("center_z", FlowDataType.FLOAT).output("distance", FlowDataType.FLOAT)
            .output("cell_id", FlowDataType.STRING).output("random", FlowDataType.FLOAT).output("chance", FlowDataType.BOOLEAN);
        register(registry, centers);
        for (String id : List.of("curve", "spline")) {
            WorldGenNodeDefinition.Builder node = node(id, title(id));
            number(node, "in", 0f);
            node.input("points", FlowDataType.STRING, "0:0,1:1", "text");
            register(registry, node.output("value", FlowDataType.FLOAT));
        }
        WorldGenNodeDefinition.Builder smoothstep = node("smoothstep", "Smoothstep");
        number(smoothstep, "in", 0f);
        number(smoothstep, "min", 0f);
        number(smoothstep, "max", 1f);
        register(registry, smoothstep.output("value", FlowDataType.FLOAT));
        for (String id : List.of("lerp", "divide", "power", "smooth_min", "smooth_max")) {
            WorldGenNodeDefinition.Builder node = node(id, title(id));
            number(node, id.equals("power") ? "base" : "a", 0f);
            number(node, id.equals("power") ? "exponent" : "b", id.startsWith("smooth_") ? 0f : 1f);
            if (id.equals("lerp")) number(node, "t", 0.5f);
            if (id.startsWith("smooth_")) number(node, "smoothness", 1f);
            register(registry, node.output("value", FlowDataType.FLOAT));
        }
        for (String id : List.of("threshold", "range")) {
            WorldGenNodeDefinition.Builder node = node(id, title(id));
            number(node, "in", 0f);
            if (id.equals("threshold")) number(node, "threshold", 0f);
            else {
                number(node, "min", 0f);
                number(node, "max", 1f);
            }
            register(registry, node.output("mask", FlowDataType.BOOLEAN));
        }
        for (String id : List.of("and", "or", "not")) {
            WorldGenNodeDefinition.Builder node = node(id, title(id));
            node.input(id.equals("not") ? "in" : "a", FlowDataType.BOOLEAN, false, "toggle");
            if (!id.equals("not")) node.input("b", FlowDataType.BOOLEAN, false, "toggle");
            register(registry, node.output("mask", FlowDataType.BOOLEAN));
        }
        for (String kind : List.of("float", "density", "block", "surface", "biome")) {
            FlowDataType type = kind.equals("biome") ? FlowDataType.BIOME : kind.equals("block") || kind.equals("surface") ? FlowDataType.BLOCK : FlowDataType.FLOAT;
            Object fallback = type.equals(FlowDataType.BIOME) ? "minecraft:plains" : type.equals(FlowDataType.BLOCK) ? "minecraft:stone" : 0f;
            String widget = type.equals(FlowDataType.BLOCK) ? "material" : type.equals(FlowDataType.BIOME) ? "searchable" : "number";
            WorldGenNodeDefinition.Builder select = node("select_" + kind, "Select " + title(kind));
            select.input("mask", FlowDataType.BOOLEAN, false, "toggle").input("true_value", type, fallback, widget).input("false_value", type, fallback, widget);
            register(registry, select.output("value", type));
            WorldGenNodeDefinition.Builder rules = node("ordered_rules_" + kind, "Ordered " + title(kind) + " Rules");
            for (int index = 1; index <= 4; index++) {
                rules.input("mask_" + index, FlowDataType.BOOLEAN, false, "toggle").input("value_" + index, type, fallback, widget);
            }
            rules.input("fallback", type, fallback, widget);
            register(registry, rules.output("value", type));
        }
        for (String operation : List.of("union", "intersection", "subtract", "smooth_union", "smooth_intersection", "smooth_subtract")) {
            WorldGenNodeDefinition.Builder node = node("density_" + operation, "Density " + title(operation));
            number(node, "a", 0f);
            number(node, "b", 0f);
            if (operation.startsWith("smooth_")) number(node, "smoothness", 1f);
            register(registry, node.output("value", FlowDataType.FLOAT));
        }
        register(registry, node("named_field", "Named Field").input("name", FlowDataType.STRING, "terrain", "text").output("value", FlowDataType.FLOAT));
        register(registry, node("output_field", "Output Field").input("value", FlowDataType.FLOAT, 0f, "number"));
        for (String id : List.of("surface_height", "surface_depth", "surface_slope", "fluid_depth")) {
            register(registry, node(id, title(id)).category("Surface").output("out", FlowDataType.FLOAT));
        }
        register(registry, node("surface_normal", "Surface Normal").category("Surface")
            .input("axis", FlowDataType.STRING, "y", "dropdown", List.of("x", "y", "z")).output("out", FlowDataType.FLOAT));
        register(registry, node("surface_biome", "Surface Biome").category("Surface").output("biome", FlowDataType.BIOME));
        register(registry, node("block_state", "Block State").category("Surface")
            .input("block", FlowDataType.STRING, "minecraft:stone", "text").output("block", FlowDataType.BLOCK));
    }

    private static WorldGenNodeDefinition.Builder node(String id, String name) {
        return WorldGenNodeDefinition.builder(id, name).category("Fields");
    }

    private static void number(WorldGenNodeDefinition.Builder node, String name, Object value) {
        node.input(name, FlowDataType.FLOAT, value, "number");
    }

    private static void register(WorldGenNodeRegistry registry, WorldGenNodeDefinition.Builder builder) {
        if (registry.getDefinitionByLocalId(builder.id()) != null) throw new IllegalStateException("Duplicate WorldGen Node: " + builder.id());
        registry.register(builder.build());
    }

    private static String title(String value) {
        StringBuilder result = new StringBuilder();
        for (String word : value.split("_")) {
            if (!result.isEmpty()) result.append(' ');
            result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return result.toString();
    }

    static void describe(WorldGenNodeDefinition.Builder builder) {
        String id = builder.id();
        builder.metadata("coordinateEvaluation", "Inputs evaluate at the caller's world X, Y and Z in blocks. Coordinate nodes resample their connected source at transformed coordinates. Scalar literals stay constant.")
            .metadata("seedBehavior", "Pure arithmetic preserves the caller's world seed. A noise seed input is an offset added to the world seed before Long.hashCode conversion.");
        builder.metadata("runtimeSupport", Map.of("hybrid", !id.equals("placed_feature"),
            "vanilla", List.of("biome_constant", "biome_profile", "biome_select", "biome_blend", "climate_map", "biome_climate_router", "output_biome",
                "ore_vein", "vegetation_patch", "liquid_lake", "disk", "boulder", "placed_feature", "scatter", "output_features", "structure_placement", "output_structures", "spawn_rule", "output_spawns").contains(id),
            "limitations", "Vanilla forbids terrain, surface, cave and named-field graphs. Allowed feature, biome, structure and spawn nodes still require the supported literal datapack subset. Hybrid cannot execute a placed_feature catalog reference."));
        commonPins(builder);
        if (List.of("simplex", "perlin", "value", "cellular", "white").contains(id)) noise(builder, id);
        if (List.of("fbm", "ridged", "ping_pong").contains(id)) fractal(builder, id);
        if (id.startsWith("domain_warp_")) warp(builder, id);
        if (id.startsWith("world_")) {
            builder.description("Returns The Current World " + id.substring(6).toUpperCase() + " Coordinate In Blocks At The Sampling Point")
                .metadata("behavior", "Returns the caller coordinate, including an explicit sampler's transformed coordinate.");
            output(builder, "value", "Current sample coordinate in blocks, including fractional positions.", "blocks");
        }
        if (id.startsWith("sample_") || id.startsWith("coordinate_")) coordinates(builder, id);
        if (id.equals("spaced_centers")) centers(builder);
        if (id.equals("curve") || id.equals("spline")) curve(builder, id);
        if (id.startsWith("select_") || id.startsWith("ordered_rules_")) selection(builder, id);
        if (id.startsWith("density_") && !id.equals("density_combine") && !id.equals("density_from_height")) density(builder, id);
        switch (id) {
            case "smoothstep" -> {
                builder.description("Maps A Value Between Two Edges To A Clamped Smooth 0 To 1 Transition")
                    .metadata("behavior", "t=clamp((in-min)/(max-min),0,1), result=t*t*(3-2*t). Equal edges produce a step at max.")
                    .metadata("examples", List.of("min=60,max=80 turns world_y into a smooth altitude mask."));
                output(builder, "value", "Smooth transition value, clamped to 0 through 1.", "unitless", 0f, 1f);
            }
            case "lerp" -> {
                builder.description("Interpolates From A To B By T And Extrapolates When T Lies Outside 0 To 1")
                    .metadata("behavior", "Returns a+(b-a)*t. T is not clamped.");
                input(builder, "t", "Interpolation weight. Zero chooses a, one chooses b. Values outside 0 through 1 extrapolate.", "unitless");
            }
            case "divide" -> builder.description("Divides A By B And Returns Zero When The Denominator Is Zero").metadata("behavior", "a/b with exactly zero b returning zero.");
            case "power" -> builder.description("Raises Base To Exponent Using Floating Point Power").metadata("limitations", List.of("Negative base with a fractional exponent can produce NaN. Overflow can produce infinity."));
            case "smooth_min", "smooth_max" -> builder.description("Combines Two Values With A Polynomial Smooth " + (id.equals("smooth_min") ? "Minimum" : "Maximum"))
                .metadata("behavior", "Polynomial smoothing over smoothness value units. Nonpositive smoothness selects the hard minimum or maximum.");
            case "threshold" -> builder.description("Returns True When In Is Greater Than Or Equal To Threshold").metadata("behavior", "Inclusive in>=threshold comparison.");
            case "range" -> builder.description("Returns True When In Falls Within The Inclusive Minimum And Maximum").metadata("behavior", "in>=min and in<=max. Reversed bounds match no values.");
            case "and", "or", "not" -> builder.description("Combines Boolean Masks Using Logical " + title(id)).metadata("behavior", id.equals("not") ? "Negates in." : "Combines a and b using " + id + ".");
            case "named_field" -> {
                builder.description("Samples A Named Project Field At The Current Coordinates And World Seed")
                    .metadata("behavior", "Looks up a field graph in this project's fields map. The field's output_field value evaluates in the caller's coordinate context.")
                    .metadata("limitations", List.of("name must be literal. Missing fields and recursive cycles are rejected. Fields using surface context can only be consumed from Surface, Feature, Structure or Spawn stages, including transitive field references."))
                    .metadata("examples", List.of("Store continental height in fields.terrain, then reuse named_field name=terrain in terrain, climate and surface graphs."));
                builder.inputInfo("name", "Literal key in the project's fields map. References are validated before execution.", Map.of("literalOnly", true, "pattern", "[a-z][a-z0-9_]{0,63}"));
            }
            case "output_field" -> builder.description("Defines The Numeric Result Of A Named Project Field Graph")
                .metadata("behavior", "The field graph's endpoint. Connect the reusable field result to value.");
            case "biome_filter" -> builder.description("Matches The Evaluated Candidate Biome Against The Requested Biome Identity")
                .metadata("behavior", "Compares normalized biome identities using the actual surface or candidate context.")
                .metadata("limitations", List.of("Available in Surface, Feature and Spawn contexts. Unavailable in Terrain, Biome and named-field graphs to avoid recursive biome evaluation."));
            case "surface_height", "surface_depth", "surface_slope", "surface_normal", "fluid_depth", "surface_biome", "block_state",
                "surface_rule", "material_layer", "height_band", "slope_mask", "beach_rule", "underwater_rule", "snow_rule", "output_block" -> surface(builder, id);
            case "scatter", "poisson_scatter", "spawn_rule" -> placement(builder, id);
            case "biome_blend" -> {
                builder.description("Chooses Biome B At Weight 0.5 Or Greater And Biome A Below 0.5")
                    .metadata("behavior", "Discrete biome selection at a weight threshold of 0.5.");
                input(builder, "weight", "Values below 0.5 choose biome a. Values of 0.5 or greater choose biome b.", "unitless");
            }
            case "height_filter" -> {
                builder.description("Accepts Samples Whose World Y Is Within The Inclusive Minimum And Maximum");
                input(builder, "min", "Lowest accepted sample world Y, inclusive.", "blocks");
                input(builder, "max", "Highest accepted sample world Y, inclusive.", "blocks");
            }
            case "chance_filter" -> builder.metadata("behavior", "Hashes integer X/Z coordinates with the combined world seed and salt. Compares the deterministic random result against chance. Y does not change the result.");
            case "biome_profile" -> builder.metadata("behavior", "Resolves the literal or connected project profile identity and retains that profile ID for routing. vanillaBaseBiome determines the actual Hybrid Paper biome. Profile vanilla policy flags supply defaults unless explicitly overridden by this node's literal keep_vanilla_* inputs. surfaceReference selects a surfaceGraph node instance with exactly one BLOCK output. Exact node ID is preferred, with surface: prefixed compatibility lookup. Blank uses global output_block. Nonblank references require Hybrid mode.")
                .metadata("biomeIdentity", Map.of("routing", "profile ID", "hybridPaperBiome", "vanillaBaseBiome", "vanillaPolicyDefaults", "profile flags", "vanillaPolicyOverrides", "explicit node literals only"));
            case "seed_offset" -> {
                builder.description("Resamples The Connected Input At The Same Coordinates With An Added Seed Offset")
                    .metadata("behavior", "Evaluates the connected in field at unchanged X, Y and Z with worldSeed+offset. Dynamic offsets are sampled in the caller context.")
                    .metadata("seedBehavior", "Changes the source context world seed by offset. The source's own noise seed offset is then added normally.")
                    .metadata("limitations", List.of("A constant input remains constant because it does not depend on the seed."));
                input(builder, "offset", "Offset added to the world seed before resampling the connected in field.", "seed offset");
                input(builder, "in", "Connected source field to resample at the same coordinates with the adjusted seed.", "source units");
            }
            default -> { }
        }
        arithmetic(builder, id);
    }

    private static void commonPins(WorldGenNodeDefinition.Builder builder) {
        input(builder, "seed", "Deterministic node seed offset added to the world seed. Zero keeps the world seed.", "seed offset");
        input(builder, "frequency", "Noise frequency in inverse blocks. 0.01 samples about one noise unit per 100 world blocks.", "1/blocks");
        input(builder, "source", "Connected field evaluated at this node's sampling coordinates. A literal source remains constant.", "source units");
        input(builder, "in", "Input value at the current sampling coordinates.", "input units");
        input(builder, "a", "First operand at the current sampling coordinates.", "input units");
        input(builder, "b", "Second operand at the current sampling coordinates.", "input units");
        input(builder, "min", "Inclusive lower bound in the same units as the compared value.", "input units");
        input(builder, "max", "Inclusive upper bound in the same units as the compared value.", "input units");
        input(builder, "value", "Numeric value used by this field or output stage.", "field units");
        input(builder, "mask", "Boolean condition evaluated at the current sampling coordinates.", "boolean");
        input(builder, "density", "Signed density at the sampling point. Positive means solid and negative means empty.", "density");
        input(builder, "smoothness", "Polynomial blend width in the same units as the input values. Nonpositive values use a hard boundary.", "input units");
        input(builder, "base", "Base value for floating point exponentiation.", "input units");
        input(builder, "exponent", "Power applied to base. Fractional exponents require a nonnegative base for a real result.", "unitless");
        output(builder, "value", "Computed result at the current sampling coordinates.", "field units");
        output(builder, "out", "Computed result at the current sampling coordinates.", "field units");
        input(builder, "height", "World height used by the terrain shape or density conversion.", "blocks");
        input(builder, "depth", "Vertical depth controlling this terrain or material operation.", "blocks");
        input(builder, "width", "Width controlling the generated shape in world blocks.", "blocks");
        input(builder, "amount", "Multiplier controlling the strength of this generated terrain shape.", "multiplier");
        input(builder, "scale", "Spatial scale control for this terrain or cave shape. Read this node's behavior for frequency direction.", "multiplier");
        input(builder, "ocean", "Ocean subtraction amount. Continental Shelf subtracts ocean times 24 blocks.", "multiplier");
        input(builder, "roughness", "Multiplier controlling terrain height variation.", "multiplier");
        input(builder, "terraces", "Number of elevation divisions used by the stepped terrain shape.", "count");
        input(builder, "step_count", "Number of uniform divisions used to quantize the input into terraces.", "count");
        input(builder, "offset", "Offset added to the world seed when resampling this field.", "seed offset");
        input(builder, "biome", "Minecraft biome or project profile identity used by this selection or restriction.", "biome id");
        input(builder, "profile", "Project biome profile identity, or a Minecraft biome identity.", "biome id");
        input(builder, "true_biome", "Biome selected when mask is true.", "biome id");
        input(builder, "false_biome", "Biome selected when mask is false.", "biome id");
        for (String climate : List.of("temperature", "humidity", "continentalness", "erosion", "weirdness")) {
            input(builder, climate, "Climate coordinate used for " + climate + " routing at this sample.", "climate units");
        }
        input(builder, "temperature_scale", "Frequency multiplier for the fallback temperature noise field when no field is connected.", "multiplier");
        input(builder, "humidity_scale", "Frequency multiplier for the fallback humidity noise field when no field is connected.", "multiplier");
        for (String kind : List.of("features", "structures", "spawns")) {
            builder.inputInfo("keep_vanilla_" + kind, "Static biome-level policy retaining vanilla " + kind + ". Profile policy is the default unless this node supplies a literal override. Connections are rejected.",
                Map.of("units", "boolean", "literalOnly", true, "evaluation", "static biome policy"));
        }
        builder.inputInfo("override_vanilla", "Static biome-level policy replacing vanilla content in matching biomes. Configure a literal Boolean. Connections are rejected.",
            Map.of("units", "boolean", "literalOnly", true, "evaluation", "static biome policy"));
        input(builder, "threshold", "Comparison boundary for the connected value or built-in cave noise.", "input units");
        input(builder, "min_y", "Lowest allowed world Y in blocks, inclusive.", "blocks");
        input(builder, "max_y", "Highest allowed world Y in blocks, inclusive.", "blocks");
        input(builder, "chance", "Deterministic acceptance probability from zero through one.", "probability", 0f, 1f);
        input(builder, "salt", "Deterministic randomization salt for this rule.", "seed offset");
        input(builder, "placements", "Connected ordered placement chain applied by this stage.", "placement chain");
        input(builder, "table", "Connected spawn rule chain applied by this stage.", "spawn chain");
        input(builder, "block_below", "Optional required block directly beneath a spawn candidate.", "block id");
        input(builder, "min_group", "Smallest number of entities in a selected spawn group.", "count");
        input(builder, "max_group", "Largest number of entities in a selected spawn group.", "count");
        input(builder, "min_light", "Lowest accepted candidate light level, inclusive.", "light level", 0f, 15f);
        input(builder, "max_light", "Highest accepted candidate light level, inclusive.", "light level", 0f, 15f);
        input(builder, "time", "Allowed world time: any, day or night.", "time policy");
        input(builder, "weather", "Allowed world weather: any, clear, rain or thunder.", "weather policy");
        output(builder, "biome", "Chosen biome identity and its vanilla content policy.", "biome choice");
        output(builder, "density", "Signed density, with positive values meaning solid and negative values meaning empty.", "density");
        output(builder, "feature", "Feature recipe consumed by a placement chain.", "feature");
        output(builder, "placement", "Ordered feature placements accumulated by this node.", "placement chain");
        output(builder, "structure", "Ordered structure placements accumulated by this node.", "structure chain");
        output(builder, "spawn", "Ordered spawn rules accumulated by this node.", "spawn chain");
        output(builder, "mask", "True when the node's condition matches at the sampling point.", "boolean");
    }

    private static void noise(WorldGenNodeDefinition.Builder builder, String id) {
        builder.description("Samples Deterministic " + title(id) + " Noise At World Coordinates Using The World Seed And Node Seed Offset");
        output(builder, "out", "Deterministic noise value, approximately -1 through 1.", "unitless", -1f, 1f);
        builder.metadata("examples", List.of("simplex frequency=0.002 gives broad regions. Remap -1..1 to 40..140 for terrain height in blocks."));
        if (id.equals("white")) builder.metadata("behavior", "Hashes exact floating point X, Y and Z bits with the combined seed. Nearby positions are not smoothed.");
        else if (id.equals("cellular")) {
            builder.metadata("behavior", "FastNoiseLite Cellular with CellValue return type. Returns the signed random value of the nearest cell, not distance to a cell or border.")
                .metadata("limitations", List.of("distance_func selects the nearest-cell metric but does not change the CellValue return type. Use spaced_centers for actual nearest-center distance."));
            builder.inputInfo("distance_func", "Nearest-cell metric. euclidean, euclidean_sq, manhattan or hybrid. Output remains CellValue in approximately -1 through 1.", Map.of());
        } else builder.metadata("behavior", "Samples three-dimensional " + id + " noise at the caller's coordinates. Use sample_2d to pin Y to zero.");
    }

    private static void fractal(WorldGenNodeDefinition.Builder builder, String id) {
        builder.description("Resamples A Source Field Across Octaves With Frequency, Amplitude And Deterministic Seed Changes")
            .metadata("behavior", "Each octave resamples source at XYZ*lacunarity^octave with world seed+node seed offset+octave index. Amplitude is gain^octave. Normalize by total amplitude. Ridged maps each sample to 1-abs(sample). Ping-pong folds sample*strength into a reflected triangle.")
            .metadata("limitations", List.of("A literal source remains constant across coordinates. Ridged and ping-pong reshape the octave samples. Output range depends on source range and parameters."));
        input(builder, "octaves", "Number of octave samples, rounded and clamped to one through sixteen. Higher counts increase evaluation cost.", "count", 1f, 16f);
        builder.metadata("seedBehavior", "Octave i evaluates source with world seed + this node seed offset + i. Connected source noise adds its own node seed offset.");
        if (id.equals("ping_pong")) output(builder, "out", "Normalized reflected-triangle octave result, between zero and one.", "unitless", 0f, 1f);
        builder.inputInfo("lacunarity", "Positive coordinate frequency multiplier for each successive octave. Two doubles detail frequency.", Map.of("units", "multiplier", "exclusiveMinimum", 0));
        input(builder, "gain", "Amplitude multiplier for each successive octave, from zero through one. 0.5 halves each smaller layer's contribution.", "multiplier", 0f, 1f);
        builder.inputInfo("ping_pong_strength", "Positive strength applied before folding each octave into a repeating zero through one shape.", Map.of("units", "multiplier", "exclusiveMinimum", 0));
    }

    private static void warp(WorldGenNodeDefinition.Builder builder, String id) {
        builder.description("Warps Sampling Coordinates With " + (id.endsWith("gradient") ? "Basic Grid" : "OpenSimplex2") + " And Resamples The Connected Source")
            .metadata("behavior", "FastNoiseLite DomainWarp changes world X, Y and Z, then the connected source is evaluated at that new point. It does not add noise to the source value.")
            .metadata("limitations", List.of("A constant source stays constant. Warping affects the connected source's coordinate evaluation, not its output range."))
            .metadata("examples", List.of("Connect simplex to source, set frequency=0.005 and amplitude=40 for a 40-block coordinate displacement scale."));
        input(builder, "amplitude", "Domain warp displacement amplitude in world blocks, independent of the source value's units.", "blocks");
        output(builder, "out", "Source field sampled at warped coordinates. Units and range follow the source.", "source units");
    }

    private static void coordinates(WorldGenNodeDefinition.Builder builder, String id) {
        String behavior;
        if (id.startsWith("sample_")) {
            behavior = "Evaluate connected source at explicit X and Z" + (id.equals("sample_2d") ? " with Y fixed to zero." : " and Y.") + " Omitted coordinate pins inherit the caller coordinate.";
            builder.description(id.equals("sample_2d") ? "Samples A Connected Field At X And Z With Y Fixed To Zero" : "Samples A Connected Field At Explicit World Coordinates");
            for (String axis : List.of("x", "y", "z")) builder.inputInfo(axis, "Explicit " + axis.toUpperCase() + " coordinate in blocks. Omit to use the current coordinate.", Map.of("units", "blocks", "defaultBehavior", "caller coordinate"));
        } else {
            behavior = id.equals("coordinate_scale") ? "Multiply X, Y and Z by scale_x, scale_y and scale_z before sampling source. Larger scale increases visible frequency."
                : id.equals("coordinate_offset") ? "Add offset_x, offset_y and offset_z to caller coordinates before sampling source."
                : "Rotate caller coordinates around world origin in X, then Y, then Z order using angle_x, angle_y and angle_z in degrees.";
            builder.description("Transforms World Coordinates With " + title(id.substring(11)) + " Before Resampling The Connected Source");
            for (String axis : List.of("x", "y", "z")) {
                input(builder, "scale_" + axis, "Multiplier applied to world " + axis.toUpperCase() + " before source sampling. Zero collapses this axis.", "multiplier");
                input(builder, "offset_" + axis, "World " + axis.toUpperCase() + " offset added before source sampling.", "blocks");
                input(builder, "angle_" + axis, "Rotation about world " + axis.toUpperCase() + " through the origin. Rotations apply in X, Y, Z order.", "degrees");
            }
        }
        builder.metadata("behavior", behavior).metadata("limitations", List.of("The connected source is resampled. A literal source remains constant. Source units and range are preserved."));
        output(builder, "value", "Source field at transformed coordinates, retaining source units and range.", "source units");
    }

    private static void centers(WorldGenNodeDefinition.Builder builder) {
        builder.description("Finds A Stable Jittered Grid Center And Exposes Its Position, Distance, Identity And Shared Random Selection")
            .metadata("behavior", "One center per X/Z grid cell, jittered within its cell. Finds the nearest center from a bounded 5 by 5 cell neighborhood. Y is ignored.")
            .metadata("seedBehavior", "Cell center and random are stable for world seed plus node seed offset, spacing, jitter and cell coordinates. chance compares the shared per-center random against its input.")
            .metadata("limitations", List.of("Spacing must be positive and finite. Jitter must be between zero and one. This is a jittered grid, not Poisson disk sampling."))
            .metadata("examples", List.of("Use distance<12 as an island mask. Reuse cell_id or random to correlate island material and vegetation. chance=0.3 selects roughly 30 percent of centers."));
        builder.inputInfo("spacing", "Grid cell width in blocks. Must be greater than zero.", Map.of("units", "blocks", "exclusiveMinimum", 0));
        input(builder, "jitter", "Fraction of cell width available for center displacement. Zero centers the grid. One permits the full cell.", "unitless", 0f, 1f);
        input(builder, "chance", "Probability threshold for the selected center's shared random value. Does not remove centers from nearest-center lookup.", "probability", 0f, 1f);
        output(builder, "center_x", "Nearest jittered center's world X coordinate.", "blocks");
        output(builder, "center_z", "Nearest jittered center's world Z coordinate.", "blocks");
        builder.outputInfo("distance", "Euclidean horizontal distance from the sample to the nearest center in blocks.", Map.of("units", "blocks", "min", 0));
        output(builder, "cell_id", "Stable identity including seed, spacing, jitter and nearest grid cell coordinates.", "identity");
        output(builder, "random", "Deterministic random value shared by every sample selecting this center.", "unitless", 0f, 1f);
        output(builder, "chance", "True when this center's shared random is less than the chance input.", "boolean");
    }

    private static void curve(WorldGenNodeDefinition.Builder builder, String id) {
        builder.description("Maps A Value Through Literal Control Points Using " + (id.equals("spline") ? "Cubic Hermite" : "Linear") + " Interpolation")
            .metadata("behavior", "Control points are ordered input:output pairs. Values outside the first and last input coordinates clamp to the endpoint outputs.")
            .metadata("limitations", List.of("points is literal configuration and cannot be connected. Use 2 through 1024 finite points with distinct input coordinates. Points are sorted by input coordinate. Cubic interpolation can overshoot output values."))
            .metadata("examples", List.of("points=-1:20,0:64,0.6:80,1:180 maps continental noise into ocean, plains and mountain elevations."));
        builder.inputInfo("points", "Literal ordered input:output control pairs, for example -1:20,0:64,1:180. Connections are unsupported.", Map.of("literalOnly", true, "units", "input:output pairs"));
        output(builder, "value", "Mapped curve value. Units follow control point outputs. Spline may overshoot.", "control point output units");
    }

    private static void selection(WorldGenNodeDefinition.Builder builder, String id) {
        boolean ordered = id.startsWith("ordered_rules_");
        String kind = id.substring(ordered ? 14 : 7);
        builder.description(ordered ? "Chooses The First Matching " + title(kind) + " Rule In Four Ordered Slots Or Uses The Explicit Fallback"
            : "Chooses One " + title(kind) + " Value From A Boolean Mask At The Current Sample")
            .metadata("behavior", ordered ? "Evaluate masks 1 through 4 in order. The first true mask selects its matching value. No match selects fallback."
                : "True mask selects true_value. False mask selects false_value.")
            .metadata("semanticType", kind)
            .metadata("limitations", List.of("Selection is discrete. Only the selected branch contributes its value. Block and surface values may be typed surface rules."));
        for (int index = 1; index <= 4; index++) {
            input(builder, "mask_" + index, "Condition for ordered slot " + index + ". Earlier matching slots take priority.", "boolean");
            input(builder, "value_" + index, "Value selected when slot " + index + " is the first matching rule.", kind + " units");
        }
        if (id.equals("ordered_rules_surface")) builder.description("Resolves Matching Surface Rules In Four Ordered Slots With Depth Fallback")
            .metadata("behavior", "Evaluate masks 1 through 4 in order. Matching surface rules are resolved in order until one applies at this depth. Declining rules fall through to later matching rules and then the explicit fallback.")
            .metadata("limitations", List.of("A matching surface rule can decline the current depth, so later matching rules and fallback remain eligible."));
        input(builder, "true_value", "Value selected when mask is true.", kind + " units");
        input(builder, "false_value", "Value selected when mask is false.", kind + " units");
        input(builder, "fallback", "Value selected when none of the four ordered masks matches.", kind + " units");
        output(builder, "value", "Value from the selected branch at the current sample.", kind + " units");
        if (id.equals("ordered_rules_surface")) {
            for (int index = 1; index <= 4; index++) input(builder, "value_" + index, "Surface rule for matching slot " + index + ". A declining rule allows the next matching slot to apply.", "surface rule");
            input(builder, "fallback", "Surface rule used when all matching slot rules decline or no mask matches.", "surface rule");
            output(builder, "value", "Ordered surface sequence that resolves the first applicable matching rule or fallback at this depth.", "surface rule");
        }
    }

    private static void density(WorldGenNodeDefinition.Builder builder, String id) {
        String behavior = id.endsWith("subtract") ? "min(a,-b), retaining A where B is empty."
            : id.endsWith("intersection") ? "min(a,b), solid only where both inputs are positive." : "max(a,b), solid where either input is positive.";
        builder.description("Combines Positive Solid Density With " + title(id.substring(8)))
            .metadata("behavior", (id.contains("smooth_") ? "Polynomial smoothing of " : "Hard ") + behavior)
            .metadata("semanticType", "density").metadata("densityConvention", "Positive means solid, negative means empty and zero is the boundary.");
        input(builder, "a", "First density. Positive is solid, negative is empty.", "density");
        input(builder, "b", "Second density. Positive is solid, negative is empty. Subtraction removes this shape.", "density");
        output(builder, "value", "Combined signed density, with positive values marking solid terrain.", "density");
    }

    private static void arithmetic(WorldGenNodeDefinition.Builder builder, String id) {
        switch (id) {
            case "add" -> builder.metadata("behavior", "Returns a+b without clamping.");
            case "multiply" -> builder.metadata("behavior", "Returns a*b without clamping.");
            case "min", "max", "abs" -> builder.metadata("behavior", "Returns " + id + " of the inputs without changing their coordinate evaluation.");
            case "remap" -> {
                builder.metadata("behavior", "Linearly maps from_min..from_max to to_min..to_max. Values outside the input interval extrapolate. Equal source bounds return to_min.");
                for (String name : List.of("from_min", "from_max")) input(builder, name, "Source interval endpoint. Input values outside the interval extrapolate.", "input units");
                for (String name : List.of("to_min", "to_max")) input(builder, name, "Target interval endpoint defining result units.", "output units");
                output(builder, "out", "Remapped result. No clamp is applied to values beyond the source interval.", "target units");
            }
            case "clamp" -> builder.metadata("behavior", "Restricts in between min and max. Use ascending bounds.");
            case "terrain_density" -> {
                builder.metadata("behavior", "target=base+54*continentalness+48*max(0,weirdness)-28*max(0,-erosion)+24*depth. Density=(target-worldY)/18 plus seeded simplex cave noise times 0.18.");
                input(builder, "base", "Baseline world height before climate offsets are applied.", "blocks");
                input(builder, "depth", "Climate depth coordinate. Each unit adds 24 blocks to target height.", "climate units");
                output(builder, "density", "Signed terrain density with a small built-in cave perturbation. Positive means solid.", "density");
            }
            case "continental_shelf" -> {
                builder.metadata("behavior", "Simplex at frequency 0.0016/max(0.05,scale), remapped from -1..1 to 28..112 blocks, minus ocean*24 blocks.");
                output(builder, "out", "Continental terrain height in blocks. Range depends on ocean subtraction.", "blocks");
            }
            case "mountain_range" -> {
                builder.metadata("behavior", "Simplex frequency 0.0048/max(0.05,scale). Height=clamp((abs(noise)-0.22)*180*amount,0,148).");
                output(builder, "out", "Mountain height contribution clamped to zero through 148 blocks.", "blocks", 0f, 148f);
            }
            case "river_network" -> {
                builder.metadata("behavior", "CellValue cellular noise at 0.0025*max(0.05,density), remapped from 0..0.09 into -depth..0 and clamped there.")
                    .metadata("limitations", List.of("This preset uses CellValue patches, not cell-edge distance or a connected hydrological river simulation."));
                input(builder, "density", "Frequency multiplier for cellular patch spacing, clamped to at least 0.05.", "multiplier");
                output(builder, "out", "Nonpositive terrain height contribution between negative depth and zero when depth is nonnegative.", "blocks");
            }
            case "eroded_peaks" -> {
                builder.metadata("behavior", "Simplex frequency 0.0065. Quantizes clamp((abs(noise)-0.15)*150*amount,0,128) using terraces.");
                output(builder, "out", "Stepped mountain height contribution in blocks.", "blocks");
            }
            case "badlands_plateau" -> {
                builder.metadata("behavior", "Quantizes clamp(height+simplex(0.009)*erosion*30,42,156) using nine terrace divisions.");
                input(builder, "erosion", "Height variation multiplier. Noise contributes up to approximately erosion times 30 blocks before clamping.", "multiplier");
                output(builder, "out", "Terraced badlands world height in blocks.", "blocks");
            }
            case "volcanic_field" -> {
                builder.metadata("behavior", "clamp(height+cellularCellValue(0.007)*roughness*80,30,190).");
                output(builder, "out", "Volcanic world height clamped to 30 through 190 blocks.", "blocks", 30f, 190f);
            }
            case "cave_noise" -> builder.metadata("behavior", "Signed simplex noise at the configured frequency and combined seed. Negative density can carve empty space.");
            case "worm_cave" -> {
                builder.metadata("behavior", "Simplex frequency 0.015 plus radius*0.05.")
                    .metadata("limitations", List.of("radius biases the noise density. It is not a geometric tube radius or a simulated worm path."));
                input(builder, "radius", "Noise density bias. Adds radius times 0.05 to simplex density.", "density bias multiplier");
            }
            case "cheese_cave" -> builder.metadata("behavior", "Simplex frequency 0.04 minus threshold. Negative values mark carveable space.");
            case "ravine" -> {
                builder.metadata("behavior", "abs(simplex(X,0,Z,frequency=0.01))-width*0.01. Independent of sample Y.");
                input(builder, "width", "Subtracts width times 0.01 from absolute planar noise density.", "density bias multiplier");
            }
            case "cave_system" -> builder.metadata("behavior", "simplex(X,Y,Z,frequency=0.018*scale)-0.42/max(0.05,amount). Higher scale increases spatial frequency.");
            case "density_combine" -> builder.metadata("behavior", "Returns min(a,b), combining negative carveable regions from either cave density input.");
            case "carve_if" -> builder.metadata("behavior", "When mask is true return density. When mask is false return positive one, declining to carve this sample.");
            case "density_from_height" -> {
                builder.metadata("behavior", "Returns (height-worldY)/max(1,falloff). Positive values are solid below height.");
                input(builder, "height", "Terrain surface world Y in blocks.", "blocks");
                input(builder, "falloff", "Vertical distance in blocks that changes density by one, clamped to at least one.", "blocks");
                output(builder, "density", "Signed density, positive below the chosen height.", "density");
            }
            default -> { }
        }
    }

    private static void surface(WorldGenNodeDefinition.Builder builder, String id) {
        builder.metadata("coordinateEvaluation", "Surface rules evaluate at each candidate solid voxel. Context carries the column surface height, signed depth, actual finite-difference slope, normal, fluid depth and evaluated biome.");
        switch (id) {
            case "surface_height" -> {
                builder.description("Returns The Actual Solid Surface Height For The Current Column");
                output(builder, "out", "World Y of the column's highest solid terrain surface.", "blocks");
            }
            case "surface_depth" -> {
                builder.description("Returns Signed Depth Below The Current Column's Actual Solid Surface");
                output(builder, "out", "Surface height minus current Y. Zero is the top solid voxel, positive is below and negative is above.", "blocks");
            }
            case "surface_slope" -> {
                builder.description("Returns The Actual Terrain Gradient As Vertical Rise Per Horizontal Block");
                builder.outputInfo("out", "Finite-difference height gradient magnitude. Zero is flat, one is a 45-degree rise.", Map.of("units", "rise/run", "min", 0));
            }
            case "surface_normal" -> {
                builder.description("Returns One Component Of The Unit Terrain Surface Normal");
                input(builder, "axis", "Normal component to return. x and z give facing direction, y gives upward facing amount.", "axis");
                output(builder, "out", "Chosen unit normal component derived from terrain height gradients.", "unitless", -1f, 1f);
            }
            case "fluid_depth" -> {
                builder.description("Returns The Number Of Fluid Blocks Above The Column's Solid Surface");
                builder.outputInfo("out", "Nonnegative fluid depth above the solid surface. Zero means an exposed or dry surface.", Map.of("units", "blocks", "min", 0));
            }
            case "surface_biome" -> {
                builder.description("Returns The Evaluated Biome Identity At The Current Surface Sample");
                output(builder, "biome", "Current evaluated biome id, including project biome routing.", "biome id");
            }
            case "block_state" -> {
                builder.description("Creates A Block State From A Literal Minecraft Identifier And Explicit Properties")
                    .metadata("behavior", "Parses and validates the literal block state once while compiling. Surface resolution returns independent block data.")
                    .metadata("examples", List.of("block=minecraft:basalt[axis=x] creates horizontally oriented basalt."))
                    .metadata("limitations", List.of("The block input must be literal. Connected state strings are rejected during compilation."));
                builder.inputInfo("block", "Literal Minecraft block state with optional properties, for example minecraft:basalt[axis=x].", Map.of("literalOnly", true));
                output(builder, "block", "Validated block state retaining the configured properties.", "block state");
            }
            case "surface_rule" -> {
                builder.description("Applies A Top Block At Depth Zero And A Filler For The Next Configured Solid Layers");
                input(builder, "top", "Block at signed surface depth zero. A connected surface rule may decline this sample.", "block state");
                input(builder, "filler", "Block at depths one through depth inclusive. Outside that range the rule declines.", "block state");
                input(builder, "depth", "Number of filler blocks below the top. Zero applies the top block only.", "blocks");
            }
            case "material_layer" -> {
                builder.description("Applies A Block In The First Depth Solid Layers Below The Surface");
                input(builder, "depth", "Layer count including the top. Depth three covers signed depths zero, one and two.", "blocks");
            }
            case "height_band" -> {
                builder.description("Tests Whether The Current World Y Lies Within An Inclusive Height Interval");
                input(builder, "min", "Lowest matching world Y, inclusive.", "blocks");
                input(builder, "max", "Highest matching world Y, inclusive.", "blocks");
            }
            case "slope_mask" -> {
                builder.description("Tests Actual Terrain Rise Per Run Against Inclusive Gradient Bounds");
                input(builder, "min", "Minimum terrain gradient, inclusive. Zero is flat and one is a 45-degree slope.", "rise/run");
                input(builder, "max", "Maximum terrain gradient, inclusive. Compare surface_slope using the same rise/run units.", "rise/run");
            }
            case "beach_rule" -> builder.description("Applies Sand Near The Configured Surface Height Band With Limited Water Depth");
            case "underwater_rule" -> builder.description("Applies A Shallow Material Layer Where Water Covers The Solid Surface");
            case "snow_rule" -> builder.description("Applies A Snow Layer Above The Height Threshold Or In Snowy, Frozen And Ice Biomes");
            case "output_block" -> {
                builder.description("Applies The Selected Block Or Surface Rule When Replace Is Positive")
                    .metadata("behavior", "replace<=0 declines the override. replace>0 evaluates the block rule at the current surface sample.")
                    .metadata("limitations", List.of("y=0 is the legacy neutral value. Nonzero y and any connected y are unsupported and rejected. Use surface_depth and conditions for layers."));
                input(builder, "block", "Block state or surface rule to resolve at the current sample. A declining rule keeps the existing terrain.", "block state or surface rule");
                builder.inputInfo("y", "Legacy neutral control. Only literal zero is supported. Nonzero or connected values are rejected.", Map.of("units", "blocks", "literalOnly", true, "supportedValue", 0));
                input(builder, "replace", "Positive applies the block override. Zero or negative declines it. This is an enable gate, not a probability.", "gate");
            }
            default -> { }
        }
        input(builder, "min_y", "Minimum matching column surface height in world blocks.", "blocks");
        input(builder, "max_y", "Maximum matching column surface height in world blocks.", "blocks");
        input(builder, "min_fluid_depth", "Minimum fluid blocks covering the solid surface.", "blocks");
        input(builder, "max_fluid_depth", "Maximum fluid blocks covering the solid surface.", "blocks");
        if (!id.equals("block_state") && !id.equals("output_block")) input(builder, "block", "Block state used when this surface rule matches.", "block state");
        input(builder, "sand", "Beach material used when the height and fluid conditions match.", "block state");
        if (List.of("beach_rule", "underwater_rule", "snow_rule").contains(id)) input(builder, "depth", "Number of solid layers covered by this rule, including the top surface.", "blocks");
        output(builder, "surface", "Surface rule resolved per solid voxel. It can decline without replacing existing terrain.", "surface rule");
    }

    private static void placement(WorldGenNodeDefinition.Builder builder, String id) {
        builder.metadata("coordinateEvaluation", "Candidate masks and density are sampled at the actual feature or spawn candidate world X, Y and Z with the world seed.")
            .metadata("limitations", List.of("Hybrid candidate filters are not the Vanilla datapack placement subset. Unsupported Vanilla controls are rejected."));
        input(builder, "mask", "Candidate must satisfy this Boolean mask at its actual world position.", "boolean");
        input(builder, "filter", "Additional Boolean candidate filter, combined with mask.", "boolean");
        input(builder, "exclusion", "Candidate is rejected when this Boolean exclusion mask is true.", "boolean");
        input(builder, "density", "Candidate acceptance probability, clamped to zero through one and combined independently with placement chance.", "probability", 0f, 1f);
        input(builder, "chance", "Chance applied independently at each candidate position. A connected field is sampled there.", "probability", 0f, 1f);
        input(builder, "count", "Attempt budget per chunk, rounded and clamped from zero through 64. Connected budgets are tested at each candidate.", "attempts", 0f, 64f);
        input(builder, "min_slope", "Minimum candidate surface slope angle in degrees.", "degrees", 0f, 90f);
        input(builder, "max_slope", "Maximum candidate surface slope angle in degrees.", "degrees", 0f, 90f);
        input(builder, "substrate", "Optional required block beneath the candidate. Empty permits any suitable substrate.", "block id");
        builder.inputInfo("anchor", "auto preserves default placement. surface uses exposed ground, underground uses below-surface ground, submerged uses ground under water.", Map.of("units", "placement mode", "evaluation", "compile-time constant"));
        builder.inputInfo("cluster_size", "Local candidates attempted per cluster center, rounded to an integer from one through 64.", Map.of("units", "count", "min", 1, "max", 64, "step", 1, "evaluation", "compile-time constant"));
        builder.inputInfo("cluster_radius", "Maximum horizontal offset on each axis from the cluster center, from zero through 64 blocks.", Map.of("units", "blocks", "min", 0, "max", 64, "step", 1, "evaluation", "compile-time constant"));
        builder.inputInfo("min_spacing", "Minimum horizontal distance between candidate origins from this placement, including across chunk boundaries. Feature geometry can extend beyond origins.", Map.of("units", "blocks", "min", 0, "max", 256, "step", 1, "evaluation", "compile-time constant"));
        if (id.equals("poisson_scatter")) builder.metadata("behavior", "Uses deterministic spaced candidates with spacing and minimum-distance rejection. Applies the same actual-coordinate masks and cluster controls as Scatter.");
        if (id.equals("spawn_rule")) {
            builder.metadata("behavior", "Adds a spawn policy and filters Paper's actual spawn attempt position. auto preserves the category's physical-space behavior.");
            builder.metadata("limitations", List.of("Hybrid rules replace eligible Paper NATURAL attempts only where vanilla spawns are disabled by the effective biome policy.",
                "Hybrid does not inject a biome category table or schedule independent attempts. A category with no eligible Paper attempts cannot produce custom mobs through this hook.",
                "Natural spawning still requires suitable players, distance, difficulty, gamerules, light, space and mob caps. Authoring validity does not verify those conditions."));
        }
    }

    private static void input(WorldGenNodeDefinition.Builder builder, String name, String description, String units) {
        builder.inputInfo(name, description, Map.of("units", units));
    }

    private static void input(WorldGenNodeDefinition.Builder builder, String name, String description, String units, float min, float max) {
        builder.inputInfo(name, description, Map.of("units", units, "min", min, "max", max));
    }

    private static void output(WorldGenNodeDefinition.Builder builder, String name, String description, String units) {
        builder.outputInfo(name, description, Map.of("units", units));
    }

    private static void output(WorldGenNodeDefinition.Builder builder, String name, String description, String units, float min, float max) {
        builder.outputInfo(name, description, Map.of("units", units, "min", min, "max", max));
    }
}
