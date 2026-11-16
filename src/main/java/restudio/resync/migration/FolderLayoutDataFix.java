package restudio.resync.migration;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.protocol.ProjectFolderLayout;
import restudio.resync.storage.AssetProjectMetadata;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.storage.AssetTransactionCoordinator.AssetDelta;
import restudio.resync.storage.AssetTransactionCoordinator.ProjectDelta;
import restudio.resync.storage.AssetTransactionCoordinator.Snapshot;
import restudio.resync.storage.AssetTransactionCoordinator.TransactionRequest;
import restudio.resync.storage.ProjectMetadataLineage;
import restudio.resync.resources.ReSyncResourceCatalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class FolderLayoutDataFix implements ReSyncDataFix {
    private static final Gson GSON = new Gson();

    @Override
    public String id() {
        return "project-folder-layout-v4";
    }

    @Override
    public int sourceVersion() {
        return 3;
    }

    @Override
    public void apply(Context context) throws IOException {
        Path assets = context.root().resolve("assets");
        if (!Files.isDirectory(assets)) return;
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(assets, GSON)) {
            Snapshot snapshot = coordinator.committedSnapshot();
            JsonObject metadata = snapshot.metadata().document();
            if (metadata.has(ProjectFolderLayout.FIELD) || !metadata.has("serverId")) return;
            boolean existing = metadata.has("folders") && !metadata.getAsJsonArray("folders").isEmpty()
                || metadata.has("resources") && !metadata.getAsJsonArray("resources").isEmpty()
                || snapshot.states().entrySet().stream().anyMatch(entry -> entry.getValue() instanceof AssetTransactionCoordinator.Live
                    && ReSyncResourceCatalog.byType(entry.getKey().type()) != null);
            ProjectFolderLayout layout = existing ? ProjectFolderLayout.PENDING : ProjectFolderLayout.FRESH;
            UUID mutation = UUID.randomUUID();
            List<ProjectDelta> deltas = new ArrayList<>(List.of(ProjectDelta.set(List.of(ProjectFolderLayout.FIELD),
                GSON.toJsonTree(layout.name()))));
            if (!existing) {
                for (String index : List.of("resources", "folders")) {
                    if (!metadata.has(index)) deltas.add(ProjectDelta.set(List.of(index), new JsonArray()));
                }
            }
            AssetDelta lineage = ProjectMetadataLineage.writer(assets, GSON).write(snapshot, deltas, mutation);
            JsonObject after = JsonParser.parseString(new String(lineage.content(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject before;
            if (snapshot.states().containsKey(ProjectMetadataLineage.KEY)) {
                before = JsonParser.parseString(new String(coordinator.evidenceAsset(ProjectMetadataLineage.KEY),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            } else {
                before = new JsonObject();
                before.addProperty("revision", snapshot.project().revision());
                before.addProperty("mutationId", snapshot.projectLineage().value());
                before.addProperty("payloadHash", hash(snapshot.metadata()));
            }
            JsonObject change = new JsonObject();
            change.addProperty("type", "project_metadata");
            change.addProperty("id", metadata.get("serverId").getAsString());
            change.add("before", stamp(before));
            change.add("after", stamp(after));
            JsonArray changes = new JsonArray();
            changes.add(change);
            JsonObject project = new JsonObject();
            JsonObject expected = new JsonObject();
            expected.addProperty("revision", snapshot.project().revision());
            expected.addProperty("hash", snapshot.project().hash());
            project.add("before", expected);
            if (snapshot.projectLineage() != null) project.addProperty("beforeMutation", snapshot.projectLineage().value());
            project.addProperty("afterMutation", mutation.toString());
            JsonObject scope = new JsonObject();
            scope.addProperty("operation", "startup-adoption");
            scope.addProperty("dataFix", id());
            scope.add("adoptions", changes);
            scope.add("projectAdoption", project);
            coordinator.transactWithScope(new TransactionRequest(mutation, snapshot.project(), List.of(lineage), deltas), scope);
        } catch (RuntimeException failure) {
            throw new IOException("Folder Layout Data Fix Failed", failure);
        }
    }

    private static String hash(AssetProjectMetadata metadata) {
        return ResourcePayloadCodecs.json().hashPayload(GSON.fromJson(metadata.serializedJson(), Map.class)).canonicalText();
    }

    private static JsonObject stamp(JsonObject lineage) {
        String hash = lineage.get("payloadHash").getAsString();
        JsonObject state = new JsonObject();
        state.addProperty("kind", "LIVE");
        state.add("revision", lineage.get("revision"));
        state.addProperty("hash", hash);
        JsonObject stamp = new JsonObject();
        stamp.add("state", state);
        stamp.add("mutationId", lineage.get("mutationId"));
        stamp.addProperty("payloadHash", hash);
        return stamp;
    }
}
