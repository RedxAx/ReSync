package restudio.resync.modules;

import org.bukkit.World;
import org.bukkit.block.Block;
import restudio.resync.Log;

import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

final class PaperLight {
    private interface Cursor {
        Object set(int x, int y, int z) throws Throwable;
    }

    private interface Brightness {
        int get(Object source, Object position, Object chunk) throws Throwable;
    }

    private record Access(MethodHandle level, Cursor cursor, Brightness sky, Brightness block) {
        static Access bind(World world) throws ReflectiveOperationException {
            var handle = world.getClass().getMethod("getHandle");
            var loader = handle.getReturnType().getClassLoader();
            var pos = loader.loadClass("net.minecraft.core.BlockPos");
            var cursor = loader.loadClass("net.minecraft.core.BlockPos$MutableBlockPos");
            var layer = loader.loadClass("net.minecraft.world.level.LightLayer");
            var lookup = MethodHandles.publicLookup();
            var level = lookup.unreflect(handle).asType(MethodType.methodType(Object.class, World.class));
            var set = lookup.unreflect(cursor.getMethod("set", int.class, int.class, int.class))
                .bindTo(cursor.getConstructor().newInstance()).asType(MethodType.methodType(Object.class, int.class, int.class, int.class));
            var read = lookup.unreflect(handle.getReturnType().getMethod("getBrightness", layer, pos));
            var type = MethodType.methodType(int.class, Object.class, Object.class);
            var sky = MethodHandles.insertArguments(read, 1, layer.getField("SKY").get(null)).asType(type);
            var block = MethodHandles.insertArguments(read, 1, layer.getField("BLOCK").get(null)).asType(type);
            return new Access(level, (x, y, z) -> (Object) set.invokeExact(x, y, z),
                (source, position, chunk) -> (int) sky.invokeExact(source, position),
                (source, position, chunk) -> (int) block.invokeExact(source, position));
        }

        int read(World world, Object source, Object chunk, int x, int y, int z, int emission, boolean liquid) throws Throwable {
            Object position = cursor.set(x, y, z);
            int skyLight = sky.get(source, position, chunk);
            int emitted = Math.max(emission, block.get(source, position, chunk));
            if (liquid && y + 1 < world.getMaxHeight()) {
                Object above = cursor.set(x, y + 1, z);
                if (skyLight < 15) skyLight = Math.max(skyLight, sky.get(source, above, chunk));
                if (emitted < 15) emitted = Math.max(emitted, block.get(source, above, chunk));
            }
            return skyLight << 4 | emitted;
        }
    }

    record Column(int x, int z, Object engine, Object chunk) {}

    private record Direct(Access access, MethodHandle chunk) {
        private static Brightness brightness(MethodHandle method) throws Throwable {
            var signature = MethodType.methodType(int.class, Object.class, Object.class, Object.class);
            return (Brightness) LambdaMetafactory.metafactory(MethodHandles.lookup(), "get", MethodType.methodType(Brightness.class),
                signature, method, method.type()).getTarget().invokeExact();
        }

        static Direct bind(World world) throws Throwable {
            var handle = world.getClass().getMethod("getHandle");
            var pos = handle.getReturnType().getClassLoader().loadClass("net.minecraft.core.BlockPos");
            var light = handle.getReturnType().getMethod("getLightEngine");
            var engine = light.getReturnType().getMethod("starlight$getLightEngine");
            var source = engine.getReturnType();
            var chunk = source.getMethod("getAnyChunkNow", int.class, int.class);
            var lookup = MethodHandles.publicLookup();
            var engineAccess = lookup.unreflect(light).asType(MethodType.methodType(light.getReturnType(), handle.getReturnType()));
            var reader = MethodHandles.filterReturnValue(lookup.unreflect(handle), engineAccess);
            reader = MethodHandles.filterReturnValue(reader, lookup.unreflect(engine)).asType(MethodType.methodType(Object.class, World.class));
            var cursor = pos.getClassLoader().loadClass("net.minecraft.core.BlockPos$MutableBlockPos");
            var move = lookup.unreflect(cursor.getMethod("set", int.class, int.class, int.class));
            var factory = LambdaMetafactory.metafactory(MethodHandles.lookup(), "set", MethodType.methodType(Cursor.class, cursor),
                MethodType.methodType(Object.class, int.class, int.class, int.class), move, move.type().dropParameterTypes(0, 1));
            Cursor set = (Cursor) factory.getTarget().invoke(cursor.getConstructor().newInstance());
            var sky = brightness(lookup.unreflect(source.getMethod("getSkyLightValue", pos, chunk.getReturnType())));
            var block = brightness(lookup.unreflect(source.getMethod("getBlockLightValue", pos, chunk.getReturnType())));
            return new Direct(new Access(reader, set, sky, block),
                lookup.unreflect(chunk).asType(MethodType.methodType(Object.class, Object.class, int.class, int.class)));
        }
    }

    private Access access;
    private Direct direct;
    private boolean unsupported, indirect;

    Column column(World world, int x, int z) {
        if (unsupported || indirect) return null;
        try {
            if (direct == null) direct = Direct.bind(world);
            Object engine = direct.access.level.invokeExact(world);
            Object chunk = direct.chunk.invokeExact(engine, x, z);
            return chunk == null ? null : new Column(x, z, engine, chunk);
        } catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            indirect = true;
            return null;
        }
    }

    int sample(World world, int x, int y, int z, int emission, boolean liquid) {
        return sample(world, null, x, y, z, emission, liquid);
    }

    int sample(World world, Column column, int x, int y, int z, int emission, boolean liquid) {
        if (column != null && !indirect && x >> 4 == column.x && z >> 4 == column.z) {
            try {
                return direct.access.read(world, column.engine, column.chunk, x, y, z, emission, liquid);
            } catch (Throwable failure) {
                if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
                indirect = true;
            }
        }
        if (!unsupported) {
            try {
                if (access == null) access = Access.bind(world);
                return access.read(world, access.level.invokeExact(world), null, x, y, z, emission, liquid);
            } catch (Throwable failure) {
                if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
                unsupported = true;
                Log.warn("Native Light Sampling Unavailable, Using Bukkit", failure);
            }
        }
        Block cell = world.getBlockAt(x, y, z);
        int sky = cell.getLightFromSky(), light = Math.max(emission, cell.getLightFromBlocks());
        if (liquid && y + 1 < world.getMaxHeight()) {
            Block above = world.getBlockAt(x, y + 1, z);
            if (sky < 15) sky = Math.max(sky, above.getLightFromSky());
            if (light < 15) light = Math.max(light, above.getLightFromBlocks());
        }
        return sky << 4 | light;
    }
}
