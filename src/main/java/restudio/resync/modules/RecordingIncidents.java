package restudio.resync.modules;

import com.google.gson.Gson;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.Retrace.Marker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

final class RecordingIncidents {
    enum State { ACCEPTED, CAPTURING, FINALIZING, SAVED, INCOMPLETE, FAILED }

    record Incident(UUID id, UUID player, String label, long at, long first, long last, long protect, State state,
                    long savedFrom, long savedTo, String detail) {
        boolean pending() { return state == State.ACCEPTED || state == State.CAPTURING || state == State.FINALIZING; }

        Incident progress(State next, long start, long end, String reason) {
            return new Incident(id, player, label, at, first, last, protect, next, start, end, reason);
        }

        boolean overlaps(UUID subject, long start, long end) {
            return player.equals(subject) && start <= last && end >= first;
        }
    }

    private record Journal(int version, List<Incident> items) {}
    private final Gson gson = new Gson();
    private final Path file;
    private final LinkedHashMap<UUID, Incident> entries = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, Incident> pending = new LinkedHashMap<>();

    RecordingIncidents(Path folder) { file = folder.resolve("capture.incidents"); }

    void open() throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 2 << 20) throw new IOException("Invalid Capture Journal");
        var journal = gson.fromJson(Files.readString(file), Journal.class);
        if (journal == null || journal.version != 1 || journal.items.size() > 256) throw new IOException("Invalid Capture Journal");
        for (var item : journal.items) {
            if (item.id == null || item.player == null || item.label == null || item.state == null || item.at < item.first
                    || item.at > item.last || item.protect < item.last || entries.put(item.id, item) != null)
                throw new IOException("Invalid Capture Incident");
            if (item.pending()) pending.put(item.id, item);
        }
    }

    private void save(Incident item) throws IOException {
        var next = new LinkedHashMap<>(entries);
        if (!next.containsKey(item.id) && next.size() >= 256) {
            var oldest = next.values().stream().filter(entry -> !entry.pending()).findFirst().orElseThrow();
            next.remove(oldest.id);
        }
        next.put(item.id, item);
        AtomicFiles.write(file, gson.toJson(new Journal(1, List.copyOf(next.values()))).getBytes(StandardCharsets.UTF_8));
        entries.clear();
        entries.putAll(next);
        if (item.pending()) pending.put(item.id, item);
        else pending.remove(item.id);
    }

    Incident accept(Marker marker, long now, CaptureSettings policy) throws IOException {
        if (pending.size() >= 64) throw new IllegalArgumentException("Too Many Pending Incidents");
        if (marker.label().length() > 256) throw new IllegalArgumentException("Use A Shorter Marker Reason");
        long last = now + policy.after() * 1000L;
        var item = new Incident(UUID.randomUUID(), marker.player(), marker.label(), now, now - policy.before() * 1000L,
            last, last + policy.protection() * 1000L, State.ACCEPTED, 0, 0, "Waiting For Capture");
        save(item);
        return item;
    }

    List<Incident> pending() { return List.copyOf(pending.values()); }
    List<Incident> all() { return List.copyOf(entries.reversed().values()); }
    List<Incident> recent() { return entries.reversed().values().stream().limit(12).toList(); }

    void reason(UUID player, String detail) throws IOException {
        for (var item : pending()) if (item.player.equals(player) && !item.detail.equals(detail))
            save(item.progress(item.state, item.savedFrom, item.savedTo, detail));
    }

    void update(Incident item, long now, Iterable<RecordingCatalog.Row> recordings, PlayerRecordingStore store) throws IOException {
        long start = 0, end = 0;
        boolean active = false;
        var spans = new ArrayList<long[]>();
        for (var row : recordings) {
            var info = row.item();
            long until = store.capturedUntil(info);
            if (!item.overlaps(info.playerId(), info.startedAt(), info.active() ? now : until)) continue;
            store.clip(info.id(), item);
            active |= info.active();
            if (info.pages() > 0) spans.add(new long[]{store.capturedFrom(info), until});
        }
        spans.sort((a, b) -> Long.compare(a[0], b[0]));
        boolean gap = false;
        for (long[] span : spans) {
            if (start == 0) start = span[0];
            else if (span[0] - end > 100) gap = true;
            end = Math.max(end, span[1]);
        }
        State state;
        String detail = item.detail;
        if (now < item.last) state = active ? State.CAPTURING : State.ACCEPTED;
        else if (now < item.last + 1000 || end < item.last && active && now < item.last + 15000) state = State.FINALIZING;
        else if (end == 0) {
            state = State.FAILED;
            if (detail.equals("Waiting For Capture")) detail = "No Published Frames";
        } else if (start > item.first + 50 || end < item.last - 50 || gap) {
            state = State.INCOMPLETE;
            String missing = item.first < item.at ? "Missing Pre-Roll" : "Capture Started Late";
            detail = (start > item.first + 50 ? missing : gap ? "Coverage Gap" : "Missing Post-Roll")
                + (detail.equals("Waiting For Capture") ? "" : " · " + detail);
        } else {
            state = State.SAVED;
            detail = "Published";
        }
        var result = item.progress(state, start == 0 ? 0 : Math.max(item.first, start), Math.min(item.last, end), detail);
        if (!result.equals(item)) save(result);
    }
}
