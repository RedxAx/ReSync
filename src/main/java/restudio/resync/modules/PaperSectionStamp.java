package restudio.resync.modules;

import org.bukkit.World;
import restudio.resync.Log;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.util.Arrays;

final class PaperSectionStamp {
    private static final long[] EMPTY_WORDS = new long[0];

    private record Access(MethodHandle loaded, MethodHandle palette, MethodHandle words) {
        static Access bind(World world) throws ReflectiveOperationException {
            var lookup = MethodHandles.publicLookup();
            var handle = world.getClass().getMethod("getHandle");
            var loaded = handle.getReturnType().getMethod("getChunkIfLoaded", int.class, int.class);
            var section = loaded.getReturnType().getMethod("getSection", int.class);
            var states = section.getReturnType().getMethod("getStates");
            var data = states.getReturnType().getField("data");
            var storage = data.getType().getMethod("storage");
            var raw = storage.getReturnType().getMethod("getRaw");
            var chunk = MethodHandles.filterArguments(lookup.unreflect(loaded), 0, lookup.unreflect(handle));
            var slice = MethodHandles.filterReturnValue(lookup.unreflect(section), lookup.unreflect(states));
            var palette = MethodHandles.filterReturnValue(slice, lookup.unreflectGetter(data));
            var words = MethodHandles.filterReturnValue(lookup.unreflect(storage), lookup.unreflect(raw));
            return new Access(chunk.asType(MethodType.methodType(Object.class, World.class, int.class, int.class)),
                palette.asType(MethodType.methodType(Object.class, Object.class, int.class)),
                words.asType(MethodType.methodType(long[].class, Object.class)));
        }
    }

    private Access access;
    private boolean unsupported;
    record Stamp(WeakReference<Object> palette, long[] words) {}

    boolean supported() {
        return !unsupported;
    }

    Object chunk(World world, int x, int z) {
        if (unsupported) return null;
        try {
            if (access == null) access = Access.bind(world);
            return access.loaded.invokeExact(world, x, z);
        } catch (Throwable unavailable) {
            fail(unavailable);
            return null;
        }
    }

    Stamp readSection(Object chunk, int sectionIndex, Stamp previous) {
        if (unsupported || chunk == null) return null;
        try {
            Object palette = access.palette.invokeExact(chunk, sectionIndex);
            long[] words = (long[]) access.words.invokeExact(palette);
            if (previous != null && previous.palette.refersTo(palette) && Arrays.equals(words, previous.words)) return previous;
            return new Stamp(new WeakReference<>(palette), words.length == 0 ? EMPTY_WORDS : words.clone());
        } catch (Throwable unavailable) {
            fail(unavailable);
            return null;
        }
    }

    Stamp read(World world, int x, int y, int z, Stamp previous) {
        if (unsupported) return null;
        Object chunk = chunk(world, x, z);
        if (chunk == null) return null;
        return readSection(chunk, y - (world.getMinHeight() >> 4), previous);
    }

    private void fail(Throwable unavailable) {
        if (unavailable instanceof Error error && !(error instanceof LinkageError)) throw error;
        unsupported = true;
        Log.warn("Native Section Changes Unavailable, Using Periodic Observations", unavailable);
    }
}
