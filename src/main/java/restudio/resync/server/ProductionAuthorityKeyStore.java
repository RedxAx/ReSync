package restudio.resync.server;

import restudio.resync.contract.canonical.CanonicalHash;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationException;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.migration.ProductionAuthorityBundle;
import restudio.resync.migration.ProductionAuthoritySigner;
import restudio.resync.migration.ProductionAuthorityTrustAnchor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

final class ProductionAuthorityKeyStore implements ProductionAuthoritySigner {
    static final String SECRETS_DIRECTORY = ".resync-secrets";
    static final String PRIVATE_KEY_FILE = "signing.key";
    static final String LOCK_FILE = "authority.lock";
    static final String TRUST_ANCHOR_DIRECTORY = ProductionAuthorityBundle.AUTHORITY_DIRECTORY;
    static final String TRUST_ANCHOR_FILE = "authority-trust-anchor.json";
    static final String TRUST_ANCHOR_RELATIVE_PATH = TRUST_ANCHOR_DIRECTORY + "/" + TRUST_ANCHOR_FILE;
    private static final int MAXIMUM_CANDIDATES = 128;
    private static final int MAXIMUM_FILE_BYTES = 16384;
    private static final byte[] KEY_CHECK_PAYLOAD = "resync-authority-private-key-check".getBytes(StandardCharsets.UTF_8);
    private static final Set<PosixFilePermission> PRIVATE_KEY_POSIX_PERMISSIONS = Set.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final Set<PosixFilePermission> SECRET_ROOT_POSIX_PERMISSIONS = Set.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final Set<AclEntryPermission> PRIVATE_KEY_ACL_PERMISSIONS = Set.copyOf(EnumSet.allOf(AclEntryPermission.class));
    private static final InitialLoadObserver NO_OBSERVER = new InitialLoadObserver() {};
    private static final Map<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final Map<LoadKey, CompletableFuture<Material>> JVM_LOADS = new ConcurrentHashMap<>();
    private final ServerIdentityStore identity;
    private final Path dataRoot;
    private final Path secretRoot;
    private final Path privateKeyPath;
    private final Path legacyDirectory;
    private final ServerId serverId;
    private final DirectoryForce directoryForce;
    private final InitialLoadObserver observer;
    private volatile Material material;

    ProductionAuthorityKeyStore(ServerIdentityStore identity) {
        this(identity, DirectoryForce.system(), NO_OBSERVER);
    }

    ProductionAuthorityKeyStore(ServerIdentityStore identity, DirectoryForce directoryForce) {
        this(identity, directoryForce, NO_OBSERVER);
    }

    ProductionAuthorityKeyStore(ServerIdentityStore identity, DirectoryForce directoryForce, InitialLoadObserver observer) {
        this.identity = Objects.requireNonNull(identity, "identity");
        this.dataRoot = identity.path().getParent();
        this.secretRoot = dataRoot.resolve(TRUST_ANCHOR_DIRECTORY);
        this.privateKeyPath = secretRoot.resolve(PRIVATE_KEY_FILE);
        this.legacyDirectory = dataRoot.getParent().resolve(SECRETS_DIRECTORY);
        this.serverId = identity.serverId();
        this.directoryForce = Objects.requireNonNull(directoryForce, "directoryForce");
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    @Override
    public ServerId serverId() {
        return serverId;
    }

    @Override
    public String installAuthorityHash() throws IOException {
        ensureIdentityStable();
        return identity.installAuthorityHash();
    }

    @Override
    public String signingPublicKey() throws IOException {
        return authority().anchor().publicKey();
    }

    @Override
    public String sign(byte[] canonicalPayload) throws IOException {
        Material current = authority();
        try {
            Signature signature = Signature.getInstance(ProductionAuthorityBundle.SIGNATURE_ALGORITHM);
            signature.initSign(current.pair().getPrivate());
            signature.update(Objects.requireNonNull(canonicalPayload, "canonicalPayload"));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException exception) {
            throw new IOException("Production Authority Signature Is Unavailable", exception);
        }
    }

    ProductionAuthorityTrustAnchor trustAnchor() throws IOException {
        return authority().anchor();
    }

    Path secretRoot() {
        return secretRoot;
    }

    Path privateKeyPath() {
        return privateKeyPath;
    }

    Path trustAnchorPath() {
        return secretRoot.resolve(TRUST_ANCHOR_FILE);
    }

    private synchronized Material authority() throws IOException {
        if (material == null) {
            material = loadInitialAuthority();
        }
        ensureIdentityStable();
        requireStamp(privateKeyPath, material.keyStamp(), true);
        requireStamp(trustAnchorPath(), material.anchorStamp(), false);
        return material;
    }

    synchronized void healthCheck() throws IOException {
        Material current = material;
        if (current == null) {
            return;
        }
        ensureIdentityStable();
        requireStamp(privateKeyPath, current.keyStamp(), true);
        requireStamp(trustAnchorPath(), current.anchorStamp(), false);
        Candidate key = readKey(privateKeyPath, current.anchor(), false);
        if (!Arrays.equals(key.pair().getPrivate().getEncoded(), current.pair().getPrivate().getEncoded())
            || !Arrays.equals(readFile(trustAnchorPath(), false).bytes(), current.anchor().canonicalBytes())) {
            throw new MigrationException("Production Authority Changed Outside The Persistence Boundary");
        }
        validatePair(current.anchor(), key.pair());
        requireStamp(privateKeyPath, current.keyStamp(), true);
        requireStamp(trustAnchorPath(), current.anchorStamp(), false);
    }

    private Material loadInitialAuthority() throws IOException {
        LoadKey key = new LoadKey(identity, privateKeyPath, directoryForce, observer);
        CompletableFuture<Material> created = new CompletableFuture<>();
        CompletableFuture<Material> pending = JVM_LOADS.putIfAbsent(key, created);
        if (pending != null) {
            observer.followerJoined();
            try {
                return pending.get();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException("Production Authority Initialization Was Interrupted", exception);
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof IOException ioException) {
                    throw ioException;
                }
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IOException("Production Authority Initialization Failed", cause);
            }
        }
        try {
            observer.leaderStarted();
            Material loaded;
            synchronized (JVM_LOCKS.computeIfAbsent(secretRoot, ignored -> new Object())) {
                ensureIdentityStable();
                MigrationPaths.requireDirectory(secretRoot, "authority directory");
                protectSecretRoot(secretRoot);
                Path lock = secretRoot.resolve(LOCK_FILE);
                MigrationPaths.requireNoSymlinkTraversal(dataRoot, lock);
                try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                    protectPrivateKey(lock);
                    try (FileLock lockLease = channel.tryLock()) {
                        if (lockLease == null) {
                            throw new IOException("Production Authority Is Being Initialized By Another Process");
                        }
                        loaded = loadOrCreate();
                    }
                }
            }
            created.complete(loaded);
            return loaded;
        } catch (IOException | RuntimeException | Error exception) {
            created.completeExceptionally(exception);
            throw exception;
        } finally {
            JVM_LOADS.remove(key, created);
            observer.finished();
        }
    }

    private Material loadOrCreate() throws IOException {
        ensureIdentityStable();
        ProductionAuthorityTrustAnchor anchor = existingAnchor();
        KeyPair pair;
        if (Files.exists(privateKeyPath, LinkOption.NOFOLLOW_LINKS)) {
            pair = readKey(privateKeyPath, anchor, false).pair();
            if (anchor == null) {
                if (!identity.legacyAuthorityHash().isEmpty()) {
                    throw new MigrationException("Production Authority Key And Trust Anchor Are Incomplete");
                }
                anchor = createTrustAnchor(pair.getPublic());
                validatePair(anchor, pair);
                AtomicFiles.writeNew(trustAnchorPath(), anchor.canonicalBytes());
            }
            validatePair(anchor, pair);
        } else if (anchor != null) {
            Candidate candidate = recoverKey(anchor);
            requireStamp(candidate.path(), candidate.file().stamp(), true);
            requireAnchor(anchor);
            publishKey(candidate.file().bytes());
            pair = readKey(privateKeyPath, anchor, false).pair();
            validatePair(anchor, pair);
        } else {
            if (!identity.legacyAuthorityHash().isEmpty()) {
                throw new MigrationException("Production Authority Key And Trust Anchor Are Incomplete");
            }
            List<Path> temporary = keyTemporaryFiles();
            if (temporary.isEmpty()) {
                pair = generateKeyPair();
                publishKey(keyBytes(pair));
            } else {
                Candidate selected = null;
                for (Path path : temporary) {
                    Candidate candidate = readKey(path, null, false);
                    validatePair(createTrustAnchor(candidate.pair().getPublic()), candidate.pair());
                    if (selected != null && (!Arrays.equals(selected.pair().getPrivate().getEncoded(), candidate.pair().getPrivate().getEncoded())
                        || !Arrays.equals(selected.pair().getPublic().getEncoded(), candidate.pair().getPublic().getEncoded()))) {
                        throw new MigrationException("Production Authority Signing Key Recovery Candidates Conflict");
                    }
                    selected = candidate;
                }
                if (selected == null) {
                    throw new MigrationException("Production Authority Signing Key Is Missing");
                }
                requireStamp(selected.path(), selected.file().stamp(), true);
                publishKey(selected.file().bytes());
                pair = selected.pair();
            }
            anchor = createTrustAnchor(pair.getPublic());
            validatePair(anchor, pair);
            AtomicFiles.writeNew(trustAnchorPath(), anchor.canonicalBytes());
        }
        requireAnchor(anchor);
        validatePair(anchor, pair);
        String currentHash = identity.installAuthorityHash();
        if (!anchor.installAuthorityHash().equals(currentHash)) {
            if (identity.legacyAuthorityHash().isEmpty()
                || !anchor.installAuthorityHash().equals(identity.legacyAuthorityHash())) {
                throw new MigrationException("Production Authority Trust Anchor Is Bound To A Different Installation");
            }
            ProductionAuthorityTrustAnchor rebound = createTrustAnchor(pair.getPublic());
            ensureIdentityStable();
            requireAnchor(anchor);
            AtomicFiles.write(trustAnchorPath(), rebound.canonicalBytes());
            anchor = rebound;
        }
        requireAnchor(anchor);
        Candidate loaded = readKey(privateKeyPath, anchor, false);
        validatePair(anchor, loaded.pair());
        FileValue anchorFile = readFile(trustAnchorPath(), false);
        if (!Arrays.equals(anchorFile.bytes(), anchor.canonicalBytes())) {
            throw new MigrationException("Production Authority Trust Anchor Changed During Startup");
        }
        identity.retireLegacyAuthority();
        return new Material(loaded.pair(), anchor, loaded.file().stamp(), anchorFile.stamp());
    }

    private ProductionAuthorityTrustAnchor existingAnchor() throws IOException {
        if (Files.exists(trustAnchorPath(), LinkOption.NOFOLLOW_LINKS)) {
            return readAnchor(trustAnchorPath());
        }
        List<Path> temporary = new ArrayList<>();
        try (var children = Files.list(secretRoot)) {
            var entries = children.iterator();
            while (entries.hasNext()) {
                Path entry = entries.next();
                String name = entry.getFileName().toString();
                if (publicationCandidate(name, TRUST_ANCHOR_FILE)) {
                    if (temporary.size() == MAXIMUM_CANDIDATES) {
                        throw new MigrationException("Production Authority Trust Anchor Candidates Are Too Numerous");
                    }
                    temporary.add(entry);
                }
            }
        }
        ProductionAuthorityTrustAnchor selected = null;
        for (Path path : temporary) {
            ProductionAuthorityTrustAnchor candidate = readAnchor(path);
            if (selected != null && !selected.canonical().equals(candidate.canonical())) {
                throw new MigrationException("Production Authority Trust Anchor Candidates Conflict");
            }
            selected = candidate;
        }
        if (selected != null) {
            Candidate key = Files.exists(privateKeyPath, LinkOption.NOFOLLOW_LINKS)
                ? readKey(privateKeyPath, selected, false) : recoverKey(selected);
            validatePair(selected, key.pair());
            AtomicFiles.writeNew(trustAnchorPath(), selected.canonicalBytes());
        }
        return selected;
    }

    private Candidate recoverKey(ProductionAuthorityTrustAnchor anchor) throws IOException {
        List<Path> paths = new ArrayList<>(keyTemporaryFiles());
        if (Files.exists(legacyDirectory, LinkOption.NOFOLLOW_LINKS)) {
            MigrationPaths.requireDirectory(legacyDirectory, "legacy authority secrets directory");
            try (var children = Files.list(legacyDirectory)) {
                var entries = children.iterator();
                while (entries.hasNext()) {
                    Path path = entries.next();
                    String name = path.getFileName().toString();
                    if (name.matches("\\.resync-install-authority-signing-[0-9a-f]{64}\\.key")
                        || name.matches("\\.resync-install-authority-signing-[0-9a-f]{64}\\.key\\.[0-9a-f-]{36}\\.tmp")) {
                        if (paths.size() == MAXIMUM_CANDIDATES) {
                            throw new MigrationException("Production Authority Signing Key Candidates Are Too Numerous");
                        }
                        paths.add(path);
                    }
                }
            }
        }
        paths.sort(Comparator.comparing(Path::toString));
        Candidate selected = null;
        for (Path path : paths) {
            Candidate candidate = readKey(path, anchor, path.startsWith(legacyDirectory));
            if (!matches(anchor, candidate.pair())) {
                continue;
            }
            if (selected != null && !Arrays.equals(selected.pair().getPrivate().getEncoded(), candidate.pair().getPrivate().getEncoded())) {
                throw new MigrationException("Production Authority Signing Key Recovery Candidates Conflict");
            }
            selected = candidate;
        }
        if (selected == null) {
            throw new MigrationException("Production Authority Key And Trust Anchor Are Incomplete");
        }
        return selected;
    }

    private List<Path> keyTemporaryFiles() throws IOException {
        List<Path> paths = new ArrayList<>();
        try (var children = Files.list(secretRoot)) {
            var entries = children.iterator();
            while (entries.hasNext()) {
                Path path = entries.next();
                String name = path.getFileName().toString();
                if (publicationCandidate(name, PRIVATE_KEY_FILE)) {
                    if (paths.size() == MAXIMUM_CANDIDATES) {
                        throw new MigrationException("Production Authority Signing Key Candidates Are Too Numerous");
                    }
                    paths.add(path);
                }
            }
        }
        return paths;
    }

    private static boolean publicationCandidate(String name, String target) throws IOException {
        if (!name.startsWith(target + ".") || !name.endsWith(".tmp")) return false;
        if (!name.substring(target.length() + 1).matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.tmp")) {
            throw new MigrationException("Production Authority Recovery File Name Is Invalid");
        }
        return true;
    }

    private Candidate readKey(Path path, ProductionAuthorityTrustAnchor anchor, boolean legacy) throws IOException {
        FileValue file = readFile(path, true);
        String content = decode(file.bytes());
        String[] lines = content.split("\n", -1);
        String publicValue;
        String privateValue;
        String unsigned;
        if (lines.length == 4 && lines[0].equals("format=2") && lines[1].startsWith("private-key=")
            && lines[2].startsWith("key-hash=") && lines[3].isEmpty()) {
            if (anchor == null) {
                throw new MigrationException("Production Authority Key And Trust Anchor Are Incomplete");
            }
            publicValue = anchor.publicKey();
            privateValue = lines[1].substring("private-key=".length());
            unsigned = lines[0] + "\n" + lines[1] + "\n";
            if (!lines[2].equals("key-hash=" + CanonicalHash.rawSha256(unsigned.getBytes(StandardCharsets.UTF_8)))) {
                throw new MigrationException("Production Authority Signing Key Hash Does Not Match");
            }
        } else if (!legacy && lines.length == 7 && lines[0].equals("format=3")
            && lines[1].equals("server-id=" + serverId.canonicalText()) && lines[2].startsWith("install-hash=")
            && lines[3].startsWith("public-key=") && lines[4].startsWith("private-key=")
            && lines[5].startsWith("key-hash=") && lines[6].isEmpty()) {
            if (!lines[2].equals("install-hash=" + identity.installAuthorityHash())) {
                throw new MigrationException("Production Authority Signing Key Is Bound To A Different Installation");
            }
            publicValue = lines[3].substring("public-key=".length());
            privateValue = lines[4].substring("private-key=".length());
            unsigned = String.join("\n", Arrays.copyOf(lines, 5)) + "\n";
            if (!lines[5].equals("key-hash=" + CanonicalHash.rawSha256(unsigned.getBytes(StandardCharsets.UTF_8)))) {
                throw new MigrationException("Production Authority Signing Key Hash Does Not Match");
            }
        } else {
            throw new MigrationException("Production Authority Signing Key Format Is Invalid");
        }
        try {
            KeyFactory factory = KeyFactory.getInstance(ProductionAuthorityBundle.SIGNATURE_ALGORITHM);
            byte[] privateBytes = canonicalBase64(privateValue);
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(privateBytes));
            PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(canonicalBase64(publicValue)));
            if (!Arrays.equals(privateBytes, privateKey.getEncoded())) {
                throw new MigrationException("Production Authority Signing Key Encoding Is Not Canonical");
            }
            return new Candidate(path, new KeyPair(publicKey, privateKey), file);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new MigrationException("Production Authority Signing Key Is Invalid", exception);
        }
    }

    private ProductionAuthorityTrustAnchor readAnchor(Path path) throws IOException {
        try {
            ProductionAuthorityTrustAnchor anchor = ProductionAuthorityTrustAnchor.fromCanonical(decode(readFile(path, false).bytes()));
            if (!anchor.serverId().equals(serverId) || !anchor.installationId().equals(serverId.canonicalText())
                || !anchor.authorityKeyId().equals(ProductionAuthorityTrustAnchor.fingerprint(anchor.publicKey()))
                || !anchor.installAuthorityHash().equals(identity.installAuthorityHash())
                    && (identity.legacyAuthorityHash().isEmpty() || !anchor.installAuthorityHash().equals(identity.legacyAuthorityHash()))) {
                throw new MigrationException("Production Authority Trust Anchor Is Bound To A Different Installation");
            }
            return anchor;
        } catch (IllegalArgumentException exception) {
            throw new MigrationException("Production Authority Trust Anchor Is Invalid", exception);
        }
    }

    private void requireAnchor(ProductionAuthorityTrustAnchor expected) throws IOException {
        if (!expected.canonical().equals(readAnchor(trustAnchorPath()).canonical())) {
            throw new MigrationException("Production Authority Trust Anchor Changed During Startup");
        }
    }

    private ProductionAuthorityTrustAnchor createTrustAnchor(PublicKey key) throws IOException {
        String publicValue = Base64.getEncoder().encodeToString(key.getEncoded());
        return ProductionAuthorityTrustAnchor.pinned(serverId, serverId.canonicalText(), identity.installAuthorityHash(),
            ProductionAuthorityTrustAnchor.fingerprint(publicValue), publicValue);
    }

    private static KeyPair generateKeyPair() throws IOException {
        try {
            return KeyPairGenerator.getInstance(ProductionAuthorityBundle.SIGNATURE_ALGORITHM).generateKeyPair();
        } catch (GeneralSecurityException exception) {
            throw new IOException("Production Authority Signing Key Is Unavailable", exception);
        }
    }

    private byte[] keyBytes(KeyPair pair) throws IOException {
        String unsigned = "format=3\nserver-id=" + serverId.canonicalText() + "\ninstall-hash=" + identity.installAuthorityHash()
            + "\npublic-key=" + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded())
            + "\nprivate-key=" + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n";
        return (unsigned + "key-hash=" + CanonicalHash.rawSha256(unsigned.getBytes(StandardCharsets.UTF_8)) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private void publishKey(byte[] bytes) throws IOException {
        Path temporary = secretRoot.resolve(PRIVATE_KEY_FILE + "." + UUID.randomUUID() + ".tmp");
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS)) {
            protectPrivateKey(temporary);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) <= 0) {
                    throw new IOException("Production Authority Signing Key Write Made No Progress");
                }
            }
            channel.force(true);
        }
        FileValue verified = readFile(temporary, true);
        if (!Arrays.equals(verified.bytes(), bytes)) {
            throw new MigrationException("Production Authority Signing Key Changed During Publication");
        }
        Files.createLink(privateKeyPath, temporary);
        requireStamp(privateKeyPath, verified.stamp(), true);
        if (directoryForce.force(secretRoot) == DirectoryForceOutcome.SUPPORTED) {
            Files.delete(temporary);
            directoryForce.force(secretRoot);
        }
    }

    private static boolean matches(ProductionAuthorityTrustAnchor anchor, KeyPair pair) throws IOException {
        if (!anchor.publicKey().equals(Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()))) {
            return false;
        }
        try {
            Signature signer = Signature.getInstance(ProductionAuthorityBundle.SIGNATURE_ALGORITHM);
            signer.initSign(pair.getPrivate());
            signer.update(KEY_CHECK_PAYLOAD);
            Signature verifier = Signature.getInstance(ProductionAuthorityBundle.SIGNATURE_ALGORITHM);
            verifier.initVerify(pair.getPublic());
            verifier.update(KEY_CHECK_PAYLOAD);
            return verifier.verify(signer.sign());
        } catch (GeneralSecurityException exception) {
            throw new MigrationException("Production Authority Signing Key Is Invalid", exception);
        }
    }

    private static void validatePair(ProductionAuthorityTrustAnchor anchor, KeyPair pair) throws IOException {
        if (!matches(anchor, pair)) {
            throw new MigrationException("Production Authority Private Key Does Not Match The Public Key");
        }
    }

    private FileValue readFile(Path path, boolean secret) throws IOException {
        Path root = path.startsWith(secretRoot) ? dataRoot : legacyDirectory;
        MigrationPaths.requireNoSymlinkTraversal(root, path);
        if (secret && !path.startsWith(legacyDirectory)) {
            requireProtectedPrivateKeyFile(path, "Production Authority Signing Key");
        }
        FileStamp before = stamp(path);
        if (before.size() > MAXIMUM_FILE_BYTES) {
            throw new MigrationException("Production Authority File Is Too Large: " + path);
        }
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAXIMUM_FILE_BYTES + 1);
        }
        if (bytes.length > MAXIMUM_FILE_BYTES || !before.equals(stamp(path))) {
            throw new MigrationException("Production Authority File Changed During Read: " + path);
        }
        return new FileValue(before, bytes);
    }

    private void requireStamp(Path path, FileStamp expected, boolean secret) throws IOException {
        Path root = path.startsWith(secretRoot) ? dataRoot : legacyDirectory;
        MigrationPaths.requireNoSymlinkTraversal(root, path);
        if (secret && !path.startsWith(legacyDirectory)) {
            requireProtectedPrivateKeyFile(path, "Production Authority Signing Key");
        }
        if (!expected.equals(stamp(path))) {
            throw new MigrationException("Production Authority File Changed Outside The Persistence Boundary: " + path);
        }
    }

    private static FileStamp stamp(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink()) {
            throw new MigrationException("Production Authority File Is Not A Regular File: " + path);
        }
        return new FileStamp(attributes.fileKey(), attributes.size(), attributes.creationTime(), attributes.lastModifiedTime());
    }

    private static String decode(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exception) {
            throw new MigrationException("Production Authority File Is Not UTF-8", exception);
        }
    }

    private static byte[] canonicalBase64(String value) {
        byte[] bytes = Base64.getDecoder().decode(value);
        if (!Base64.getEncoder().encodeToString(bytes).equals(value)) {
            throw new IllegalArgumentException("Production Authority Key Encoding Is Not Canonical");
        }
        return bytes;
    }

    private void ensureIdentityStable() throws IOException {
        if (!dataRoot.equals(identity.path().getParent()) || !serverId.equals(identity.serverId())) {
            throw new MigrationException("Production Authority Identity Changed Outside The Persistence Boundary");
        }
        identity.verifyOwnership();
    }

    private static void protectSecretRoot(Path path) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(SECRET_ROOT_POSIX_PERMISSIONS);
            if (!SECRET_ROOT_POSIX_PERMISSIONS.equals(posix.readAttributes().permissions())) {
                throw new MigrationException("Production Authority Secrets Root Permissions Are Not Restrictive");
            }
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS);
        if (acl != null) {
            UserPrincipal owner = Objects.requireNonNull(acl.getOwner(), "Production Authority Secrets Root Owner Is Missing");
            AclEntry entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(PRIVATE_KEY_ACL_PERMISSIONS).build();
            acl.setAcl(List.of(entry));
            List<AclEntry> entries = acl.getAcl();
            if (entries.size() != 1 || entries.getFirst().type() != AclEntryType.ALLOW
                || !owner.equals(entries.getFirst().principal())
                || !PRIVATE_KEY_ACL_PERMISSIONS.equals(entries.getFirst().permissions())) {
                throw new MigrationException("Production Authority Secrets Root Permissions Are Not Restrictive");
            }
            return;
        }
        throw new MigrationException("Production Authority Secrets Root Storage Cannot Be Secured");
    }

    private static void protectPrivateKey(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new MigrationException("Production Authority Signing Key Is Not A Regular File");
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(PRIVATE_KEY_POSIX_PERMISSIONS);
            if (!PRIVATE_KEY_POSIX_PERMISSIONS.equals(posix.readAttributes().permissions())) {
                throw new MigrationException("Production Authority Signing Key Permissions Are Not Restrictive");
            }
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS);
        if (acl != null) {
            UserPrincipal owner = Objects.requireNonNull(acl.getOwner(), "Production Authority Signing Key Owner Is Missing");
            AclEntry entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(PRIVATE_KEY_ACL_PERMISSIONS).build();
            acl.setAcl(List.of(entry));
            List<AclEntry> entries = acl.getAcl();
            if (entries.size() != 1 || entries.getFirst().type() != AclEntryType.ALLOW
                || !owner.equals(entries.getFirst().principal())
                || !PRIVATE_KEY_ACL_PERMISSIONS.equals(entries.getFirst().permissions())) {
                throw new MigrationException("Production Authority Signing Key Permissions Are Not Restrictive");
            }
            return;
        }
        throw new MigrationException("Production Authority Signing Key Storage Cannot Be Secured");
    }

    private static void requireProtectedPrivateKeyFile(Path path, String description) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new MigrationException(description + " Is Not A Regular File");
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            if (!PRIVATE_KEY_POSIX_PERMISSIONS.equals(posix.readAttributes().permissions())) {
                throw new MigrationException(description + " Permissions Are Not Restrictive");
            }
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS);
        if (acl != null) {
            UserPrincipal owner = Objects.requireNonNull(acl.getOwner(), description + " Owner Is Missing");
            List<AclEntry> entries = acl.getAcl();
            if (entries.size() != 1 || entries.getFirst().type() != AclEntryType.ALLOW
                || !owner.equals(entries.getFirst().principal())
                || !PRIVATE_KEY_ACL_PERMISSIONS.equals(entries.getFirst().permissions())) {
                throw new MigrationException(description + " Permissions Are Not Restrictive");
            }
            return;
        }
        throw new MigrationException(description + " Storage Cannot Be Secured");
    }

    private record FileStamp(Object fileKey, long size, FileTime created, FileTime modified) {
    }

    private record FileValue(FileStamp stamp, byte[] bytes) {
    }

    private record Candidate(Path path, KeyPair pair, FileValue file) {
    }

    private record Material(KeyPair pair, ProductionAuthorityTrustAnchor anchor, FileStamp keyStamp, FileStamp anchorStamp) {
    }

    private record LoadKey(ServerIdentityStore identity, Path keyPath, DirectoryForce force, InitialLoadObserver observer) {
    }

    enum DirectoryForceOutcome {
        SUPPORTED,
        UNSUPPORTED
    }

    @FunctionalInterface
    interface DirectoryForce {
        DirectoryForceOutcome force(Path path) throws IOException;

        static DirectoryForce system() {
            return path -> {
                try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                    return DirectoryForceOutcome.SUPPORTED;
                } catch (UnsupportedOperationException exception) {
                    return DirectoryForceOutcome.UNSUPPORTED;
                } catch (IOException exception) {
                    if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                        return DirectoryForceOutcome.UNSUPPORTED;
                    }
                    throw exception;
                }
            };
        }
    }

    interface InitialLoadObserver {
        default void leaderStarted() throws IOException {
        }

        default void followerJoined() {
        }

        default void finished() {
        }
    }
}
