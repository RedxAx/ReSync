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
    INSTANCE;

    private final BasicArrayCache cache = new BasicArrayCache();

    @Override public String algorithm() { return "lzma2"; }

    private static LZMA2Options options() throws IOException {
        var options = new LZMA2Options(6);
        options.setDictSize(2 << 20);
        options.setPb(0);
        return options;
    }

    @Override public byte[] compress(byte[] payload) {
        var bytes = new ByteArrayOutputStream();
        try (var stream = options().getOutputStream(new FinishableWrapperOutputStream(bytes), cache)) {
            stream.write(payload);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    @Override public byte[] decompress(byte[] payload, int maximumOutputBytes) {
        var source = new ByteArrayInputStream(payload);
        try (var stream = options().getInputStream(source, cache)) {
            byte[] data = stream.readNBytes(maximumOutputBytes);
            if (stream.read() != -1 || source.available() != 0) throw new IOException("Invalid Recording Block");
            return data;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid Recording Block", e);
        }
    }
}
