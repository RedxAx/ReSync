package restudio.resync.modules;

import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockSupport;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Chest;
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
import static restudio.resync.protocol.PlayerSceneView.SCALE;

final class PlayerPreviewScene {
    private static final double YAW_MARGIN = Math.toRadians(11);
    private static final int RADIUS = PlayerSceneView.CAVE_RANGE;
    private static final int SIDE = 2 * RADIUS + 1;
    private static final byte OPEN = 1;
    private static final byte SOLID = 2;
    private final String id;
    private final byte[] coverage = new byte[SIDE * SIDE * SIDE];
    private final int[] roofs = new int[SIDE * SIDE];
    private final int[] sight = new int[SIDE * SIDE];
    private final Sample[] samples = new Sample[coverage.length];
    private final LinkedHashMap<BlockData, Boolean> fullBlocks = new LinkedHashMap<>();
    private final List<List<Sample>> residents = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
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
    private boolean lastEnclosed;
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
    private int blockTick, audit, revision, sweep, actorTick, clearance, eyeHeight;
    private boolean dirty, releasing, retained, missing;
    private boolean relit, enclosed;

    PlayerPreviewScene(String id, boolean compactCells, boolean sampleLight, boolean waterFaces, Collection<OpenChest> openChests, int actorLimit, boolean objects, boolean displays) {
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

    boolean firstPerson() { return distance == 0; }

    PlayerSceneEncoder encoder() { return encoder; }

    void checkpoint() {
        encoder.checkpoint();
        dirty = true;
    }

    boolean dirty() { return dirty || encoder.pending() || flying || !arrivals.isEmpty(); }

    void spawned(Entity entity) {
        if (!objects || arrivals.size() >= actorLimit || !entity.getWorld().getUID().equals(worldId)) return;
        entity.getLocation(look);
        if (Math.abs(look.getX() - x) <= LANDSCAPE_RANGE && Math.abs(look.getY() - y) <= LANDSCAPE_RANGE
                && Math.abs(look.getZ() - z) <= LANDSCAPE_RANGE) arrivals.add(entity);
    }

    void lidChanged(OpenChest chest) {
        if (!chest.world.equals(worldId)) return;
        Position first = chest.first, second = chest.second;
        invalidate(first.x, first.y, first.z);
        if (second != null) invalidate(second.x, second.y, second.z);
    }

    void changed(Block block) {
        if (worldId == null || !worldId.equals(block.getWorld().getUID())) return;
        int bx = block.getX(), by = block.getY(), bz = block.getZ();
        if (bx >= originX && bx < originX + SIDE && bz >= originZ && bz < originZ + SIDE) {
            int roof = roofs[(bx - originX) * SIDE + bz - originZ];
            if (roof != Integer.MIN_VALUE && by >= roof) dirty = true;
        }
        if (bx < originX - 1 || bx > originX + SIDE || by < originY - 1 || by > originY + SIDE || bz < originZ - 1 || bz > originZ + SIDE) return;
        invalidate(bx, by, bz);
        invalidate(bx - 1, by, bz);
        invalidate(bx + 1, by, bz);
        invalidate(bx, by - 1, bz);
        invalidate(bx, by + 1, bz);
        invalidate(bx, by, bz - 1);
        invalidate(bx, by, bz + 1);
    }

    private void invalidate(int bx, int by, int bz) {
        Sample cell = samples[slot(bx, by, bz)];
        if (cell == null || cell.position.x != bx || cell.position.y != by || cell.position.z != bz) return;
        cell.revision = -1;
        dirty |= cell.sweep == sweep;
    }

    Map<String, Object> capture(Player player, int tick, long motionEpoch, double px, double py, double pz) {
        px = Math.round(px * SCALE) / (double) SCALE;
        py = Math.round(py * SCALE) / (double) SCALE;
        pz = Math.round(pz * SCALE) / (double) SCALE;
        World world = player.getWorld();
        boolean reset = epoch != motionEpoch || !world.getUID().equals(worldId);
        relit = false;
        boolean resetView = reset || (distance == 0) != (eyeHeight > 0);
        boolean scan = resetView || dirty || retained || releasing || x != px || y != py || z != pz;
        if (resetView) {
            clearance = (int) (MAX_DISTANCE * SCALE);
            releasing = false;
        }
        boolean moving = x != px || y != py || z != pz || dirty;
        if (distance == 0) {
            player.getLocation(look);
            double angle = look.getYaw() + 180.0, tilt = look.getPitch();
            int height = Math.max(1, (int) Math.round(player.getEyeHeight() * SCALE));
            moving |= yaw != angle || pitch != tilt || eyeHeight != height;
            scan |= moving;
            yaw = angle;
            pitch = tilt;
            eyeHeight = height;
        } else eyeHeight = 0;
        if (reset) {
            if (worldId != null) {
                Arrays.fill(samples, null);
                for (List<Sample> bucket : residents) bucket.clear();
                nearby.clear();
                blocks = Map.of();
            }
            revision++;
            missing = false;
            blockTick = tick;
            worldId = world.getUID();
        } else if (tick - blockTick >= 2) {
            int rounds = Math.min(4, (tick - blockTick) / 2);
            blockTick = tick - ((tick - blockTick) & 1);
            checkedChunks = loadedChunks = 0;
            boolean refresh = false;
            for (int i = 0; i < rounds; i++) {
                refresh |= !current(world, residents.get(audit));
                audit = (audit + 1) & 3;
                if (audit == 0 && missing) refresh = true;
            }
            if (refresh) {
                revision++;
                missing = false;
                scan = true;
            }
            scan |= dirty;
        }
        if (!scan && !relit && nearby.isEmpty() && tick - actorTick < 4 && !encoder.pending() && arrivals.isEmpty()) return null;
        x = px;
        y = py;
        z = pz;
        epoch = motionEpoch;
        dirty = false;
        if (scan) blocks = sweep(world, moving && !resetView);
        double range = sampleLight && eyeHeight > 0 && player.getGameMode() != GameMode.SPECTATOR
                ? Math.min(PlayerSceneView.FAR, reach(player, Attribute.BLOCK_INTERACTION_RANGE)) : 0;
        if (scan || range != reach) {
            reach = range;
            target = reach > 0 ? target(player) : null;
        }
        if (resetView || tick - actorTick >= 4 || enclosed != lastEnclosed || Math.abs(yaw - lastYaw) > 10 || Math.abs(pitch - lastPitch) > 8
                || Math.abs(x - lastX) + Math.abs(y - lastY) + Math.abs(z - lastZ) > 2) {
            selectActors(player, tick, true);
            arrivals.clear();
        } else if (!arrivals.isEmpty()) {
            selectActors(player, tick, false);
            arrivals.clear();
        }
        BoundingBox selected = actors(player, tick);
        return encoder.encode(id, world.getName(), player.getPlayerTime(), world.getGameTime(), tick, epoch, x, y, z, clearance, eyeHeight, eyeFluid, enclosed, selected, blocks, nearby);
    }

    private boolean current(World world, List<Sample> bucket) {
        boolean valid = true;
        for (int i = bucket.size() - 1; i >= 0; i--) {
            Sample cell = bucket.get(i);
            if (samples[cell.slot] != cell || !required(cell)) {
                if (samples[cell.slot] == cell) samples[cell.slot] = null;
                int last = bucket.size() - 1;
                if (last != i) bucket.set(i, bucket.get(last));
                bucket.remove(last);
                continue;
            }
            if (!valid || cell.revision < 0) continue;
            Position p = cell.position;
            if (!loaded(world, p.x, p.z)) valid = false;
            else if (cell.block != null) valid = cell.block.equals(world.getBlockData(p.x, p.y, p.z));
            else valid = material(world, p.x, p.y, p.z) == cell.type;
            if (valid && cell.state != null) valid = cell.state.biome.equals(world.getBiome(p.x, p.y, p.z));
            if (valid && sampleLight && cell.shown == sweep && cell.state != null) {
                Position anchor = cell.lightAt;
                if (!loaded(world, anchor.x, anchor.z)) {
                    valid = false;
                    continue;
                }
                int light = light(world, cell);
                if (light != cell.state.light) {
                    if ((light >>> 4) != (cell.state.light >>> 4)) dirty = true;
                    if (!relit) {
                        blocks = new LinkedHashMap<>(blocks);
                        relit = true;
                    }
                    cell.state = new State(cell.state.block, cell.state.biome, cell.faces, light, cell.state.open);
                    blocks.put(p, cell.state);
                }
            }
        }
        return valid;
    }

    private boolean required(Sample cell) {
        if (cell.sweep == sweep) return true;
        if (!cell.boundary) return false;
        Position p = cell.position;
        return fluid(p.x - 1, p.y, p.z) || fluid(p.x + 1, p.y, p.z) || fluid(p.x, p.y - 1, p.z)
                || fluid(p.x, p.y + 1, p.z) || fluid(p.x, p.y, p.z - 1) || fluid(p.x, p.y, p.z + 1);
    }

    private boolean fluid(int x, int y, int z) {
        Sample other = samples[slot(x, y, z)];
        return other != null && other.sweep == sweep && other.position.x == x && other.position.y == y && other.position.z == z
                && other.fluid != PlayerSceneView.AIR;
    }

    private Map<Position, State> sweep(World world, boolean moving) {
        sweep++;
        originX = (int) Math.floor(x) - RADIUS;
        originY = (int) Math.floor(y) - RADIUS;
        originZ = (int) Math.floor(z) - RADIUS;
        minHeight = world.getMinHeight();
        maxHeight = world.getMaxHeight();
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
        if (enclosed) enclosed = !daylight(world);
        project(world, Math.sin(angle - YAW_MARGIN), Math.cos(angle - YAW_MARGIN), rise, run, false);
        project(world, Math.sin(angle + YAW_MARGIN), Math.cos(angle + YAW_MARGIN), rise, run, false);
        double eyeX = x - sin * run * depth, eyeY = centerY() + rise * depth, eyeZ = z + cos * run * depth;
        eyeFluid = immersed(world, eyeX, eyeY, eyeZ);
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
        if (visible.size() > MAX_BLOCKS) {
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
                cell.priority = Math.max(0, forward) + (margin ? 64 : 0);
            }
            visible.sort(Comparator.comparingDouble(cell -> cell.priority));
        }
        int size = Math.min(visible.size(), MAX_BLOCKS);
        boolean same = size <= blocks.size();
        for (int i = 0; i < size; i++) {
            Sample cell = visible.get(i);
            Position p = cell.position;
            if (cell.state == null || sampleLight && cell.shown != sweep - 1) cell.state = state(world, cell);
            cell.shown = sweep;
            if (same && !cell.state.equals(blocks.get(p))) same = false;
        }
        retained = false;
        if (moving && size < MAX_BLOCKS) {
            for (Position p : blocks.keySet()) {
                Sample cell = samples[slot(p.x, p.y, p.z)];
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
        missing |= checkedChunks != loadedChunks;
        if (same && blocks.size() == size) return blocks;
        Map<Position, State> found = LinkedHashMap.newLinkedHashMap(size);
        for (int i = 0; i < size; i++) {
            Sample cell = visible.get(i);
            found.put(cell.position, cell.state);
        }
        return found;
    }

    private State state(World world, Sample cell) {
        Position p = cell.position;
        BlockData data = cell.data(world);
        int light = -1;
        if (sampleLight) {
            cell.lightAt = cell.solid ? exposedPosition(p) : p;
            light = light(world, cell);
        }
        boolean open = (cell.type == Material.ENDER_CHEST || data instanceof Chest) && lidOpen(p);
        return new State(data, world.getBiome(p.x, p.y, p.z), cell.faces, light, open);
    }

    private boolean lidOpen(Position p) {
        for (OpenChest chest : openChests) {
            if (chest.world.equals(worldId) && (p.equals(chest.first) || p.equals(chest.second))) return true;
        }
        return false;
    }

    private Position exposedPosition(Position p) {
        Position anchor = open(p.x, p.y + 1, p.z);
        if (anchor == null) anchor = open(p.x - 1, p.y, p.z);
        if (anchor == null) anchor = open(p.x + 1, p.y, p.z);
        if (anchor == null) anchor = open(p.x, p.y, p.z - 1);
        if (anchor == null) anchor = open(p.x, p.y, p.z + 1);
        if (anchor == null) anchor = open(p.x, p.y - 1, p.z);
        return anchor == null ? p : anchor;
    }

    private Position open(int bx, int by, int bz) {
        Sample other = samples[slot(bx, by, bz)];
        if (other == null || other.solid || other.sweep != sweep) return null;
        Position p = other.position;
        return p.x == bx && p.y == by && p.z == bz ? p : null;
    }

    private static int light(World world, Sample cell) {
        Position p = cell.lightAt;
        return ChunkModule.sampleLight(world, p.x, p.y, p.z, cell.block.getLightEmission(), cell.fluid != PlayerSceneView.AIR && cell.faces != 0);
    }

    private boolean needed(Sample cell) {
        return cell.faces != 0 || cell.waterlogged || objects && cell.type == Material.BUBBLE_COLUMN;
    }

    private static int fluid(Sample cell) {
        if (cell.type == null) return PlayerSceneView.AIR;
        return switch (cell.type) {
            case LAVA -> PlayerSceneView.LAVA;
            case WATER, BUBBLE_COLUMN, KELP, KELP_PLANT, SEAGRASS, TALL_SEAGRASS -> PlayerSceneView.WATER;
            default -> cell.block instanceof Waterlogged water && water.isWaterlogged() ? PlayerSceneView.WATER : PlayerSceneView.AIR;
        };
    }

    private int immersed(World world, double x, double y, double z) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        Sample cell = sample(world, bx, by, bz);
        int type = cell.fluid;
        if (type == PlayerSceneView.AIR) return type;
        int level = cell.data(world) instanceof Levelled liquid ? liquid.getLevel() : 0;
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
            hit = Math.min(hit, trace(world, sx, sy, sz, dx, dy, dz, hit, Ray.CAMERA));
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
        int limit = clearance(world, -fx, rise, -fz, central);
        if (central) clearance = limit;
        float depth = (float) Math.min(distance, limit / (double) SCALE);
        double eyeX = x - fx * depth, eyeY = centerY() + rise * depth, eyeZ = z - fz * depth;
        if (central) {
            eyes.resize(eyeX, eyeY, eyeZ, eyeX, eyeY, eyeZ);
            enclosed = sampleLight && world.hasSkyLight() && covered(world, (int) Math.floor(eyeX), (int) Math.floor(eyeY), (int) Math.floor(eyeZ));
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
                trace(world, eyeX, eyeY, eyeZ, forward * sin + cos * u, -rise + run * v, -forward * cos + sin * u, far, primary ? Ray.PRIMARY : Ray.TERRAIN);
            }
        }
        return depth;
    }

    private boolean covered(World world, int bx, int by, int bz) {
        if (by < minHeight || by >= maxHeight || !loaded(world, bx, bz)) return false;
        int i = (bx - originX) * SIDE + bz - originZ;
        if (roofs[i] == Integer.MIN_VALUE) {
            roofs[i] = Math.min(world.getHighestBlockYAt(bx, bz, HeightMap.MOTION_BLOCKING_NO_LEAVES),
                    world.getHighestBlockYAt(bx, bz, HeightMap.OCEAN_FLOOR));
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
            if (loaded(world, bx, bz) && world.getBlockAt(bx, by, bz).getLightFromSky() == 15) return true;
        }
        return false;
    }

    private enum Ray { CAMERA, PRIMARY, TERRAIN, ACTOR }

    private double trace(World world, double sx, double sy, double sz, double dx, double dy, double dz, double far, Ray ray) {
        boolean terrain = ray == Ray.PRIMARY || ray == Ray.TERRAIN;
        int bx = (int) Math.floor(sx), by = (int) Math.floor(sy), bz = (int) Math.floor(sz);
        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        double strideX = Math.abs(1 / dx), strideY = Math.abs(1 / dy), strideZ = Math.abs(1 / dz);
        double crossX = dx == 0 ? Double.POSITIVE_INFINITY : (dx > 0 ? bx + 1 - sx : sx - bx) * strideX;
        double crossY = dy == 0 ? Double.POSITIVE_INFINITY : (dy > 0 ? by + 1 - sy : sy - by) * strideY;
        double crossZ = dz == 0 ? Double.POSITIVE_INFINITY : (dz > 0 ? bz + 1 - sz : sz - bz) * strideZ;
        if (terrain && (bx < originX || bx >= originX + SIDE || by < originY || by >= originY + SIDE || bz < originZ || bz >= originZ + SIDE)) return 0;
        int index = index(bx, by, bz);
        int endX = originX + (stepX > 0 ? SIDE : -1);
        int endY = originY + (stepY > 0 ? SIDE : -1);
        int endZ = originZ + (stepZ > 0 ? SIDE : -1);
        double near = 0;
        boolean extended = false;
        int chunkX = Integer.MIN_VALUE, chunkZ = Integer.MIN_VALUE;
        while (near <= far) {
            if (ray == Ray.ACTOR) {
                if (chunkX != bx >> 4 || chunkZ != bz >> 4) {
                    chunkX = bx >> 4;
                    chunkZ = bz >> 4;
                    if (!world.isChunkLoaded(chunkX, chunkZ)) return near;
                }
                if (by >= minHeight && by < maxHeight && world.getType(bx, by, bz).isOccluding()) return near;
            } else if (terrain ? visit(world, bx, by, bz, index) == SOLID : sample(world, bx, by, bz).collision) return near;
            if (ray == Ray.PRIMARY) {
                if (enclosed) {
                    int column = (bx - originX) * SIDE + bz - originZ;
                    sight[column] = Math.max(sight[column], by);
                }
                if (!extended && crossX > far && crossY > far && crossZ > far && covered(world, bx, by, bz)) {
                    far = RADIUS / Math.sqrt(dx * dx + dy * dy + dz * dz);
                    extended = true;
                }
            }
            if (crossX <= crossY && crossX <= crossZ) {
                near = crossX;
                crossX += strideX;
                bx += stepX;
                if (terrain && bx == endX) break;
                index += stepX * SIDE * SIDE;
            } else if (crossY <= crossZ) {
                near = crossY;
                crossY += strideY;
                by += stepY;
                if (terrain && by == endY) break;
                index += stepY * SIDE;
            } else {
                near = crossZ;
                crossZ += strideZ;
                bz += stepZ;
                if (terrain && bz == endZ) break;
                index += stepZ;
            }
        }
        return Double.POSITIVE_INFINITY;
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
            if (world.isChunkLoaded(chunkX, chunkZ)) loadedChunks |= bit;
        }
        return (loadedChunks & bit) != 0;
    }

    private static Material material(World world, int bx, int by, int bz) {
        Material type = world.getType(bx, by, bz);
        return type.isAir() || type == Material.BARRIER || type == Material.LIGHT || type == Material.STRUCTURE_VOID ? null : type;
    }

    private static int slot(int bx, int by, int bz) {
        return (Math.floorMod(bx, SIDE) * SIDE + Math.floorMod(by, SIDE)) * SIDE + Math.floorMod(bz, SIDE);
    }

    private Sample sample(World world, int bx, int by, int bz) {
        if (by < minHeight || by >= maxHeight) return Sample.VOID;
        if (!loaded(world, bx, bz)) return Sample.UNLOADED;
        int slot = slot(bx, by, bz);
        Sample cell = samples[slot];
        if (cell == null || cell.position.x != bx || cell.position.y != by || cell.position.z != bz) {
            samples[slot] = cell = new Sample(slot, new Position(bx, by, bz), false);
            residents.get(slot & 3).add(cell);
        }
        if (cell.sweep != sweep && cell.sweep != sweep - 1 && cell.fluid != PlayerSceneView.AIR && (waterFaces || !cell.waterlogged)) {
            cell.faces = -1;
            cell.state = null;
        }
        cell.sweep = sweep;
        if (cell.revision != revision) {
            cell.type = material(world, bx, by, bz);
            boolean liquid = cell.type == Material.WATER || cell.type == Material.LAVA || cell.type == Material.BUBBLE_COLUMN;
            cell.block = cell.type == null || liquid ? null : world.getBlockData(bx, by, bz);
            cell.fluid = fluid(cell);
            cell.waterlogged = !liquid && cell.fluid == PlayerSceneView.WATER;
            cell.faces = liquid || waterFaces && cell.waterlogged ? -1 : 63;
            cell.collision = cell.block != null && cell.block.isOccluding();
            cell.solid = cell.collision && fullBlock(cell.block);
            cell.state = null;
            cell.revision = revision;
        }
        return cell;
    }

    private boolean fullBlock(BlockData data) {
        Boolean known = fullBlocks.get(data);
        if (known != null) return known;
        boolean full = data.isFaceSturdy(BlockFace.UP, BlockSupport.FULL) && data.isFaceSturdy(BlockFace.DOWN, BlockSupport.FULL)
                && data.isFaceSturdy(BlockFace.NORTH, BlockSupport.FULL) && data.isFaceSturdy(BlockFace.SOUTH, BlockSupport.FULL)
                && data.isFaceSturdy(BlockFace.WEST, BlockSupport.FULL) && data.isFaceSturdy(BlockFace.EAST, BlockSupport.FULL);
        if (fullBlocks.size() >= 512) fullBlocks.pollFirstEntry();
        fullBlocks.put(data, full);
        return full;
    }

    private int faces(World world, Sample cell) {
        Position p = cell.position;
        int faces = 0;
        if (exposed(world, cell, p.x, p.y - 1, p.z, -1)) faces |= 1;
        if (exposed(world, cell, p.x, p.y + 1, p.z, -1)) faces |= 2;
        int level = (faces & 2) == 0 ? -1 : cell.data(world) instanceof Levelled fluid ? fluid.getLevel() : 0;
        if (exposed(world, cell, p.x, p.y, p.z - 1, level)) faces |= 4;
        if (exposed(world, cell, p.x, p.y, p.z + 1, level)) faces |= 8;
        if (exposed(world, cell, p.x - 1, p.y, p.z, level)) faces |= 16;
        if (exposed(world, cell, p.x + 1, p.y, p.z, level)) faces |= 32;
        return faces;
    }

    private boolean exposed(World world, Sample cell, int bx, int by, int bz, int level) {
        Sample other = sample(world, bx, by, bz);
        if (other.position != null) other.boundary = true;
        if (other.solid) return false;
        if (other.fluid != cell.fluid || !waterFaces && other.waterlogged) return true;
        if (level < 0 || !(other.data(world) instanceof Levelled fluid)) return false;
        int adjacent = fluid.getLevel();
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
        if (block == null || !blocks.containsKey(new Position(block.getX(), block.getY(), block.getZ()))) return null;
        eye = start.toVector();
        entityLimit = Math.min(eye.distance(hit.getHitPosition()), reach(player, Attribute.ENTITY_INTERACTION_RANGE));
        BoundingBox shape = block.getBoundingBox();
        return shape.getVolume() > 0 ? shape : null;
    }

    private static boolean shown(Player player, Entity entity) {
        return entity != player && entity.isValid() && !entity.isDead() && !entity.isInvisible() && entity.getWorld() == player.getWorld()
                && !(entity instanceof Player other && other.getGameMode() == GameMode.SPECTATOR) && player.canSee(entity) && entity.isTrackedBy(player);
    }

    private boolean supported(Entity entity) {
        return entity instanceof LivingEntity || displays && (entity instanceof ItemDisplay || entity instanceof BlockDisplay)
                || objects && (entity instanceof Projectile || entity instanceof Item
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
            lastEnclosed = enclosed;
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
        if (!enclosed) {
            double sx = Math.abs(cos) * width + Math.abs(sin * rise) * height, sy = run * height;
            double sz = Math.abs(sin) * width + Math.abs(cos * rise) * height;
            bounds.resize(cx - extent(-sin * run, sx), cy - extent(rise, sy), cz - extent(cos * run, sz),
                    cx + extent(sin * run, sx), cy + extent(-rise, sy), cz + extent(-cos * run, sz));
        }
        Collection<Entity> entities = refresh ? world.getNearbyEntities(bounds, this::supported) : arrivals;
        for (Entity entity : entities) {
            entity.getLocation(look);
            double dx = look.getX() - cx, dy = look.getY() + entity.getHeight() * .5 - cy, dz = look.getZ() - cz;
            double radius = entity.getWidth() + entity.getHeight() * .5;
            if (entity instanceof Display) radius = Math.max(radius, 2);
            double distance = dx * dx + dy * dy + dz * dz;
            if (distance > LANDSCAPE_RANGE * LANDSCAPE_RANGE) continue;
            double axial = dx * sin - dz * cos;
            double forward = axial * run - dy * rise + radius;
            if (forward < 0 || Math.abs(dx * cos + dz * sin) > forward * width + radius
                    || Math.abs(axial * rise + dy * run) > forward * height + radius || !shown(player, entity)) continue;
            Candidates group = entity instanceof LivingEntity ? mobs : entity instanceof Item || entity instanceof Display ? drops : shots;
            group.add(entity, distance);
        }
        if (refresh) filter(mobs, player, tick, cx, cy, cz);
        if (objects) {
            filter(shots, player, tick, cx, cy, cz);
            filter(drops, player, tick, cx, cy, cz);
        }
    }

    private void filter(Candidates group, Player player, int tick, double cx, double cy, double cz) {
        World world = player.getWorld();
        int count = 0;
        for (int i = 0; i < group.size && count < actorLimit; i++) {
            Entity entity = group.entities[i];
            BoundingBox box = entity.getBoundingBox();
            if (entity instanceof Display) box.expand(1);
            if (!visible(box)) {
                if (enclosed) continue;
                entity.getLocation(look);
                double dx = look.getX() - cx, dy = look.getY() - cy, dz = look.getZ() - cz;
                double head = entity instanceof LivingEntity living ? living.getEyeHeight() : entity.getHeight() * .5;
                if (trace(world, cx, cy, cz, dx, dy + head, dz, 1, Ray.ACTOR) <= 1
                        && (!(entity instanceof LivingEntity) || trace(world, cx, cy, cz, dx, dy + entity.getHeight() * .4, dz, 1, Ray.ACTOR) <= 1)) continue;
            }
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
        int reserve = Math.min(shots.size + drops.size, Math.max(1, actorLimit / 4));
        int livingCount = Math.min(mobs.size, actorLimit - reserve);
        int space = actorLimit - livingCount;
        int shotCount = Math.min(shots.size, space - Math.min(drops.size, space / 2));
        int dropCount = Math.min(drops.size, space - shotCount);
        int count = 0;
        for (int i = 0; i < livingCount + shotCount + dropCount; i++) {
            Entity entity = i < livingCount ? mobs.entities[i] : i < livingCount + shotCount ? shots.entities[i - livingCount]
                    : drops.entities[i - livingCount - shotCount];
            if (!shown(player, entity)) continue;
            if (entity instanceof LivingEntity && selected != null && entity.getBoundingBox().rayTrace(eye, direction, entityLimit) != null) selected = null;
            if (entity instanceof Projectile && !(entity instanceof AbstractArrow arrow && arrow.isInBlock())) flying = true;
            entity.getLocation(look);
            boolean baby = entity instanceof Ageable ageable && !ageable.isAdult();
            String type = entity.getType().getKey().toString();
            String name = entity instanceof Player ? entity.getName() : "";
            float body = entity instanceof LivingEntity living ? living.getBodyYaw() : look.getYaw();
            int rotation = angle(body) | angle(look.getYaw() - body) << 8 | angle(look.getPitch()) << 16;
            long ax = Math.round(look.getX() * SCALE), ay = Math.round(look.getY() * SCALE), az = Math.round(look.getZ() * SCALE);
            Actor old = count < nearby.size() ? nearby.get(count) : null;
            List<Object> traits = entity instanceof LivingEntity living ? appearance.read(living, type, old == null ? List.of() : old.traits)
                    : appearance.object(entity, player, tick);
            if (traits == null) continue;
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
        static final Sample UNLOADED = new Sample(-1, null, true);
        static final Sample VOID = new Sample(-1, null, false);
        final int slot;
        final Position position;
        int revision, sweep, shown;
        double priority;
        int faces, fluid;
        Material type;
        BlockData block;
        boolean solid, collision, boundary, waterlogged;
        State state;
        Position lightAt;

        Sample(int slot, Position position, boolean solid) {
            this.slot = slot;
            this.position = position;
            this.solid = solid;
            this.collision = solid;
        }

        BlockData data(World world) {
            if (block == null) block = world.getBlockData(position.x, position.y, position.z);
            return block;
        }
    }

    record Position(int x, int y, int z) {}
    record OpenChest(UUID world, Position first, Position second) {}
    record State(BlockData block, Biome biome, int faces, int light, boolean open) {}
    record Actor(UUID id, String type, String name, long x, long y, long z, int rotation, boolean baby, List<Object> traits) {}
}
