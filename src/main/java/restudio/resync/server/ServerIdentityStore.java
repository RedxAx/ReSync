package restudio.resync.server;

import restudio.resync.Log;
import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.contract.canonical.CanonicalHash;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.contract.install.LegacyStarterProject;
import restudio.resync.contract.install.ReSyncInstallationStatus;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.migration.MigrationPaths.ValidatedRoot;
import restudio.resync.migration.ProductionAuthorityBundle;
import restudio.resync.migration.ProductionAuthoritySigner;
import restudio.resync.migration.ProductionAuthorityTrustAnchor;
import restudio.resync.migration.RebindablePersistenceParticipant;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class ServerIdentityStore implements RebindablePersistenceParticipant {
    public static final String OWNER = "resync.install-identity";
    public static final String FILE_NAME = "server-id";
    public static final String INSTALL_SIGNAL_FILE = ".resync-install.signal";
    public static final String AUTHORITY_FILE = ProductionAuthorityBundle.INSTALL_AUTHORITY_FILE;
    private static final String LEGACY_AUTHORITY_FILE = ".resync-install-authority.db";
    private static final String INSTALL_SIGNAL_PREFIX = "format=1\nstate=FRESH_INSTALL\nroot=EMPTY\n";
    private static final Set<String> RECORD_FIELDS = Set.of("formatVersion", "serverId", "state", "legacyAuthorityHash");
    private static final int MAXIMUM_RECORD_BYTES = 16384;
    private final Path scopeRoot;
    private final Binding binding;
    private final InstallRecord record;
    private final ValidatedRoot dataRoot;
    private final ValidatedRoot authorityRoot;
    private final FileValue authority;
    private final FileValue identity;
    private final FileValue signal;
    private final String authorityHash;
    private volatile ProductionAuthorityKeyStore authorityKeyStore;
    private boolean quiesced;

    private ServerIdentityStore(Path root, InstallRecord record, boolean fresh) throws IOException {
        this.scopeRoot = root;
        this.record = record;
        this.binding = new Binding(root.resolve(FILE_NAME), record.serverId(), fresh);
        this.dataRoot = MigrationPaths.requireValidatedRoot(root, "install identity data root");
        this.authorityRoot = MigrationPaths.requireValidatedRoot(root.resolve(ProductionAuthorityBundle.AUTHORITY_DIRECTORY), "install authority directory");
        this.authority = readFile(root, root.resolve(AUTHORITY_FILE));
        this.identity = readFile(root, binding.path());
        this.signal = readFile(root, binding.installSignalPath());
        requireBytes(authority.bytes(), record.bytes(), "Install Authority Changed During Admission");
        this.authorityHash = CanonicalHash.rawSha256(authority.bytes());
        healthCheck();
    }

    public static synchronized ServerIdentityStore open(Path path) throws IOException {
        return open(path, null, AuthorityFaultInjector.none(), ProjectionWriter.atomic(), root -> {});
    }

    static synchronized ServerIdentityStore open(Path path, ServerId configuredServerId) throws IOException {
        return open(path, configuredServerId, AuthorityFaultInjector.none(), ProjectionWriter.atomic(), root -> {});
    }

    static synchronized ServerIdentityStore open(Path path, ServerId configuredServerId,
                                               FreshInstallInitializer initializer) throws IOException {
        return open(path, configuredServerId, AuthorityFaultInjector.none(), ProjectionWriter.atomic(), initializer);
    }

    static synchronized ServerIdentityStore open(Path path, AuthorityFaultInjector faultInjector) throws IOException {
        return open(path, null, faultInjector, ProjectionWriter.atomic(), root -> {});
    }

    static synchronized ServerIdentityStore open(Path path, AuthorityFaultInjector faultInjector,
                                               ProjectionWriter projectionWriter) throws IOException {
        return open(path, null, faultInjector, projectionWriter, root -> {});
    }

    private static ServerIdentityStore open(Path path, ServerId configuredServerId, AuthorityFaultInjector injector,
                                            ProjectionWriter writer, FreshInstallInitializer initializer) throws IOException {
        Path identityPath = MigrationPaths.requirePath(Objects.requireNonNull(path, "path"), FILE_NAME);
        Path root = identityPath.getParent();
        if (root == null || !identityPath.getFileName().toString().equals(FILE_NAME)) {
            throw new IOException("Server Identity Path Must End In server-id");
        }
        Objects.requireNonNull(injector, "faultInjector");
        Objects.requireNonNull(writer, "projectionWriter");
        Objects.requireNonNull(initializer, "initializer");
        Files.createDirectories(root);
        ValidatedRoot originalRoot = MigrationPaths.requireValidatedRoot(root, "server identity data root");
        Path authorityPath = root.resolve(AUTHORITY_FILE);
        Path signalPath = root.resolve(INSTALL_SIGNAL_FILE);
        InstallRecord record;
        if (exists(authorityPath)) {
            record = readRecord(root);
            injector.cut(AuthorityCut.AFTER_AUTHORITY_REOPEN);
        } else if (exists(identityPath) || exists(signalPath)) {
            if (!exists(identityPath) || !exists(signalPath)) {
                throw new IOException("ReSync Install Identity Pair Is Incomplete: " + root);
            }
            ServerId id = readIdentity(root, identityPath);
            requireBytes(readFile(root, signalPath).bytes(), installSignal(id), "Install Signal Does Not Match Server Identity");
            requireConfiguredIdentity(configuredServerId, id);
            String legacyHash = "";
            Path anchorPath = root.resolve(ProductionAuthorityKeyStore.TRUST_ANCHOR_RELATIVE_PATH);
            if (exists(anchorPath)) {
                ProductionAuthorityTrustAnchor anchor;
                try {
                    anchor = ProductionAuthorityTrustAnchor.fromCanonical(new String(readFile(root, anchorPath).bytes(), StandardCharsets.UTF_8));
                } catch (RuntimeException exception) {
                    throw new IOException("Legacy Production Authority Trust Anchor Is Invalid", exception);
                }
                if (!anchor.serverId().equals(id) || !anchor.installationId().equals(id.canonicalText())
                    || !anchor.authorityKeyId().equals(anchor.publicKeyFingerprint())) {
                    throw new IOException("Legacy Production Authority Trust Anchor Does Not Match Server Identity");
                }
                legacyHash = anchor.installAuthorityHash();
            }
            record = new InstallRecord(id, State.COMMITTED, legacyHash);
            writeRecord(root, record, true, injector);
        } else {
            prepareFreshIdentity(originalRoot);
            ServerId id = configuredServerId == null ? ServerId.random() : configuredServerId;
            record = new InstallRecord(id, State.PENDING, "");
            writeRecord(root, record, true, injector);
        }
        requireConfiguredIdentity(configuredServerId, record.serverId());
        originalRoot.requireRootIdentity();
        project(root, identityPath, identityBytes(record.serverId()), writer, injector,
            AuthorityCut.BEFORE_IDENTITY_PROJECTION, AuthorityCut.AFTER_IDENTITY_PROJECTION);
        project(root, signalPath, installSignal(record.serverId()), writer, injector,
            AuthorityCut.BEFORE_SIGNAL_PROJECTION, AuthorityCut.AFTER_SIGNAL_PROJECTION);
        boolean fresh = record.state() == State.PENDING;
        if (fresh) {
            initializer.prepare(root);
            originalRoot.requireRootIdentity();
            if (!record.equals(readRecord(root))) {
                throw new IOException("Install Identity Changed During Initialization");
            }
            requireBytes(readFile(root, identityPath).bytes(), identityBytes(record.serverId()), "Server Identity Changed During Initialization");
            requireBytes(readFile(root, signalPath).bytes(), installSignal(record.serverId()), "Install Signal Changed During Initialization");
            injector.cut(AuthorityCut.BEFORE_PROJECTION_COMMIT);
            record = new InstallRecord(record.serverId(), State.COMMITTED, record.legacyAuthorityHash());
            writeRecord(root, record, false, injector);
            injector.cut(AuthorityCut.AFTER_PROJECTION_COMMIT);
        }
        return new ServerIdentityStore(root, record, fresh);
    }

    private static void prepareFreshIdentity(ValidatedRoot dataRoot) throws IOException {
        Path root = dataRoot.path();
        for (String name : ReSyncInstallationStatus.INSTALL_ARTIFACTS) {
            Path path = root.resolve(name);
            MigrationPaths.requireNoSymlinkTraversal(root, path);
            if (exists(path)) {
                throw new IOException("Existing ReSync Data Has No Complete Install Identity: " + path);
            }
        }
        Path directory = root.resolve(ProductionAuthorityBundle.AUTHORITY_DIRECTORY);
        MigrationPaths.requireNoSymlinkTraversal(root, directory);
        if (exists(directory)) {
            MigrationPaths.requireDirectory(directory, "install authority directory");
            try (var children = Files.list(directory)) {
                if (children.findAny().isPresent()) {
                    throw new IOException("Existing ReSync Authority Has No Install Identity: " + directory);
                }
            }
        }
        Path assets = root.resolve("assets");
        MigrationPaths.requireNoSymlinkTraversal(root, assets);
        if (!exists(assets)) return;
        ValidatedRoot assetRoot = MigrationPaths.requireValidatedRoot(assets, "assets");
        try (var children = Files.list(assets)) {
            if (children.findAny().isEmpty()) return;
        }
        if (!isLegacyStarter(assets)) {
            throw new IOException("Existing ReSync Assets Have No Install Identity: " + assets);
        }
        dataRoot.requireRootIdentity();
        assetRoot.requireRootIdentity();
        Path archive = assets.resolveSibling("assets-starter-" + UUID.randomUUID());
        Files.move(assets, archive, StandardCopyOption.ATOMIC_MOVE);
        Log.info("Archived Empty ReSync Starter Project At " + archive);
    }

    private static boolean isLegacyStarter(Path assets) throws IOException {
        Set<String> directories = new HashSet<>();
        byte[] project = null;
        try (var entries = Files.walk(assets)) {
            var iterator = entries.skip(1).iterator();
            while (iterator.hasNext()) {
                Path entry = iterator.next();
                String name = assets.relativize(entry).toString().replace(entry.getFileSystem().getSeparator(), "/");
                if (name.equals("project.json")) {
                    if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || Files.size(entry) != LegacyStarterProject.PROJECT_BYTES) return false;
                    project = readFile(assets, entry).bytes();
                } else if (!LegacyStarterProject.DIRECTORIES.contains(name) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
                    || !directories.add(name)) {
                    return false;
                }
            }
        }
        return LegacyStarterProject.matches(project, directories);
    }

    private static void requireConfiguredIdentity(ServerId configured, ServerId durable) throws IOException {
        if (configured != null && !configured.equals(durable)) {
            throw new IOException("Configured ReSync Server Identity Does Not Match Durable Authority");
        }
    }

    @Override
    public String owner() {
        return OWNER;
    }

    public Binding binding() {
        return binding;
    }

    public Path path() {
        return binding.path();
    }

    public ServerId serverId() {
        return binding.serverId();
    }

    public boolean freshInstall() {
        return binding.freshInstall();
    }

    public Path installSignalPath() {
        return binding.installSignalPath();
    }

    public synchronized ProductionAuthoritySigner productionAuthoritySigner() {
        return productionAuthorityKeyStore();
    }

    synchronized ProductionAuthorityKeyStore productionAuthorityKeyStore() {
        if (authorityKeyStore == null) {
            authorityKeyStore = new ProductionAuthorityKeyStore(this);
        }
        return authorityKeyStore;
    }

    <T> T withProductionAuthority(ProductionAuthorityOperation<T> operation) throws IOException {
        return Objects.requireNonNull(operation, "operation").execute(productionAuthorityKeyStore());
    }

    @Override
    public Path root() {
        return binding.path();
    }

    @Override
    public Path rebindScope() {
        return scopeRoot;
    }

    @Override
    public boolean owns(Path file) {
        Path candidate = MigrationPaths.requirePath(file, "file");
        if (candidate.equals(binding.path()) || candidate.equals(binding.installSignalPath())
            || candidate.equals(scopeRoot.resolve(AUTHORITY_FILE))) {
            return true;
        }
        Path authorityDirectory = scopeRoot.resolve(ProductionAuthorityBundle.AUTHORITY_DIRECTORY);
        if (!authorityDirectory.equals(candidate.getParent())) {
            return false;
        }
        String name = candidate.getFileName().toString();
        return name.equals(ProductionAuthorityKeyStore.PRIVATE_KEY_FILE) || name.equals(ProductionAuthorityKeyStore.LOCK_FILE)
            || name.matches("signing\\.key\\.[0-9a-f-]{36}\\.tmp");
    }

    @Override
    public synchronized void flush() throws IOException {
        healthCheck();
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
    public synchronized void rebind(Path activeRoot) throws IOException {
        if (!quiesced) {
            throw new IOException("Server Identity Must Be Quiesced Before Rebind");
        }
        if (!scopeRoot.equals(MigrationPaths.requireDirectory(activeRoot, "activeRoot"))) {
            throw new IOException("ReSync Install Identity Uses A Fixed Data Root");
        }
        healthCheck();
    }

    @Override
    public synchronized void healthCheck() throws IOException {
        verifyOwnership();
        requireBytes(readFile(scopeRoot, scopeRoot.resolve(AUTHORITY_FILE)).bytes(), authority.bytes(), "Install Authority Changed");
        requireBytes(readFile(scopeRoot, binding.path()).bytes(), identityBytes(record.serverId()), "Server Identity Changed");
        requireBytes(readFile(scopeRoot, binding.installSignalPath()).bytes(), installSignal(record.serverId()), "Install Signal Changed");
        ProductionAuthorityKeyStore signer = authorityKeyStore;
        if (signer != null) {
            signer.healthCheck();
        }
        verifyOwnership();
    }

    public synchronized boolean isQuiesced() {
        return quiesced;
    }

    void verifyOwnership() throws IOException {
        dataRoot.requireRootIdentity();
        authorityRoot.requireRootIdentity();
        requireFileStamp(scopeRoot, scopeRoot.resolve(AUTHORITY_FILE), authority.stamp());
        requireFileStamp(scopeRoot, binding.path(), identity.stamp());
        requireFileStamp(scopeRoot, binding.installSignalPath(), signal.stamp());
    }

    String installAuthorityHash() throws IOException {
        verifyOwnership();
        return authorityHash;
    }

    String legacyAuthorityHash() {
        return record.legacyAuthorityHash();
    }

    void retireLegacyAuthority() throws IOException {
        verifyOwnership();
        for (String suffix : Set.of("", "-wal", "-shm", "-journal")) {
            Path file = scopeRoot.resolve(LEGACY_AUTHORITY_FILE + suffix);
            MigrationPaths.requireNoSymlinkTraversal(scopeRoot, file);
            if (exists(file) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Legacy Install Authority Artifact Is Invalid: " + file);
            }
        }
        for (String suffix : new String[]{"-wal", "-shm", "-journal", ""}) {
            verifyOwnership();
            Path file = scopeRoot.resolve(LEGACY_AUTHORITY_FILE + suffix);
            MigrationPaths.requireNoSymlinkTraversal(scopeRoot, file);
            if (exists(file)) {
                stamp(file);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Legacy Install Authority Artifact Changed Before Retirement: " + file);
                }
                Files.delete(file);
            }
        }
    }

    static Set<String> ownedFileNames() {
        return Set.of(FILE_NAME, INSTALL_SIGNAL_FILE, AUTHORITY_FILE,
            ProductionAuthorityBundle.AUTHORITY_DIRECTORY + "/" + ProductionAuthorityKeyStore.PRIVATE_KEY_FILE,
            ProductionAuthorityBundle.AUTHORITY_DIRECTORY + "/" + ProductionAuthorityKeyStore.LOCK_FILE);
    }

    static Optional<ServerId> durableAuthorityId(Path dataRoot) throws IOException {
        Path root = MigrationPaths.requireDirectory(dataRoot, "dataRoot");
        return exists(root.resolve(AUTHORITY_FILE)) ? Optional.of(readRecord(root).serverId()) : Optional.empty();
    }

    private static void project(Path root, Path target, byte[] bytes, ProjectionWriter writer, AuthorityFaultInjector injector,
                                AuthorityCut before, AuthorityCut after) throws IOException {
        MigrationPaths.requireNoSymlinkTraversal(root, target);
        if (exists(target)) {
            requireBytes(readFile(root, target).bytes(), bytes, "Install Identity Projection Conflicts: " + target);
            return;
        }
        injector.cut(before);
        writer.write(target, bytes);
        requireBytes(readFile(root, target).bytes(), bytes, "Install Identity Projection Write Failed: " + target);
        injector.cut(after);
    }

    private static InstallRecord readRecord(Path root) throws IOException {
        byte[] bytes = readFile(root, root.resolve(AUTHORITY_FILE)).bytes();
        try {
            Object decoded = CanonicalCodec.requireObject(CanonicalCodec.decode(bytes)).toJava();
            if (!(decoded instanceof Map<?, ?> value) || !value.keySet().equals(RECORD_FIELDS)
                || !"1".equals(String.valueOf(value.get("formatVersion")))) {
                throw new IllegalArgumentException("Install Authority Schema Is Unsupported");
            }
            InstallRecord record = new InstallRecord(ServerId.parseCanonicalText((String) value.get("serverId")),
                State.valueOf((String) value.get("state")), (String) value.get("legacyAuthorityHash"));
            requireBytes(bytes, record.bytes(), "Install Authority Is Not Canonical");
            return record;
        } catch (RuntimeException exception) {
            throw new IOException("Install Authority Record Is Invalid: " + root.resolve(AUTHORITY_FILE), exception);
        }
    }

    private static void writeRecord(Path root, InstallRecord record, boolean create, AuthorityFaultInjector injector) throws IOException {
        Path target = root.resolve(AUTHORITY_FILE);
        MigrationPaths.requireNoSymlinkTraversal(root, target);
        Files.createDirectories(target.getParent());
        MigrationPaths.requireDirectory(target.getParent(), "install authority directory");
        injector.cut(AuthorityCut.BEFORE_AUTHORITY_WRITE);
        injector.cut(AuthorityCut.BEFORE_AUTHORITY_COMMIT);
        if (create) {
            AtomicFiles.writeNew(target, record.bytes());
        } else {
            AtomicFiles.write(target, record.bytes());
        }
        injector.cut(AuthorityCut.AFTER_AUTHORITY_WRITE);
        injector.cut(AuthorityCut.AFTER_AUTHORITY_COMMIT);
    }

    private static ServerId readIdentity(Path root, Path path) throws IOException {
        byte[] bytes = readFile(root, path).bytes();
        String value = new String(bytes, StandardCharsets.UTF_8);
        try {
            ServerId id = ServerId.parseCanonicalText(value.endsWith("\n") ? value.substring(0, value.length() - 1) : value);
            requireBytes(bytes, identityBytes(id), "Server Identity Is Not Canonical");
            return id;
        } catch (IllegalArgumentException exception) {
            throw new IOException("Server Identity Is Invalid: " + path, exception);
        }
    }

    private static byte[] identityBytes(ServerId serverId) {
        return (serverId.canonicalText() + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] installSignal(ServerId serverId) {
        String unsigned = INSTALL_SIGNAL_PREFIX + "server-id=" + serverId.canonicalText() + "\n";
        return (unsigned + "signal-hash=" + StorageSafety.sha256(unsigned) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static boolean exists(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static FileValue readFile(Path root, Path path) throws IOException {
        MigrationPaths.requireNoSymlinkTraversal(root, path);
        Stamp before = stamp(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || before.size() > MAXIMUM_RECORD_BYTES) {
            throw new IOException("Install Identity File Is Invalid Or Too Large: " + path);
        }
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAXIMUM_RECORD_BYTES + 1);
        }
        if (bytes.length > MAXIMUM_RECORD_BYTES || !before.equals(stamp(path))) {
            throw new IOException("Install Identity File Changed During Read: " + path);
        }
        return new FileValue(before, bytes);
    }

    private static Stamp stamp(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || !attributes.isRegularFile() && !attributes.isDirectory()) {
            throw new IOException("Install Identity Path Is Invalid: " + path);
        }
        return new Stamp(attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(), attributes.size());
    }

    private static void requireFileStamp(Path root, Path path, Stamp expected) throws IOException {
        MigrationPaths.requireNoSymlinkTraversal(root, path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !expected.equals(stamp(path))) {
            throw new IOException("Install Identity File Changed: " + path);
        }
    }

    private static void requireBytes(byte[] actual, byte[] expected, String message) throws IOException {
        if (!Arrays.equals(actual, expected)) {
            throw new IOException(message);
        }
    }

    public record Binding(Path path, ServerId serverId, boolean freshInstall) {
        public Binding {
            path = MigrationPaths.requirePath(path, FILE_NAME);
            serverId = Objects.requireNonNull(serverId, "serverId");
        }

        public Path installSignalPath() {
            return path.getParent().resolve(INSTALL_SIGNAL_FILE);
        }
    }

    private record Stamp(Object fileKey, FileTime created, FileTime modified, long size) {
    }

    private record FileValue(Stamp stamp, byte[] bytes) {
    }

    private record InstallRecord(ServerId serverId, State state, String legacyAuthorityHash) {
        private InstallRecord {
            Objects.requireNonNull(serverId, "serverId");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(legacyAuthorityHash, "legacyAuthorityHash");
            if (!legacyAuthorityHash.isEmpty() && !legacyAuthorityHash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Legacy Authority Hash Is Invalid");
            }
        }

        private byte[] bytes() {
            return CanonicalCodec.encode(JsonValue.fromJava(Map.of("formatVersion", 1,
                "serverId", serverId.canonicalText(), "state", state.name(), "legacyAuthorityHash", legacyAuthorityHash)));
        }
    }

    private enum State {
        PENDING,
        COMMITTED
    }

    enum AuthorityCut {
        AFTER_AUTHORITY_REOPEN,
        BEFORE_AUTHORITY_WRITE,
        AFTER_AUTHORITY_WRITE,
        BEFORE_AUTHORITY_COMMIT,
        AFTER_AUTHORITY_COMMIT,
        BEFORE_IDENTITY_PROJECTION,
        AFTER_IDENTITY_PROJECTION,
        BEFORE_SIGNAL_PROJECTION,
        AFTER_SIGNAL_PROJECTION,
        BEFORE_PROJECTION_COMMIT,
        AFTER_PROJECTION_COMMIT
    }

    @FunctionalInterface
    interface FreshInstallInitializer {
        void prepare(Path root) throws IOException;
    }

    @FunctionalInterface
    interface ProductionAuthorityOperation<T> {
        T execute(ProductionAuthorityKeyStore store) throws IOException;
    }

    @FunctionalInterface
    interface AuthorityFaultInjector {
        void cut(AuthorityCut point) throws IOException;

        static AuthorityFaultInjector none() {
            return point -> {};
        }
    }

    @FunctionalInterface
    interface ProjectionWriter {
        void write(Path target, byte[] bytes) throws IOException;

        static ProjectionWriter atomic() {
            return AtomicFiles::writeNew;
        }
    }
}
