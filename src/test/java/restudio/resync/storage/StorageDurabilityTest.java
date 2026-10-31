package restudio.resync.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.OpaqueData;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.resources.AssetFileFormat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageDurabilityTest {
    @TempDir
    Path tempDir;

    @Test
    void asyncAdmissionIsBoundedAndWholeSnapshotsKeepTheLatestWrite() throws Exception {
        AsyncStorageExecutor writer = new AsyncStorageExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean runningReleased = new AtomicBoolean();
        AtomicBoolean oldReleased = new AtomicBoolean();
        Path snapshot = tempDir.resolve("players.json");
        writer.submitTracked(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }, () -> runningReleased.set(true));
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS));
            writer.submitLatest("players", () -> { throw new AssertionError("old snapshot ran"); },
                () -> oldReleased.set(true));
            for (int revision = 1; revision <= 100; revision++) {
                String latest = Integer.toString(revision);
                writer.submitLatest("players", () -> {
                    try {
                        Files.writeString(snapshot, latest);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }, () -> {});
            }
            assertTrue(oldReleased.get());
            assertFalse(runningReleased.get());
            for (int queued = 1; queued < 64; queued++) {
                writer.submit(() -> {});
            }
            assertThrows(RejectedExecutionException.class, () -> writer.submit(() -> {}));
            assertFalse(Files.exists(snapshot));
            release.countDown();
            writer.flush();
            assertEquals("100", Files.readString(snapshot));
            assertTrue(runningReleased.get());
        } finally {
            release.countDown();
            writer.shutdown();
        }
        assertThrows(RejectedExecutionException.class, () -> writer.submitLatest("players", () -> {}, () -> {}));
    }

    @Test
    void asyncFailuresRemainObservableAndShutdownSettlesDiscardedWrites() throws Exception {
        AsyncStorageExecutor failed = new AsyncStorageExecutor();
        IllegalStateException cause = new IllegalStateException("write failed");
        CompletableFuture<Void> write = failed.submitTracked(() -> { throw cause; });
        assertThrows(CompletionException.class, write::join);
        assertEquals(cause, assertThrows(IOException.class, failed::flush).getCause());
        assertEquals(cause, assertThrows(IOException.class, failed::shutdown).getCause());
        assertThrows(RejectedExecutionException.class, () -> failed.submit(() -> {}));

        AsyncStorageExecutor blocked = new AsyncStorageExecutor(Duration.ofMillis(100));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cleaned = new CountDownLatch(1);
        CompletableFuture<Void> running = blocked.submitTracked(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("write interrupted", exception);
            }
        });
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS));
            CompletableFuture<Void> queued = blocked.submitTracked(() -> {
                throw new AssertionError("discarded write ran");
            }, cleaned::countDown);
            assertThrows(IOException.class, blocked::shutdown);
            assertTrue(cleaned.await(1, TimeUnit.SECONDS));
            assertThrows(CompletionException.class, queued::join);
            assertThrows(RejectedExecutionException.class, () -> blocked.submit(() -> {}));
        } finally {
            release.countDown();
            try {
                blocked.shutdown();
            } catch (IOException ignored) {
            }
            running.handle((ignored, failure) -> null).get(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void integrityScanReportsDuplicateIdentitiesAndHashDamage() throws Exception {
        Path assets = tempDir.resolve("assets");
        Path first = assets.resolve("Blueprints").resolve("Flows").resolve("shared.json");
        Path second = assets.resolve("Blueprints").resolve("Commands").resolve("shared.json");
        Files.createDirectories(first.getParent());
        Files.createDirectories(second.getParent());
        Files.writeString(first, AssetFileFormat.withResourceIdentity("{\"id\":\"shared\"}", "command", 1L, "first"));
        Files.writeString(second, AssetFileFormat.withResourceIdentity("{\"id\":\"shared\"}", "command", 1L, "second"));
        Files.writeString(assets.resolve("project.json"), "{\"resources\":[]}");
        Files.writeString(first, Files.readString(first).replace("\"assetMutationId\":\"first\"", "\"assetMutationId\":\"tampered\""));

        AssetIntegrityService.HealthReport report = new AssetIntegrityService(assets).scan(0);

        assertEquals(AssetIntegrityService.Status.CRITICAL, report.status());
        assertTrue(report.issues().stream().anyMatch(issue -> issue.code().equals("DUPLICATE_IDENTITY")));
        assertTrue(report.issues().stream().anyMatch(issue -> issue.code().equals("HASH_MISMATCH")));
    }

    @Test
    void integrityScanIgnoresInternalMigrationAndDurabilityState() throws Exception {
        Path assets = tempDir.resolve("assets");
        Files.createDirectories(assets.resolve(".migrations"));
        Files.createDirectories(assets.resolve(".tombstones"));
        Files.createDirectories(assets.resolve(".asset-coordinator/bindings"));
        Files.createDirectories(assets.resolve(".mutation-intents/command"));
        Files.writeString(assets.resolve(".migrations/command-bindings-v1.json"), "{\"migration\":\"command-bindings-v1\"}");
        Files.writeString(assets.resolve(".tombstones/deleted.json"), "{\"id\":\"deleted\"}");
        Files.writeString(assets.resolve(".asset-coordinator/bindings/transaction.json"), "{\"id\":\"transaction\"}");
        Files.writeString(assets.resolve(".mutation-intents/command/main.json"), "{\"id\":\"main\"}");
        Files.writeString(assets.resolve("project.json"), "{\"resources\":[]}");

        AssetIntegrityService.HealthReport report = new AssetIntegrityService(assets).scan(0);

        assertEquals(AssetIntegrityService.Status.HEALTHY, report.status());
        assertTrue(report.issues().isEmpty());
    }

    @Test
    void integrityScanUsesCoreGraphIntegrityForCanonicalCommandAssets() throws Exception {
        Path assets = tempDir.resolve("assets");
        Path command = assets.resolve("Blueprints/Commands/main.json");
        Files.createDirectories(command.getParent());
        ServerResourceLocator resource = new ServerResourceLocator(
            new ServerId(UUID.fromString("11111111-1111-4111-8111-111111111111")),
            ContractRef.of(new OwnerId("restudio.resync"), new ResourceTypeId("command")), "main");
        GraphDocument graph = new GraphDocument(new CatalogVersion(1, 0), resource, 1,
            new CatalogBinding(1, new ContentHash("0".repeat(64)), new ContentHash("1".repeat(64))), Set.of(),
            List.of(), List.of(), List.of(), List.of(), OpaqueData.empty());
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        Files.write(command, boundary.encode(graph,
            new CoreGraphStorageBoundary.AssetMetadata("command", 1,
                "22222222-2222-4222-8222-222222222222")));
        Files.writeString(assets.resolve("project.json"), """
            {"resources":[{"type":"command","id":"main","path":"Blueprints/Commands"}]}
            """);

        AssetIntegrityService.HealthReport report = new AssetIntegrityService(assets).scan(0);

        assertEquals(AssetIntegrityService.Status.HEALTHY, report.status());
        assertTrue(report.issues().isEmpty());
    }

    @Test
    void integrityScanUsesProjectPathsToDistinguishRecoverableCopies() throws Exception {
        Path assets = tempDir.resolve("assets");
        Path canonical = assets.resolve("Blueprints").resolve("Commands").resolve("shared.json");
        Path stale = assets.resolve("Blueprints").resolve("Flows").resolve("shared.json");
        Files.createDirectories(canonical.getParent());
        Files.createDirectories(stale.getParent());
        Files.writeString(canonical, AssetFileFormat.withResourceIdentity("{\"id\":\"shared\"}", "command", 1L, "canonical"));
        Files.writeString(stale, AssetFileFormat.withResourceIdentity("{\"id\":\"shared\"}", "command", 1L, "stale"));
        Files.writeString(assets.resolve("project.json"), """
            {
              "resources": [
                {"type":"command","id":"shared","path":"Blueprints/Commands"},
                {"type":"world","id":"world","path":"Worlds"}
              ]
            }
            """);

        AssetIntegrityService.HealthReport report = new AssetIntegrityService(assets).scan(0);

        assertEquals(AssetIntegrityService.Status.DEGRADED, report.status());
        assertTrue(report.issues().stream().anyMatch(issue -> issue.code().equals("ORPHANED_RESOURCE_COPY")));
        assertFalse(report.issues().stream().anyMatch(issue -> issue.code().equals("DUPLICATE_IDENTITY")));
        assertFalse(report.issues().stream().anyMatch(issue -> issue.code().equals("MISSING_RESOURCE_FILE") && issue.resourceId().equals("world")));
    }

    @Test
    void integrityScanAllowsDeclaredGraphTypesToShareAnId() throws Exception {
        Path assets = tempDir.resolve("assets");
        Path flow = assets.resolve("Blueprints").resolve("Flows").resolve("shared.json");
        Path function = assets.resolve("Blueprints").resolve("Functions").resolve("shared.json");
        Files.createDirectories(flow.getParent());
        Files.createDirectories(function.getParent());
        Files.writeString(flow, AssetFileFormat.withResourceIdentity("{\"id\":\"shared\"}", "flow", 1L, "flow"));
        Files.writeString(function, AssetFileFormat.withResourceIdentity("{\"id\":\"shared\"}", "function", 1L, "function"));
        Files.writeString(assets.resolve("project.json"), """
            {
              "resources": [
                {"type":"flow","id":"shared","path":"Blueprints/Flows"},
                {"type":"function","id":"shared","path":"Blueprints/Functions"}
              ]
            }
            """);

        AssetIntegrityService.HealthReport report = new AssetIntegrityService(assets).scan(0);

        assertFalse(report.issues().stream().anyMatch(issue -> issue.code().equals("AMBIGUOUS_GRAPH_IDENTITY")));
    }
}
