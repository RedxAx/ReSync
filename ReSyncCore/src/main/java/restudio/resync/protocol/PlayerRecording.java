package restudio.resync.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class PlayerRecording {
    public static final int VERSION = 1;
    public static final int PAGE_TICKS = 100;
    public static final int MAX_BYTES = 12 * 1024 * 1024;
    public static final int BLOCK_SIZE = 64 * 1024;
    private static final int TERRAIN_BLOCK = 1024 * 1024;
    private static final int ARCHIVE_BLOCK = 2 * TERRAIN_BLOCK;
    private static final int ARCHIVE = Integer.MIN_VALUE;
    public static final int MAX_HEADER = Integer.BYTES * (1 + MAX_BYTES / BLOCK_SIZE);
    public static final int MAX_PACKED = MAX_BYTES + MAX_HEADER;
    public static final int MAX_ENCODED = (MAX_PACKED + 2) / 3 * 4;
    private static final int MAX_EVENTS = 8192;
    private static final int MAX_SYMBOLS = 8192;
    private static final int MAX_VALUES = 500_000;
    private static final int EVENT = 0, POSE = 1, DATA = 2, TERRAIN = 3;
    private static final int NIL = 0, FALSE = 1, TRUE = 2, INTEGER = 3, FLOAT = 4, DOUBLE = 5, STRING = 6, ARRAY = 7, OBJECT = 8;

    private PlayerRecording() {}

    public record Frame(int tick, JsonObject event, ByteBuffer terrain) {}

    public static List<Frame> decode(String data) {
        if (data.length() > MAX_ENCODED) throw invalid();
        byte[] packed = Base64.getDecoder().decode(data);
        return new Reader(unpack(packed, 0, packed.length, null, null)).read();
    }

    public static ByteBuffer transfer(byte[] file, int offset, int length, boolean packedTerrain) {
        return transfer(file, offset, length, packedTerrain, null);
    }

    public static ByteBuffer transfer(byte[] file, int offset, int length, boolean packedTerrain, ReSyncCompression archive) {
        ByteBuffer data = ByteBuffer.wrap(file, offset, length);
        int marker = data.getInt(offset);
        if (marker >= 0 || packedTerrain && marker >= -MAX_BYTES) return data;
        List<RecordingTerrain.Span> spans = packedTerrain ? new ArrayList<>() : null;
        byte[] raw = unpack(file, offset, length, archive, spans);
        return ByteBuffer.wrap(pack(raw, spans == null ? List.of() : spans));
    }

    private static byte[] unpack(byte[] packed, int start, int length, ReSyncCompression archive, List<RecordingTerrain.Span> spans) {
        Directory directory = new Directory(ByteBuffer.wrap(packed, start, length), length, archive);
        byte[] page = new byte[directory.size];
        for (int i = 0; i < directory.count(); i++) {
            byte[] block = directory.expand(i, Arrays.copyOfRange(packed, start + directory.offset(i), start + directory.offset(i + 1)), spans);
            System.arraycopy(block, 0, page, i * directory.blockSize, block.length);
        }
        return page;
    }

    private static byte[] pack(byte[] page, List<RecordingTerrain.Span> spans) {
        return pack(page, spans, null);
    }

    private static byte[] pack(byte[] page, List<RecordingTerrain.Span> spans, ReSyncCompression archive) {
        int blockSize = archive != null ? ARCHIVE_BLOCK : spans.isEmpty() ? BLOCK_SIZE : TERRAIN_BLOCK;
        ReSyncCompression codec = archive == null ? ReSyncCompression.deflate() : archive;
        int count = (page.length + blockSize - 1) / blockSize;
        int size = (count + 1) * 4;
        byte[][] blocks = new byte[count][];
        int[] sizes = new int[count];
        int first = 0;
        for (int i = 0; i < count; i++) {
            int start = i * blockSize;
            byte[] raw = count == 1 ? page : Arrays.copyOfRange(page, start, Math.min(page.length, start + blockSize));
            while (first < spans.size() && spans.get(first).start() < start) first++;
            byte[] split = first == spans.size() ? null : RecordingTerrain.split(raw, start, spans, first, archive != null);
            byte[] compressed = codec.compress(split == null ? raw : split);
            if (compressed.length >= raw.length) {
                blocks[i] = raw;
                sizes[i] = raw.length;
            } else {
                blocks[i] = compressed;
                sizes[i] = split == null ? compressed.length : -compressed.length;
            }
            size += blocks[i].length;
        }
        ByteBuffer packed = ByteBuffer.allocate(size);
        packed.putInt(archive != null ? ARCHIVE | page.length : spans.isEmpty() ? page.length : -page.length);
        for (int length : sizes) packed.putInt(length);
        for (byte[] block : blocks) packed.put(block);
        return packed.array();
    }

    public static final class Directory {
        private final int size, blockSize;
        private final int[] offsets;
        private final boolean[] split;
        private final ReSyncCompression codec;

        public Directory(ByteBuffer header, int packed) {
            this(header, packed, null);
        }

        public Directory(ByteBuffer header, int packed, ReSyncCompression archive) {
            if (header.remaining() < 4 || packed > MAX_PACKED) throw invalid();
            int marker = header.getInt();
            boolean archived = marker < -MAX_BYTES;
            if (archived && archive == null) throw invalid();
            codec = archived ? archive : ReSyncCompression.deflate();
            size = archived ? marker & ~ARCHIVE : Math.abs(marker);
            blockSize = archived ? ARCHIVE_BLOCK : marker < 0 ? TERRAIN_BLOCK : BLOCK_SIZE;
            if (size < 3 || size > MAX_BYTES) throw invalid();
            int count = (size + blockSize - 1) / blockSize;
            if (header.remaining() < count * 4) throw invalid();
            offsets = new int[count + 1];
            split = new boolean[count];
            offsets[0] = (count + 1) * 4;
            for (int i = 0; i < count; i++) {
                int entry = header.getInt();
                int length = Math.abs(entry);
                split[i] = entry < 0;
                if (length <= 0 || length > rawSize(i) || split[i] && (marker >= 0 || length == rawSize(i))) throw invalid();
                offsets[i + 1] = offsets[i] + length;
            }
            if (offsets[count] != packed) throw invalid();
        }

        public int size() { return size; }
        public int count() { return offsets.length - 1; }
        public int offset(int block) { return offsets[block]; }
        public int blockSize() { return blockSize; }
        private int rawSize(int block) { return Math.min(blockSize, size - block * blockSize); }

        public byte[] expand(int block, byte[] data) {
            return expand(block, data, null);
        }

        private byte[] expand(int block, byte[] data, List<RecordingTerrain.Span> spans) {
            int length = rawSize(block);
            if (data.length != offsets[block + 1] - offsets[block]) throw invalid();
            if (data.length == length) return data;
            if (split[block]) return RecordingTerrain.join(codec.decompress(data, RecordingTerrain.limit(length)), length, spans, block * blockSize, blockSize == ARCHIVE_BLOCK);
            byte[] value = codec.decompress(data, length);
            if (value.length != length) throw invalid();
            return value;
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Player Recording Page");
    }

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final Map<String, Integer> symbols = new HashMap<>();
        private final List<RecordingTerrain.Span> terrain = new ArrayList<>();
        private final JsonObject[] previous = new JsonObject[3];
        private int tick, events, values;

        public Writer() {
            out.write('R');
            out.write('P');
            out.write(VERSION);
        }

        public void event(int time, JsonObject event) {
            String type = event.get("type").getAsString();
            int kind = switch (type) {
                case "player_visual" -> "pose".equals(event.get("action").getAsString()) ? POSE : EVENT;
                case "playerData" -> DATA;
                case "player_scene" -> EVENT;
                default -> throw invalid();
            };
            JsonObject fields = kind == DATA ? event.getAsJsonObject("data") : event;
            JsonObject last = previous[kind];
            if (kind != EVENT && last != null) {
                JsonObject delta = new JsonObject();
                for (var entry : fields.entrySet()) {
                    if (!entry.getValue().equals(last.get(entry.getKey()))) delta.add(entry.getKey(), entry.getValue());
                }
                for (String key : last.keySet()) if (!fields.has(key)) delta.add(key, JsonNull.INSTANCE);
                if (delta.size() == 0) return;
                previous[kind] = fields;
                fields = delta;
            } else if (kind != EVENT) previous[kind] = fields;
            begin(time, kind);
            value(fields, 0);
        }

        public int terrain(int time, String world, byte[] chunk) {
            begin(time, TERRAIN);
            symbol(world);
            varint(chunk.length);
            int offset = out.size();
            bytes(chunk);
            terrain.add(new RecordingTerrain.Span(offset, chunk.length));
            return offset;
        }

        public byte[] finish() { return finish(true); }

        public byte[] archive(ReSyncCompression codec) {
            return pack(out.toByteArray(), terrain, out.size() < 8192 ? null : codec);
        }

        public byte[] finish(boolean packedTerrain) {
            return pack(out.toByteArray(), packedTerrain ? terrain : List.of());
        }

        private void begin(int time, int kind) {
            if (++events > MAX_EVENTS || time < tick || time >= 72_000) throw invalid();
            varint(((time - tick) << 2) | kind);
            tick = time;
        }

        private void value(JsonElement element, int depth) {
            if (++values > MAX_VALUES || depth > 48 || out.size() > MAX_BYTES - 16) throw invalid();
            if (element.isJsonNull()) {
                out.write(NIL);
            } else if (element.isJsonArray()) {
                out.write(ARRAY);
                varint(element.getAsJsonArray().size());
                for (JsonElement child : element.getAsJsonArray()) value(child, depth + 1);
            } else if (element.isJsonObject()) {
                out.write(OBJECT);
                varint(element.getAsJsonObject().size());
                for (var entry : element.getAsJsonObject().entrySet()) {
                    symbol(entry.getKey());
                    value(entry.getValue(), depth + 1);
                }
            } else {
                JsonPrimitive p = element.getAsJsonPrimitive();
                if (p.isBoolean()) out.write(p.getAsBoolean() ? TRUE : FALSE);
                else if (p.isString()) {
                    out.write(STRING);
                    symbol(p.getAsString());
                } else {
                    Number number = p.getAsNumber();
                    double d = number.doubleValue();
                    if (!Double.isFinite(d)) throw invalid();
                    if (d == number.longValue()) {
                        out.write(INTEGER);
                        long n = number.longValue();
                        varint((n << 1) ^ (n >> 63));
                    } else if ((float) d == d) {
                        out.write(FLOAT);
                        fixed(Float.floatToIntBits((float) d), 4);
                    } else {
                        out.write(DOUBLE);
                        fixed(Double.doubleToLongBits(d), 8);
                    }
                }
            }
        }

        private void symbol(String text) {
            Integer id = symbols.get(text);
            if (id != null) {
                varint((id << 1) | 1);
                return;
            }
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            varint(data.length << 1);
            bytes(data);
            if (symbols.size() < MAX_SYMBOLS && data.length <= 256) symbols.put(text, symbols.size());
        }

        private void bytes(byte[] data) {
            if (data.length > MAX_BYTES - out.size()) throw invalid();
            out.write(data, 0, data.length);
        }

        private void varint(long n) {
            while ((n & ~127L) != 0) {
                out.write((int) n | 128);
                n >>>= 7;
            }
            out.write((int) n);
        }

        private void fixed(long n, int size) {
            for (int i = 0; i < size; i++) out.write((int) (n >>> (i * 8)));
        }
    }

    private static final class Reader {
        private final byte[] bytes;
        private final List<String> symbols = new ArrayList<>();
        private final JsonObject[] previous = new JsonObject[3];
        private int pos, values;

        Reader(byte[] bytes) { this.bytes = bytes; }

        List<Frame> read() {
            if (next() != 'R' || next() != 'P' || next() != VERSION) throw invalid();
            List<Frame> events = new ArrayList<>();
            int tick = 0;
            while (pos < bytes.length) {
                int header = size(72_000 << 2);
                tick += header >>> 2;
                if (tick >= 72_000 || events.size() == MAX_EVENTS) throw invalid();
                int kind = header & 3;
                JsonObject event;
                ByteBuffer terrain = null;
                if (kind == TERRAIN) {
                    event = new JsonObject();
                    event.addProperty("type", "terrain");
                    event.addProperty("world", symbol());
                    int length = size(bytes.length);
                    if (length > bytes.length - pos) throw invalid();
                    terrain = ByteBuffer.wrap(bytes, pos, length).slice();
                    pos += length;
                } else {
                    JsonObject fields = value(0).getAsJsonObject();
                    if (kind != EVENT) {
                        if (previous[kind] != null) {
                            JsonObject updated = new JsonObject();
                            for (var entry : previous[kind].entrySet()) updated.add(entry.getKey(), entry.getValue());
                            for (var entry : fields.entrySet()) {
                                if (entry.getValue().isJsonNull()) updated.remove(entry.getKey());
                                else updated.add(entry.getKey(), entry.getValue());
                            }
                            fields = updated;
                        }
                        previous[kind] = fields;
                    }
                    if (kind == DATA) {
                        event = new JsonObject();
                        event.addProperty("type", "playerData");
                        event.add("data", fields);
                    } else event = fields;
                }
                events.add(new Frame(tick, event, terrain));
            }
            return List.copyOf(events);
        }

        private JsonElement value(int depth) {
            if (++values > MAX_VALUES || depth > 48) throw invalid();
            return switch (next()) {
                case NIL -> JsonNull.INSTANCE;
                case FALSE -> new JsonPrimitive(false);
                case TRUE -> new JsonPrimitive(true);
                case INTEGER -> {
                    long n = varint();
                    yield new JsonPrimitive((n >>> 1) ^ -(n & 1));
                }
                case FLOAT -> new JsonPrimitive(Float.intBitsToFloat((int) fixed(4)));
                case DOUBLE -> new JsonPrimitive(Double.longBitsToDouble(fixed(8)));
                case STRING -> new JsonPrimitive(symbol());
                case ARRAY -> {
                    int count = size(MAX_VALUES - values);
                    JsonArray array = new JsonArray();
                    for (int i = 0; i < count; i++) array.add(value(depth + 1));
                    yield array;
                }
                case OBJECT -> {
                    int count = size(MAX_VALUES - values);
                    JsonObject object = new JsonObject();
                    for (int i = 0; i < count; i++) object.add(symbol(), value(depth + 1));
                    yield object;
                }
                default -> throw invalid();
            };
        }

        private String symbol() {
            int header = size(MAX_BYTES * 2);
            int n = header >>> 1;
            if ((header & 1) != 0) {
                if (n >= symbols.size()) throw invalid();
                return symbols.get(n);
            }
            if (n > bytes.length - pos) throw invalid();
            String text = new String(bytes, pos, n, StandardCharsets.UTF_8);
            pos += n;
            if (symbols.size() < MAX_SYMBOLS && n <= 256) symbols.add(text);
            return text;
        }

        private int next() {
            if (pos == bytes.length) throw invalid();
            return bytes[pos++] & 255;
        }

        private long fixed(int size) {
            long n = 0;
            for (int i = 0; i < size; i++) n |= (long) next() << (8 * i);
            return n;
        }

        private int size(int max) {
            long n = varint();
            if (n < 0 || n > max) throw invalid();
            return (int) n;
        }

        private long varint() {
            long n = 0;
            for (int i = 0; i < 64; i += 7) {
                int b = next();
                if (i == 63 && b > 1) throw invalid();
                n |= (long) (b & 127) << i;
                if (b < 128) return n;
            }
            throw invalid();
        }
    }
}
