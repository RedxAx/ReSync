package restudio.resync.migration;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.resources.AssetFileFormat;
import restudio.resync.resources.JsonAssetStore;
import restudio.resync.resources.ReSyncManagedResource;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.migration.LegacyRuntimeActivationGate;
import restudio.resync.modules.flow.FlowResourceAdapter;
import restudio.resync.modules.flow.FlowResourceMutationStamp;
import restudio.resync.modules.flow.FlowResourceRegistry;
import restudio.resync.modules.flow.FlowResourceCommitListener;
import restudio.resync.server.AggregateResourceCreateStorage;
import restudio.resync.server.AuthorityEpoch;
import restudio.resync.server.CoreGraphResourceAuthority;
import restudio.resync.server.FileProtocolResourceMutationAuthority;
import restudio.resync.server.ProtocolResourceAuthorizer;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.storage.AssetTransactionCoordinator.AssetKey;
import restudio.resync.storage.AssetTransactionCoordinator.AssetDelta;
import restudio.resync.storage.AssetTransactionCoordinator.TransactionRequest;

import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HologramDataFixTest {
    @TempDir
    Path root;

    @Test
    void upgradesLineObjectsWithoutChangingIdentityAndDoesNothingOnRetry() throws Exception {
        Path asset = root.resolve("assets/Content/Nametags/name.json");
        Files.createDirectories(asset.getParent());
        Files.writeString(root.resolve("data-version"), "1\n");
        JsonObject original = new JsonObject();
        original.addProperty("id", "player_label");
        original.addProperty("schemaVersion", 1);
        original.addProperty("permission", "group.member");
        original.addProperty("scale", 2);
        original.addProperty("backgroundColor", "#12345678");
        JsonArray lines = new JsonArray();
        lines.add("<gold>Member</gold>");
        lines.add("%resync_animation:name% {entity_name}");
        original.add("lines", lines);
        Files.writeString(asset, AssetFileFormat.withResourceIdentity(original.toString(), HologramDefinition.TYPE, 1, UUID.randomUUID().toString()));
        ReSyncDataFixer fixer = new ReSyncDataFixer(2, List.of(new HologramDataFix()));

        assertTrue(fixer.apply(root).changed());
        String committed = Files.readString(asset);
        HologramDefinition definition = HologramDefinition.from(JsonParser.parseString(committed).getAsJsonObject());
        assertEquals("player_label", definition.id());
        assertEquals("player_label", JsonParser.parseString(committed).getAsJsonObject().get("assetId").getAsString());
        assertEquals("group.member", definition.permission());
        assertEquals(List.of("<gold>Member</gold>", "%resync_animation:name% {entity_name}"),
            definition.sections().getFirst().lines().stream().map(HologramDefinition.Line::text).toList());
        assertEquals(2, definition.sections().getFirst().lines().getFirst().transform().scale().x());
        assertEquals("#12345678", definition.sections().getFirst().lines().getFirst().style().backgroundColor());
        try (AssetTransactionCoordinator store = AssetTransactionCoordinator.open(root.resolve("assets"), new Gson())) {
            assertTrue(store.committedSnapshot().states().containsKey(new AssetKey(HologramDefinition.TYPE, "player_label")));
        }
        new HologramDataFix().apply(new ReSyncDataFix.Context(root, 1, 2));
        assertEquals(committed, Files.readString(asset));
        assertTrue(fixer.apply(root).appliedFixes().isEmpty());
    }

    @Test
    void recoversAnAlreadyMigratedAssetBeforeLoadingItsProtocolHead() throws Exception {
        Path asset = root.resolve("assets/Content/Nametags/name.json");
        Files.createDirectories(asset.getParent());
        Files.writeString(root.resolve("data-version"), "2\n");
        JsonObject original = new JsonObject();
        original.addProperty("id", "name");
        original.addProperty("schemaVersion", 1);
        JsonArray lines = new JsonArray();
        lines.add("<gold>Member</gold>");
        original.add("lines", lines);
        Files.writeString(asset, AssetFileFormat.withResourceIdentity(original.toString(), HologramDefinition.TYPE, 1, UUID.randomUUID().toString()));
        ServerId server = ServerId.deterministic("hologram-migration");
        ServerResourceLocator resource = new ServerResourceLocator(server, ContractRef.of(OwnerId.of("restudio.resync"),
            ResourceTypeId.of(HologramDefinition.TYPE)), "name");
        UUID upgraded = UUID.randomUUID();
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root.resolve("assets"), new Gson());
             JsonAssetStore<JsonObject> store = store(coordinator)) {
            try (FileProtocolResourceMutationAuthority authority = authority(server, coordinator, store)) {
                assertEquals(1, ((Number) authority.load(resource).payload().get("schemaVersion")).intValue());
            }
            var snapshot = coordinator.committedSnapshot();
            AssetKey key = new AssetKey(HologramDefinition.TYPE, "name");
            String migrated = AssetFileFormat.withResourceIdentity(HologramDataFix.convert(original).toString(), HologramDefinition.TYPE,
                snapshot.states().get(key).revision() + 1, upgraded.toString());
            coordinator.transact(new TransactionRequest(upgraded, snapshot.project(), List.of(AssetDelta.write(key, asset,
                snapshot.states().get(key), migrated.getBytes(StandardCharsets.UTF_8))), List.of()));
        }
        String upgradedAsset = Files.readString(asset);
        ReSyncDataFixer fixer = new ReSyncDataFixer(3, List.of(new HologramDataFix(), new HologramDataFix(2)));
        assertTrue(fixer.apply(root).changed());
        new HologramDataFix(2).apply(new ReSyncDataFix.Context(root, 2, 3));
        assertEquals(upgradedAsset, Files.readString(asset));
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root.resolve("assets"), new Gson());
             JsonAssetStore<JsonObject> store = store(coordinator);
             FileProtocolResourceMutationAuthority authority = authority(server, coordinator, store)) {
            var loaded = authority.load(resource);
            assertEquals(upgraded, loaded.mutationId());
            assertEquals(JsonParser.parseString(upgradedAsset).getAsJsonObject().get(AssetFileFormat.REVISION).getAsLong(), loaded.revision());
            assertEquals(2, ((Number) loaded.payload().get("schemaVersion")).intValue());
            assertEquals("name", loaded.resource().id());
        }
        assertTrue(fixer.apply(root).appliedFixes().isEmpty());
    }

    private JsonAssetStore<JsonObject> store(AssetTransactionCoordinator coordinator) {
        return new JsonAssetStore<>(root.resolve("assets"), root.resolve("legacy"), HologramDefinition.TYPE, "Content/Holograms",
            text -> {
                JsonObject object = JsonParser.parseString(text).getAsJsonObject().deepCopy();
                for (String field : List.of("assetId", "resourceType", "assetFormatVersion", "assetRevision", "assetHash",
                    "assetMutationId", "resourceRevision", "resourceHash", "resourceMutationId", "revision", "mutationId")) {
                    object.remove(field);
                }
                return object;
            }, JsonObject::toString, value -> value.get("id").getAsString(),
            null, LegacyRuntimeActivationGate.runtime(root), coordinator, () -> true);
    }

    private FileProtocolResourceMutationAuthority authority(ServerId server, AssetTransactionCoordinator coordinator, JsonAssetStore<JsonObject> store) {
        FlowResourceRegistry registry = new FlowResourceRegistry();
        registry.setCommitListener(new FlowResourceCommitListener() {
            public void saved(String type, String id, String payload) { }
            public void deleted(String type, String id) { }
        });
        registry.register(new FlowResourceAdapter<JsonObject>() {
            public ReSyncManagedResource descriptor() { return ReSyncResourceCatalog.byType(HologramDefinition.TYPE); }
            public JsonObject get(String id) { return store.get(id); }
            public List<String> listIds() { return store.listIds(); }
            public JsonObject deserialize(String json) { return JsonParser.parseString(json).getAsJsonObject(); }
            public String serialize(JsonObject value) { return value.toString(); }
            public String id(JsonObject value) { return value.get("id").getAsString(); }
            public void save(JsonObject value) { throw new UnsupportedOperationException(); }
            public void delete(String id) { throw new UnsupportedOperationException(); }
            public boolean supportsAuthoritativeMutationIdentity() { return true; }
            public FlowResourceMutationStamp readMutationStamp(String id) {
                var stamp = store.readStamp(id);
                return stamp == null ? null : new FlowResourceMutationStamp(HologramDefinition.TYPE, id, stamp.revision(),
                    stamp.mutationId(), stamp.payloadHash(), stamp.deleted());
            }
        });
        return new FileProtocolResourceMutationAuthority(registry, server, root.resolve("runtime/resource-mutations.json"),
            CoreGraphResourceAuthority.unavailable(), ProtocolResourceAuthorizer.serverGranted(), AuthorityEpoch.fixed(1),
            AggregateResourceCreateStorage.unavailable(), FileProtocolResourceMutationAuthority.CatalogStartup.IMMEDIATE, coordinator);
    }

}
