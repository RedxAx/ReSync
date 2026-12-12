package restudio.resync.storage;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AssetTransactionCoordinatorMutationHistoryTest {
    @TempDir
    Path directory;

    @Test
    void historicalProjectSnapshotStaysBoundToItsCommittedResult() throws Exception {
        Path root = directory.resolve("assets");
        UUID first = UUID.randomUUID();
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, new Gson())) {
            AssetTransactionCoordinator.TransactionResult result = setTitle(coordinator, first, "First");
            setTitle(coordinator, UUID.randomUUID(), "Second");
            AssetTransactionCoordinator.MutationView history = coordinator.mutation(first).orElseThrow();
            assertEquals(result, history.result());
            assertEquals(result.project().hash(), history.projectAfter().hash());
            assertEquals("First", history.projectAfter().document().get("title").getAsString());
            JsonObject copy = history.projectAfter().document();
            copy.addProperty("title", "Changed");
            assertEquals("First", history.projectAfter().document().get("title").getAsString());
        }
        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, new Gson())) {
            assertEquals("First", coordinator.mutation(first).orElseThrow().projectAfter().document().get("title").getAsString());
        }
        AssetTransactionCoordinator.Startup prepared = AssetTransactionCoordinator.prepare(root);
        assertNotNull(prepared);
        Path receipts = root.resolve(".store/mutations.jsonl");
        Files.writeString(receipts, Files.readString(receipts).replace("\"title\":\"First\"", "\"title\":\"Third\""));
        assertThrows(IOException.class, () -> AssetTransactionCoordinator.open(root, new Gson(), prepared));
    }

    @Test
    void unchangedFormattedProjectDoesNotInvalidateExistingMutationHistory() throws Exception {
        Path root = directory.resolve("formatted-assets");
        Files.createDirectories(root);
        String project = "{\n  \"title\": \"Existing\"\n}\n";
        Files.writeString(root.resolve("project.json"), project);
        UUID mutation = UUID.randomUUID();

        try (AssetTransactionCoordinator coordinator = AssetTransactionCoordinator.open(root, new Gson())) {
            AssetTransactionCoordinator.TransactionResult result = coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(
                mutation, coordinator.read(AssetTransactionCoordinator.Snapshot::project),
                List.of(AssetTransactionCoordinator.AssetDelta.write(new AssetTransactionCoordinator.AssetKey("test", "one"),
                    Path.of("one.json"), AssetTransactionCoordinator.Missing.INSTANCE, "{}".getBytes(StandardCharsets.UTF_8))), List.of()));
            AssetTransactionCoordinator.MutationView history = coordinator.mutation(mutation).orElseThrow();
            assertEquals(result, history.result());
            assertEquals("Existing", history.projectAfter().document().get("title").getAsString());
        }
    }

    private static AssetTransactionCoordinator.TransactionResult setTitle(AssetTransactionCoordinator coordinator,
                                                                          UUID mutation, String title) throws IOException {
        return coordinator.transact(new AssetTransactionCoordinator.TransactionRequest(mutation,
            coordinator.read(AssetTransactionCoordinator.Snapshot::project), List.of(),
            List.of(AssetTransactionCoordinator.ProjectDelta.set(List.of("title"), new JsonPrimitive(title)))));
    }
}
