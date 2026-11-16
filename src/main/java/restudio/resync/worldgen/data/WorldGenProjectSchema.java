package restudio.resync.worldgen.data;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.worldgen.pipeline.PipelineValidator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class WorldGenProjectSchema {
    private static final Map<String, Object> SCHEMA = schema();
    private static final String DOCUMENT = CanonicalJson.canonicalize(SCHEMA);

    private WorldGenProjectSchema() { }

    public static String document() {
        return DOCUMENT;
    }

    public static void validate(JsonObject value) {
        validate(value, SCHEMA, "WorldGen");
    }

    private static void validate(JsonElement value, Map<?, ?> schema, String path) {
        String type = (String) schema.get("type");
        boolean valid = value != null && !value.isJsonNull() && switch (type) {
            case "object" -> value.isJsonObject();
            case "array" -> value.isJsonArray();
            case "string" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
            case "boolean" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
            case "number", "integer" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                && Double.isFinite(value.getAsDouble())
                && (!type.equals("integer") || value.getAsBigDecimal().stripTrailingZeros().scale() <= 0);
            default -> throw new IllegalArgumentException("Unsupported WorldGen field type " + type);
        };
        if (!valid) throw new IllegalArgumentException(path + " requires " + type);
        if (schema.get("pattern") instanceof String pattern && !value.getAsString().matches(pattern)) {
            throw new IllegalArgumentException(path + " has an invalid name");
        }
        if (schema.get("enum") instanceof List<?> choices && !choices.contains(value.getAsString())) {
            throw new IllegalArgumentException(path + " must be one of " + choices);
        }
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            if (schema.get("maxProperties") instanceof Number limit && object.size() > limit.intValue()) {
                throw new IllegalArgumentException(path + " exceeds " + limit + " entries");
            }
            if (schema.get("propertyNames") instanceof Map<?, ?> names) {
                for (String name : object.keySet()) validate(new JsonPrimitive(name), names, path + "." + name);
            }
            if (schema.get("required") instanceof List<?> required) {
                for (Object field : required) {
                    if (!object.has((String) field)) throw new IllegalArgumentException(path + "." + field + " is required");
                }
            }
            Map<?, ?> properties = schema.get("properties") instanceof Map<?, ?> fields ? fields : Map.of();
            for (var entry : object.entrySet()) {
                Object field = properties.get(entry.getKey());
                if (field == null) field = schema.get("additionalProperties");
                if (field instanceof Map<?, ?> contract) validate(entry.getValue(), contract, path + "." + entry.getKey());
            }
        } else if (value.isJsonArray() && schema.get("items") instanceof Map<?, ?> items) {
            int index = 0;
            for (JsonElement item : value.getAsJsonArray()) validate(item, items, path + "[" + index++ + "]");
        }
    }

    private static Map<String, Object> schema() {
        WorldGenProject template = new WorldGenProject();
        template.setId("$id");
        for (WorldGenStage stage : WorldGenStage.values()) template.graph(stage).setId(stage.name().toLowerCase(Locale.ROOT));
        template.getTerrainGraph().getNodes().put("height", new WorldGenNode("worldgen:output_height", 0, 0, Map.of("height", 64)));
        Map<String, Object> node = objectSchema(fields("type:string", "x:number", "y:number", "inputValues:object"), List.of("type", "inputValues"));
        Map<String, Object> connection = objectSchema(fields("sourceNodeId:string", "sourcePin:string", "targetNodeId:string", "targetPin:string"),
            List.of("sourceNodeId", "sourcePin", "targetNodeId", "targetPin"));
        Map<String, Object> graphFields = fields("id:string", "version:integer");
        graphFields.put("nodes", Map.of("type", "object", "additionalProperties", node));
        graphFields.put("connections", array(connection));
        Map<String, Object> graph = objectSchema(graphFields, List.of("id", "version", "nodes", "connections"));
        Map<String, Object> properties = fields("id:string", "version:integer", "enabled:boolean");
        for (String stage : List.of("terrainGraph", "biomeGraph", "surfaceGraph", "caveGraph", "featureGraph", "structureGraph", "spawnGraph")) {
            properties.put(stage, graph);
        }
        properties.put("fields", Map.of("type", "object", "additionalProperties", graph, "maxProperties", PipelineValidator.MAX_FIELDS,
            "propertyNames", Map.of("type", "string", "pattern", PipelineValidator.FIELD_NAME_PATTERN)));
        Map<String, Object> settings = fields("seedPolicy:string", "minY:integer", "maxY:integer", "seaLevel:integer", "defaultBlock:string", "defaultFluid:string",
            "datapackNamespace:string", "generatorBackend:string", "generationMode:string", "targetVersion:string", "worldPreset:string", "terrainTemplate:string",
            "vanillaBiomesEnabled:boolean", "vanillaFeaturesEnabled:boolean", "vanillaStructuresEnabled:boolean", "vanillaSpawnsEnabled:boolean",
            "vanillaStructureTerrainSafety:boolean", "vanillaStructureSampleRadius:integer", "vanillaStructureMaxHeightDelta:integer",
            "biomeVanillaFeatureOverrides:object", "previewEnvironment:string", "activePreviewPlayer:string");
        settings.put("generationMode", choice("vanilla", "hybrid"));
        properties.put("settings", objectSchema(settings, List.of()));
        Map<String, Object> profile = fields("id:string", "displayName:string", "mode:string", "vanillaBaseBiome:string", "temperature:number", "humidity:number",
            "continentalness:number", "erosion:number", "weirdness:number", "surfaceReference:string", "keepVanillaFeatures:boolean",
            "keepVanillaStructures:boolean", "keepVanillaSpawns:boolean");
        profile.put("surfaceReference", Map.of("type", "string", "description", "In Hybrid mode, an exact local node ID in surfaceGraph or surface:<nodeID>. The local ID takes precedence. The node must expose exactly one BLOCK output. Blank uses the project output_block rule. Named scalar fields are not surface references."));
        profile.put("spawnRules", array(objectSchema(fields("entityType:string", "category:string", "weight:integer", "minGroup:integer", "maxGroup:integer",
            "biomeFilters:strings", "minY:integer", "maxY:integer", "blockBelow:string", "minLight:integer", "maxLight:integer", "time:string", "weather:string"), List.of())));
        properties.put("biomeProfiles", array(objectSchema(profile, List.of("id"))));
        Map<String, Object> schema = objectSchema(properties, List.of("id", "version", "terrainGraph", "settings"));
        Map<String, Object> document = object(CanonicalJson.parse(WorldGenSerializer.serializeProject(template)));
        document.put("enabled", true);
        schema.put("template", document);
        schema.put("description", "WorldGen projects contain seven stage graphs, reusable named scalar fields, settings and biome profiles. Edit the complete resource document. "
            + "Find WorldGen nodes through resync.catalog.search with query worldgen and read their definitions through resync.catalog.schema. "
            + "Use the definition's worldgenNode identity such as worldgen:output_height as each node type. Map nodes by local node ID. "
            + "inputValues maps exact input pin IDs to ordinary JSON values. Connections use local node IDs and exact source and target pin IDs. "
            + "fields maps each field name to a graph with exactly one worldgen:output_field endpoint whose value input is a FLOAT scalar. "
            + "Use worldgen:named_field with a literal name input to reuse a field in any stage or another field. "
            + "Field names start with a lowercase letter and contain at most 64 lowercase letters, digits or underscores. "
            + "Projects allow up to 256 fields, 4096 nodes and 16384 connections per field, 16384 total field nodes and 64 nested field references. "
            + "Fields that require surface height, depth, slope, normal, fluid depth or the evaluated biome may only be referenced from surface, feature, structure or spawn stages, including through other fields. "
            + "Field references must exist and must not form cycles. Connected sample_field, sample_2d and sample_3d nodes resample their source at supplied coordinates. "
            + "Preserve every stage and unknown field when editing. Plan, validate and apply through the resource tools. "
            + "enabled controls activation. minY must be less than maxY and seaLevel must be within that range with maxY exclusive. "
            + "defaultBlock and defaultFluid must name existing block materials. datapackNamespace uses lowercase letters, digits, underscores, dots or hyphens. "
            + "The template produces level terrain at height 64. Server validation checks the selected generation mode and target version.");
        return schema;
    }

    private static Map<String, Object> fields(String... definitions) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String definition : definitions) {
            String[] parts = definition.split(":", 2);
            result.put(parts[0], parts[1].equals("strings") ? array(Map.of("type", "string")) : Map.of("type", parts[1]));
        }
        return result;
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "object");
        result.put("properties", properties);
        result.put("required", required);
        result.put("additionalProperties", true);
        return result;
    }

    private static Map<String, Object> array(Map<String, Object> items) {
        return Map.of("type", "array", "items", items);
    }

    private static Map<String, Object> choice(String... values) {
        return Map.of("type", "string", "enum", List.of(values));
    }

    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException("WorldGen document must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put((String) key, item));
        return result;
    }
}
