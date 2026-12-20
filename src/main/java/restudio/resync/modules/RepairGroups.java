package restudio.resync.modules;

import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.RepairScope;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongFunction;
import java.util.function.Predicate;

import static restudio.resync.modules.RetraceActivity.UNKNOWN_CONTAINER;
import static restudio.resync.protocol.Retrace.BLOCK_CHANGE;
import static restudio.resync.protocol.Retrace.COVERAGE_GAP;
import static restudio.resync.protocol.Retrace.ITEM_TRANSFER;

final class RepairGroups {
    private record Point(int x, int y, int z) {
        Point(Change change) { this(change.x(), change.y(), change.z()); }
        Point section() { return new Point(x >> 4, y >> 4, z >> 4); }
    }

    private record Pair(long id, long tick, UUID actor) {}

    private final Map<Point, List<Change>> changes = new LinkedHashMap<>();
    private final Map<Pair, List<Point>> links = new HashMap<>();
    private final List<List<Change>> groups = new ArrayList<>();
    private final Map<Point, Batch> batches = new HashMap<>();
    private final HashSet<Point> sections = new HashSet<>();
    private final HashSet<Point> containers = new HashSet<>();
    private final Map<Long, Edit> restarts = new HashMap<>();
    private final HashSet<Long> repairs = new HashSet<>();
    private boolean unknownContainer, worldGap;
    private long bytes;
    private long last;
    private int selected;
    private int unsupported;
    private boolean inventory;
    private String reason = "";
    private String gaps = "";
    private String firstGap = "";

    private static final class Batch {
        final List<Change> entries = new ArrayList<>();
        int locations;
    }

    boolean excludeGap(Edit marker, boolean force) {
        if (marker.action() == UNKNOWN_CONTAINER) unknownContainer = true;
        else if (marker.action() != COVERAGE_GAP) return false;
        else if (marker.dimension().startsWith("\0")) {
            if (!force) return false;
            worldGap = true;
        } else {
            Point point = new Point(marker.x(), marker.y(), marker.z());
            if (marker.cause() == 0 && ((point.x | point.y | point.z) & 15) == 0) {
                if (!force && marker.transfer() == marker.seq() + 1) {
                    if (restarts.putIfAbsent(marker.seq(), marker) == null) bytes += 256;
                    return bytes <= 64L << 20;
                }
                if (sections.add(point.section())) bytes += 96;
            } else if (marker.cause() == 9 || marker.cause() == 10) {
                if (containers.add(point)) bytes += 96;
            } else return false;
        }
        if (firstGap.isEmpty()) firstGap = RetraceHistory.gapReason(marker);
        return bytes <= 64L << 20;
    }

    Predicate<Edit> filter(RepairScope scope, UUID authority, Predicate<Edit> text, LongFunction<UUID> mutation) {
        if (mutation == null && !scope.playersOnly()) return text;
        return edit -> {
            if (mutation != null && edit.action() == BLOCK_CHANGE && edit.cause() == 10) {
                UUID token = mutation.apply(edit.transfer());
                if (token != null && RetraceHistory.matches(edit, token)) {
                    repairs.add(edit.seq());
                    return true;
                }
            }
            return (!scope.playersOnly() || RetraceActivity.player(RetraceActivity.read(edit).site().actor(), authority))
                && (text == null || text.test(edit));
        };
    }

    boolean includesRepair(long sequence) { return repairs.contains(sequence); }

    void add(Change change) {
        if (change.sequence() <= last || change.coverage() != Coverage.COMPLETE) throw new IllegalArgumentException("Incomplete Or Repeated Evidence");
        last = change.sequence();
        bytes += 320L + 2L * (change.before().length() + change.after().length());
        if (change.item() != null) bytes += 2L * (change.item().components().length() + change.item().identity().length()
            + change.item().source().length() + change.item().destination().length());
        if (bytes > 64L << 20) throw new IllegalArgumentException("Evidence Exceeds 64 MiB. Narrow The Time Or Area");
        selected++;
        inventory |= change.action() == ITEM_TRANSFER;
        Point point = new Point(change);
        changes.computeIfAbsent(point, ignored -> new ArrayList<>()).add(change);
        if (change.action() == BLOCK_CHANGE && change.cause() != 10 && change.transfer() != 0) {
            links.computeIfAbsent(new Pair(change.transfer(), change.tick(), change.actorId()), ignored -> new ArrayList<>()).add(point);
        }
    }

    void partition(boolean force) {
        for (var marker : restarts.values()) {
            if (repairs.contains(marker.transfer())) repairs.add(marker.seq());
            else {
                sections.add(new Point(marker.x(), marker.y(), marker.z()).section());
                if (firstGap.isEmpty()) firstGap = RetraceHistory.gapReason(marker);
            }
        }
        restarts.clear();
        if (worldGap || !sections.isEmpty() || !containers.isEmpty() || unknownContainer) {
            var skipped = new ArrayList<String>();
            if (worldGap) skipped.add("World Capture Gap");
            if (!sections.isEmpty()) skipped.add(sections.size() + (sections.size() == 1 ? " Section" : " Sections") + " (16 × 16 × 16)");
            if (!containers.isEmpty()) skipped.add(containers.size() + (containers.size() == 1 ? " Container" : " Containers"));
            if (unknownContainer) skipped.add("All Item Transfers");
            gaps = (force ? "Incomplete History • Only Recorded Blocks Can Be Restored • " : "Excluded For Missing History • ") + String.join(" • ", skipped) + ". " + firstGap;
        }
        var adjacent = new HashMap<Point, List<Point>>();
        for (var pair : links.values()) {
            Point first = pair.getFirst();
            for (Point point : pair) {
                adjacent.computeIfAbsent(first, ignored -> new ArrayList<>()).add(point);
                adjacent.computeIfAbsent(point, ignored -> new ArrayList<>()).add(first);
            }
        }
        for (var entry : changes.entrySet()) {
            Point point = entry.getKey();
            for (Change change : entry.getValue()) {
                if (change.action() != BLOCK_CHANGE) continue;
                link(point, change.before(), adjacent);
                link(point, change.after(), adjacent);
            }
        }
        var seen = new HashSet<Point>();
        for (Point first : changes.keySet()) {
            if (!seen.add(first)) continue;
            var linked = new ArrayList<Point>();
            linked.add(first);
            var events = new ArrayList<Change>();
            for (int i = 0; i < linked.size(); i++) {
                Point point = linked.get(i);
                events.addAll(changes.get(point));
                for (Point next : adjacent.getOrDefault(point, List.of())) if (seen.add(next)) linked.add(next);
            }
            if (force && events.stream().anyMatch(RepairGroups::blockState)) {
                int count = events.size();
                events.removeIf(change -> !blockState(change));
                unsupported += count - events.size();
                if (events.size() != count && reason.isEmpty()) reason = "Separate Item Transfers And Appearance Edits Are Excluded";
            }
            String restriction = restriction(events, linked.size(), force);
            if (!restriction.isEmpty()) {
                unsupported += events.size();
                if (reason.isEmpty() && !restriction.equals("History Missing")) reason = restriction + " At " + first.x + ", " + first.y + ", " + first.z;
            } else if (linked.size() > 1 || events.getFirst().action() == ITEM_TRANSFER) {
                events.sort(Comparator.comparingLong(Change::sequence));
                groups.add(events);
            } else {
                Point section = first.section();
                Batch batch = batches.get(section);
                if (batch == null || batch.locations == RetraceRepairs.STEPS_PER_TICK) {
                    batch = new Batch();
                    batches.put(section, batch);
                    groups.add(batch.entries);
                }
                batch.entries.addAll(events);
                batch.locations++;
            }
        }
        changes.clear();
        links.clear();
        batches.clear();
    }

    private void link(Point point, String state, Map<Point, List<Point>> adjacent) {
        Point other;
        if (state.contains("half=upper")) other = new Point(point.x, point.y - 1, point.z);
        else if (state.contains("half=lower")) other = new Point(point.x, point.y + 1, point.z);
        else if (state.contains("part=head") || state.contains("part=foot") || state.contains("type=left") || state.contains("type=right")) {
            int dx = state.contains("facing=east") ? 1 : state.contains("facing=west") ? -1 : 0;
            int dz = state.contains("facing=south") ? 1 : state.contains("facing=north") ? -1 : 0;
            int sign = state.contains("part=head") || state.contains("type=right") ? -1 : 1;
            if (state.contains("part=")) other = new Point(point.x + dx * sign, point.y, point.z + dz * sign);
            else other = new Point(point.x - dz * sign, point.y, point.z + dx * sign);
        } else return;
        if (changes.containsKey(other)) {
            adjacent.computeIfAbsent(point, ignored -> new ArrayList<>()).add(other);
            adjacent.computeIfAbsent(other, ignored -> new ArrayList<>()).add(point);
        }
    }

    private String restriction(List<Change> events, int locations, boolean force) {
        if (locations > RetraceRepairs.STEPS_PER_TICK) return "Linked Structure Exceeds One Tick";
        for (Change change : events) {
            Point point = new Point(change);
            if ((!force || change.action() == ITEM_TRANSFER) && (sections.contains(point.section()) || containers.contains(point)
                    || (worldGap || unknownContainer) && change.action() == ITEM_TRANSFER)) return "History Missing";
            String reason = restriction(change, force, includesRepair(change.sequence()));
            if (!reason.isEmpty()) return reason;
            if (change.action() == ITEM_TRANSFER) {
                String peer = "player:" + change.actorId();
                if (events.size() != 1 || change.item() == null || change.cause() != 9 || change.transfer() == 0
                    || !change.before().startsWith("slots:") || !change.after().startsWith("slots:")
                    || !(peer.equals(change.item().source()) ^ peer.equals(change.item().destination()))) return "Unverified Transfer";
            } else if (change.cause() != 10 && change.transfer() != 0
                    && links.get(new Pair(change.transfer(), change.tick(), change.actorId())).size() < 2) {
                return "Select The Whole Structure";
            }
        }
        return "";
    }

    private static boolean blockState(Change change) {
        return change.action() == BLOCK_CHANGE && change.before().startsWith("minecraft:") && change.after().startsWith("minecraft:");
    }

    static String restriction(Change change, boolean force, boolean previous) {
        if (change.action() == ITEM_TRANSFER) return change.actorId() == null ? "Unknown Transfer Actor" : "";
        if (change.action() != BLOCK_CHANGE || !force && !previous && change.cause() == 10) return "Use Undo For Previous Repairs";
        if (!blockState(change)) return "Missing Block State";
        if (change.impact() != null && !change.impact().supported()) {
            String reason = change.impact().reason();
            if (!reason.equals("Custom Content Requires Its Provider") && !reason.equals("Unsupported Linked Placement")
                    && !(force && reason.equals("Drops Or Experience Are Not Accounted For"))) return reason;
        }
        if (!force && (change.cause() == 5 || change.cause() == 11)) return "Fluid Or Fire Can Spread Again";
        return "";
    }

    private static boolean paired(String state) {
        return state.contains("half=upper") || state.contains("half=lower") || state.contains("part=head") || state.contains("part=foot")
            || state.contains("type=left") || state.contains("type=right");
    }

    boolean split(int index) {
        var group = groups.get(index);
        if (group.size() < 2 || group.stream().anyMatch(change -> change.cause() != 10 && change.transfer() != 0 || paired(change.before()) || paired(change.after()))) return false;
        int split = group.size() / 2;
        Point point = new Point(group.get(split));
        while (split > 0 && point.equals(new Point(group.get(split - 1)))) split--;
        if (split == 0) {
            while (split < group.size() && point.equals(new Point(group.get(split)))) split++;
            if (split == group.size()) return false;
        }
        groups.set(index, group.subList(0, split));
        groups.add(group.subList(split, group.size()));
        return true;
    }

    List<List<Change>> groups() { return groups; }
    int selected() { return selected; }
    int unsupported() { return unsupported; }
    boolean inventory() { return inventory; }
    String reason() { return gaps.isEmpty() ? reason : reason.isEmpty() ? gaps : gaps + ". " + reason; }
}
