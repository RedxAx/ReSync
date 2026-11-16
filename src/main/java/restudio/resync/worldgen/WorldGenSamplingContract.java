package restudio.resync.worldgen;

import org.bukkit.FeatureFlag;
import org.bukkit.World;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.WorldInfo;
import restudio.resync.worldgen.data.WorldGenProjectSettings;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class WorldGenSamplingContract {
    public static final int MAX_RESOLUTION = 257;
    public static final int MAX_POINTS = MAX_RESOLUTION * MAX_RESOLUTION;
    public static final long MAX_BUDGET_MILLIS = 30_000;

    private WorldGenSamplingContract() {
    }

    public enum Kind {
        POINT, FIELD, HEIGHTMAP, MATERIALS, BIOMES, DENSITY, FEATURES, OVERVIEW
    }

    public enum Plane {
        XZ, XY, ZY
    }

    public record Stamp(String projectId, long revision, String contentHash) {
        public Stamp {
            if (projectId == null || projectId.isBlank() || contentHash == null || contentHash.isBlank() || revision < 0) {
                throw new IllegalArgumentException("Committed Project Identity Required");
            }
        }
    }

    public record Bounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        public Bounds {
            finite(minX);
            finite(minY);
            finite(minZ);
            finite(maxX);
            finite(maxY);
            finite(maxZ);
            if (minX > maxX || minY > maxY || minZ > maxZ) {
                throw new IllegalArgumentException("Sampling Bounds Are Inverted");
            }
            if (Math.max(Math.abs(minX), Math.abs(maxX)) > 30_000_000
                || Math.max(Math.abs(minZ), Math.abs(maxZ)) > 30_000_000
                || Math.max(Math.abs(minY), Math.abs(maxY)) > 4096) {
                throw new IllegalArgumentException("Sampling Bounds Exceed World Limits");
            }
        }

        public Map<String, Object> value() {
            return Map.of("minX", minX, "minY", minY, "minZ", minZ, "maxX", maxX, "maxY", maxY, "maxZ", maxZ);
        }
    }

    public record Request(Kind kind, String field, String nodeId, String socket, long seed, Bounds bounds,
                          int width, int height, Plane plane, boolean atSurface, long budgetMillis, boolean image) {
        public Request {
            if (kind == null || bounds == null || plane == null) {
                throw new IllegalArgumentException("Sampling Kind, Bounds And Plane Required");
            }
            field = field == null || field.isBlank() ? "height" : field.trim();
            nodeId = nodeId == null ? "" : nodeId.trim();
            socket = socket == null ? "" : socket.trim();
            if (width < 1 || height < 1 || width > MAX_RESOLUTION || height > MAX_RESOLUTION) {
                throw new IllegalArgumentException("Sampling Resolution Must Be Between 1 And " + MAX_RESOLUTION);
            }
            if (kind == Kind.POINT && (width != 1 || height != 1)) {
                throw new IllegalArgumentException("Point Sampling Requires A 1 By 1 Grid");
            }
            if (budgetMillis < 1 || budgetMillis > MAX_BUDGET_MILLIS) {
                throw new IllegalArgumentException("Sampling Budget Must Be Between 1 And " + MAX_BUDGET_MILLIS + " Milliseconds");
            }
            if ((kind == Kind.OVERVIEW || kind == Kind.FEATURES || kind == Kind.HEIGHTMAP) && plane != Plane.XZ) {
                throw new IllegalArgumentException("This Sampling Kind Requires The XZ Plane");
            }
            if (atSurface && plane != Plane.XZ) {
                throw new IllegalArgumentException("Surface Sampling Requires The XZ Plane");
            }
        }

        public static Request from(Map<String, Object> input) {
            Kind kind = enumValue(Kind.class, string(input, "kind", "point"));
            Plane plane = enumValue(Plane.class, string(input, "plane", "xz"));
            Object boundsInput = input.get("bounds");
            Map<?, ?> values = boundsInput instanceof Map<?, ?> nested ? nested : input;
            double x = number(values, "x", 0);
            double y = number(values, "y", 64);
            double z = number(values, "z", 0);
            double defaultSpan = kind == Kind.OVERVIEW ? 4096 : kind == Kind.POINT ? 0 : 256;
            Bounds bounds = new Bounds(number(values, "minX", x), number(values, "minY", y), number(values, "minZ", z),
                number(values, "maxX", x + defaultSpan), number(values, "maxY", plane == Plane.XZ ? y : y + 256),
                number(values, "maxZ", plane == Plane.XY ? z : z + defaultSpan));
            int resolution = integer(input, "resolution", kind == Kind.POINT ? 1 : 129);
            return new Request(kind, string(input, "field", "height"), string(input, "nodeId", ""), string(input, "socket", ""),
                longValue(input, "seed", 0), bounds, integer(input, "width", resolution), integer(input, "height", resolution), plane,
                bool(input, "atSurface", plane == Plane.XZ && (kind == Kind.OVERVIEW || kind == Kind.MATERIALS || kind == Kind.BIOMES || kind == Kind.FEATURES)),
                longValue(input, "budgetMillis", 10_000), bool(input, "image", kind != Kind.POINT));
        }

        public double horizontalStep() {
            return width == 1 ? 0 : (plane == Plane.ZY ? bounds.maxZ - bounds.minZ : bounds.maxX - bounds.minX) / (width - 1);
        }

        public double verticalStep() {
            return height == 1 ? 0 : (plane == Plane.XZ ? bounds.maxZ - bounds.minZ : bounds.maxY - bounds.minY) / (height - 1);
        }
    }

    public record Target(String name, UUID uid, World.Environment environment, long seed, int minHeight, int maxHeight) implements WorldInfo {
        public Target {
            if (name == null || name.isBlank() || uid == null || environment == null || minHeight >= maxHeight
                || minHeight < -4096 || maxHeight > 4096) {
                throw new IllegalArgumentException("Sampling Target Is Invalid");
            }
        }

        public static Target from(Stamp stamp, WorldGenProjectSettings settings, long seed) {
            World.Environment environment;
            try {
                environment = World.Environment.valueOf(settings.getPreviewEnvironment().toUpperCase(Locale.ROOT));
            } catch (RuntimeException ignored) {
                environment = World.Environment.NORMAL;
            }
            String name = "worldgen_" + stamp.projectId();
            UUID uid = UUID.nameUUIDFromBytes((stamp.projectId() + ":" + stamp.contentHash()).getBytes(StandardCharsets.UTF_8));
            return new Target(name, uid, environment, seed, settings.getMinY(), settings.getMaxY());
        }

        @Override public String getName() { return name; }
        @Override public UUID getUID() { return uid; }
        @Override public World.Environment getEnvironment() { return environment; }
        @Override public long getSeed() { return seed; }
        @Override public int getMinHeight() { return minHeight; }
        @Override public int getMaxHeight() { return maxHeight; }

        @Override
        public BiomeProvider vanillaBiomeProvider() {
            throw new UnsupportedOperationException("WorldGen Field Sampling Has No Live Vanilla Biome Provider");
        }

        @Override
        public Set<FeatureFlag> getFeatureFlags() {
            return Set.of();
        }
    }

    private static void finite(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Sampling Coordinates Must Be Finite");
        }
    }

    private static double number(Map<?, ?> values, String key, double fallback) {
        Object value = values.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number numeric)) throw new IllegalArgumentException(key + " Must Be A Number");
        double result = numeric.doubleValue();
        finite(result);
        return result;
    }

    private static long longValue(Map<?, ?> values, String key, long fallback) {
        Object value = values.get(key);
        if (value == null) return fallback;
        try {
            if (value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() == number.longValue()) {
                return number.longValue();
            }
            if (value instanceof String text) return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(key + " Must Be An Integer");
    }

    private static int integer(Map<?, ?> values, String key, int fallback) {
        long value = longValue(values, key, fallback);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) throw new IllegalArgumentException(key + " Is Too Large");
        return (int) value;
    }

    private static String string(Map<?, ?> values, String key, String fallback) {
        Object value = values.get(key);
        if (value == null) return fallback;
        if (!(value instanceof String text)) throw new IllegalArgumentException(key + " Must Be Text");
        return text;
    }

    private static boolean bool(Map<?, ?> values, String key, boolean fallback) {
        Object value = values.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException(key + " Must Be Boolean");
        return flag;
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, String value) {
        try {
            return Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            throw new IllegalArgumentException("Unsupported Sampling " + type.getSimpleName() + ": " + value);
        }
    }
}
