package restudio.resync.worldgen.contract;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public enum WorldGenTargetVersion {
    MINECRAFT_1_21("1.21", 48, 0),
    MINECRAFT_1_21_1("1.21.1", 48, 0),
    MINECRAFT_1_21_2("1.21.2", 57, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS),
    MINECRAFT_1_21_3("1.21.3", 57, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS),
    MINECRAFT_1_21_4("1.21.4", 61, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS),
    MINECRAFT_1_21_5("1.21.5", 71, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS),
    MINECRAFT_1_21_6("1.21.6", 80, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.STRICT_JSON),
    MINECRAFT_1_21_7("1.21.7", 81, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.STRICT_JSON),
    MINECRAFT_1_21_8("1.21.8", 81, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.STRICT_JSON),
    MINECRAFT_1_21_9("1.21.9", 88, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.STRICT_JSON,
        WorldGenDatapackCapability.VERSIONED_PACK_METADATA),
    MINECRAFT_1_21_10("1.21.10", 88, 0, WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.STRICT_JSON,
        WorldGenDatapackCapability.VERSIONED_PACK_METADATA),
    MINECRAFT_1_21_11("1.21.11", 94, 1, WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.STRICT_JSON,
        WorldGenDatapackCapability.VERSIONED_PACK_METADATA, WorldGenDatapackCapability.ENVIRONMENT_ATTRIBUTES),
    MINECRAFT_26_1("26.1", 101, 1, WorldGenDatapackCapability.STRICT_JSON, WorldGenDatapackCapability.VERSIONED_PACK_METADATA,
        WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.ENVIRONMENT_ATTRIBUTES, WorldGenDatapackCapability.WORLD_CLOCKS,
        WorldGenDatapackCapability.JAVA_25_RUNTIME),
    MINECRAFT_26_1_1("26.1.1", 101, 1, WorldGenDatapackCapability.STRICT_JSON, WorldGenDatapackCapability.VERSIONED_PACK_METADATA,
        WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.ENVIRONMENT_ATTRIBUTES, WorldGenDatapackCapability.WORLD_CLOCKS,
        WorldGenDatapackCapability.JAVA_25_RUNTIME),
    MINECRAFT_26_1_2("26.1.2", 101, 1, WorldGenDatapackCapability.STRICT_JSON, WorldGenDatapackCapability.VERSIONED_PACK_METADATA,
        WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.ENVIRONMENT_ATTRIBUTES, WorldGenDatapackCapability.WORLD_CLOCKS,
        WorldGenDatapackCapability.JAVA_25_RUNTIME),
    MINECRAFT_26_2("26.2", 107, 1, WorldGenDatapackCapability.STRICT_JSON, WorldGenDatapackCapability.VERSIONED_PACK_METADATA,
        WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.ENVIRONMENT_ATTRIBUTES, WorldGenDatapackCapability.WORLD_CLOCKS,
        WorldGenDatapackCapability.JAVA_25_RUNTIME),
    MINECRAFT_26_3("26.3", 121, 0, WorldGenDatapackCapability.STRICT_JSON, WorldGenDatapackCapability.VERSIONED_PACK_METADATA,
        WorldGenDatapackCapability.FLAT_BIOME_CARVERS, WorldGenDatapackCapability.ENVIRONMENT_ATTRIBUTES, WorldGenDatapackCapability.WORLD_CLOCKS,
        WorldGenDatapackCapability.JAVA_25_RUNTIME, WorldGenDatapackCapability.FLAT_FEATURES, WorldGenDatapackCapability.MATERIAL_RULES,
        WorldGenDatapackCapability.BIOME_SPAWN_ATTRIBUTES),
    MINECRAFT_26_4_SNAPSHOT_1("26.4-snapshot-1", 122, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_2("26.4-snapshot-2", 122, 1, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_3("26.4-snapshot-3", 123, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_4("26.4-snapshot-4", 124, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_5("26.4-snapshot-5", 125, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_6("26.4-snapshot-6", 125, 1, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_7("26.4-snapshot-7", 126, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_8("26.4-snapshot-8", 127, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_9("26.4-snapshot-9", 128, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_SNAPSHOT_10("26.4-snapshot-10", 128, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_PRE_1("26.4-pre-1", 128, 1, MINECRAFT_26_3),
    MINECRAFT_26_4_PRE_2("26.4-pre-2", 128, 2, MINECRAFT_26_3),
    MINECRAFT_26_4_PRE_3("26.4-pre-3", 128, 2, MINECRAFT_26_3),
    MINECRAFT_26_4_RC_1("26.4-rc-1", 129, 0, MINECRAFT_26_3),
    MINECRAFT_26_4_RC_2("26.4-rc-2", 129, 0, MINECRAFT_26_3),
    MINECRAFT_26_4("26.4", 129, 0, MINECRAFT_26_3);

    public static final String OPTION_CONTEXT_KEY = "minecraft_version";
    public static final String AUTOMATIC = "auto";
    public static final WorldGenTargetVersion DEFAULT = MINECRAFT_26_2;
    private static final List<String> SUPPORTED_IDS = Arrays.stream(values()).map(WorldGenTargetVersion::id).toList();
    private final String id;
    private final int datapackMajor;
    private final int datapackMinor;
    private final Set<WorldGenDatapackCapability> capabilities;

    WorldGenTargetVersion(String id, int datapackMajor, int datapackMinor, WorldGenDatapackCapability... capabilities) {
        this(id, datapackMajor, datapackMinor, capabilities.length == 0 ? Set.of() : Set.copyOf(EnumSet.copyOf(List.of(capabilities))));
    }

    WorldGenTargetVersion(String id, int datapackMajor, int datapackMinor, WorldGenTargetVersion base) {
        this(id, datapackMajor, datapackMinor, base.capabilities);
    }

    WorldGenTargetVersion(String id, int datapackMajor, int datapackMinor, Set<WorldGenDatapackCapability> capabilities) {
        this.id = id;
        this.datapackMajor = datapackMajor;
        this.datapackMinor = datapackMinor;
        this.capabilities = capabilities;
    }

    public String id() {
        return id;
    }

    public int datapackMajor() {
        return datapackMajor;
    }

    public int datapackMinor() {
        return datapackMinor;
    }

    public String datapackVersion() {
        return supports(WorldGenDatapackCapability.VERSIONED_PACK_METADATA) ? datapackMajor + "." + datapackMinor : String.valueOf(datapackMajor);
    }

    public List<Integer> exactDatapackFormat() {
        return List.of(datapackMajor, datapackMinor);
    }

    public boolean supports(WorldGenDatapackCapability capability) {
        return capabilities.contains(capability);
    }

    public boolean isDatapackCompatibleWith(WorldGenTargetVersion other) {
        return other != null && datapackMajor == other.datapackMajor && datapackMinor == other.datapackMinor;
    }

    public static List<String> supportedIds() {
        return SUPPORTED_IDS;
    }

    public static WorldGenTargetVersion require(String value) {
        String normalized = normalize(value);
        return Arrays.stream(values())
            .filter(version -> version.id.equals(normalized))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unsupported Minecraft Version " + value));
    }

    public static WorldGenTargetVersion resolve(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT;
        }
        return require(value);
    }

    public static WorldGenTargetVersion resolve(String value, String detectedVersion) {
        if (value == null || value.isBlank() || AUTOMATIC.equalsIgnoreCase(value.trim())) {
            if (detectedVersion == null || detectedVersion.isBlank()) {
                throw new IllegalArgumentException("Minecraft Server Version Is Unavailable");
            }
            try {
                return require(detectedVersion);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("Minecraft Server Version " + detectedVersion + " Isn't Supported", exception);
            }
        }
        return require(value);
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if ("1.21.0".equals(normalized)) {
            return "1.21";
        }
        return normalized;
    }
}
