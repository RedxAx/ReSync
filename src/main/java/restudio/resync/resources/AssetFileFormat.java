package restudio.resync.resources;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.storage.CoreGraphAssetCodec;
import restudio.resync.flow.protocol.ResourceActivationState;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public final class AssetFileFormat {
    public static final String ASSET_ID = "assetId";
    public static final String RESOURCE_TYPE = "resourceType";
    public static final String FORMAT_VERSION = "assetFormatVersion";
    public static final String REVISION = "assetRevision";
    public static final String CONTENT_HASH = "assetHash";
    public static final String MUTATION_ID = "assetMutationId";
    public static final int CURRENT_FORMAT_VERSION = 3;
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();

    private AssetFileFormat() {
    }

    public static String withResourceType(String json, String type) {
        JsonObject object = object(json);
        if (object == null) {
            return json;
        }
        long revision = number(object, REVISION, 0L);
        String mutationId = text(object, MUTATION_ID);
        return withResourceIdentity(object, type, revision, mutationId);
    }

    public static String withResourceIdentity(String json, String type, long revision, String mutationId) {
        JsonObject object = object(json);
        if (object == null) {
            return json;
        }
        return withResourceIdentity(object, type, revision, mutationId);
    }

    private static String withResourceIdentity(JsonObject object, String type, long revision, String mutationId) {
        String id = contentId(object);
        if (id.isBlank()) {
            throw new IllegalArgumentException("Asset content identity is missing");
        }
        boolean core = object.has(CoreGraphAssetCodec.CORE_PAYLOAD_KIND);
        if (core) {
            long version = number(object, FORMAT_VERSION, 0L);
            if (version != CoreGraphAssetCodec.LEGACY_ASSET_FORMAT_VERSION
                && version != CoreGraphAssetCodec.PREVIOUS_ASSET_FORMAT_VERSION
                && version != CoreGraphAssetCodec.CURRENT_ASSET_FORMAT_VERSION) {
                throw new IllegalArgumentException("Unsupported Core asset format version");
            }
            if (version == CoreGraphAssetCodec.LEGACY_ASSET_FORMAT_VERSION
                && object.has(CoreGraphAssetCodec.ASSET_ACTIVATION_STATE)
                || version >= CoreGraphAssetCodec.PREVIOUS_ASSET_FORMAT_VERSION
                && !object.has(CoreGraphAssetCodec.ASSET_ACTIVATION_STATE)) {
                throw new IllegalArgumentException("Core asset activation metadata differs from its format version");
            }
            if (version < CoreGraphAssetCodec.CURRENT_ASSET_FORMAT_VERSION && object.has(ASSET_ID)) {
                throw new IllegalArgumentException("Permanent asset ID requires Core asset format version 5");
            }
        }
        object.addProperty(ASSET_ID, id);
        object.addProperty(RESOURCE_TYPE, type);
        if (core) {
            object.addProperty(FORMAT_VERSION, CoreGraphAssetCodec.CURRENT_ASSET_FORMAT_VERSION);
            if (!object.has(CoreGraphAssetCodec.ASSET_ACTIVATION_STATE)) {
                object.addProperty(CoreGraphAssetCodec.ASSET_ACTIVATION_STATE, ResourceActivationState.ACTIVE.wireName());
            }
        } else {
            object.addProperty(FORMAT_VERSION, CURRENT_FORMAT_VERSION);
        }
        object.addProperty(REVISION, Math.max(0L, revision));
        object.addProperty(MUTATION_ID, mutationId != null ? mutationId : "");
        if (core) {
            if (object.has("graph") && object.get("graph").isJsonObject()) {
                object.getAsJsonObject("graph").addProperty("revision", revision);
                object.getAsJsonObject("signature").addProperty("revision", revision);
            } else {
                object.addProperty("revision", revision);
            }
        } else {
            for (String field : new String[]{"revision", "resourceRevision"}) {
                if (object.has(field)) {
                    object.addProperty(field, revision);
                }
            }
            for (String field : new String[]{"mutationId", "resourceMutationId"}) {
                if (object.has(field)) {
                    object.addProperty(field, mutationId);
                }
            }
        }
        object.remove(CONTENT_HASH);
        String hash = core ? CanonicalJson.sha256Canonical(CoreGraphAssetCodec.ASSET_HASH_DOMAIN,
            CanonicalCodec.decodePermissive(GSON.toJson(object)).canonicalBytes()) : StorageSafety.sha256(GSON.toJson(object));
        object.addProperty(CONTENT_HASH, hash);
        return core ? CanonicalCodec.decodePermissive(GSON.toJson(object)).canonicalText() : GSON.toJson(object);
    }

    public static String readResourceType(Path file) {
        JsonObject object = readObject(file);
        if (object == null) {
            return "";
        }
        return text(object, RESOURCE_TYPE);
    }

    public static boolean declaresResourceType(Path file, String type) {
        String resourceType = readResourceType(file);
        return type != null && type.equals(resourceType);
    }

    public static long readRevision(Path file) {
        JsonObject object = readObject(file);
        return number(object, REVISION, 0L);
    }

    public static String readContentHash(Path file) {
        return text(readObject(file), CONTENT_HASH);
    }

    public static String readMutationId(Path file) {
        return text(readObject(file), MUTATION_ID);
    }

    public static String contentHash(String json) {
        return text(object(json), CONTENT_HASH);
    }

    public static boolean verify(Path file) {
        return verify(readObject(file));
    }

    public static boolean verify(JsonObject object) {
        if (object == null) {
            return false;
        }
        String expected = text(object, CONTENT_HASH);
        if (expected.isBlank()) {
            return true;
        }
        try {
            contentId(object);
            JsonObject copy = object.deepCopy();
            copy.remove(CONTENT_HASH);
            String actual = object.has(CoreGraphAssetCodec.CORE_PAYLOAD_KIND)
                ? CanonicalJson.sha256Canonical(CoreGraphAssetCodec.ASSET_HASH_DOMAIN,
                    CanonicalCodec.decodePermissive(GSON.toJson(copy)).canonicalBytes())
                : StorageSafety.sha256(GSON.toJson(copy));
            return expected.equals(actual);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static long revisionOf(JsonObject object) {
        return number(object, REVISION, 0L);
    }

    public static String contentHashOf(JsonObject object) {
        return text(object, CONTENT_HASH);
    }

    public static String idOnlyFileName(String id) {
        return id + ".json";
    }

    public static String canonicalFolder(String folder, String defaultFolder) {
        String fallback = normalizeFolder(defaultFolder);
        String normalized = folder == null || folder.isBlank() ? fallback : normalizeFolder(folder);
        while (normalized.toLowerCase(Locale.ROOT).endsWith(".json")) {
            int separator = normalized.lastIndexOf('/');
            normalized = separator < 0 ? "" : normalized.substring(0, separator);
        }
        if (normalized.isBlank()) {
            return fallback;
        }
        if (!fallback.isBlank() && !normalized.equals(fallback) && !normalized.startsWith(fallback + "/")) {
            return fallback;
        }
        return normalized;
    }

    private static String normalizeFolder(String path) {
        String normalized = path == null ? "" : path.replace('\\', '/').replaceAll("/+", "/").trim();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    public static boolean isIdOnlyFileName(String fileName) {
        return fileName != null && fileName.endsWith(".json") && !fileName.contains("__");
    }

    public static String idFromIdOnlyFileName(String fileName) {
        if (!isIdOnlyFileName(fileName)) {
            return "";
        }
        return fileName.substring(0, fileName.length() - 5);
    }

    public static boolean needsRewrite(Path file, String type) {
        JsonObject object = readObject(file);
        return object == null || !type.equals(text(object, RESOURCE_TYPE)) || text(object, ASSET_ID).isBlank();
    }

    public static void rewriteTyped(Path source, Path target, String type) throws IOException {
        String json = withResourceType(StorageSafety.readUtf8(source), type);
        StorageSafety.writeUtf8Atomic(target, json);
        if (!source.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) {
            Files.deleteIfExists(source);
        }
    }

    public static void copyTyped(Path source, Path target, String type) throws IOException {
        StorageSafety.writeUtf8Atomic(target, withResourceType(StorageSafety.readUtf8(source), type));
    }

    public static String typedConflictFolder(String folder, String type) {
        String normalized = folder != null ? folder.replace('\\', '/').replaceAll("/+", "/").trim() : "";
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String suffix = type == null || type.isBlank() ? "unknown" : type;
        return normalized.isBlank() ? suffix : normalized + "/" + suffix;
    }

    public static String readId(Path file) {
        JsonObject object = readObject(file);
        return object == null ? "" : contentId(object);
    }

    public static String contentId(JsonObject object) {
        String id = text(object, "id");
        if (id.isBlank() && object != null && object.has(CoreGraphAssetCodec.CORE_PAYLOAD_KIND)) {
            JsonObject payload = object.has("graph") ? object.getAsJsonObject("graph") : object;
            JsonObject resource = payload.getAsJsonObject("resource");
            id = text(resource, "id");
            if (id.isBlank() && resource != null && resource.has("key")) {
                id = text(resource.getAsJsonObject("key"), "id");
            }
        }
        String permanent = text(object, ASSET_ID);
        if (!permanent.isBlank() && !permanent.equals(id)) {
            throw new IllegalArgumentException("Asset ID differs from content identity");
        }
        return id;
    }

    public static boolean hasIdentity(JsonObject object, String id) {
        try {
            return id.equals(contentId(object)) && id.equals(text(object, ASSET_ID));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static JsonObject readObject(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            return object(StorageSafety.readUtf8(file));
        } catch (IOException ignored) {
            return null;
        }
    }

    private static JsonObject object(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(json);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String text(JsonObject object, String key) {
        if (object == null || key == null || !object.has(key) || object.get(key).isJsonNull()) {
            return "";
        }
        return object.get(key).getAsString();
    }

    private static long number(JsonObject object, String key, long fallback) {
        if (object == null || key == null || !object.has(key) || object.get(key).isJsonNull()) {
            return fallback;
        }
        try {
            return object.get(key).getAsLong();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }
}
