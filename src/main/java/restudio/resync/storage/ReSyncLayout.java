package restudio.resync.storage;

import restudio.resync.Log;
import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.contract.canonical.CanonicalHash;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.server.ConfigurationPersistenceParticipant;
import restudio.resync.server.ServerIdentityStore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

public final class ReSyncLayout {
    private static final String COORDINATION = ".resync-coordination";
    private static final String JOURNAL = ".layout-move.json";
    private static final Set<String> DISCARDED = Set.of(".migrations", "diagnostics", "catalog-startup-index",
        ".resync-install-authority.db", ".resync-install-authority.db-wal", ".resync-install-authority.db-shm",
        ".resync-install-authority.db-journal");
    private static final int MAXIMUM_CONTROL_BYTES = 65536;

    private ReSyncLayout() {
    }

    public static synchronized void prepare(Path dataRoot) throws IOException {
        Path target = MigrationPaths.requirePath(dataRoot, "dataRoot");
        Files.createDirectories(target);
        MigrationPaths.requireDirectory(target, "dataRoot");
        Path plugins = target.getParent();
        if (plugins == null) {
            throw new IOException("ReSync Data Root Has No Parent");
        }
        Path coordination = plugins.resolve(COORDINATION);
        Path pointer = coordination.resolve("restore-control/active-root");
        Path journal = target.resolve(JOURNAL);
        MigrationPaths.requireNoSymlinkTraversal(plugins, pointer);
        MigrationPaths.requireNoSymlinkTraversal(target, journal);
        Move move;
        if (exists(journal)) {
            move = readMove(journal);
        } else {
            if (!exists(pointer)) {
                return;
            }
            String relative = activeRoot(pointer);
            Path source = sourceRoot(coordination, relative);
            MigrationPaths.requireDirectory(source, "legacy active root");
            MigrationPaths.requireNoSymlinkTree(source);
            if (!exists(source.resolve(ServerIdentityStore.FILE_NAME)) && !exists(source.resolve(ServerIdentityStore.AUTHORITY_FILE))) {
                throw new IOException("ReSync Legacy Active Root Has No Install Identity: " + source);
            }
            checkConflicts(source, target, names(source));
            ServerIdentityStore identity = ServerIdentityStore.open(source.resolve(ServerIdentityStore.FILE_NAME));
            if (exists(source.resolve("authority/authority-trust-anchor.json")) || exists(source.resolve("authority/signing.key"))) {
                identity.productionAuthoritySigner().signingPublicKey();
            }
            List<String> entries = names(source);
            if (entries.size() > 1024 || entries.contains(JOURNAL)) {
                throw new IOException("ReSync Legacy Active Root Has Too Many Or Reserved Entries: " + source);
            }
            checkConflicts(source, target, entries);
            move = new Move(relative, CanonicalHash.rawSha256(readControl(pointer)), entries, false);
            AtomicFiles.writeNew(journal, move.bytes());
        }
        Path source = sourceRoot(coordination, move.root());
        if (exists(pointer)) {
            if (!move.root().equals(activeRoot(pointer)) || !move.pointerHash().equals(CanonicalHash.rawSha256(readControl(pointer)))) {
                throw new IOException("ReSync Active Root Pointer Changed During Layout Move: " + pointer);
            }
        } else if (!move.moved()) {
            throw new IOException("ReSync Active Root Pointer Is Missing During Layout Move: " + pointer);
        }
        if (!move.moved()) {
            MigrationPaths.requireDirectory(source, "legacy active root");
            MigrationPaths.requireNoSymlinkTree(source);
            requireKnownEntries(source, move.entries());
            checkConflicts(source, target, move.entries());
            for (String name : move.entries()) {
                if (DISCARDED.contains(name)) {
                    continue;
                }
                Path from = source.resolve(name);
                Path to = target.resolve(name);
                if (exists(from) && exists(to) && emptyNetworkTarget(from, to)) {
                    removeEmptyDirectories(to);
                }
                if (exists(from) && !exists(to)) {
                    MigrationPaths.requireNoSymlinkTraversal(target, to);
                    Files.move(from, to);
                    forceDirectory(source);
                    forceDirectory(target);
                }
                if (!exists(to)) {
                    throw new IOException("ReSync Layout Entry Is Missing From Both Roots: " + name);
                }
            }
            ServerIdentityStore identity = ServerIdentityStore.open(target.resolve(ServerIdentityStore.FILE_NAME));
            identity.productionAuthoritySigner().signingPublicKey();
            move = new Move(move.root(), move.pointerHash(), move.entries(), true);
            AtomicFiles.write(journal, move.bytes());
        } else {
            ServerIdentityStore identity = ServerIdentityStore.open(target.resolve(ServerIdentityStore.FILE_NAME));
            identity.productionAuthoritySigner().signingPublicKey();
        }
        for (String name : move.entries()) {
            if (!DISCARDED.contains(name) && !exists(target.resolve(name))) {
                throw new IOException("Moved ReSync Layout Entry Is Missing: " + name);
            }
            if (ConfigurationPersistenceParticipant.FILE_NAME.equals(name)) {
                requireConfigFile(target.resolve(name));
            }
        }
        if (exists(source)) {
            MigrationPaths.requireDirectory(source, "legacy active root");
            requireKnownEntries(source, move.entries());
            for (String name : names(source)) {
                if (ConfigurationPersistenceParticipant.FILE_NAME.equals(name)) {
                    requireMatchingConfig(source.resolve(name), target.resolve(name));
                    Files.delete(source.resolve(name));
                } else {
                    removeSource(source.resolve(name), DISCARDED.contains(name) ? null : target.resolve(name));
                }
            }
            Files.delete(source);
            forceDirectory(source.getParent());
        }
        if (exists(pointer)) {
            if (!move.pointerHash().equals(CanonicalHash.rawSha256(readControl(pointer)))) {
                throw new IOException("ReSync Active Root Pointer Changed Before Removal: " + pointer);
            }
            Files.delete(pointer);
            forceDirectory(pointer.getParent());
        }
        Files.delete(journal);
        forceDirectory(target);
        Log.info("Moved ReSync Data Into " + target);
    }

    private static Path sourceRoot(Path coordination, String relative) throws IOException {
        MigrationPaths.requireDirectory(coordination, "legacy coordination root");
        try {
            Path source = MigrationPaths.resolveInside(coordination, relative);
            if (source.startsWith(coordination.resolve("restore-control")) || source.getFileName().toString().equals(".resync-secrets")) {
                throw new IOException("ReSync Active Root Pointer Targets Control Data: " + source);
            }
            MigrationPaths.requireNoSymlinkTraversal(coordination, source);
            return source;
        } catch (IllegalArgumentException exception) {
            throw new IOException("ReSync Active Root Pointer Escapes Coordination Root", exception);
        }
    }

    private static String activeRoot(Path pointer) throws IOException {
        String text = new String(readControl(pointer), StandardCharsets.UTF_8);
        String[] lines = text.split("\n", -1);
        if (lines.length != 4 || !lines[0].equals("format=1") || !lines[1].startsWith("root=")
            || !lines[2].startsWith("hash=") || !lines[3].isEmpty()) {
            throw new IOException("ReSync Active Root Pointer Is Invalid: " + pointer);
        }
        try {
            String encoded = lines[1].substring("root=".length());
            byte[] bytes = Base64.getUrlDecoder().decode(encoded);
            String relative = new String(bytes, StandardCharsets.UTF_8);
            if (!Base64.getUrlEncoder().withoutPadding().encodeToString(relative.getBytes(StandardCharsets.UTF_8)).equals(encoded)
                || !lines[2].equals("hash=" + CanonicalHash.rawSha256(bytes))) {
                throw new IOException("ReSync Active Root Pointer Hash Or Encoding Is Invalid: " + pointer);
            }
            return MigrationPaths.requireRelative(relative);
        } catch (IllegalArgumentException exception) {
            throw new IOException("ReSync Active Root Pointer Is Invalid: " + pointer, exception);
        }
    }

    private static void checkConflicts(Path source, Path target, List<String> entries) throws IOException {
        for (String name : entries) {
            if (DISCARDED.contains(name)) {
                continue;
            }
            Path from = source.resolve(name);
            Path to = target.resolve(name);
            MigrationPaths.requireNoSymlinkTraversal(target, to);
            if (!exists(from)) {
                continue;
            }
            if (ConfigurationPersistenceParticipant.FILE_NAME.equals(name)) {
                if (exists(to)) {
                    requireMatchingConfig(from, to);
                } else {
                    requireConfigFile(from);
                }
            } else if (exists(to) && !emptyNetworkTarget(from, to) && !identical(from, to)) {
                throw new IOException("ReSync Layout Move Conflicts At " + to + ". Both Copies Were Preserved");
            }
        }
    }

    private static void requireConfigFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("ReSync Configuration Must Be A Regular File: " + path);
        }
    }

    private static void requireMatchingConfig(Path source, Path target) throws IOException {
        if (!readConfig(source).equals(readConfig(target))) {
            throw new IOException("ReSync Layout Move Conflicts At " + target + ". Both Copies Were Preserved");
        }
    }

    private static Properties readConfig(Path path) throws IOException {
        Properties properties = new Properties();
        try {
            properties.load(new ByteArrayInputStream(readControl(path)));
        } catch (IllegalArgumentException exception) {
            throw new IOException("ReSync Configuration Contains Invalid Properties: " + path, exception);
        }
        return properties;
    }

    private static boolean emptyNetworkTarget(Path source, Path target) throws IOException {
        if (!target.getFileName().toString().equals("network") || !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (var entries = Files.walk(target)) {
            return entries.allMatch(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
        }
    }

    private static void removeEmptyDirectories(Path root) throws IOException {
        MigrationPaths.requireDirectory(root, "empty network directory");
        for (String name : names(root)) {
            removeEmptyDirectories(root.resolve(name));
        }
        Files.delete(root);
    }

    private static boolean identical(Path source, Path target) throws IOException {
        requireEntry(source);
        requireEntry(target);
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            List<String> sourceNames = names(source);
            if (!sourceNames.equals(names(target))) {
                return false;
            }
            for (String name : sourceNames) {
                if (!identical(source.resolve(name), target.resolve(name))) {
                    return false;
                }
            }
            return true;
        }
        return Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.mismatch(source, target) == -1;
    }

    private static void removeSource(Path source, Path target) throws IOException {
        requireEntry(source);
        if (target != null) {
            requireEntry(target);
        }
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            if (target != null && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("ReSync Layout Cleanup Conflicts At " + target);
            }
            for (String name : names(source)) {
                removeSource(source.resolve(name), target == null ? null : target.resolve(name));
            }
        } else if (target != null && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.mismatch(source, target) != -1)) {
            throw new IOException("ReSync Layout Cleanup Conflicts At " + target + ". Both Copies Were Preserved");
        }
        Files.delete(source);
    }

    private static void requireKnownEntries(Path source, List<String> entries) throws IOException {
        for (String name : names(source)) {
            if (!entries.contains(name)) {
                throw new IOException("ReSync Legacy Root Changed During Layout Move: " + source.resolve(name));
            }
        }
    }

    private static List<String> names(Path directory) throws IOException {
        try (var children = Files.list(directory)) {
            return children.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static void requireEntry(Path path) throws IOException {
        MigrationPaths.requirePath(path, "layout entry");
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("ReSync Layout Entry Is Invalid: " + path);
        }
    }

    private static boolean exists(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static byte[] readControl(Path path) throws IOException {
        requireEntry(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAXIMUM_CONTROL_BYTES) {
            throw new IOException("ReSync Layout Control File Is Invalid Or Too Large: " + path);
        }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAXIMUM_CONTROL_BYTES + 1);
            if (bytes.length > MAXIMUM_CONTROL_BYTES) {
                throw new IOException("ReSync Layout Control File Is Too Large: " + path);
            }
            return bytes;
        }
    }

    private static Move readMove(Path path) throws IOException {
        byte[] bytes = readControl(path);
        try {
            Object decoded = CanonicalCodec.requireObject(CanonicalCodec.decode(bytes)).toJava();
            if (!(decoded instanceof Map<?, ?> value)
                || !value.keySet().equals(Set.of("formatVersion", "root", "pointerHash", "entries", "moved"))
                || !"1".equals(String.valueOf(value.get("formatVersion"))) || !(value.get("entries") instanceof List<?> entries)
                || !(value.get("moved") instanceof Boolean moved)) {
                throw new IllegalArgumentException("Layout Move Schema Is Unsupported");
            }
            List<String> names = new ArrayList<>();
            for (Object entry : entries) {
                String name = (String) entry;
                if (!MigrationPaths.requireRelative(name).equals(name) || name.contains("/") || name.equals(JOURNAL)) {
                    throw new IllegalArgumentException("Layout Move Entry Is Invalid");
                }
                names.add(name);
            }
            if (names.size() > 1024 || new HashSet<>(names).size() != names.size()) {
                throw new IllegalArgumentException("Layout Move Entries Are Invalid");
            }
            Move move = new Move(MigrationPaths.requireRelative((String) value.get("root")), (String) value.get("pointerHash"), List.copyOf(names), moved);
            if (!move.pointerHash().matches("[0-9a-f]{64}") || !Arrays.equals(bytes, move.bytes())) {
                throw new IllegalArgumentException("Layout Move Record Is Not Canonical");
            }
            return move;
        } catch (RuntimeException exception) {
            throw new IOException("ReSync Layout Move Journal Is Invalid: " + path, exception);
        }
    }

    private static void forceDirectory(Path path) {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }

    private record Move(String root, String pointerHash, List<String> entries, boolean moved) {
        private byte[] bytes() {
            return CanonicalCodec.encode(JsonValue.fromJava(Map.of("formatVersion", 1, "root", root,
                "pointerHash", pointerHash, "entries", entries, "moved", moved)));
        }
    }
}
