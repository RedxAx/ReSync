package restudio.resync.worldgen.registry;

import restudio.flow.data.FlowDataType;
import restudio.resync.flow.identity.PinId;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class WorldGenNodeDefinition {
    private final String id;
    private final String displayName;
    private final String category;
    private final List<PinDefinition> inputs;
    private final List<PinDefinition> outputs;
    private final int color;
    private final int priority;
    private final String description;
    private final boolean hidden;
    private final Map<String, Object> metadata;

    private WorldGenNodeDefinition(Builder builder) {
        this.id = builder.id;
        this.displayName = builder.displayName;
        this.category = builder.category;
        this.inputs = List.copyOf(builder.inputs);
        this.outputs = List.copyOf(builder.outputs);
        this.color = builder.color;
        this.priority = builder.priority;
        this.description = builder.description;
        this.hidden = builder.hidden;
        this.metadata = Map.copyOf(builder.metadata);
    }

    public String getId() {
        return id;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getCategory() {
        return category;
    }

    public List<PinDefinition> getInputs() {
        return inputs;
    }

    public List<PinDefinition> getOutputs() {
        return outputs;
    }

    public int getColor() {
        return color;
    }

    public int getPriority() {
        return priority;
    }

    public String getDescription() {
        return description;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public boolean isHidden() {
        return hidden;
    }

    public PinDefinition input(String name) {
        return inputs.stream().filter(pin -> pin.name().equals(name)).findFirst().orElse(null);
    }

    public PinDefinition input(PinId id) {
        return inputs.stream().filter(pin -> pin.id().equals(id)).findFirst().orElse(null);
    }

    public PinDefinition output(String name) {
        return outputs.stream().filter(pin -> pin.name().equals(name)).findFirst().orElse(null);
    }

    public PinDefinition output(PinId id) {
        return outputs.stream().filter(pin -> pin.id().equals(id)).findFirst().orElse(null);
    }

    public static Builder builder(String id, String displayName) {
        return new Builder(id, displayName);
    }

    public static class Builder {
        private final String id;
        private final String displayName;
        private String category = "World Gen";
        private final List<PinDefinition> inputs = new ArrayList<>();
        private final List<PinDefinition> outputs = new ArrayList<>();
        private int color = 0xFF228B22;
        private int priority = 2000;
        private String description = "";
        private boolean hidden;
        private final Map<String, Object> metadata = new LinkedHashMap<>();

        private Builder(String id, String displayName) {
            this.id = id;
            this.displayName = displayName;
        }

        public Builder category(String category) {
            this.category = category;
            return this;
        }

        public Builder input(String name, FlowDataType dataType, Object defaultValue, String widgetType) {
            return input(generatedPinId(name, PinDirection.INPUT), name, dataType, defaultValue, widgetType);
        }

        public Builder input(String name, FlowDataType dataType, Object defaultValue, String widgetType, List<String> options) {
            return input(generatedPinId(name, PinDirection.INPUT), name, dataType, defaultValue, widgetType, options);
        }

        public Builder input(String name, FlowDataType dataType, Object defaultValue, String widgetType, List<String> options, String description) {
            return input(generatedPinId(name, PinDirection.INPUT), name, dataType, defaultValue, widgetType, options, description);
        }

        public Builder input(PinId id, String name, FlowDataType dataType, Object defaultValue, String widgetType) {
            inputs.add(new PinDefinition(id, name, dataType, PinDirection.INPUT, defaultValue, widgetType, Map.of(), "", null, List.of()));
            return this;
        }

        public Builder input(PinId id, String name, FlowDataType dataType, Object defaultValue, String widgetType,
                             List<String> options) {
            inputs.add(new PinDefinition(id, name, dataType, PinDirection.INPUT, defaultValue, widgetType, Map.of(), "", null,
                options != null ? options : List.of()));
            return this;
        }

        public Builder input(PinId id, String name, FlowDataType dataType, Object defaultValue, String widgetType,
                             List<String> options, String description) {
            inputs.add(new PinDefinition(id, name, dataType, PinDirection.INPUT, defaultValue, widgetType, Map.of(), description,
                null, options != null ? options : List.of()));
            return this;
        }

        public Builder output(String name, FlowDataType dataType) {
            return output(generatedPinId(name, PinDirection.OUTPUT), name, dataType);
        }

        public Builder output(PinId id, String name, FlowDataType dataType) {
            outputs.add(new PinDefinition(id, name, dataType, PinDirection.OUTPUT, null, null, Map.of(), "", null, List.of()));
            return this;
        }

        private PinId generatedPinId(String name, PinDirection direction) {
            PinId candidate = PinId.of(name);
            if (!containsPinId(candidate)) {
                return candidate;
            }
            String prefix = direction == PinDirection.OUTPUT ? "output_" : "input_";
            candidate = PinId.of(prefix + name);
            int suffix = 2;
            while (containsPinId(candidate)) {
                candidate = PinId.of(prefix + name + "_" + suffix++);
            }
            return candidate;
        }

        private boolean containsPinId(PinId id) {
            return inputs.stream().anyMatch(pin -> pin.id().equals(id))
                || outputs.stream().anyMatch(pin -> pin.id().equals(id));
        }

        String id() {
            return id;
        }

        public Builder metadata(String name, Object value) {
            metadata.put(name, value);
            return this;
        }

        public Builder inputInfo(String name, String description, Map<String, Object> constraints) {
            describePin(inputs, name, description, constraints);
            return this;
        }

        public Builder outputInfo(String name, String description, Map<String, Object> constraints) {
            describePin(outputs, name, description, constraints);
            return this;
        }

        private void describePin(List<PinDefinition> pins, String name, String description, Map<String, Object> constraints) {
            for (int index = 0; index < pins.size(); index++) {
                PinDefinition pin = pins.get(index);
                if (pin.name().equals(name)) {
                    pins.set(index, new PinDefinition(pin.id(), pin.name(), pin.dataType(), pin.direction(), pin.defaultValue(),
                        pin.widgetType(), constraints, description, pin.visibleWhen(), pin.options()));
                    return;
                }
            }
        }

        public Builder color(int color) {
            this.color = color;
            return this;
        }

        public Builder priority(int priority) {
            this.priority = priority;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder hidden(boolean hidden) {
            this.hidden = hidden;
            return this;
        }

        public WorldGenNodeDefinition build() {
            if ("World Gen".equals(category)) {
                category = inferCategory(id);
            }
            if (description == null || description.isBlank()) {
                description = inferDescription(id);
            }
            WorldGenExtendedNodes.describe(this);
            return new WorldGenNodeDefinition(this);
        }

        private String inferCategory(String id) {
            if (id == null) return "World Gen";
            if (id.startsWith("biome_") || "climate_map".equals(id) || "temperature".equals(id) || "humidity".equals(id) || "continentalness".equals(id) || "erosion".equals(id) || "weirdness".equals(id) || "output_biome".equals(id)) return "Biomes";
            if (id.startsWith("surface_") || id.endsWith("_rule") || "material_layer".equals(id) || "height_band".equals(id) || "slope_mask".equals(id) || "output_block".equals(id)) return "Surface";
            if (id.contains("cave") || "ravine".equals(id) || "carve_if".equals(id) || "density_combine".equals(id)) return "Caves";
            if (id.contains("feature") || id.contains("scatter") || id.endsWith("_filter") || "ore_vein".equals(id) || "vegetation_patch".equals(id) || "liquid_lake".equals(id) || "disk".equals(id) || "boulder".equals(id) || "output_features".equals(id)) return "Features";
            if (id.contains("structure") || "output_structures".equals(id)) return "Structures";
            if (id.contains("spawn") || "output_spawns".equals(id)) return "Spawns";
            return "Terrain";
        }

        private String inferDescription(String id) {
            if (id == null) return "Builds Part Of The World Generation Pipeline";
            return switch (id) {
                case "simplex", "perlin", "value", "cellular", "white" -> "Creates A Deterministic Noise Field For Terrain, Climate, Masks, Or Density";
                case "fbm", "ridged", "ping_pong" -> "Layers A Source Field Into Larger And Smaller Terrain Detail";
                case "add", "multiply", "min", "max", "abs", "clamp", "remap" -> "Combines Or Reshapes Numeric World Generation Values";
                case "domain_warp_gradient", "domain_warp_simplex" -> "Distorts A Source Field To Create Natural Curves And Irregular Borders";
                case "terrace" -> "Turns Smooth Values Into Stepped Plateaus";
                case "continental_shelf", "mountain_range", "river_network", "eroded_peaks", "badlands_plateau", "volcanic_field" -> "Creates A Ready-To-Use Terrain Shape That Can Be Combined With Other Shapes";
                case "terrain_density", "density_from_height" -> "Converts Terrain Inputs Into Solid And Empty World Density";
                case "output_height", "output_density", "output_continentalness", "output_erosion", "output_weirdness", "output_depth", "output_temperature", "output_humidity" -> "Defines The Final Value Used By This World Generation Stage";
                case "output_biome" -> "Defines The Final Biome And Its Vanilla Content Policy";
                case "biome_constant", "biome_profile", "biome_select", "biome_blend", "climate_map", "biome_climate_router" -> "Selects A Biome From Climate, Masks, Or Connected Biome Values";
                case "surface_rule", "material_layer", "beach_rule", "underwater_rule", "snow_rule" -> "Builds A Surface Material Rule For Generated Terrain";
                case "height_band", "slope_mask", "biome_filter", "height_filter", "chance_filter" -> "Creates A Reusable Placement Filter";
                case "cave_noise", "worm_cave", "cheese_cave", "ravine", "cave_system" -> "Creates Cave Density That Can Be Combined And Carved";
                case "carve_if", "density_combine" -> "Combines Cave Density And Controls Where Terrain Is Carved";
                case "ore_vein", "tree_feature", "vegetation_patch", "liquid_lake", "disk", "boulder", "placed_feature" -> "Defines A Feature That Can Be Passed Into A Placement Chain";
                case "scatter", "poisson_scatter" -> "Adds A Feature To The Connected Placement Chain With Its Own Filters And Frequency";
                case "structure_placement" -> "Adds A Structure To The Connected Placement Chain With Surface, Spacing, Biome, And Override Controls";
                case "spawn_rule" -> "Adds An Entity Rule To The Connected Spawn Chain With Category, Biome, Height, Light, Time, And Weather Controls";
                case "output_features", "output_structures", "output_spawns" -> "Applies The Connected Chain As This Stage's Final Result";
                default -> "Builds Part Of The World Generation Pipeline";
            };
        }
    }

    public enum PinDirection {
        INPUT,
        OUTPUT
    }

    public record PinDefinition(PinId id, String name, FlowDataType dataType, PinDirection direction, Object defaultValue, String widgetType,
                                Map<String, Object> constraints, String description, String visibleWhen, List<String> options) {
        public PinDefinition(String name, FlowDataType dataType, PinDirection direction, Object defaultValue, String widgetType,
                             Map<String, Object> constraints, String description, String visibleWhen, List<String> options) {
            this(PinId.of(name), name, dataType, direction, defaultValue, widgetType, constraints, description, visibleWhen, options);
        }

        public PinDefinition {
            id = Objects.requireNonNull(id, "Pin ID is required");
            name = name != null && !name.isBlank() ? name : id.value();
            constraints = constraints == null ? Map.of() : Map.copyOf(constraints);
            options = options == null ? List.of() : List.copyOf(options);
        }

        public PinId pinId() {
            return id;
        }

        public String displayName() {
            return name;
        }

        public PinId getId() {
            return id;
        }

        public String getDisplayName() {
            return name;
        }
    }
}
