package restudio.resync.player;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

final class PlayerHistoryArchive {
    private static final int MAX_RECORDS = 10000;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Gson GSON = new Gson();
    private final Path directory;
    private final Map<UUID, Document> resident = new LinkedHashMap<>();
    private boolean recovered;

    PlayerHistoryArchive(Path directory) {
        this.directory = MigrationPaths.requirePath(directory, "historyDirectory");
    }

    static Document pending(PlayerDossier dossier, Document previous) {
        Document next = new Document();
        next.playerId = dossier.getPlayerId();
        next.playerName = dossier.getPlayerName();
        next.firstSeenAt = dossier.getFirstSeenAt();
        next.lastSeenAt = dossier.getLastSeenAt();
        next.totalPlayTimeMs = dossier.getTotalPlayTimeMs();
        next.activeSession = dossier.getActiveSession() == null ? null : dossier.getActiveSession().copy();
        Map<String, PlayerSessionRecord> sessions = new LinkedHashMap<>();
        Map<String, PlayerEventRecord> events = new LinkedHashMap<>();
        if (previous != null) {
            previous.sessions.forEach(value -> sessions.put(value.getSessionId(), value));
            previous.recentEvents.forEach(value -> events.put(value.getEventId(), value));
        }
        dossier.getSessions().forEach(value -> sessions.put(value.getSessionId(), value.copy()));
        dossier.getRecentEvents().forEach(value -> events.put(value.getEventId(), value.copy()));
        if (next.activeSession != null) sessions.remove(next.activeSession.getSessionId());
        next.sessions = new ArrayList<>(sessions.values());
        next.recentEvents = new ArrayList<>(events.values());
        validate(next, dossier.getPlayerId());
        encode(next);
        return next;
    }

    static Document readPending(JsonElement json, String playerId) {
        if (json == null || json.isJsonNull()) return null;
        if (!json.isJsonObject()) throw new IllegalArgumentException("Invalid Pending Player History");
        Document document = read(json);
        validate(document, playerId);
        encode(document);
        return document;
    }

    synchronized void apply(Document delta) throws IOException {
        if (!recovered) {
            Path root = StorageSafety.jsonFile(directory, delta.playerId).getParent();
            MigrationPaths.requireNoSymlinkTree(root);
            StorageSafety.recoverAtomicWrites(root);
            recovered = true;
        }
        UUID playerId = UUID.fromString(delta.playerId);
        Document previous = resident.get(playerId);
        if (previous == null) previous = load(delta.playerId);
        Document next = merge(previous, delta);
        if (same(previous, next)) {
            resident.put(playerId, previous);
            return;
        }
        String json = encodeRetained(next);
        Path file = StorageSafety.jsonFile(directory, next.playerId);
        StorageSafety.writeUtf8AtomicStrict(file, json);
        resident.put(playerId, next);
    }

    synchronized void flush() throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) StorageSafety.forceDirectory(requireDirectory());
    }

    private Document load(String playerId) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return null;
        Path root = requireDirectory();
        Path file = root.resolve(playerId + ".json");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) {
            throw new IOException("Invalid Player History Archive: " + playerId);
        }
        try {
            byte[] bytes;
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) throw new IOException("Player History Archive Exceeds The Size Limit");
            Document document = read(JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)));
            validate(document, playerId);
            return document;
        } catch (RuntimeException failure) {
            throw new IOException("Invalid Player History Archive: " + playerId, failure);
        }
    }

    private Path requireDirectory() throws IOException {
        Path root = MigrationPaths.requireDirectory(directory, "historyDirectory");
        MigrationPaths.requireNoSymlinkTree(root);
        return root;
    }

    private static Document read(JsonElement value) {
        if (!value.isJsonObject()) throw new IllegalArgumentException("Invalid Player History Archive");
        JsonObject json = value.getAsJsonObject();
        if (!json.has("version") || !json.get("version").isJsonPrimitive() || !json.get("version").getAsJsonPrimitive().isNumber()
            || json.get("version").getAsBigDecimal().compareTo(BigDecimal.ONE) != 0 || !json.has("revision")
            || !json.get("revision").isJsonPrimitive() || !json.get("revision").getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Invalid Player History Archive Version");
        }
        return GSON.fromJson(json, Document.class);
    }

    private static Document merge(Document previous, Document delta) {
        Document next = new Document();
        boolean older = previous != null && delta.lastSeenAt < previous.lastSeenAt;
        next.playerId = delta.playerId;
        next.playerName = older ? previous.playerName : delta.playerName;
        next.firstSeenAt = previous == null ? delta.firstSeenAt : Math.min(previous.firstSeenAt, delta.firstSeenAt);
        next.lastSeenAt = previous == null ? delta.lastSeenAt : Math.max(previous.lastSeenAt, delta.lastSeenAt);
        next.totalPlayTimeMs = previous == null ? delta.totalPlayTimeMs : Math.max(previous.totalPlayTimeMs, delta.totalPlayTimeMs);
        next.activeSession = older ? previous.activeSession : delta.activeSession;
        Map<String, PlayerSessionRecord> sessions = new LinkedHashMap<>();
        Map<String, PlayerEventRecord> events = new LinkedHashMap<>();
        if (previous != null) {
            previous.sessions.forEach(value -> sessions.put(value.getSessionId(), value));
            previous.recentEvents.forEach(value -> events.put(value.getEventId(), value));
        }
        delta.sessions.forEach(value -> sessions.merge(value.getSessionId(), value,
            (old, current) -> old.getEndedAt() > current.getEndedAt() ? old : current));
        delta.recentEvents.forEach(value -> events.putIfAbsent(value.getEventId(), value));
        if (next.activeSession != null) {
            PlayerSessionRecord completed = sessions.get(next.activeSession.getSessionId());
            if (completed != null && completed.getEndedAt() > 0) next.activeSession = null;
            else sessions.remove(next.activeSession.getSessionId());
        }
        next.sessions = new ArrayList<>(sessions.values());
        next.recentEvents = new ArrayList<>(events.values());
        next.sessions.sort(Comparator.comparingLong(PlayerSessionRecord::getStartedAt).reversed());
        next.recentEvents.sort(Comparator.comparingLong(PlayerEventRecord::getTimestamp).reversed());
        while (next.sessions.size() + next.recentEvents.size() + (next.activeSession == null ? 0 : 1) > MAX_RECORDS) {
            removeOldest(next);
        }
        validate(next, delta.playerId);
        return next;
    }

    private static boolean same(Document first, Document second) {
        if (first == null || !Objects.equals(first.playerName, second.playerName) || first.firstSeenAt != second.firstSeenAt
            || first.lastSeenAt != second.lastSeenAt || first.totalPlayTimeMs != second.totalPlayTimeMs
            || !same(first.activeSession, second.activeSession) || first.sessions.size() != second.sessions.size()
            || first.recentEvents.size() != second.recentEvents.size()) return false;
        for (int index = 0; index < first.sessions.size(); index++) {
            if (!same(first.sessions.get(index), second.sessions.get(index))) return false;
        }
        for (int index = 0; index < first.recentEvents.size(); index++) {
            if (!first.recentEvents.get(index).getEventId().equals(second.recentEvents.get(index).getEventId())) return false;
        }
        return true;
    }

    private static boolean same(PlayerSessionRecord first, PlayerSessionRecord second) {
        return first == second || first != null && second != null && Objects.equals(first.getSessionId(), second.getSessionId())
            && Objects.equals(first.getSource(), second.getSource()) && first.getStartedAt() == second.getStartedAt()
            && first.getEndedAt() == second.getEndedAt() && first.getDurationMs() == second.getDurationMs();
    }

    private static void validate(Document document, String playerId) {
        if (document == null || document.version != 1 || !playerId.equals(document.playerId) || document.revision == null
            || document.playerName == null || document.playerName.length() > 256 || document.firstSeenAt < 0
            || document.lastSeenAt < document.firstSeenAt || document.totalPlayTimeMs < 0 || document.sessions == null
            || document.recentEvents == null || document.sessions.size() + document.recentEvents.size()
            + (document.activeSession == null ? 0 : 1) > MAX_RECORDS) throw new IllegalArgumentException("Invalid Player History Archive");
        UUID.fromString(document.playerId);
        UUID.fromString(document.revision);
        if (document.activeSession != null) validate(document.activeSession);
        Map<String, Boolean> sessions = new LinkedHashMap<>();
        for (PlayerSessionRecord session : document.sessions) {
            validate(session);
            if (sessions.put(session.getSessionId(), Boolean.TRUE) != null) throw new IllegalArgumentException("Duplicate Player History Session");
        }
        Map<String, Boolean> events = new LinkedHashMap<>();
        for (PlayerEventRecord event : document.recentEvents) {
            if (event == null || event.getEventId() == null || event.getEventId().isBlank() || event.getEventId().length() > 256
                || event.getTimestamp() < 0 || event.getData() == null || events.put(event.getEventId(), Boolean.TRUE) != null) {
                throw new IllegalArgumentException("Invalid Player History Event");
            }
        }
    }

    private static void validate(PlayerSessionRecord session) {
        if (session == null || session.getSessionId() == null || session.getSessionId().isBlank() || session.getSessionId().length() > 256
            || session.getStartedAt() < 0 || session.getEndedAt() < 0 || session.getDurationMs() < 0
            || session.getEndedAt() > 0 && session.getEndedAt() < session.getStartedAt()) {
            throw new IllegalArgumentException("Invalid Player History Session");
        }
    }

    private static String encode(Document document) {
        String json = GSON.toJson(document);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Player History Archive Exceeds The Size Limit");
        return json;
    }

    private static String encodeRetained(Document document) {
        while (true) {
            String json = GSON.toJson(document);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES) return json;
            if (document.sessions.isEmpty() && document.recentEvents.size() <= 1) {
                throw new IllegalArgumentException("Player History Record Exceeds The Size Limit");
            }
            int remove = Math.max(1, (document.sessions.size() + document.recentEvents.size()) / 4);
            for (int index = 0; index < remove; index++) removeOldest(document);
        }
    }

    private static void removeOldest(Document document) {
        long sessionTime = document.sessions.isEmpty() ? Long.MAX_VALUE : document.sessions.getLast().getStartedAt();
        long eventTime = document.recentEvents.isEmpty() ? Long.MAX_VALUE : document.recentEvents.getLast().getTimestamp();
        if (sessionTime <= eventTime) document.sessions.removeLast();
        else document.recentEvents.removeLast();
    }

    static final class Document {
        int version = 1;
        String revision = UUID.randomUUID().toString();
        String playerId;
        String playerName;
        long firstSeenAt;
        long lastSeenAt;
        long totalPlayTimeMs;
        PlayerSessionRecord activeSession;
        List<PlayerSessionRecord> sessions = new ArrayList<>();
        List<PlayerEventRecord> recentEvents = new ArrayList<>();
    }
}
