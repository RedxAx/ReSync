package restudio.resync.modules;

import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReplayBundle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

final class RecordingFacts {
    static final int POINTER = 12;
    static final int MAX_COUNT = 8192;
    private final Map<Content, Integer> unique = new HashMap<>();
    private final Map<Object, Integer> indices = new IdentityHashMap<>();
    private final List<Content> roots = new ArrayList<>();
    private final RetraceTerrain parts = new RetraceTerrain();

    List<Content> roots() { return roots; }
    RetraceTerrain parts() { return parts; }

    int index(TerrainRevision revision) throws IOException {
        Integer old = indices.get(revision.token());
        if (old != null) return old;
        var bundle = revision.bundle();
        Content root = bundle.root();
        if (!TerrainRevision.linked(root)) throw new IOException("Invalid Recording Revision");
        Integer index = unique.get(root);
        if (index == null) {
            if (roots.size() >= MAX_COUNT) throw new IOException("Recording Revision Limit");
            bundle.store(parts);
            parts.put(root);
            index = roots.size();
            unique.put(root, index);
            roots.add(root);
        }
        indices.put(revision.token(), index);
        return index;
    }

    byte[] pointer(TerrainRevision revision) throws IOException {
        int x = revision.x(), z = revision.z(), idx = index(revision);
        return new byte[]{
            (byte) (x >>> 24), (byte) (x >>> 16), (byte) (x >>> 8), (byte) x,
            (byte) (z >>> 24), (byte) (z >>> 16), (byte) (z >>> 8), (byte) z,
            (byte) (idx >>> 24), (byte) (idx >>> 16), (byte) (idx >>> 8), (byte) idx
        };
    }

    static int checksum(byte[] bytes, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(bytes, offset, length);
        return (int) crc.getValue();
    }

    static long longAt(byte[] bytes, int offset) {
        return ((long) (bytes[offset] & 255) << 56)
            | ((long) (bytes[offset + 1] & 255) << 48)
            | ((long) (bytes[offset + 2] & 255) << 40)
            | ((long) (bytes[offset + 3] & 255) << 32)
            | ((long) (bytes[offset + 4] & 255) << 24)
            | ((long) (bytes[offset + 5] & 255) << 16)
            | ((long) (bytes[offset + 6] & 255) << 8)
            | (bytes[offset + 7] & 255L);
    }

    static final class Cache {
        private static final int SURFACE_LIMIT = 8 << 20;
        private static final int ENTRY_LIMIT = 4 << 20;
        private static final int MAX_SURFACES = 4096;
        private static final int MAX_ENTRIES = 256;
        private final LinkedHashMap<Digest, byte[]> surfaces = new LinkedHashMap<>(256, .75f, true);
        private final LinkedHashMap<Digest, TerrainRevision> entries = new LinkedHashMap<>(128, .75f, true);
        private int bytes, surfaceBytes;

        void clear() {
            entries.clear();
            surfaces.clear();
            bytes = surfaceBytes = 0;
        }

        TerrainRevision restore(RetraceTerrain.Root root) throws IOException {
            Digest key = root.value().digest();
            TerrainRevision revision = entries.get(key);
            if (revision != null) return revision;
            revision = root.restore();
            entries.put(key, revision);
            bytes += revision.estimatedBytes();
            while (bytes > ENTRY_LIMIT || entries.size() > MAX_ENTRIES) bytes -= entries.pollFirstEntry().getValue().estimatedBytes();
            return revision;
        }

        byte[] project(RetraceTerrain.Root root) throws IOException {
            Digest key = root.value().digest();
            byte[] cached = surfaces.get(key);
            if (cached != null) return cached;
            TerrainRevision revision = entries.get(key);
            if (revision == null) revision = root.restore();
            return project(key, revision);
        }

        private byte[] project(Digest key, TerrainRevision revision) {
            byte[] data = revision.bytes();
            surfaces.put(key, data);
            surfaceBytes += data.length;
            while (surfaceBytes > SURFACE_LIMIT || surfaces.size() > MAX_SURFACES) surfaceBytes -= surfaces.pollFirstEntry().getValue().length;
            return data;
        }
    }

    static final class Reader {
        private final RetraceRuntime history;
        private final List<byte[]> ids;
        private final TerrainRevision[] revisions;
        private final RetraceTerrain.Root[] roots;
        private final Digest[] keys;
        private final int[] aliases;
        private final Cache cache;
        private final RetraceTerrain source = new RetraceTerrain();
        private final long deadline = System.nanoTime() + 8_000_000_000L;

        Reader(RetraceRuntime history, List<byte[]> ids) {
            this(history, ids, null, new Cache());
        }

        Reader(RetraceRuntime history, List<byte[]> ids, int[] aliases, Cache cache) {
            this.aliases = aliases;
            this.history = history;
            this.ids = ids;
            this.cache = cache;
            revisions = new TerrainRevision[ids.size()];
            roots = new RetraceTerrain.Root[ids.size()];
            keys = new Digest[ids.size()];
        }

        private int slot(int index) throws IOException {
            if (index < 0 || index >= (aliases == null ? ids.size() : aliases.length)) throw new IOException("Invalid Recording Revision Index");
            return aliases == null ? index : aliases[index];
        }

        TerrainRevision get(int index) throws IOException {
            return restore(slot(index));
        }

        private RetraceTerrain.Root content(int index) throws IOException {
            RetraceTerrain.Root value = roots[index];
            if (value != null) return value;
            int max = Math.min(32, ids.size() - index);
            int[] slots = new int[max];
            List<byte[]> missing = new ArrayList<>(max);
            int count = 0;
            for (int i = index; i < ids.size() && count < 32; i++) {
                if (roots[i] == null) {
                    slots[count++] = i;
                    missing.add(ids.get(i));
                }
            }
            var loaded = RecordingTrack.await(history.readTerrain(source, missing));
            for (int i = 0; i < count; i++) {
                int target = slots[i];
                RetraceTerrain.Root root = loaded.get(i);
                roots[target] = root;
                keys[target] = root.value().digest();
            }
            return roots[index];
        }

        private TerrainRevision restore(int index) throws IOException {
            if (revisions[index] == null) revisions[index] = cache.restore(content(index));
            return revisions[index];
        }

        private byte[] surface(int index) throws IOException {
            RetraceTerrain.Root root = content(index);
            Digest key = keys[index];
            byte[] data = cache.surfaces.get(key);
            if (data != null) return data;
            TerrainRevision revision = revisions[index];
            if (revision == null) revision = cache.entries.get(key);
            if (revision == null) revision = root.restore();
            return cache.project(key, revision);
        }

        private record Visible(byte[] data, ReplayBundle.Ref exported) {}
        private final Visible[] visible = new Visible[1024];
        private String dimension;

        private void enter(String world, boolean reset) {
            if (reset || !world.equals(dimension)) {
                Arrays.fill(visible, null);
                dimension = world;
            }
        }

        byte[] project(byte[] raw, boolean packed, int page, Map<ReplayBundle.Ref, ReplayBundle.Ref> translated) throws IOException {
            return project(raw, 0, raw.length, packed, page, translated, null, null);
        }

        byte[] project(byte[] raw, int start, int length, boolean packed, int page, Map<ReplayBundle.Ref, ReplayBundle.Ref> translated, Deflater deflater, byte[] scratch) throws IOException {
            return build(raw, start, length, page, translated).finish(packed, deflater, scratch);
        }

        PlayerRecording.Packed projectPacked(byte[] raw, int start, int length, boolean packed, Deflater deflater, byte[] scratch) throws IOException {
            return build(raw, start, length, -1, null).finishPacked(packed, deflater, scratch);
        }

        private PlayerRecording.Writer build(byte[] raw, int start, int length, int page, Map<ReplayBundle.Ref, ReplayBundle.Ref> translated) throws IOException {
            var writer = new PlayerRecording.Writer(true);
            var scene = new RecordedScene();
            for (var frame : PlayerRecording.decodeRaw(raw, start, length)) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) throw new IOException("Recording Projection Timed Out");
                var event = frame.event();
                if (frame.terrain() == null) {
                    if ("player_scene".equals(event.get("type").getAsString())) {
                        if (!event.has("camera")) throw new IOException("Missing Recording Camera");
                        var camera = event.getAsJsonObject("camera");
                        enter(camera.get("world").getAsString(), camera.get("reset").getAsBoolean());
                        var projected = scene.projectMap(event, this);
                        if (projected != null) writer.event(frame.tick(), projected, RecordedScene.FALLBACK);
                    } else {
                        writer.event(frame.tick(), event);
                    }
                    continue;
                }
                ByteBuffer token = frame.terrain();
                String world = event.get("world").getAsString();
                enter(world, false);
                if (token.remaining() < 8) throw new IOException("Missing Recording Coordinates");
                int cell = (token.getInt(4) & 31) << 5 | (token.getInt(0) & 31);
                if (token.remaining() == 10 && token.getShort(8) == 0) {
                    visible[cell] = null;
                    byte[] hidden = new byte[10];
                    token.get(hidden);
                    writer.terrain(frame.tick(), world, hidden);
                    continue;
                }
                if (token.remaining() != POINTER) throw new IOException("Invalid Recording Pointer");
                byte[] chunk = surface(slot(token.getInt(8)));
                if (longAt(chunk, 0) != token.getLong(0)) throw new IOException("Mismatched Recording Revision");
                Visible current = visible[cell];
                if (current == null || !Arrays.equals(current.data, chunk)) {
                    int offset = writer.terrain(frame.tick(), world, chunk);
                    var mapped = translated == null ? null : new ReplayBundle.Ref(page, offset, chunk.length, checksum(chunk, 0, chunk.length));
                    visible[cell] = current = new Visible(chunk, mapped);
                }
                if (translated != null) {
                    int original = token.arrayOffset() - start;
                    var ref = new ReplayBundle.Ref(page, original, POINTER, checksum(raw, start + original, POINTER));
                    translated.put(ref, current.exported);
                }
            }
            return writer;
        }
    }
}
