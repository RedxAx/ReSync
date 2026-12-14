package restudio.resync.protocol;

import java.util.Arrays;
import java.util.Base64;

public final class PlayerSceneView {
    public static final int VERSION = 2;
    public static final float FOV = 34f;
    public static final float CENTER_Y = 0.74f;
    public static final float PITCH = 9f;
    public static final float MIN_PITCH = -18f;
    public static final float MAX_PITCH = 58f;
    public static final float DISTANCE = 4.8f;
    public static final float MIN_DISTANCE = 2.6f;
    public static final float MAX_DISTANCE = 7f;
    public static final float FAR = 10f;
    public static final int CAVE_RANGE = 25;
    public static final float MIN_ASPECT = 0.25f;
    public static final float MAX_ASPECT = 2f;
    public static final int MAX_LIVE_ASPECT = 4;
    public static final int MAX_BLOCKS = 1024;
    public static final int LANDSCAPE_RANGE = 160;
    public static final int MAX_ACTORS = 32;
    public static final int DEFAULT_TNT_FUSE = 80;
    public static final int MAX_EMITTERS = 32;
    public static final int MAX_PARTICLES = 64;
    public static final int PARTICLE_RANGE = 32;
    public static final int SCALE = 256;
    public static final int MAX_PALETTE = 4096;

    public static final float EYE_FOV = 70f;
    public static final float MIN_EYE_FOV = 30f;
    public static final float MAX_EYE_FOV = 110f;
    public static final float MAX_VIEW_FOV = 120f;
    public static final int AIR = 0;
    public static final int WATER = 1;
    public static final int LAVA = 2;
    private static final double SLOPE = Math.tan(Math.toRadians(FOV / 2));

    public static float fov(float distance, float desired) {
        if (desired == 0) return EYE_FOV;
        float framing = Math.min(3.6f, desired);
        if (distance >= framing) return FOV;
        return Math.min(EYE_FOV, (float) Math.toDegrees(2 * Math.atan(framing * SLOPE / distance)));
    }


    public static int surface(int biome, int faces, int light) {
        return (faces ^ 63) << 20 | biome << 8 | (light ^ 240);
    }

    public static int biome(int surface) { return surface >>> 8 & 4095; }
    public static int faces(int surface) { return (surface >>> 20) ^ 63; }
    public static int light(int surface) { return (surface & 255) ^ 240; }

    public static final class Cells {
        private int[] cells = new int[32];
        private int count, bytes, maxState, changes, escapes;

        public void clear() {
            count = bytes = maxState = changes = escapes = 0;
        }

        public void add(int x, int y, int z, int state) {
            if (x < -32 || x > 31 || y < -32 || y > 31 || z < -32 || z > 31 || state < 0 || state > MAX_PALETTE || count == MAX_BLOCKS * 2) {
                throw new IllegalArgumentException("Invalid Scene Cell");
            }
            if (count == cells.length) cells = Arrays.copyOf(cells, count * 2);
            int last = count == 0 ? 0 : cells[count - 1];
            int value = state << 18 | (x + 32) << 12 | (y + 32) << 6 | (z + 32);
            cells[count++] = value;
            bytes += state < 63 ? 3 : state < 128 ? 4 : 5;
            maxState = Math.max(maxState, state);
            if (state != last >>> 18) changes++;
            for (int shift = 0; shift < 18; shift += 6) {
                if (Math.abs((value >>> shift & 63) - (last >>> shift & 63)) > 1) escapes++;
            }
        }

        public String compact() {
            if (count < 4) return null;
            int width = Integer.SIZE - Integer.numberOfLeadingZeros(maxState);
            boolean repeat = count + changes * width < count * width;
            int bits = 16 + 6 * (count + escapes) + (repeat ? count + changes * width : count * width);
            int size = (bits + 7) / 8;
            if (size >= bytes) return null;
            Bits packed = new Bits(new byte[size]);
            packed.put(count - 1, 11);
            packed.put(width, 4);
            packed.put(repeat ? 1 : 0, 1);
            int last = 0;
            for (int i = 0; i < count; i++) {
                int value = cells[i];
                for (int shift = 0; shift < 18; shift += 6) {
                    int axis = value >>> shift & 63;
                    int delta = axis - (last >>> shift & 63);
                    if (Math.abs(delta) <= 1) packed.put(delta + 1, 2);
                    else {
                        packed.put(3, 2);
                        packed.put(axis, 6);
                    }
                }
                boolean changed = value >>> 18 != last >>> 18;
                if (repeat) packed.put(changed ? 1 : 0, 1);
                if (!repeat || changed) packed.put(value >>> 18, width);
                last = value;
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(packed.data);
        }

        public String encode() {
            byte[] data = new byte[bytes];
            for (int i = 0, at = 0; i < count; i++) {
                int state = cells[i] >>> 18;
                int packed = cells[i] << 6 | Math.min(63, state);
                data[at++] = (byte) (packed >>> 16);
                data[at++] = (byte) (packed >>> 8);
                data[at++] = (byte) packed;
                if (state >= 128) data[at++] = (byte) (128 | (state >>> 8));
                if (state >= 63) data[at++] = (byte) state;
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
        }
    }

    private static final class Bits {
        final byte[] data;
        int offset;

        Bits(byte[] data) { this.data = data; }

        void put(int value, int width) {
            while (width > 0) {
                int shift = offset & 7;
                int n = Math.min(8 - shift, width);
                data[offset >>> 3] |= (byte) (value << shift);
                offset += n;
                value >>>= n;
                width -= n;
            }
        }

        int take(int width) {
            if (offset + width > data.length * 8) throw new IllegalArgumentException("Incomplete Scene Cell");
            int value = 0;
            for (int read = 0; read < width;) {
                int shift = offset & 7;
                int n = Math.min(8 - shift, width - read);
                value |= (data[offset >>> 3] >>> shift & (1 << n) - 1) << read;
                offset += n;
                read += n;
            }
            return value;
        }
    }

    public static void readCompact(String encoded, CellConsumer consumer) {
        if (encoded.length() > (MAX_BLOCKS * 8 * 4 + 2) / 3) throw new IllegalArgumentException("Scene Cells Too Large");
        Bits packed = new Bits(Base64.getUrlDecoder().decode(encoded));
        int count = packed.take(11) + 1;
        int width = packed.take(4);
        boolean repeat = packed.take(1) != 0;
        if (count > MAX_BLOCKS * 2 || width > 13) throw new IllegalArgumentException("Invalid Scene Cell Header");
        int last = 0, state = 0;
        for (int i = 0; i < count; i++) {
            int value = 0;
            for (int shift = 0; shift < 18; shift += 6) {
                int delta = packed.take(2);
                int axis = delta == 3 ? packed.take(6) : (last >>> shift & 63) + delta - 1;
                if (axis < 0 || axis > 63) throw new IllegalArgumentException("Invalid Scene Cell");
                value |= axis << shift;
            }
            if (!repeat || packed.take(1) != 0) state = packed.take(width);
            if (state > MAX_PALETTE) throw new IllegalArgumentException("Invalid Scene State");
            consumer.accept((value >>> 12) - 32, (value >>> 6 & 63) - 32, (value & 63) - 32, state);
            last = value;
        }
        int tail = packed.data.length * 8 - packed.offset;
        if (tail >= 8 || packed.take(tail) != 0) throw new IllegalArgumentException("Invalid Scene Cell Padding");
    }

    @FunctionalInterface
    public interface CellConsumer {
        void accept(int dx, int dy, int dz, int state);
    }

    public static void readCells(String encoded, CellConsumer consumer) {
        if (encoded.length() > (MAX_BLOCKS * 8 * 4 + 2) / 3) throw new IllegalArgumentException("Scene Cells Too Large");
        byte[] bytes = Base64.getUrlDecoder().decode(encoded);
        int count = 0;
        for (int i = 0; i < bytes.length;) {
            if (++count > MAX_BLOCKS * 2 || i + 3 > bytes.length) throw new IllegalArgumentException("Invalid Scene Cells");
            int packed = (bytes[i++] & 255) << 16 | (bytes[i++] & 255) << 8 | (bytes[i++] & 255);
            int state = packed & 63;
            if (state == 63) {
                if (i == bytes.length) throw new IllegalArgumentException("Incomplete Scene Cell");
                state = bytes[i++] & 255;
                if (state >= 128) {
                    if (i == bytes.length) throw new IllegalArgumentException("Incomplete Scene Cell");
                    state = (state & 127) << 8 | (bytes[i++] & 255);
                }
                if (state < 63 || state > MAX_PALETTE) throw new IllegalArgumentException("Invalid Scene State");
            }
            consumer.accept((packed >>> 18) - 32, ((packed >>> 12) & 63) - 32, ((packed >>> 6) & 63) - 32, state);
        }
    }

    private PlayerSceneView() {}
}
