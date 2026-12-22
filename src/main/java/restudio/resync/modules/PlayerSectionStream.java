package restudio.resync.modules;

import restudio.resync.modules.PlayerPreviewScene.Position;
import restudio.resync.modules.TerrainRevision.Section;
import restudio.resync.protocol.PlayerSceneView;
import restudio.resync.protocol.PlayerSections;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class PlayerSectionStream {
    private static final int RANGE = 24;
    private static final int BUDGET = 48 * 1024;
    private final Map<Position, Section> sent = new HashMap<>();
    private final Map<Position, Section> desired = new HashMap<>();
    private final List<Position> pending = new ArrayList<>();
    private List<TerrainRevision> columns = List.of();
    private List<Position> open = List.of();
    private List<PlayerSections.Position> lids = List.of();
    private int bottom, top, reach, sequence;
    private boolean sky;
    private long loaded;

    long loaded() { return loaded; }
    boolean pending() { return !pending.isEmpty(); }

    String update(RecordedScene.Input input, List<TerrainRevision> revisions, double range) {
        int x = (int) Math.floorDiv(input.x(), PlayerSceneView.SCALE);
        int y = (int) Math.floorDiv(input.y(), PlayerSceneView.SCALE);
        int z = (int) Math.floorDiv(input.z(), PlayerSceneView.SCALE);
        int low = y - RANGE >> 4, high = y + RANGE >> 4;
        int distance = (int) Math.round(range * PlayerSceneView.SCALE);
        boolean window = revisions != null || bottom != low || top != high;
        boolean metadata = sequence == 0 || distance != reach || input.sky() != sky || !open.equals(input.open());
        if (!window && !metadata && pending.isEmpty()) return null;

        if (window) {
            if (revisions != null) columns = revisions;
            bottom = low;
            top = high;
            loaded = 0;
            desired.clear();
            pending.clear();
            for (var column : columns) {
                int cx = column.x(), cz = column.z();
                loaded |= 1L << ((cx & 7) * 8 + (cz & 7));
                int base = column.minY() >> 4;
                var sections = column.center().sections();
                for (int sy = Math.max(base, bottom); sy <= top && sy - base < sections.length; sy++) {
                    var key = new Position(cx, sy, cz);
                    Section next = sections[sy - base];
                    desired.put(key, next);
                    Section old = sent.get(key);
                    if (old == next) continue;
                    if (old != null && old.same(next, -1, false)) sent.put(key, next);
                    else pending.add(key);
                }
            }
            pending.sort(Comparator.comparingInt(pos -> -distanceTo(pos, x, y, z)));
        }
        sky = input.sky();
        reach = distance;
        if (window || metadata) {
            open = input.open();
            if (open.isEmpty()) lids = List.of();
            else {
                var visible = new ArrayList<PlayerSections.Position>();
                for (var p : open) {
                    if (desired.containsKey(new Position(p.x() >> 4, p.y() >> 4, p.z() >> 4)))
                        visible.add(new PlayerSections.Position(p.x(), p.y(), p.z()));
                }
                metadata |= !lids.equals(visible);
                lids = visible;
            }
        }
        if (!metadata && pending.isEmpty() && desired.size() == sent.size()) return null;
        var writer = new PlayerSections.Writer(sequence++, sky, reach, lids);
        if (window) {
            var iterator = sent.keySet().iterator();
            while (iterator.hasNext()) {
                var pos = iterator.next();
                if (desired.containsKey(pos)) continue;
                writer.remove(pos.x(), pos.y(), pos.z());
                iterator.remove();
            }
        }
        while (!pending.isEmpty() && writer.size() < BUDGET) {
            var pos = pending.removeLast();
            Section next = desired.get(pos);
            Section old = sent.put(pos, next);
            write(writer, pos, next, old);
        }
        return writer.finish();
    }

    private static int distanceTo(Position pos, int x, int y, int z) {
        int dx = pos.x() * 16 + 8 - x;
        int dy = pos.y() * 16 + 8 - y;
        int dz = pos.z() * 16 + 8 - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static void write(PlayerSections.Writer writer, Position pos, Section next, Section old) {
        PlayerSections.State[] palette = null;
        if (old == null || next.palette() != old.palette()) {
            palette = new PlayerSections.State[next.palette().length];
            for (int i = 0; i < palette.length; i++) {
                var state = next.palette()[i];
                palette[i] = new PlayerSections.State(state.name(), state.flags(), state.emission(), state.level());
            }
        }
        boolean blocks = old == null || next.words() != old.words() || next.bits() != old.bits() || next.palette().length < old.palette().length;
        writer.section(pos.x(), pos.y(), pos.z(), palette, next.bits(), blocks ? next.words() : null,
                old == null || next.biomes() != old.biomes() ? next.biomes() : null,
                old == null || next.sky() != old.sky() ? next.sky() : null,
                old == null || next.block() != old.block() ? next.block() : null);
    }
}
