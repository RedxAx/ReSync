package restudio.resync.modules;

import org.tukaani.xz.BasicArrayCache;
import org.tukaani.xz.FinishableWrapperOutputStream;
import org.tukaani.xz.LZMA2Options;
import restudio.resync.protocol.ReSyncCompression;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

enum RecordingArchive implements ReSyncCompression {
    INSTANCE, HISTORY;

    private static final BasicArrayCache CACHE = new BasicArrayCache();

    @Override public String algorithm() { return "lzma2"; }

    private static LZMA2Options options(boolean history) throws IOException {
        var options = new LZMA2Options(history ? 4 : 6);
        options.setDictSize(history ? 128 << 10 : 2 << 20);
        options.setPb(0);
        if (history) {
            options.setMode(LZMA2Options.MODE_FAST);
            options.setMatchFinder(LZMA2Options.MF_HC4);
            options.setNiceLen(16);
            options.setDepthLimit(8);
        }
        return options;
    }

    @Override public byte[] compress(byte[] payload) {
        var bytes = new ByteArrayOutputStream(this == HISTORY ? Math.min(payload.length, 32 << 10) : 32);
        try (var stream = options(this == HISTORY).getOutputStream(new FinishableWrapperOutputStream(bytes), CACHE)) {
            stream.write(payload);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    @Override public byte[] decompress(byte[] payload, int maximumOutputBytes) {
        return read(new ByteArrayInputStream(payload), maximumOutputBytes, null);
    }

    byte[] block(byte[] frame, int offset, int size) {
        byte[] output = new byte[size];
        block(frame, offset, frame.length - offset, size, output);
        return output;
    }

    static void block(byte[] frame, int offset, int length, int size, byte[] output) {
        if (offset < 0 || length < 0 || offset > frame.length - length || size < 0 || size > output.length || output == frame) {
            throw new IllegalArgumentException("Invalid Recording Block Range");
        }
        read(new ByteArrayInputStream(frame, offset, length), size, output);
    }

    private static byte[] read(ByteArrayInputStream source, int size, byte[] output) {
        try (var stream = options(false).getInputStream(source, CACHE)) {
            byte[] data = output == null ? stream.readNBytes(size) : output;
            if (output != null && stream.readNBytes(data, 0, size) != size) throw new IOException("Incomplete Recording Block");
            if (stream.read() != -1 || source.available() != 0) throw new IOException("Invalid Recording Block");
            return data;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid Recording Block", e);
        }
    }
}
