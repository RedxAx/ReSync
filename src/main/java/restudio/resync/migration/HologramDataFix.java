package restudio.resync.migration;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.resources.AssetFileFormat;
import restudio.resync.resources.JsonAssetStore;
import restudio.resync.storage.AssetTransactionCoordinator.AssetMutationId;
import restudio.resync.storage.StorageSafety;
import restudio.resync.storage.AssetTransactionCoordinator.AdoptionStamp;
import restudio.resync.storage.AssetTransactionCoordinator.AssetKey;
import restudio.resync.storage.AssetTransactionCoordinator.ExpectedState;
import restudio.resync.storage.AssetTransactionCoordinator.Snapshot;
import restudio.resync.storage.AssetTransactionCoordinator.AssetDelta;
import restudio.resync.storage.AssetTransactionCoordinator.Live;
import restudio.resync.storage.AssetTransactionCoordinator.TransactionRequest;
import restudio.resync.storage.AssetTransactionCoordinator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class HologramDataFix implements ReSyncDataFix {
    private static final Gson GSON = new Gson();
    private static final List<String> STYLE = List.of("lineWidth", "backgroundColor", "textShadow", "seeThrough", "billboard", "alignment");

    private final int version;

    public HologramDataFix() {
        this(1);
    }

    public HologramDataFix(int version) {
        if (version != 1 && version != 2) throw new IllegalArgumentException("Unsupported hologram data fix");
        this.version = version;
    }

    @Override
    public String id() {
        return version == 1 ? "hologram-lines-v2" : "hologram-authority-v3";
    }

    @Override
    public int sourceVersion() {
        return version;
    }

    @Override
    public void apply(Context context) throws IOException {
        Path assets = context.root().resolve("assets");
        if (!Files.isDirectory(assets)) return;
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(assets, GSON)) {
            if (version == 2) {
                recoverAuthority(context.root(), coordinator);
                return;
            }
            for (var entry : coordinator.committedSnapshot().states().entrySet()) {
                if (!entry.getKey().type().equals(HologramDefinition.TYPE) || !(entry.getValue() instanceof Live)) continue;
                var snapshot = coordinator.committedSnapshot();
                Path path = snapshot.paths().get(entry.getKey());
                JsonObject source = JsonParser.parseString(new String(coordinator.evidenceAsset(entry.getKey()), StandardCharsets.UTF_8)).getAsJsonObject();
                if (source.has("schemaVersion") && source.get("schemaVersion").getAsInt() == 2) {
                    HologramDefinition.from(source);
                    continue;
                }
                JsonObject migrated = convert(source);
                UUID mutation = UUID.randomUUID();
                String encoded = AssetFileFormat.withResourceIdentity(migrated.toString(), HologramDefinition.TYPE, entry.getValue().revision() + 1, mutation.toString());
                byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
                AdoptionStamp before = new AdoptionStamp(entry.getValue(), snapshot.lineages().get(entry.getKey()), hash(source));
                AdoptionStamp after = new AdoptionStamp(new Live(entry.getValue().revision() + 1, StorageSafety.sha256(bytes)),
                    AssetMutationId.of(mutation), hash(migrated));
                coordinator.transactWithScope(new TransactionRequest(mutation, snapshot.project(),
                    List.of(AssetDelta.write(entry.getKey(), path, entry.getValue(), bytes)), List.of()),
                    scope(snapshot, entry.getKey(), before, after));
            }
        } catch (RuntimeException failure) {
            throw new IOException("Hologram data fix failed", failure);
        }
    }

    private void recoverAuthority(Path root, AssetTransactionCoordinator coordinator) throws IOException {
        Path file = root.resolve("runtime/resource-mutations.json");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
        MigrationPaths.requireNoSymlinkTraversal(root, file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Resource mutation authority is not a regular file");
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(128 * 1024 * 1024 + 1);
        }
        if (bytes.length > 128 * 1024 * 1024) throw new IOException("Resource mutation authority exceeds the size limit");
        JsonObject document = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        String format = document.get("schema").getAsString();
        int formatVersion = document.get("version").getAsInt();
        if (!(format.equals("resource-mutation-authority-v2") && formatVersion == 2
            || format.equals("resource-mutation-authority-v1") && formatVersion == 1)) throw new IOException("Unsupported resource mutation authority format");
        JsonArray heads = document.getAsJsonArray("states");
        if (heads == null || heads.size() > 100000) throw new IOException("Resource mutation authority states are invalid");
        for (JsonElement value : heads) {
            JsonObject head = value.getAsJsonObject();
            ServerResourceLocator resource = ServerResourceLocator.parseCanonicalText(head.get("resource").getAsString());
            if (!resource.resourceType().value().equals(HologramDefinition.TYPE) || head.get("deleted").getAsBoolean()) continue;
            if (!resource.serverId().canonicalText().equals(document.get("serverId").getAsString())) throw new IOException("Hologram authority server identity differs");
            JsonObject source = JsonParser.parseString(head.get("payload").getAsString()).getAsJsonObject();
            if (source.has("schemaVersion") && source.get("schemaVersion").getAsInt() != 1) continue;
            if (!hash(source).equals(head.get("payloadHash").getAsString()) || !resource.id().equals(source.get("id").getAsString())) {
                throw new IOException("Hologram authority payload differs from its committed identity");
            }
            AssetKey key = new AssetKey(HologramDefinition.TYPE, resource.id());
            Snapshot snapshot = coordinator.committedSnapshot();
            ExpectedState state = snapshot.states().get(key);
            AssetMutationId lineage = snapshot.lineages().get(key);
            if (!(state instanceof Live) || lineage == null || state.revision() != head.get("revision").getAsLong() + 1) {
                throw new IOException("Hologram data fix cannot prove its original revision: " + resource.id());
            }
            Path path = snapshot.paths().get(key);
            byte[] content;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                content = input.readNBytes(32 * 1024 * 1024 + 1);
            }
            if (content.length > 32 * 1024 * 1024 || !state.hash().equals(StorageSafety.sha256(content))) {
                throw new IOException("Hologram asset changed after its data fix: " + resource.id());
            }
            JsonObject current = JsonParser.parseString(new String(content, StandardCharsets.UTF_8)).getAsJsonObject();
            String expectedHash = hash(convert(source));
            if (!expectedHash.equals(hash(current)) || !lineage.value().equals(current.get(AssetFileFormat.MUTATION_ID).getAsString())
                || state.revision() != current.get(AssetFileFormat.REVISION).getAsLong()
                || !AssetFileFormat.hasIdentity(current, resource.id()) || !HologramDefinition.TYPE.equals(current.get(AssetFileFormat.RESOURCE_TYPE).getAsString())) {
                throw new IOException("Hologram asset does not match the deterministic data fix: " + resource.id());
            }
            AdoptionStamp after = new AdoptionStamp(state, lineage, expectedHash);
            AssetMutationId beforeMutation = AssetMutationId.of(UUID.fromString(head.get("mutationId").getAsString()));
            boolean recorded = coordinator.startupAdoptions().stream().anyMatch(proof -> {
                var change = proof.assets().get(key);
                return change != null && change.after().equals(after) && beforeMutation.equals(change.before().mutationId())
                    && head.get("payloadHash").getAsString().equals(change.before().payloadHash());
            });
            if (recorded) continue;
            UUID mutation = lineage.uuid().orElseThrow(() -> new IOException("Hologram data fix mutation identity is missing"));
            var receipt = coordinator.mutation(mutation).orElseThrow(() -> new IOException("Hologram data fix receipt is missing"));
            if (!state.equals(receipt.result().states().get(key))) throw new IOException("Hologram data fix receipt differs from its asset");
            List<JsonObject> writes = receipt.intent().getAsJsonArray("assets").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(asset -> key.type().equals(asset.get("type").getAsString()) && key.id().equals(asset.get("id").getAsString())).toList();
            if (writes.size() != 1) throw new IOException("Hologram data fix receipt has no unique resource write");
            JsonObject write = writes.getFirst();
            JsonObject expected = write.getAsJsonObject("expected");
            if (!"WRITE".equals(write.get("operation").getAsString()) || !"LIVE".equals(expected.get("kind").getAsString())
                || expected.get("revision").getAsLong() != head.get("revision").getAsLong()
                || !state.hash().equals(write.get("payloadHash").getAsString()) || !receipt.intent().getAsJsonArray("projectDeltas").isEmpty()) {
                throw new IOException("Hologram data fix receipt does not prove the original update");
            }
            AdoptionStamp before = new AdoptionStamp(new Live(expected.get("revision").getAsLong(), expected.get("hash").getAsString()),
                beforeMutation, head.get("payloadHash").getAsString());
            UUID proof = UUID.nameUUIDFromBytes((id() + '/' + key.canonical() + '/' + mutation).getBytes(StandardCharsets.UTF_8));
            coordinator.transactWithScope(new TransactionRequest(proof, snapshot.project(), List.of(), List.of()), scope(snapshot, key, before, after));
        }
    }

    private JsonObject scope(Snapshot snapshot, AssetKey key, AdoptionStamp before, AdoptionStamp after) {
        JsonObject scope = new JsonObject();
        scope.addProperty("operation", "startup-adoption");
        scope.addProperty("dataFix", id());
        JsonObject change = new JsonObject();
        change.addProperty("type", key.type());
        change.addProperty("id", key.id());
        change.add("before", stamp(before));
        change.add("after", stamp(after));
        JsonArray changes = new JsonArray();
        changes.add(change);
        scope.add("adoptions", changes);
        JsonObject project = new JsonObject();
        JsonObject expected = new JsonObject();
        expected.addProperty("revision", snapshot.project().revision());
        expected.addProperty("hash", snapshot.project().hash());
        project.add("before", expected);
        if (snapshot.projectLineage() != null) {
            project.addProperty("beforeMutation", snapshot.projectLineage().value());
            project.addProperty("afterMutation", snapshot.projectLineage().value());
        }
        scope.add("projectAdoption", project);
        return scope;
    }

    private static JsonObject stamp(AdoptionStamp stamp) {
        JsonObject value = new JsonObject();
        JsonObject state = new JsonObject();
        state.addProperty("kind", stamp.state().kind());
        state.addProperty("revision", stamp.state().revision());
        state.addProperty("hash", stamp.state().hash());
        value.add("state", state);
        value.addProperty("mutationId", stamp.mutationId().value());
        value.addProperty("payloadHash", stamp.payloadHash());
        return value;
    }

    private static String hash(JsonObject value) {
        Map<String, Object> payload = GSON.fromJson(JsonAssetStore.logicalPayload(value), Map.class);
        return ResourcePayloadCodecs.json().hashPayload(payload).canonicalText();
    }

    static JsonObject convert(JsonObject source) {
        JsonObject migrated = source.deepCopy();
        if (source.has("schemaVersion") && source.get("schemaVersion").getAsInt() != 1) throw new IllegalArgumentException("Unsupported nametag schemaVersion");
        JsonArray lines = source.has("lines") ? source.getAsJsonArray("lines") : new JsonArray();
        if (lines.isEmpty()) lines.add("<white>{entity_name}</white>");
        if (lines.size() > 16) throw new IllegalArgumentException("Hologram has too many lines");
        double scale = source.has("scale") ? source.get("scale").getAsDouble() : 1;
        JsonObject section = HologramDefinition.defaults("").getAsJsonArray("sections").get(0).getAsJsonObject().deepCopy();
        JsonObject template = section.getAsJsonArray("lines").get(0).getAsJsonObject().deepCopy();
        JsonArray objects = new JsonArray();
        int index = 0;
        for (JsonElement text : lines) {
            if (!text.isJsonPrimitive() || !text.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Hologram line must be text");
            JsonObject line = template.deepCopy();
            line.addProperty("id", "line_" + ++index);
            line.addProperty("text", text.getAsString());
            JsonObject transform = line.getAsJsonObject("transform");
            transform.getAsJsonObject("translation").addProperty("y", (lines.size() - index) * 0.25 * scale);
            for (String axis : List.of("x", "y", "z")) transform.getAsJsonObject("scale").addProperty(axis, scale);
            for (String field : STYLE) if (source.has(field)) line.getAsJsonObject("style").add(field, source.get(field).deepCopy());
            objects.add(line);
        }
        section.add("lines", objects);
        JsonArray sections = new JsonArray();
        sections.add(section);
        migrated.add("sections", sections);
        migrated.add("placements", new JsonArray());
        migrated.addProperty("schemaVersion", 2);
        migrated.remove("lines");
        migrated.remove("scale");
        STYLE.forEach(migrated::remove);
        HologramDefinition.from(migrated);
        return migrated;
    }
}
