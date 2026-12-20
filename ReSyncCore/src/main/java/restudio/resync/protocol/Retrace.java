package restudio.resync.protocol;

import restudio.rescreen.rebit.ReBit;
import restudio.rescreen.rebit.References;
import restudio.resync.contract.canonical.CanonicalUuids;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class Retrace {
    public static final int VERSION = 1;
    public static final int SEARCH_VERSION = 1;
    public static final int MAX_SEARCH_TEXT = 256;
    public static final int MAX_BYTES = 128 * 1024;
    public static final int MAX_PART = 126 * 1024;
    public static final int MAX_ENTRIES = 512;
    public static final int MAX_BUCKETS = 4096;
    public static final int MAX_HEAT_CELLS = 65536;
    public static final int MAX_SURFACES = 64;
    public static final int LEGACY_SURFACES = 24;
    public static final int MAX_SURFACE_BYTES = 124 << 10;
    private static final int MAX_HEAT_COUNT = 1 << 22;
    private static final int TEXT = 8192;
    private static final int DIMENSION = 1024;

    public static final int BLOCK_CHANGE = 1;
    public static final int ITEM_TRANSFER = 2;
    public static final int COVERAGE_GAP = 3;
    public static final int FLUID = 5;
    public static final int FIRE = 11;
    public static final int HIDE_SPREAD = -2;

    private Retrace() {}

    public static String actionName(int action) {
        return switch (action) {
            case BLOCK_CHANGE -> "Block Change";
            case ITEM_TRANSFER -> "Item Transfer";
            case COVERAGE_GAP -> "Coverage Gap";
            default -> "Unknown Action";
        };
    }

    public static String causeName(int cause) {
        return switch (cause) {
            case HIDE_SPREAD -> "Hide Fluids And Fire";
            case 1 -> "Placement";
            case 2 -> "Break";
            case 3 -> "Physics";
            case 4 -> "Explosion";
            case FLUID -> "Fluid";
            case 6 -> "Growth";
            case 7 -> "Piston";
            case 8 -> "Entity";
            case 9 -> "Container";
            case 10 -> "Repair";
            case FIRE -> "Fire";
            default -> "Unknown";
        };
    }

    public enum Action { DISCOVER, INSPECT, TRANSFERS, COMPARE, SECTION, SURFACE, PREVIEW, EXECUTE, UNDO, REDO, RECEIPT, POLICY, MARK, EXPORT, RESTORE, GET_POLICY, PIN, CAPABILITIES, RESOLVE, ACTIVITY, HEATMAP, HEATMAP_FINE, PLAYER_ACTIVITY, PLAYER_HEATMAP, SURFACES,
        REPAIR_SELECTION, REPAIR_JOBS, REPAIR_JOB, REPAIR_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_PAUSE, REPAIR_RESUME, REPAIR_CANCEL, TIMELINE, PLAYER_TIMELINE, SURFACE_PATCH, SURFACE_SEEK, SECTIONS, TICKS, PLAYER_TICKS, REPAIR_FORCE_APPLY, SLICES, REPAIR_TIMELINE;

        public boolean search() {
            return switch (this) {
                case ACTIVITY, PLAYER_ACTIVITY, INSPECT, TRANSFERS, COMPARE, HEATMAP, HEATMAP_FINE, PLAYER_HEATMAP, TIMELINE, PLAYER_TIMELINE, TICKS, PLAYER_TICKS -> true;
                default -> false;
            };
        }

        public boolean readOnly() {
            return search() || switch (this) {
                case DISCOVER, CAPABILITIES, RESOLVE, SECTION, SURFACE, SURFACES, SURFACE_PATCH, SURFACE_SEEK, SECTIONS, SLICES -> true;
                default -> false;
            };
        }

        public boolean repairJob() { return switch (this) {
            case REPAIR_TIMELINE, REPAIR_SELECTION, REPAIR_JOBS, REPAIR_JOB, REPAIR_APPLY, REPAIR_FORCE_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_PAUSE, REPAIR_RESUME, REPAIR_CANCEL -> true;
            default -> false;
        }; }
    }
    public enum Status { OK, DENIED, UNSUPPORTED, INVALID, STALE, MISSING, BUSY, CONFLICT, FAILED }
    public enum Coverage { COMPLETE, EMPTY, UNSEEN, HIDDEN, STALE, GAP }

    public record Cut(UUID authority, long incarnation, String dimension, long tick, long sequence) {
        public Cut {
            require(authority != null && dimension != null && !dimension.isBlank() && tick >= 0 && sequence >= 0);
            References.check(dimension, DIMENSION);
        }

        public boolean sameWorld(Cut other) {
            return other != null && authority.equals(other.authority) && incarnation == other.incarnation && dimension.equals(other.dimension);
        }
    }

    public record Bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public Bounds { require(minX <= maxX && minY <= maxY && minZ <= maxZ); }

        public boolean contains(int x, int y, int z) {
            return minX <= x && x <= maxX && minY <= y && y <= maxY && minZ <= z && z <= maxZ;
        }
    }

    public sealed interface Params permits Read, Filter, Compare, Repair, Policy, Marker, Bundle, Pin, Heatmap, Surfaces, RepairScope, Seek {}
    public record Seek(Cut base, long first, long time) implements Params {}
    public record Read() implements Params {}
    public record SurfaceCell(int x, int z, long knownSequence) {
        public SurfaceCell {
            require(x >= Integer.MIN_VALUE >> 4 && x <= Integer.MAX_VALUE >> 4
                && z >= Integer.MIN_VALUE >> 4 && z <= Integer.MAX_VALUE >> 4 && knownSequence >= 0);
        }

        boolean within(Bounds bounds, long sequence) {
            return x >= bounds.minX >> 4 && x <= bounds.maxX >> 4 && z >= bounds.minZ >> 4 && z <= bounds.maxZ >> 4 && knownSequence <= sequence;
        }
    }

    public record Surfaces(List<SurfaceCell> cells) implements Params {
        public Surfaces {
            require(cells != null && !cells.isEmpty() && cells.size() <= MAX_SURFACES);
            cells = List.copyOf(cells);
            var coordinates = new HashSet<Long>();
            for (SurfaceCell cell : cells) require(coordinates.add((long) cell.x << 32 | cell.z & 0xffffffffL));
        }
    }
    public record Filter(long first, long from, long until, long actor, Integer action, Integer cause, Long transfer, UUID actorId) implements Params {
        public boolean hideSpread() { return cause != null && cause == HIDE_SPREAD; }
        public Filter {
            require(first >= 0 && from <= until);
            if (actorId != null) actor = CanonicalUuids.bits(actorId).xor();
        }
        public Filter(long first, long from, long until, long actor, Integer action, Integer cause, Long transfer) {
            this(first, from, until, actor, action, cause, transfer, null);
        }
    }
    public record Heatmap(Filter filter, int size) implements Params {
        public Heatmap {
            require(filter != null && (filter.actor == 0 || filter.actorId != null) && size > 0 && Integer.bitCount(size) == 1);
        }

        boolean fits(Bounds b, int limit) {
            long columns = (long) Math.floorDiv(b.maxX, size) - Math.floorDiv(b.minX, size) + 1;
            long rows = (long) Math.floorDiv(b.maxZ, size) - Math.floorDiv(b.minZ, size) + 1;
            return columns <= limit / rows;
        }
    }
    public record Compare(Cut other) implements Params {}
    public record RepairScope(Filter filter, List<Long> visible, boolean playersOnly, String text, boolean force) implements Params {
        public RepairScope(Filter filter, List<Long> visible, boolean playersOnly, String text) { this(filter, visible, playersOnly, text, false); }
        public RepairScope(Filter filter, List<Long> visible) { this(filter, visible, false, ""); }

        public boolean timeline() {
            return !force && visible.isEmpty() && text.isEmpty() && Integer.valueOf(BLOCK_CHANGE).equals(filter.action)
                && filter.actorId == null && filter.cause == null && filter.transfer == null && filter.until == Long.MAX_VALUE;
        }

        public RepairScope {
            require(text != null && text.length() <= MAX_SEARCH_TEXT);
            require(filter != null && (filter.actor == 0 || filter.actorId != null) && visible.size() <= MAX_ENTRIES);
            visible = List.copyOf(visible);
            require(new HashSet<>(visible).size() == visible.size() && visible.stream().allMatch(id -> id > 0 && id >= filter.first));
        }
    }

    public record Repair(UUID operation, long revision, UUID mutationId) implements Params {
        public Repair { require(operation != null && revision >= 0 && mutationId != null); }
    }
    public record Policy(boolean enabled, int radius, int seconds, long bytes, List<UUID> players, List<UUID> excluded,
                         boolean rolling, boolean deaths, boolean reports, boolean markers) implements Params {
        public Policy {
            require(radius >= 0 && seconds >= 0 && bytes >= 0 && players.size() <= MAX_ENTRIES && excluded.size() <= MAX_ENTRIES);
            players = List.copyOf(players);
            excluded = List.copyOf(excluded);
            require(new HashSet<>(players).size() == players.size() && new HashSet<>(excluded).size() == excluded.size());
        }
        public Policy(boolean enabled, int radius, int seconds, long bytes) {
            this(enabled, radius, seconds, bytes, List.of(), List.of(), false, false, false, false);
        }
    }
    public record Pin(UUID recording, long first, long last, boolean pinned) implements Params {
        public Pin { require(recording != null && first >= 0 && last >= first); }
    }
    public record Marker(UUID player, String label) implements Params {
        public Marker { require(player != null && label != null && !label.isBlank()); }
    }
    public record Bundle(UUID recording, int part, boolean last, byte[] bytes) implements Params {
        public Bundle {
            require(recording != null && part >= 0);
            bytes = copy(bytes);
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    public record Request(Action action, Cut cut, Bounds bounds, long after, int limit, Params params) {
        public Request selection() {
            return action == Action.REPAIR_TIMELINE ? new Request(Action.REPAIR_SELECTION, cut, bounds, after, limit, params) : this;
        }

        public Request {
            require(action != null && after >= 0 && limit > 0 && limit <= MAX_ENTRIES);
            require(action == Action.DISCOVER ? cut == null && bounds == null : cut != null && bounds != null);
            require(switch (action) {
                case DISCOVER, SECTION, SURFACE, GET_POLICY, CAPABILITIES, REPAIR_JOBS -> params instanceof Read;
                case SLICES -> params instanceof Surfaces batch && limit <= 16 && after < batch.cells.size()
                    && bounds.minY == bounds.maxY && bounds.minY >= -2048 && bounds.maxY < 2048
                    && batch.cells.stream().allMatch(cell -> cell.within(bounds, cut.sequence));
                case SECTIONS -> params instanceof Surfaces batch && limit <= 16 && after < batch.cells.size()
                    && (bounds.minY >> 4) == (bounds.maxY >> 4) && batch.cells.stream().allMatch(cell -> cell.within(bounds, cut.sequence));
                case SURFACES -> params instanceof Surfaces surfaces && limit <= MAX_SURFACES && after < surfaces.cells.size()
                    && surfaces.cells.stream().allMatch(cell -> cell.within(bounds, cut.sequence));
                case PIN -> params instanceof Pin;
                case INSPECT, TRANSFERS, PREVIEW, RESOLVE, ACTIVITY -> params instanceof Filter f && f.first <= cut.sequence;
                case TIMELINE, PLAYER_TIMELINE, TICKS, PLAYER_TICKS, PLAYER_ACTIVITY -> params instanceof Filter f && f.first <= cut.sequence && (f.actor == 0 || f.actorId != null);
                case HEATMAP, HEATMAP_FINE, PLAYER_HEATMAP -> params instanceof Heatmap h && h.filter.first <= cut.sequence
                    && h.fits(bounds, action == Action.HEATMAP ? MAX_BUCKETS : MAX_HEAT_CELLS);
                case SURFACE_SEEK -> params instanceof Seek s && (s.base == null || cut.sameWorld(s.base))
                    && s.first >= 0 && s.first <= cut.sequence && after == 0 && limit > 1 && limit <= MAX_SURFACES + 1
                    && bounds.minY == 0 && bounds.maxY == 0;
                case SURFACE_PATCH -> params instanceof Compare c && cut.sameWorld(c.other) && after == 0 && limit <= MAX_SURFACES
                    && bounds.minY == 0 && bounds.maxY == 0;
                case COMPARE -> params instanceof Compare c && cut.sameWorld(c.other);
                case REPAIR_TIMELINE -> params instanceof RepairScope scope && scope.timeline() && scope.filter.first <= cut.sequence && after == 0 && limit == 1;
                case REPAIR_SELECTION -> params instanceof RepairScope scope && scope.filter.first <= cut.sequence
                    && scope.visible.stream().allMatch(id -> id <= cut.sequence) && after == 0;
                case EXECUTE, UNDO, REDO, RECEIPT, REPAIR_JOB, REPAIR_APPLY, REPAIR_FORCE_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_PAUSE, REPAIR_RESUME, REPAIR_CANCEL -> params instanceof Repair;
                case POLICY -> params instanceof Policy;
                case MARK -> params instanceof Marker;
                case EXPORT -> params instanceof Bundle b && b.bytes.length == 0;
                case RESTORE -> params instanceof Bundle;
            });
        }
    }

    public sealed interface Entry permits Dimension, Change, Projection, Receipt, Part, Setting, Mark, Pinned, Capability, Density, DensityGrid, RepairJob, Interval, Ticks {
        long tick();
    }

    public record Dimension(Cut cut, long earliest, Bounds scope) implements Entry {
        public Dimension { require(cut != null && earliest >= 0 && earliest <= cut.sequence && scope != null); }
        @Override public long tick() { return cut.tick; }
    }

    public record Pinned(long tick, Pin pin) implements Entry {}
    public record Capability(long tick, Action action, boolean available, String detail) implements Entry {}
    public record Moment(long sequence, long time, int cause, int count) {
        public Moment { require(sequence > 0 && time >= 0 && count > 0); }
    }

    public record Ticks(long tick, List<Moment> moments) implements Entry {
        public Ticks {
            require(!moments.isEmpty() && moments.size() <= MAX_BUCKETS);
            moments = List.copyOf(moments);
        }
    }

    public record Interval(long tick, long from, long until, long blocks, long transfers, long repairs, boolean gap) implements Entry {
        public Interval {
            require(from >= 0 && until >= from && blocks >= 0 && transfers >= 0 && repairs >= 0 && repairs <= blocks + transfers);
            require(blocks > 0 || transfers > 0 || gap);
        }
    }

    public record Bucket(int x, int z, long count) {
        public Bucket { require(count > 0); }
    }
    public record Density(long tick, List<Bucket> buckets) implements Entry {
        public Density {
            require(buckets != null && !buckets.isEmpty() && buckets.size() <= MAX_BUCKETS);
            buckets = List.copyOf(buckets);
        }
    }
    public record DensityGrid(long tick, int x, int z, int width, int height, int[] counts) implements Entry {
        public DensityGrid {
            require(width > 0 && height > 0 && (long) width * height <= MAX_HEAT_CELLS && counts != null && counts.length == width * height);
            counts = counts.clone();
            long total = 0;
            for (int count : counts) {
                require(count >= 0);
                total += count;
            }
            require(total > 0 && total <= MAX_HEAT_COUNT);
        }

        public int count(int index) { return counts[index]; }
        @Override public int[] counts() { return counts.clone(); }
    }
    public record ItemTransfer(String source, int sourceSlot, String destination, int destinationSlot, String identity, String components, int amount) {
        public ItemTransfer { require(amount > 0 && !source.isBlank() && !destination.isBlank() && !identity.isBlank() && components != null); }
    }
    public record Impact(long group, long cost, boolean supported, String reason) {
        public Impact { require(cost >= 0 && reason != null); }
    }

    public record Change(long tick, long sequence, long time, int x, int y, int z, long actor, int action, int cause, long transfer,
                         String before, String after, String confidence, Coverage coverage, UUID actorId, ItemTransfer item, Impact impact) implements Entry {
        public Change(long tick, long sequence, long time, int x, int y, int z, long actor, int action, int cause, long transfer,
                      String before, String after, String confidence, Coverage coverage) {
            this(tick, sequence, time, x, y, z, actor, action, cause, transfer, before, after, confidence, coverage, null, null, null);
        }
        public Change { require(sequence >= 0 && coverage != null && before != null && after != null && confidence != null); }
    }

    public record Projection(long tick, long sequence, int x, int y, int z, Coverage coverage, int part, boolean last, byte[] bytes) implements Entry {
        public Projection {
            require(sequence >= 0 && coverage != null && part >= 0);
            bytes = copy(bytes);
            require(coverage == Coverage.COMPLETE || bytes.length == 0);
        }
        @Override public byte[] bytes() { return bytes.clone(); }
        public int size() { return bytes.length; }
    }
    public enum RepairState { SEARCHING, CHECKING, READY, RUNNING, PAUSED, COMPLETE, CANCELLED, FAILED, INTERRUPTED, PAUSING, CANCELLING }

    public record RepairJob(UUID operation, long revision, UUID mutationId, Request selection, Action action, RepairState state,
                            int selected, int eligible, int unsupported, int conflicts, int groups, int completed, int changed,
                            int undoable, int redoable, String detail) implements Entry {
        public RepairJob {
            require(operation != null && revision > 0 && mutationId != null && selection.action == Action.REPAIR_SELECTION
                && action.repairJob() && state != null && detail != null && selected >= 0 && eligible >= 0 && unsupported >= 0
                && conflicts >= 0 && groups >= 0 && completed >= 0 && completed <= groups && changed >= 0 && undoable >= 0 && redoable >= 0);
        }

        @Override public long tick() { return selection.cut.tick; }

        public boolean force() { return ((RepairScope) selection.params).force; }

        public boolean active() {
            return switch (state) {
                case SEARCHING, CHECKING, RUNNING, PAUSING, CANCELLING -> true;
                default -> false;
            };
        }
    }

    public record Receipt(long tick, UUID operation, long revision, UUID mutationId, int affected, int conflicts, boolean applied) implements Entry {
        public Receipt { require(operation != null && revision >= 0 && affected >= 0 && conflicts >= 0 && (!applied || mutationId != null)); }
    }
    public record Part(long tick, Bundle bundle) implements Entry {}
    public record Setting(long tick, Policy policy) implements Entry {}
    public record Mark(long tick, Marker marker) implements Entry {}

    public record Reply(Action action, Cut cut, Status status, Coverage coverage, long next, String message, List<Entry> entries) {
        public Reply {
            require(action != null && (cut == null) == (action == Action.DISCOVER) && status != null && coverage != null && next >= 0 && message != null);
            require(entries != null && entries.size() <= MAX_ENTRIES && (status == Status.OK || entries.isEmpty() && next == 0));
            entries = List.copyOf(entries);
            for (Entry entry : entries) {
                require(entry.tick() >= 0 && switch (action) {
                    case DISCOVER, RESOLVE -> entry instanceof Dimension;
                    case SURFACE_SEEK -> entry instanceof Dimension || entry instanceof Projection;
                    case INSPECT, TRANSFERS, COMPARE, ACTIVITY -> entry instanceof Change;
                    case PLAYER_ACTIVITY -> entry instanceof Change c && c.actorId != null && !c.actorId.equals(cut.authority)
                        && c.coverage == Coverage.COMPLETE && (c.action == BLOCK_CHANGE || c.action == ITEM_TRANSFER);
                    case HEATMAP -> entries.size() == 1 && entry instanceof Density;
                    case TIMELINE, PLAYER_TIMELINE -> entry instanceof Interval;
                    case TICKS, PLAYER_TICKS -> entries.size() == 1 && entry instanceof Ticks;
                    case HEATMAP_FINE, PLAYER_HEATMAP -> entries.size() == 1 && entry instanceof DensityGrid;
                    case SECTION, SURFACE, SURFACES, SURFACE_PATCH, SECTIONS, SLICES -> entry instanceof Projection;
                    case PREVIEW -> entry instanceof Receipt || entry instanceof Change;
                    case REPAIR_TIMELINE, REPAIR_SELECTION, REPAIR_JOBS, REPAIR_JOB, REPAIR_APPLY, REPAIR_FORCE_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_PAUSE, REPAIR_RESUME, REPAIR_CANCEL -> entry instanceof RepairJob;
                    case EXECUTE, UNDO, REDO, RECEIPT -> entry instanceof Receipt;
                    case POLICY, GET_POLICY -> entry instanceof Setting;
                    case PIN -> entry instanceof Pinned;
                    case CAPABILITIES -> entry instanceof Capability;
                    case MARK -> entry instanceof Mark;
                    case EXPORT, RESTORE -> entry instanceof Part;
                });
            }
        }

        public Reply checked(Request request) {
            require(action == request.action && Objects.equals(cut, request.cut) && entries.size() <= request.limit);
            require(next == 0 || next > request.after);
            if ((action == Action.SURFACES || action == Action.SECTIONS || action == Action.SLICES) && status == Status.OK) {
                checkedSurfaces(request, (Surfaces) request.params);
                return this;
            }
            if ((action == Action.SURFACE_PATCH || action == Action.SURFACE_SEEK) && status == Status.OK) {
                int start = action == Action.SURFACE_SEEK ? 1 : 0;
                require(next == 0 && (coverage == Coverage.COMPLETE || coverage == Coverage.GAP && entries.size() == start));
                if (start == 1) require(!entries.isEmpty() && entries.getFirst() instanceof Dimension);
                Cut target = start == 0 ? cut : ((Dimension) entries.getFirst()).cut;
                var positions = new HashSet<Long>();
                int bytes = 0;
                for (int i = start; i < entries.size(); i++) {
                    require(entries.get(i) instanceof Projection);
                    var p = (Projection) entries.get(i);
                    require(p.tick <= target.tick && p.sequence <= target.sequence);
                    require(p.y == 0 && p.part == 0 && p.last && positions.add((long) p.x << 32 | p.z & 0xffffffffL));
                    if (p.coverage == Coverage.COMPLETE) require(p.sequence > 0 && p.size() > 0);
                    else require((p.coverage == Coverage.GAP || p.coverage == Coverage.UNSEEN) && p.tick == 0 && p.sequence == 0);
                    bytes += p.size();
                }
                require(bytes <= MAX_SURFACE_BYTES);
            }
            long activityAfter = request.after;
            if (action == Action.ACTIVITY || action == Action.PLAYER_ACTIVITY || action == Action.HEATMAP
                    || action == Action.HEATMAP_FINE || action == Action.PLAYER_HEATMAP || action == Action.TIMELINE || action == Action.PLAYER_TIMELINE || action == Action.TICKS || action == Action.PLAYER_TICKS)
                require(next <= cut.sequence);
            long previousTime = -1;
            long remainingEvents = cut == null ? 0 : (next == 0 ? cut.sequence : next) - request.after;
            for (Entry entry : entries) {
                if (entry instanceof Dimension d && (action == Action.RESOLVE || action == Action.SURFACE_SEEK)) {
                    require(cut.sameWorld(d.cut) && d.cut.sequence <= cut.sequence && d.cut.tick <= cut.tick);
                } else if (entry instanceof Change c) {
                    require(request.bounds.contains(c.x, c.y, c.z));
                    long last = request.params instanceof Compare other ? Math.max(cut.sequence, other.other.sequence) : cut.sequence;
                    require(c.sequence <= last);
                    if (request.params instanceof Filter f && f.actorId != null) require(f.actorId.equals(c.actorId));
                    if (action == Action.ACTIVITY || action == Action.PLAYER_ACTIVITY) {
                        Filter filter = (Filter) request.params;
                        require(c.sequence > 0 && c.sequence >= filter.first && c.tick <= cut.tick && c.time >= filter.from && c.time <= filter.until);
                        require((filter.actor == 0 || c.actor == filter.actor) && (filter.action == null || c.action == filter.action)
                            && (filter.cause == null || filter.hideSpread() || c.cause == filter.cause) && (filter.transfer == null || c.transfer == filter.transfer));
                        long distance = cut.sequence - c.sequence;
                        require(distance >= activityAfter && (next == 0 || next > distance));
                        activityAfter = distance + 1;
                    }
                } else if (entry instanceof Ticks page) {
                    require(page.tick == cut.tick);
                    Filter filter = (Filter) request.params;
                    for (Moment point : page.moments) {
                        long distance = cut.sequence - point.sequence;
                        require(point.time >= filter.from && point.time <= filter.until && point.sequence >= filter.first);
                        require(distance >= activityAfter && (next == 0 || distance < next) && point.count <= remainingEvents);
                        activityAfter = distance + 1;
                        remainingEvents -= point.count;
                    }
                } else if (entry instanceof Interval interval) {
                    require(interval.tick == cut.tick && interval.from > previousTime && interval.blocks <= remainingEvents
                        && interval.transfers <= remainingEvents - interval.blocks);
                    previousTime = interval.until;
                    remainingEvents -= interval.blocks + interval.transfers;
                } else if (entry instanceof Density density && request.params instanceof Heatmap heatmap) {
                    require(density.tick == cut.tick);
                    Bounds b = request.bounds;
                    int size = heatmap.size;
                    int minX = Math.floorDiv(b.minX, size) * size, maxX = Math.floorDiv(b.maxX, size) * size;
                    int minZ = Math.floorDiv(b.minZ, size) * size, maxZ = Math.floorDiv(b.maxZ, size) * size;
                    long remaining = (next == 0 ? cut.sequence : next) - request.after;
                    Bucket previous = null;
                    for (Bucket bucket : density.buckets) {
                        require(bucket.x >= minX && bucket.x <= maxX && bucket.x % size == 0
                            && bucket.z >= minZ && bucket.z <= maxZ && bucket.z % size == 0 && bucket.count <= remaining);
                        require(previous == null || previous.x < bucket.x || previous.x == bucket.x && previous.z < bucket.z);
                        remaining -= bucket.count;
                        previous = bucket;
                    }
                } else if (entry instanceof DensityGrid grid && request.params instanceof Heatmap heatmap) {
                    Bounds b = request.bounds;
                    int size = heatmap.size;
                    int minX = Math.floorDiv(b.minX, size), minZ = Math.floorDiv(b.minZ, size);
                    require(grid.tick == cut.tick && grid.x == minX * size && grid.z == minZ * size
                        && grid.width == Math.floorDiv(b.maxX, size) - minX + 1 && grid.height == Math.floorDiv(b.maxZ, size) - minZ + 1);
                    long remaining = (next == 0 ? cut.sequence : next) - request.after;
                    for (int count : grid.counts) remaining -= count;
                    require(remaining >= 0);
                } else if (entry instanceof Projection p) {
                    Bounds b = request.bounds;
                    require(p.tick <= cut.tick && p.sequence <= cut.sequence && p.x >= b.minX >> 4 && p.x <= b.maxX >> 4
                        && p.z >= b.minZ >> 4 && p.z <= b.maxZ >> 4 && (action == Action.SURFACE ? p.y == 0 : p.y >= b.minY >> 4 && p.y <= b.maxY >> 4));
                } else if (entry instanceof RepairJob job) {
                    require(cut.sameWorld(job.selection.cut));
                    if (action == Action.REPAIR_SELECTION || action == Action.REPAIR_TIMELINE) require(request.selection().equals(job.selection));
                    if (request.params instanceof Repair repair) require(repair.operation.equals(job.operation)
                        && request.cut.equals(job.selection.cut) && request.bounds.equals(job.selection.bounds));
                } else if (entry instanceof Receipt r && request.params instanceof Repair repair) {
                    require(r.operation.equals(repair.operation) && repair.mutationId.equals(r.mutationId));
                } else if (entry instanceof Part p && request.params instanceof Bundle bundle) {
                    require(p.bundle.recording.equals(bundle.recording) && p.bundle.part == bundle.part);
                }
            }
            return this;
        }

        private void checkedSurfaces(Request request, Surfaces surfaces) {
            require(coverage == Coverage.COMPLETE && !entries.isEmpty() && message.isEmpty());
            int position = (int) request.after, total = 0;
            for (Entry entry : entries) {
                Projection p = (Projection) entry;
                require(position < surfaces.cells.size());
                SurfaceCell cell = surfaces.cells.get(position++);
                require(p.x == cell.x && p.y == (action == Action.SECTIONS ? request.bounds.minY >> 4 : 0) && p.z == cell.z && p.part == 0 && p.tick <= cut.tick && p.sequence <= cut.sequence);
                if (p.coverage == Coverage.COMPLETE) {
                    require(p.sequence > 0);
                    if (p.size() == 0) require(p.last == (p.sequence == cell.knownSequence));
                    else require(p.last && p.sequence != cell.knownSequence);
                } else {
                    require((p.coverage == Coverage.GAP || p.coverage == Coverage.UNSEEN) && p.tick == 0 && p.sequence == 0 && p.last);
                }
                total += p.size();
            }
            require(total <= MAX_SURFACE_BYTES && next == (position == surfaces.cells.size() ? 0 : position));
        }
    }

    public static Reply refuse(Request request, Status status, String message) {
        require(status != Status.OK);
        return new Reply(request.action, request.cut, status, status == Status.DENIED ? Coverage.HIDDEN : Coverage.GAP, 0, message, List.of());
    }

    private static byte[] copy(byte[] bytes) {
        require(bytes != null && bytes.length <= MAX_PART);
        return bytes.clone();
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Retrace Page");
    }

    public static String encode(Request request) {
        Output out = new Output(false, request.action, request.cut);
        if (request.bounds != null) out.bounds(request.bounds);
        out.number(request.after);
        out.number(request.limit);
        out.params(request.params);
        return out.finish();
    }

    public static Request decodeRequest(String data) {
        Input in = new Input(data, false);
        Action action = in.action();
        Cut cut = action == Action.DISCOVER ? null : in.cut();
        Bounds bounds = cut == null ? null : in.bounds();
        long after = in.number();
        int limit = in.size(MAX_ENTRIES);
        Params params = switch (action) {
            case DISCOVER, SECTION, SURFACE, GET_POLICY, CAPABILITIES, REPAIR_JOBS -> new Read();
            case SURFACES, SECTIONS, SLICES -> in.surfaces();
            case INSPECT, TRANSFERS, PREVIEW, RESOLVE, ACTIVITY, PLAYER_ACTIVITY, TIMELINE, PLAYER_TIMELINE, TICKS, PLAYER_TICKS -> in.filter();
            case HEATMAP, HEATMAP_FINE, PLAYER_HEATMAP -> new Heatmap(in.filter(), in.count());
            case COMPARE, SURFACE_PATCH -> new Compare(in.cut());
            case SURFACE_SEEK -> new Seek(in.flag() ? in.cut() : null, in.number(), in.signed());
            case REPAIR_SELECTION, REPAIR_TIMELINE -> in.repairScope();
            case EXECUTE, UNDO, REDO, RECEIPT, REPAIR_JOB, REPAIR_APPLY, REPAIR_FORCE_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_PAUSE, REPAIR_RESUME, REPAIR_CANCEL -> new Repair(in.id(), in.number(), in.id());
            case POLICY -> in.policy();
            case PIN -> in.pin();
            case MARK -> in.marker();
            case EXPORT, RESTORE -> in.bundle();
        };
        in.end();
        return new Request(action, cut, bounds, after, limit, params);
    }

    public static String encode(Reply reply) {
        Output out = new Output(true, reply.action, reply.cut);
        out.number(reply.status.ordinal());
        out.number(reply.coverage.ordinal());
        out.number(reply.next);
        out.text(reply.message);
        out.number(reply.entries.size());
        for (Entry entry : reply.entries) out.entry(entry);
        return out.finish();
    }

    public static Reply decodeReply(String data) {
        Input in = new Input(data, true);
        Action action = in.action();
        Cut cut = action == Action.DISCOVER ? null : in.cut();
        Status status = in.value(Status.values());
        Coverage coverage = in.value(Coverage.values());
        long next = in.number();
        String message = in.text();
        int count = in.size(MAX_ENTRIES);
        List<Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) entries.add(in.entry());
        in.end();
        return new Reply(action, cut, status, coverage, next, message, entries);
    }

    private static final class Output {
        private final ReBit.Writer out = new ReBit.Writer(MAX_BYTES);

        Output(boolean reply, Action action, Cut cut) {
            number(VERSION);
            flag(reply);
            number(action.ordinal());
            if (cut != null) cut(cut);
        }

        String finish() { return Base64.getEncoder().encodeToString(out.toByteArray()); }
        void number(long n) { out.number(n); }
        void signed(long n) { out.signed(n); }
        void flag(boolean value) { out.octet(value ? 1 : 0); }
        void id(UUID value) {
            var bits = CanonicalUuids.bits(value);
            out.fixed64(bits.most());
            out.fixed64(bits.least());
        }
        void ids(List<UUID> values) {
            number(values.size());
            for (UUID value : values) id(value);
        }
        void bytes(byte[] value) {
            number(value.length);
            out.bytes(value);
        }
        void text(String value) {
            if (!value.isEmpty()) References.check(value, TEXT);
            bytes(value.getBytes(StandardCharsets.UTF_8));
        }
        void cut(Cut c) {
            id(c.authority);
            signed(c.incarnation);
            text(c.dimension);
            number(c.tick);
            number(c.sequence);
        }
        void bounds(Bounds b) {
            signed(b.minX); signed(b.minY); signed(b.minZ);
            signed(b.maxX); signed(b.maxY); signed(b.maxZ);
        }
        void params(Params params) {
            switch (params) {
                case Read ignored -> {}
                case Filter f -> {
                    number(f.first); signed(f.from); signed(f.until); signed(f.actor);
                    flag(f.action != null);
                    if (f.action != null) signed(f.action);
                    flag(f.cause != null);
                    if (f.cause != null) signed(f.cause);
                    flag(f.transfer != null);
                    if (f.transfer != null) signed(f.transfer);
                    flag(f.actorId != null);
                    if (f.actorId != null) id(f.actorId);
                }
                case Compare c -> cut(c.other);
                case RepairScope scope -> {
                    params(scope.filter);
                    number(scope.visible.size());
                    for (long sequence : scope.visible) number(sequence);
                    number((scope.playersOnly ? 1 : 0) | (scope.force ? 2 : 0)); text(scope.text);
                }
                case Repair r -> { id(r.operation); number(r.revision); id(r.mutationId); }
                case Policy p -> {
                    flag(p.enabled); number(p.radius); number(p.seconds); number(p.bytes);
                    ids(p.players); ids(p.excluded);
                    flag(p.rolling); flag(p.deaths); flag(p.reports); flag(p.markers);
                }
                case Marker m -> { id(m.player); text(m.label); }
                case Bundle b -> { id(b.recording); number(b.part); flag(b.last); bytes(b.bytes); }
                case Pin p -> { id(p.recording); number(p.first); number(p.last); flag(p.pinned); }
                case Heatmap h -> { params(h.filter); number(h.size); }
                case Seek s -> { flag(s.base != null); if (s.base != null) cut(s.base); number(s.first); signed(s.time); }
                case Surfaces s -> {
                    number(s.cells.size());
                    for (SurfaceCell cell : s.cells) {
                        signed(cell.x); signed(cell.z); number(cell.knownSequence);
                    }
                }
            }
        }
        void entry(Entry entry) {
            switch (entry) {
                case Dimension d -> { number(0); cut(d.cut); number(d.earliest); bounds(d.scope); }
                case Change c -> {
                    number(1); number(c.tick); number(c.sequence); signed(c.time);
                    signed(c.x); signed(c.y); signed(c.z); signed(c.actor); signed(c.action); signed(c.cause); signed(c.transfer);
                    text(c.before); text(c.after); text(c.confidence); number(c.coverage.ordinal());
                    flag(c.actorId != null);
                    if (c.actorId != null) id(c.actorId);
                    flag(c.item != null);
                    if (c.item != null) {
                        text(c.item.source); signed(c.item.sourceSlot); text(c.item.destination); signed(c.item.destinationSlot);
                        text(c.item.identity); text(c.item.components); number(c.item.amount);
                    }
                    flag(c.impact != null);
                    if (c.impact != null) {
                        signed(c.impact.group); number(c.impact.cost); flag(c.impact.supported); text(c.impact.reason);
                    }
                }
                case Projection p -> {
                    number(2); number(p.tick); number(p.sequence);
                    signed(p.x); signed(p.y); signed(p.z); number(p.coverage.ordinal()); number(p.part); flag(p.last); bytes(p.bytes);
                }
                case RepairJob job -> {
                    number(11);
                    id(job.operation); number(job.revision); id(job.mutationId);
                    cut(job.selection.cut); bounds(job.selection.bounds); number(job.selection.limit); params(job.selection.params);
                    number(job.action.ordinal()); number(job.state.ordinal()); number(job.selected); number(job.eligible);
                    number(job.unsupported); number(job.conflicts); number(job.groups); number(job.completed); number(job.changed);
                    number(job.undoable); number(job.redoable); text(job.detail);
                }
                case Receipt r -> {
                    number(3); number(r.tick); id(r.operation); number(r.revision); flag(r.mutationId != null);
                    if (r.mutationId != null) id(r.mutationId);
                    number(r.affected); number(r.conflicts); flag(r.applied);
                }
                case Part p -> { number(4); number(p.tick); params(p.bundle); }
                case Setting s -> { number(5); number(s.tick); params(s.policy); }
                case Mark m -> { number(6); number(m.tick); params(m.marker); }
                case Pinned p -> { number(7); number(p.tick); params(p.pin); }
                case Capability c -> { number(8); number(c.tick); number(c.action.ordinal()); flag(c.available); text(c.detail); }
                case Density d -> {
                    number(9);
                    number(d.tick);
                    number(d.buckets.size());
                    for (Bucket b : d.buckets) {
                        signed(b.x); signed(b.z); number(b.count);
                    }
                }
                case Ticks page -> {
                    number(13); number(page.tick); number(page.moments.size());
                    long sequence = 0, time = 0;
                    for (Moment point : page.moments) {
                        number(sequence == 0 ? point.sequence : sequence - point.sequence);
                        signed(point.time - time); signed(point.cause); number(point.count);
                        sequence = point.sequence;
                        time = point.time;
                    }
                }
                case Interval interval -> {
                    number(12); number(interval.tick); number(interval.from); number(interval.until);
                    number(interval.blocks); number(interval.transfers); number(interval.repairs); flag(interval.gap);
                }
                case DensityGrid grid -> {
                    number(10);
                    number(grid.tick); signed(grid.x); signed(grid.z); number(grid.width); number(grid.height);
                    density(grid.counts);
                }
            }
        }

        void density(int[] counts) {
            int present = 0;
            for (int count : counts) if (count != 0) present++;
            number(present);
            int length = (counts.length + 7) / 8;
            if (present * 2 < length) {
                int previous = -1;
                for (int i = 0; i < counts.length; i++) {
                    if (counts[i] == 0) continue;
                    number(i - previous);
                    number(counts[i]);
                    previous = i;
                }
            } else {
                byte[] bitmap = new byte[length];
                for (int i = 0; i < counts.length; i++) if (counts[i] != 0) bitmap[i >>> 3] |= (byte) (1 << (i & 7));
                out.bytes(bitmap);
                for (int count : counts) if (count != 0) number(count);
            }
        }
    }

    private static final class Input {
        private final ReBit.Reader in;

        Input(String data, boolean reply) {
            require(data != null && data.length() <= (MAX_BYTES + 2) / 3 * 4);
            in = new ReBit.Reader(Base64.getDecoder().decode(data), MAX_BYTES);
            require(number() == VERSION && flag() == reply);
        }
        void end() { require(in.remaining() == 0); }
        long number() { return in.number(); }
        long signed() { return in.signed(); }
        int size(int max) { return in.size(max); }
        int count() { return size(Integer.MAX_VALUE); }
        int integer() {
            long n = signed();
            require((int) n == n);
            return (int) n;
        }
        boolean flag() { return size(1) == 1; }
        UUID id() { return CanonicalUuids.fromBits(in.fixed64(), in.fixed64()); }
        List<UUID> ids() {
            int n = size(MAX_ENTRIES);
            List<UUID> result = new ArrayList<>(n);
            for (int i = 0; i < n; i++) result.add(id());
            return result;
        }
        <T> T value(T[] values) { return values[size(values.length - 1)]; }
        Action action() { return value(Action.values()); }
        byte[] bytes() { return in.bytes(size(MAX_PART)); }
        String text() {
            byte[] data = in.bytes(size(TEXT));
            String value = new String(data, StandardCharsets.UTF_8);
            require(Arrays.equals(data, value.getBytes(StandardCharsets.UTF_8)));
            return value;
        }
        Cut cut() { return new Cut(id(), signed(), text(), number(), number()); }
        Bounds bounds() { return new Bounds(integer(), integer(), integer(), integer(), integer(), integer()); }
        Policy policy() { return new Policy(flag(), count(), count(), number(), ids(), ids(), flag(), flag(), flag(), flag()); }
        Marker marker() { return new Marker(id(), text()); }
        Bundle bundle() { return new Bundle(id(), count(), flag(), bytes()); }
        Pin pin() { return new Pin(id(), number(), number(), flag()); }
        Surfaces surfaces() {
            int size = size(MAX_SURFACES);
            var cells = new ArrayList<SurfaceCell>(size);
            for (int i = 0; i < size; i++) cells.add(new SurfaceCell(integer(), integer(), number()));
            return new Surfaces(cells);
        }
        RepairScope repairScope() {
            Filter filter = filter();
            List<Long> visible = new ArrayList<>();
            for (int n = size(MAX_ENTRIES); n > 0; n--) visible.add(number());
            int flags = size(3);
            return new RepairScope(filter, visible, (flags & 1) != 0, text(), (flags & 2) != 0);
        }
        Filter filter() {
            return new Filter(number(), signed(), signed(), signed(), flag() ? integer() : null, flag() ? integer() : null,
                flag() ? signed() : null, flag() ? id() : null);
        }
        Density density() {
            long tick = number();
            int count = size(MAX_BUCKETS);
            List<Bucket> buckets = new ArrayList<>(count);
            for (int i = 0; i < count; i++) buckets.add(new Bucket(integer(), integer(), number()));
            return new Density(tick, buckets);
        }
        DensityGrid densityGrid() {
            long tick = number();
            int x = integer(), z = integer(), width = size(MAX_HEAT_CELLS), height = size(MAX_HEAT_CELLS);
            require(width > 0 && height > 0 && (long) width * height <= MAX_HEAT_CELLS);
            int[] counts = new int[width * height];
            int present = size(counts.length);
            int length = (counts.length + 7) / 8;
            if (present * 2 < length) {
                int index = -1;
                for (int i = 0; i < present; i++) {
                    int delta = size(counts.length);
                    index += delta;
                    require(delta > 0 && index < counts.length);
                    counts[index] = heatCount();
                }
            } else {
                byte[] bitmap = in.bytes(length);
                int bits = 0;
                for (int i = 0; i < length * 8; i++) {
                    if ((bitmap[i >>> 3] & 1 << (i & 7)) == 0) continue;
                    require(i < counts.length && ++bits <= present);
                    counts[i] = heatCount();
                }
                require(bits == present);
            }
            return new DensityGrid(tick, x, z, width, height, counts);
        }

        int heatCount() {
            int count = size(MAX_HEAT_COUNT);
            require(count > 0);
            return count;
        }
        Ticks ticks() {
            long tick = number(), sequence = 0, time = 0;
            int size = size(MAX_BUCKETS);
            var moments = new ArrayList<Moment>(size);
            for (int i = 0; i < size; i++) {
                sequence = i == 0 ? number() : sequence - number();
                time = Math.addExact(time, signed());
                moments.add(new Moment(sequence, time, integer(), count()));
            }
            return new Ticks(tick, moments);
        }

        Entry entry() {
            return switch (in.next()) {
                case 0 -> new Dimension(cut(), number(), bounds());
                case 1 -> new Change(number(), number(), signed(), integer(), integer(), integer(), signed(), integer(), integer(), signed(),
                    text(), text(), text(), value(Coverage.values()), flag() ? id() : null,
                    flag() ? new ItemTransfer(text(), integer(), text(), integer(), text(), text(), count()) : null,
                    flag() ? new Impact(signed(), number(), flag(), text()) : null);
                case 2 -> new Projection(number(), number(), integer(), integer(), integer(), value(Coverage.values()), count(), flag(), bytes());
                case 3 -> new Receipt(number(), id(), number(), flag() ? id() : null, count(), count(), flag());
                case 4 -> new Part(number(), bundle());
                case 5 -> new Setting(number(), policy());
                case 6 -> new Mark(number(), marker());
                case 7 -> new Pinned(number(), pin());
                case 8 -> new Capability(number(), action(), flag(), text());
                case 9 -> density();
                case 10 -> densityGrid();
                case 13 -> ticks();
                case 12 -> new Interval(number(), number(), number(), number(), number(), number(), flag());
                case 11 -> new RepairJob(id(), number(), id(), new Request(Action.REPAIR_SELECTION, cut(), bounds(), 0, size(MAX_ENTRIES), repairScope()),
                    action(), value(RepairState.values()), count(), count(), count(), count(), count(), count(), count(), count(), count(), text());
                default -> throw new IllegalArgumentException("Invalid Retrace Entry");
            };
        }
    }
}
