package restudio.resync.modules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.ToNumberPolicy;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import restudio.resync.modules.PlayerPreviewScene.Actor;
import restudio.resync.modules.PlayerPreviewScene.Position;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.PlayerSceneView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

final class RecordedScene {
    private static final Gson JSON = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();
    static final Function<Object, JsonElement> FALLBACK = JSON::toJsonTree;
    private static final int RANGE = PlayerSceneView.CAVE_RANGE + 1;

    record Box(double x, double y, double z, double right, double top, double back) {
        Box(BoundingBox b) { this(b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(), b.getMaxZ()); }
        BoundingBox bounds() { return new BoundingBox(x, y, z, right, top, back); }
    }

    record Sight(Box box, int group, boolean blocking, boolean distant, double dx, double dy, double dz, double head, double middle) {}

    record Input(String world, int tick, long epoch, long playerTime, long gameTime, long x, long y, long z, double yaw, double pitch,
                 int height, int minY, int maxY, boolean sky, boolean reset, boolean checkpoint, boolean moving, Position target, Box outline,
                 List<Position> open, List<Actor> actors, List<Sight> sight, Map<String, Object> effects) {}

    record Frame(Input input, List<TerrainRevision> columns) {
        JsonObject encode(RecordingFacts facts) throws IOException {
            var event = new JsonObject();
            event.addProperty("type", "player_scene");
            event.addProperty("v", "1");
            event.addProperty("t", input.tick);
            event.add("camera", encodeInput(input));
            if (columns != null) {
                var refs = new JsonArray(columns.size());
                for (TerrainRevision revision : columns) refs.add(facts.index(revision));
                event.add("window", refs);
            }
            return event;
        }

        void writeTo(PlayerRecording.Writer out, int tick, RecordingFacts facts) throws IOException {
            out.beginScene(tick, input.tick, "1", columns == null ? 1 : 2);
            out.writeKey("camera");
            writeInput(out, input, 1);
            if (columns != null) {
                out.writeKey("window");
                int n = columns.size();
                out.writeArrayStart(n, 1);
                for (int i = 0; i < n; i++) out.writeLong(facts.index(columns.get(i)), 2);
            }
        }
    }

    static final class Capture {
        final List<Sight> sight = new ArrayList<>();
        private final ChunkModule chunks;
        private final TerrainRevision[] scratch = new TerrainRevision[25];
        private List<TerrainRevision> previous = List.of();
        private Player viewer;

        Capture(ChunkModule chunks) { this.chunks = chunks; }

        boolean distant(double dx, double dz) { return Math.abs(dx) > RANGE || Math.abs(dz) > RANGE; }

        boolean sent(int x, int z) { return viewer.isChunkSent(Chunk.getChunkKey(x, z)); }

        void begin(Player player) { viewer = player; }

        List<TerrainRevision> window(int x, int z, boolean checkpoint) {
            int n = 0;
            boolean changed = checkpoint;
            World world = viewer.getWorld();
            for (int cx = x - RANGE >> 4; cx <= x + RANGE >> 4; cx++) {
                for (int cz = z - RANGE >> 4; cz <= z + RANGE >> 4; cz++) {
                    if (!sent(cx, cz) || !world.isChunkLoaded(cx, cz)) continue;
                    var value = chunks.cameraChunk(world, cx, cz);
                    if (value == null) continue;
                    changed |= n >= previous.size() || previous.get(n).token() != value.token();
                    scratch[n++] = value;
                }
            }
            if (!changed && n == previous.size()) return null;
            previous = List.of(Arrays.copyOf(scratch, n));
            Arrays.fill(scratch, null);
            return previous;
        }

        void reset() {
            previous = List.of();
            Arrays.fill(scratch, null);
            finish();
        }

        boolean available(Player player, long loaded) {
            for (var column : previous) {
                int slot = (column.x() & 7) << 3 | (column.z() & 7);
                if ((loaded & 1L << slot) != 0 && !player.isChunkSent(Chunk.getChunkKey(column.x(), column.z()))) return false;
            }
            return true;
        }

        TerrainRevision column(int cx, int cz) {
            for (var column : previous) if (column.x() == cx && column.z() == cz) return column;
            return null;
        }

        boolean blocked(int x, int y, int z) {
            var column = column(x >> 4, z >> 4);
            if (column == null) return true;
            var state = column.state(x, y, z);
            return state.collision() && !state.air() && state.type() != Material.BARRIER
                && state.type() != Material.WATER && state.type() != Material.LAVA && state.type() != Material.BUBBLE_COLUMN
                && state.type() != Material.LIGHT && state.type() != Material.STRUCTURE_VOID;
        }

        void finish() {
            viewer = null;
            sight.clear();
        }
    }

    static final class Window {
        int minY, maxY;
        boolean sky;
        List<Position> open = List.of();
        private final TerrainRevision[] columns = new TerrainRevision[64];
        private long occupied;

        boolean update(Input input, List<TerrainRevision> revisions, long checked, long loaded) {
            boolean changed = minY != input.minY || maxY != input.maxY || sky != input.sky || !open.equals(input.open);
            minY = input.minY;
            maxY = input.maxY;
            sky = input.sky;
            open = input.open;
            if (revisions == null) return changed;
            long present = 0;
            for (var value : revisions) {
                int slot = (value.x() & 7) << 3 | (value.z() & 7);
                long bit = 1L << slot;
                if ((present & bit) != 0) throw new IllegalArgumentException("Invalid Recording Window");
                present |= bit;
                if (!changed && (checked & bit) != 0 && columns[slot] != value) {
                    changed = columns[slot] == null || !value.sameCenter(columns[slot]);
                }
                columns[slot] = value;
            }
            for (long missing = occupied & ~present; missing != 0; missing &= missing - 1) columns[Long.numberOfTrailingZeros(missing)] = null;
            occupied = present;
            return changed || (loaded & ~present) != 0;
        }

        TerrainRevision column(int x, int z) {
            var value = columns[(x >> 4 & 7) << 3 | (z >> 4 & 7)];
            return value != null && value.x() == x >> 4 && value.z() == z >> 4 ? value : null;
        }

        int roof(int x, int z) {
            var c = column(x, z);
            return Math.min(c.height(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES), c.height(x, z, HeightMap.OCEAN_FLOOR));
        }

        int light(Position p, int emission, boolean liquid) {
            var c = column(p.x(), p.z());
            int sample = c.light(p.x(), p.y(), p.z());
            int sky = sample >>> 4, block = Math.max(emission, sample & 15);
            if (liquid && p.y() + 1 < maxY) {
                int above = c.light(p.x(), p.y() + 1, p.z());
                sky = Math.max(sky, above >>> 4);
                block = Math.max(block, above & 15);
            }
            return sky << 4 | block;
        }
    }

    private final PlayerPreviewScene scene = new PlayerPreviewScene("1", true, true, true, List.of(), PlayerSceneView.MAX_ACTORS, true, true);

    Map<String, Object> projectMap(Frame frame) {
        return scene.project(frame.input, frame.columns);
    }

    Map<String, Object> projectMap(JsonObject event, RecordingFacts.Reader facts) throws IOException {
        var input = parseInput(event.get("camera"));
        List<TerrainRevision> revisions = null;
        if (event.has("window")) {
            var ids = event.getAsJsonArray("window");
            if (ids.size() > 25) throw new IOException("Invalid Recording Window");
            revisions = new ArrayList<>(ids.size());
            for (int i = 0, n = ids.size(); i < n; i++) revisions.add(facts.get(ids.get(i).getAsInt()));
        }
        if ((input.checkpoint || input.reset) && revisions == null) throw new IOException("Missing Recording Window");
        return scene.project(input, revisions);
    }

    JsonObject project(Frame frame) {
        var projected = scene.project(frame.input, frame.columns);
        return projected == null ? null : toJsonObject(projected);
    }

    JsonObject project(JsonObject event, RecordingFacts.Reader facts) throws IOException {
        var projected = projectMap(event, facts);
        return projected == null ? null : toJsonObject(projected);
    }

    private static void writeInput(PlayerRecording.Writer out, Input input, int depth) {
        int count = 16;
        if (input.world != null) count++;
        if (input.target != null) count++;
        if (input.outline != null) count++;
        if (input.open != null) count++;
        if (input.actors != null) count++;
        if (input.sight != null) count++;
        if (input.effects != null) count++;
        out.writeObjectStart(count, depth);
        int child = depth + 1;
        if (input.world != null) { out.writeKey("world"); out.writeString(input.world, child); }
        out.writeKey("tick"); out.writeLong(input.tick, child);
        out.writeKey("epoch"); out.writeLong(input.epoch, child);
        out.writeKey("playerTime"); out.writeLong(input.playerTime, child);
        out.writeKey("gameTime"); out.writeLong(input.gameTime, child);
        out.writeKey("x"); out.writeLong(input.x, child);
        out.writeKey("y"); out.writeLong(input.y, child);
        out.writeKey("z"); out.writeLong(input.z, child);
        out.writeKey("yaw"); out.writeDouble(input.yaw, child);
        out.writeKey("pitch"); out.writeDouble(input.pitch, child);
        out.writeKey("height"); out.writeLong(input.height, child);
        out.writeKey("minY"); out.writeLong(input.minY, child);
        out.writeKey("maxY"); out.writeLong(input.maxY, child);
        out.writeKey("sky"); out.writeBoolean(input.sky, child);
        out.writeKey("reset"); out.writeBoolean(input.reset, child);
        out.writeKey("checkpoint"); out.writeBoolean(input.checkpoint, child);
        out.writeKey("moving"); out.writeBoolean(input.moving, child);
        if (input.target != null) { out.writeKey("target"); writePosition(out, input.target, child); }
        if (input.outline != null) { out.writeKey("outline"); writeBox(out, input.outline, child); }
        if (input.open != null) {
            out.writeKey("open");
            int n = input.open.size();
            out.writeArrayStart(n, child);
            for (int i = 0; i < n; i++) writePosition(out, input.open.get(i), child + 1);
        }
        if (input.actors != null) {
            out.writeKey("actors");
            int n = input.actors.size();
            out.writeArrayStart(n, child);
            for (int i = 0; i < n; i++) writeActor(out, input.actors.get(i), child + 1);
        }
        if (input.sight != null) {
            out.writeKey("sight");
            int n = input.sight.size();
            out.writeArrayStart(n, child);
            for (int i = 0; i < n; i++) writeSight(out, input.sight.get(i), child + 1);
        }
        if (input.effects != null) {
            out.writeKey("effects");
            out.writeAny(input.effects, child, FALLBACK);
        }
    }

    private static void writePosition(PlayerRecording.Writer out, Position pos, int depth) {
        if (pos == null) { out.writeAny(null, depth, null); return; }
        out.writeObjectStart(3, depth);
        int child = depth + 1;
        out.writeKey("x"); out.writeLong(pos.x(), child);
        out.writeKey("y"); out.writeLong(pos.y(), child);
        out.writeKey("z"); out.writeLong(pos.z(), child);
    }

    private static void writeBox(PlayerRecording.Writer out, Box box, int depth) {
        if (box == null) { out.writeAny(null, depth, null); return; }
        out.writeObjectStart(6, depth);
        int child = depth + 1;
        out.writeKey("x"); out.writeDouble(box.x(), child);
        out.writeKey("y"); out.writeDouble(box.y(), child);
        out.writeKey("z"); out.writeDouble(box.z(), child);
        out.writeKey("right"); out.writeDouble(box.right(), child);
        out.writeKey("top"); out.writeDouble(box.top(), child);
        out.writeKey("back"); out.writeDouble(box.back(), child);
    }

    private static void writeActor(PlayerRecording.Writer out, Actor actor, int depth) {
        if (actor == null) { out.writeAny(null, depth, null); return; }
        int count = 5;
        if (actor.id() != null) count++;
        if (actor.type() != null) count++;
        if (actor.name() != null) count++;
        if (actor.traits() != null) count++;
        out.writeObjectStart(count, depth);
        int child = depth + 1;
        if (actor.id() != null) { out.writeKey("id"); out.writeString(actor.id().toString(), child); }
        if (actor.type() != null) { out.writeKey("type"); out.writeString(actor.type(), child); }
        if (actor.name() != null) { out.writeKey("name"); out.writeString(actor.name(), child); }
        out.writeKey("x"); out.writeLong(actor.x(), child);
        out.writeKey("y"); out.writeLong(actor.y(), child);
        out.writeKey("z"); out.writeLong(actor.z(), child);
        out.writeKey("rotation"); out.writeLong(actor.rotation(), child);
        out.writeKey("baby"); out.writeBoolean(actor.baby(), child);
        if (actor.traits() != null) { out.writeKey("traits"); out.writeAny(actor.traits(), child, FALLBACK); }
    }

    private static void writeSight(PlayerRecording.Writer out, Sight sight, int depth) {
        if (sight == null) { out.writeAny(null, depth, null); return; }
        out.writeObjectStart(sight.box() != null ? 9 : 8, depth);
        int child = depth + 1;
        if (sight.box() != null) { out.writeKey("box"); writeBox(out, sight.box(), child); }
        out.writeKey("group"); out.writeLong(sight.group(), child);
        out.writeKey("blocking"); out.writeBoolean(sight.blocking(), child);
        out.writeKey("distant"); out.writeBoolean(sight.distant(), child);
        out.writeKey("dx"); out.writeDouble(sight.dx(), child);
        out.writeKey("dy"); out.writeDouble(sight.dy(), child);
        out.writeKey("dz"); out.writeDouble(sight.dz(), child);
        out.writeKey("head"); out.writeDouble(sight.head(), child);
        out.writeKey("middle"); out.writeDouble(sight.middle(), child);
    }

    private static JsonObject encodeInput(Input input) {
        var o = new JsonObject();
        if (input.world != null) o.addProperty("world", input.world);
        o.addProperty("tick", input.tick);
        o.addProperty("epoch", input.epoch);
        o.addProperty("playerTime", input.playerTime);
        o.addProperty("gameTime", input.gameTime);
        o.addProperty("x", input.x);
        o.addProperty("y", input.y);
        o.addProperty("z", input.z);
        o.addProperty("yaw", input.yaw);
        o.addProperty("pitch", input.pitch);
        o.addProperty("height", input.height);
        o.addProperty("minY", input.minY);
        o.addProperty("maxY", input.maxY);
        o.addProperty("sky", input.sky);
        o.addProperty("reset", input.reset);
        o.addProperty("checkpoint", input.checkpoint);
        o.addProperty("moving", input.moving);
        if (input.target != null) o.add("target", encodePosition(input.target));
        if (input.outline != null) o.add("outline", encodeBox(input.outline));
        if (input.open != null) {
            var arr = new JsonArray(input.open.size());
            for (int i = 0, n = input.open.size(); i < n; i++) arr.add(encodePosition(input.open.get(i)));
            o.add("open", arr);
        }
        if (input.actors != null) {
            var arr = new JsonArray(input.actors.size());
            for (int i = 0, n = input.actors.size(); i < n; i++) arr.add(encodeActor(input.actors.get(i)));
            o.add("actors", arr);
        }
        if (input.sight != null) {
            var arr = new JsonArray(input.sight.size());
            for (int i = 0, n = input.sight.size(); i < n; i++) arr.add(encodeSight(input.sight.get(i)));
            o.add("sight", arr);
        }
        if (input.effects != null) o.add("effects", toJsonObject(input.effects));
        return o;
    }

    private static JsonElement encodePosition(Position pos) {
        if (pos == null) return JsonNull.INSTANCE;
        var o = new JsonObject();
        o.addProperty("x", pos.x());
        o.addProperty("y", pos.y());
        o.addProperty("z", pos.z());
        return o;
    }

    private static JsonElement encodeBox(Box box) {
        if (box == null) return JsonNull.INSTANCE;
        var o = new JsonObject();
        o.addProperty("x", box.x());
        o.addProperty("y", box.y());
        o.addProperty("z", box.z());
        o.addProperty("right", box.right());
        o.addProperty("top", box.top());
        o.addProperty("back", box.back());
        return o;
    }

    private static JsonElement encodeActor(Actor actor) {
        if (actor == null) return JsonNull.INSTANCE;
        var o = new JsonObject();
        if (actor.id() != null) o.addProperty("id", actor.id().toString());
        if (actor.type() != null) o.addProperty("type", actor.type());
        if (actor.name() != null) o.addProperty("name", actor.name());
        o.addProperty("x", actor.x());
        o.addProperty("y", actor.y());
        o.addProperty("z", actor.z());
        o.addProperty("rotation", actor.rotation());
        o.addProperty("baby", actor.baby());
        if (actor.traits() != null) o.add("traits", toJsonElement(actor.traits()));
        return o;
    }

    private static JsonElement encodeSight(Sight sight) {
        if (sight == null) return JsonNull.INSTANCE;
        var o = new JsonObject();
        if (sight.box() != null) o.add("box", encodeBox(sight.box()));
        o.addProperty("group", sight.group());
        o.addProperty("blocking", sight.blocking());
        o.addProperty("distant", sight.distant());
        o.addProperty("dx", sight.dx());
        o.addProperty("dy", sight.dy());
        o.addProperty("dz", sight.dz());
        o.addProperty("head", sight.head());
        o.addProperty("middle", sight.middle());
        return o;
    }

    private static JsonObject toJsonObject(Map<?, ?> map) {
        var o = new JsonObject();
        for (var entry : map.entrySet()) {
            Object value = entry.getValue();
            if (value == null) continue;
            o.add(String.valueOf(entry.getKey()), toJsonElement(value));
        }
        return o;
    }

    private static JsonElement toJsonElement(Object value) {
        if (value == null) return JsonNull.INSTANCE;
        if (value instanceof JsonElement element) return element;
        if (value instanceof String text) return new JsonPrimitive(text);
        if (value instanceof Boolean bool) return new JsonPrimitive(bool);
        if (value instanceof Number number) return new JsonPrimitive(number);
        if (value instanceof Map<?, ?> map) return toJsonObject(map);
        if (value instanceof List<?> list) {
            var arr = new JsonArray(list.size());
            for (int i = 0, n = list.size(); i < n; i++) arr.add(toJsonElement(list.get(i)));
            return arr;
        }
        if (value instanceof Object[] array) {
            var arr = new JsonArray(array.length);
            for (Object item : array) arr.add(toJsonElement(item));
            return arr;
        }
        if (value instanceof int[] array) {
            var arr = new JsonArray(array.length);
            for (int item : array) arr.add(item);
            return arr;
        }
        if (value instanceof long[] array) {
            var arr = new JsonArray(array.length);
            for (long item : array) arr.add(item);
            return arr;
        }
        if (value instanceof double[] array) {
            var arr = new JsonArray(array.length);
            for (double item : array) arr.add(item);
            return arr;
        }
        if (value instanceof float[] array) {
            var arr = new JsonArray(array.length);
            for (float item : array) arr.add(item);
            return arr;
        }
        if (value instanceof boolean[] array) {
            var arr = new JsonArray(array.length);
            for (boolean item : array) arr.add(item);
            return arr;
        }
        if (value instanceof Collection<?> items) {
            var arr = new JsonArray(items.size());
            for (Object item : items) arr.add(toJsonElement(item));
            return arr;
        }
        if (value instanceof UUID id) return new JsonPrimitive(id.toString());
        return JSON.toJsonTree(value);
    }

    private static Input parseInput(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonObject o = element.getAsJsonObject();
        return new Input(
            stringOrNull(o, "world"),
            intOrZero(o, "tick"),
            longOrZero(o, "epoch"),
            longOrZero(o, "playerTime"),
            longOrZero(o, "gameTime"),
            longOrZero(o, "x"),
            longOrZero(o, "y"),
            longOrZero(o, "z"),
            doubleOrZero(o, "yaw"),
            doubleOrZero(o, "pitch"),
            intOrZero(o, "height"),
            intOrZero(o, "minY"),
            intOrZero(o, "maxY"),
            boolOrFalse(o, "sky"),
            boolOrFalse(o, "reset"),
            boolOrFalse(o, "checkpoint"),
            boolOrFalse(o, "moving"),
            parsePosition(o.get("target")),
            parseBox(o.get("outline")),
            parsePositions(o.get("open")),
            parseActors(o.get("actors")),
            parseSights(o.get("sight")),
            parseMap(o.get("effects"))
        );
    }

    private static Position parsePosition(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonObject o = element.getAsJsonObject();
        return new Position(intOrZero(o, "x"), intOrZero(o, "y"), intOrZero(o, "z"));
    }

    private static Box parseBox(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonObject o = element.getAsJsonObject();
        return new Box(doubleOrZero(o, "x"), doubleOrZero(o, "y"), doubleOrZero(o, "z"),
            doubleOrZero(o, "right"), doubleOrZero(o, "top"), doubleOrZero(o, "back"));
    }

    private static List<Position> parsePositions(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonArray arr = element.getAsJsonArray();
        int n = arr.size();
        if (n == 0) return List.of();
        List<Position> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(parsePosition(arr.get(i)));
        return out;
    }

    private static List<Actor> parseActors(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonArray arr = element.getAsJsonArray();
        int n = arr.size();
        if (n == 0) return List.of();
        List<Actor> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            JsonElement item = arr.get(i);
            if (item == null || item.isJsonNull()) { out.add(null); continue; }
            JsonObject o = item.getAsJsonObject();
            String idText = stringOrNull(o, "id");
            out.add(new Actor(
                idText == null ? null : UUID.fromString(idText),
                stringOrNull(o, "type"),
                stringOrNull(o, "name"),
                longOrZero(o, "x"),
                longOrZero(o, "y"),
                longOrZero(o, "z"),
                intOrZero(o, "rotation"),
                boolOrFalse(o, "baby"),
                parseList(o.get("traits"))
            ));
        }
        return out;
    }

    private static List<Sight> parseSights(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonArray arr = element.getAsJsonArray();
        int n = arr.size();
        if (n == 0) return List.of();
        List<Sight> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            JsonElement item = arr.get(i);
            if (item == null || item.isJsonNull()) { out.add(null); continue; }
            JsonObject o = item.getAsJsonObject();
            out.add(new Sight(
                parseBox(o.get("box")),
                intOrZero(o, "group"),
                boolOrFalse(o, "blocking"),
                boolOrFalse(o, "distant"),
                doubleOrZero(o, "dx"),
                doubleOrZero(o, "dy"),
                doubleOrZero(o, "dz"),
                doubleOrZero(o, "head"),
                doubleOrZero(o, "middle")
            ));
        }
        return out;
    }

    private static List<Object> parseList(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonArray arr = element.getAsJsonArray();
        int n = arr.size();
        if (n == 0) return List.of();
        List<Object> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(parseValue(arr.get(i)));
        return out;
    }

    private static Map<String, Object> parseMap(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        JsonObject o = element.getAsJsonObject();
        if (o.size() == 0) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>(o.size() * 2);
        for (var entry : o.entrySet()) out.put(entry.getKey(), parseValue(entry.getValue()));
        return out;
    }

    private static Object parseValue(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        if (element.isJsonPrimitive()) {
            JsonPrimitive p = element.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isString()) return p.getAsString();
            Number n = p.getAsNumber();
            if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) return n.longValue();
            if (n instanceof Double) return n.doubleValue();
            if (n instanceof Float) return Double.parseDouble(n.toString());
            String s = n.toString();
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
                return Double.parseDouble(s);
            }
        }
        if (element.isJsonArray()) return parseList(element);
        return parseMap(element);
    }

    private static String stringOrNull(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    private static int intOrZero(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? 0 : e.getAsInt();
    }

    private static long longOrZero(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? 0L : e.getAsLong();
    }

    private static double doubleOrZero(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? 0.0 : e.getAsDouble();
    }

    private static boolean boolOrFalse(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && !e.isJsonNull() && e.getAsBoolean();
    }
}
