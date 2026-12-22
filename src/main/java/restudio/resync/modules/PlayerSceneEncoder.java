package restudio.resync.modules;

import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import restudio.resync.modules.PlayerPreviewScene.Actor;
import restudio.resync.modules.PlayerPreviewScene.Position;
import restudio.resync.modules.PlayerPreviewScene.State;
import restudio.resync.modules.PlayerSceneEffects.Burst;
import restudio.resync.modules.PlayerSceneEffects.Cue;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

import static restudio.resync.protocol.PlayerSceneView.MAX_BLOCKS;
import static restudio.resync.protocol.PlayerSceneView.SCALE;

final class PlayerSceneEncoder {
    private final Map<State, Integer> palette = new HashMap<>();
    private final Map<String, Integer> models = new HashMap<>();
    private final Map<String, Integer> openModels = new HashMap<>();
    private final Map<String, Integer> biomes = new HashMap<>();
    private PlayerSceneView.Cells cells;
    private final boolean compactCells;
    private final boolean sampleLight;
    private Map<Position, State> terrain = Map.of();
    private final Actor[] slots = new Actor[PlayerSceneView.MAX_ACTORS];
    private long epoch = -1;
    private volatile long x, y, z;
    private int clearance, eyeHeight, eyeFluid;
    private int skyTime, skyTick, moonPhase;
    private boolean advancing, enclosed;
    private BoundingBox target;
    private String world;
    private int hits, deaths;
    private boolean particleScale;
    private boolean effectsEnabled;
    private record Emission(Burst burst, UUID source) {}
    private volatile ArrayBlockingQueue<Emission> particles;
    private volatile ArrayBlockingQueue<Cue> sounds;
    private List<Actor> candidates;
    private final List<String> damage = new ArrayList<>(), killed = new ArrayList<>();

    PlayerSceneEncoder(boolean compactCells, boolean sampleLight) {
        this.compactCells = compactCells;
        this.sampleLight = sampleLight;
    }

    void enableEffects(boolean particleScale, boolean particles, boolean sounds) {
        effectsEnabled = true;
        this.particleScale = particleScale;
        if (particles != particlesEnabled()) this.particles = particles ? new ArrayBlockingQueue<>(PlayerSceneView.MAX_EMITTERS) : null;
        if (sounds != soundsEnabled()) this.sounds = sounds ? new ArrayBlockingQueue<>(PlayerSceneView.MAX_EMITTERS) : null;
    }

    void checkpoint() { epoch = -1; }

    void resetCapture() {
        world = null;
        candidates = null;
        hits = deaths = 0;
        damage.clear();
        killed.clear();
        if (particles != null) particles.clear();
        if (sounds != null) sounds.clear();
    }

    boolean effectsEnabled() { return effectsEnabled; }
    boolean particlesEnabled() { return particles != null; }
    boolean soundsEnabled() { return sounds != null; }

    boolean pending() {
        return (hits | deaths) != 0 || !damage.isEmpty() || !killed.isEmpty()
                || particles != null && !particles.isEmpty() || sounds != null && !sounds.isEmpty();
    }

    int actor(UUID id) {
        if (candidates != null) {
            for (int i = 0; i < candidates.size(); i++) if (candidates.get(i).id().equals(id)) return i + 1;
            return 0;
        }
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] != null && slots[i].id().equals(id)) return 1 << i;
        }
        return 0;
    }

    void signal(int mask, boolean death) {
        if (candidates != null) {
            if (mask > 0) {
                var ids = death ? killed : damage;
                String source = candidates.get(mask - 1).id().toString();
                if (!ids.contains(source)) ids.add(source);
            }
            return;
        }
        if (death) deaths |= mask;
        else hits |= mask;
    }

    void particle(Burst burst) {
        particle(burst, null);
    }

    void particle(Burst burst, UUID source) {
        var queue = particles;
        if (queue != null && burst.near(x, y, z)) queue.offer(new Emission(burst, source));
    }

    void sound(Cue cue) {
        var queue = sounds;
        if (queue != null) queue.offer(cue);
    }

    boolean inWorld(String name) { return name.equals(world); }

    void origin(long px, long py, long pz) {
        x = px;
        y = py;
        z = pz;
    }

    Map<String, Object> record(Player player, long px, long py, long pz, List<Actor> actors, boolean reset) {
        world = player.getWorld().getName();
        origin(px, py, pz);
        Map<String, Object> events = Map.of();
        if (pending()) {
            events = new LinkedHashMap<>();
            effects(events, reset);
            if (sounds != null && !reset) sounds(events, player);
        }
        candidates = actors;
        return events;
    }

    private void sounds(Map<String, Object> frame, Player player) {
        List<Object[]> rows = null;
        for (int i = 0; i < PlayerSceneView.MAX_EMITTERS; i++) {
            Cue cue = sounds.poll();
            if (cue == null) break;
            Object[] row = cue.row(player, x, y, z);
            if (row == null) continue;
            if (rows == null) rows = new ArrayList<>();
            rows.add(row);
        }
        if (rows != null) frame.put("sounds", rows);
    }

    private void effects(Map<String, Object> frame, boolean reset) {
        if (reset) {
            if (particles != null) particles.clear();
            if (sounds != null) sounds.clear();
        } else {
            if (hits != 0) frame.put("hit", hits);
            if (deaths != 0) frame.put("die", deaths);
            if (!damage.isEmpty()) frame.put("hit", List.copyOf(damage));
            if (!killed.isEmpty()) frame.put("die", List.copyOf(killed));
            List<String> sources = null;
            List<Object[]> rows = null;
            for (int i = 0; particles != null && i < PlayerSceneView.MAX_EMITTERS; i++) {
                var emission = particles.poll();
                if (emission == null) break;
                Burst burst = emission.burst;
                Object[] row = burst.row(x, y, z, world, particleScale);
                if (row == null) continue;
                if (rows == null) rows = new ArrayList<>();
                rows.add(row);
                if (candidates != null) {
                    if (sources == null) sources = new ArrayList<>();
                    sources.add(emission.source == null ? "" : emission.source.toString());
                }
            }
            if (rows != null) frame.put("fx", rows);
            if (sources != null) frame.put("sources", sources);
        }
        damage.clear();
        killed.clear();
        hits = deaths = 0;
    }

    Map<String, Object> encode(String viewId, String worldName, long playerTime, long gameTime, int tick, long motionEpoch, double px, double py, double pz,
                               int limit, int height, int fluid, boolean covered, BoundingBox selected, Map<Position, State> blocks, List<Actor> actors) {
        long nx = Math.round(px * SCALE), ny = Math.round(py * SCALE), nz = Math.round(pz * SCALE);
        boolean reset = epoch != motionEpoch || !worldName.equals(world) || palette.size() > PlayerSceneView.MAX_PALETTE - MAX_BLOCKS;
        boolean moved = reset || nx != x || ny != y || nz != z;
        boolean changed = reset || terrain != blocks;
        int time = Math.floorMod(playerTime, 24000);
        int phase = (int) Math.floorDiv(playerTime, 24000) & 7;
        int elapsed = Math.floorMod(time - skyTime, 24000);
        boolean running = !reset && elapsed == tick - skyTick;
        boolean sky = reset || phase != moonPhase || running != advancing || elapsed >= 200 || !running && elapsed != 0;
        boolean retarget = !Objects.equals(target, selected);
        if (!moved && !changed && !sky && !retarget && clearance == limit && eyeHeight == height && eyeFluid == fluid && enclosed == covered && !pending() && sameActors(actors)) return null;
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "player_scene");
        frame.put("v", viewId);
        frame.put("t", tick);
        if (reset) {
            epoch = motionEpoch;
            frame.put("e", epoch);
            if (sampleLight) frame.put("l", true);
            world = worldName;
            frame.put("w", world);
            frame.put("g", gameTime - tick);
            terrain = Map.of();
            palette.clear();
            models.clear();
            openModels.clear();
            biomes.clear();
            for (int i = 0; i < slots.length; i++) slots[i] = null;
        }
        if (sky) {
            skyTime = time;
            skyTick = tick;
            advancing = running;
            frame.put("d", skyTime);
            if (reset ? phase != 0 : phase != moonPhase) frame.put("m", phase);
            moonPhase = phase;
            if (running) frame.put("cycle", true);
        }
        if (reset || enclosed != covered) {
            enclosed = covered;
            if (sampleLight && (covered || !reset)) frame.put("k", covered);
        }
        if (reset || eyeFluid != fluid) {
            eyeFluid = fluid;
            if (fluid != PlayerSceneView.AIR || !reset) frame.put("u", fluid);
        }
        if (reset || eyeHeight != height) {
            eyeHeight = height;
            if (height != 0 || !reset) frame.put("h", height);
        }
        if (reset || clearance != limit) {
            clearance = limit;
            frame.put("c", limit);
        }
        if (moved) frame.put("p", reset ? new long[]{nx, ny, nz} : new long[]{nx - x, ny - y, nz - z});
        if (reset || retarget) {
            target = selected;
            if (target != null) frame.put("j", outline(target, nx, ny, nz));
            else if (!reset) frame.put("j", List.of());
        }
        if (changed) {
            if (blocks.isEmpty() && terrain.isEmpty()) terrain = blocks;
            else writeBlocks(frame, blocks, nx, ny, nz);
        }
        x = nx;
        y = ny;
        z = nz;
        if (pending()) effects(frame, reset);
        updateActors(frame, actors);
        return frame;
    }

    private void writeBlocks(Map<String, Object> frame, Map<Position, State> blocks, long nx, long ny, long nz) {
        if (cells == null) cells = new PlayerSceneView.Cells();
        else cells.clear();
        for (Position pos : terrain.keySet()) {
            if (!blocks.containsKey(pos)) cells.add(offset(pos.x(), x), offset(pos.y(), y), offset(pos.z(), z), 0);
        }
        List<Object> added = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<Long> sides = null;
        for (var entry : blocks.entrySet()) {
            Position pos = entry.getKey();
            State data = entry.getValue();
            if (data.equals(terrain.get(pos))) continue;
            Integer index = palette.get(data);
            if (index == null) {
                index = palette.size() + 1;
                palette.put(data, index);
                Integer biome = biomes.get(data.biome());
                if (biome == null) {
                    biome = biomes.size();
                    biomes.put(data.biome(), biome);
                    names.add(data.biome());
                }
                Integer previous = (data.open() ? openModels : models).putIfAbsent(data.block(), index);
                Object model = previous == null ? modelName(data) : previous;
                if (sampleLight) {
                    if (data.sides() != 0) {
                        if (sides == null) sides = new ArrayList<>();
                        sides.add((long) added.size());
                        sides.add(data.sides());
                    }
                    int surface = PlayerSceneView.surface(biome, data.faces(), data.light());
                    added.add(surface == 0 ? model : new Object[]{model, surface});
                } else added.add(biome == 0 && data.faces() == 63 ? model : new Object[]{model, biome, data.faces()});
            }
            cells.add(offset(pos.x(), nx), offset(pos.y(), ny), offset(pos.z(), nz), index);
        }
        if (!names.isEmpty()) frame.put("i", names);
        if (!added.isEmpty()) frame.put("s", added);
        if (sides != null) frame.put("faceLight", sides);
        if (!blocks.isEmpty() || !terrain.isEmpty()) {
            String compact = compactCells ? cells.compact() : null;
            if (compact != null) frame.put("q", compact);
            else frame.put("b", cells.encode());
        }
        terrain = blocks;
    }

    private static String modelName(State data) {
        String state = data.block();
        if (!data.open()) return state;
        return state.endsWith("]") ? state.substring(0, state.length() - 1) + ",open=true]" : state + "[open=true]";
    }

    private static int[] outline(BoundingBox box, long x, long y, long z) {
        int dx = (int) (Math.round(box.getMinX() * SCALE) - x), dy = (int) (Math.round(box.getMinY() * SCALE) - y);
        int dz = (int) (Math.round(box.getMinZ() * SCALE) - z);
        if (box.getWidthX() == 1 && box.getHeight() == 1 && box.getWidthZ() == 1) return new int[]{dx, dy, dz};
        return new int[]{dx, dy, dz, (int) Math.round(box.getWidthX() * SCALE), (int) Math.round(box.getHeight() * SCALE), (int) Math.round(box.getWidthZ() * SCALE)};
    }

    private static int offset(int cell, long center) {
        return cell - (int) Math.floorDiv(center, SCALE);
    }

    private boolean sameActors(List<Actor> actors) {
        int count = 0;
        for (Actor slot : slots) {
            if (slot != null && (++count > actors.size() || !actors.contains(slot))) return false;
        }
        return count == actors.size();
    }

    private void updateActors(Map<String, Object> frame, List<Actor> actors) {
        List<Object[]> changes = null;
        int removed = 0;
        for (int i = 0; i < slots.length; i++) {
            Actor old = slots[i];
            if (old == null) continue;
            boolean found = false;
            for (Actor actor : actors) {
                if (old.id().equals(actor.id())) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                slots[i] = null;
                removed |= 1 << i;
            }
        }
        for (Actor actor : actors) {
            int index = 0;
            while (index < slots.length && (slots[index] == null || !slots[index].id().equals(actor.id()))) index++;
            if (index == slots.length) {
                index = 0;
                while (slots[index] != null) index++;
            }
            Actor old = slots[index];
            if (actor.equals(old)) continue;
            boolean spawn = old == null || !old.type().equals(actor.type()) || old.baby() != actor.baby() || !old.name().equals(actor.name());
            slots[index] = actor;
            removed &= ~(1 << index);
            long dx = actor.x() - x, dy = actor.y() - y, dz = actor.z() - z;
            if (changes == null) changes = new ArrayList<>();
            Object[] row = spawn ? new Object[]{index, dx, dy, dz, actor.rotation(), actor.id().toString(), actor.type(), actor.name(), actor.baby()}
                    : new Object[]{index, dx, dy, dz, actor.rotation()};
            if (spawn ? !actor.traits().isEmpty() : !actor.traits().equals(old.traits())) {
                row = Arrays.copyOf(row, row.length + 1);
                row[row.length - 1] = actor.traits();
            }
            changes.add(row);
        }
        if (removed != 0) frame.put("r", removed);
        if (changes != null) frame.put("a", changes);
    }
}
