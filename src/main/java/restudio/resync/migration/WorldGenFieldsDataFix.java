package restudio.resync.migration;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.resources.AssetFileFormat;
import restudio.resync.resources.JsonAssetStore;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.storage.AssetTransactionCoordinator.AdoptionStamp;
import restudio.resync.storage.AssetTransactionCoordinator.AssetDelta;
import restudio.resync.storage.AssetTransactionCoordinator.AssetKey;
import restudio.resync.storage.AssetTransactionCoordinator.AssetMutationId;
import restudio.resync.storage.AssetTransactionCoordinator.Live;
import restudio.resync.storage.AssetTransactionCoordinator.Snapshot;
import restudio.resync.storage.AssetTransactionCoordinator.TransactionRequest;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class WorldGenFieldsDataFix implements ReSyncDataFix {
    private static final Gson GSON = new Gson();

    @Override
    public String id() {
        return "worldgen-fields-v3";
    }

    @Override
    public int sourceVersion() {
        return 4;
    }

    @Override
    public void apply(Context context) throws IOException {
        Path assets = context.root().resolve("assets");
        if (!Files.isDirectory(assets)) return;
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(assets, GSON)) {
            for (var entry : coordinator.committedSnapshot().states().entrySet()) {
                AssetKey key = entry.getKey();
                if (!ReSyncResourceCatalog.WORLDGEN.equals(key.type()) || !(entry.getValue() instanceof Live)) continue;
                Snapshot snapshot = coordinator.committedSnapshot();
                JsonObject source = JsonParser.parseString(new String(coordinator.evidenceAsset(key), StandardCharsets.UTF_8)).getAsJsonObject();
                if (!source.has("version")) continue;
                if (!source.get("version").isJsonPrimitive() || !source.getAsJsonPrimitive("version").isNumber()) {
                    throw new IOException("WorldGen Project Version Must Be An Integer: " + key.id());
                }
                if (source.get("version").getAsBigDecimal().intValueExact() != 2) continue;
                if (!AssetFileFormat.hasIdentity(source, key.id()) || !AssetFileFormat.verify(source)) {
                    throw new IOException("WorldGen Project Identity Or Content Hash Differs: " + key.id());
                }
                JsonObject migrated = source.deepCopy();
                migrated.addProperty("version", 3);
                if (!migrated.has("fields")) migrated.add("fields", new JsonObject());
                if (!migrated.get("fields").isJsonObject()) throw new IOException("WorldGen Fields Must Be An Object: " + key.id());
                UUID mutation = UUID.randomUUID();
                long revision = Math.addExact(entry.getValue().revision(), 1L);
                String encoded = AssetFileFormat.withResourceIdentity(migrated.toString(), key.type(), revision, mutation.toString());
                byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
                AdoptionStamp before = new AdoptionStamp(entry.getValue(), snapshot.lineages().get(key), hash(source));
                AdoptionStamp after = new AdoptionStamp(new Live(revision, StorageSafety.sha256(bytes)), AssetMutationId.of(mutation), hash(migrated));
                coordinator.transactWithScope(new TransactionRequest(mutation, snapshot.project(),
                    List.of(AssetDelta.write(key, snapshot.paths().get(key), entry.getValue(), bytes)), List.of()), scope(snapshot, key, before, after));
            }
        } catch (RuntimeException failure) {
            throw new IOException("WorldGen Fields Data Fix Failed", failure);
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
}
