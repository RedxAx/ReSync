package restudio.resync.modules;

import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.modules.RetraceStore.View;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class RetraceTerrain implements TerrainRevision.Source, TerrainRevision.Sink {
    private static final int LIMIT = 128 << 20;
    private final LinkedHashMap<Digest, Content> values = new LinkedHashMap<>();
    private final TerrainRevision.Decoder decoder = new TerrainRevision.Decoder(this);
    private int bytes;

    record Root(Content value, RetraceTerrain source) {
        TerrainRevision restore() throws IOException {
            return source.decoder.restore(value);
        }
    }

    Collection<Content> contents() { return values.values(); }

    @Override public Content get(Digest id) throws IOException {
        Content value = values.get(id);
        if (value == null) throw new IOException("Missing Terrain Dependency");
        return value;
    }

    @Override public void put(Content value) throws IOException {
        Content previous = values.get(value.digest());
        if (previous != null) {
            if (!value.equals(previous)) throw new IOException("Terrain Digest Collision");
            return;
        }
        if (value.length() > 1 << 20 || value.length() > LIMIT - bytes || values.size() >= 65536)
            throw new IOException("Terrain Dependency Limit");
        values.put(value.digest(), value);
        bytes += value.length();
    }

    private void load(View view, Content value, int depth, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
        if (value == null) throw new IOException("Recording Terrain Missing");
        if (values.containsKey(value.digest())) return;
        if (depth > 8) throw new IOException("Terrain Dependency Depth");
        for (Digest child : TerrainRevision.dependencies(value)) {
            if (!values.containsKey(child)) load(view, view.content(child, stamps), depth + 1, stamps);
        }
        put(value);
    }

    Root resolve(View view, Content value) throws IOException {
        return resolve(view, value, new HashMap<>());
    }

    Root resolve(View view, Content value, Map<Long, RetraceReader.Stamp> stamps) throws IOException {
        load(view, value, 0, stamps);
        return new Root(value, this);
    }

    List<Root> read(View view, List<byte[]> ids) throws IOException {
        if (ids.size() > 32) throw new IOException("Recording Terrain Batch Limit");
        var stamps = new HashMap<Long, RetraceReader.Stamp>();
        var result = new ArrayList<Root>(ids.size());
        for (byte[] id : ids) result.add(resolve(view, view.content(id, stamps), stamps));
        return result;
    }
}
