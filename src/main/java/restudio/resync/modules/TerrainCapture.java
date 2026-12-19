package restudio.resync.modules;

import org.bukkit.Axis;
import org.bukkit.ChunkSnapshot;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockSupport;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Orientable;
import org.bukkit.block.data.Snowable;
import org.bukkit.block.data.Waterlogged;
import restudio.resync.Log;
import restudio.resync.modules.TerrainRevision.Column;
import restudio.resync.modules.TerrainRevision.Section;
import restudio.resync.modules.TerrainRevision.State;

import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

final class TerrainCapture {
    private static final State[] EMPTY = {TerrainRevision.State.EMPTY};
    private static final long[] SINGLE = {};
    private static final HeightMap[] HEIGHTS = {HeightMap.WORLD_SURFACE, HeightMap.OCEAN_FLOOR, HeightMap.MOTION_BLOCKING_NO_LEAVES};
    private static final byte[] DARK = TerrainRevision.DARK, FULL = TerrainRevision.FULL;
    private static final byte[] ZERO = new byte[2048], SUN = new byte[2048];
    static { Arrays.fill(SUN, (byte) -1); }

    static final class Entry {
        final WeakReference<World> world;
        final Stamp[] stamps;
        int tick, cameraTick;
        boolean dirty = true, stale = true, recovering;
        Column column;
        TerrainRevision revision, camera;
        TerrainRevision.Edge edge;
        private ArrayList<WeakReference<TerrainRevision>> recent;

        Entry(World world) {
            this.world = new WeakReference<>(world);
            stamps = new Stamp[(world.getMaxHeight() - world.getMinHeight()) >> 4];
            Arrays.setAll(stamps, i -> new Stamp());
        }

        TerrainRevision camera(World world, int x, int z) {
            cameraTick = tick;
            if (camera == null) camera = TerrainRevision.camera(x, z, world.getMinHeight(), world.hasSkyLight(), column);
            return camera;
        }

        boolean active(int now) {
            return camera != null && Integer.compareUnsigned(now - cameraTick, 2) <= 0;
        }

        int overhead() {
            return 768 + stamps.length * 192;
        }

        long account(Object generation) {
            long bytes = column == null ? 0 : column.account(generation);
            if (revision != null) bytes += revision.account(generation);
            if (camera != null) bytes += camera.account(generation);
            return bytes;
        }

        void update(World world, int x, int z, Column[] borders, TerrainRevision.Edge[] seeds) {
            if (revision != null && revision.matches(column, borders, seeds, false)) {
                column = revision.center();
                return;
            }
            TerrainRevision next = null;
            if (recent != null) {
                for (int i = recent.size() - 1; i >= 0; i--) {
                    TerrainRevision candidate = recent.get(i).get();
                    if (candidate == null) recent.remove(i);
                    else if (candidate.matches(column, borders, seeds, false)) {
                        next = candidate;
                        recent.remove(i);
                        break;
                    }
                }
            }
            if (next == null) {
                next = new TerrainRevision(x, z, world.getMinHeight(), world.hasSkyLight(), column, borders, seeds);
                if (revision != null) next.reuseEdge(revision);
            }
            if (revision != null) {
                if (recent == null) recent = new ArrayList<>(8);
                if (recent.size() == 8) recent.removeFirst();
                recent.add(new WeakReference<>(revision));
            }
            revision = next;
            column = next.center();
            edge = null;
        }

        void invalidate() {
            dirty = stale = true;
            edge = null;
        }
    }

    private static final class Stamp {
        WeakReference<Object> states, climate;
        long[] biomeWords;
    }

    private interface Height {
        int get(Object chunk, Object map, int x, int z);
    }

    private interface Getter {
        Object get(Object instance) throws Throwable;
    }

    private interface Flag {
        boolean get(Object instance);
    }

    private static final class Access {
        final MethodHandle loaded, contents, bits, size, value, visible;
        final Getter palette, convert;
        final Getter sections, states, biomes, storage, raw, sky, lamps, emptySky;
        final Flag lit, missing, empty;

        private static Getter getter(Method method) throws Throwable {
            Class<?> owner = method.getDeclaringClass();
            if (!Modifier.isPublic(owner.getModifiers())) {
                var lookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
                var handle = lookup.unreflect(method).asType(MethodType.methodType(Object.class, Object.class));
                return handle::invokeExact;
            }
            var read = MethodHandles.publicLookup().unreflect(method);
            return (Getter) LambdaMetafactory.metafactory(MethodHandles.lookup(), "get", MethodType.methodType(Getter.class),
                MethodType.methodType(Object.class, Object.class), read, read.type()).getTarget().invokeExact();
        }

        private static Flag flag(Method method) throws Throwable {
            var read = MethodHandles.publicLookup().unreflect(method);
            return (Flag) LambdaMetafactory.metafactory(MethodHandles.lookup(), "get", MethodType.methodType(Flag.class),
                MethodType.methodType(boolean.class, Object.class), read, read.type()).getTarget().invokeExact();
        }

        final Height height;
        final Object[] maps = new Object[HEIGHTS.length];

        Access(World world) throws Throwable {
            var lookup = MethodHandles.publicLookup();
            Method handle = world.getClass().getMethod("getHandle");
            Method load = handle.getReturnType().getMethod("getChunkIfLoaded", int.class, int.class);
            var level = lookup.unreflect(handle).asType(MethodType.methodType(load.getDeclaringClass(), World.class));
            loaded = MethodHandles.filterArguments(lookup.unreflect(load), 0, level)
                .asType(MethodType.methodType(Object.class, World.class, int.class, int.class));
            Class<?> chunk = load.getReturnType();
            Class<?> map = chunk.getClassLoader().loadClass("net.minecraft.world.level.levelgen.Heightmap$Types");
            for (int i = 0; i < maps.length; i++) maps[i] = lookup.findStaticGetter(map, HEIGHTS[i].name(), map).asType(MethodType.methodType(Object.class)).invokeExact();
            var read = MethodHandles.publicLookup().unreflect(chunk.getMethod("getHeight", map, int.class, int.class));
            height = (Height) LambdaMetafactory.metafactory(MethodHandles.lookup(), "get", MethodType.methodType(Height.class),
                MethodType.methodType(int.class, Object.class, Object.class, int.class, int.class), read, read.type()).getTarget().invokeExact();
            Method slices = chunk.getMethod("getSections");
            sections = getter(slices);
            Class<?> section = slices.getReturnType().getComponentType();
            empty = flag(section.getMethod("hasOnlyAir"));
            Method blocks = section.getMethod("getStates");
            states = getter(blocks);
            biomes = getter(section.getMethod("getBiomes"));
            convert = getter(PaperTerrain.blockDataMethod(section));
            Field data = blocks.getReturnType().getField("data");
            contents = lookup.unreflectGetter(data).asType(MethodType.methodType(Object.class, Object.class));
            Method packed = data.getType().getMethod("storage");
            storage = getter(packed);
            bits = lookup.unreflect(packed.getReturnType().getMethod("getBits")).asType(MethodType.methodType(int.class, Object.class));
            raw = getter(packed.getReturnType().getMethod("getRaw"));
            Method values = data.getType().getMethod("palette");
            palette = getter(values);
            size = lookup.unreflect(values.getReturnType().getMethod("getSize")).asType(MethodType.methodType(int.class, Object.class));
            value = lookup.unreflect(values.getReturnType().getMethod("valueFor", int.class)).asType(MethodType.methodType(Object.class, Object.class, int.class));
            Method sun = chunk.getMethod("starlight$getSkyNibbles");
            sky = getter(sun);
            lamps = getter(chunk.getMethod("starlight$getBlockNibbles"));
            emptySky = getter(chunk.getMethod("starlight$getSkyEmptinessMap"));
            lit = flag(chunk.getMethod("isLightCorrect"));
            Class<?> nibble = sun.getReturnType().getComponentType();
            missing = flag(nibble.getMethod("isNullNibbleVisible"));
            Field field = nibble.getDeclaredField("storageVisible");
            field.setAccessible(true);
            visible = MethodHandles.lookup().unreflectGetter(field).asType(MethodType.methodType(byte[].class, Object.class));
        }

        short[] heights(Object chunk, int x, int z, short[] prior) {
            short[] result = prior == null ? new short[768] : prior;
            for (int layer = 0; layer < maps.length; layer++) {
                for (int i = 0; i < 256; i++) {
                    int at = layer * 256 + i;
                    short y = (short) height.get(chunk, maps[layer], x * 16 + (i & 15), z * 16 + (i >> 4));
                    if (result[at] == y) continue;
                    if (result == prior) result = prior.clone();
                    result[at] = y;
                }
            }
            return result;
        }

        byte[] layer(Object nibble, byte[] previous, boolean sky) throws Throwable {
            if (sky && missing.get(nibble)) return null;
            if ((byte[]) visible.invokeExact(nibble) == null) return sky && missing.get(nibble) ? null : DARK;
            synchronized (nibble) {
                if (sky && missing.get(nibble)) return null;
                byte[] data = (byte[]) visible.invokeExact(nibble);
                if (data == null) return DARK;
                if (data.length != 2048) throw new IllegalStateException("Unexpected Light Layer Size");
                if (previous != null && previous.length == 2048 && Arrays.equals(data, previous)) return previous;
                if (data[0] == 0 && Arrays.equals(data, ZERO)) return DARK;
                if (data[0] == -1 && Arrays.equals(data, SUN)) return FULL;
                return data.clone();
            }
        }
    }

    private final PaperLight lights;
    private final IdentityHashMap<Object, State> descriptions = new IdentityHashMap<>();
    private final IdentityHashMap<Object, String> biomeNames = new IdentityHashMap<>();
    private final Map<BlockData, State> fallback = new HashMap<>();
    private Access access;
    private boolean unsupported;

    TerrainCapture(PaperLight lights) { this.lights = lights; }

    Column read(World world, int x, int z, Entry entry, int tick) {
        if (!entry.dirty && entry.tick == tick) return entry.column;
        Column result = null;
        if (!unsupported) {
            try {
                if (access == null) access = new Access(world);
                result = nativeColumn(world, x, z, entry);
            } catch (Throwable failure) {
                if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
                unsupported = true;
                Log.warn("Native Terrain Capture Unavailable, Using Chunk Snapshots", failure);
            }
        }
        if (result == null) {
            if (!world.isChunkLoaded(x, z)) return null;
            Arrays.setAll(entry.stamps, i -> new Stamp());
            result = snapshot(world, x, z, entry);
        }
        entry.tick = tick;
        entry.dirty = entry.recovering = false;
        if (result != entry.column) entry.camera = null;
        entry.column = result;
        return result;
    }

    private Column nativeColumn(World world, int x, int z, Entry entry) throws Throwable {
        Access a = access;
        Object chunk = a.loaded.invokeExact(world, x, z);
        if (chunk == null) return null;
        Object[] sections = (Object[]) a.sections.get(chunk);
        Object[] sky = (Object[]) a.sky.get(chunk), lamps = (Object[]) a.lamps.get(chunk);
        int n = sections.length;
        if (n != entry.stamps.length || sky.length != n + 2 || lamps.length != n + 2) return null;
        boolean daylight = world.hasSkyLight(), lit = a.lit.get(chunk);
        boolean[] emptySky = (boolean[]) a.emptySky.get(chunk);
        int top = emptySky == null ? -1 : n - 1;
        while (top >= 0 && emptySky[top]) top--;
        byte[] above = null;
        Section[] result = null;
        boolean terrainChanged = false;
        for (int i = n - 1; i >= 0; i--) {
            Object section = sections[i];
            Stamp stamp = entry.stamps[i];
            Section old = entry.column == null ? null : entry.column.sections()[i];
            byte[] sun = !daylight ? DARK : !lit ? FULL : a.layer(sky[i + 1], old == null ? null : old.sky(), true);
            if (sun != null) above = sun;
            else if (i > top) sun = FULL;
            else {
                if (above == null) {
                    above = a.layer(sky[n + 1], null, true);
                    if (above == null) above = FULL;
                }
                sun = propagate(above, old == null ? null : old.sky());
            }
            byte[] light = a.layer(lamps[i + 1], old == null ? null : old.block(), false);
            String[] biomes = biomes(world, x, z, i, section, stamp, old);
            Section next = section(section, stamp, old, biomes, sun, light);
            if (next == null) return null;
            if (next == old) continue;
            terrainChanged |= old == null || next.palette() != old.palette() || next.words() != old.words();
            if (result == null) result = entry.column == null ? new Section[n] : entry.column.sections().clone();
            result[i] = next;
        }
        short[] prior = entry.column == null ? null : entry.column.heights();
        short[] heights = terrainChanged || entry.recovering ? a.heights(chunk, x, z, prior) : prior;
        if (result == null && heights == prior) return entry.column;
        return new Column(result == null ? entry.column.sections() : result, heights, -1, entry.column);
    }

    private String[] biomes(World world, int x, int z, int index, Object section, Stamp stamp, Section old) throws Throwable {
        Access a = access;
        Object climate = a.contents.invokeExact(a.biomes.get(section));
        boolean same = old != null && stamp.climate != null && stamp.climate.refersTo(climate);
        if (same && stamp.biomeWords.length == 0) return old.biomes();
        Object storage = a.storage.get(climate);
        long[] raw = (long[]) a.raw.get(storage);
        if (same && Arrays.equals(raw, stamp.biomeWords)) return old.biomes();
        String[] result = climate(world, x, z, index, a.palette.get(climate), (int) a.bits.invokeExact(storage), raw);
        if (!same) stamp.climate = new WeakReference<>(climate);
        stamp.biomeWords = raw.length == 0 ? SINGLE : raw.clone();
        return old != null && Arrays.equals(result, old.biomes()) ? old.biomes() : result;
    }

    private Section section(Object section, Stamp stamp, Section old, String[] biomes, byte[] sun, byte[] light) throws Throwable {
        Access a = access;
        State[] palette = EMPTY;
        long[] words = SINGLE;
        int bits = 0;
        if (a.empty.get(section)) stamp.states = null;
        else {
            Object states = a.contents.invokeExact(a.states.get(section));
            boolean same = old != null && stamp.states != null && stamp.states.refersTo(states);
            Object storage = same && old.bits() == 0 ? null : a.storage.get(states);
            long[] raw = storage == null ? SINGLE : (long[]) a.raw.get(storage);
            if (same && Arrays.equals(raw, old.words())) {
                palette = old.palette();
                bits = old.bits();
                words = old.words();
            } else {
                bits = (int) a.bits.invokeExact(storage);
                if (bits > 12 || raw.length != Section.length(4096, bits)) return null;
                State[] prior = old != null && bits == old.bits() ? old.palette() : null;
                palette = palette(a.palette.get(states), prior);
                if (palette == null) return null;
                words = raw.length == 0 ? SINGLE : !same && prior != null && Arrays.equals(raw, old.words()) ? old.words() : raw.clone();
                if (!same) stamp.states = new WeakReference<>(states);
            }
        }
        if (old != null && old.palette() == palette && old.words() == words && old.biomes() == biomes
                && old.sky() == sun && old.block() == light) return old;
        return new Section(palette, bits, words, biomes, sun, light);
    }

    private State[] palette(Object values, State[] prior) throws Throwable {
        Access a = access;
        int size = (int) a.size.invokeExact(values);
        if (size > 4096 || size <= 0) return null;
        State[] palette = prior != null && prior.length == size ? prior : new State[size];
        for (int j = 0; j < size; j++) {
            Object state = a.value.invokeExact(values, j);
            State descriptor = descriptions.get(state);
            if (descriptor == null) {
                if (descriptions.size() >= 8192) descriptions.clear();
                descriptor = describe((BlockData) a.convert.get(state));
                descriptions.put(state, descriptor);
            }
            if (palette == prior) {
                if (descriptor.equals(prior[j])) continue;
                palette = prior.clone();
            }
            palette[j] = descriptor;
        }
        return palette;
    }

    private static byte[] propagate(byte[] above, byte[] old) {
        if (above.length == 1) return above;
        if (Arrays.equals(above, 0, 128, ZERO, 0, 128)) return DARK;
        if (Arrays.equals(above, 0, 128, SUN, 0, 128)) return FULL;
        if (old != null && old.length == 2048 && Arrays.equals(above, 0, 128, old, 0, 128)
                && Arrays.equals(old, 0, 1920, old, 128, 2048)) return old;
        byte[] target = new byte[2048];
        for (int i = 0; i < target.length; i += 128) System.arraycopy(above, 0, target, i, 128);
        return target;
    }

    private static short[] heights(World world, int x, int z) {
        var levels = new short[768];
        for (int layer = 0; layer < HEIGHTS.length; layer++) {
            for (int i = 0; i < 256; i++) {
                levels[layer * 256 + i] = (short) world.getHighestBlockYAt(x * 16 + (i & 15), z * 16 + (i >> 4), HEIGHTS[layer]);
            }
        }
        return levels;
    }

    private String[] climate(World world, int x, int z, int section, Object palette, int bits, long[] words) throws Throwable {
        if (bits > 6 || words.length != Section.length(64, bits)) return climate(world, x, z, section, 64);
        int n = bits == 0 ? 1 : 64;
        String[] result = new String[n];
        String[] names = bits == 0 ? result : new String[1 << bits];
        int per = bits == 0 ? 1 : 64 / bits;
        for (int i = 0; i < n; i++) {
            int id = bits == 0 ? 0 : (int) (words[i / per] >>> (i % per * bits)) & ((1 << bits) - 1);
            if (names[id] == null) {
                Object biome = access.value.invokeExact(palette, id);
                String name = biomeNames.get(biome);
                if (name == null) {
                    int y = world.getMinHeight() + section * 16 + (i >> 4) * 4;
                    name = world.getBiome(x * 16 + (i & 3) * 4, y, z * 16 + (i >> 2 & 3) * 4).getKey().toString();
                    if (biomeNames.size() >= 512) biomeNames.clear();
                    biomeNames.put(biome, name);
                }
                names[id] = name;
            }
            result[i] = names[id];
        }
        return result;
    }

    private static String[] climate(World world, int x, int z, int section, int count) {
        String[] result = new String[count];
        int y = world.getMinHeight() + section * 16;
        for (int i = 0; i < count; i++) {
            result[i] = world.getBiome(x * 16 + (i & 3) * 4, y + (i >> 4) * 4, z * 16 + (i >> 2 & 3) * 4).getKey().toString();
        }
        return result;
    }

    private Column snapshot(World world, int x, int z, Entry entry) {
        ChunkSnapshot snapshot = world.getChunkAt(x, z).getChunkSnapshot(false, true, false);
        var lighting = lights.column(world, x, z);
        var sections = new Section[entry.stamps.length];
        int[] indices = new int[4096];
        for (int i = 0; i < sections.length; i++) {
            Map<State, Integer> ids = new HashMap<>();
            byte[] sky = new byte[2048], block = new byte[2048];
            int base = world.getMinHeight() + i * 16;
            boolean empty = snapshot.isSectionEmpty(i);
            for (int j = 0; j < 4096; j++) {
                int bx = j & 15, y = base + (j >> 8), bz = j >> 4 & 15;
                if (!empty) {
                    if (fallback.size() >= 8192) fallback.clear();
                    State state = fallback.computeIfAbsent(snapshot.getBlockData(bx, y, bz), TerrainCapture::describe);
                    indices[j] = ids.computeIfAbsent(state, ignored -> ids.size());
                }
                int shift = (j & 1) << 2;
                int sample = lights.sample(world, lighting, x * 16 + bx, y, z * 16 + bz, 0, false);
                sky[j >> 1] |= (byte) ((sample >> 4) << shift);
                block[j >> 1] |= (byte) ((sample & 15) << shift);
            }
            State[] palette = empty ? EMPTY : new State[ids.size()];
            ids.forEach((state, index) -> palette[index] = state);
            int bits = 32 - Integer.numberOfLeadingZeros(palette.length - 1);
            long[] packed = new long[Section.length(4096, bits)];
            if (bits > 0) for (int j = 0; j < indices.length; j++) Section.put(packed, bits, j, indices[j]);
            if (Arrays.equals(sky, ZERO)) sky = DARK;
            else if (Arrays.equals(sky, SUN)) sky = FULL;
            if (Arrays.equals(block, ZERO)) block = DARK;
            else if (Arrays.equals(block, SUN)) block = FULL;
            var names = climate(world, x, z, i, 64);
            Section old = entry.column == null ? null : entry.column.sections()[i];
            if (old != null && old.bits() == bits && Arrays.equals(old.palette(), palette) && Arrays.equals(old.words(), packed)
                    && Arrays.equals(old.biomes(), names) && Arrays.equals(old.sky(), sky) && Arrays.equals(old.block(), block)) sections[i] = old;
            else sections[i] = new Section(palette, bits, packed, names, sky, block);
        }
        if (!entry.recovering && entry.column != null && Arrays.equals(entry.column.sections(), sections)) return entry.column;
        return new Column(sections, heights(world, x, z), -1, entry.column);
    }

    private static State describe(BlockData data) {
        Material type = data.getMaterial();
        if (type == Material.AIR) return TerrainRevision.State.EMPTY;
        boolean leaves = Tag.LEAVES.isTagged(type), log = Tag.LOGS.isTagged(type);
        boolean collision = data.isOccluding();
        boolean solid = collision && data.isFaceSturdy(BlockFace.UP, BlockSupport.FULL) && data.isFaceSturdy(BlockFace.DOWN, BlockSupport.FULL)
            && data.isFaceSturdy(BlockFace.NORTH, BlockSupport.FULL) && data.isFaceSturdy(BlockFace.SOUTH, BlockSupport.FULL)
            && data.isFaceSturdy(BlockFace.WEST, BlockSupport.FULL) && data.isFaceSturdy(BlockFace.EAST, BlockSupport.FULL);
        boolean wet = data instanceof Waterlogged water && water.isWaterlogged();
        int level = data instanceof Levelled fluid ? fluid.getLevel() : -1;
        boolean variant = type.asBlockType().getBlockDataClass() != BlockData.class
            && !(data instanceof Orientable axis && axis.getAxis() == Axis.Y && log)
            && !(level == 0 && (type == Material.WATER || type == Material.LAVA))
            && !(data instanceof Snowable grass && !grass.isSnowy())
            && !(data instanceof Waterlogged && !wet && leaves) && type != Material.KELP && type != Material.BUBBLE_COLUMN;
        int flags = (type.isAir() ? TerrainRevision.AIR : 0) | (leaves || log ? TerrainRevision.TREE : 0)
            | (leaves ? TerrainRevision.LEAVES : 0) | (type.isOccluding() ? TerrainRevision.OPAQUE : 0)
            | (collision ? TerrainRevision.COLLISION : 0) | (solid ? TerrainRevision.SOLID : 0)
            | (wet ? TerrainRevision.WATERLOGGED : 0) | (variant ? TerrainRevision.VARIANT : 0);
        return new State(type, type.getKey().toString(), data.getAsString(), data.getLightEmission(), type.createBlockData().getLightEmission(), level, flags);
    }
}
