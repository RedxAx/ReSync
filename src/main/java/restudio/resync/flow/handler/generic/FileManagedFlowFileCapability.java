package restudio.resync.flow.handler.generic;

import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.LegacySqliteDatabase;
import restudio.resync.migration.MigrationPaths;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class FileManagedFlowFileCapability implements ManagedFlowFileCapability {
    public static final int MAXIMUM_FILE_BYTES = 16_777_216;
    private static final Set<String> RESERVED_NAMES = Set.of("con", "prn", "aux", "nul", "clock$", "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");
    private Path root;
    private BasicFileAttributes identity;
    private boolean closed;
    private boolean quiesced;
    private IOException failure;
    private FileChannel leaseChannel;
    private FileLock lease;

    public FileManagedFlowFileCapability(Path dataRoot) {
        try {
            Path data = MigrationPaths.requireDirectory(dataRoot, "ReSync Data Root");
            Path candidate = data.resolve(ROOT_DIRECTORY);
            MigrationPaths.requireNoSymlinkTraversal(data, candidate);
            Files.createDirectories(candidate);
            bind(candidate);
        } catch (IOException | RuntimeException exception) {
            throw new IllegalArgumentException("Cannot Open Managed Flow Files: " + exception.getMessage(), exception);
        }
    }

    @Override
    public synchronized Path root() {
        return root;
    }

    @Override
    public synchronized Path persistenceRoot() {
        return root;
    }

    @Override
    public synchronized List<Path> persistenceFiles() {
        return List.of(root);
    }

    @Override
    public synchronized boolean available() {
        return !closed && !quiesced && failure == null;
    }

    @Override
    public synchronized String failureReason() {
        return failure != null ? failure.getMessage() : closed ? "Managed Flow Files Are Closed" : quiesced ? "Managed Flow Files Are Paused" : "";
    }

    @Override
    public IOException postCommitCleanupFailure() {
        return null;
    }

    @Override
    public synchronized String normalize(String path) throws AccessException {
        return normalizePath(path);
    }

    private static String normalizePath(String path) throws AccessException {
        if (path == null || path.isBlank()) {
            throw new AccessException("FILE_PATH_REQUIRED", "File path is required");
        }
        if (path.indexOf('\u0000') >= 0 || path.indexOf('\\') >= 0 || path.length() > 4096) {
            throw new AccessException("FILE_PATH_INVALID", "File path is invalid");
        }
        if (path.startsWith("/") || path.matches("^[A-Za-z]:.*")) {
            throw new AccessException("FILE_PATH_ABSOLUTE", "File path must be relative to the managed flow-file root");
        }
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (parts.isEmpty()) {
                    throw new AccessException("FILE_PATH_OUTSIDE_MANAGED_ROOT", "File path must stay inside the managed flow-file root");
                }
                parts.removeLast();
            } else {
                if (part.indexOf(':') >= 0 || part.chars().anyMatch(value -> value < 32) || part.endsWith(".") || part.endsWith(" ") || reserved(part)) {
                    throw new AccessException("FILE_PATH_INVALID", "File path contains a reserved or unsafe segment");
                }
                parts.add(part);
            }
        }
        return String.join("/", parts);
    }

    public static void migrateLegacy(Path database) throws IOException {
        LegacySqliteDatabase.migrate(database, connection -> importLegacy(database.getParent(), connection));
    }

    private static void importLegacy(Path directory, Connection connection) throws IOException, SQLException {
        try (var statement = connection.createStatement(); var metadata = statement.executeQuery(
            "SELECT id, schema_id, format_version, writer_id, writer_version, origin, contract_version FROM managed_flow_file_store_metadata")) {
            if (!metadata.next() || metadata.getInt(1) != 1 || !"resync-managed-flow-files".equals(metadata.getString(2))
                || metadata.getInt(3) != 1 || !"resync.flow.files".equals(metadata.getString(4)) || metadata.getInt(5) != 1
                || !supportedLegacyOrigin(metadata.getString(6))
                || metadata.getInt(7) != 1 || metadata.next()) {
                throw new IOException("Unsupported Legacy Managed Flow File Metadata");
            }
        }
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(
            "SELECT path, kind, typeof(content), length(content), content FROM managed_files ORDER BY path COLLATE BINARY")) {
            if (!rows.next() || !"".equals(rows.getString(1)) || !"DIRECTORY".equals(rows.getString(2))
                || !"blob".equals(rows.getString(3)) || rows.getLong(4) != 0) {
                throw new IOException("Invalid Legacy Managed Flow File Root");
            }
            while (rows.next()) {
                String path = rows.getString(1);
                String kind = rows.getString(2);
                if (!normalizePath(path).equals(path) || !"blob".equals(rows.getString(3))
                    || !"FILE".equals(kind) && !"DIRECTORY".equals(kind)) {
                    throw new IOException("Invalid Legacy Managed Flow File: " + path);
                }
                long size = rows.getLong(4);
                if (size > MAXIMUM_FILE_BYTES || "DIRECTORY".equals(kind) && size != 0) {
                    throw new IOException("Invalid Legacy Managed Flow File Size: " + path);
                }
                Path target = directory.resolve(path);
                MigrationPaths.requireNoSymlinkTraversal(directory, target);
                MigrationPaths.requireDirectory(target.getParent(), "Legacy Managed Flow File Parent");
                boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                if (exists) {
                    try (var entries = Files.list(target.getParent())) {
                        if (entries.noneMatch(entry -> entry.getFileName().toString().equals(target.getFileName().toString()))) {
                            throw new IOException("Legacy Managed Flow File Name Conflicts: " + path);
                        }
                    }
                }
                if ("DIRECTORY".equals(kind)) {
                    if (!exists) {
                        Files.createDirectory(target);
                        forceDirectory(target.getParent());
                    }
                    MigrationPaths.requireDirectory(target, "Legacy Managed Flow Directory");
                } else {
                    byte[] content = rows.getBytes(5);
                    decode(content);
                    if (!exists) {
                        AtomicFiles.writeNew(target, content);
                    } else if (!Arrays.equals(content, readBytes(target))) {
                        throw new IOException("Legacy Managed Flow File Content Conflicts: " + path);
                    }
                }
            }
        }
    }

    private static boolean supportedLegacyOrigin(String origin) {
        return "fresh-install".equals(origin) || "offline-migration-admitted".equals(origin);
    }

    @Override
    public synchronized String write(String path, String content) throws IOException {
        Path target = entry(path);
        byte[] bytes = encode(content);
        writable(target);
        AtomicFiles.write(target, bytes);
        return relative(target);
    }

    @Override
    public synchronized String append(String path, String content) throws IOException {
        Path target = entry(path);
        byte[] addition = encode(content);
        byte[] previous = Files.exists(target, LinkOption.NOFOLLOW_LINKS) ? readBytes(target) : new byte[0];
        if ((long) previous.length + addition.length > MAXIMUM_FILE_BYTES) {
            throw tooLarge();
        }
        byte[] combined = new byte[previous.length + addition.length];
        System.arraycopy(previous, 0, combined, 0, previous.length);
        System.arraycopy(addition, 0, combined, previous.length, addition.length);
        writable(target);
        AtomicFiles.write(target, combined);
        return relative(target);
    }

    @Override
    public synchronized String read(String path) throws IOException {
        return decode(readBytes(entry(path)));
    }

    @Override
    public synchronized List<String> readLines(String path) throws IOException {
        return read(path).lines().toList();
    }

    @Override
    public synchronized boolean delete(String path) throws IOException {
        Path target = entry(path);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new AccessException("FILE_NOT_FOUND", "File does not exist");
        }
        requireOrdinary(target);
        try {
            Files.delete(target);
        } catch (DirectoryNotEmptyException exception) {
            throw new AccessException("FILE_DIRECTORY_NOT_EMPTY", "Directory is not empty", exception);
        }
        forceDirectory(target.getParent());
        return true;
    }

    @Override
    public synchronized boolean exists(String path) throws IOException {
        Path target = resolve(path);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        requireOrdinary(target);
        return true;
    }

    @Override
    public synchronized String copy(String sourcePath, String destinationPath) throws IOException {
        Path source = entry(sourcePath);
        Path target = entry(destinationPath);
        different(source, target);
        byte[] bytes = readBytes(source);
        writable(target);
        AtomicFiles.write(target, bytes);
        return relative(target);
    }

    @Override
    public synchronized String move(String sourcePath, String destinationPath) throws IOException {
        Path source = entry(sourcePath);
        Path target = entry(destinationPath);
        different(source, target);
        requireFile(source);
        if (Files.size(source) > MAXIMUM_FILE_BYTES) {
            throw tooLarge();
        }
        writable(target);
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceDirectory(target.getParent());
        if (!source.getParent().equals(target.getParent())) {
            forceDirectory(source.getParent());
        }
        return relative(target);
    }

    @Override
    public synchronized List<String> list(String path) throws IOException {
        Path directory = resolve(path);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new AccessException("DIRECTORY_NOT_FOUND", "Directory does not exist");
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new AccessException("PATH_NOT_DIRECTORY", "Path is not a directory");
        }
        List<String> names = new ArrayList<>();
        try (var children = Files.newDirectoryStream(directory)) {
            for (Path child : children) {
                if (!reserved(child.getFileName().toString())) {
                    requireOrdinary(child);
                    names.add(child.getFileName().toString());
                }
            }
        }
        return names.stream().sorted(String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder())).toList();
    }

    @Override
    public synchronized String createDirectory(String path) throws IOException {
        Path directory = entry(path);
        directories(directory);
        return relative(directory);
    }

    @Override
    public synchronized long size(String path) throws IOException {
        Path file = entry(path);
        requireFile(file);
        return Files.size(file);
    }

    @Override
    public synchronized void quiesce() throws IOException {
        healthCheck();
        quiesced = true;
    }

    @Override
    public synchronized void resume() throws IOException {
        healthCheck();
        quiesced = false;
    }

    @Override
    public synchronized void rebind(Path persistenceRoot) throws IOException {
        if (closed) {
            throw new AccessException("FILE_CAPABILITY_UNAVAILABLE", "Managed Flow Files Are Closed");
        }
        if (!quiesced) {
            throw new AccessException("FILE_REBIND_REQUIRES_QUIESCE", "Managed flow-file storage must be quiesced before rebind");
        }
        try {
            Path candidate = MigrationPaths.requireDirectory(persistenceRoot, "Managed Flow File Root");
            if (!root.equals(candidate)) {
                throw new IOException("Managed Files Use A Fixed Data Folder");
            }
            healthCheck();
        } catch (IOException exception) {
            failure = exception;
            throw exception;
        }
    }

    @Override
    public synchronized void healthCheck() throws IOException {
        if (closed || failure != null || lease == null || !lease.isValid()) {
            throw new AccessException("FILE_CAPABILITY_UNAVAILABLE", failureReason(), failure);
        }
        try {
            MigrationPaths.requireDirectory(root, "Managed Flow File Root");
            BasicFileAttributes current = attributes(root);
            boolean same = identity.fileKey() != null || current.fileKey() != null
                ? Objects.equals(identity.fileKey(), current.fileKey()) : identity.creationTime().equals(current.creationTime());
            if (!same) {
                throw new IOException("Managed Flow File Root Was Replaced");
            }
        } catch (IOException exception) {
            failure = exception;
            throw exception;
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        quiesced = true;
        try {
            if (lease != null) lease.release();
        } finally {
            if (leaseChannel != null) leaseChannel.close();
        }
    }

    private void bind(Path candidate) throws IOException {
        Path directory = MigrationPaths.requireDirectory(candidate, "Managed Flow File Root");
        if (!directory.getFileName().toString().equals(ROOT_DIRECTORY)) {
            throw new IOException("Managed Flow File Root Must Be Named " + ROOT_DIRECTORY);
        }
        for (String name : List.of("managed-files.db", "managed-files.db-wal", "managed-files.db-shm", "managed-files.db-journal")) {
            Path legacy = directory.resolve(name);
            if (Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Legacy Managed Flow Database Exists At " + legacy + ". Export managed_files paths, directories and UTF8 content offline into " + directory + ", then move the database and its sidecars outside flow-files before retrying. SQLite is no longer loaded.");
            }
        }
        BasicFileAttributes nextIdentity = attributes(directory);
        Path lock = directory.resolve(".resync-files.lock");
        MigrationPaths.requireNoSymlinkTraversal(directory, lock);
        leaseChannel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            lease = leaseChannel.tryLock();
            if (lease == null) {
                throw new IOException("Managed Files Are Already Open: " + directory);
            }
        } catch (IOException | OverlappingFileLockException failure) {
            leaseChannel.close();
            throw new IOException("Managed Files Are Already Open: " + directory, failure);
        }
        root = directory;
        identity = nextIdentity;
        failure = null;
    }

    private Path resolve(String path) throws IOException {
        healthCheck();
        if (quiesced) {
            throw new AccessException("FILE_CAPABILITY_UNAVAILABLE", "Managed Flow Files Are Paused");
        }
        Path target = root.resolve(normalize(path)).normalize();
        MigrationPaths.requireNoSymlinkTraversal(root, target);
        return target;
    }

    private Path entry(String path) throws IOException {
        Path target = resolve(path);
        if (target.equals(root)) {
            throw new AccessException("FILE_PATH_INVALID", "File path must identify an entry below the managed flow-file root");
        }
        return target;
    }

    private void writable(Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            requireFile(target);
        }
        directories(target.getParent());
        MigrationPaths.requireNoSymlinkTraversal(root, target);
    }

    private void directories(Path directory) throws IOException {
        MigrationPaths.requireNoSymlinkTraversal(root, directory);
        Path current = root;
        for (Path part : root.relativize(directory)) {
            current = current.resolve(part);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current);
                forceDirectory(current.getParent());
            } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new AccessException("PATH_NOT_DIRECTORY", "Path is not a directory");
            }
        }
    }

    private static byte[] readBytes(Path file) throws IOException {
        requireFile(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > MAXIMUM_FILE_BYTES) {
                throw tooLarge();
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) channel.size());
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    break;
                }
            }
            ByteBuffer extra = ByteBuffer.allocate(1);
            if (channel.read(extra) > 0) {
                throw new IOException("Managed Flow File Changed While Reading");
            }
            byte[] bytes = new byte[buffer.position()];
            buffer.flip();
            buffer.get(bytes);
            decode(bytes);
            return bytes;
        }
    }

    private static byte[] encode(String content) throws IOException {
        String value = content == null ? "" : content;
        if (value.length() > MAXIMUM_FILE_BYTES) {
            throw tooLarge();
        }
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            if (encoded.remaining() > MAXIMUM_FILE_BYTES) {
                throw tooLarge();
            }
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException exception) {
            throw new AccessException("FILE_CONTENT_INVALID", "File content must be valid UTF8", exception);
        }
    }

    private static String decode(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exception) {
            throw new AccessException("FILE_CONTENT_INVALID", "File content must be valid UTF8", exception);
        }
    }

    private static void requireFile(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new AccessException("FILE_NOT_FOUND", "File does not exist");
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            throw new AccessException("FILE_NOT_REGULAR", "Path is not a regular file");
        }
    }

    private static void requireOrdinary(Path file) throws IOException {
        BasicFileAttributes attributes = attributes(file);
        if (attributes.isSymbolicLink() || !attributes.isDirectory() && !attributes.isRegularFile()) {
            throw new AccessException("FILE_PATH_INVALID", "Path must be an ordinary file or directory");
        }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static void different(Path source, Path target) throws AccessException {
        if (source.equals(target)) {
            throw new AccessException("FILE_PATH_INVALID", "Source and destination must differ");
        }
    }

    private String relative(Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static boolean reserved(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        String stem = lower.split("\\.", 2)[0];
        return lower.equals(".store") || lower.equals(".migration") || lower.equals(".resync")
            || lower.equals("managed_flow_file_store_metadata") || lower.startsWith(".resync-") || lower.startsWith("managed-files.db")
            || RESERVED_NAMES.contains(stem);
    }

    private static AccessException tooLarge() {
        return new AccessException("FILE_TOO_LARGE", "Managed Flow File Exceeds " + MAXIMUM_FILE_BYTES + " Bytes");
    }

    private static void forceDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }
}
