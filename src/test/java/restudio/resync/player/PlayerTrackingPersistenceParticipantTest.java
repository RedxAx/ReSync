package restudio.resync.player;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.migration.PersistenceOwnershipContext;
import restudio.resync.migration.PersistenceOwnershipIndex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerTrackingPersistenceParticipantTest {
    @TempDir
    Path temporary;

    @Test
    void managerPersistsDossiersUnderItsProvidedActiveRoot() throws Exception {
        Path operatorRoot = Files.createDirectory(temporary.resolve("operator"));
        Path activeRoot = Files.createDirectory(temporary.resolve("active"));
        PlayerTrackingManager manager = new PlayerTrackingManager(activeRoot);
        UUID playerId = UUID.randomUUID();

        manager.recordEvent(playerId, "Active", "test", "state", "active", null);

        assertEquals(activeRoot.resolve("player-dossiers").toAbsolutePath().normalize(), manager.getDossierDirectory());
        assertTrue(Files.exists(activeRoot.resolve("player-dossiers").resolve(playerId + ".json")));
        assertFalse(Files.exists(operatorRoot.resolve("player-dossiers").resolve(playerId + ".json")));
    }

    @Test
    void quiesceClosesDossierMutationAdmissionAndResumeReopensIt() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        PlayerTrackingManager manager = new PlayerTrackingManager(source);
        PlayerTrackingPersistenceParticipant participant = new PlayerTrackingPersistenceParticipant(source, manager);
        UUID playerId = UUID.randomUUID();

        manager.recordEvent(playerId, "Before", "test", "state", "before", null);
        Path dossier = source.resolve("player-dossiers").resolve(playerId + ".json");
        assertTrue(Files.exists(dossier));
        assertTrue(Files.readString(dossier).contains("before"));

        participant.quiesce();
        assertThrows(IllegalStateException.class,
            () -> manager.recordEvent(playerId, "Blocked", "test", "state", "blocked", null));

        participant.resume();
        manager.recordEvent(playerId, "After", "test", "state", "after", null);

        assertEquals(2, manager.getDossier(playerId).getRecentEvents().size());
        try (var files = Files.list(source.resolve("player-dossiers"))) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void rebindLoadsTheCandidateOnlyAfterQuiescenceAndKeepsThePreviousRootOnFailure() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        PlayerTrackingManager manager = new PlayerTrackingManager(source);
        PlayerTrackingPersistenceParticipant participant = new PlayerTrackingPersistenceParticipant(source, manager);
        UUID sourcePlayer = UUID.randomUUID();
        manager.recordEvent(sourcePlayer, "Source", "test", "state", "source", null);
        Path previousRoot = participant.root();

        Path replacement = Files.createDirectory(temporary.resolve("replacement"));
        PlayerTrackingManager replacementManager = new PlayerTrackingManager(replacement);
        UUID replacementPlayer = UUID.randomUUID();
        replacementManager.recordEvent(replacementPlayer, "Replacement", "test", "state", "replacement", null);

        assertThrows(IOException.class, () -> participant.rebind(replacement));
        participant.quiesce();
        assertThrows(IOException.class, () -> participant.rebind(temporary.resolve("missing")));
        assertEquals(previousRoot, participant.root());

        participant.rebind(replacement);
        assertEquals(replacement.resolve("player-dossiers").toAbsolutePath().normalize(), participant.root());
        assertNull(manager.getDossier(sourcePlayer));
        assertNotNull(manager.getDossier(replacementPlayer));

        participant.resume();
        manager.recordEvent(replacementPlayer, "Replacement", "test", "state", "resumed", null);
        assertTrue(Files.readString(participant.root().resolve(replacementPlayer + ".json")).contains("resumed"));
    }

    @Test
    void invalidCandidateHealthLeavesTheActiveDossierRootUntouched() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        PlayerTrackingManager manager = new PlayerTrackingManager(source);
        PlayerTrackingPersistenceParticipant participant = new PlayerTrackingPersistenceParticipant(source, manager);
        UUID playerId = UUID.randomUUID();
        manager.recordEvent(playerId, "Source", "test", "state", "source", null);
        Path previousRoot = participant.root();

        Path replacement = Files.createDirectory(temporary.resolve("replacement"));
        Path replacementDossiers = Files.createDirectory(replacement.resolve("player-dossiers"));
        Files.writeString(replacementDossiers.resolve(playerId + ".json"), "{not-json");

        participant.quiesce();
        assertThrows(IOException.class, () -> participant.rebind(replacement));
        assertEquals(previousRoot, participant.root());
        assertNotNull(manager.getDossier(playerId));

        participant.resume();
        assertFalse(manager.getDossier(playerId).getRecentEvents().isEmpty());
    }

    @Test
    void failedHistoryWritePreservesTheCommittedDossierAndDoesNotPublishADelta() throws Exception {
        PlayerTrackingManager manager = new PlayerTrackingManager(temporary);
        UUID playerId = UUID.randomUUID();
        manager.recordEvent(playerId, "Committed", "test", "state", "before", null);
        AtomicInteger updates = new AtomicInteger();
        manager.addListener(update -> updates.incrementAndGet());
        Path file = manager.getDossierDirectory().resolve(playerId + ".json");
        Path committed = manager.getDossierDirectory().resolve("preserved.json");
        Files.move(file, committed);
        Files.createDirectory(file);

        assertThrows(IllegalStateException.class,
            () -> manager.recordEvent(playerId, "Unpublished", "test", "state", "after", null));
        assertThrows(CompletionException.class,
            () -> manager.upsertFacetAsync(playerId, "Unpublished", "location", "test", Map.of("x", 1))
                .toCompletableFuture().join());
        assertThrows(CompletionException.class,
            () -> manager.recordEventAsync(playerId, "Unpublished", "test", "state", "after", null)
                .toCompletableFuture().join());

        assertEquals("Committed", manager.getDossier(playerId).getPlayerName());
        assertEquals(1, manager.getDossier(playerId).getRecentEvents().size());
        assertEquals(0, updates.get());
        assertTrue(Files.readString(committed).contains("before"));
    }

    @Test
    void queuedFacetsCommitTheLatestCopyAndDrainBeforeRebind() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("queued-source"));
        Queue<Runnable> work = new ArrayDeque<>();
        PlayerTrackingManager manager = new PlayerTrackingManager(source, temporary.resolve("history"), work::add);
        UUID playerId = UUID.randomUUID();
        manager.recordEvent(playerId, "Player", "test", "state", "before", null);
        Path dossier = manager.getDossierDirectory().resolve(playerId + ".json");
        String committed = Files.readString(dossier);
        Map<String, Object> location = new LinkedHashMap<>(Map.of("x", 1));
        CompletionStage<Void> first = manager.upsertFacetAsync(playerId, "Player", "location", "test", location);
        location.put("x", 2);
        CompletionStage<Void> latest = manager.upsertFacetAsync(playerId, "Player", "location", "test", location);
        location.put("x", 99);
        assertFalse(manager.getDossier(playerId).getFacets().containsKey("location"));
        assertEquals(committed, Files.readString(dossier));
        assertFalse(first.toCompletableFuture().isDone());
        manager.quiescePersistence();
        first.toCompletableFuture().join();
        latest.toCompletableFuture().join();
        assertEquals(2, manager.getDossier(playerId).getFacets().get("location").getData().get("x"));
        assertTrue(Files.readString(manager.getDossierDirectory().resolve(playerId + ".json")).contains("\"x\": 2"));
        assertEquals(1, JsonParser.parseString(Files.readString(dossier)).getAsJsonObject().getAsJsonArray("recentEvents").size());
        Path replacement = Files.createDirectory(temporary.resolve("queued-replacement"));
        PlayerTrackingManager other = new PlayerTrackingManager(replacement);
        manager.rebindPersistence(other.getDossierDirectory());
        manager.resumePersistence();
        while (!work.isEmpty()) work.remove().run();
        assertNull(manager.getDossier(playerId));
        assertFalse(Files.exists(manager.getDossierDirectory().resolve(playerId + ".json")));
        CompletionStage<Void> changed = manager.upsertFacetAsync(playerId, "Player", "location", "test", Map.of("x", 3));
        manager.removeFacet(playerId, "location");
        changed.toCompletableFuture().join();
        while (!work.isEmpty()) work.remove().run();
        assertFalse(manager.getDossier(playerId).getFacets().containsKey("location"));
        CompletionStage<Void> removed = manager.removeFacetAsync(playerId, "location");
        CompletionStage<Void> joined = manager.upsertFacetAsync(playerId, "Player", "location", "test", Map.of("x", 4));
        CompletionStage<Void> event = manager.recordEventAsync(playerId, "Player", "test", "state", "first", null);
        CompletionStage<Void> last = manager.recordEventAsync(playerId, "Player", "test", "state", "last", null);
        CompletionStage<Void> history = manager.historyReady();
        assertFalse(history.toCompletableFuture().isDone());
        while (!work.isEmpty()) work.remove().run();
        for (CompletionStage<Void> result : List.of(removed, joined, event, last, history)) result.toCompletableFuture().join();
        assertEquals(4, manager.getDossier(playerId).getFacets().get("location").getData().get("x"));
        assertEquals(List.of("last", "first"), manager.getDossier(playerId).getRecentEvents().stream().map(PlayerEventRecord::getType).toList());
    }

    @Test
    void callerAndSnapshotDataCannotChangeResidentEventsOrFacets() {
        PlayerTrackingManager manager = new PlayerTrackingManager(temporary);
        UUID playerId = UUID.randomUUID();
        Map<String, Object> nested = new LinkedHashMap<>(Map.of("state", "committed"));
        Map<String, Object> data = Map.of("nested", nested);
        manager.recordEvent(playerId, "Player", "test", "state", "before", data);
        manager.upsertFacet(playerId, "Player", "status", "test", data);
        nested.put("state", "caller");
        PlayerDossier snapshot = manager.getDossier(playerId);
        for (Map<String, Object> values : List.of(snapshot.getRecentEvents().getFirst().getData(), snapshot.getFacets().get("status").getData())) {
            assertEquals(Map.of("state", "committed"), values.get("nested"));
            ((Map<?, ?>) values.get("nested")).clear();
        }
        snapshot.getRecentEvents().getFirst().getData().put("nested", Map.of("state", "snapshot"));
        assertEquals(Map.of("state", "committed"), manager.getDossier(playerId).getRecentEvents().getFirst().getData().get("nested"));
        assertEquals(Map.of("state", "committed"), manager.getDossier(playerId).getFacets().get("status").getData().get("nested"));
    }

    @Test
    void ownershipIndexIncludesTheDossierRootAndDescendants() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source-index"));
        PlayerTrackingManager manager = new PlayerTrackingManager(source);
        PlayerTrackingPersistenceParticipant participant = new PlayerTrackingPersistenceParticipant(source, manager);
        PersistenceOwnershipContext context = new PersistenceOwnershipContext(source, participant.root());
        PersistenceOwnershipIndex index = participant.ownershipIndex(context);

        assertTrue(index.owns(context.relativeToSource(participant.root())));
        assertTrue(index.owns(context.relativeToSource(participant.root().resolve("nested/player.json"))));
    }
}
