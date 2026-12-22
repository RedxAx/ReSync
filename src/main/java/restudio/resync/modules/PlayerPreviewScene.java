package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.EnderSignal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.OminousItemSpawner;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static restudio.resync.protocol.PlayerSceneView.CENTER_Y;
import static restudio.resync.protocol.PlayerSceneView.LANDSCAPE_RANGE;
import static restudio.resync.protocol.PlayerSceneView.MAX_ACTORS;
import static restudio.resync.protocol.PlayerSceneView.MAX_BLOCKS;
import static restudio.resync.protocol.PlayerSceneView.MAX_DISTANCE;
import static restudio.resync.protocol.PlayerSceneView.PARTICLE_RANGE;
import static restudio.resync.protocol.PlayerSceneView.SCALE;

final class PlayerPreviewScene {
    private static final double YAW_MARGIN = Math.toRadians(11);
    private static final int RADIUS = PlayerSceneView.CAVE_RANGE;
    private static final int SIDE = 2 * RADIUS + 1;
    private static final byte OPEN = 1;
    private static final byte SOLID = 2;
    private final String id;
    private RecordedScene.Capture recording;
    private RecordedScene.Window recorded;
    private Position targeted;
    private boolean checkpoint = true, resetTerrain;
    private byte[] coverage;
    private int[] roofs, sight;
    private Sample[][] samples;
    private final boolean compactCells;
    private LivePreview preview;
    private boolean streaming, follow, mapView, localTerrain;
    private PlayerSectionStream sections;
    private int entityTicks = 2;
    private int skyDue;
    private record MapActors(int tick, List<Actor> actors, List<RecordedScene.Sight> sight) {}
    private MapActors mapActors;
    private int cameraLimit;
    private final List<Sample> reached = new ArrayList<>();
    private final List<Sample> visible = new ArrayList<>();
    private final List<Actor> nearby = new ArrayList<>(MAX_ACTORS);
    private final Candidates mobs = new Candidates();
    private final Candidates shots = new Candidates();
    private final Candidates drops = new Candidates();
    private final List<Entity> arrivals = new ArrayList<>();
    private final int actorLimit;
    private final boolean objects, displays;
    private boolean flying;
    private double lastYaw, lastPitch, lastX, lastY, lastZ;
    private final PlayerSceneAppearance appearance = new PlayerSceneAppearance();
    private final PlayerSceneEncoder encoder;
    private final Collection<OpenChest> openChests;
    private final boolean sampleLight, waterFaces;
    private final BoundingBox bounds = new BoundingBox();
    private final BoundingBox eyes = new BoundingBox();
    private final Location look = new Location(null, 0, 0, 0);
    private BoundingBox target;
    private Vector eye, direction;
    private double reach, entityLimit;
    private Map<Position, State> blocks = Map.of();
    private long checkedChunks, loadedChunks;
    private int minHeight, maxHeight;
    private double x, y, z;
    private int originX, originY, originZ;
    private double yaw, pitch, distance, aspect;
    private float eyeFov = PlayerSceneView.EYE_FOV;
    private int eyeFluid;
    private long epoch = -1;
    private UUID worldId;
    private int revision, sweep, actorTick, clearance, eyeHeight;
    private boolean dirty, releasing, retained;
    private boolean enclosed, settled, traveling;

    PlayerPreviewScene(String id, boolean compactCells, boolean sampleLight, boolean waterFaces, Collection<OpenChest> openChests, int actorLimit, boolean objects, boolean displays) {
        this.compactCells = compactCells;
        this.displays = objects && displays;
        this.objects = objects;
        this.actorLimit = actorLimit;
        this.id = id;
        this.openChests = openChests;
        this.sampleLight = sampleLight;
        this.waterFaces = waterFaces;
        encoder = new PlayerSceneEncoder(compactCells, sampleLight);
    }

    void camera(float yaw, float pitch, float distance, float aspect, float fov) {
        if (preview != null && (distance == 0) != firstPerson() && !localTerrain) preview.cancel();
        dirty |= this.distance != distance || this.aspect != aspect;
        if (distance == 0) {
            dirty |= eyeFov != fov;
            eyeFov = fov;
        }
        if (distance > 0) {
            dirty |= this.yaw != yaw || this.pitch != pitch;
            this.yaw = yaw;
            this.pitch = pitch;
        }
        this.distance = distance;
        this.aspect = aspect;
    }

    String id() { return id; }

    List<Actor> visibleActors() { return List.copyOf(nearby); }

    void live(ChunkModule chunks, boolean mapView, boolean localTerrain) {
        this.localTerrain = localTerrain;
        this.mapView = mapView;
        recording(chunks);
        preview = new LivePreview(this);
    }

    boolean mapView() { return mapView; }

    boolean localTerrain() { return localTerrain; }

    void disableLocalTerrain() {
        preview.cancel();
        localTerrain = false;
    }

    void entityTicks(int value) { entityTicks = value; }

    LivePreview preview() { return preview; }

    PlayerPreviewScene projector() {
        var projection = new PlayerPreviewScene(id, compactCells, sampleLight, waterFaces, List.of(), actorLimit, objects, displays);
        projection.streaming = true;
        projection.mapView = mapView;
        projection.localTerrain = localTerrain;
        return projection;
    }

    record Camera(double distance, double aspect, float fov, int limit, double reach) {
        Camera(double distance, double aspect, float fov, int limit) { this(distance, aspect, fov, limit, 0); }
    }

    Camera camera() { return new Camera(distance, aspect, eyeFov, clearance, reach); }

    Map<String, Object> project(RecordedScene.Frame frame, Camera camera) {
        distance = camera.distance;
        aspect = camera.aspect;
        eyeFov = camera.fov;
        cameraLimit = camera.limit;
        reach = camera.reach;
        return project(frame.input(), frame.columns());
    }

    void discard() {
        recording.reset();
        encoder.resetCapture();
        nearby.clear();
        mapActors = null;
        mobs.truncate(0);
        shots.truncate(0);
        drops.truncate(0);
        releasing = flying = follow = false;
        worldId = null;
        resetRecording();
    }

    long loaded() { return loadedChunks; }
    boolean retained() { return retained || traveling; }
    void follow(boolean value) { follow = value; }

    boolean authorized(Player player, long loaded, List<Actor> actors) {
        if (!recording.available(player, loaded)) return false;
        for (Actor actor : actors) {
            int cx = (int) Math.floorDiv(actor.x, 16L * SCALE), cz = (int) Math.floorDiv(actor.z, 16L * SCALE);
            if (!player.isChunkSent(Chunk.getChunkKey(cx, cz))) return false;
            Entity entity = Bukkit.getEntity(actor.id);
            if (entity != null && !entity.isDead() && !shown(player, entity)) return false;
        }
        return true;
    }

    boolean inWorld(UUID world) { return world.equals(worldId); }

    private void allocate() {
        if (coverage != null) return;
        coverage = new byte[SIDE * SIDE * SIDE];
        samples = new Sample[SIDE * SIDE][];
        roofs = new int[SIDE * SIDE];
        sight = new int[roofs.length];
    }

    boolean firstPerson() { return !mapView && distance == 0; }

    PlayerSceneEncoder encoder() { return encoder; }

    void recording(ChunkModule chunks) { recording = new RecordedScene.Capture(chunks); }

    void resetRecording() {
        resetTerrain = true;
        epoch = -1;
        arrivals.clear();
        checkedChunks = loadedChunks = 0;
        checkpoint();
    }

    void checkpoint() {
        checkpoint = true;
        encoder.checkpoint();
        dirty = true;
    }

    boolean due(int tick, boolean periodic, long motionEpoch, double px, double py, double pz) {
        if (!mapView) return periodic || dirty || releasing || follow || encoder.pending() || flying || !arrivals.isEmpty();
        x = px;
        y = py;
        z = pz;
        if (encoder.particlesEnabled()) encoder.origin(Math.round(px * SCALE), Math.round(py * SCALE), Math.round(pz * SCALE));
        return checkpoint || epoch != motionEpoch || tick - skyDue >= 0 || encoder.pending() || actorLimit > 0 && actorsDue(tick);
    }

    private int scanTicks() { return mapView ? Math.max(4, entityTicks) : 4; }

    private boolean actorsDue(int tick) {
        if (mapActors == null || !arrivals.isEmpty()) return true;
        return nearby.isEmpty() ? tick - actorTick >= scanTicks() : tick - mapActors.tick >= entityTicks;
    }

    void spawned(Entity entity) {
        if (!objects || arrivals.size() >= actorLimit || !entity.getWorld().getUID().equals(worldId)) return;
        entity.getLocation(look);
        int range = mapView ? PARTICLE_RANGE : LANDSCAPE_RANGE;
        if (Math.abs(look.getX() - x) <= range && Math.abs(look.getY() - y) <= range && Math.abs(look.getZ() - z) <= range) arrivals.add(entity);
    }

    void lidChanged(OpenChest chest) {
        if (!mapView && chest.world.equals(worldId)) dirty = true;
    }

    void changed(Block block) {
        if (!mapView && preview != null && block.getWorld().getUID().equals(worldId)
                && Math.abs(block.getX() - x) <= RADIUS + 1 && Math.abs(block.getZ() - z) <= RADIUS + 1) dirty = true;
    }

    RecordedScene.Frame record(Player player, int tick, long motionEpoch, double px, double py, double pz) {
        World world = player.getWorld();
        long nx = Math.round(px * SCALE), ny = Math.round(py * SCALE), nz = Math.round(pz * SCALE);
        boolean first = firstPerson();
        if (first) player.getLocation(look);
        int height = first || mapView ? Math.max(1, (int) Math.round(player.getEyeHeight() * SCALE)) : 0;
        boolean reset = checkpoint || epoch != motionEpoch || !world.getUID().equals(worldId);
        boolean moving = x != nx / (double) SCALE || y != ny / (double) SCALE || z != nz / (double) SCALE
                || first && (yaw != look.getYaw() + 180.0 || pitch != look.getPitch()) || eyeHeight != height || dirty;
        x = nx / (double) SCALE;
        y = ny / (double) SCALE;
        z = nz / (double) SCALE;
        if (first) {
            yaw = look.getYaw() + 180.0;
            pitch = look.getPitch();
        }
        eyeHeight = height;
        worldId = world.getUID();
        epoch = motionEpoch;
        minHeight = world.getMinHeight();
        maxHeight = world.getMaxHeight();
        if (first || reset) {
            clearance = (int) (MAX_DISTANCE * SCALE);
            releasing = false;
        }
        try {
            recording.begin(player);
            var columns = mapView ? null : recording.window((int) Math.floor(x), (int) Math.floor(z), reset);
            if (!mapView && !localTerrain && !first && (reset || moving || columns != null || releasing)) {
                double angle = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
                int limit = clearance(world, -Math.sin(angle) * Math.cos(tilt), Math.sin(tilt), Math.cos(angle) * Math.cos(tilt), true);
                moving |= limit != clearance;
                clearance = limit;
            }
            if (!mapView && !reset && !moving && !follow && columns == null && nearby.isEmpty() && arrivals.isEmpty()
                    && !encoder.pending() && tick - actorTick < 4) return null;
            double range = !first || !sampleLight || player.getGameMode() == GameMode.SPECTATOR ? 0 : Math.min(PlayerSceneView.FAR, reach(player, Attribute.BLOCK_INTERACTION_RANGE));
            if (reset || moving || columns != null || range != reach) {
                targeted = null;
                reach = range;
                target = reach > 0 ? target(player) : null;
            }
            BoundingBox selected = target;
            if (actorLimit > 0 && (!mapView || reset || actorsDue(tick))) {
                if (reset || tick - actorTick >= scanTicks() || !localTerrain && (Math.abs(yaw - lastYaw) > 10 || Math.abs(pitch - lastPitch) > 8)
                        || Math.abs(x - lastX) + Math.abs(y - lastY) + Math.abs(z - lastZ) > 2) selectActors(player, tick, true);
                else if (!arrivals.isEmpty()) selectActors(player, tick, false);
                arrivals.clear();
                selected = actors(player, tick);
                if (mapView) mapActors = new MapActors(tick, List.copyOf(nearby), List.copyOf(recording.sight));
            }
            var candidates = mapActors == null ? List.copyOf(nearby) : mapActors.actors;
            var sight = mapActors == null ? List.copyOf(recording.sight) : mapActors.sight;
            var effects = encoder.record(player, nx, ny, nz, candidates, reset);
            List<Position> open = List.of();
            for (var chest : openChests) {
                if (!chest.world.equals(worldId) || Math.abs(chest.first.x - x) > RADIUS + 2 || Math.abs(chest.first.z - z) > RADIUS + 2) continue;
                if (open.isEmpty()) open = new ArrayList<>();
                open.add(chest.first);
                if (chest.second != null) open.add(chest.second);
            }
            var input = new RecordedScene.Input(world.getName(), tick, epoch, player.getPlayerTime(), world.getGameTime(), nx, ny, nz,
                    yaw, pitch, height, minHeight, maxHeight, world.hasSkyLight(), resetTerrain, reset, moving, targeted,
                    selected == null ? null : new RecordedScene.Box(selected), List.copyOf(open), candidates, sight, effects);
            if (mapView) skyDue = tick + (reset ? 1 : 200);
            checkpoint = resetTerrain = dirty = false;
            return new RecordedScene.Frame(input, columns);
        } finally {
            recording.finish();
        }
    }

    private int remap(Object value) {
        if (!(value instanceof List<?> ids)) return 0;
        int result = 0;
        for (Object id : ids) result |= encoder.actor(UUID.fromString((String) id));
        return result;
    }

    private List<Object> particles(Map<String, Object> events) {
        if (!(events.get("fx") instanceof List<?> rows) || !(events.get("sources") instanceof List<?> ids) || rows.size() != ids.size()) return List.of();
        var result = new ArrayList<Object>(rows.size());
        for (int i = 0; i < ids.size(); i++) {
            String id = (String) ids.get(i);
            if (id.isEmpty() || encoder.actor(UUID.fromString(id)) != 0) result.add(rows.get(i));
        }
        return result;
    }

    private final int[][] ranked = new int[3][MAX_ACTORS];
    private final int[] counts = new int[3];

    private boolean selectRecorded(RecordedScene.Input input) {
        nearby.clear();
        if (input.actors().size() > MAX_ACTORS * 6 || input.sight().size() != input.actors().size()) throw new IllegalArgumentException("Invalid Recorded Actors");
        Arrays.fill(counts, 0);
        for (int i = 0; i < input.actors().size(); i++) {
            var line = input.sight().get(i);
            int group = line.group();
            if (counts[group] >= actorLimit) continue;
            if (localTerrain) {
                int cx = (int) Math.floor(x + line.dx()) >> 4, cz = (int) Math.floor(z + line.dz()) >> 4;
                if (!line.distant() && (loadedChunks & 1L << ((cx & 7) * 8 + (cz & 7))) == 0) continue;
            } else if (line.distant()) {
                if (enclosed) continue;
            } else {
                if (recorded.column((int) Math.floor(x + line.dx()), (int) Math.floor(z + line.dz())) == null) continue;
                if (!visible(line.box().bounds()) && (enclosed || !clear(null, line.dx(), line.dy(), line.dz(), line.head(), line.middle()))) continue;
            }
            ranked[group][counts[group]++] = i;
        }
        int reserve = Math.min(counts[1] + counts[2], Math.max(1, actorLimit / 4));
        counts[0] = Math.min(counts[0], actorLimit - reserve);
        int space = actorLimit - counts[0];
        counts[1] = Math.min(counts[1], space - Math.min(counts[2], space / 2));
        counts[2] = Math.min(counts[2], space - counts[1]);
        boolean blocking = false;
        for (int group = 0; group < 3; group++) {
            for (int i = 0; i < counts[group]; i++) {
                int index = ranked[group][i];
                nearby.add(input.actors().get(index));
                blocking |= input.sight().get(index).blocking();
            }
        }
        return blocking;
    }

    private boolean clear(World world, double dx, double dy, double dz, double head, double middle) {
        double ox = 0, oy = 0, oz = 0;
        if (distance > 0) {
            double angle = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
            float depth = (float) Math.min(distance, clearance / (double) SCALE);
            ox = -Math.sin(angle) * Math.cos(tilt) * depth;
            oy = Math.sin(tilt) * depth;
            oz = Math.cos(angle) * Math.cos(tilt) * depth;
        }
        return contact(world, x + ox, centerY() + oy, z + oz, dx - ox, dy - oy + head, dz - oz, 1, Trace.ACTOR) > 1
                || middle >= 0 && contact(world, x + ox, centerY() + oy, z + oz, dx - ox, dy - oy + middle, dz - oz, 1, Trace.ACTOR) > 1;
    }

    private void projectTerrain(RecordedScene.Input input, List<TerrainRevision> columns, boolean reset) {
        if (reset) {
            allocate();
            recorded = new RecordedScene.Window();
            encoder.checkpoint();
            blocks = Map.of();
            Arrays.fill(samples, null);
            retained = false;
            if (!streaming) {
                distance = 0;
                aspect = PlayerSceneView.MAX_ASPECT;
            }
        }
        boolean compare = !reset && settled && !input.moving() && !retained;
        boolean changed = recorded.update(input, columns, compare ? checkedChunks : 0, compare ? loadedChunks : 0);
        boolean refresh = reset || columns != null || changed;
        if (refresh) revision++;
        if (reset || changed || input.moving() || retained || columns != null && !compare) {
            blocks = sweep(null, !refresh && input.moving());
            settled = refresh;
        } else if (refresh) {
            for (Sample cell : reached) cell.revision = revision;
        }
    }

    Map<String, Object> project(RecordedScene.Input input, List<TerrainRevision> columns) {
        boolean wasTraveling = traveling;
        traveling = streaming && !mapView && !localTerrain && epoch == input.epoch() && !input.checkpoint()
                && (x * SCALE != input.x() || y * SCALE != input.y() || z * SCALE != input.z());
        x = input.x() / (double) SCALE;
        y = input.y() / (double) SCALE;
        z = input.z() / (double) SCALE;
        yaw = input.yaw();
        pitch = input.pitch();
        eyeHeight = input.height();
        String delta = null;
        if (localTerrain) {
            if (sections == null || input.checkpoint() || input.reset() || epoch != input.epoch()) {
                encoder.checkpoint();
                sections = new PlayerSectionStream();
            }
            delta = sections.update(input, columns, reach);
            loadedChunks = sections.loaded();
            retained = sections.pending();
            clearance = (int) (MAX_DISTANCE * SCALE);
        } else if (mapView) clearance = cameraLimit;
        else projectTerrain(input, columns, recorded == null || input.checkpoint() || input.reset() || epoch != input.epoch());
        epoch = input.epoch();
        boolean blocking = selectRecorded(input);
        int hit = remap(input.effects().get("hit")), death = remap(input.effects().get("die"));
        var fx = particles(input.effects());
        var sounds = streaming ? input.effects().get("sounds") : null;
        BoundingBox selected = !blocking && input.outline() != null && (localTerrain || blocks.containsKey(input.target())) ? input.outline().bounds() : null;
        var frame = encoder.encode(id, input.world(), input.playerTime(), input.gameTime(), input.tick(), epoch, x, y, z, clearance,
                eyeHeight, eyeFluid, enclosed, selected, blocks, nearby);
        if (frame == null && (delta != null || wasTraveling || hit != 0 || death != 0 || !fx.isEmpty() || sounds != null)) {
            frame = new LinkedHashMap<>();
            frame.put("type", "player_scene");
            frame.put("v", id);
            frame.put("t", input.tick());
        }
        if (frame != null) {
            if (delta != null) frame.put("sections", delta);
            if (hit != 0) frame.put("hit", hit);
            if (death != 0) frame.put("die", death);
            if (!fx.isEmpty()) frame.put("fx", fx);
            if (sounds != null) frame.put("sounds", sounds);
            if (!streaming && input.checkpoint()) frame.put("terrainVisibility", 1);
            if (!streaming && input.reset()) frame.put("resetTerrain", true);
        }
        return frame;
    }

    private Map<Position, State> sweep(World world, boolean moving) {
        sweep++;
        originX = (int) Math.floor(x) - RADIUS;
        originY = (int) Math.floor(y) - RADIUS;
        originZ = (int) Math.floor(z) - RADIUS;
        minHeight = recorded.minY;
        maxHeight = recorded.maxY;
        checkedChunks = loadedChunks = 0;
        reached.clear();
        visible.clear();
        Arrays.fill(coverage, (byte) 0);
        Arrays.fill(roofs, Integer.MIN_VALUE);
        double angle = Math.toRadians(yaw);
        double tilt = Math.toRadians(pitch);
        double rise = Math.sin(tilt), run = Math.cos(tilt);
        double sin = Math.sin(angle), cos = Math.cos(angle);
        double depth = project(world, sin, cos, rise, run, true);
        if (streaming && firstPerson()) {
            surroundings(world);
            if (enclosed) {
                int bx = (int) Math.floor(x), by = (int) Math.floor(centerY()), bz = (int) Math.floor(z);
                enclosed = (recorded.column(bx, bz).light(bx, by, bz) >>> 4) == 0;
            }
        }
        if (enclosed) enclosed = !daylight(world);
        project(world, Math.sin(angle - YAW_MARGIN), Math.cos(angle - YAW_MARGIN), rise, run, false);
        project(world, Math.sin(angle + YAW_MARGIN), Math.cos(angle + YAW_MARGIN), rise, run, false);
        double eyeX = x - sin * run * depth, eyeY = centerY() + rise * depth, eyeZ = z + cos * run * depth;
        eyeFluid = immersed(world, eyeX, eyeY, eyeZ);
        expandReached(world);
        collectVisible(world);
        if (visible.size() > MAX_BLOCKS) rankVisible(eyeX, eyeY, eyeZ, sin, cos, rise, run, depth);
        return selectBlocks(world, moving);
    }

    private void surroundings(World world) {
        double eye = centerY();
        for (int i = -5; i <= 5; i++) {
            for (int j = -5; j <= 5; j++) {
                double u = i * .2, v = j * .2;
                double reach = enclosed && i % 2 == 0 && j % 2 == 0 ? PlayerSceneView.FAR : 5;
                for (int side = -1; side <= 1; side += 2) {
                    trace(world, x, eye, z, side, u, v, reach, true);
                    trace(world, x, eye, z, u, side, v, reach, true);
                    trace(world, x, eye, z, u, v, side, reach, true);
                }
            }
        }
    }

    private void expandReached(World world) {
        int count = reached.size();
        for (int i = 0; i < count; i++) {
            Sample cell = reached.get(i);
            if (cell.solid) continue;
            Position p = cell.position;
            int index = index(p.x, p.y, p.z);
            if (p.x > originX && p.x <= eyes.getMaxX()) visit(world, p.x - 1, p.y, p.z, index - SIDE * SIDE);
            if (p.x + 1 < originX + SIDE && p.x + 1 >= eyes.getMinX()) visit(world, p.x + 1, p.y, p.z, index + SIDE * SIDE);
            if (p.y > originY && p.y <= eyes.getMaxY()) visit(world, p.x, p.y - 1, p.z, index - SIDE);
            if (p.y + 1 < originY + SIDE && p.y + 1 >= eyes.getMinY()) visit(world, p.x, p.y + 1, p.z, index + SIDE);
            if (p.z > originZ && p.z <= eyes.getMaxZ()) visit(world, p.x, p.y, p.z - 1, index - 1);
            if (p.z + 1 < originZ + SIDE && p.z + 1 >= eyes.getMinZ()) visit(world, p.x, p.y, p.z + 1, index + 1);
        }
    }

    private void collectVisible(World world) {
        int left = (int) Math.floor(x), bottom = (int) Math.floor(y), back = (int) Math.floor(z);
        int right = left, top = bottom, front = back;
        for (Sample cell : reached) {
            Position p = cell.position;
            if (!cell.solid) {
                left = Math.min(left, p.x);
                bottom = Math.min(bottom, p.y);
                back = Math.min(back, p.z);
                right = Math.max(right, p.x);
                top = Math.max(top, p.y);
                front = Math.max(front, p.z);
            }
            if (cell.type == null) continue;
            if (cell.faces < 0) cell.faces = faces(world, cell);
            if (needed(cell)) visible.add(cell);
        }
        bounds.resize(left, bottom, back, right + 1, top + 1, front + 1);
    }

    private void rankVisible(double eyeX, double eyeY, double eyeZ, double sin, double cos, double rise, double run, double depth) {
        double slope = slope((float) depth);
        for (Sample cell : visible) {
            Position p = cell.position;
            double dx = p.x + .5 - eyeX, dy = p.y + .5 - eyeY, dz = p.z + .5 - eyeZ;
            double axial = dx * sin - dz * cos;
            double forward = axial * run - dy * rise;
            double width = Math.abs(dx * cos + dz * sin);
            double height = Math.abs(axial * rise + dy * run);
            boolean margin = forward < -1
                    || width > slope * aspect * forward + 1.5 || height > slope * forward + 1;
            double near = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
            cell.priority = streaming && firstPerson() && near <= 4 ? near - 5 : Math.max(0, forward) + (margin ? 64 : 0);
        }
        visible.sort(Comparator.comparingDouble(cell -> cell.priority));
    }

    private Map<Position, State> selectBlocks(World world, boolean moving) {
        int size = Math.min(visible.size(), MAX_BLOCKS);
        boolean same = size <= blocks.size();
        for (int i = 0; i < size; i++) {
            Sample cell = visible.get(i);
            Position p = cell.position;
            if (cell.state == null) cell.state = state(world, cell);
            cell.shown = sweep;
            if (same && !cell.state.equals(blocks.get(p))) same = false;
        }
        retained = false;
        if (moving && size < MAX_BLOCKS) {
            for (Position p : blocks.keySet()) {
                Sample cell = cached(p.x, p.y, p.z);
                if (cell == null || !cell.position.equals(p) || cell.shown != sweep - 1 || cell.revision < 0
                        || Math.abs(p.x - x) > RADIUS || Math.abs(p.y - y) > RADIUS || Math.abs(p.z - z) > RADIUS) continue;
                if (sample(world, p.x, p.y, p.z) != cell || cell.type == null) continue;
                if (cell.faces < 0) cell.faces = faces(world, cell);
                if (!needed(cell)) continue;
                if (cell.state == null) cell.state = state(world, cell);
                visible.add(cell);
                if (same && !cell.state.equals(blocks.get(p))) same = false;
                retained = true;
                if (++size == MAX_BLOCKS) break;
            }
        }
        if (same && blocks.size() == size) return blocks;
        Map<Position, State> found = LinkedHashMap.newLinkedHashMap(size);
        for (int i = 0; i < size; i++) {
            Sample cell = visible.get(i);
            found.put(cell.position, cell.state);
        }
        return found;
    }

    private static final int[] LIGHT_ORDER = {1, 4, 5, 2, 3, 0};
    private static final int[] FACE_X = {0, 0, 0, 0, -1, 1};
    private static final int[] FACE_Y = {-1, 1, 0, 0, 0, 0};
    private static final int[] FACE_Z = {0, 0, -1, 1, 0, 0};

    private State state(World world, Sample cell) {
        Position p = cell.position;
        int light = -1;
        long sides = 0;
        if (sampleLight) {
            if (cell.solid) {
                for (int face : LIGHT_ORDER) {
                    int x = p.x + FACE_X[face], y = p.y + FACE_Y[face], z = p.z + FACE_Z[face];
                    if (y < minHeight || !loaded(world, x, z)) continue;
                    var column = recorded.column(x, z);
                    var other = column.state(x, y, z);
                    if (other.collision() && other.solid()) continue;
                    int level = column.light(x, y, z);
                    level = (level & 240) | Math.max(level & 15, cell.fact.emission());
                    if (light < 0) light = level;
                    else sides |= (long) (level ^ light) << (face * 8);
                }
            }
            if (light < 0) light = recorded.light(p, cell.fact.emission(), cell.fluid != PlayerSceneView.AIR && cell.faces != 0);
        }
        return new State(cell.fact.name(), recorded.column(p.x, p.z).biome(p.x, p.y, p.z), cell.faces, light, recorded.open.contains(p), sides);
    }

    private boolean needed(Sample cell) {
        return cell.faces != 0 || cell.waterlogged || objects && cell.type == Material.BUBBLE_COLUMN;
    }

    private static int fluid(Sample cell) {
        if (cell.type == null) return PlayerSceneView.AIR;
        return switch (cell.type) {
            case LAVA -> PlayerSceneView.LAVA;
            case WATER, BUBBLE_COLUMN, KELP, KELP_PLANT, SEAGRASS, TALL_SEAGRASS -> PlayerSceneView.WATER;
            default -> PlayerSceneView.AIR;
        };
    }

    private int immersed(World world, double x, double y, double z) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        Sample cell = sample(world, bx, by, bz);
        int type = cell.fluid;
        if (type == PlayerSceneView.AIR) return type;
        int level = Math.max(0, cell.level(world));
        double height = (level >= 8 ? 8 : 8 - level) / 9.0;
        return y - by < height || sample(world, bx, by + 1, bz).fluid == type ? type : PlayerSceneView.AIR;
    }

    private double slope(float depth) {
        float fov = distance == 0 ? eyeFov : PlayerSceneView.fov(depth, (float) distance);
        return Math.tan(Math.toRadians(fov) * .5);
    }

    private double centerY() {
        return y + (eyeHeight == 0 ? CENTER_Y : eyeHeight / (double) SCALE);
    }

    private int clearance(World world, double dx, double dy, double dz, boolean central) {
        if (distance == 0) return (int) (MAX_DISTANCE * SCALE);
        double hit = distance + .25;
        for (int corner = 0; corner < 8; corner++) {
            double sx = x + ((corner & 1) == 0 ? -.1 : .1);
            double sy = centerY() + ((corner & 2) == 0 ? -.1 : .1);
            double sz = z + ((corner & 4) == 0 ? -.1 : .1);
            hit = Math.min(hit, contact(world, sx, sy, sz, dx, dy, dz, hit, Trace.CAMERA));
        }
        int limit = hit >= distance + .05 ? (int) (MAX_DISTANCE * SCALE) : Math.max(26, (int) Math.floor((hit - .05) * SCALE));
        if (central && limit > clearance && clearance < distance * SCALE && !releasing) {
            releasing = true;
            return clearance;
        }
        if (central) releasing = false;
        return limit;
    }

    private double project(World world, double sin, double cos, double rise, double run, boolean central) {
        double fx = sin * run, fz = -cos * run;
        int limit = streaming && central ? cameraLimit : clearance(world, -fx, rise, -fz, central);
        if (central) clearance = limit;
        float depth = (float) Math.min(distance, limit / (double) SCALE);
        double eyeX = x - fx * depth, eyeY = centerY() + rise * depth, eyeZ = z - fz * depth;
        if (central) {
            eyes.resize(eyeX, eyeY, eyeZ, eyeX, eyeY, eyeZ);
            enclosed = sampleLight && recorded.sky && covered(world, (int) Math.floor(eyeX), (int) Math.floor(eyeY), (int) Math.floor(eyeZ));
            if (enclosed) Arrays.fill(sight, Integer.MIN_VALUE);
        } else eyes.union(eyeX, eyeY, eyeZ);
        double slope = slope(depth);
        double width = slope * aspect + .07, height = slope + .10;
        double far = depth + PlayerSceneView.FAR;
        double density = Math.min(central ? 3 : 1.5, (central ? 17 : 8.5) / (far * height));
        int rows = (int) Math.ceil(2 * height * far * density);
        int columns = (int) Math.ceil(2 * width * far * density);
        if (central) {
            rows += rows & 1;
            columns += columns & 1;
        }
        for (int row = 0; row <= rows; row++) {
            double v = height * (2.0 * row / rows - 1);
            double forward = run + rise * v;
            for (int column = 0; column <= columns; column++) {
                double u = width * (2.0 * column / columns - 1);
                boolean primary = central && Math.abs(u) <= slope * aspect && Math.abs(v) <= slope;
                trace(world, eyeX, eyeY, eyeZ, forward * sin + cos * u, -rise + run * v, -forward * cos + sin * u, far, primary);
            }
        }
        return depth;
    }

    private boolean covered(World world, int bx, int by, int bz) {
        if (by < minHeight || by >= maxHeight || !loaded(world, bx, bz)) return false;
        int i = (bx - originX) * SIDE + bz - originZ;
        if (roofs[i] == Integer.MIN_VALUE) {
            roofs[i] = recorded.roof(bx, bz);
        }
        return roofs[i] > by;
    }

    private boolean daylight(World world) {
        for (int i = 0; i < sight.length; i++) {
            int by = sight[i];
            if (by == Integer.MIN_VALUE) continue;
            if (by >= maxHeight) return true;
            if (by < minHeight) continue;
            int bx = originX + i / SIDE, bz = originZ + i % SIDE;
            if (loaded(world, bx, bz) && (recorded.column(bx, bz).light(bx, by, bz) >>> 4) == 15) return true;
        }
        return false;
    }

    private enum Trace { ACTOR, CAMERA, OUTLINE }

    private double contact(World world, double sx, double sy, double sz, double dx, double dy, double dz, double far, Trace trace) {
        int bx = (int) Math.floor(sx), by = (int) Math.floor(sy), bz = (int) Math.floor(sz);
        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        double strideX = Math.abs(1 / dx), strideY = Math.abs(1 / dy), strideZ = Math.abs(1 / dz);
        double crossX = dx == 0 ? Double.POSITIVE_INFINITY : (dx > 0 ? bx + 1 - sx : sx - bx) * strideX;
        double crossY = dy == 0 ? Double.POSITIVE_INFINITY : (dy > 0 ? by + 1 - sy : sy - by) * strideY;
        double crossZ = dz == 0 ? Double.POSITIVE_INFINITY : (dz > 0 ? bz + 1 - sz : sz - bz) * strideZ;
        double near = 0;
        int chunkX = Integer.MIN_VALUE, chunkZ = Integer.MIN_VALUE;
        TerrainRevision column = null;
        while (near <= far) {
            if (trace == Trace.OUTLINE) {
                if (column == null || column.x() != bx >> 4 || column.z() != bz >> 4) {
                    column = recording.column(bx >> 4, bz >> 4);
                    if (column == null) return Double.POSITIVE_INFINITY;
                }
                var state = column.state(bx, by, bz);
                if (state.collision() && state.solid()) return Double.POSITIVE_INFINITY;
                if (!state.air() && state.type() != Material.WATER && state.type() != Material.LAVA && state.type() != Material.BUBBLE_COLUMN) return near;
            } else if (trace == Trace.ACTOR) {
                if (chunkX != bx >> 4 || chunkZ != bz >> 4) {
                    chunkX = bx >> 4;
                    chunkZ = bz >> 4;
                    if (recorded != null ? recorded.column(bx, bz) == null
                            : !world.isChunkLoaded(chunkX, chunkZ) || recording != null && !recording.sent(chunkX, chunkZ)) return near;
                }
                if (by >= minHeight && by < maxHeight && (recorded == null ? world.getType(bx, by, bz).isOccluding() : recorded.column(bx, bz).state(bx, by, bz).opaque())) return near;
            } else if (recording != null ? recording.blocked(bx, by, bz) : sample(world, bx, by, bz).collision) return near;
            if (crossX <= crossY && crossX <= crossZ) {
                near = crossX;
                crossX += strideX;
                bx += stepX;
            } else if (crossY <= crossZ) {
                near = crossY;
                crossY += strideY;
                by += stepY;
            } else {
                near = crossZ;
                crossZ += strideZ;
                bz += stepZ;
            }
        }
        return Double.POSITIVE_INFINITY;
    }

    private void trace(World world, double sx, double sy, double sz, double dx, double dy, double dz, double far, boolean primary) {
        int bx = (int) Math.floor(sx), by = (int) Math.floor(sy), bz = (int) Math.floor(sz);
        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        double strideX = Math.abs(1 / dx), strideY = Math.abs(1 / dy), strideZ = Math.abs(1 / dz);
        double crossX = dx == 0 ? Double.POSITIVE_INFINITY : (dx > 0 ? bx + 1 - sx : sx - bx) * strideX;
        double crossY = dy == 0 ? Double.POSITIVE_INFINITY : (dy > 0 ? by + 1 - sy : sy - by) * strideY;
        double crossZ = dz == 0 ? Double.POSITIVE_INFINITY : (dz > 0 ? bz + 1 - sz : sz - bz) * strideZ;
        if (bx < originX || bx >= originX + SIDE || by < originY || by >= originY + SIDE || bz < originZ || bz >= originZ + SIDE) return;
        int index = index(bx, by, bz);
        int endX = originX + (stepX > 0 ? SIDE : -1);
        int endY = originY + (stepY > 0 ? SIDE : -1);
        int endZ = originZ + (stepZ > 0 ? SIDE : -1);
        double near = 0;
        boolean extended = false;
        while (near <= far) {
            if (visit(world, bx, by, bz, index) == SOLID) return;
            if (primary) {
                if (enclosed) {
                    int column = (bx - originX) * SIDE + bz - originZ;
                    sight[column] = Math.max(sight[column], by);
                }
                if (!extended && far >= PlayerSceneView.FAR && crossX > far && crossY > far && crossZ > far && covered(world, bx, by, bz)) {
                    far = RADIUS / Math.sqrt(dx * dx + dy * dy + dz * dz);
                    extended = true;
                }
            }
            if (crossX <= crossY && crossX <= crossZ) {
                near = crossX;
                crossX += strideX;
                bx += stepX;
                if (bx == endX) break;
                index += stepX * SIDE * SIDE;
            } else if (crossY <= crossZ) {
                near = crossY;
                crossY += strideY;
                by += stepY;
                if (by == endY) break;
                index += stepY * SIDE;
            } else {
                near = crossZ;
                crossZ += strideZ;
                bz += stepZ;
                if (bz == endZ) break;
                index += stepZ;
            }
        }
    }

    private byte visit(World world, int bx, int by, int bz, int index) {
        if (coverage[index] != 0) return coverage[index];
        Sample cell = sample(world, bx, by, bz);
        if (cell.position != null) reached.add(cell);
        return coverage[index] = cell.solid ? SOLID : OPEN;
    }

    private int index(int bx, int by, int bz) {
        return ((bx - originX) * SIDE + by - originY) * SIDE + bz - originZ;
    }

    private boolean loaded(World world, int bx, int bz) {
        int chunkX = bx >> 4, chunkZ = bz >> 4;
        long bit = 1L << ((chunkX & 7) * 8 + (chunkZ & 7));
        if ((checkedChunks & bit) == 0) {
            checkedChunks |= bit;
            if (recorded.column(bx, bz) != null) loadedChunks |= bit;
        }
        return (loadedChunks & bit) != 0;
    }

    private static int row(int bx, int by) {
        return Math.floorMod(bx, SIDE) * SIDE + Math.floorMod(by, SIDE);
    }

    private Sample cached(int bx, int by, int bz) {
        Sample[] row = samples[row(bx, by)];
        return row == null ? null : row[Math.floorMod(bz, SIDE)];
    }

    private Sample sample(World world, int bx, int by, int bz) {
        if (by < minHeight || by >= maxHeight) return Sample.VOID;
        if (!loaded(world, bx, bz)) return Sample.UNLOADED;
        int index = row(bx, by);
        Sample[] row = samples[index];
        if (row == null) samples[index] = row = new Sample[SIDE];
        int slot = Math.floorMod(bz, SIDE);
        Sample cell = row[slot];
        if (cell == null || cell.position.x != bx || cell.position.y != by || cell.position.z != bz) {
            row[slot] = cell = new Sample(new Position(bx, by, bz), false);
        }
        if (cell.sweep != sweep && cell.sweep != sweep - 1 && cell.fluid != PlayerSceneView.AIR && (waterFaces || !cell.waterlogged)) {
            cell.faces = -1;
            cell.state = null;
        }
        cell.sweep = sweep;
        if (cell.revision != revision) {
            var fact = recorded.column(bx, bz).state(bx, by, bz);
            cell.fact = fact;
            Material type = fact.type();
            cell.type = fact.air() || type == Material.BARRIER || type == Material.LIGHT || type == Material.STRUCTURE_VOID ? null : type;
            cell.fluid = cell.type == null ? PlayerSceneView.AIR : fact.waterlogged() ? PlayerSceneView.WATER : fluid(cell);
            boolean liquid = type == Material.WATER || type == Material.LAVA || type == Material.BUBBLE_COLUMN;
            cell.waterlogged = !liquid && cell.fluid == PlayerSceneView.WATER;
            cell.faces = liquid || waterFaces && cell.waterlogged ? -1 : 63;
            cell.collision = cell.type != null && !liquid && fact.collision();
            cell.solid = cell.collision && fact.solid();
            cell.state = null;
            cell.revision = revision;
        }
        return cell;
    }

    private int faces(World world, Sample cell) {
        Position p = cell.position;
        int faces = 0;
        if (exposed(world, cell, p.x, p.y - 1, p.z, -1)) faces |= 1;
        if (exposed(world, cell, p.x, p.y + 1, p.z, -1)) faces |= 2;
        int level = (faces & 2) == 0 ? -1 : Math.max(0, cell.level(world));
        if (exposed(world, cell, p.x, p.y, p.z - 1, level)) faces |= 4;
        if (exposed(world, cell, p.x, p.y, p.z + 1, level)) faces |= 8;
        if (exposed(world, cell, p.x - 1, p.y, p.z, level)) faces |= 16;
        if (exposed(world, cell, p.x + 1, p.y, p.z, level)) faces |= 32;
        return faces;
    }

    private boolean exposed(World world, Sample cell, int bx, int by, int bz, int level) {
        Sample other = sample(world, bx, by, bz);
        if (other.solid) return false;
        if (other.fluid != cell.fluid || !waterFaces && other.waterlogged) return true;
        if (level < 0 || other.position == null) return false;
        int adjacent = other.level(world);
        return adjacent > 0 && adjacent < 8 && (level >= 8 || level < adjacent);
    }

    private static double reach(Player player, Attribute attribute) {
        var value = player.getAttribute(attribute);
        return value == null ? 0 : value.getValue();
    }

    private BoundingBox target(Player player) {
        Location start = player.getEyeLocation();
        World world = player.getWorld();
        direction = start.getDirection();
        if (localTerrain && contact(world, start.getX(), start.getY(), start.getZ(),
                direction.getX(), direction.getY(), direction.getZ(), reach, Trace.OUTLINE) > reach) return null;
        double endX = start.getX() + direction.getX() * reach, endZ = start.getZ() + direction.getZ() * reach;
        int maxX = (int) Math.floor(Math.max(start.getX(), endX) + 1) >> 4;
        int maxZ = (int) Math.floor(Math.max(start.getZ(), endZ) + 1) >> 4;
        for (int bx = (int) Math.floor(Math.min(start.getX(), endX) - 1) >> 4; bx <= maxX; bx++) {
            for (int bz = (int) Math.floor(Math.min(start.getZ(), endZ) - 1) >> 4; bz <= maxZ; bz++) {
                if (!world.isChunkLoaded(bx, bz)) return null;
            }
        }
        var hit = world.rayTraceBlocks(start, direction, reach);
        Block block = hit == null ? null : hit.getHitBlock();
        if (block == null) return null;
        Position hitCell = new Position(block.getX(), block.getY(), block.getZ());
        if (!recording.sent(block.getX() >> 4, block.getZ() >> 4)) return null;
        targeted = hitCell;
        eye = start.toVector();
        entityLimit = Math.min(eye.distance(hit.getHitPosition()), reach(player, Attribute.ENTITY_INTERACTION_RANGE));
        BoundingBox shape = block.getBoundingBox();
        return shape.getVolume() > 0 ? shape : null;
    }

    static boolean shown(Player player, Entity entity) {
        return entity != player && entity.isValid() && !entity.isDead() && !entity.isInvisible() && entity.getWorld() == player.getWorld()
                && !(entity instanceof Player other && other.getGameMode() == GameMode.SPECTATOR) && player.canSee(entity) && entity.isTrackedBy(player);
    }

    private boolean supported(Entity entity) {
        if (mapView && entity instanceof Player) return false;
        return entity instanceof LivingEntity || displays && (entity instanceof ItemDisplay || entity instanceof BlockDisplay)
                || objects && (entity instanceof Projectile || entity instanceof TNTPrimed || entity instanceof Item
                || entity instanceof EnderSignal || entity instanceof OminousItemSpawner);
    }

    private static final class Candidates {
        final Entity[] entities = new Entity[MAX_ACTORS * 2];
        final double[] priorities = new double[entities.length];
        int size;

        void truncate(int count) {
            Arrays.fill(entities, count, size, null);
            size = count;
        }

        void add(Entity entity, double distance) {
            int index = size;
            if (index == entities.length && distance >= priorities[index - 1]) return;
            while (index > 0 && distance < priorities[index - 1]) index--;
            int shift = Math.min(size, entities.length - 1) - index;
            if (shift > 0) {
                System.arraycopy(priorities, index, priorities, index + 1, shift);
                System.arraycopy(entities, index, entities, index + 1, shift);
            }
            priorities[index] = distance;
            entities[index] = entity;
            if (size < entities.length) size++;
        }
    }

    private static double extent(double forward, double spread) {
        return Math.min(LANDSCAPE_RANGE, Math.max(0, forward + spread) * LANDSCAPE_RANGE + 4);
    }

    private void selectActors(Player player, int tick, boolean refresh) {
        if (refresh) {
            actorTick = tick;
            lastYaw = yaw;
            lastPitch = pitch;
            lastX = x;
            lastY = y;
            lastZ = z;
            mobs.truncate(0);
            shots.truncate(0);
            drops.truncate(0);
        }
        World world = player.getWorld();
        double angle = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
        double sin = Math.sin(angle), cos = Math.cos(angle), rise = Math.sin(tilt), run = Math.cos(tilt);
        float depth = (float) Math.min(distance, clearance / (double) SCALE);
        double cx = x - sin * run * depth, cy = centerY() + rise * depth, cz = z + cos * run * depth;
        double slope = slope(depth);
        double width = slope * aspect + .12, height = slope + .10;
        if (mapView) {
            bounds.resize(cx - PARTICLE_RANGE, cy - PARTICLE_RANGE, cz - PARTICLE_RANGE,
                    cx + PARTICLE_RANGE, cy + PARTICLE_RANGE, cz + PARTICLE_RANGE);
        } else if (!enclosed) {
            double sx = Math.abs(cos) * width + Math.abs(sin * rise) * height, sy = run * height;
            double sz = Math.abs(sin) * width + Math.abs(cos * rise) * height;
            bounds.resize(cx - extent(-sin * run, sx), cy - extent(rise, sy), cz - extent(cos * run, sz),
                    cx + extent(sin * run, sx), cy + extent(-rise, sy), cz + extent(-cos * run, sz));
        }
        if (localTerrain) {
            int range = RADIUS + 1;
            bounds.union(x - range, y - range, z - range).union(x + range, y + range, z + range);
        }
        Collection<Entity> entities = refresh ? world.getNearbyEntities(bounds, this::supported) : arrivals;
        for (Entity entity : entities) {
            entity.getLocation(look);
            double dx = look.getX() - cx, dy = look.getY() + entity.getHeight() * .5 - cy, dz = look.getZ() - cz;
            double radius = entity.getWidth() + entity.getHeight() * .5;
            if (entity instanceof Display) radius = Math.max(radius, 2);
            double distance = dx * dx + dy * dy + dz * dz;
            if (mapView) {
                if (distance > PARTICLE_RANGE * PARTICLE_RANGE) continue;
            } else if (!localTerrain || recording.distant(look.getX() - x, look.getZ() - z) || Math.abs(look.getY() - y) > RADIUS + 1) {
                if (distance > LANDSCAPE_RANGE * LANDSCAPE_RANGE) continue;
                double axial = dx * sin - dz * cos;
                double forward = axial * run - dy * rise + radius;
                if (forward < 0 || Math.abs(dx * cos + dz * sin) > forward * width + radius
                        || Math.abs(axial * rise + dy * run) > forward * height + radius) continue;
            }
            if (!shown(player, entity)) continue;
            Candidates group = entity instanceof LivingEntity ? mobs : entity instanceof Item || entity instanceof Display ? drops : shots;
            if (localTerrain) {
                double px = look.getX() - x, py = look.getY() - y, pz = look.getZ() - z;
                distance = px * px + py * py + pz * pz;
            }
            group.add(entity, distance);
        }
        if (refresh) filter(mobs, player, tick);
        if (objects) {
            filter(shots, player, tick);
            filter(drops, player, tick);
        }
    }

    private void filter(Candidates group, Player player, int tick) {
        int count = 0;
        for (int i = 0; i < group.size; i++) {
            Entity entity = group.entities[i];
            if (entity instanceof ItemDisplay item && appearance.display(item, player, tick).stack().getType().isAir()
                    || entity instanceof BlockDisplay block && block.getBlock().getMaterial().isAir()) continue;
            group.entities[count] = entity;
            group.priorities[count++] = group.priorities[i];
        }
        group.truncate(count);
    }

    private BoundingBox actors(Player player, int tick) {
        BoundingBox selected = target;
        flying = false;
        int livingCount = mobs.size, shotCount = shots.size, dropCount = drops.size;
        int count = 0;
        if (mapView) Arrays.fill(counts, 0);
        for (int i = 0; i < livingCount + shotCount + dropCount; i++) {
            int group = i < livingCount ? 0 : i < livingCount + shotCount ? 1 : 2;
            if (mapView && counts[group] >= actorLimit) continue;
            Entity entity = i < livingCount ? mobs.entities[i] : i < livingCount + shotCount ? shots.entities[i - livingCount]
                    : drops.entities[i - livingCount - shotCount];
            if (!shown(player, entity)) continue;
            boolean blocking = entity instanceof LivingEntity && selected != null && entity.getBoundingBox().rayTrace(eye, direction, entityLimit) != null;
            if (entity instanceof Projectile && !(entity instanceof AbstractArrow arrow && arrow.isInBlock())
                    || entity instanceof TNTPrimed && !entity.isOnGround()) flying = true;
            entity.getLocation(look);
            boolean baby = entity instanceof Ageable ageable && !ageable.isAdult();
            String type = entity.getType().getKey().toString();
            String name = entity instanceof Player ? entity.getName() : "";
            float body = entity instanceof LivingEntity living ? living.getBodyYaw() : look.getYaw();
            int rotation = angle(body) | angle(look.getYaw() - body) << 8 | angle(look.getPitch()) << 16;
            long ax = Math.round(look.getX() * SCALE), ay = Math.round(look.getY() * SCALE), az = Math.round(look.getZ() * SCALE);
            double eyeY = centerY();
            double dx = look.getX() - x, dy = look.getY() - eyeY, dz = look.getZ() - z;
            if (mapView && dx * dx + dy * dy + dz * dz > PARTICLE_RANGE * PARTICLE_RANGE) continue;
            double head = entity instanceof LivingEntity living ? living.getEyeHeight() : entity.getHeight() * .5;
            if (!recording.sent(look.getBlockX() >> 4, look.getBlockZ() >> 4)) continue;
            if (preview != null && !recording.sent((int) Math.floorDiv(ax, 16L * SCALE), (int) Math.floorDiv(az, 16L * SCALE))) continue;
            double middle = entity instanceof LivingEntity ? entity.getHeight() * .4 : -1;
            boolean distant = mapView || recording.distant(dx, dz) || localTerrain && Math.abs(look.getY() - y) > 24;
            if (distant && !clear(player.getWorld(), dx, dy, dz, head, middle)) continue;
            Actor old = count < nearby.size() ? nearby.get(count) : null;
            List<Object> traits = entity instanceof LivingEntity living ? appearance.read(living, type, old == null ? List.of() : old.traits)
                    : appearance.object(entity, player, tick);
            if (traits == null) continue;
            if (mapView) counts[group]++;
            BoundingBox box = entity.getBoundingBox();
            if (entity instanceof Display) box.expand(1);
            recording.sight.add(new RecordedScene.Sight(new RecordedScene.Box(box), group, blocking, distant, dx, dy, dz, head, middle));
            UUID uuid = entity.getUniqueId();
            if (old == null || !old.id.equals(uuid) || old.x != ax || old.y != ay || old.z != az || old.rotation != rotation
                    || old.baby != baby || !old.name.equals(name) || !old.type.equals(type) || old.traits != traits) {
                Actor actor = new Actor(uuid, type, name, ax, ay, az, rotation, baby, traits);
                if (old == null) nearby.add(actor);
                else nearby.set(count, actor);
            }
            count++;
        }
        while (nearby.size() > count) nearby.removeLast();
        if (objects) appearance.prune(tick);
        return selected;
    }

    private static int angle(float degrees) {
        return Math.round(degrees * 256 / 360) & 255;
    }

    private boolean visible(BoundingBox box) {
        for (int bx = Math.max(originX, (int) Math.floor(box.getMinX())); bx < Math.min(originX + SIDE, box.getMaxX()); bx++) {
            for (int by = Math.max(originY, (int) Math.floor(box.getMinY())); by < Math.min(originY + SIDE, box.getMaxY()); by++) {
                for (int bz = Math.max(originZ, (int) Math.floor(box.getMinZ())); bz < Math.min(originZ + SIDE, box.getMaxZ()); bz++) {
                    if (coverage[index(bx, by, bz)] == OPEN) return true;
                }
            }
        }
        return false;
    }

    private static final class Sample {
        static final Sample UNLOADED = new Sample(null, true);
        static final Sample VOID = new Sample(null, false);
        final Position position;
        int revision, sweep, shown;
        double priority;
        int faces, fluid;
        Material type;
        TerrainRevision.State fact;
        boolean solid, collision, waterlogged;
        State state;

        Sample(Position position, boolean solid) {
            this.position = position;
            this.solid = solid;
            this.collision = solid;
        }

        int level(World world) { return fact == null ? -1 : fact.level(); }
    }

    record Position(int x, int y, int z) {}
    record OpenChest(UUID world, Position first, Position second) {}
    record State(String block, String biome, int faces, int light, boolean open, long sides) {
        State(String block, String biome, int faces, int light, boolean open) {
            this(block, biome, faces, light, open, 0);
        }
    }
    record Actor(UUID id, String type, String name, long x, long y, long z, int rotation, boolean baby, List<Object> traits) {}
}
