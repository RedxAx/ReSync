package restudio.resync.modules;

import restudio.resync.modules.PlayerRecordingStore.Metadata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class RecordingCatalog {
    record Retention(boolean automatic, boolean pinned, long protectedUntil, long expires, String incident, String state) {}
    record Row(Metadata item, Retention retention) {}
    record Delta(long revision, List<UUID> players, boolean reset, List<UUID> finalizing) {}
    private record Filter(UUID player, long since, String order, String text, String protection) {
        boolean matches(Row row) {
            Metadata item = row.item;
            Retention state = row.retention;
            if (player != null && !player.equals(item.playerId()) || !item.active() && item.startedAt() < since) return false;
            if (!text.isEmpty() && !item.name().toLowerCase(Locale.ROOT).contains(text) && !item.playerId().toString().contains(text)
                    && !state.incident.toLowerCase(Locale.ROOT).contains(text)) return false;
            return switch (protection) {
                case "All" -> true;
                case "Protected" -> state.pinned || state.protectedUntil > 0;
                case "Expiring" -> state.expires > 0;
                case "Automatic" -> state.automatic;
                case "Manual" -> !state.automatic;
                case "Incidents" -> !state.incident.isEmpty();
                case "Active" -> item.active();
                default -> throw new IllegalArgumentException("Invalid Recording Filter");
            };
        }
    }

    private static final class View {
        final Filter filter;
        final Comparator<Metadata> order;
        final List<Metadata> entries = new ArrayList<>();
        long size, ticks;

        View(Filter filter, Iterable<Row> items) {
            this.filter = filter;
            var newest = Comparator.comparingLong(Metadata::startedAt).reversed();
            Comparator<Metadata> sort = switch (filter.order) {
                case "newest" -> newest;
                case "oldest" -> newest.reversed();
                case "longest" -> Comparator.comparingInt(Metadata::durationTicks).reversed().thenComparing(newest);
                case "largest" -> Comparator.comparingLong(Metadata::bytes).reversed().thenComparing(newest);
                default -> throw new IllegalArgumentException("Invalid Recording Order");
            };
            order = Comparator.comparing(Metadata::active).reversed().thenComparing(sort).thenComparing(Metadata::id);
            for (Row row : items) if (filter.matches(row)) {
                entries.add(row.item);
                size += row.item.bytes();
                ticks += row.item.durationTicks();
            }
            entries.sort(order);
        }

        void update(Row previous, Row current) {
            if (previous != null && filter.matches(previous)) {
                entries.remove(Collections.binarySearch(entries, previous.item, order));
                size -= previous.item.bytes();
                ticks -= previous.item.durationTicks();
            }
            if (current != null && filter.matches(current)) {
                int index = Collections.binarySearch(entries, current.item, order);
                entries.add(-index - 1, current.item);
                size += current.item.bytes();
                ticks += current.item.durationTicks();
            }
        }
    }

    private final Map<UUID, Row> rows = new HashMap<>();
    private final Map<UUID, Map<UUID, Row>> players = new HashMap<>();
    private final LinkedHashMap<Filter, View> views = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashSet<UUID> dirty = new LinkedHashSet<>();
    private final Map<UUID, Metadata> active = new HashMap<>();
    private final LinkedHashSet<UUID> finalizing = new LinkedHashSet<>();
    private boolean reset;
    private long revision;

    void update(UUID id, Row current) {
        Row previous = current == null ? rows.remove(id) : rows.put(id, current);
        if (current == null ? previous == null : current.equals(previous)) return;
        UUID player = current == null ? previous.item.playerId() : current.item.playerId();
        if (current != null) players.computeIfAbsent(player, ignored -> new HashMap<>()).put(id, current);
        else {
            var owned = players.get(player);
            owned.remove(id);
            if (owned.isEmpty()) players.remove(player);
        }
        if (previous != null && previous.item.active()) active.remove(player, previous.item);
        if (current != null && current.item.active()) active.put(player, current.item);
        for (var view : views.values()) view.update(previous, current);
        synchronized (dirty) {
            if (current != null && "Finalizing".equals(current.retention.state)) finalizing.add(id);
            else finalizing.remove(id);
            revision++;
            if (dirty.size() < 64) dirty.add(player);
            else reset = true;
        }
    }

    Delta drain() {
        synchronized (dirty) {
            if (dirty.isEmpty() && !reset) return null;
            var delta = new Delta(revision, List.copyOf(dirty), reset, List.copyOf(finalizing));
            dirty.clear();
            reset = false;
            return delta;
        }
    }

    Iterable<Row> player(UUID player) { return players.getOrDefault(player, Map.of()).values(); }

    Map<String, Object> list(UUID player, int page, long since, String order, String search, String protection, boolean damaged) {
        String text = search == null ? "" : search.strip().toLowerCase(Locale.ROOT);
        if (text.length() > 128 || page < 0 || since < 0) throw new IllegalArgumentException("Invalid Recording Filter");
        Filter key = new Filter(player, since, order == null ? "newest" : order, text, protection == null ? "All" : protection);
        var view = views.computeIfAbsent(key, filter -> new View(filter, player == null ? rows.values() : player(player)));
        if (views.size() > 32) views.pollFirstEntry();
        var items = view.entries;
        int index = Math.min(page, Math.max(0, items.size() - 1) / 32);
        int start = index * 32, end = Math.min(items.size(), start + 32);
        var result = new LinkedHashMap<String, Object>();
        var retention = new LinkedHashMap<String, Retention>();
        for (Metadata item : items.subList(start, end)) retention.put(item.id().toString(), rows.get(item.id()).retention);
        result.put("coverageGaps", damaged);
        result.put("retention", retention);
        result.put("recordings", List.copyOf(items.subList(start, end)));
        result.put("page", index);
        result.put("more", end < items.size());
        result.put("total", items.size());
        result.put("totalBytes", view.size);
        result.put("totalTicks", view.ticks);
        result.put("catalogRevision", Long.toString(revision));
        if (player != null && active.containsKey(player)) result.put("activeRecording", active.get(player));
        return result;
    }
}
