package restudio.resync.modules;

import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.World;
import restudio.resync.Log;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Arrays;

final class RetraceSnapshot {
    private static final byte[] DARK = new byte[2048];
    private static final byte[] FULL = new byte[2048];

    static {
        Arrays.fill(FULL, (byte) -1);
    }

    record Sample(ChunkSnapshot section, byte[] roof, TerrainRevision terrain, TerrainRevision.Section slice) {
        Sample(ChunkSnapshot section, byte[] roof) { this(section, roof, null, null); }

        Material type(int x, int y, int z) {
            return slice == null ? section.getBlockType(x, y, z) : slice.state((y & 15) << 8 | z << 4 | x).type();
        }

        String variant(int x, int y, int z) {
            return slice == null ? section.getBlockData(x, y, z).getAsString() : slice.state((y & 15) << 8 | z << 4 | x).name();
        }

        int skyAbove(int x, int y, int z) {
            if (terrain != null) return terrain.light((terrain.x() << 4) + x, y + 1, (terrain.z() << 4) + z) >>> 4;
            if (roof == null || (y & 15) != 15) return section.getBlockSkyLight(x, y + 1, z);
            return roof[(z << 3) | (x >> 1)] >> ((x & 1) << 2) & 15;
        }
    }

    private record Access(Method handle, Method loaded, Method section, Method empty, Method states, Method biomes, Method copy,
                          Method engine, Method listener, Method position, Method layer, Method filled, Method bytes,
                          Object air, Object sky, Object block, Constructor<?> snapshot) {
        static Access bind(World world, Chunk chunk) throws ReflectiveOperationException {
            Method handle = world.getClass().getMethod("getHandle");
            Class<?> level = handle.getReturnType();
            ClassLoader loader = level.getClassLoader();
            Method loaded = level.getMethod("getChunkIfLoaded", int.class, int.class);
            Method section = loaded.getReturnType().getMethod("getSection", int.class);
            Class<?> type = section.getReturnType();
            Method states = type.getMethod("getStates");
            Method biomes = type.getMethod("getBiomes");
            Method copy = biomes.getReturnType().getMethod("copy");
            Method engine = level.getMethod("getLightEngine");
            Class<?> light = loader.loadClass("net.minecraft.world.level.LightLayer");
            Class<?> pos = loader.loadClass("net.minecraft.core.SectionPos");
            Method listener = engine.getReturnType().getMethod("getLayerListener", light);
            Method layer = listener.getReturnType().getMethod("getDataLayerData", pos);
            Class<?> data = layer.getReturnType();
            var air = chunk.getClass().getDeclaredField("emptyBlockIDs");
            air.setAccessible(true);
            var snapshot = loader.loadClass(chunk.getClass().getPackageName() + ".CraftChunkSnapshot").getDeclaredConstructor(
                int.class, int.class, int.class, int.class, int.class, String.class, loader.loadClass("net.kyori.adventure.key.Key"),
                long.class, states.getReturnType().arrayType(), byte[][].class, byte[][].class, boolean[].class,
                loader.loadClass("net.minecraft.world.level.levelgen.Heightmap"), biomes.getReturnType().arrayType());
            snapshot.setAccessible(true);
            return new Access(handle, loaded, section, type.getMethod("hasOnlyAir"), states, biomes, copy, engine, listener,
                pos.getMethod("of", int.class, int.class, int.class), layer, data.getMethod("isDefinitelyFilledWith", int.class),
                data.getMethod("getData"), copy.invoke(air.get(null)), light.getField("SKY").get(null), light.getField("BLOCK").get(null), snapshot);
        }

        private byte[] light(Object source, Object pos, byte[] missing, int size) throws ReflectiveOperationException {
            Object value = layer.invoke(source, pos);
            if (value == null) return missing;
            if ((boolean) filled.invoke(value, 0)) return DARK;
            if ((boolean) filled.invoke(value, 15)) return FULL;
            byte[] data = (byte[]) bytes.invoke(value);
            if (data.length != 2048) throw new IllegalStateException("Unexpected Light Layer Size");
            return Arrays.copyOf(data, size);
        }

        Sample detach(World world, int x, int y, int z) throws ReflectiveOperationException {
            Object level = handle.invoke(world);
            Object chunk = loaded.invoke(level, x, z);
            if (chunk == null) return null;
            Object target = section.invoke(chunk, y - (world.getMinHeight() >> 4));
            boolean emptySection = (boolean) empty.invoke(target);
            Object[] blocks = (Object[]) Array.newInstance(states.getReturnType(), 1);
            blocks[0] = emptySection ? air : copy.invoke(states.invoke(target));
            Object[] climate = (Object[]) Array.newInstance(biomes.getReturnType(), 1);
            climate[0] = copy.invoke(biomes.invoke(target));
            Object source = engine.invoke(level);
            Object pos = position.invoke(null, x, y, z);
            Object skylight = listener.invoke(source, sky);
            byte[] missing = world.hasSkyLight() ? FULL : DARK;
            byte[] daylight = light(skylight, pos, missing, 2048);
            byte[] emitted = light(listener.invoke(source, block), pos, DARK, 2048);
            int base = y << 4;
            byte[] roof = base + 16 >= world.getMaxHeight() ? null : light(skylight, position.invoke(null, x, y + 1, z), missing, 128);
            var result = (ChunkSnapshot) snapshot.newInstance(x, z, base, base + 16, world.getSeaLevel(), world.getName(), world.getKey(),
                world.getFullTime(), blocks, new byte[][] {daylight}, new byte[][] {emitted}, new boolean[] {emptySection}, null, climate);
            return new Sample(result, roof);
        }
    }

    private Access access;
    private boolean unsupported;

    Sample detach(World world, Chunk chunk, int y, TerrainRevision terrain) {
        if (terrain != null && terrain.center() != null && terrain.x() == chunk.getX() && terrain.z() == chunk.getZ()
                && terrain.minY() == world.getMinHeight() && terrain.maxY() == world.getMaxHeight()) {
            var slice = terrain.center().sections()[y - (terrain.minY() >> 4)];
            return new Sample(null, null, terrain, slice);
        }
        if (!unsupported) {
            try {
                if (access == null) access = Access.bind(world, chunk);
                return access.detach(world, chunk.getX(), y, chunk.getZ());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                unsupported = true;
                Log.warn("Native History Section Unavailable, Using Chunk Snapshots", failure);
            }
        }
        return new Sample(chunk.getChunkSnapshot(false, true, false), null);
    }
}
