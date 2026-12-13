package restudio.resync.modules;

import org.bukkit.World;
import org.bukkit.block.Block;
import restudio.resync.modules.PlayerRecordingStore.Sample;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class PlayerRecordingCapture {
    static final int LIMIT = 72_000;
    private static final int RADIUS = PlayerSceneView.LANDSCAPE_RANGE / 16;
    private static final int CHUNKS_PER_TICK = 4;
    private static final long TERRAIN_NANOS = 1_000_000L;
    private final Map<Cell, byte[]> terrain = new HashMap<>();
    private final LinkedHashSet<Cell> pending = new LinkedHashSet<>();
    private final LinkedHashSet<Cell> changes = new LinkedHashSet<>();
    private final ChunkModule chunks;
    final UUID id, target;
    final PlayerPreviewScene scene;
    final int start;
    private List<Sample> samples = new ArrayList<>();
    private String world;
    private int cx, cz;
    private String pageWorld;
    private int pageX, pageZ;
    private int tick;
    private Map<String, Object> lastData = Map.of();
    Map<String, Object> pose = Map.of();

    PlayerRecordingCapture(UUID id, UUID target, PlayerPreviewScene scene, ChunkModule chunks, int start) {
        this.id = id;
        this.target = target;
        this.scene = scene;
        this.chunks = chunks;
        this.start = start;
    }

    private record Cell(int x, int z) {}

    record Page(int duration, String world, int x, int z, List<Sample> samples) {}

    Page drain() {
        Page page = new Page(tick + 1, pageWorld, pageX, pageZ, samples);
        samples = new ArrayList<>();
        return page;
    }

    void advance(int time, World level, int x, int z, boolean checkpoint) {
        tick = time;
        if (checkpoint) {
            pageWorld = level.getName();
            pageX = x;
            pageZ = z;
            lastData = Map.of();
            pose = Map.of();
            if (time > 0) scene.checkpoint();
        }
    }

    void event(Map<String, Object> payload) {
        if (payload != null) samples.add(new Sample(tick, payload, null, null));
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
        if (!block.getWorld().getName().equals(world)) return;
        int x = block.getX() >> 4, z = block.getZ() >> 4;
        for (int i = x - 1; i <= x + 1; i++) {
            for (int j = z - 1; j <= z + 1; j++) {
                Cell cell = new Cell(i, j);
                if (terrain.containsKey(cell)) changes.add(cell);
            }
        }
    }

    void landscape(World level, int x, int z) {
        if (chunks == null) return;
        if (!level.getName().equals(world) || cx != x || cz != z || pending.isEmpty() && tick % 40 == 0) {
            if (!level.getName().equals(world)) terrain.clear();
            world = level.getName();
            cx = x;
            cz = z;
            terrain.keySet().removeIf(cell -> !within(cell));
            changes.retainAll(terrain.keySet());
            List<Cell> next = new ArrayList<>();
            for (int i = x - RADIUS; i <= x + RADIUS; i++) {
                for (int j = z - RADIUS; j <= z + RADIUS; j++) {
                    Cell cell = new Cell(i, j);
                    if (within(cell) && !terrain.containsKey(cell) && level.isChunkLoaded(i, j)) next.add(cell);
                }
            }
            next.sort(Comparator.comparingInt(this::distance));
            pending.clear();
            pending.addAll(next);
        }
        long deadline = System.nanoTime() + TERRAIN_NANOS;
        for (int i = 0; i < CHUNKS_PER_TICK; i++) {
            if (changes.isEmpty() && pending.isEmpty()) break;
            Cell cell = changes.isEmpty() ? pending.removeFirst() : changes.removeFirst();
            byte[] data = chunks.recordingChunk(level, cell.x, cell.z);
            if (data != null && !Arrays.equals(terrain.put(cell, data), data)) samples.add(new Sample(tick, null, world, data));
            if (data == null) terrain.remove(cell);
            if (System.nanoTime() >= deadline) break;
        }
    }

    private boolean within(Cell cell) {
        return Math.abs(cell.x - cx) <= RADIUS && Math.abs(cell.z - cz) <= RADIUS && distance(cell) <= (RADIUS + 1) * (RADIUS + 1);
    }

    private int distance(Cell cell) {
        int dx = cell.x - cx, dz = cell.z - cz;
        return dx * dx + dz * dz;
    }
}
