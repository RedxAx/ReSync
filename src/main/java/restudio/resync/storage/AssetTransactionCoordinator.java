package restudio.resync.storage;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.Log;
import restudio.flow.data.FlowSerializer;
import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.flow.storage.CoreGraphAssetCodec;
import restudio.resync.resources.JsonAssetStore;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.resources.AssetFileFormat;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

public final class AssetTransactionCoordinator implements AutoCloseable {
    private static final String STATE_FORMAT = "asset-store-state-v1";
    private static final String JOURNAL_FORMAT = "asset-store-journal-v1";
    private static final int MAX_ENTRIES = 100_000;
    private static final int MAX_ASSET_BYTES = 32 * 1024 * 1024;
    private static final int MAX_DOCUMENT_BYTES = 256 * 1024 * 1024;
    private static final String INTENT_FORMAT = "asset-transaction-intent-v1";
    private static final String STORE_DIRECTORY = ".store";
    private static final String LEGACY_COORDINATOR = ".asset-coordinator";
    private static final List<String> LEGACY_HISTORY = List.of(".transactions", ".snapshots", LEGACY_COORDINATOR, ".durability", ".mutation-intents");
    private static final int MUTATION_RETENTION = 256;
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");
    private static final Map<Path, RootContext> ROOTS = new LinkedHashMap<>();
    private final RootContext context;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final List<ListenerRegistration> registrations = new CopyOnWriteArrayList<>();
    private final ThreadLocal<JsonObject> transactionIntentScope = new ThreadLocal<>();

    public AssetTransactionCoordinator(Path canonicalRoot, Gson gson) throws IOException {
        this(canonicalRoot, gson, Clock.systemUTC());
    }

    public AssetTransactionCoordinator(Path canonicalRoot, Gson gson, Clock clock) throws IOException {
        this(canonicalRoot, gson, clock, null);
    }

    private AssetTransactionCoordinator(Path canonicalRoot, Gson gson, Clock clock, Startup startup) throws IOException {
        this.context = acquireRoot(canonicalRoot, gson, clock, startup);
    }

    public static final class Startup {
        private final Path file;
        private final byte[] bytes;
        private final List<MutationRecord> receipts;

        private Startup(Path file, byte[] bytes, List<MutationRecord> receipts) {
            this.file = file;
            this.bytes = bytes;
            this.receipts = List.copyOf(receipts);
        }
    }

    public static Startup prepare(Path assetsRoot) {
        try {
            Path store = MigrationPaths.requireDirectory(assetsRoot.resolve(STORE_DIRECTORY), "assetStore");
            Path file = store.resolve("mutations.jsonl");
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_ASSET_BYTES) return null;
            byte[] bytes = RootContext.readBytes(file, MAX_ASSET_BYTES);
            List<MutationRecord> receipts = new ArrayList<>();
            RootContext.decodeMutations(bytes, receipt -> {
                if (Thread.currentThread().isInterrupted() || receipts.size() >= MAX_ENTRIES) {
                    throw new IOException("Asset receipt preparation stopped");
                }
                receipts.add(receipt);
            });
            return new Startup(file, bytes, receipts);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    public static AssetTransactionCoordinator open(Path canonicalRoot, Gson gson, Startup startup) throws IOException {
        return new AssetTransactionCoordinator(canonicalRoot, gson, Clock.systemUTC(), startup);
    }

    public static AssetTransactionCoordinator open(Path canonicalRoot, Gson gson) throws IOException {
        return new AssetTransactionCoordinator(canonicalRoot, gson);
    }

    public static AssetTransactionCoordinator open(Path canonicalRoot, Gson gson, Clock clock) throws IOException {
        return new AssetTransactionCoordinator(canonicalRoot, gson, clock);
    }

    public Path canonicalRoot() {
        return context.root;
    }

    public Optional<CommittedAsset> committedAsset(AssetKey key) {
        Objects.requireNonNull(key, "key");
        requireOpen();
        Snapshot current = context.snapshot;
        ExpectedState state = current.states().get(key);
        return state == null ? Optional.empty()
            : Optional.of(new CommittedAsset(state, current.paths().get(key), current.lineages().get(key)));
    }

    public long committedSequence() {
        requireOpen();
        return context.snapshot.rootSequence();
    }

    public Snapshot committedSnapshot() {
        requireOpen();
        return context.snapshot;
    }

    public <T> T read(Function<Snapshot, T> reader) {
        Objects.requireNonNull(reader, "reader");
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.readLock().lock();
            try {
                return reader.apply(context.snapshot);
            } finally {
                context.lock.readLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    @FunctionalInterface
    interface SnapshotCheck {
        void validate(Snapshot snapshot) throws IOException;
    }

    void validateSnapshot(SnapshotCheck check) throws IOException {
        IOException failure = read(snapshot -> {
            try {
                if (context.hasJournal()) throw new IOException("Asset recovery is pending during validation");
                check.validate(snapshot);
                return null;
            } catch (IOException exception) {
                return exception;
            }
        });
        if (failure != null) throw failure;
    }

    private void requireOutsideRead() {
        if (context.lock.getReadHoldCount() != 0) {
            throw new IllegalStateException("Cannot change asset coordination during a snapshot read");
        }
    }

    public TransactionResult transact(TransactionRequest request) throws IOException {
        return transact(request, null);
    }

    public TransactionResult transact(TransactionRequest request, long expectedSequence) throws IOException {
        if (expectedSequence < 0L) {
            throw new IllegalArgumentException("Expected sequence cannot be negative");
        }
        return transact(request, Long.valueOf(expectedSequence));
    }

    private TransactionResult transact(TransactionRequest request, Long expectedSequence) throws IOException {
        Objects.requireNonNull(request, "request");
        requireOutsideRead();
        context.notificationLock.lock();
        try {
            recoverAndNotify();
            lifecycle.readLock().lock();
            TransactionResult result;
            try {
                requireOpen();
                context.lock.writeLock().lock();
                try {
                    result = context.transact(request, transactionIntentScope.get(), expectedSequence);
                } finally {
                    context.lock.writeLock().unlock();
                }
            } finally {
                lifecycle.readLock().unlock();
            }
            if (!result.replay()) {
                context.notifyListeners(result);
            }
            return result;
        } finally {
            context.notificationLock.unlock();
        }
    }

    public TransactionResult transactWithScope(TransactionRequest request, JsonObject scope) throws IOException {
        JsonObject previous = transactionIntentScope.get();
        JsonObject combined = previous == null ? new JsonObject() : previous.deepCopy();
        for (Map.Entry<String, JsonElement> field : scope.entrySet()) {
            if (combined.has(field.getKey()) && !combined.get(field.getKey()).equals(field.getValue())) {
                throw new IllegalArgumentException("Transaction scope already contains " + field.getKey());
            }
            combined.add(field.getKey(), field.getValue().deepCopy());
        }
        transactionIntentScope.set(combined);
        try {
            return transact(request);
        } finally {
            if (previous == null) {
                transactionIntentScope.remove();
            } else {
                transactionIntentScope.set(previous);
            }
        }
    }

    public <T> T withTransactionIntentScope(JsonObject scope, Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        JsonObject previous = transactionIntentScope.get();
        if (scope == null) {
            transactionIntentScope.remove();
        } else {
            transactionIntentScope.set(scope.deepCopy());
        }
        try {
            return action.get();
        } finally {
            if (previous == null) {
                transactionIntentScope.remove();
            } else {
                transactionIntentScope.set(previous);
            }
        }
    }

    public void healthCheck() throws IOException {
        requireOutsideRead();
        boolean recoveryPending;
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.writeLock().lock();
            try {
                MigrationPaths.requireDirectory(context.root, "assetRoot");
                recoveryPending = context.hasJournal();
            } finally {
                context.lock.writeLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
        if (recoveryPending) {
            context.notificationLock.lock();
            try {
                recoverAndNotify();
            } finally {
                context.notificationLock.unlock();
            }
        }
    }

    private void recoverAndNotify() throws IOException {
        if (!context.hasJournal()) {
            return;
        }
        TransactionResult recovered;
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.writeLock().lock();
            try {
                recovered = context.recover();
            } finally {
                context.lock.writeLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
        if (recovered != null) {
            context.notifyListeners(recovered);
        }
    }

    public void flush() throws IOException {
        healthCheck();
    }

    public Optional<MutationView> mutation(UUID mutationId) throws IOException {
        Objects.requireNonNull(mutationId, "mutationId");
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.readLock().lock();
            try {
                MutationRecord mutation = context.mutations.get(mutationId);
                return mutation == null ? Optional.empty() : Optional.of(new MutationView(mutationId, mutation.intentHash(),
                    mutation.intent(), mutation.result(), mutation.projectAfter()));
            } finally {
                context.lock.readLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public List<MutationView> retainedMutations() {
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.readLock().lock();
            try {
                return context.mutations.values().stream().map(mutation -> new MutationView(mutation.result().mutationId(),
                    mutation.intentHash(), mutation.intent(), mutation.result(), mutation.projectAfter())).toList();
            } finally {
                context.lock.readLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public List<StartupAdoption> startupAdoptions() {
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.readLock().lock();
            try {
                List<StartupAdoption> adoptions = new ArrayList<>();
                for (MutationRecord mutation : context.mutations.values()) {
                    JsonObject intent = mutation.intent();
                    JsonObject scope = intent.has("scope") && intent.get("scope").isJsonObject()
                        ? intent.getAsJsonObject("scope") : null;
                    if (scope == null || !scope.has("operation")
                        || !"startup-adoption".equals(scope.get("operation").getAsString())
                        || !adoptionProof(intent).has("adoptions")) continue;
                    JsonObject proof = adoptionProof(intent);
                    Map<AssetKey, AdoptionChange> changes = new LinkedHashMap<>();
                    for (JsonElement value : proof.getAsJsonArray("adoptions")) {
                        JsonObject item = value.getAsJsonObject();
                        AssetKey key = new AssetKey(requiredString(item, "type"), requiredString(item, "id"));
                        AdoptionChange change = new AdoptionChange(adoptionStamp(item.getAsJsonObject("before")),
                            adoptionStamp(item.getAsJsonObject("after")));
                        if (changes.putIfAbsent(key, change) != null) throw new IllegalStateException("Duplicate startup adoption key");
                    }
                    JsonObject project = proof.getAsJsonObject("projectAdoption");
                    adoptions.add(new StartupAdoption(mutation.result().rootSequence(), mutation.result().mutationId(), changes,
                        expectedProject(project.getAsJsonObject("before")), optionalMutation(project, "beforeMutation"),
                        mutation.result().project(), optionalMutation(project, "afterMutation"), mutation.projectAfter()));
                }
                return adoptions.stream().sorted(Comparator.comparingLong(StartupAdoption::rootSequence)).toList();
            } finally {
                context.lock.readLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private static JsonObject adoptionProof(JsonObject intent) {
        if (intent.has("adoptions")) return intent;
        JsonObject scope = intent.has("scope") && intent.get("scope").isJsonObject() ? intent.getAsJsonObject("scope") : null;
        return scope != null && scope.has("operation") && "startup-adoption".equals(scope.get("operation").getAsString())
            ? scope : intent;
    }

    private static AdoptionStamp adoptionStamp(JsonObject value) {
        return new AdoptionStamp(expectedState(value.getAsJsonObject("state")), optionalMutation(value, "mutationId"),
            requiredString(value, "payloadHash"));
    }

    private static AssetMutationId optionalMutation(JsonObject value, String field) {
        return value.has(field) ? new AssetMutationId(requiredString(value, field)) : null;
    }

    private static JsonObject adoptionStamp(ResourceEntry entry) {
        return adoptionStamp(new AdoptionStamp(entry == null ? Missing.INSTANCE : entry.state(),
            entry == null ? null : entry.mutationId(), entry == null ? "" : entry.payloadHash()));
    }

    private static JsonObject adoptionStamp(AdoptionStamp stamp) {
        JsonObject value = new JsonObject();
        value.add("state", expectedStateJson(stamp.state()));
        if (stamp.mutationId() != null) value.addProperty("mutationId", stamp.mutationId().value());
        value.addProperty("payloadHash", stamp.payloadHash());
        return value;
    }

    public Optional<MutationBytes> inspectMutation(UUID mutationId) throws IOException {
        Objects.requireNonNull(mutationId, "mutationId");
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.readLock().lock();
            try {
                MutationRecord mutation = context.mutations.get(mutationId);
                return mutation == null ? Optional.empty() : Optional.of(context.liveBytes(mutation));
            } finally {
                context.lock.readLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public byte[] evidenceAsset(AssetKey key) throws IOException {
        Objects.requireNonNull(key, "key");
        lifecycle.readLock().lock();
        try {
            requireOpen();
            context.lock.readLock().lock();
            try {
                ResourceEntry entry = context.resources.get(key);
                if (entry == null || !(entry.state() instanceof Live live)) {
                    throw new IOException("Asset is not live: " + key.canonical());
                }
                byte[] bytes = RootContext.readBytes(context.requireAssetPath(Path.of(entry.path())), MAX_ASSET_BYTES);
                if (!live.hash().equals(StorageSafety.sha256(bytes))) {
                    throw new IOException("Asset differs from committed state: " + key.canonical());
                }
                return bytes;
            } finally {
                context.lock.readLock().unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public ListenerRegistration addListener(PostCommitListener listener) {
        Objects.requireNonNull(listener, "listener");
        requireOpen();
        context.listeners.add(listener);
        ListenerRegistration registration = new ListenerRegistration(context, listener);
        registrations.add(registration);
        return registration;
    }

    public List<ListenerFailure> listenerFailures() {
        return List.copyOf(context.listenerFailures);
    }

    @Override
    public void close() throws IOException {
        requireOutsideRead();
        context.notificationLock.lock();
        try {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            lifecycle.writeLock().lock();
            try {
                registrations.forEach(ListenerRegistration::close);
                registrations.clear();
                releaseRoot(context);
            } finally {
                lifecycle.writeLock().unlock();
            }
        } finally {
            context.notificationLock.unlock();
        }
    }

    public void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("Asset transaction coordinator is closed");
        }
    }

    private static RootContext acquireRoot(Path requestedRoot, Gson gson, Clock clock, Startup startup) throws IOException {
        Path root = Objects.requireNonNull(requestedRoot, "canonicalRoot").toAbsolutePath().normalize();
        synchronized (ROOTS) {
            RootContext existing = ROOTS.get(root);
            if (existing != null) {
                existing.references++;
                return existing;
            }
            RootContext context = RootContext.open(root, gson, clock, startup);
            ROOTS.put(root, context);
            return context;
        }
    }

    private static void releaseRoot(RootContext context) throws IOException {
        synchronized (ROOTS) {
            if (--context.references > 0 || context.deliveries > 0) {
                return;
            }
            ROOTS.remove(context.root);
            context.release();
        }
    }

    private record ResourceEntry(AssetKey key, String path, ExpectedState state, AssetMutationId mutationId,
                                 String payloadHash, String serverId, boolean core) {
        private ResourceEntry(AssetKey key, String path, ExpectedState state, AssetMutationId mutationId) {
            this(key, path, state, mutationId, "", "", false);
        }
    }

    private record MutationRecord(String intentHash, JsonObject intent, TransactionResult result,
                                  AssetProjectMetadata projectAfter, byte[] encoded) {
    }

    private record MutationRecords(Map<UUID, MutationRecord> values, int size) {
        private byte[] content() {
            byte[] bytes = new byte[size];
            int offset = 0;
            for (MutationRecord mutation : values.values()) {
                byte[] line = mutation.encoded();
                System.arraycopy(line, 0, bytes, offset, line.length);
                offset += line.length;
                bytes[offset++] = '\n';
            }
            return bytes;
        }
    }

    private record NormalizedAssetDelta(AssetKey key, Path path, Path previousPath, ExpectedState expected,
                                        byte[] content, boolean deleted, AssetKey lineageSource,
                                        ExpectedState lineageState, boolean transformedRelocation) {
    }

    private record NormalizedRequest(String intentHash, JsonObject intent, List<NormalizedAssetDelta> assets,
                                     List<ProjectDelta> projectDeltas) {
    }

    private static final class RootContext {
        private final Path root;
        private final Path store;
        private final Path stateFile;
        private final Path journalFile;
        private final Path mutationsFile;
        private final Path projectFile;
        private final Gson gson;
        private final Clock clock;
        private final FileChannel lockChannel;
        private final FileLock processLock;
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private final ReentrantLock notificationLock = new ReentrantLock();
        private final List<PostCommitListener> listeners = new CopyOnWriteArrayList<>();
        private final List<ListenerFailure> listenerFailures = new CopyOnWriteArrayList<>();
        private final Map<UUID, MutationRecord> mutations = new LinkedHashMap<>();
        private int references = 1;
        private int deliveries;
        private long sequence;
        private ExpectedProject project;
        private AssetMutationId projectLineage;
        private AssetProjectMetadata metadata;
        private Map<AssetKey, ResourceEntry> resources = new LinkedHashMap<>();
        private final Map<AssetKey, ResourceEntry> legacyFacts = new LinkedHashMap<>();
        private volatile Snapshot snapshot;

        private RootContext(Path root, Gson gson, Clock clock, FileChannel lockChannel, FileLock processLock) {
            this.root = root;
            this.store = root.resolve(STORE_DIRECTORY);
            this.stateFile = store.resolve("state.json");
            this.journalFile = store.resolve("journal.json");
            this.mutationsFile = store.resolve("mutations.jsonl");
            this.projectFile = root.resolve("project.json");
            this.gson = Objects.requireNonNull(gson, "gson").newBuilder().serializeNulls().create();
            this.clock = Objects.requireNonNull(clock, "clock");
            this.lockChannel = lockChannel;
            this.processLock = processLock;
        }

        private static RootContext open(Path root, Gson gson, Clock clock, Startup startup) throws IOException {
            Files.createDirectories(root);
            MigrationPaths.requireDirectory(root, "assetRoot");
            Path store = root.resolve(STORE_DIRECTORY);
            Files.createDirectories(store);
            MigrationPaths.requireDirectory(store, "assetStore");
            if (Files.isSymbolicLink(store.resolve("root.lock"))) {
                throw new IOException("Asset store lock is a symbolic link");
            }
            FileChannel channel = FileChannel.open(store.resolve("root.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock processLock;
            try {
                try {
                    processLock = channel.tryLock();
                } catch (OverlappingFileLockException failure) {
                    throw new RootBusyException("Asset transaction root is already coordinated in this process: " + root, failure);
                }
                if (processLock == null) {
                    throw new RootBusyException("Asset transaction root is locked by another process: " + root);
                }
            } catch (IOException | RuntimeException failure) {
                channel.close();
                throw failure;
            }
            RootContext context = new RootContext(root, gson, clock, channel, processLock);
            try {
                context.load(startup);
                return context;
            } catch (IOException | RuntimeException failure) {
                context.release();
                throw failure;
            }
        }

        private void load(Startup startup) throws IOException {
            metadata = Files.isRegularFile(projectFile, LinkOption.NOFOLLOW_LINKS)
                ? AssetProjectMetadata.take(parseObject(readBytes(projectFile, MAX_ASSET_BYTES), "Asset project metadata"))
                : AssetProjectMetadata.empty();
            Path legacyState = root.resolve(LEGACY_COORDINATOR).resolve("state.json");
            boolean legacy = !Files.exists(stateFile) && Files.isRegularFile(legacyState, LinkOption.NOFOLLOW_LINKS);
            if (Files.exists(stateFile)) {
                readState(parseObject(readBytes(stateFile, MAX_DOCUMENT_BYTES), "Asset store state"));
            } else if (legacy) {
                readState(parseObject(readBytes(legacyState, MAX_DOCUMENT_BYTES), "Asset store state"));
            } else {
                project = new ExpectedProject(0L, metadata.hash());
            }
            readMutations(startup);
            recover();
            requireSettledLegacy();
            reconcile();
            if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS) || legacy) {
                writeState();
            }
            if (legacy || LEGACY_HISTORY.stream().anyMatch(name -> Files.exists(root.resolve(name), LinkOption.NOFOLLOW_LINKS))) {
                deleteLegacyHistory();
            }
            publish();
        }

        private record SavedState(long sequence, ExpectedProject project, AssetMutationId lineage,
                                  Map<AssetKey, ResourceEntry> resources) {
        }

        private SavedState validateState(JsonObject saved) throws IOException {
            try {
                if (!STATE_FORMAT.equals(requiredString(saved, "format"))
                    && !"asset-coordinator-state-v1".equals(requiredString(saved, "format"))) {
                    throw new IOException("Unsupported asset state format");
                }
                long savedSequence = requiredLong(saved, "rootSequence");
                if (savedSequence < 0L) {
                    throw new IOException("Invalid asset state sequence");
                }
                ExpectedProject savedProject = expectedProject(saved.getAsJsonObject("project"));
                Map<AssetKey, ResourceEntry> entries = new LinkedHashMap<>();
                Set<Path> paths = new LinkedHashSet<>();
                JsonArray values = saved.getAsJsonArray("resources");
                if (values == null || values.size() > MAX_ENTRIES) {
                    throw new IOException("Asset state exceeds the resource limit");
                }
                for (JsonElement element : values) {
                    JsonObject item = element.getAsJsonObject();
                    AssetKey key = new AssetKey(requiredString(item, "type"), requiredString(item, "id"));
                    String relative = requiredString(item, "path");
                    Path path = relativePath(relative);
                    ExpectedState state = expectedState(item.getAsJsonObject("state"));
                    if (item.has("core") && (!item.get("core").isJsonPrimitive()
                        || !item.getAsJsonPrimitive("core").isBoolean()
                        || item.get("core").getAsBoolean() && (!item.has("serverId") || !item.has("payloadHash")))) {
                        throw new IOException("Core asset state is missing its locator or logical fingerprint");
                    }
                    if (state instanceof Missing || state instanceof Live && !paths.add(path)
                        || entries.putIfAbsent(key, new ResourceEntry(key, relative, state,
                            new AssetMutationId(requiredString(item, "mutationId")),
                            item.has("payloadHash") ? requiredHash(item, "payloadHash") : "",
                            item.has("serverId") ? UUID.fromString(requiredString(item, "serverId")).toString() : "",
                            item.has("core") && item.get("core").getAsBoolean())) != null) {
                        throw new IOException("Duplicate or invalid asset state: " + key.canonical());
                    }
                }
                AssetMutationId lineage = saved.has("projectMutationId")
                    ? new AssetMutationId(requiredString(saved, "projectMutationId")) : null;
                if (lineage == null && saved.has("mutations")) {
                    JsonArray retained = saved.getAsJsonArray("mutations");
                    if (retained.size() > MAX_ENTRIES) {
                        throw new IOException("Legacy asset state exceeds the mutation limit");
                    }
                    for (JsonElement value : retained) {
                        TransactionResult result = transactionResult(value.getAsJsonObject().getAsJsonObject("result"));
                        if (result.project().equals(savedProject)) {
                            lineage = AssetMutationId.of(result.mutationId());
                        }
                    }
                }
                return new SavedState(savedSequence, savedProject, lineage, entries);
            } catch (RuntimeException invalid) {
                throw new IOException("Invalid asset store state", invalid);
            }
        }

        private void readState(JsonObject saved) throws IOException {
            applyState(validateState(saved));
        }

        private void applyState(SavedState saved) {
            sequence = saved.sequence();
            project = saved.project();
            projectLineage = saved.lineage();
            resources = saved.resources();
        }

        private JsonObject stateJson(long nextSequence, ExpectedProject nextProject, AssetMutationId nextLineage,
                                     Map<AssetKey, ResourceEntry> nextResources) {
            JsonObject document = new JsonObject();
            document.addProperty("format", STATE_FORMAT);
            document.addProperty("rootSequence", nextSequence);
            document.add("project", expectedProjectJson(nextProject));
            if (nextLineage != null) {
                document.addProperty("projectMutationId", nextLineage.value());
            }
            JsonArray entries = new JsonArray();
            nextResources.values().stream().sorted(Comparator.comparing(entry -> entry.key().canonical())).forEach(entry -> {
                JsonObject item = new JsonObject();
                item.addProperty("type", entry.key().type());
                item.addProperty("id", entry.key().id());
                item.addProperty("path", entry.path());
                item.addProperty("mutationId", entry.mutationId().value());
                if (!entry.payloadHash().isBlank()) {
                    item.addProperty("payloadHash", entry.payloadHash());
                }
                if (!entry.serverId().isBlank()) {
                    item.addProperty("serverId", entry.serverId());
                }
                if (entry.core()) {
                    item.addProperty("core", true);
                }
                item.add("state", expectedStateJson(entry.state()));
                entries.add(item);
            });
            document.add("resources", entries);
            return document;
        }

        private void writeState() throws IOException {
            StorageSafety.writeBytesAtomicStrict(stateFile,
                gson.toJson(stateJson(sequence, project, projectLineage, resources)).getBytes(StandardCharsets.UTF_8));
        }

        @FunctionalInterface
        private interface MutationSink {
            void accept(MutationRecord mutation) throws IOException;
        }

        private static void decodeMutations(byte[] bytes, MutationSink sink) throws IOException {
            for (int start = 0; start < bytes.length;) {
                int end = start;
                while (end < bytes.length && bytes[end] != '\n') end++;
                String line = new String(bytes, start, end - start, StandardCharsets.UTF_8);
                start = end + 1;
                if (line.isBlank()) continue;
                sink.accept(decodeMutation(line, "Asset mutation"));
            }
        }

        private void readMutations(Startup startup) throws IOException {
            if (!Files.exists(mutationsFile, LinkOption.NOFOLLOW_LINKS)) return;
            Set<UUID> current = currentMutations(resources, projectLineage);
            LinkedHashSet<UUID> completed = new LinkedHashSet<>();
            byte[] bytes = readBytes(mutationsFile, MAX_DOCUMENT_BYTES);
            MutationSink admit = mutation -> {
                validateMutationPaths(mutation.intent());
                if (mutation.result().rootSequence() > sequence) {
                    throw new IOException("Asset mutation is newer than committed state");
                }
                UUID id = mutation.result().mutationId();
                if (mutations.put(id, mutation) != null) {
                    completed.clear();
                    mutations.forEach((key, receipt) -> {
                        if (!isCurrent(current, resources, receipt)) completed.add(key);
                    });
                } else if (!isCurrent(current, resources, mutation)) {
                    completed.add(id);
                }
                int limit = completed.contains(id) ? MUTATION_RETENTION + 1 : MUTATION_RETENTION;
                while (completed.size() > limit) {
                    var oldest = completed.iterator();
                    UUID expired = oldest.next();
                    if (expired.equals(id)) expired = oldest.next();
                    oldest.remove();
                    mutations.remove(expired);
                }
            };
            if (startup != null && mutationsFile.equals(startup.file) && Arrays.equals(bytes, startup.bytes)) {
                for (MutationRecord mutation : startup.receipts) admit.accept(mutation);
            } else {
                decodeMutations(bytes, admit);
            }
        }

        private void validateMutationPaths(JsonObject intent) throws IOException {
            try {
                for (JsonElement element : intent.getAsJsonArray("assets")) {
                    JsonObject asset = element.getAsJsonObject();
                    relativePath(requiredString(asset, "path"));
                    if (asset.has("previousPath")) {
                        relativePath(requiredString(asset, "previousPath"));
                    }
                }
            } catch (RuntimeException invalid) {
                throw new IOException("Invalid asset mutation record", invalid);
            }
        }

        private static MutationRecord decodeMutation(String line, String field) throws IOException {
            JsonObject item = parseObject(line, field);
            try {
                TransactionResult result = transactionResult(item.getAsJsonObject("result"));
                JsonObject intent = item.getAsJsonObject("intent");
                String hash = requiredHash(item, "intentHash");
                AssetProjectMetadata after = AssetProjectMetadata.take(item.getAsJsonObject("projectAfter"));
                if (!INTENT_FORMAT.equals(requiredString(intent, "format"))
                    || !result.mutationId().toString().equals(requiredString(intent, "mutationId"))
                    || !hash.equals(result.intentHash())
                    || !hash.equals(StorageSafety.sha256(AssetProjectMetadata.of(intent).canonicalJson()))
                    || !after.hash().equals(result.project().hash())) {
                    throw new IOException("Asset mutation record identity is invalid");
                }
                return new MutationRecord(hash, intent, result, after, line.getBytes(StandardCharsets.UTF_8));
            } catch (RuntimeException invalid) {
                throw new IOException("Invalid asset mutation record", invalid);
            }
        }

        private MutationRecords prepareMutations(MutationRecord mutation, Map<AssetKey, ResourceEntry> nextResources,
                                                 AssetMutationId nextLineage) throws IOException {
            LinkedHashMap<UUID, MutationRecord> retained = new LinkedHashMap<>(mutations);
            retained.put(mutation.result().mutationId(), mutation);
            Set<UUID> current = currentMutations(nextResources, nextLineage);
            current.add(mutation.result().mutationId());
            int completed = 0;
            long size = 0L;
            var newest = retained.reversed().entrySet().iterator();
            while (newest.hasNext()) {
                Map.Entry<UUID, MutationRecord> entry = newest.next();
                if (isCurrent(current, nextResources, entry.getValue())) {
                    current.add(entry.getKey());
                } else if (++completed > MUTATION_RETENTION) {
                    newest.remove();
                    continue;
                }
                size += entry.getValue().encoded().length + 1L;
            }
            var oldest = retained.entrySet().iterator();
            while (size > MAX_DOCUMENT_BYTES && oldest.hasNext()) {
                Map.Entry<UUID, MutationRecord> entry = oldest.next();
                if (current.contains(entry.getKey())) continue;
                size -= entry.getValue().encoded().length + 1L;
                oldest.remove();
            }
            if (size > MAX_DOCUMENT_BYTES) throw new IOException("Current asset mutation receipts exceed the storage limit");
            return new MutationRecords(retained, Math.toIntExact(size));
        }

        private Set<UUID> currentMutations(Map<AssetKey, ResourceEntry> values, AssetMutationId lineage) {
            Set<UUID> current = new LinkedHashSet<>();
            values.values().forEach(entry -> entry.mutationId().uuid().ifPresent(current::add));
            if (lineage != null) lineage.uuid().ifPresent(current::add);
            return current;
        }

        private boolean isCurrent(Set<UUID> current, Map<AssetKey, ResourceEntry> values, MutationRecord receipt) {
            JsonArray adoptions = adoptionProof(receipt.intent()).getAsJsonArray("adoptions");
            if (adoptions != null) {
                for (JsonElement value : adoptions) {
                    JsonObject change = value.getAsJsonObject();
                    AssetKey key = new AssetKey(requiredString(change, "type"), requiredString(change, "id"));
                    ResourceEntry entry = values.get(key);
                    AdoptionStamp after = adoptionStamp(change.getAsJsonObject("after"));
                    if (entry != null && entry.state().equals(after.state()) && entry.mutationId().equals(after.mutationId())) {
                        return true;
                    }
                }
            }
            return current.contains(receipt.result().mutationId());
        }

        private MutationRecord mutationRecord(String hash, JsonObject intent, TransactionResult result, AssetProjectMetadata after) {
            JsonObject item = new JsonObject();
            item.addProperty("intentHash", hash);
            item.add("intent", intent);
            item.add("result", transactionResultJson(result));
            item.add("projectAfter", after.document());
            byte[] line = gson.toJson(item).replace("\n", "").getBytes(StandardCharsets.UTF_8);
            return new MutationRecord(hash, intent, result, after, line);
        }

        private record StartupFile(Path path, String hash, JsonObject payload) {
        }

        private void reconcile() throws IOException {
            Map<Path, ResourceEntry> tracked = new LinkedHashMap<>();
            resources.values().stream().filter(entry -> entry.state() instanceof Live)
                .forEach(entry -> tracked.put(root.resolve(entry.path()), entry));
            Map<Path, StartupFile> files = new LinkedHashMap<>();
            int[] count = {0};
            long[] bytes = {0L};
            Set<String> excluded = Set.of(".store", ".transactions", ".snapshots", ".asset-coordinator", ".durability",
                ".mutation-intents", ".migrations", "migration-backups", ".quarantine");
            Files.walkFileTree(root, Set.of(), 64, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    visit(directory);
                    Path relative = root.relativize(directory);
                    return relative.getNameCount() == 1 && excluded.contains(relative.toString())
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    visit(file);
                    if (attributes.isDirectory()) {
                        throw new IOException("Asset inventory exceeds its maximum depth");
                    }
                    if (!attributes.isRegularFile() || file.equals(projectFile)
                        || !tracked.containsKey(file) && !file.getFileName().toString().endsWith(".json")) {
                        return FileVisitResult.CONTINUE;
                    }
                    byte[] content = readBytes(requireAssetPath(file), MAX_ASSET_BYTES);
                    bytes[0] += content.length;
                    if (bytes[0] > MAX_DOCUMENT_BYTES) {
                        throw new IOException("Startup asset inventory exceeds the byte limit");
                    }
                    JsonObject payload = null;
                    if (file.getFileName().toString().endsWith(".json") && !file.startsWith(root.resolve(".tombstones"))) {
                        try {
                            JsonObject value = parseObject(content, "Asset file");
                            if (value.has(AssetFileFormat.RESOURCE_TYPE)) {
                                if (value.has(AssetFileFormat.ASSET_ID)
                                    && !AssetFileFormat.hasIdentity(value, requiredString(value, AssetFileFormat.ASSET_ID))) {
                                    throw new AssetPathConflictException("Asset permanent ID differs from content identity: " + file);
                                }
                                if (!AssetFileFormat.contentId(value).isBlank()) {
                                    payload = value;
                                }
                            }
                        } catch (AssetPathConflictException conflict) {
                            throw conflict;
                        } catch (IOException | RuntimeException invalid) {
                            Log.warn("Preserved an unreadable external asset: " + file);
                        }
                    }
                    files.put(file, new StartupFile(file, StorageSafety.sha256(content), payload));
                    return FileVisitResult.CONTINUE;
                }

                private void visit(Path path) throws IOException {
                    if (++count[0] > MAX_ENTRIES || Files.isSymbolicLink(path)) {
                        throw new IOException("Asset inventory is unsafe or exceeds the entry limit: " + path);
                    }
                }
            });
            Map<AssetKey, StartupFile> admitted = new LinkedHashMap<>();
            List<StartupFile> candidates = files.values().stream().filter(file -> file.payload() != null)
                .sorted(Comparator.comparing((StartupFile file) -> !file.payload().has(AssetFileFormat.ASSET_ID))
                    .thenComparing(file -> file.path().toString())).toList();
            for (StartupFile file : candidates) {
                JsonObject payload = file.payload();
                String type = requiredString(payload, AssetFileFormat.RESOURCE_TYPE);
                if ("chat_channel".equals(type)) {
                    type = "chat";
                }
                String id = StorageSafety.validateId(AssetFileFormat.contentId(payload));
                AssetKey key = new AssetKey(type, id);
                ResourceEntry previous = resources.get(key);
                boolean unstamped = !payload.has(AssetFileFormat.ASSET_ID);
                StartupFile former = previous == null ? null : files.get(root.resolve(previous.path()));
                boolean previousPresent = former != null && former.payload() != null
                    && key.id().equals(AssetFileFormat.contentId(former.payload()))
                    && key.type().equals(requiredString(former.payload(), AssetFileFormat.RESOURCE_TYPE));
                boolean occupied = admitted.containsKey(key) || previousPresent && !former.path().equals(file.path());
                if (occupied) {
                    if (!unstamped || payload.has("corePayloadKind")) {
                        throw new AssetPathConflictException("Duplicate permanent asset identity. Preserve both files and duplicate explicitly: "
                            + key.canonical() + " at " + file.path());
                    }
                    if (!payload.has("displayName")) {
                        payload.addProperty("displayName", id);
                    }
                    id = "r_" + UUID.randomUUID().toString().replace("-", "");
                    payload.addProperty("id", id);
                    key = new AssetKey(type, id);
                }
                admitted.put(key, file);
            }
            UUID mutationId = UUID.randomUUID();
            AssetMutationId lineage = AssetMutationId.of(mutationId);
            AdoptionStamp beforeMetadata = metadataStamp();
            AdoptionStamp afterMetadata = beforeMetadata;
            Map<AssetKey, ResourceEntry> next = new LinkedHashMap<>(resources);
            Map<Path, byte[]> writes = new LinkedHashMap<>();
            Set<Path> deletes = new LinkedHashSet<>();
            Map<AssetKey, ExpectedState> changed = new LinkedHashMap<>();
            for (Map.Entry<AssetKey, StartupFile> candidate : admitted.entrySet()) {
                AssetKey key = candidate.getKey();
                StartupFile file = candidate.getValue();
                ResourceEntry previous = resources.get(key);
                if (previous != null && previous.state() instanceof Deleted deleted && file.payload().has(AssetFileFormat.ASSET_ID)
                    && AssetFileFormat.revisionOf(file.payload()) <= deleted.revision()) {
                    throw new IllegalStateException("Stale Asset Conflicts With A Committed Deletion: " + key.canonical());
                }
                boolean sameBytes = previous != null && previous.state() instanceof Live live && live.hash().equals(file.hash());
                boolean stamped = AssetFileFormat.hasIdentity(file.payload(), key.id())
                    && (!file.payload().has(CoreGraphAssetCodec.CORE_PAYLOAD_KIND)
                        || requiredLong(file.payload(), AssetFileFormat.FORMAT_VERSION) == CoreGraphAssetCodec.CURRENT_ASSET_FORMAT_VERSION);
                String relative = root.relativize(file.path()).toString().replace('\\', '/');
                if (sameBytes && stamped) {
                    next.put(key, resourceEntry(key, relative, previous.state(), previous.mutationId(), file.payload()));
                    continue;
                }
                long revision = previous != null ? sameBytes ? Math.max(1L, previous.state().revision()) : Math.addExact(previous.state().revision(), 1L)
                    : Math.max(1L, AssetFileFormat.revisionOf(file.payload()));
                UUID adoptedId = adoptedId(mutationId, key);
                AssetMutationId adoptedLineage = AssetMutationId.of(adoptedId);
                String mutation = sameBytes ? previous.mutationId().value() : adoptedId.toString();
                byte[] content = AssetFileFormat.withResourceIdentity(gson.toJson(file.payload()), key.type(), revision, mutation)
                    .getBytes(StandardCharsets.UTF_8);
                Live state = new Live(revision, StorageSafety.sha256(content));
                writes.put(file.path(), content);
                next.put(key, resourceEntry(key, relative, state, sameBytes ? previous.mutationId() : adoptedLineage,
                    parseObject(content, "Adopted asset")));
                changed.put(key, state);
                if (previous != null && previous.state() instanceof Deleted) {
                    AssetKey tombstoneKey = new AssetKey(key.type() + ".tombstone", key.id());
                    ResourceEntry tombstone = resources.get(tombstoneKey);
                    if (tombstone != null && tombstone.state() instanceof Live) {
                        long tombstoneRevision = Math.addExact(tombstone.state().revision(), 1L);
                        Deleted retired = new Deleted(tombstoneRevision, StorageSafety.sha256("retired\n" + tombstoneKey.canonical() + "\n" + mutationId));
                        next.put(tombstoneKey, new ResourceEntry(tombstoneKey, tombstone.path(), retired, adoptedLineage));
                        changed.put(tombstoneKey, retired);
                        deletes.add(root.resolve(tombstone.path()));
                    }
                }
            }
            for (ResourceEntry previous : resources.values()) {
                if (changed.containsKey(previous.key())) {
                    continue;
                }
                if (admitted.containsKey(previous.key()) || excluded.contains(Path.of(previous.path()).getName(0).toString())) {
                    if (excluded.contains(Path.of(previous.path()).getName(0).toString())) {
                        next.remove(previous.key());
                    }
                    continue;
                }
                StartupFile file = files.get(root.resolve(previous.path()));
                if (file != null && file.payload() == null) {
                    if (previous.state() instanceof Live live && !live.hash().equals(file.hash())) {
                        Live state = new Live(Math.addExact(live.revision(), 1L), file.hash());
                        next.put(previous.key(), new ResourceEntry(previous.key(), previous.path(), state, lineage));
                        changed.put(previous.key(), state);
                    }
                } else if (previous.state() instanceof Live) {
                    UUID adoptedId = adoptedId(mutationId, previous.key());
                    AssetMutationId adoptedLineage = AssetMutationId.of(adoptedId);
                    long revision = Math.addExact(previous.state().revision(), 1L);
                    Deleted state = new Deleted(revision, StorageSafety.sha256("deleted\n" + previous.key().canonical() + "\n" + revision + "\n" + adoptedId));
                    ResourceEntry facts = legacyFacts.getOrDefault(previous.key(), previous);
                    next.put(previous.key(), new ResourceEntry(previous.key(), previous.path(), state, adoptedLineage,
                        facts.payloadHash(), facts.serverId(), facts.core()));
                    changed.put(previous.key(), state);
                    if (!previous.key().type().contains(".") && !facts.payloadHash().isBlank()) {
                        addExternalTombstone(facts, revision, adoptedId, adoptedLineage, next, writes, changed);
                    }
                }
            }
            AssetProjectMetadata nextMetadata = projectExternalAssets(next, admitted);
            boolean projectChanged = !nextMetadata.hash().equals(project.hash());
            ExpectedProject nextProject = projectChanged ? new ExpectedProject(Math.addExact(project.revision(), 1L), nextMetadata.hash()) : project;
            boolean lineageChanged = ProjectMetadataLineage.hasIdentity(nextMetadata)
                && (projectChanged || !(next.get(ProjectMetadataLineage.KEY) != null
                    && next.get(ProjectMetadataLineage.KEY).state() instanceof Live));
            if (lineageChanged) {
                if (nextProject.revision() == 0L) {
                    nextProject = new ExpectedProject(1L, nextMetadata.hash());
                    projectChanged = true;
                }
                Path path = ProjectMetadataLineage.path(root);
                ResourceEntry previous = next.get(ProjectMetadataLineage.KEY);
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && (previous == null || !(previous.state() instanceof Live)
                    || !root.resolve(previous.path()).equals(path))) {
                    throw new AssetPathConflictException("Project metadata lineage path is already occupied: " + path);
                }
                long logicalRevision = beforeMetadata.state() instanceof Missing ? Math.max(1L, nextProject.revision())
                    : Math.addExact(beforeMetadata.state().revision(), 1L);
                byte[] content = ProjectMetadataLineage.encode(nextMetadata, logicalRevision, mutationId, gson);
                String logicalHash = requiredHash(parseObject(content, "Adopted metadata lineage"), "payloadHash");
                afterMetadata = new AdoptionStamp(new Live(logicalRevision, logicalHash), lineage, logicalHash);
                long revision = Math.addExact(previous == null ? 0L : previous.state().revision(), 1L);
                Live state = new Live(revision, StorageSafety.sha256(content));
                String relative = root.relativize(path).toString().replace('\\', '/');
                next.put(ProjectMetadataLineage.KEY, new ResourceEntry(ProjectMetadataLineage.KEY, relative, state, lineage));
                writes.put(path, content);
                changed.put(ProjectMetadataLineage.KEY, state);
            }
            if (next.equals(resources) && !projectChanged) {
                return;
            }
            JsonObject intent = new JsonObject();
            intent.addProperty("format", INTENT_FORMAT);
            intent.addProperty("mutationId", mutationId.toString());
            intent.add("expectedProject", expectedProjectJson(project));
            JsonObject scope = new JsonObject();
            scope.addProperty("operation", "startup-adoption");
            intent.add("scope", scope);
            JsonArray assets = new JsonArray();
            for (Map.Entry<AssetKey, ExpectedState> change : changed.entrySet()) {
                ResourceEntry entry = next.get(change.getKey());
                JsonObject asset = new JsonObject();
                asset.addProperty("type", entry.key().type());
                asset.addProperty("id", entry.key().id());
                asset.addProperty("path", entry.path());
                asset.addProperty("operation", entry.state() instanceof Deleted ? "DELETE" : "WRITE");
                asset.addProperty("payloadHash", entry.state() instanceof Live ? entry.state().hash() : "");
                assets.add(asset);
            }
            intent.add("assets", assets);
            intent.add("projectDeltas", new JsonArray());
            JsonArray adoptions = new JsonArray();
            for (ResourceEntry entry : next.values()) {
                ResourceEntry previous = resources.get(entry.key());
                if (entry.equals(previous)) continue;
                JsonObject change = new JsonObject();
                change.addProperty("type", entry.key().type());
                change.addProperty("id", entry.key().id());
                change.add("before", adoptionStamp(legacyFacts.getOrDefault(entry.key(), previous)));
                change.add("after", adoptionStamp(entry));
                adoptions.add(change);
            }
            if (!beforeMetadata.equals(afterMetadata)) {
                JsonObject change = new JsonObject();
                change.addProperty("type", "project_metadata");
                change.addProperty("id", requiredString(nextMetadata.document(), "serverId"));
                change.add("before", adoptionStamp(beforeMetadata));
                change.add("after", adoptionStamp(afterMetadata));
                adoptions.add(change);
            }
            intent.add("adoptions", adoptions);
            JsonObject projectAdoption = new JsonObject();
            projectAdoption.add("before", expectedProjectJson(project));
            if (projectLineage != null) projectAdoption.addProperty("beforeMutation", projectLineage.value());
            AssetMutationId nextProjectLineage = projectChanged || lineageChanged ? lineage : projectLineage;
            if (nextProjectLineage != null) projectAdoption.addProperty("afterMutation", nextProjectLineage.value());
            intent.add("projectAdoption", projectAdoption);
            String intentHash = StorageSafety.sha256(AssetProjectMetadata.of(intent).canonicalJson());
            long nextSequence = Math.addExact(sequence, 1L);
            TransactionResult result = new TransactionResult(nextSequence, mutationId, intentHash, Map.of(), nextProject, false);
            MutationRecord mutation = mutationRecord(intentHash, intent, result, nextMetadata);
            prepareMutations(mutation, next, projectChanged || lineageChanged ? lineage : projectLineage);
            JsonObject journal = journal(writes, deletes, nextMetadata, projectChanged,
                stateJson(nextSequence, nextProject, projectChanged || lineageChanged ? lineage : projectLineage, next), mutation);
            byte[] journalBytes = gson.toJson(journal).getBytes(StandardCharsets.UTF_8);
            if (journalBytes.length > MAX_DOCUMENT_BYTES) {
                throw new IOException("Startup adoption journal exceeds the size limit");
            }
            AssetMutationEffect.entering();
            StorageSafety.writeBytesAtomicStrict(journalFile, journalBytes);
            finish(journal);
            legacyFacts.clear();
            Log.warn("Adopted external asset changes at startup");
        }

        private static UUID adoptedId(UUID batch, AssetKey key) {
            return UUID.nameUUIDFromBytes(("startup-adoption\n" + batch + '\n' + key.canonical()).getBytes(StandardCharsets.UTF_8));
        }

        private AdoptionStamp metadataStamp() throws IOException {
            ResourceEntry entry = resources.get(ProjectMetadataLineage.KEY);
            if (entry == null || !(entry.state() instanceof Live live)) {
                return new AdoptionStamp(Missing.INSTANCE, null, "");
            }
            byte[] bytes = readBytes(root.resolve(entry.path()), MAX_ASSET_BYTES);
            if (!live.hash().equals(StorageSafety.sha256(bytes))) throw new IOException("Metadata lineage changed outside ReSync");
            JsonObject value = parseObject(bytes, "Project metadata lineage");
            long revision = requiredLong(value, "revision");
            String hash = requiredHash(value, "payloadHash");
            AssetMutationId mutation = new AssetMutationId(requiredString(value, "mutationId"));
            mutation.uuid().orElseThrow(() -> new IOException("Metadata lineage mutation is not a UUID"));
            if (revision < 1L || !entry.mutationId().equals(mutation)
                || !value.has("deleted") || !value.get("deleted").isJsonPrimitive()
                || !value.getAsJsonPrimitive("deleted").isBoolean() || value.get("deleted").getAsBoolean()
                || !"project-metadata-lineage-v1".equals(requiredString(value, "format"))
                || !"project_metadata".equals(requiredString(value, "type"))
                || !requiredString(metadata.document(), "serverId").equals(requiredString(value, "id"))) {
                throw new IOException("Project metadata lineage identity is invalid");
            }
            return new AdoptionStamp(new Live(revision, hash), mutation, hash);
        }

        private AssetProjectMetadata projectExternalAssets(Map<AssetKey, ResourceEntry> entries,
                                                            Map<AssetKey, StartupFile> admitted) {
            JsonObject document = metadata.document();
            JsonArray resources = new JsonArray();
            Set<AssetKey> presented = new LinkedHashSet<>();
            if (document.has("resources") && document.get("resources").isJsonArray()) {
                for (JsonElement value : document.getAsJsonArray("resources")) {
                    if (!value.isJsonObject()) {
                        continue;
                    }
                    JsonObject resource = value.getAsJsonObject().deepCopy();
                    String type = optionalText(resource, "type");
                    String id = optionalText(resource, "id");
                    if (type.isBlank() || id.isBlank()) {
                        continue;
                    }
                    if (ReSyncResourceCatalog.byType(type) == null || "world".equals(type) || "project_metadata".equals(type)) {
                        resources.add(resource);
                        continue;
                    }
                    AssetKey key = new AssetKey(type, id);
                    ResourceEntry entry = entries.get(key);
                    if (entry == null || !(entry.state() instanceof Live) || !presented.add(key)) {
                        continue;
                    }
                    if (entry.payloadHash().isBlank()) {
                        resources.add(resource);
                        continue;
                    }
                    resource.addProperty("path", entry.path());
                    if (optionalText(resource, "displayName").isBlank()) {
                        resource.addProperty("displayName", presentationName(entry, admitted.get(key)));
                    }
                    resources.add(resource);
                }
            }
            for (ResourceEntry entry : entries.values()) {
                String type = entry.key().type();
                if (!(entry.state() instanceof Live) || entry.payloadHash().isBlank() || ReSyncResourceCatalog.byType(type) == null
                    || "world".equals(type) || "project_metadata".equals(type) || !presented.add(entry.key())) {
                    continue;
                }
                JsonObject resource = new JsonObject();
                resource.addProperty("type", type);
                resource.addProperty("id", entry.key().id());
                resource.addProperty("displayName", presentationName(entry, admitted.get(entry.key())));
                resource.addProperty("path", entry.path());
                resource.addProperty("sortOrder", resources.size());
                resources.add(resource);
            }
            JsonArray folders = document.has("folders") && document.get("folders").isJsonArray()
                ? document.getAsJsonArray("folders").deepCopy() : new JsonArray();
            Set<String> paths = new LinkedHashSet<>();
            for (JsonElement folder : folders) {
                if (folder.isJsonObject()) {
                    paths.add(optionalText(folder.getAsJsonObject(), "path"));
                }
            }
            for (JsonElement value : resources) {
                String path = optionalText(value.getAsJsonObject(), "path");
                int separator = path.lastIndexOf('/');
                if (!path.endsWith(".json") || separator < 0) {
                    continue;
                }
                String parent = "";
                for (String name : path.substring(0, separator).split("/")) {
                    String current = parent.isBlank() ? name : parent + "/" + name;
                    if (paths.add(current)) {
                        JsonObject folder = new JsonObject();
                        folder.addProperty("path", current);
                        folder.addProperty("parentPath", parent);
                        folder.addProperty("name", name);
                        folder.addProperty("sortOrder", folders.size());
                        folder.addProperty("collapsed", false);
                        folders.add(folder);
                    }
                    parent = current;
                }
            }
            if (resources.isEmpty() && !document.has("resources") && folders.isEmpty() && !document.has("folders")) {
                return metadata;
            }
            document.add("resources", resources);
            if (!folders.isEmpty() || document.has("folders")) document.add("folders", folders);
            return AssetProjectMetadata.of(document);
        }

        private String presentationName(ResourceEntry entry, StartupFile file) {
            if (file != null) {
                String name = optionalText(file.payload(), "displayName");
                if (name.isBlank()) {
                    name = optionalText(file.payload(), "name");
                }
                if (!name.isBlank()) {
                    return name;
                }
            }
            String fileName = Path.of(entry.path()).getFileName().toString();
            return fileName.endsWith(".json") ? fileName.substring(0, fileName.length() - 5) : fileName;
        }

        private String optionalText(JsonObject object, String field) {
            JsonElement value = object.get(field);
            return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
        }

        private ResourceEntry resourceEntry(AssetKey key, String path, ExpectedState state, AssetMutationId lineage,
                                             JsonObject payload) throws IOException {
            if (!payload.has(AssetFileFormat.RESOURCE_TYPE)) {
                return new ResourceEntry(key, path, state, lineage);
            }
            if (!key.type().equals(requiredString(payload, AssetFileFormat.RESOURCE_TYPE))) {
                throw new IOException("Committed resource type differs from its typed key");
            }
            if (!AssetFileFormat.hasIdentity(payload, key.id())) {
                throw new IOException("Committed resource content identity differs from its typed key");
            }
            String payloadHash;
            String server = "";
            boolean core = payload.has(CoreGraphAssetCodec.CORE_PAYLOAD_KIND);
            if (core) {
                CoreGraphAssetCodec.Asset decoded = new CoreGraphAssetCodec().decode(
                    CanonicalCodec.decodePermissive(gson.toJson(payload)));
                ServerResourceLocator resource = decoded.graphDocument() != null ? decoded.graphDocument().resource()
                    : decoded.functionSourceDocument().graph().resource();
                server = resource.serverId().canonicalText();
                payloadHash = decoded.graphDocument() != null ? decoded.graphDocument().checksum().canonicalText()
                    : decoded.functionSourceDocument().checksum().canonicalText();
            } else {
                JsonObject logical = JsonAssetStore.logicalPayload(payload);
                String json = gson.toJson(logical);
                if (Set.of("flow", "command", "function").contains(key.type())) {
                    payloadHash = StorageSafety.sha256(new Gson().toJson(logical));
                } else {
                    json = switch (key.type()) {
                        case "gui" -> FlowSerializer.serializeGui(FlowSerializer.deserializeGui(json));
                        case "scoreboard" -> FlowSerializer.serializeScoreboard(FlowSerializer.deserializeScoreboard(json));
                        case "tab" -> FlowSerializer.serializeTab(FlowSerializer.deserializeTab(json));
                        default -> json;
                    };
                    Map<String, Object> value = gson.fromJson(json, Map.class);
                    payloadHash = ResourcePayloadCodecs.json().hashPayload(value).canonicalText();
                }
            }
            return new ResourceEntry(key, path, state, lineage, payloadHash, server, core);
        }

        private void addExternalTombstone(ResourceEntry previous, long revision, UUID mutationId, AssetMutationId lineage,
                                           Map<AssetKey, ResourceEntry> next, Map<Path, byte[]> writes,
                                           Map<AssetKey, ExpectedState> changed) throws IOException {
            AssetKey key = new AssetKey(previous.key().type() + ".tombstone", previous.key().id());
            String relative = ".tombstones/" + previous.key().type() + "/" + previous.key().id() + ".json";
            Path path = relativePath(relative);
            ResourceEntry existing = resources.get(key);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && (existing == null || !(existing.state() instanceof Live))) {
                throw new AssetPathConflictException("Untracked tombstone path is already occupied: " + path);
            }
            byte[] content;
            if (previous.core()) {
                ServerResourceLocator resource = new ServerResourceLocator(UUID.fromString(previous.serverId()),
                    ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(previous.key().type())), previous.key().id());
                content = new CoreGraphAssetCodec().encodeTombstone(resource, revision, mutationId,
                    new ContentHash(previous.payloadHash()));
            } else {
                JsonObject tombstone = new JsonObject();
                tombstone.addProperty("type", previous.key().type());
                tombstone.addProperty("id", previous.key().id());
                tombstone.addProperty(AssetFileFormat.ASSET_ID, previous.key().id());
                tombstone.addProperty(AssetFileFormat.RESOURCE_TYPE, previous.key().type());
                tombstone.addProperty(AssetFileFormat.FORMAT_VERSION, AssetFileFormat.CURRENT_FORMAT_VERSION);
                tombstone.addProperty(AssetFileFormat.REVISION, revision);
                tombstone.addProperty(AssetFileFormat.MUTATION_ID, mutationId.toString());
                tombstone.addProperty("revision", revision);
                tombstone.addProperty("mutationId", mutationId.toString());
                tombstone.addProperty("payloadHash", previous.payloadHash());
                tombstone.addProperty("deleted", true);
                tombstone.addProperty("deletedAt", clock.millis());
                content = gson.toJson(tombstone).getBytes(StandardCharsets.UTF_8);
            }
            long tombstoneRevision = Math.addExact(existing == null ? 0L : existing.state().revision(), 1L);
            Live state = new Live(tombstoneRevision, StorageSafety.sha256(content));
            next.put(key, new ResourceEntry(key, relative, state, lineage));
            writes.put(path, content);
            changed.put(key, state);
        }

        private void requireSettledLegacy() throws IOException {
            Path directory = root.resolve(".transactions");
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            MigrationPaths.requireDirectory(directory, "legacyTransactions");
            Map<String, List<ResourceEntry>> missing = new LinkedHashMap<>();
            for (ResourceEntry entry : resources.values()) {
                if (entry.state() instanceof Live && !entry.key().type().contains(".") && !entry.core()
                    && (entry.payloadHash().isBlank() || entry.payloadHash().equals(entry.state().hash()))
                    && !Files.exists(root.resolve(entry.path()), LinkOption.NOFOLLOW_LINKS)) {
                    missing.computeIfAbsent(entry.mutationId().value(), ignored -> new ArrayList<>()).add(entry);
                }
            }
            int count = 0;
            try (var transactions = Files.newDirectoryStream(directory)) {
                for (Path transaction : transactions) {
                    if (++count > MAX_ENTRIES || Files.isSymbolicLink(transaction)
                        || !Files.isDirectory(transaction, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Legacy asset transaction is unsafe: " + transaction);
                    }
                    Path journalFile = transaction.resolve("journal.json");
                    try {
                        JsonObject journal = parseObject(readBytes(journalFile, MAX_ASSET_BYTES), "Legacy asset journal");
                        long version = requiredLong(journal, "version");
                        String id = requiredString(journal, "id");
                        if ((version != 2L && version != 3L) || !id.equals(transaction.getFileName().toString())
                            || !UUID.fromString(id).toString().equals(id)
                            || !"COMMITTED".equals(requiredString(journal, "state"))
                            || journal.getAsJsonArray("entries") == null) {
                            throw new IOException("Legacy asset transaction is unfinished or invalid");
                        }
                        List<ResourceEntry> absent = missing.get(requiredString(journal, "mutationId"));
                        if (absent != null) {
                            for (JsonElement value : journal.getAsJsonArray("entries")) {
                                JsonObject item = value.getAsJsonObject();
                                for (ResourceEntry entry : absent) {
                                    if (!entry.path().equals(requiredString(item, "target"))
                                        || !entry.state().hash().equals(requiredString(item, "hash"))) {
                                        continue;
                                    }
                                    String stagedName = requiredString(item, "staged");
                                    Path staged = transaction.resolve(stagedName).normalize();
                                    if (!staged.getParent().equals(transaction) || Path.of(stagedName).getNameCount() != 1) {
                                        throw new IOException("Legacy staged payload escapes its transaction");
                                    }
                                    byte[] content = readBytes(staged, MAX_ASSET_BYTES);
                                    if (!entry.state().hash().equals(StorageSafety.sha256(content))) {
                                        throw new IOException("Legacy staged payload differs from committed state");
                                    }
                                    JsonObject payload = parseObject(AssetFileFormat.withResourceIdentity(new String(content,
                                        StandardCharsets.UTF_8), entry.key().type(), entry.state().revision(), entry.mutationId().value())
                                        .getBytes(StandardCharsets.UTF_8), "Legacy committed payload");
                                    legacyFacts.put(entry.key(), resourceEntry(entry.key(), entry.path(), entry.state(), entry.mutationId(), payload));
                                }
                            }
                        }
                    } catch (IOException | RuntimeException unresolved) {
                        throw new IOException("Unresolved legacy asset journal is preserved at " + journalFile
                            + ". Finish its recovery before adopting assets", unresolved);
                    }
                }
            }
        }

        private void deleteLegacyHistory() throws IOException {
            for (String name : LEGACY_HISTORY) {
                Path directory = root.resolve(name);
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path visited, IOException failure) throws IOException {
                        if (failure != null) {
                            throw failure;
                        }
                        Files.delete(visited);
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            StorageSafety.forceDirectory(root);
        }

        private void publish() {
            Map<AssetKey, ExpectedState> states = new LinkedHashMap<>();
            Map<AssetKey, Path> paths = new LinkedHashMap<>();
            Map<Path, AssetKey> owners = new LinkedHashMap<>();
            Map<AssetKey, AssetMutationId> lineages = new LinkedHashMap<>();
            resources.forEach((key, entry) -> {
                states.put(key, entry.state());
                Path path = root.resolve(entry.path()).normalize();
                paths.put(key, path);
                if (entry.state() instanceof Live) owners.put(path, key);
                lineages.put(key, entry.mutationId());
            });
            snapshot = new Snapshot(sequence, states, paths, owners, lineages, project, projectLineage, metadata);
        }

        private TransactionResult transact(TransactionRequest request, JsonObject intentScope, Long expectedSequence) throws IOException {
            NormalizedRequest normalized = normalize(request, intentScope);
            MutationRecord existing = mutations.get(request.mutationId());
            if (existing != null) {
                if (!existing.intentHash().equals(normalized.intentHash())) {
                    throw new MutationConflictException("Mutation ID was already committed with a different asset transaction: " + request.mutationId());
                }
                AssetMutationEffect.entering();
                return existing.result().replayed();
            }
            if (expectedSequence != null && sequence != expectedSequence) {
                throw new StateConflictException("Asset state changed after validation", Map.of(), project);
            }
            if (!project.equals(request.expectedProject())) {
                throw new StateConflictException("Asset project metadata changed", Map.of(), project);
            }
            if (request.assets().isEmpty() && request.projectDeltas().isEmpty()) {
                validateAdoptionRecord(intentScope);
            }
            Map<Path, byte[]> writes = new LinkedHashMap<>();
            Set<Path> deletes = new LinkedHashSet<>();
            Map<AssetKey, ResourceEntry> nextResources = new LinkedHashMap<>(resources);
            Map<Path, AssetKey> pathOwners = new LinkedHashMap<>(snapshot.owners());
            Map<AssetKey, ExpectedState> conflicts = new LinkedHashMap<>();
            for (NormalizedAssetDelta delta : normalized.assets()) {
                ResourceEntry tracked = resources.get(delta.key());
                String relativePath = root.relativize(delta.path()).toString().replace('\\', '/');
                Path trackedPath = tracked == null ? null : root.resolve(tracked.path()).normalize();
                boolean recreated = tracked != null && tracked.state() instanceof Deleted
                    && tracked.state().equals(delta.expected()) && !delta.deleted() && delta.previousPath() == null
                    && delta.lineageSource() == null;
                Path currentPath = delta.previousPath() != null ? delta.previousPath() : recreated ? trackedPath : delta.path();
                if (tracked != null && !trackedPath.equals(currentPath)) {
                    throw new AssetPathConflictException("Asset key is already bound to a different path: " + delta.key().canonical());
                }
                if (delta.previousPath() != null && (tracked == null || !(tracked.state() instanceof Live))) {
                    throw new AssetPathConflictException("Asset relocation requires an exact current live source CAS: "
                        + delta.key().canonical());
                }
                AssetKey pathOwner = pathOwners.get(delta.path());
                if (pathOwner != null && !pathOwner.equals(delta.key())) {
                    throw new AssetPathConflictException("Asset path is already bound to a different key: " + relativePath);
                }
                if ((delta.previousPath() != null || recreated) && Files.exists(delta.path(), LinkOption.NOFOLLOW_LINKS)) {
                    throw new AssetPathConflictException("Asset write target already exists: " + relativePath);
                }
                ExpectedState current = tracked != null ? tracked.state() : discover(currentPath);
                if (tracked != null) {
                    ExpectedState observed = discover(currentPath);
                    if (current instanceof Live live && (!(observed instanceof Live actual) || !live.hash().equals(actual.hash()))
                        || current instanceof Deleted && !(observed instanceof Missing)) {
                        throw new StateConflictException("Asset changed outside ReSync. Restart to adopt it", Map.of(delta.key(), current), project);
                    }
                } else if (!(current instanceof Missing)) {
                    throw new AssetPathConflictException("Untracked asset target already exists: " + relativePath);
                }
                if (!current.equals(delta.expected())) {
                    conflicts.put(delta.key(), current);
                    continue;
                }
                boolean relocation = delta.previousPath() != null && !delta.transformedRelocation();
                long revision = relocation ? current.revision() : Math.addExact(delta.lineageState() != null
                    ? delta.lineageState().revision() : current.revision(), 1L);
                ExpectedState nextState;
                if (delta.deleted()) {
                    nextState = new Deleted(revision, StorageSafety.sha256("deleted\n" + delta.key().canonical() + "\n" + revision + "\n" + request.mutationId()));
                    deletes.add(delta.path());
                } else {
                    nextState = new Live(revision, StorageSafety.sha256(delta.content()));
                    writes.put(delta.path(), delta.content());
                    if (recreated) {
                        pathOwners.remove(trackedPath);
                    }
                    if (delta.previousPath() != null) {
                        deletes.add(delta.previousPath());
                        pathOwners.remove(delta.previousPath());
                    }
                }
                ResourceEntry entry = new ResourceEntry(delta.key(), relativePath, nextState,
                    relocation ? tracked.mutationId() : AssetMutationId.of(request.mutationId()));
                if (!delta.deleted() && relativePath.endsWith(".json") && ReSyncResourceCatalog.byType(delta.key().type()) != null) {
                    JsonElement value;
                    try {
                        value = JsonParser.parseString(new String(delta.content(), StandardCharsets.UTF_8));
                    } catch (RuntimeException opaque) {
                        value = JsonNull.INSTANCE;
                    }
                    if (value.isJsonObject()) {
                        JsonObject payload = value.getAsJsonObject();
                        if (payload.has(AssetFileFormat.RESOURCE_TYPE) && payload.has(AssetFileFormat.FORMAT_VERSION)
                            && payload.has(AssetFileFormat.REVISION) && payload.has(AssetFileFormat.MUTATION_ID)) {
                            entry = resourceEntry(delta.key(), relativePath, nextState, entry.mutationId(), payload);
                        }
                    }
                } else if (tracked != null) {
                    entry = new ResourceEntry(delta.key(), relativePath, nextState, entry.mutationId(), tracked.payloadHash(),
                        tracked.serverId(), tracked.core());
                }
                nextResources.put(delta.key(), entry);
                pathOwners.put(delta.path(), delta.key());
            }
            if (!conflicts.isEmpty()) {
                throw new StateConflictException("One or more assets changed", conflicts, project);
            }
            AssetProjectMetadata nextMetadata = metadata.apply(normalized.projectDeltas().stream().map(ProjectDelta::metadataDelta).toList());
            boolean projectChanged = !nextMetadata.hash().equals(metadata.hash());
            ExpectedProject nextProject = projectChanged ? new ExpectedProject(Math.addExact(project.revision(), 1L), nextMetadata.hash()) : project;
            AssetMutationId nextLineage = projectChanged ? AssetMutationId.of(request.mutationId()) : projectLineage;
            long nextSequence = Math.addExact(sequence, 1L);
            Map<AssetKey, ExpectedState> resultStates = new LinkedHashMap<>();
            for (NormalizedAssetDelta delta : normalized.assets()) {
                resultStates.put(delta.key(), nextResources.get(delta.key()).state());
            }
            TransactionResult result = new TransactionResult(nextSequence, request.mutationId(), normalized.intentHash(),
                resultStates, nextProject, false);
            MutationRecord mutation = mutationRecord(normalized.intentHash(), normalized.intent(), result, nextMetadata);
            prepareMutations(mutation, nextResources, nextLineage);
            JsonObject journal = journal(writes, deletes, nextMetadata, projectChanged,
                stateJson(nextSequence, nextProject, nextLineage, nextResources), mutation);
            byte[] journalBytes = gson.toJson(journal).getBytes(StandardCharsets.UTF_8);
            if (journalBytes.length > MAX_DOCUMENT_BYTES) {
                throw new IOException("Asset journal exceeds the size limit");
            }
            AssetMutationEffect.entering();
            StorageSafety.writeBytesAtomicStrict(journalFile, journalBytes);
            finish(journal);
            return result;
        }

        private JsonObject journal(Map<Path, byte[]> writes, Set<Path> deletes, AssetProjectMetadata nextMetadata,
                                   boolean projectChanged, JsonObject nextState, MutationRecord mutation) throws IOException {
            if (nextState.getAsJsonArray("resources").size() > MAX_ENTRIES || (long) writes.size() + deletes.size() > MAX_ENTRIES) {
                throw new IOException("Asset transaction exceeds the resource limit");
            }
            if (nextMetadata.canonicalJson().getBytes(StandardCharsets.UTF_8).length > MAX_ASSET_BYTES) {
                throw new IOException("Asset project metadata exceeds the size limit");
            }
            JsonObject journal = new JsonObject();
            journal.addProperty("format", JOURNAL_FORMAT);
            journal.addProperty("baseSequence", sequence);
            journal.addProperty("baseStateHash", StorageSafety.sha256(gson.toJson(stateJson(sequence, project, projectLineage, resources))));
            JsonArray written = new JsonArray();
            for (Map.Entry<Path, byte[]> write : writes.entrySet()) {
                Path path = requireAssetPath(write.getKey());
                JsonObject item = new JsonObject();
                item.addProperty("path", root.relativize(path).toString().replace('\\', '/'));
                item.addProperty("before", fileHash(path));
                item.addProperty("content", Base64.getEncoder().encodeToString(write.getValue()));
                written.add(item);
            }
            journal.add("writes", written);
            JsonArray deleted = new JsonArray();
            for (Path requested : deletes) {
                Path path = requireAssetPath(requested);
                JsonObject item = new JsonObject();
                item.addProperty("path", root.relativize(path).toString().replace('\\', '/'));
                item.addProperty("before", fileHash(path));
                deleted.add(item);
            }
            journal.add("deletes", deleted);
            JsonArray directories = new JsonArray();
            if (projectChanged) {
                Set<String> removedFolders = folderPaths(metadata);
                removedFolders.removeAll(folderPaths(nextMetadata));
                for (String folder : removedFolders) {
                    directoryPath(folder);
                    directories.add(folder);
                }
            }
            journal.add("pruneDirectories", directories);
            if (projectChanged || !Files.isRegularFile(projectFile, LinkOption.NOFOLLOW_LINKS)) {
                journal.addProperty("projectBefore", fileHash(projectFile));
                journal.addProperty("project", nextMetadata.canonicalJson());
            }
            journal.add("state", nextState);
            journal.addProperty("mutation", new String(mutation.encoded(), StandardCharsets.UTF_8));
            return journal;
        }

        private String fileHash(Path path) throws IOException {
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                ? StorageSafety.sha256(readBytes(path, MAX_ASSET_BYTES)) : "";
        }

        private TransactionResult finish(JsonObject journal) throws IOException {
            try {
                return finishChecked(journal);
            } catch (RuntimeException invalid) {
                throw new IOException("Invalid asset store journal", invalid);
            }
        }

        private TransactionResult finishChecked(JsonObject journal) throws IOException {
            if (!JOURNAL_FORMAT.equals(requiredString(journal, "format"))) {
                throw new IOException("Unsupported asset journal format");
            }
            long base = requiredLong(journal, "baseSequence");
            SavedState next = validateState(journal.getAsJsonObject("state"));
            String line = requiredString(journal, "mutation");
            MutationRecord mutation = decodeMutation(line, "Asset journal mutation");
            validateMutationPaths(mutation.intent());
            if (line.indexOf('\n') >= 0) {
                mutation = mutationRecord(mutation.intentHash(), mutation.intent(), mutation.result(), mutation.projectAfter());
            }
            if (base < 0L || next.sequence() != Math.addExact(base, 1L)
                || mutation.result().rootSequence() != next.sequence()
                || !mutation.result().project().equals(next.project())) {
                throw new IOException("Asset journal sequence or project is invalid");
            }
            Map<AssetKey, JsonObject> relocations = new LinkedHashMap<>();
            for (JsonElement value : mutation.intent().getAsJsonArray("assets")) {
                JsonObject asset = value.getAsJsonObject();
                if ("RELOCATE".equals(requiredString(asset, "operation")) && asset.has("previousMutationId")) {
                    AssetKey key = new AssetKey(requiredString(asset, "type"), requiredString(asset, "id"));
                    if (relocations.putIfAbsent(key, asset) != null) throw new IOException("Asset journal repeats a relocation");
                }
            }
            for (Map.Entry<AssetKey, ExpectedState> result : mutation.result().states().entrySet()) {
                ResourceEntry entry = next.resources().get(result.getKey());
                if (entry == null || !result.getValue().equals(entry.state())
                    || !mutation.result().mutationId().toString().equals(entry.mutationId().value())
                    && !preservedRelocation(relocations.get(result.getKey()), entry)) {
                    throw new IOException("Asset journal result does not match state");
                }
            }
            JsonArray written = journal.getAsJsonArray("writes");
            JsonArray deleted = journal.getAsJsonArray("deletes");
            if (written == null || deleted == null || (long) written.size() + deleted.size() > MAX_ENTRIES) {
                throw new IOException("Asset journal exceeds the entry limit");
            }
            Map<Path, ResourceEntry> owners = new LinkedHashMap<>();
            next.resources().values().stream().filter(entry -> entry.state() instanceof Live)
                .forEach(entry -> owners.put(root.resolve(entry.path()), entry));
            Map<Path, byte[]> writes = new LinkedHashMap<>();
            Map<Path, String> before = new LinkedHashMap<>();
            Set<Path> deletes = new LinkedHashSet<>();
            long size = 0L;
            for (JsonElement element : written) {
                JsonObject item = element.getAsJsonObject();
                Path path = relativePath(requiredString(item, "path"));
                String encoded = requiredString(item, "content");
                if (encoded.length() > (long) MAX_ASSET_BYTES * 4L / 3L + 4L) {
                    throw new IOException("Asset journal payload exceeds the size limit");
                }
                byte[] content = Base64.getDecoder().decode(encoded);
                size += content.length;
                if (content.length > MAX_ASSET_BYTES || size > MAX_DOCUMENT_BYTES || writes.putIfAbsent(path, content) != null) {
                    throw new IOException("Asset journal writes are duplicated or exceed the size limit");
                }
                before.put(path, beforeHash(item));
                ResourceEntry owner = owners.get(path);
                if (owner == null) {
                    throw new IOException("Asset journal write has no committed owner");
                }
                if (!owner.state().hash().equals(StorageSafety.sha256(content))) {
                    throw new IOException("Asset journal write differs from committed hash");
                }
            }
            for (JsonElement element : deleted) {
                JsonObject item = element.getAsJsonObject();
                Path path = relativePath(requiredString(item, "path"));
                if (writes.containsKey(path) || !deletes.add(path)) {
                    throw new IOException("Asset journal contains overlapping effects");
                }
                before.put(path, beforeHash(item));
                if (owners.containsKey(path)) {
                    throw new IOException("Asset journal deletes a live committed path");
                }
            }
            byte[] projectBytes = null;
            if (journal.has("project")) {
                projectBytes = requiredString(journal, "project").getBytes(StandardCharsets.UTF_8);
                if (projectBytes.length > MAX_ASSET_BYTES || !AssetProjectMetadata.take(parseObject(projectBytes,
                    "Asset journal project")).hash().equals(next.project().hash())) {
                    throw new IOException("Asset journal project differs from committed state");
                }
                beforeHash(journal, "projectBefore");
            }
            String currentHash = StorageSafety.sha256(gson.toJson(stateJson(sequence, project, projectLineage, resources)));
            boolean applied = sequence == next.sequence()
                && currentHash.equals(StorageSafety.sha256(gson.toJson(journal.getAsJsonObject("state"))));
            if (!applied && (sequence != base || !currentHash.equals(requiredHash(journal, "baseStateHash")))) {
                throw new IOException("Asset journal conflicts with newer or unrelated committed state");
            }
            MutationRecords prepared = prepareMutations(mutation, next.resources(), next.lineage());
            if (!applied) {
                for (Map.Entry<Path, String> entry : before.entrySet()) {
                    String observed = fileHash(entry.getKey());
                    byte[] content = writes.get(entry.getKey());
                    String after = content == null ? "" : StorageSafety.sha256(content);
                    if (!observed.equals(entry.getValue()) && !observed.equals(after)) {
                        throw new IOException("Asset journal target changed during recovery: " + entry.getKey());
                    }
                }
                if (projectBytes != null) {
                    String observed = fileHash(projectFile);
                    if (!observed.equals(requiredString(journal, "projectBefore"))
                        && !observed.equals(StorageSafety.sha256(projectBytes))) {
                        throw new IOException("Asset project changed during journal recovery");
                    }
                }
                AssetMutationEffect.entering();
                for (Map.Entry<Path, byte[]> write : writes.entrySet()) {
                    StorageSafety.writeBytesAtomicStrict(write.getKey(), write.getValue());
                }
                for (Path path : deletes) {
                    if (Files.deleteIfExists(path)) {
                        StorageSafety.forceDirectory(path.getParent());
                    }
                }
                if (projectBytes != null) {
                    StorageSafety.writeBytesAtomicStrict(projectFile, projectBytes);
                }
                StorageSafety.writeBytesAtomicStrict(stateFile,
                    gson.toJson(journal.getAsJsonObject("state")).getBytes(StandardCharsets.UTF_8));
            }
            AssetMutationEffect.entering();
            StorageSafety.writeBytesAtomicStrict(mutationsFile, prepared.content());
            if (journal.has("pruneDirectories")) {
                JsonArray directories = journal.getAsJsonArray("pruneDirectories");
                if (directories.size() > MAX_ENTRIES) throw new IOException("Asset directory cleanup exceeds the entry limit");
                List<String> paths = new ArrayList<>();
                directories.forEach(value -> paths.add(value.getAsString()));
                Set<String> retained = folderPaths(mutation.projectAfter());
                for (String relative : paths.stream().sorted(Comparator.reverseOrder()).toList()) {
                    Path directory = directoryPath(relative);
                    if (retained.contains(relative)) throw new IOException("Asset directory cleanup retains a declared folder: " + relative);
                    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
                    try (var children = Files.list(directory)) {
                        if (children.findAny().isPresent()) continue;
                    }
                    Files.deleteIfExists(directory);
                    StorageSafety.forceDirectory(directory.getParent());
                }
            }
            Files.delete(journalFile);
            StorageSafety.forceDirectory(store);
            applyState(next);
            metadata = mutation.projectAfter();
            mutations.clear();
            mutations.putAll(prepared.values());
            publish();
            return mutation.result();
        }

        private boolean internalDirectory(String path) {
            String first = path.replace('\\', '/').split("/", 2)[0];
            return first.equals(STORE_DIRECTORY) || LEGACY_HISTORY.contains(first)
                || Set.of(".snapshots", ".tombstones", ".migrations", ".quarantine", "migration-backups").contains(first);
        }

        private Path directoryPath(String relative) throws IOException {
            Path directory = root.resolve(relative).normalize();
            if (!directory.startsWith(root) || directory.equals(root) || internalDirectory(relative)
                || Path.of(relative).isAbsolute() || !root.relativize(directory).toString().replace('\\', '/').equals(relative)) {
                throw new IOException("Asset directory cleanup path is unsafe: " + relative);
            }
            MigrationPaths.requireNoSymlinkTraversal(root, directory);
            return directory;
        }

        private Set<String> folderPaths(AssetProjectMetadata project) {
            Set<String> paths = new LinkedHashSet<>();
            JsonElement folders = project.document().get("folders");
            if (folders != null && folders.isJsonArray()) {
                for (JsonElement value : folders.getAsJsonArray()) {
                    if (value.isJsonObject() && value.getAsJsonObject().has("path")) {
                        String path = value.getAsJsonObject().get("path").getAsString();
                        if (!path.isBlank() && !internalDirectory(path)) paths.add(path);
                    }
                }
            }
            return paths;
        }

        private boolean preservedRelocation(JsonObject asset, ResourceEntry entry) {
            return asset != null && entry.path().equals(requiredString(asset, "path"))
                && entry.state().equals(expectedState(asset.getAsJsonObject("expected")))
                && entry.state().hash().equals(requiredString(asset, "payloadHash"))
                && entry.mutationId().value().equals(requiredString(asset, "previousMutationId"));
        }

        private String beforeHash(JsonObject item) throws IOException {
            return beforeHash(item, "before");
        }

        private String beforeHash(JsonObject item, String field) throws IOException {
            String hash = requiredString(item, field);
            if (!hash.isEmpty() && !SHA_256.matcher(hash).matches()) {
                throw new IOException("Asset journal previous hash is invalid");
            }
            return hash;
        }

        private boolean hasJournal() {
            return Files.exists(journalFile, LinkOption.NOFOLLOW_LINKS);
        }

        private TransactionResult recover() throws IOException {
            if (!hasJournal()) {
                return null;
            }
            JsonObject journal = parseObject(readBytes(journalFile, MAX_DOCUMENT_BYTES), "Asset store journal");
            return finish(journal);
        }

        private MutationBytes liveBytes(MutationRecord mutation) throws IOException {
            Map<String, byte[]> writes = new LinkedHashMap<>();
            for (JsonElement element : mutation.intent().getAsJsonArray("assets")) {
                JsonObject asset = element.getAsJsonObject();
                String relative = requiredString(asset, "path");
                Path path = relativePath(relative);
                if (requiredString(asset, "payloadHash").isEmpty() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                byte[] content = Files.readAllBytes(path);
                if (requiredString(asset, "payloadHash").equals(StorageSafety.sha256(content))) {
                    writes.put(relative, content);
                }
            }
            return new MutationBytes(writes);
        }

        private NormalizedRequest normalize(TransactionRequest request, JsonObject intentScope) throws IOException {
            if (request.assets().isEmpty() && request.projectDeltas().isEmpty() && !isAdoptionRecord(intentScope)) {
                throw new IllegalArgumentException("Asset transaction must contain at least one delta");
            }
            if (request.assets().size() > MAX_ENTRIES || request.projectDeltas().size() > MAX_ENTRIES) {
                throw new IOException("Asset transaction exceeds the entry limit");
            }
            List<NormalizedAssetDelta> assets = new ArrayList<>();
            Set<AssetKey> keys = new LinkedHashSet<>();
            Set<Path> paths = new LinkedHashSet<>();
            for (AssetDelta delta : request.assets()) {
                if (delta.content().length > MAX_ASSET_BYTES) {
                    throw new IOException("Asset transaction payload exceeds the size limit");
                }
                Path path = requireAssetPath(delta.path());
                if (LEGACY_HISTORY.contains(root.relativize(path).getName(0).toString())) {
                    throw new IOException("Asset transaction targets obsolete metadata: " + path);
                }
                Path previousPath = delta.previousPath() != null ? requireAssetPath(delta.previousPath()) : null;
                if (previousPath != null && previousPath.equals(path)) {
                    throw new IllegalArgumentException("Asset relocation source and target paths are identical");
                }
                if (!keys.add(delta.key())) {
                    throw new IllegalArgumentException("Asset transaction contains duplicate key: " + delta.key().canonical());
                }
                if (!paths.add(path)) {
                    throw new IllegalArgumentException("Asset transaction contains duplicate path: " + path);
                }
                if (previousPath != null && !paths.add(previousPath)) {
                    throw new IllegalArgumentException("Asset transaction contains duplicate relocation path: " + previousPath);
                }
                assets.add(new NormalizedAssetDelta(delta.key(), path, previousPath, delta.expected(), delta.content(),
                    delta.deleted(), delta.lineageSource(), delta.lineageState(), delta.transformedRelocation()));
            }
            for (NormalizedAssetDelta delta : assets) {
                if (delta.lineageSource() == null) {
                    continue;
                }
                NormalizedAssetDelta source = assets.stream().filter(candidate -> candidate.key().equals(delta.lineageSource()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException(
                        "Asset reclassification source is missing: " + delta.lineageSource().canonical()));
                if (!source.deleted() || !source.expected().equals(delta.lineageState())) {
                    throw new IllegalArgumentException("Asset reclassification source CAS does not match its target lineage");
                }
            }
            assets.sort(Comparator.comparing(delta -> delta.key().canonical()));
            List<ProjectDelta> projectDeltas = new ArrayList<>(request.projectDeltas());
            Set<List<String>> projectPaths = new LinkedHashSet<>();
            for (ProjectDelta delta : projectDeltas) {
                if (!projectPaths.add(delta.path())) {
                    throw new IllegalArgumentException("Asset transaction contains duplicate project metadata path: " + String.join("/", delta.path()));
                }
                for (List<String> existing : projectPaths) {
                    if (existing != delta.path() && (isPrefix(existing, delta.path()) || isPrefix(delta.path(), existing))) {
                        throw new IllegalArgumentException("Asset transaction contains overlapping project metadata paths");
                    }
                }
            }
            projectDeltas.sort((left, right) -> comparePaths(left.path(), right.path()));
            JsonObject intent = new JsonObject();
            intent.addProperty("format", INTENT_FORMAT);
            intent.addProperty("mutationId", request.mutationId().toString());
            if (intentScope != null && !intentScope.entrySet().isEmpty()) {
                intent.add("scope", intentScope.deepCopy());
            }
            intent.add("expectedProject", expectedProjectJson(request.expectedProject()));
            JsonArray assetArray = new JsonArray();
            Map<AssetKey, String> replayLineages = new LinkedHashMap<>();
            MutationRecord replay = mutations.get(request.mutationId());
            if (replay != null) {
                for (JsonElement value : replay.intent().getAsJsonArray("assets")) {
                    JsonObject original = value.getAsJsonObject();
                    if (original.has("previousMutationId")) {
                        replayLineages.put(new AssetKey(requiredString(original, "type"), requiredString(original, "id")),
                            requiredString(original, "previousMutationId"));
                    }
                }
            }
            for (NormalizedAssetDelta delta : assets) {
                JsonObject item = new JsonObject();
                item.addProperty("key", delta.key().canonical());
                item.addProperty("type", delta.key().type());
                item.addProperty("id", delta.key().id());
                item.addProperty("path", root.relativize(delta.path()).toString().replace('\\', '/'));
                if (delta.previousPath() != null) {
                    item.addProperty("previousPath", root.relativize(delta.previousPath()).toString().replace('\\', '/'));
                    if (!delta.transformedRelocation()) {
                        String previousMutation = replayLineages.get(delta.key());
                        if (previousMutation == null) {
                            ResourceEntry previous = resources.get(delta.key());
                            if (previous == null) throw new IOException("Asset relocation has no committed source");
                            previousMutation = previous.mutationId().value();
                        }
                        item.addProperty("previousMutationId", previousMutation);
                    }
                }
                item.add("expected", expectedStateJson(delta.expected()));
                item.addProperty("operation", delta.previousPath() != null
                    ? delta.transformedRelocation() ? "RELOCATE_TRANSFORM" : "RELOCATE"
                    : delta.lineageSource() != null ? "RECLASSIFY" : delta.deleted() ? "DELETE" : "WRITE");
                if (delta.lineageSource() != null) {
                    item.addProperty("lineageSourceKey", delta.lineageSource().canonical());
                    item.addProperty("lineageSourceType", delta.lineageSource().type());
                    item.addProperty("lineageSourceId", delta.lineageSource().id());
                    item.add("lineageSourceState", expectedStateJson(delta.lineageState()));
                }
                item.addProperty("payloadHash", delta.deleted() ? "" : StorageSafety.sha256(delta.content()));
                item.addProperty("payloadSize", delta.deleted() ? 0L : delta.content().length);
                assetArray.add(item);
            }
            intent.add("assets", assetArray);
            JsonArray projectArray = new JsonArray();
            for (ProjectDelta delta : projectDeltas) {
                JsonObject item = new JsonObject();
                JsonArray path = new JsonArray();
                delta.path().forEach(path::add);
                item.add("path", path);
                item.addProperty("operation", delta.remove() ? "REMOVE" : "SET");
                if (!delta.remove()) {
                    item.add("value", delta.value());
                }
                projectArray.add(item);
            }
            intent.add("projectDeltas", projectArray);
            String intentHash = StorageSafety.sha256(AssetProjectMetadata.of(intent).canonicalJson());
            return new NormalizedRequest(intentHash, intent.deepCopy(), List.copyOf(assets), List.copyOf(projectDeltas));
        }

        private boolean isAdoptionRecord(JsonObject scope) {
            return scope != null && scope.has("operation") && "startup-adoption".equals(scope.get("operation").getAsString())
                && scope.has("dataFix") && !scope.get("dataFix").getAsString().isBlank()
                && scope.has("adoptions") && scope.get("adoptions").isJsonArray() && !scope.getAsJsonArray("adoptions").isEmpty()
                && scope.getAsJsonArray("adoptions").size() <= MAX_ENTRIES
                && scope.has("projectAdoption") && scope.get("projectAdoption").isJsonObject();
        }

        private void validateAdoptionRecord(JsonObject scope) throws IOException {
            JsonObject projectProof = scope.getAsJsonObject("projectAdoption");
            if (!project.equals(expectedProject(projectProof.getAsJsonObject("before")))
                || !Objects.equals(projectLineage, optionalMutation(projectProof, "beforeMutation"))
                || !Objects.equals(projectLineage, optionalMutation(projectProof, "afterMutation"))) {
                throw new IOException("Data fix adoption does not match the committed project metadata");
            }
            Set<AssetKey> keys = new LinkedHashSet<>();
            for (JsonElement value : scope.getAsJsonArray("adoptions")) {
                JsonObject change = value.getAsJsonObject();
                AssetKey key = new AssetKey(requiredString(change, "type"), requiredString(change, "id"));
                AdoptionStamp before = adoptionStamp(change.getAsJsonObject("before"));
                AdoptionStamp after = adoptionStamp(change.getAsJsonObject("after"));
                ResourceEntry current = resources.get(key);
                if (!keys.add(key) || current == null || !(before.state() instanceof Live) || !(after.state() instanceof Live)
                    || after.state().revision() != Math.addExact(before.state().revision(), 1L)
                    || before.payloadHash().isBlank() || after.payloadHash().isBlank()
                    || Objects.equals(before.mutationId(), after.mutationId())
                    || !after.equals(new AdoptionStamp(current.state(), current.mutationId(), current.payloadHash()))) {
                    throw new IOException("Data fix adoption does not match its committed resource: " + key.canonical());
                }
                ExpectedState observed = discover(requireAssetPath(root.resolve(current.path())));
                if (!(observed instanceof Live) || !observed.hash().equals(current.state().hash())) {
                    throw new IOException("Data fix adoption asset changed outside its committed state: " + key.canonical());
                }
                UUID mutationId = after.mutationId().uuid().orElseThrow(() -> new IOException("Data fix mutation ID is missing"));
                MutationRecord mutation = mutations.get(mutationId);
                if (mutation == null || !current.state().equals(mutation.result().states().get(key))) {
                    throw new IOException("Data fix adoption requires its original committed receipt: " + key.canonical());
                }
                List<JsonObject> writes = mutation.intent().getAsJsonArray("assets").asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(asset -> key.type().equals(requiredString(asset, "type")) && key.id().equals(requiredString(asset, "id"))).toList();
                if (writes.size() != 1 || !"WRITE".equals(requiredString(writes.getFirst(), "operation"))
                    || !before.state().equals(expectedState(writes.getFirst().getAsJsonObject("expected")))
                    || !current.state().hash().equals(requiredString(writes.getFirst(), "payloadHash"))) {
                    throw new IOException("Data fix adoption differs from its original committed write: " + key.canonical());
                }
            }
        }

        private static int comparePaths(List<String> left, List<String> right) {
            int shared = Math.min(left.size(), right.size());
            for (int index = 0; index < shared; index++) {
                int compared = left.get(index).compareTo(right.get(index));
                if (compared != 0) {
                    return compared;
                }
            }
            return Integer.compare(left.size(), right.size());
        }

        private static boolean isPrefix(List<String> prefix, List<String> path) {
            return prefix.size() < path.size() && prefix.equals(path.subList(0, prefix.size()));
        }

        private Path requireAssetPath(Path requested) throws IOException {
            if (requested == null) {
                throw new IOException("Asset transaction path is required");
            }
            if (requested.toString().chars().anyMatch(Character::isISOControl)) {
                throw new IOException("Asset transaction path contains control characters");
            }
            Path path = requested.isAbsolute() ? requested.toAbsolutePath().normalize() : root.resolve(requested).normalize();
            if (!path.startsWith(root) || path.equals(root) || path.startsWith(store) || path.equals(projectFile)) {
                throw new IOException("Asset transaction path escapes the managed asset root: " + requested);
            }
            Path ancestor = root;
            for (Path component : root.relativize(path)) {
                ancestor = ancestor.resolve(component);
                BasicFileAttributes attributes;
                try {
                    attributes = Files.readAttributes(ancestor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException missing) {
                    continue;
                }
                if (attributes.isSymbolicLink()) {
                    throw new IOException("Asset transaction path has a symbolic link: " + requested);
                }
                if (ancestor.equals(path)) {
                    if (!attributes.isRegularFile()) {
                        throw new IOException("Asset transaction target is not a regular file: " + requested);
                    }
                } else if (!attributes.isDirectory()) {
                    throw new IOException("Asset transaction path has a non-directory ancestor: " + requested);
                }
            }
            return path;
        }

        private Path relativePath(String relative) throws IOException {
            Path requested = Path.of(relative);
            Path checked = requireAssetPath(requested);
            if (requested.isAbsolute() || !root.relativize(checked).toString().replace('\\', '/').equals(relative)) {
                throw new IOException("Asset path is not a canonical relative path: " + relative);
            }
            return checked;
        }

        private static byte[] readBytes(Path path, int maximum) throws IOException {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > maximum) {
                throw new IOException("Asset store file is unsafe or exceeds its size limit: " + path);
            }
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(maximum + 1);
                if (bytes.length > maximum) {
                    throw new IOException("Asset store file exceeds its size limit: " + path);
                }
                return bytes;
            }
        }

        private ExpectedState discover(Path path) throws IOException {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return Missing.INSTANCE;
            }
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Asset transaction target is not a safe regular file: " + path);
            }
            return new Live(0L, StorageSafety.sha256(readBytes(path, MAX_ASSET_BYTES)));
        }

        private void notifyListeners(TransactionResult result) throws IOException {
            synchronized (ROOTS) {
                deliveries++;
            }
            try {
                for (PostCommitListener listener : listeners) {
                    try {
                        listener.committed(result);
                    } catch (Throwable failure) {
                        listenerFailures.add(new ListenerFailure(result.rootSequence(), listener.getClass().getName(), failure));
                    }
                }
            } finally {
                synchronized (ROOTS) {
                    if (--deliveries == 0 && references == 0) {
                        ROOTS.remove(root);
                        release();
                    }
                }
            }
        }

        private void release() throws IOException {
            try {
                processLock.release();
            } finally {
                lockChannel.close();
            }
        }
    }

    private static JsonObject expectedProjectJson(ExpectedProject project) {
        JsonObject object = new JsonObject();
        object.addProperty("revision", project.revision());
        object.addProperty("hash", project.hash());
        return object;
    }

    private static ExpectedProject expectedProject(JsonObject object) {
        return new ExpectedProject(requiredLong(object, "revision"), requiredHash(object, "hash"));
    }

    private static JsonObject expectedStateJson(ExpectedState state) {
        JsonObject object = new JsonObject();
        object.addProperty("kind", state.kind());
        object.addProperty("revision", state.revision());
        object.addProperty("hash", state.hash());
        return object;
    }

    private static ExpectedState expectedState(JsonObject object) {
        String kind = requiredString(object, "kind");
        long revision = requiredLong(object, "revision");
        String hash = requiredString(object, "hash");
        return switch (kind) {
            case "MISSING" -> {
                if (revision != 0L || !hash.isEmpty()) {
                    throw new IllegalArgumentException("Invalid missing asset state");
                }
                yield Missing.INSTANCE;
            }
            case "LIVE" -> new Live(revision, hash);
            case "DELETED" -> new Deleted(revision, hash);
            default -> throw new IllegalArgumentException("Unknown asset state: " + kind);
        };
    }

    private static JsonObject transactionResultJson(TransactionResult result) {
        JsonObject object = new JsonObject();
        object.addProperty("rootSequence", result.rootSequence());
        object.addProperty("mutationId", result.mutationId().toString());
        object.addProperty("intentHash", result.intentHash());
        object.add("project", expectedProjectJson(result.project()));
        JsonArray states = new JsonArray();
        result.states().entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(AssetKey::canonical))).forEach(entry -> {
            JsonObject item = new JsonObject();
            item.addProperty("type", entry.getKey().type());
            item.addProperty("id", entry.getKey().id());
            item.add("state", expectedStateJson(entry.getValue()));
            states.add(item);
        });
        object.add("states", states);
        return object;
    }

    private static TransactionResult transactionResult(JsonObject object) {
        long sequence = requiredLong(object, "rootSequence");
        UUID mutationId = UUID.fromString(requiredString(object, "mutationId"));
        String intentHash = requiredHash(object, "intentHash");
        ExpectedProject project = expectedProject(object.getAsJsonObject("project"));
        Map<AssetKey, ExpectedState> states = new LinkedHashMap<>();
        for (JsonElement element : object.getAsJsonArray("states")) {
            JsonObject item = element.getAsJsonObject();
            AssetKey key = new AssetKey(requiredString(item, "type"), requiredString(item, "id"));
            if (states.putIfAbsent(key, expectedState(item.getAsJsonObject("state"))) != null) {
                throw new IllegalArgumentException("Duplicate asset result state: " + key.canonical());
            }
        }
        return new TransactionResult(sequence, mutationId, intentHash, states, project, false);
    }

    private static String requiredString(JsonObject object, String field) {
        if (object == null || !object.has(field) || object.get(field).isJsonNull()) {
            throw new IllegalArgumentException("Missing field: " + field);
        }
        JsonElement value = object.get(field);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Field is not a string: " + field);
        }
        return value.getAsString();
    }

    private static long requiredLong(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Field is not an integer: " + field);
        }
        return value.getAsBigDecimal().longValueExact();
    }

    private static String requiredHash(JsonObject object, String field) {
        String hash = requiredString(object, field);
        if (!SHA_256.matcher(hash).matches()) {
            throw new IllegalArgumentException("Invalid SHA-256 field: " + field);
        }
        return hash;
    }

    static JsonObject parseObject(byte[] content, String field) throws IOException {
        return parseObject(new String(content, StandardCharsets.UTF_8), field);
    }

    private static JsonObject parseObject(String content, String field) throws IOException {
        try {
            JsonElement parsed = JsonParser.parseString(content);
            if (!parsed.isJsonObject()) {
                throw new IOException(field + " is not an object");
            }
            return parsed.getAsJsonObject();
        } catch (IOException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new IOException(field + " is corrupt", failure);
        }
    }

    public record MutationBytes(Map<String, byte[]> stagedWrites) {
        public MutationBytes {
            stagedWrites = Map.copyOf(stagedWrites);
        }
    }

    public record CommittedAsset(ExpectedState state, Path path, AssetMutationId mutationId) {
        public CommittedAsset {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(mutationId, "mutationId");
        }
    }

    public record AssetKey(String type, String id) {
        public AssetKey {
            type = requireIdentity(type, "type");
            id = requireIdentity(id, "id");
        }

        public String canonical() {
            return type.length() + ":" + type + id.length() + ":" + id;
        }

        private static String requireIdentity(String value, String field) {
            if (value == null || value.isBlank() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Asset " + field + " is invalid");
            }
            return value;
        }
    }

    public record AssetMutationId(String value) {
        public AssetMutationId {
            if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > 512
                || value.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Asset mutation ID is invalid");
            }
        }

        public static AssetMutationId of(UUID mutationId) {
            return new AssetMutationId(Objects.requireNonNull(mutationId, "mutationId").toString());
        }

        public Optional<UUID> uuid() {
            try {
                UUID parsed = UUID.fromString(value);
                return parsed.toString().equals(value) ? Optional.of(parsed) : Optional.empty();
            } catch (IllegalArgumentException ignored) {
                return Optional.empty();
            }
        }
    }

    private static void requireEvidencePath(Path path, String field) {
        if (path != null && path.toString().chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " contains control characters");
        }
    }

    private static String requireOpaque(String value, String field, int maximumLength) {
        if (value == null || value.isBlank() || value.length() > maximumLength
            || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " is invalid");
        }
        return value;
    }

    public sealed interface ExpectedState permits Missing, Live, Deleted {
        String kind();

        long revision();

        String hash();
    }

    public enum Missing implements ExpectedState {
        INSTANCE;

        @Override
        public String kind() {
            return "MISSING";
        }

        @Override
        public long revision() {
            return 0L;
        }

        @Override
        public String hash() {
            return "";
        }
    }

    public record Live(long revision, String hash) implements ExpectedState {
        public Live {
            if (revision < 0L) {
                throw new IllegalArgumentException("Live asset revision cannot be negative");
            }
            requireSha256(hash, "Live asset hash");
        }

        @Override
        public String kind() {
            return "LIVE";
        }
    }

    public record Deleted(long revision, String hash) implements ExpectedState {
        public Deleted {
            if (revision < 1L) {
                throw new IllegalArgumentException("Deleted asset revision must be positive");
            }
            requireSha256(hash, "Deleted asset hash");
        }

        @Override
        public String kind() {
            return "DELETED";
        }
    }

    public record ExpectedProject(long revision, String hash) {
        public ExpectedProject {
            if (revision < 0L) {
                throw new IllegalArgumentException("Asset project revision cannot be negative");
            }
            requireSha256(hash, "Asset project hash");
        }
    }

    public record AssetDelta(AssetKey key, Path path, Path previousPath, ExpectedState expected, byte[] content,
                             boolean deleted, AssetKey lineageSource, ExpectedState lineageState,
                             boolean transformedRelocation) {
        public AssetDelta {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(expected, "expected");
            if (deleted && previousPath != null) {
                throw new IllegalArgumentException("Asset relocation cannot be deleted");
            }
            if ((lineageSource == null) != (lineageState == null)) {
                throw new IllegalArgumentException("Asset reclassification lineage is incomplete");
            }
            if (lineageSource != null && (deleted || previousPath != null || lineageSource.equals(key)
                || !(lineageState instanceof Live))) {
                throw new IllegalArgumentException("Asset reclassification lineage is invalid");
            }
            if (transformedRelocation && (previousPath == null || deleted || !(expected instanceof Live))) {
                throw new IllegalArgumentException("Transformed asset relocation is invalid");
            }
            if (deleted) {
                content = new byte[0];
            } else {
                content = Objects.requireNonNull(content, "content").clone();
            }
            if (previousPath != null && (!(expected instanceof Live live)
                || !transformedRelocation && !live.hash().equals(StorageSafety.sha256(content)))) {
                throw new IllegalArgumentException("Asset relocation source or payload mode is invalid");
            }
        }

        public AssetDelta(AssetKey key, Path path, ExpectedState expected, byte[] content, boolean deleted) {
            this(key, path, null, expected, content, deleted, null, null, false);
        }

        public AssetDelta(AssetKey key, Path path, Path previousPath, ExpectedState expected, byte[] content,
                          boolean deleted) {
            this(key, path, previousPath, expected, content, deleted, null, null, false);
        }

        @Override
        public byte[] content() {
            return content.clone();
        }

        public static AssetDelta write(AssetKey key, Path path, ExpectedState expected, byte[] content) {
            return new AssetDelta(key, path, null, expected, content, false, null, null, false);
        }

        public static AssetDelta delete(AssetKey key, Path path, ExpectedState expected) {
            return new AssetDelta(key, path, null, expected, new byte[0], true, null, null, false);
        }

        public static AssetDelta relocate(AssetKey key, Path sourcePath, Path targetPath, ExpectedState expected,
                                          byte[] content) {
            if (!(expected instanceof Live live) || !live.hash().equals(StorageSafety.sha256(content))) {
                throw new IllegalArgumentException("Asset relocation must preserve payload bytes");
            }
            return new AssetDelta(key, targetPath, Objects.requireNonNull(sourcePath, "sourcePath"), expected,
                content, false, null, null, false);
        }

        public static AssetDelta relocateTransformed(AssetKey key, Path sourcePath, Path targetPath,
                                                     Live expected, byte[] transformedContent) {
            return new AssetDelta(key, targetPath, Objects.requireNonNull(sourcePath, "sourcePath"), expected,
                transformedContent, false, null, null, true);
        }
    }

    public record Reclassification(AssetDelta source, AssetDelta target) {
        public Reclassification {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(target, "target");
            if (!source.deleted() || target.deleted() || source.previousPath() != null || target.previousPath() != null
                || source.key().equals(target.key()) || source.path().equals(target.path())
                || !source.key().equals(target.lineageSource()) || !source.expected().equals(target.lineageState())) {
                throw new IllegalArgumentException("Asset reclassification requires distinct source delete and target write deltas");
            }
            if (!(source.expected() instanceof Live)) {
                throw new IllegalArgumentException("Asset reclassification source must be live");
            }
            if (!(target.expected() instanceof Missing)) {
                throw new IllegalArgumentException("Asset reclassification target must be missing");
            }
        }

        public static Reclassification of(AssetKey sourceKey, Path sourcePath, ExpectedState sourceExpected,
                                          AssetKey targetKey, Path targetPath, ExpectedState targetExpected,
                                          byte[] content) {
            return new Reclassification(AssetDelta.delete(sourceKey, sourcePath, sourceExpected),
                new AssetDelta(targetKey, targetPath, null, targetExpected, content, false, sourceKey,
                    sourceExpected, false));
        }

        public List<AssetDelta> assets() {
            return List.of(source, target);
        }
    }

    public record ProjectDelta(List<String> path, JsonElement value, boolean remove) {
        public ProjectDelta {
            AssetProjectMetadata.Delta validated = new AssetProjectMetadata.Delta(path, value, remove);
            path = validated.path();
            value = validated.value();
        }

        @Override
        public JsonElement value() {
            return value.deepCopy();
        }

        private AssetProjectMetadata.Delta metadataDelta() {
            return new AssetProjectMetadata.Delta(path, value, remove);
        }

        public static ProjectDelta set(List<String> path, JsonElement value) {
            return new ProjectDelta(path, value, false);
        }

        public static ProjectDelta remove(List<String> path) {
            return new ProjectDelta(path, JsonNull.INSTANCE, true);
        }
    }

    public record TransactionRequest(UUID mutationId, ExpectedProject expectedProject, List<AssetDelta> assets,
                                     List<ProjectDelta> projectDeltas) {
        public TransactionRequest {
            Objects.requireNonNull(mutationId, "mutationId");
            Objects.requireNonNull(expectedProject, "expectedProject");
            assets = List.copyOf(Objects.requireNonNull(assets, "assets"));
            projectDeltas = List.copyOf(Objects.requireNonNull(projectDeltas, "projectDeltas"));
        }

        public static TransactionRequest reclassify(UUID mutationId, ExpectedProject expectedProject,
                                                    Reclassification reclassification,
                                                    List<ProjectDelta> projectDeltas) {
            return new TransactionRequest(mutationId, expectedProject,
                Objects.requireNonNull(reclassification, "reclassification").assets(), projectDeltas);
        }
    }

    public record AdoptionStamp(ExpectedState state, AssetMutationId mutationId, String payloadHash) {
        public AdoptionStamp {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(payloadHash, "payloadHash");
            if (!(state instanceof Missing)) Objects.requireNonNull(mutationId, "mutationId");
            if (!payloadHash.isEmpty()) requireSha256(payloadHash, "Adopted payload hash");
        }
    }

    public record AdoptionChange(AdoptionStamp before, AdoptionStamp after) {
        public AdoptionChange {
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }
    }

    public record StartupAdoption(long rootSequence, UUID mutationId, Map<AssetKey, AdoptionChange> assets,
                                  ExpectedProject beforeProject, AssetMutationId beforeProjectMutation,
                                  ExpectedProject afterProject, AssetMutationId afterProjectMutation,
                                  AssetProjectMetadata metadata) {
        public StartupAdoption {
            if (rootSequence < 1L) throw new IllegalArgumentException("Startup adoption sequence must be positive");
            Objects.requireNonNull(mutationId, "mutationId");
            assets = Map.copyOf(assets);
            Objects.requireNonNull(beforeProject, "beforeProject");
            Objects.requireNonNull(afterProject, "afterProject");
            Objects.requireNonNull(metadata, "metadata");
            if (!metadata.hash().equals(afterProject.hash())) throw new IllegalArgumentException("Adopted project hash differs");
        }
    }

    public record TransactionResult(long rootSequence, UUID mutationId, String intentHash,
                                    Map<AssetKey, ExpectedState> states, ExpectedProject project,
                                    boolean replay) {
        public TransactionResult {
            if (rootSequence < 1L) {
                throw new IllegalArgumentException("Asset transaction result sequence must be positive");
            }
            Objects.requireNonNull(mutationId, "mutationId");
            requireSha256(intentHash, "Asset transaction intent hash");
            states = Map.copyOf(Objects.requireNonNull(states, "states"));
            Objects.requireNonNull(project, "project");
        }

        private TransactionResult replayed() {
            return replay ? this : new TransactionResult(rootSequence, mutationId, intentHash, states, project, true);
        }
    }

    public record MutationView(UUID mutationId, String intentHash, JsonObject intent, TransactionResult result,
                               AssetProjectMetadata projectAfter) {
        public MutationView {
            Objects.requireNonNull(projectAfter, "projectAfter");
            Objects.requireNonNull(mutationId, "mutationId");
            requireSha256(intentHash, "Asset mutation intent hash");
            intent = Objects.requireNonNull(intent, "intent").deepCopy();
            Objects.requireNonNull(result, "result");
            if (!mutationId.equals(result.mutationId()) || !intentHash.equals(result.intentHash())) {
                throw new IllegalArgumentException("Asset mutation view identity does not match its result");
            }
        }

        @Override
        public JsonObject intent() {
            return intent.deepCopy();
        }
    }

    public record Snapshot(long rootSequence, Map<AssetKey, ExpectedState> states, Map<AssetKey, Path> paths,
                           Map<Path, AssetKey> owners, Map<AssetKey, AssetMutationId> lineages, ExpectedProject project,
                           AssetMutationId projectLineage,
                           AssetProjectMetadata metadata) {
        public Snapshot {
            states = Map.copyOf(Objects.requireNonNull(states, "states"));
            paths = Map.copyOf(Objects.requireNonNull(paths, "paths"));
            owners = Map.copyOf(owners);
            lineages = Map.copyOf(Objects.requireNonNull(lineages, "lineages"));
            if (!states.keySet().equals(paths.keySet()) || !states.keySet().equals(lineages.keySet())) {
                throw new IllegalArgumentException("Asset snapshot paths and lineage do not match its states");
            }
            Objects.requireNonNull(project, "project");
            Objects.requireNonNull(metadata, "metadata");
        }

        public boolean occupiedByOther(Path path, AssetKey key) {
            AssetKey owner = owners.get(path);
            return owner != null && !owner.equals(key);
        }

        public Optional<ExpectedState> state(AssetKey key) {
            return Optional.ofNullable(states.get(key));
        }

        public Optional<Path> path(AssetKey key) {
            return Optional.ofNullable(paths.get(key));
        }

        public Optional<UUID> mutationId(AssetKey key) {
            AssetMutationId mutationId = lineages.get(key);
            return mutationId == null ? Optional.empty() : mutationId.uuid();
        }

        public Optional<AssetMutationId> lineage(AssetKey key) {
            return Optional.ofNullable(lineages.get(key));
        }

        public Optional<String> mutationValue(AssetKey key) {
            return lineage(key).map(AssetMutationId::value);
        }

        public Optional<UUID> projectMutationId() {
            return projectLineage == null ? Optional.empty() : projectLineage.uuid();
        }

        public Optional<String> projectMutationValue() {
            return projectLineage == null ? Optional.empty() : Optional.of(projectLineage.value());
        }
    }

    @FunctionalInterface
    public interface PostCommitListener {
        void committed(TransactionResult result);
    }

    public static final class ListenerRegistration implements AutoCloseable {
        private final RootContext context;
        private final PostCommitListener listener;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ListenerRegistration(RootContext context, PostCommitListener listener) {
            this.context = context;
            this.listener = listener;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                context.listeners.remove(listener);
            }
        }
    }

    public record ListenerFailure(long rootSequence, String listener, Throwable failure) {
    }


    public static class MutationConflictException extends IOException {
        public MutationConflictException(String message) {
            super(message);
        }
    }

    public static final class AssetPathConflictException extends MutationConflictException {
        public AssetPathConflictException(String message) {
            super(message);
        }
    }

    public static final class RootBusyException extends IOException {
        public RootBusyException(String message) {
            super(message);
        }

        public RootBusyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class StateConflictException extends MutationConflictException {
        private final Map<AssetKey, ExpectedState> authoritativeStates;
        private final ExpectedProject authoritativeProject;

        public StateConflictException(String message, Map<AssetKey, ExpectedState> authoritativeStates,
                                      ExpectedProject authoritativeProject) {
            super(message);
            this.authoritativeStates = Map.copyOf(authoritativeStates);
            this.authoritativeProject = authoritativeProject;
        }

        public Map<AssetKey, ExpectedState> authoritativeStates() {
            return authoritativeStates;
        }

        public ExpectedProject authoritativeProject() {
            return authoritativeProject;
        }
    }

    private static void requireSha256(String hash, String field) {
        if (hash == null || !SHA_256.matcher(hash).matches()) {
            throw new IllegalArgumentException(field + " must be a lowercase SHA-256 value");
        }
    }
}
