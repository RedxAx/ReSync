package restudio.resync.modules;

import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import restudio.resync.modules.PlayerRecordingStore.Sample;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.PlayerSceneView;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class PlayerRecordingCapture {
    static final int LIMIT = 72_000;
    private static final int RADIUS = PlayerSceneView.LANDSCAPE_RANGE / 16;
    private static final int WIDTH = RADIUS * 2 + 3;
    private int radius = RADIUS;
    void radius(int value) { radius = Math.clamp(value, 0, RADIUS); }
    private final Map<Cell, Object> terrain = new HashMap<>();
    private final LinkedHashSet<Cell> pending = new LinkedHashSet<>();
    private final LinkedHashSet<Cell> edits = new LinkedHashSet<>();
    private final LinkedHashSet<Cell> changes = new LinkedHashSet<>();
    private final BitSet neighborhoods = new BitSet(WIDTH * WIDTH);
    private final ChunkModule chunks;
    final UUID id, target;
    final PlayerPreviewScene scene;
    final int start;
    private List<Sample> samples = new ArrayList<>();
    private final List<Map<String, Object>> gestures = new ArrayList<>(2);
    private final Map<Object, Boolean> retainedObjects = new IdentityHashMap<>();
    private long retained;
    private String world;
    private long incarnation;
    private boolean resetting;
    private int cx, cz;
    private Cell center;
    private int changedInRow;
    private String pageWorld;
    private int pageX, pageZ;
    private int tick;
    private int frameStart;
    private Map<String, Object> lastData = Map.of();
    Map<String, Object> pose = Map.of();

    PlayerRecordingCapture(UUID id, UUID target, PlayerPreviewScene scene, ChunkModule chunks, int start) {
        this.id = id;
        this.target = target;
        this.scene = scene;
        this.chunks = chunks;
        scene.recording(chunks);
        this.start = start;
    }

    private record Cell(int x, int z) {}

    record Page(int duration, String world, int x, int z, List<Sample> samples, long retained) {}

    Page drain(boolean last) {
        if (last && !samples.isEmpty()) flushGestures();
        Page page = new Page(tick + 1, pageWorld, pageX, pageZ, samples, retained);
        retained = 0;
        retainedObjects.clear();
        samples = new ArrayList<>();
        return page;
    }

    void reset(String name) {
        if (name.equals(world)) resetting = true;
    }

    void advance(int time, World level, int x, int z, boolean checkpoint) {
        tick = time;
        frameStart = samples.size();
        long current = RetraceRuntime.space(level).id();
        boolean resetFrame = resetting || world != null && (!level.getName().equals(world) || current != incarnation);
        resetting = false;
        incarnation = current;
        samples.add(new Sample(time, null, level.getName(), null, start + time, current, resetFrame));
        if (resetFrame) {
            if (level.getName().equals(world)) terrain.keySet().forEach(this::hidden);
            terrain.clear();
            gestures.clear();
            pending.clear();
            edits.clear();
            changes.clear();
            neighborhoods.clear();
            world = null;
            scene.resetRecording();
            lastData = Map.of();
            pose = Map.of();
        }
        if (checkpoint) {
            pageWorld = level.getName();
            pageX = x;
            pageZ = z;
            lastData = Map.of();
            pose = Map.of();
            if (time > 0) scene.checkpoint();
        }
    }

    void discard(int serverTick) {
        if (start + tick != serverTick) return;
        samples.subList(frameStart, samples.size()).clear();
        tick--;
    }

    void event(Map<String, Object> payload) {
        if (payload == null) return;
        samples.add(new Sample(tick, payload, null, null));
    }

    void gesture(Map<String, Object> payload) {
        gestures.add(payload);
    }

    private void flushGestures() {
        if (gestures.isEmpty()) return;
        for (var gesture : gestures) event(gesture);
        gestures.clear();
    }

    void frame(RecordedScene.Frame frame) {
        flushGestures();
        if (frame == null) return;
        if (frame.columns() != null) for (TerrainRevision revision : frame.columns()) retain(revision);
        samples.add(Sample.scene(tick, frame));
    }

    private void retain(TerrainRevision revision) {
        if (retainedObjects.put(revision.token(), true) != null) return;
        if (revision.center() == null) {
            retained += revision.estimatedBytes();
            return;
        }
        retained += 1536;
        retain(revision.center());
        for (int side = 0; side < 4; side++) retain(revision.border(side));
    }

    private void retain(TerrainRevision.Column column) {
        if (column == null || retainedObjects.put(column, true) != null) return;
        retained += 96L + column.sections().length * 8L + column.heights().length * 2L;
        for (var section : column.sections()) {
            if (retainedObjects.put(section, true) != null) continue;
            retained += 160L + section.words().length * 8L + section.sky().length + section.block().length
                + section.palette().length * 16L + section.biomes().length * 8L;
        }
    }

    void playerData(Map<String, Object> data) {
        data.remove("enderChest");
        if (!lastData.equals(data)) {
            event(Map.of("type", "playerData", "data", data));
            lastData = data;
        }
    }

    void changed(Block block) {
        scene.changed(block);
        if (terrain.isEmpty() || !block.getWorld().getName().equals(world)) return;
        int x = block.getX() >> 4, z = block.getZ() >> 4;
        int dx = x - cx + RADIUS + 1, dz = z - cz + RADIUS + 1;
        if (dx < 0 || dx >= WIDTH || dz < 0 || dz >= WIDTH) return;
        int index = dz * WIDTH + dx;
        if (neighborhoods.get(index)) return;
        neighborhoods.set(index);
        Cell edited = new Cell(x, z);
        if (terrain.containsKey(edited) && edits.add(edited)) changes.remove(edited);
        for (int i = x - 1; i <= x + 1; i++) {
            for (int j = z - 1; j <= z + 1; j++) {
                if (i == x && j == z) continue;
                Cell cell = new Cell(i, j);
                if (terrain.containsKey(cell) && !edits.contains(cell)) changes.add(cell);
            }
        }
    }

    void delivered(Chunk chunk, boolean sent) {
        if (resetting || !chunk.getWorld().getName().equals(world)) return;
        Cell cell = new Cell(chunk.getX(), chunk.getZ());
        if (sent) {
            if (within(cell) && !terrain.containsKey(cell)) pending.add(cell);
        } else {
            pending.remove(cell);
            edits.remove(cell);
            changes.remove(cell);
            if (terrain.remove(cell) != null) hidden(cell);
        }
    }

    void landscape(Player player, World level, int x, int z) {
        if (chunks == null) return;
        if (level.getName().equals(world) && cx == x && cz == z) {
            if (!terrain.containsKey(center) && player.isChunkSent(Chunk.getChunkKey(x, z))) pending.addFirst(center);
            return;
        }
        neighborhoods.clear();
        if (!level.getName().equals(world)) terrain.clear();
        world = level.getName();
        cx = x;
        cz = z;
        center = new Cell(x, z);
        changedInRow = 0;
        terrain.keySet().removeIf(cell -> {
            if (within(cell) && player.isChunkSent(Chunk.getChunkKey(cell.x, cell.z))) return false;
            hidden(cell);
            return true;
        });
        edits.retainAll(terrain.keySet());
        changes.retainAll(terrain.keySet());
        List<Cell> next = new ArrayList<>();
        for (int i = x - radius; i <= x + radius; i++) {
            for (int j = z - radius; j <= z + radius; j++) {
                Cell cell = new Cell(i, j);
                if (within(cell) && !terrain.containsKey(cell) && player.isChunkSent(Chunk.getChunkKey(i, j))) next.add(cell);
            }
        }
        next.sort(Comparator.comparingInt(this::distance));
        pending.clear();
        pending.addAll(next);
    }

    boolean waiting(int serverTick) {
        return !resetting && start + tick == serverTick && (!edits.isEmpty() || !changes.isEmpty() || !pending.isEmpty());
    }

    void captureNext(Player player) {
        World level = player.getWorld();
        if (!level.getName().equals(world)) return;
        Cell cell;
        if (edits.isEmpty() && changes.isEmpty() || !pending.isEmpty() && (center.equals(pending.getFirst()) || changedInRow >= 3)) {
            cell = pending.removeFirst();
            changedInRow = 0;
        } else {
            cell = edits.isEmpty() ? changes.removeFirst() : edits.removeFirst();
            changedInRow++;
        }
        TerrainRevision revision = player.isChunkSent(Chunk.getChunkKey(cell.x, cell.z))
                ? chunks.recordingChunk(level, cell.x, cell.z) : null;
        neighborhoods.clear();
        if (revision == null) {
            if (terrain.remove(cell) != null) hidden(cell);
        } else if (terrain.put(cell, revision.token()) != revision.token()) {
            retain(revision);
            samples.add(Sample.terrain(tick, world, revision));
        }
    }

    private void hidden(Cell cell) {
        samples.add(new Sample(tick, null, world, ByteBuffer.allocate(10).putInt(cell.x).putInt(cell.z).putShort((short) 0).array()));
    }

    private boolean within(Cell cell) {
        return Math.abs(cell.x - cx) <= radius && Math.abs(cell.z - cz) <= radius && distance(cell) <= (radius + 1) * (radius + 1);
    }

    private int distance(Cell cell) {
        int dx = cell.x - cx, dz = cell.z - cz;
        return dx * dx + dz * dz;
    }
}
