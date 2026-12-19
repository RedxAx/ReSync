package restudio.resync.modules;

import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import restudio.resync.Log;

import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;

final class PaperTerrain {
    static Method blockDataMethod(Class<?> section) throws NoSuchMethodException {
        Class<?> state = section.getMethod("getBlockState", int.class, int.class, int.class).getReturnType();
        try {
            return state.getMethod("asBlockData");
        } catch (NoSuchMethodException missing) {
            return state.getMethod("createCraftBlockData");
        }
    }

    private interface State {
        Object get(Object palette, int index);
    }

    private record Access(MethodHandle level, MethodHandle capturing, MethodHandle loaded, MethodHandle sections,
                          MethodHandle empty, MethodHandle states, State state, MethodHandle data) {
        static Access bind(World world) throws Throwable {
            var handle = world.getClass().getMethod("getHandle");
            var type = handle.getReturnType();
            var chunk = type.getMethod("getChunkIfLoaded", int.class, int.class);
            var all = chunk.getReturnType().getMethod("getSections");
            var section = all.getReturnType().getComponentType();
            var contents = section.getMethod("getStates");
            var lookup = MethodHandles.publicLookup();
            var level = lookup.unreflect(handle).asType(MethodType.methodType(Object.class, World.class));
            var flag = MethodType.methodType(boolean.class, Object.class);
            var capturing = lookup.unreflectGetter(type.getField("captureTreeGeneration")).asType(flag);
            var loaded = lookup.unreflect(chunk).asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
            var sections = lookup.unreflect(all).asType(MethodType.methodType(Object[].class, Object.class));
            var empty = lookup.unreflect(section.getMethod("hasOnlyAir")).asType(flag);
            var states = lookup.unreflect(contents).asType(MethodType.methodType(Object.class, Object.class));
            var read = lookup.unreflect(contents.getReturnType().getMethod("get", int.class));
            State state = (State) LambdaMetafactory.metafactory(MethodHandles.lookup(), "get", MethodType.methodType(State.class),
                MethodType.methodType(Object.class, Object.class, int.class), read, read.type()).getTarget().invokeExact();
            var data = lookup.unreflect(blockDataMethod(section)).asType(MethodType.methodType(BlockData.class, Object.class));
            return new Access(level, capturing, loaded, sections, empty, states, state, data);
        }
    }

    private final IdentityHashMap<Object, BlockData> converted = new IdentityHashMap<>();
    private final IdentityHashMap<BlockData, String> names = new IdentityHashMap<>();
    private Access access;
    private boolean unsupported;

    Object[] sections(World world, int x, int z) {
        if (unsupported || x < -1875000 || x >= 1875000 || z < -1875000 || z >= 1875000) return null;
        try {
            if (access == null) access = Access.bind(world);
            Object level = access.level.invokeExact(world);
            if ((boolean) access.capturing.invokeExact(level)) return null;
            Object chunk = access.loaded.invokeExact(level, x, z);
            if (chunk == null || (world.getMinHeight() & 15) != 0) return null;
            Object[] sections = (Object[]) access.sections.invokeExact(chunk);
            if (sections.length * 16 != world.getMaxHeight() - world.getMinHeight()) return null;
            Object[] palettes = new Object[sections.length];
            for (int i = 0; i < sections.length; i++) {
                Object section = sections[i];
                if ((boolean) access.empty.invokeExact(section)) continue;
                Object palette = access.states.invokeExact(section);
                if (palette == null) return null;
                palettes[i] = palette;
            }
            return palettes;
        } catch (Throwable failure) {
            disable(failure);
            return null;
        }
    }

    Object state(Object palette, int index) {
        try {
            return access.state.get(palette, index);
        } catch (Throwable failure) {
            disable(failure);
            return null;
        }
    }

    BlockData data(Object state) {
        try {
            BlockData value = converted.get(state);
            if (value == null) {
                value = (BlockData) access.data.invokeExact(state);
                if (converted.size() >= 2048) {
                    converted.clear();
                    names.clear();
                }
                converted.put(state, value);
            }
            return value;
        } catch (Throwable failure) {
            disable(failure);
            return null;
        }
    }

    String name(BlockData data) {
        return names.computeIfAbsent(data, BlockData::getAsString);
    }

    private void disable(Throwable failure) {
        if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
        unsupported = true;
        Log.warn("Native Terrain Sampling Unavailable, Using Bukkit", failure);
    }
}
