package restudio.resync.migration;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.flow.data.FlowGraph;
import restudio.resync.flow.FlowStorage;
import restudio.resync.storage.AssetTransactionCoordinator;
import restudio.resync.storage.MigrationLedger;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceMigrationTest {
    private static final Gson GSON = new Gson();

    @TempDir
    Path temporaryDirectory;

    @Test
    void graphDeletionCreatesTypedTombstoneButNotAWholeFolderSnapshot() throws Exception {
        try (AssetTransactionCoordinator coordinator = coordinator()) {
            FlowStorage storage = new FlowStorage(temporaryDirectory.toFile(), coordinator);
            FlowGraph graph = new FlowGraph();
            graph.setId("tombstone-flow");
            storage.saveGraph(graph);
            storage.deleteGraph("flow", "tombstone-flow");

            Path assets = temporaryDirectory.resolve("assets");
            assertTrue(Files.isRegularFile(assets.resolve(".tombstones/flow/tombstone-flow.json")));
            assertFalse(Files.exists(temporaryDirectory.resolve("world-management")));
            assertFalse(Files.exists(temporaryDirectory.resolve("snapshot-manifest.json")));
        }
    }

    @Test
    void migrationLedgerOnlyExposesCurrentComponentStates() throws Exception {
        Path assets = temporaryDirectory.resolve("assets");
        MigrationLedger ledger = new MigrationLedger(assets);
        ledger.prepare("fixture", "graph", "flow", 1L, "source-a", 2, 1L);
        assertTrue(Files.readString(assets.resolve(".durability/migrations.json")).contains("PREPARED"));
        ledger.commit("fixture", "graph", "source-a");
        ledger.prepare("fixture", "failed", "flow", 1L, "source-b", 2, 1L);
        ledger.fail("fixture", "failed", "source-b", "fixture failure");

        String states = Files.readString(assets.resolve(".durability/migrations.json"));
        assertTrue(states.contains("COMMITTED"));
        assertTrue(states.contains("FAILED"));
        assertFalse(states.contains("TRANSFORMING"));
        assertFalse(states.contains("VALIDATING"));
        assertFalse(states.contains("STAGED"));
        assertFalse(states.contains("ACTIVATED"));
        assertFalse(states.contains("ROLLED_BACK"));
    }

    private JsonObject fixture(String name) {
        String path = "fixtures/node-replacement/migration/" + name;
        try (var stream = getClass().getClassLoader().getResourceAsStream(path)) {
            if (stream == null) {
                throw new IllegalStateException("Missing fixture: " + path);
            }
            return GSON.fromJson(new InputStreamReader(stream, StandardCharsets.UTF_8), JsonObject.class);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read fixture: " + path, exception);
        }
    }

    private AssetTransactionCoordinator coordinator() {
        try {
            return AssetTransactionCoordinator.open(temporaryDirectory.resolve("assets"), GSON);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to create the test asset coordinator", exception);
        }
    }
}
