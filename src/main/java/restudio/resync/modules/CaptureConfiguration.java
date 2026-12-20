package restudio.resync.modules;

import restudio.resync.migration.AtomicFiles;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.Retrace;
import restudio.resync.server.ReSyncConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

final class CaptureConfiguration {
    private final Path file;
    private final UUID authority;
    private CaptureSettings committed;

    CaptureConfiguration(Path directory, UUID authority) {
        this.file = directory.resolve("capture.settings");
        this.authority = authority;
    }

    private static String read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 200000) throw new IOException("Invalid Capture Settings");
        return Files.readString(path, StandardCharsets.US_ASCII);
    }

    CaptureSettings load(ReSyncConfig config) throws IOException {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            var loaded = CaptureSettings.decode(read(file));
            if (!authority.equals(loaded.authority())) throw new IOException("Capture Authority Changed");
            return committed = loaded;
        }
        var replay = new Retrace.Policy(false, 6, 60, 128L << 20);
        Path legacy = file.resolveSibling("recordings").resolve("capture.policy");
        if (Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) {
            var saved = Retrace.decodeRequest(read(legacy));
            if (!authority.equals(saved.cut().authority()) || !(saved.params() instanceof Retrace.Policy policy)) throw new IOException("Invalid Capture Policy");
            if (policy.enabled() || policy.seconds() >= 5 && policy.bytes() >= 1048576) replay = policy;
        }
        return committed = new CaptureSettings(authority, 0, config.isHistoryEnabled(), List.of(), true, true, true, true,
            config.getHistoryMaxBytes(), Math.toIntExact(config.getHistoryMaxAgeSeconds()), replay, false, 5,
            replay.seconds(), replay.seconds(), replay.seconds(), replay.seconds());
    }

    void initialize() throws IOException {
        if (committed != null && committed.revision() == 0 && Files.notExists(file, LinkOption.NOFOLLOW_LINKS))
            AtomicFiles.writeNew(file, committed.encode().getBytes(StandardCharsets.US_ASCII));
    }

    CaptureSettings commit(CaptureSettings proposal) throws IOException {
        if (!authority.equals(proposal.authority()) || committed == null || committed.revision() != proposal.revision())
            throw new IllegalArgumentException("Capture Settings Changed. Reload Before Saving");
        var next = proposal.committed();
        AtomicFiles.write(file, next.encode().getBytes(StandardCharsets.US_ASCII));
        return committed = next;
    }
}
