package restudio.resync.player;

import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public interface PlayerTrackingService {
    Collection<PlayerDossier> getDossiers();

    PlayerDossier getDossier(UUID playerId);

    void markOnline(Player player, String source);

    default CompletionStage<Void> markOnlineAsync(Player player, String source) {
        try {
            markOnline(player, source);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    void markOffline(UUID playerId, String playerName, String source);

    default CompletionStage<Void> markOfflineAsync(UUID playerId, String playerName, String source) {
        try {
            markOffline(playerId, playerName, source);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    void recordEvent(UUID playerId, String playerName, String moduleId, String category, String type, Map<String, Object> data);

    default CompletionStage<Void> recordEventAsync(UUID playerId, String playerName, String moduleId, String category, String type, Map<String, Object> data) {
        try {
            recordEvent(playerId, playerName, moduleId, category, type, data);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    void upsertFacet(UUID playerId, String playerName, String facetId, String moduleId, Map<String, Object> data);

    default CompletionStage<Void> upsertFacetAsync(UUID playerId, String playerName, String facetId, String moduleId, Map<String, Object> data) {
        try {
            upsertFacet(playerId, playerName, facetId, moduleId, data);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    void upsertFacet(UUID playerId, String playerName, String facetId, String moduleId, PlayerFacetMetadata metadata, Map<String, Object> data);

    void removeFacet(UUID playerId, String facetId);

    default CompletionStage<Void> removeFacetAsync(UUID playerId, String facetId) {
        try {
            removeFacet(playerId, facetId);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    void addListener(PlayerTrackingListener listener);

    void removeListener(PlayerTrackingListener listener);
    default CompletionStage<Void> historyReady() {
        return CompletableFuture.failedFuture(new IllegalStateException("History Archive Is Unavailable"));
    }
}
