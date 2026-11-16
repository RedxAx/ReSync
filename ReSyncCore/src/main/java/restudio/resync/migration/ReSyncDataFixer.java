package restudio.resync.migration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class ReSyncDataFixer {
    public static final String VERSION_FILE = "data-version";
    private final int currentVersion;
    private final Map<Integer, ReSyncDataFix> fixes = new TreeMap<>();

    public ReSyncDataFixer(int currentVersion, Collection<? extends ReSyncDataFix> fixes) {
        if (currentVersion < 1) {
            throw new IllegalArgumentException("Current ReSync Data Version Must Be Positive");
        }
        this.currentVersion = currentVersion;
        for (ReSyncDataFix fix : fixes == null ? List.<ReSyncDataFix>of() : fixes) {
            ReSyncDataFix value = Objects.requireNonNull(fix, "fix");
            if (value.targetVersion() != value.sourceVersion() + 1 || value.targetVersion() > currentVersion
                || this.fixes.put(value.sourceVersion(), value) != null) {
                throw new IllegalArgumentException("ReSync Data Fix Must Advance Exactly One Version: " + value.id());
            }
        }
        for (int version = 1; version < currentVersion; version++) {
            if (!this.fixes.containsKey(version)) {
                throw new IllegalArgumentException("ReSync Data Fix Is Missing For Version " + version);
            }
        }
    }

    public int currentVersion() {
        return currentVersion;
    }

    public Result apply(Path dataRoot) throws IOException {
        return apply(dataRoot, currentVersion);
    }

    public Result apply(Path dataRoot, int unversionedBaseline) throws IOException {
        if (unversionedBaseline < 1 || unversionedBaseline > currentVersion) {
            throw new IllegalArgumentException("Unversioned ReSync Data Baseline Is Unsupported");
        }
        Path file = dataRoot.resolve(VERSION_FILE);
        boolean versioned = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        if (!versioned && unversionedBaseline == currentVersion) {
            write(file, currentVersion);
            return new Result(currentVersion, currentVersion, List.of());
        }
        int installed = versioned ? read(file) : unversionedBaseline;
        if (installed < 1) {
            throw new MigrationException("ReSync Data Version Must Be Positive: " + file);
        }
        if (installed > currentVersion) {
            throw new MigrationException("ReSync Data Version " + installed + " Is Newer Than Supported Version " + currentVersion);
        }
        List<String> applied = new ArrayList<>();
        for (int version = installed; version < currentVersion; version++) {
            ReSyncDataFix fix = fixes.get(version);
            fix.apply(new ReSyncDataFix.Context(dataRoot, version, version + 1));
            write(file, version + 1);
            applied.add(fix.id());
        }
        return new Result(installed, currentVersion, List.copyOf(applied));
    }

    private static int read(Path file) throws IOException {
        try {
            return Integer.parseInt(Files.readString(file, StandardCharsets.UTF_8).strip());
        } catch (NumberFormatException exception) {
            throw new MigrationException("ReSync Data Version Is Invalid: " + file, exception);
        }
    }

    private static void write(Path file, int version) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, version + "\n", StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public record Result(int sourceVersion, int targetVersion, List<String> appliedFixes) {
        public Result {
            appliedFixes = List.copyOf(appliedFixes);
        }

        public boolean changed() {
            return !appliedFixes.isEmpty();
        }
    }
}
