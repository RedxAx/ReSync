package restudio.resync.migration;

import org.sqlite.jdbc4.JDBC4Connection;
import restudio.resync.migration.MigrationPaths.ValidatedRoot;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

public final class LegacySqliteDatabase {
    private static final String ARCHIVE = ".legacy-sqlite";
    private static final List<String> SUFFIXES = List.of("", "-wal", "-journal", "-shm");
    private static final int OPEN_FLAGS = 0x00000002 | 0x00000040 | 0x00040000 | 0x01000000;

    private LegacySqliteDatabase() {
    }

    public static boolean present(Path database) {
        return files(database).stream().anyMatch(path -> Files.exists(path, LinkOption.NOFOLLOW_LINKS));
    }

    public static void migrate(Path database, Import importer) throws IOException {
        if (!present(database)) {
            return;
        }
        Path root = database.getParent().getParent();
        Path archive = root.resolve(ARCHIVE);
        MigrationPaths.requireNoSymlinkTraversal(root, archive);
        Files.createDirectories(archive);
        ValidatedRoot archived = MigrationPaths.requireValidatedRoot(archive, "Legacy Database Archive");
        restrictAccess(archive);
        Path lockPath = archive.resolve(".lock");
        try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) {
                throw new IOException("Legacy Database Migration Is Already Running: " + database);
            }
            migrate(database, importer, archived);
        } catch (OverlappingFileLockException exception) {
            throw new IOException("Legacy Database Migration Is Already Running: " + database, exception);
        }
    }

    private static void migrate(Path database, Import importer, ValidatedRoot archive) throws IOException {
        ValidatedRoot source = MigrationPaths.requireValidatedRoot(database.getParent(), "Legacy Database Directory");
        List<Path> paths = files(database);
        List<Path> targets = files(archive.path().resolve(database.getFileName()));
        List<Optional<BasicFileAttributes>> before = source.inspectDirectRegularFiles(paths, "Legacy Database File");
        List<Optional<BasicFileAttributes>> existing = archive.inspectDirectRegularFiles(targets, "Archived Legacy Database File");
        for (int index = 0; index < paths.size(); index++) {
            if (before.get(index).isPresent() && existing.get(index).isPresent()) {
                throw new IOException("Legacy Database Archive Conflicts With Source: " + paths.get(index));
            }
        }
        if (existing.getFirst().isEmpty() && before.getFirst().isEmpty()) {
            if (before.stream().anyMatch(Optional::isPresent) || existing.stream().anyMatch(Optional::isPresent)) {
                throw new IOException("Legacy Database Sidecars Have No Main File: " + database);
            }
            return;
        }
        if (existing.getFirst().isEmpty() && existing.stream().anyMatch(Optional::isPresent)) {
            throw new IOException("Legacy Database Archive Is Incomplete: " + database);
        }
        List<Path> inputs = new ArrayList<>();
        for (int index = 0; index < paths.size(); index++) {
            if (before.get(index).isPresent()) {
                inputs.add(paths.get(index));
            } else if (existing.get(index).isPresent()) {
                inputs.add(targets.get(index));
            }
        }
        SnapshotCheck check = () -> {
            requireUnchanged(source, paths, before);
            requireUnchanged(archive, targets, existing);
        };
        importCopy(inputs, check, importer);
        check.verify();
        for (int index = 0; index < paths.size(); index++) {
            if (before.get(index).isPresent()) {
                source.requireRootIdentity();
                archive.requireRootIdentity();
                Path target = targets.get(index);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Legacy Database Destination Appeared During Migration: " + target);
                }
                Files.move(paths.get(index), target, StandardCopyOption.ATOMIC_MOVE);
                StorageSafety.forceDirectory(archive.path());
                StorageSafety.forceDirectory(source.path());
            }
        }
    }

    private static void importCopy(List<Path> paths, SnapshotCheck check, Import importer) throws IOException {
        Path temporary = Files.createTempDirectory("resync-legacy-sqlite-");
        try {
            for (Path source : paths) {
                if (source.getFileName().toString().endsWith("-shm")) {
                    continue;
                }
                Path copy = temporary.resolve(source.getFileName());
                Files.copy(source, copy, LinkOption.NOFOLLOW_LINKS);
                if (!Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Legacy Database Source Is Not A Regular File: " + source);
                }
            }
            Path database = temporary.resolve(paths.getFirst().getFileName());
            Properties properties = new Properties();
            properties.setProperty("open_mode", Integer.toString(OPEN_FLAGS));
            String filename = database.toUri().toASCIIString();
            try (Connection connection = new JDBC4Connection("jdbc:sqlite:" + filename, filename, properties);
                 var statement = connection.createStatement()) {
                statement.execute("PRAGMA trusted_schema = OFF");
                try (var result = statement.executeQuery("PRAGMA quick_check(1)")) {
                    if (!result.next() || !"ok".equals(result.getString(1)) || result.next()) {
                        throw new IOException("Legacy SQLite Integrity Check Failed: " + paths.getFirst());
                    }
                }
                try (var violations = statement.executeQuery("PRAGMA foreign_key_check")) {
                    if (violations.next()) {
                        throw new IOException("Legacy SQLite References Are Incomplete: " + paths.getFirst());
                    }
                }
                statement.execute("PRAGMA query_only = ON");
                check.verify();
                importer.read(connection);
            } catch (SQLException | LinkageError exception) {
                throw new IOException("Legacy SQLite Migration Failed: " + paths.getFirst(), exception);
            }
        } finally {
            try (var copies = Files.newDirectoryStream(temporary)) {
                for (Path copy : copies) {
                    Files.delete(copy);
                }
            }
            Files.delete(temporary);
        }
    }

    private static void restrictAccess(Path directory) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(directory, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString("rwx------"));
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null) {
            throw new IOException("Cannot Restrict Legacy Database Archive Access: " + directory);
        }
        acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
            .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
    }

    private static void requireUnchanged(ValidatedRoot root, List<Path> paths, List<Optional<BasicFileAttributes>> expected)
        throws IOException {
        List<Optional<BasicFileAttributes>> actual = root.inspectDirectRegularFiles(paths, "Legacy Database File");
        for (int index = 0; index < paths.size(); index++) {
            if (!same(expected.get(index), actual.get(index))) {
                throw new IOException("Legacy Database Changed During Migration: " + paths.get(index));
            }
        }
    }

    private static boolean same(Optional<BasicFileAttributes> first, Optional<BasicFileAttributes> second) {
        if (first.isEmpty() || second.isEmpty()) {
            return first.isEmpty() && second.isEmpty();
        }
        BasicFileAttributes left = first.orElseThrow();
        BasicFileAttributes right = second.orElseThrow();
        return Objects.equals(left.fileKey(), right.fileKey()) && left.size() == right.size()
            && left.creationTime().equals(right.creationTime()) && left.lastModifiedTime().equals(right.lastModifiedTime());
    }

    private static List<Path> files(Path database) {
        return SUFFIXES.stream().map(suffix -> database.resolveSibling(database.getFileName() + suffix)).toList();
    }

    @FunctionalInterface
    public interface Import {
        void read(Connection connection) throws IOException, SQLException;
    }

    @FunctionalInterface
    private interface SnapshotCheck {
        void verify() throws IOException;
    }
}
