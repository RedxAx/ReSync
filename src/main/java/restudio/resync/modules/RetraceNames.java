package restudio.resync.modules;

import com.google.gson.JsonParser;
import restudio.resync.Log;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.TransferSlots;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

final class RetraceNames {
    record Name(UUID id, long time, String name) {}
    private final Path file;
    private final Map<UUID, List<Name>> names = new HashMap<>();
    private final ArrayList<Name> changes = new ArrayList<>();
    private List<Name> snapshot;
    private boolean writable;
    private boolean dirty;

    RetraceNames(Path directory) {
        file = directory.resolve("actors");
    }

    void open() {
        try {
            if (Files.exists(file)) {
                var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                if (lines.isEmpty() || !"1".equals(lines.getFirst())) throw new IOException("Invalid Name History");
                for (String line : lines.subList(1, lines.size())) {
                    String[] parts = line.split(" ", 3);
                    add(new Name(UUID.fromString(parts[0]), Long.parseLong(parts[1]), parts[2]));
                }
            }
            writable = true;
        } catch (IOException | RuntimeException error) {
            Log.error("Cannot Open Name History", error);
        }
        Path cache = Path.of("usercache.json");
        if (!Files.isRegularFile(cache)) return;
        try (var reader = Files.newBufferedReader(cache)) {
            for (var entry : JsonParser.parseReader(reader).getAsJsonArray()) {
                try {
                    var value = entry.getAsJsonObject();
                    UUID id = UUID.fromString(value.get("uuid").getAsString());
                    if (!names.containsKey(id)) add(new Name(id, 0, value.get("name").getAsString()));
                } catch (RuntimeException ignored) {}
            }
        } catch (IOException | RuntimeException error) {
            Log.error("Cannot Read Player Names", error);
        }
    }

    private synchronized void add(Name name) {
        if (name.name().isBlank() || name.name().length() > 64 || name.name().chars().anyMatch(Character::isISOControl)) return;
        names.computeIfAbsent(name.id(), ignored -> new ArrayList<>()).add(name);
        changes.add(name);
        snapshot = null;
    }

    synchronized List<Name> page(int offset) {
        if (offset >= changes.size()) return List.of();
        return List.copyOf(changes.subList(offset, Math.min(offset + 128, changes.size())));
    }

    void observe(UUID id, String name, long time) {
        List<Name> history = names.get(id);
        if (history == null || history.getLast().time() == 0 || !history.getLast().name().equals(name)) {
            add(new Name(id, time, name));
            dirty = true;
        }
        if (!writable || !dirty) return;
        StringBuilder out = new StringBuilder("1\n");
        for (Name entry : changes) if (entry.time() != 0) out.append(entry.id()).append(' ').append(entry.time()).append(' ').append(entry.name()).append('\n');
        try {
            AtomicFiles.writeRetryingReplace(file, out.toString().getBytes(StandardCharsets.UTF_8));
            dirty = false;
        } catch (IOException error) {
            Log.error("Cannot Save Name History", error);
        }
    }

    synchronized String current(UUID id) {
        var list = names.get(id);
        return list == null ? null : list.getLast().name();
    }

    private synchronized List<Name> snapshot() {
        if (snapshot == null) snapshot = List.copyOf(changes);
        return snapshot;
    }

    private record Fact(Digest content, int action, int cause, long actor) {}

    Predicate<Edit> filter(String text) {
        if (text.isBlank()) return null;
        String query = text.toLowerCase(Locale.ROOT).strip();
        var actors = new HashSet<UUID>();
        for (Name name : snapshot()) if (name.name().toLowerCase(Locale.ROOT).contains(query)) actors.add(name.id());
        boolean variable = query.indexOf(' ') >= 0 || query.chars().allMatch(c -> Character.isDigit(c) || "-+:.z".indexOf(c) >= 0);
        var known = new HashMap<Fact, Boolean>();
        return edit -> {
            Fact key = variable ? null : new Fact(edit.digest(), edit.action(), edit.cause(), edit.actor());
            Boolean hit = key == null ? null : known.get(key);
            if (hit != null) return hit;
            var change = RetraceHistory.change(edit);
            String location = variable ? change.x() + " " + change.y() + " " + change.z() + " " : "";
            String date = variable ? Instant.ofEpochMilli(change.time()).toString().replace('T', ' ') : "";
            String before = change.item() == null ? change.before() : TransferSlots.quantities(change.before());
            String value = before + " " + change.after() + " " + Retrace.actionName(change.action()) + " "
                + Retrace.causeName(change.cause()) + " " + location + (change.actorId() == null ? "" : change.actorId()) + " " + date
                + (change.item() == null ? "" : " " + change.item().identity() + " " + change.item().source() + " " + change.item().destination());
            boolean match = actors.contains(change.actorId()) || value.toLowerCase(Locale.ROOT).contains(query);
            if (key != null && known.size() < 512) known.put(key, match);
            return match;
        };
    }
}
