package restudio.resync.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class RecordingTerrain {
    private static final int RAW = 1, TOP = 2, FLOOR = 6, COLUMN = 11, RUNS = 12, GAP = 13, HEIGHT = 14, MATERIAL = 15, LIGHT = 16, LENGTH = 17;
    private static final int PLANES = LENGTH + 1;
    private static final int GROUPS = 32;
    private static final int ARCHIVE_PLANES = PLANES + 2 * (GROUPS - 1);
    private static final int MIN_CHUNK = 8 + 2 + 256 * 4;
    private final byte[] block;
    private final Plane[] output;
    private final ByteBuffer[] input;
    private final boolean grouped;
    private int pos;

    record Span(int start, int length) {}

    private RecordingTerrain(byte[] block, Plane[] output, ByteBuffer[] input) {
        this.block = block;
        this.output = output;
        this.input = input;
        grouped = (output == null ? input.length : output.length) == ARCHIVE_PLANES;
    }

    static int limit(int size) {
        return size + ARCHIVE_PLANES * 4 + size / MIN_CHUNK * 8;
    }

    private static final class Plane extends ByteArrayOutputStream {
        void append(ByteBuffer data) {
            data.putInt(count).put(buf, 0, count);
        }
    }

    static byte[] split(byte[] block, int start, List<Span> spans, int first, boolean archive) {
        List<Span> chunks = new ArrayList<>();
        for (int i = first; i < spans.size(); i++) {
            Span span = spans.get(i);
            int offset = span.start - start;
            if (offset + span.length > block.length) break;
            if (span.length >= MIN_CHUNK) chunks.add(new Span(offset, span.length));
        }
        if (chunks.isEmpty()) return null;
        ByteBuffer raw = ByteBuffer.wrap(block);
        chunks.sort(Comparator.comparingLong(span -> raw.getLong(span.start)));
        Plane[] planes = new Plane[archive ? ARCHIVE_PLANES : PLANES];
        for (int i = RAW; i < planes.length; i++) planes[i] = new Plane();
        try {
            new RecordingTerrain(block, planes, null).transpose(chunks);
        } catch (IllegalArgumentException | IndexOutOfBoundsException unsupported) {
            return null;
        }
        int ranges = chunks.size() * 8;
        ByteBuffer data = ByteBuffer.allocate(block.length + ranges + planes.length * 4);
        data.putInt(ranges);
        for (Span span : chunks) data.putInt(span.start).putInt(span.length);
        for (int i = RAW; i < planes.length; i++) planes[i].append(data);
        return data.array();
    }

    static byte[] join(byte[] data, int length, List<Span> spans, int start, boolean archive) {
        ByteBuffer[] planes = new ByteBuffer[archive ? ARCHIVE_PLANES : PLANES];
        ByteBuffer source = ByteBuffer.wrap(data);
        try {
            int ranges = source.getInt();
            if (ranges <= 0 || ranges % 8 != 0 || ranges / 8 > length / MIN_CHUNK) throw invalid();
            List<Span> chunks = new ArrayList<>(ranges / 8);
            for (int i = 0; i < ranges; i += 8) chunks.add(new Span(source.getInt(), source.getInt()));
            for (int i = RAW; i < planes.length; i++) {
                int size = source.getInt();
                if (size < 0 || size > source.remaining()) throw invalid();
                planes[i] = source.slice();
                planes[i].limit(size);
                source.position(source.position() + size);
            }
            if (source.hasRemaining()) throw invalid();
            RecordingTerrain codec = new RecordingTerrain(new byte[length], null, planes);
            codec.transpose(chunks);
            for (int i = RAW; i < planes.length; i++) if (planes[i].hasRemaining()) throw invalid();
            if (spans != null) {
                chunks.sort(Comparator.comparingInt(Span::start));
                for (Span span : chunks) spans.add(new Span(start + span.start, span.length));
            }
            return codec.block;
        } catch (BufferUnderflowException | IndexOutOfBoundsException malformed) {
            throw invalid();
        }
    }

    private void transpose(List<Span> chunks) {
        List<Span> ordered = new ArrayList<>(chunks);
        ordered.sort(Comparator.comparingInt(Span::start));
        for (Span span : ordered) {
            if (span.start < pos || span.length < MIN_CHUNK || span.length > block.length - span.start) throw invalid();
            copy(span.start - pos);
            pos += span.length;
        }
        copy(block.length - pos);
        for (Span span : chunks) {
            pos = span.start;
            chunk(pos + span.length);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Recorded Terrain");
    }

    private void chunk(int end) {
        copy(8);
        names(word());
        columns(TOP, 256);
        columns(FLOOR, word());
        int biomes = next(RAW);
        names(biomes);
        copy(16);
        int extra = word();
        names(extra);
        int count = biomes + extra;
        if (count < 1 || count > 272) throw invalid();
        copy(32 * (32 - Integer.numberOfLeadingZeros(count - 1)));
        int columns = word(), previous = 0;
        if (columns > 256) throw invalid();
        for (int i = 0; i < columns; i++) {
            previous = next(COLUMN, previous);
            int runs = varint(RUNS);
            if (runs > (end - pos) / 3) throw invalid();
            for (int run = 0; run < runs; run++) {
                int gap = GAP;
                if (grouped) {
                    int group = materialGroup();
                    if (group != 0) gap = PLANES + (group - 1) * 2;
                }
                varint(gap);
                varint(gap + 1);
                varint(MATERIAL);
            }
        }
        int replaced = word();
        if (replaced > 256) throw invalid();
        for (int i = 0; i < replaced; i++) {
            next(RAW);
            varint(RAW);
        }
        while (pos < end) {
            next(LIGHT);
            varint(LENGTH);
        }
        if (pos != end) throw invalid();
    }

    private int materialGroup() {
        if (input != null) return input[MATERIAL].get(input[MATERIAL].position()) & (GROUPS - 1);
        int start = pos;
        for (int field = 0; field < 2; field++) {
            while (block[start++] < 0) if (start - pos >= 8) throw invalid();
        }
        return block[start] & (GROUPS - 1);
    }

    private void columns(int plane, int count) {
        if (count > 256) throw invalid();
        int index = 0, y = 0;
        for (int i = 0; i < count; i++) {
            if (plane == FLOOR) index = next(FLOOR + 4, index);
            next(plane);
            y = next(plane + 1, y);
            next(plane + 2);
            next(plane + 3);
        }
    }

    private void names(int count) {
        for (int i = 0; i < count; i++) copy(word());
    }

    private int word() { return next(RAW) << 8 | next(RAW); }

    private int varint(int plane) {
        int value = 0;
        for (int shift = 0; shift < 28; shift += 7) {
            int b = next(plane);
            value |= (b & 127) << shift;
            if (b < 128) return value;
        }
        throw invalid();
    }

    private void copy(int count) {
        if (count < 0 || count > block.length - pos) throw invalid();
        if (output != null) output[RAW].write(block, pos, count);
        else input[RAW].get(block, pos, count);
        pos += count;
    }

    private int next(int plane) { return next(plane, 0); }

    private int next(int plane, int previous) {
        if (output != null) output[plane].write(block[pos] - previous);
        else block[pos] = (byte) (input[plane].get() + previous);
        return block[pos++] & 255;
    }
}
