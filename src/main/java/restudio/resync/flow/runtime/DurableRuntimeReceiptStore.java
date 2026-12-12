package restudio.resync.flow.runtime;

import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.CorrelationId;
import restudio.resync.flow.identity.LocalId;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ProviderId;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.migration.RebindablePersistenceParticipant;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class DurableRuntimeReceiptStore
    implements RuntimeReceiptStore, RebindablePersistenceParticipant {
    public static final String OWNER = "resync.runtime.invocation";
    public static final String DIRECTORY = "runtime";
    public static final String FILE_NAME = "runtime-receipts.json";
    public static final String QUARANTINE_DIRECTORY = ".quarantine/runtime-receipt-temps";
    private static final String KIND = "runtime-invocation-store";
    private static final String QUARANTINE_CONTAINER = ".quarantine";
    private static final String ATOMIC_TEMP_SUFFIX = ".tmp";
    private static final String LOCK_SUFFIX = ".lock";
    private static final long MAX_DOCUMENT_BYTES = 33_554_432L;
    private static final long DRAIN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int AUDIT_BATCH_SIZE = 64;
    private static final long VERSION = 2;
    private static final Set<String> DOCUMENT_FIELDS = Set.of("kind", "version", "generation", "entries");
    private static final Set<String> ENTRY_FIELDS = Set.of("key", "inputHash", "state", "outcome", "auditState", "audit", "provenance", "failure");
    private static final Set<String> KEY_FIELDS = Set.of("provider", "planFingerprint", "binding", "executionFingerprint", "authority", "idempotencyKey", "principal", "idempotencyKind");
    private static final Set<String> AUDIT_FIELDS = Set.of("leaseId", "deliveryId", "authorityReference", "bindingReference", "idempotencyReference", "status", "sensitive", "phase");
    private static final Map<Path, ReentrantLock> PROCESS_LOCKS = new ConcurrentHashMap<>();
    private final Path scopeRoot;
    private final Object monitor = new Object();
    private final Object admissions = new Object();
    private final ThreadPoolExecutor writer;
    private final ThreadLocal<Boolean> admittedWrite = new ThreadLocal<>();
    private Path activeScopeRoot;
    private Path activeFile;
    private Map<RuntimeReceiptStore.Key, Entry> entries;
    private long generation;
    private long baselineGeneration;
    private Map<Key, String> baselineEntrySignatures = Map.of();
    private String baselineDocumentHash = "";
    private boolean reusableBaseline;
    private final Map<OperationKey, Key> operations = new HashMap<>();
    private final TreeMap<OrderKey, Key> orderedEntries = new TreeMap<>();
    private final TreeMap<OrderKey, Key> pendingAudits = new TreeMap<>();
    private volatile Map<DeadlineKey, Long> deadlines = new ConcurrentHashMap<>();
    private volatile int pendingCount;
    private int activeInvocations;
    private int activeWrites;
    private int activeAuditDeliveries;
    private final Set<Key> auditDeliveries = new HashSet<>();
    private volatile boolean quiescing;
    private volatile boolean quiesced;
    private volatile boolean faulted;
    private volatile String faultReason = "";
    private boolean writesClosed;
    private volatile Observation observation = new Observation(0, true);
    private int observationChanges;

    public record Observation(long revision, boolean stable) {
    }

    public Observation observation() {
        return observation;
    }

    public boolean isCurrent(Observation expected) {
        return expected != null && expected.stable() && observation == expected;
    }

    private ObservationChange observeChange() {
        synchronized (admissions) {
            observationChanges++;
            observation = new Observation(observation.revision() + 1, false);
        }
        return new ObservationChange();
    }

    private final class ObservationChange implements AutoCloseable {
        @Override
        public void close() {
            synchronized (admissions) {
                observationChanges--;
                observation = new Observation(observation.revision() + 1, observationChanges == 0);
            }
        }
    }

    public static final class Startup implements AutoCloseable {
        private final Path root;
        private final Path file;
        private Future<LoadedDocument> pending;

        public Startup(Path dataRoot, ExecutorService executor) {
            root = MigrationPaths.requirePath(dataRoot, "dataRoot");
            file = root.resolve(DIRECTORY).resolve(FILE_NAME);
            pending = executor.submit(() -> {
                MigrationPaths.requireNoSymlinkTraversal(root, file);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
                LoadedDocument document = readDocument(file);
                document.entries().forEach((key, entry) -> entry.canonical(key));
                return document;
            });
        }

        public DurableRuntimeReceiptStore open() {
            if (pending == null) throw new IllegalStateException("Runtime Receipt Startup Already Closed");
            LoadedDocument prepared = null;
            try {
                prepared = pending.get();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Runtime Receipt Startup Interrupted", failure);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof Error error) throw error;
            } finally {
                close();
            }
            return new DurableRuntimeReceiptStore(root, file, prepared);
        }

        @Override
        public void close() {
            if (pending != null) {
                pending.cancel(true);
                pending = null;
            }
        }
    }

    public DurableRuntimeReceiptStore(Path dataRoot) {
        this(dataRoot, MigrationPaths.requirePath(dataRoot, "dataRoot").resolve(DIRECTORY).resolve(FILE_NAME));
    }

    public DurableRuntimeReceiptStore(Path scopeRoot, Path receiptFile) {
        this(scopeRoot, receiptFile, null);
    }

    private DurableRuntimeReceiptStore(Path scopeRoot, Path receiptFile, LoadedDocument prepared) {
        this.scopeRoot = MigrationPaths.requirePath(scopeRoot, "scopeRoot");
        this.activeScopeRoot = this.scopeRoot;
        this.activeFile = MigrationPaths.requirePath(receiptFile, "receiptFile");
        if (!activeFile.startsWith(this.scopeRoot) || activeFile.equals(this.scopeRoot)) {
            throw new IllegalArgumentException("Runtime Receipt File Must Be Inside Its Scope Root");
        }
        synchronized (monitor) {
            try {
                ensureParent(activeFile);
                MigrationPaths.requireNoSymlinkTraversal(this.activeScopeRoot, activeFile.getParent());
                LoadedDocument loaded = readOrBootstrap(activeFile, prepared);
                adoptLoadedDocument(loaded);
            } catch (IOException | RuntimeException exception) {
                faulted = true;
                faultReason = reason(exception);
                throw new IllegalStateException("Runtime Receipt Store Could Not Be Recovered", exception);
            }
        }
        writer = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1024), task -> {
            Thread thread = new Thread(task, "resync-runtime-receipts");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        writer.allowCoreThreadTimeOut(true);
    }

    @Override
    public <T> CompletableFuture<T> submit(Supplier<T> action) {
        Objects.requireNonNull(action, "Receipt Action Is Required");
        boolean admitted;
        synchronized (admissions) {
            if (faulted || writesClosed || quiesced) {
                return CompletableFuture.failedFuture(new IllegalStateException("Runtime Receipt Store Is Unavailable"));
            }
            admitted = !quiescing || Boolean.TRUE.equals(admittedWrite.get());
            activeWrites++;
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                admittedWrite.set(admitted);
                try {
                    result.complete(action.get());
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                } finally {
                    admittedWrite.remove();
                    releaseWrite();
                }
            });
        } catch (RuntimeException failure) {
            releaseWrite();
            result.completeExceptionally(failure);
        }
        return result;
    }

    private void releaseWrite() {
        synchronized (admissions) {
            activeWrites--;
            admissions.notifyAll();
        }
    }

    @Override
    public String owner() {
        return OWNER;
    }

    @Override
    public Path root() {
        synchronized (monitor) {
            return activeFile;
        }
    }


    @Override
    public Path rebindScope() {
        return scopeRoot;
    }

    @Override
    public boolean owns(Path file) {
        Path candidate = MigrationPaths.requirePath(file, "file");
        synchronized (monitor) {
            Path parent = activeFile.getParent();
            Path quarantineRoot = parent.resolve(QUARANTINE_DIRECTORY).toAbsolutePath().normalize();
            String targetName = activeFile.getFileName().toString();
            Path quarantineContainer = parent.resolve(QUARANTINE_CONTAINER).toAbsolutePath().normalize();
            Path lockFile = parent.resolve(lockFileName(targetName)).toAbsolutePath().normalize();
            return candidate.equals(activeFile) || candidate.equals(lockFile)
                || candidate.equals(quarantineContainer)
                || candidate.equals(quarantineRoot)
                || isAtomicTempSibling(parent, targetName, candidate)
                || isAtomicTempSibling(quarantineRoot, targetName, candidate);
        }
    }

    @Override
    public Claim claim(Key key, ContentHash inputHash) {
        Objects.requireNonNull(key, "Receipt Key Is Required");
        Objects.requireNonNull(inputHash, "Receipt Input Hash Is Required");
        synchronized (monitor) {
            requireOperational();
            Entry entry = entries.get(key);
            if (entry != null) {
                return new Claim(entry.outcome, false, entry.inputHash.equals(inputHash), true);
            }
            Map.Entry<Key, Entry> equivalent = findEquivalent(key);
            if (equivalent != null) {
                Entry selected = equivalent.getValue();
                boolean principalMatches = equivalent.getKey().principalReference().equals(key.principalReference());
                return new Claim(principalMatches ? selected.outcome : new CompletableFuture<>(), false,
                    selected.inputHash.equals(inputHash), principalMatches);
            }
            entry = new Entry(inputHash);
            remember(key, entry);
            return new Claim(entry.outcome, true, true, true);
        }
    }

    @Override
    public boolean available() {
        synchronized (admissions) {
            return !faulted && !quiescing && !quiesced;
        }
    }

    @Override
    public boolean quiesced() {
        synchronized (admissions) {
            return quiesced;
        }
    }

    @Override
    public RuntimeReceiptStore.InvocationLease acquireInvocationLease() {
        synchronized (admissions) {
            requireOperational();
            activeInvocations++;
            return new InvocationPermit();
        }
    }

    @Override
    public boolean durable() {
        return true;
    }

    public void requireCommittedAudit(RuntimeLeaseInput.AuditEvent event) {
        Objects.requireNonNull(event, "Runtime Audit Event Is Required");
        RuntimeExecutionProvenance provenance = Objects.requireNonNull(event.provenance(), "Runtime Audit Provenance Is Required");
        synchronized (monitor) {
            requireWritable();
            for (IdempotencyKind kind : IdempotencyKind.values()) {
                Key key = new Key(provenance.provider(), provenance.planFingerprint(), provenance.binding(),
                    provenance.executionFingerprint(), provenance.authorityIdentity(), provenance.idempotencyKey(),
                    provenance.principal().canonical(), kind);
                Entry entry = entries.get(key);
                if (entry != null && entry.state == State.COMPLETED && event.equals(entry.audit)
                    && provenance.equals(entry.provenance)) {
                    return;
                }
            }
            throw new IllegalStateException("Runtime Audit Does Not Match A Committed Receipt");
        }
    }

    @Override
    public void reserve(Key key, ContentHash inputHash, RuntimeExecutionProvenance provenance,
                        RuntimeLeaseInput.AuditEvent auditAttempt) {
        Objects.requireNonNull(key, "Receipt Key Is Required");
        Objects.requireNonNull(inputHash, "Receipt Input Hash Is Required");
        Objects.requireNonNull(provenance, "Runtime Provenance Is Required");
        requireCompleteProvenance(provenance, inputHash);
        requireAuditProvenance(auditAttempt, provenance);
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                requireOperational();
                Entry entry = entries.get(key);
                if (entry == null) {
                    Map.Entry<Key, Entry> equivalent = findEquivalent(key);
                    if (equivalent != null) {
                        if (!equivalent.getKey().principalReference().equals(key.principalReference())) {
                            throw new IllegalStateException("Runtime Idempotency Key Belongs To Another Principal");
                        }
                        if (!equivalent.getValue().inputHash.equals(inputHash)) {
                            throw new IllegalStateException("Runtime Idempotency Key Was Reused With Different Inputs");
                        }
                        return;
                    }
                    entry = new Entry(inputHash);
                    remember(key, entry);
                }
                if (!entry.inputHash.equals(inputHash)) {
                    throw new IllegalStateException("Runtime Idempotency Key Was Reused With Different Inputs");
                }
                if (entry.state == State.COMPLETED) {
                    if (entry.outcomeValue == null) {
                        throw new IllegalStateException("Completed Runtime Receipt Has No Outcome");
                    }
                    validateProvenance(key, entry, provenance);
                    return;
                }
                entry.state = State.RESERVED;
                entry.provenance = provenance;
                validateProvenance(key, entry);
                entry.audit = auditAttempt;
                entry.auditState = auditAttempt == null ? AuditState.NONE : AuditState.PENDING;
                entry.failure = "";
                persistLocked(key, entry);
            }
        }
    }

    @Override
    public void complete(Key key, RuntimeResult result, RuntimeExecutionProvenance provenance,
                         RuntimeLeaseInput.AuditEvent auditEvent) {
        Objects.requireNonNull(key, "Receipt Key Is Required");
        Objects.requireNonNull(result, "Runtime Result Is Required");
        Objects.requireNonNull(provenance, "Runtime Provenance Is Required");
        requireAuditProvenance(auditEvent, provenance);
        CompletableFuture<RuntimeResult> outcome;
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                requireWritable();
                Entry entry = entries.get(key);
                if (entry == null) {
                    throw new IllegalStateException("Runtime Outcome Has No Durable Reservation");
                }
                requireCompleteProvenance(provenance, entry.inputHash);
                if (entry.state == State.COMPLETED) {
                    if (entry.outcomeValue == null || !entry.outcomeValue.canonicalJson().equals(result.canonicalJson())) {
                        throw new IllegalStateException("Runtime Receipt Outcome Changed After Completion");
                    }
                    validateProvenance(key, entry, provenance);
                    if (!Objects.equals(entry.audit, auditEvent)) {
                        throw new IllegalStateException("Runtime Receipt Audit Changed After Completion");
                    }
                    return;
                }
                entry.state = State.COMPLETED;
                entry.outcomeValue = result;
                entry.provenance = provenance;
                validateProvenance(key, entry);
                if (auditEvent != null) {
                    entry.audit = auditEvent;
                    entry.auditState = AuditState.PENDING;
                } else {
                    entry.auditState = AuditState.NONE;
                }
                persistLocked(key, entry);
                outcome = entry.outcome;
            }
        }
        outcome.complete(result);
    }

    @Override
    public void recordPendingAudit(Key key, RuntimeExecutionProvenance provenance,
                                   RuntimeLeaseInput.AuditEvent auditEvent, Throwable failure) {
        Objects.requireNonNull(key, "Audit Key Is Required");
        Objects.requireNonNull(provenance, "Runtime Provenance Is Required");
        Objects.requireNonNull(auditEvent, "Audit Event Is Required");
        requireAuditProvenance(auditEvent, provenance);
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                requireWritable();
                Entry entry = entries.get(key);
                if (entry == null) {
                    throw new IllegalStateException("Pending Audit Has No Durable Reservation");
                }
                if (entry.state != State.COMPLETED || entry.outcomeValue == null) {
                    throw new IllegalStateException("Pending Audit Requires A Completed Runtime Receipt");
                }
                requireCompleteProvenance(provenance, entry.inputHash);
                reusableBaseline = false;
                entry.provenance = provenance;
                validateProvenance(key, entry);
                entry.audit = auditEvent;
                entry.auditState = AuditState.PENDING;
                entry.failure = failure == null ? "" : reason(failure);
                persistLocked(key, entry);
            }
        }
    }

    @Override
    public void markAuditRecorded(Key key, RuntimeLeaseInput.AuditEvent auditEvent) {
        Objects.requireNonNull(key, "Audit Key Is Required");
        Objects.requireNonNull(auditEvent, "Audit Event Is Required");
        Objects.requireNonNull(auditEvent.provenance(), "Runtime Provenance Is Required");
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                requireWritable();
                Entry entry = entries.get(key);
                if (entry == null) {
                    return;
                }
                if (entry.provenance == null || !entry.provenance.equals(auditEvent.provenance())) {
                    throw new IllegalArgumentException("Runtime Audit Provenance Does Not Match Receipt Provenance");
                }
                if (entry.audit == null || !entry.audit.equals(auditEvent)) {
                    throw new IllegalArgumentException("Runtime Audit Event Does Not Match Receipt Audit");
                }
                entry.audit = auditEvent;
                entry.auditState = AuditState.RECORDED;
                entry.failure = "";
                persistLocked(key, entry);
            }
        }
    }

    private Delivery nextDeliveryLocked(Set<Key> attempted) {
        return pendingAudits.values().stream()
            .filter(key -> !auditDeliveries.contains(key) && !attempted.contains(key))
            .filter(key -> entries.get(key).state == State.COMPLETED && entries.get(key).outcomeValue != null)
            .map(key -> new Delivery(key, entries.get(key).audit))
            .findFirst()
            .orElse(null);
    }

    @Override
    public int retryPendingAudits(RuntimeAuditBoundary boundary) {
        Objects.requireNonNull(boundary, "Runtime Audit Boundary Is Required");
        int recorded = 0;
        Set<Key> attempted = new HashSet<>();
        while (attempted.size() < AUDIT_BATCH_SIZE) {
            Delivery delivery;
            synchronized (monitor) {
                try (ObservationChange change = observeChange()) {
                    requireOperational();
                    delivery = nextDeliveryLocked(attempted);
                    if (delivery == null) {
                        return recorded;
                    }
                    attempted.add(delivery.key());
                    auditDeliveries.add(delivery.key());
                    activeAuditDeliveries++;
                }
            }
            Throwable failure = null;
            try {
                boundary.record(delivery.event());
            } catch (RuntimeException | Error exception) {
                failure = exception;
            }
            RuntimeException persistenceFailure = null;
            synchronized (monitor) {
                try (ObservationChange change = observeChange()) {
                    auditDeliveries.remove(delivery.key());
                    activeAuditDeliveries--;
                    Entry entry = entries.get(delivery.key());
                    if (entry != null && entry.auditState == AuditState.PENDING && entry.audit != null
                        && entry.audit.equals(delivery.event())) {
                        String previousFailure = entry.failure;
                        if (failure == null) {
                            entry.auditState = AuditState.RECORDED;
                            entry.failure = "";
                            recorded++;
                        } else {
                            entry.failure = reason(failure);
                        }
                        if (failure == null || !Objects.equals(previousFailure, entry.failure)) {
                            try {
                                persistLocked(delivery.key(), entry);
                            } catch (RuntimeException exception) {
                                persistenceFailure = exception;
                            }
                        }
                    }
                    monitor.notifyAll();
                }
            }
            if (persistenceFailure != null) {
                throw persistenceFailure;
            }
        }
        return recorded;
    }

    @Override
    public int retryPendingAudits() {
        return pendingCount;
    }

    @Override
    public void flush() throws IOException {
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                requireWritable();
                persistLocked();
            }
        }
    }

    @Override
    public void quiesce() throws IOException {
        try (ObservationChange change = observeChange()) {
            synchronized (admissions) {
                if (faulted) {
                    throw new IOException("Runtime Receipt Store Is Faulted: " + faultReason);
                }
                if (quiesced) {
                    return;
                }
                if (quiescing) {
                    awaitQuiescing();
                    if (faulted) {
                        throw new IOException("Runtime Receipt Store Is Faulted: " + faultReason);
                    }
                    if (!quiesced) {
                        throw new IOException("Runtime Receipt Store Did Not Finish Quiescing");
                    }
                    return;
                }
                quiescing = true;
                long deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS;
                try {
                    while (activeInvocations > 0 || activeWrites > 0) {
                        awaitDrain(admissions, deadline);
                    }
                } catch (InterruptedException | IOException exception) {
                    if (exception instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    quiescing = false;
                    admissions.notifyAll();
                    throw new IOException("Runtime Receipt Store Quiesce Was Interrupted", exception);
                }
                if (faulted) {
                    quiescing = false;
                    admissions.notifyAll();
                    throw new IOException("Runtime Receipt Store Is Faulted: " + faultReason);
                }
                writesClosed = true;
            }
            try {
                synchronized (monitor) {
                    long deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS;
                    while (activeAuditDeliveries > 0) {
                        awaitDrain(monitor, deadline);
                    }
                    requireWritable();
                    persistLocked();
                }
            } catch (InterruptedException | IOException | RuntimeException exception) {
                if (exception instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                synchronized (admissions) {
                    quiescing = false;
                    writesClosed = false;
                    admissions.notifyAll();
                }
                throw new IOException("Runtime Receipt Store Quiesce Could Not Persist Final State", exception);
            }
            synchronized (admissions) {
                quiesced = true;
                quiescing = false;
                admissions.notifyAll();
            }
        }
    }

    @Override
    public void resume() throws IOException {
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                if (faulted) {
                    throw new IOException("Runtime Receipt Store Is Faulted: " + faultReason);
                }
                synchronized (admissions) {
                    if (activeInvocations > 0 || activeWrites > 0 || quiescing) {
                        throw new IOException("Runtime Receipt Store Cannot Resume With Active Invocations");
                    }
                    quiescing = true;
                    writesClosed = true;
                }
                try {
                    MigrationPaths.requireNoSymlinkTraversal(activeScopeRoot, activeFile.getParent());
                    try (FileLockHandle ignored = acquireFileLock(activeFile)) {
                        recoverAtomicTemps(activeFile.getParent(), activeFile.getFileName().toString());
                        LoadedDocument loaded = readChangedDocument(activeFile);
                        if (loaded != null) adoptLoadedDocument(loaded);
                    }
                } catch (IOException | RuntimeException exception) {
                    faultReason = reason(exception);
                    faulted = true;
                    synchronized (admissions) {
                        quiescing = false;
                        admissions.notifyAll();
                    }
                    throw new IOException("Runtime Receipt Store Could Not Resume", exception);
                }
                synchronized (admissions) {
                    quiescing = false;
                    quiesced = false;
                    writesClosed = false;
                    admissions.notifyAll();
                }
            }
        }
    }

    @Override
    public void rebind(Path activeRoot) throws IOException {
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                if (!quiesced) {
                    throw new IOException("Runtime Receipt Store Must Be Quiesced Before Rebind");
                }
                Path candidateScope = requireDirectory(activeRoot, "activeRoot");
                Path candidateFile = candidateScope.resolve(DIRECTORY).resolve(FILE_NAME).toAbsolutePath().normalize();
                if (!candidateFile.startsWith(candidateScope) || candidateFile.equals(candidateScope)) {
                    throw new IOException("Runtime Receipt Rebind Escaped Scope");
                }
                LoadedDocument candidate;
                MigrationPaths.requireNoSymlinkTraversal(candidateScope, candidateFile.getParent());
                try (FileLockHandle ignored = acquireFileLock(candidateFile)) {
                    recoverAtomicTemps(candidateFile.getParent(), candidateFile.getFileName().toString());
                    candidate = readChangedDocument(candidateFile);
                }
                activeFile = candidateFile;
                activeScopeRoot = candidateScope;
                if (candidate != null) adoptLoadedDocument(candidate);
            }
        }
    }

    @Override
    public void healthCheck() throws IOException {
        synchronized (monitor) {
            try (ObservationChange change = observeChange()) {
                if (faulted) {
                    throw new IOException("Runtime Receipt Store Is Faulted: " + faultReason);
                }
                try {
                    MigrationPaths.requireNoSymlinkTraversal(activeScopeRoot, activeFile.getParent());
                    try (FileLockHandle ignored = acquireFileLock(activeFile)) {
                        recoverAtomicTemps(activeFile.getParent(), activeFile.getFileName().toString());
                        LoadedDocument loaded = readChangedDocument(activeFile);
                        if (loaded != null && !sameBaselineDocument(loaded)) {
                            adoptLoadedDocument(loaded);
                        }
                    }
                } catch (IOException | RuntimeException exception) {
                    faulted = true;
                    faultReason = reason(exception);
                    throw new IOException("Runtime Receipt Store Health Check Failed", exception);
                }
            }
        }
    }

    @Override
    public void releaseProvider(ContractRef<ProviderId> provider) {
        Objects.requireNonNull(provider, "Provider Is Required");
    }

    public int pendingAuditCount() {
        return pendingCount;
    }

    @Override
    public OptionalLong storedDeadline(String authorityIdentity, String principalReference, CorrelationId invocationId) {
        Objects.requireNonNull(authorityIdentity, "Receipt Authority Is Required");
        Objects.requireNonNull(principalReference, "Receipt Principal Is Required");
        Objects.requireNonNull(invocationId, "Receipt Invocation ID Is Required");
        Long deadline = deadlines.get(new DeadlineKey(authorityIdentity, principalReference, invocationId));
        return deadline == null ? OptionalLong.empty() : OptionalLong.of(deadline);
    }

    public String faultReason() {
        return faultReason;
    }

    private void requireOperational() {
        if (faulted) {
            throw new IllegalStateException("Runtime Receipt Store Is Faulted: " + faultReason);
        }
        if (quiescing && !Boolean.TRUE.equals(admittedWrite.get())) {
            throw new IllegalStateException("Runtime Receipt Store Is Quiescing");
        }
        if (quiesced) {
            throw new IllegalStateException("Runtime Receipt Store Is Quiesced");
        }
    }

    private void requireWritable() {
        if (faulted) {
            throw new IllegalStateException("Runtime Receipt Store Is Faulted: " + faultReason);
        }
        if (quiesced) {
            throw new IllegalStateException("Runtime Receipt Store Is Quiesced");
        }
    }

    private void awaitQuiescing() throws IOException {
        try {
            long deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS;
            while (quiescing && !quiesced) {
                awaitDrain(admissions, deadline);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Runtime Receipt Store Quiesce Was Interrupted", exception);
        }
    }

    private static void awaitDrain(Object lock, long deadline) throws InterruptedException, IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new IOException("Runtime Receipt Store Could Not Drain Before Timeout");
        }
        TimeUnit.NANOSECONDS.timedWait(lock, remaining);
    }

    private void releaseInvocationLease() {
        synchronized (admissions) {
            if (activeInvocations <= 0) {
                throw new IllegalStateException("Runtime Receipt Store Invocation Lease Was Already Released");
            }
            activeInvocations--;
            if (activeInvocations == 0) {
                admissions.notifyAll();
            }
        }
    }

    private void persistLocked() {
        try {
            MigrationPaths.requireNoSymlinkTraversal(activeScopeRoot, activeFile.getParent());
            try (FileLockHandle ignored = acquireFileLock(activeFile)) {
                ensureParent(activeFile);
                recoverAtomicTemps(activeFile.getParent(), activeFile.getFileName().toString());
                requireExisting(activeFile);
                requireRegularFile(activeFile, "Runtime Receipt File");
                byte[] activeBytes = readBytesCapped(activeFile, "Runtime Receipt File");
                String activeHash = hex(sha256(activeBytes));
                boolean externalChange = !baselineDocumentHash.equals(activeHash);
                if (externalChange) {
                    reconcileActiveDocument(decodeDocument(activeBytes, activeHash));
                } else if (reusableBaseline) {
                    return;
                }
                long nextGeneration = nextGeneration(generation);
                StringBuilder document = new StringBuilder("{\"entries\":[");
                boolean first = true;
                for (Key key : orderedEntries.values()) {
                    if (!first) {
                        document.append(',');
                    }
                    document.append(entries.get(key).canonical(key));
                    first = false;
                }
                document.append("],\"generation\":").append(nextGeneration)
                    .append(",\"kind\":\"").append(KIND).append("\",\"version\":").append(VERSION).append('}');
                byte[] bytes = document.toString().getBytes(StandardCharsets.UTF_8);
                writeAtomic(activeFile, bytes, true);
                generation = nextGeneration;
                baselineGeneration = generation;
                baselineDocumentHash = hex(sha256(bytes));
                Map<Key, String> signatures = new HashMap<>();
                reusableBaseline = false;
                entries.forEach((key, entry) -> signatures.put(key, entry.recoveredCanonical(key)));
                baselineEntrySignatures = signatures;
                if (externalChange) {
                    rebuildIndexes(true);
                }
            }
        } catch (IOException | RuntimeException exception) {
            faulted = true;
            faultReason = reason(exception);
            throw new IllegalStateException("Runtime Receipt Store Could Not Be Persisted", exception);
        }
    }

    private void persistLocked(Key key, Entry entry) {
        reusableBaseline = false;
        entry.canonical = null;
        entry.recoveredCanonical = null;
        persistLocked();
        indexCommitted(key, entries.get(key));
    }

    private void remember(Key key, Entry entry) {
        Key existing = operations.putIfAbsent(OperationKey.of(key), key);
        if (existing != null && !existing.equals(key)) {
            throw new IllegalStateException("Duplicate Runtime Receipt Operation");
        }
        reusableBaseline = false;
        entries.put(key, entry);
        orderedEntries.put(entry.order(key), key);
    }

    private void indexCommitted(Key key, Entry entry) {
        OrderKey order = entry.order(key);
        if (entry.auditState == AuditState.PENDING) {
            pendingAudits.put(order, key);
        } else {
            pendingAudits.remove(order);
        }
        pendingCount = pendingAudits.size();
        RuntimeExecutionProvenance provenance = entry.provenance;
        if (provenance != null) {
            deadlines.putIfAbsent(new DeadlineKey(key.authorityIdentity(), key.principalReference(), provenance.invocationId()),
                provenance.deadlineMillis());
        }
    }

    private void rebuildIndexes(boolean committed) {
        operations.clear();
        orderedEntries.clear();
        pendingAudits.clear();
        Map<DeadlineKey, Long> rebuiltDeadlines = new ConcurrentHashMap<>();
        for (Map.Entry<Key, Entry> stored : entries.entrySet()) {
            Key key = stored.getKey();
            Entry entry = stored.getValue();
            Key existing = operations.putIfAbsent(OperationKey.of(key), key);
            if (existing != null) {
                throw new IllegalStateException("Duplicate Runtime Receipt Operation");
            }
            OrderKey order = entry.order(key);
            orderedEntries.put(order, key);
            if (entry.auditState == AuditState.PENDING) {
                pendingAudits.put(order, key);
            }
            if (entry.provenance != null) {
                rebuiltDeadlines.putIfAbsent(new DeadlineKey(key.authorityIdentity(), key.principalReference(),
                    entry.provenance.invocationId()), entry.provenance.deadlineMillis());
            }
        }
        if (committed) {
            deadlines = rebuiltDeadlines;
            pendingCount = pendingAudits.size();
        }
    }

    private static LoadedDocument readOrBootstrap(Path file, LoadedDocument prepared) throws IOException {
        Path normalized = MigrationPaths.requirePath(file, "receipt file");
        try (FileLockHandle ignored = acquireFileLock(normalized)) {
            ensureParent(normalized);
            recoverAtomicTemps(normalized.getParent(), normalized.getFileName().toString());
            if (Files.notExists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                String document = CanonicalJson.canonicalize(documentValue(Map.of(), 0));
                writeAtomic(normalized, document.getBytes(StandardCharsets.UTF_8), false);
            }
            byte[] bytes = readDocumentBytes(normalized);
            String hash = hex(sha256(bytes));
            return prepared != null && prepared.documentHash().equals(hash) ? prepared : decodeDocument(bytes, hash);
        }
    }

    private LoadedDocument readChangedDocument(Path file) throws IOException {
        byte[] bytes = readDocumentBytes(file);
        String hash = hex(sha256(bytes));
        return reusableBaseline && activeFile.equals(file) && baselineDocumentHash.equals(hash)
            ? null : decodeDocument(bytes, hash);
    }

    private static byte[] readDocumentBytes(Path file) throws IOException {
        Path normalized = MigrationPaths.requirePath(file, "receipt file");
        requireExisting(normalized);
        requireRegularFile(normalized, "Runtime Receipt File");
        return readBytesCapped(normalized, "Runtime Receipt File");
    }

    private static LoadedDocument readDocument(Path file) throws IOException {
        byte[] bytes = readDocumentBytes(file);
        return decodeDocument(bytes, hex(sha256(bytes)));
    }

    private static LoadedDocument decodeDocument(byte[] bytes, String hash) throws IOException {
        Object parsed;
        try {
            parsed = CanonicalCodec.decode(bytes).toJava();
        } catch (IllegalArgumentException failure) {
            throw new IOException("Runtime Receipt File Is Not Canonical", failure);
        }
        return decodeDocument(parsed, hash);
    }

    private void adoptLoadedDocument(LoadedDocument loaded) {
        entries = loaded.entries();
        generation = loaded.generation();
        recordBaseline(loaded);
        reusableBaseline = !loaded.recovered();
        rebuildIndexes(true);
    }

    private void recordBaseline(LoadedDocument loaded) {
        baselineGeneration = loaded.generation();
        baselineDocumentHash = loaded.documentHash();
        baselineEntrySignatures = entrySignatures(loaded.entries());
    }

    private boolean sameBaselineDocument(LoadedDocument loaded) {
        return baselineGeneration == loaded.generation()
            && Objects.equals(baselineDocumentHash, loaded.documentHash());
    }

    private void reconcileActiveDocument(LoadedDocument active) throws IOException {
        if (sameBaselineDocument(active)) {
            return;
        }
        if (active.generation() < baselineGeneration) {
            throw new IOException("Runtime Receipt Active Generation Regressed");
        }
        Map<Key, String> activeSignatures = entrySignatures(active.entries());
        Map<Key, String> currentSignatures = entrySignatures(entries);
        Map<Key, Entry> merged = new LinkedHashMap<>(active.entries());
        Set<Key> keys = new HashSet<>(baselineEntrySignatures.keySet());
        keys.addAll(currentSignatures.keySet());
        keys.addAll(activeSignatures.keySet());
        for (Key key : keys) {
            String baseline = baselineEntrySignatures.get(key);
            String current = currentSignatures.get(key);
            String external = activeSignatures.get(key);
            boolean localChanged = !Objects.equals(current, baseline);
            boolean externalChanged = !Objects.equals(external, baseline);
            if (localChanged && externalChanged && !Objects.equals(current, external)) {
                throw new IOException("Runtime Receipt Active Document Conflicts With Local Mutation");
            }
            if (localChanged) {
                if (entries.containsKey(key)) {
                    merged.put(key, entries.get(key));
                } else {
                    merged.remove(key);
                }
            }
        }
        entries = merged;
        generation = Math.max(generation, active.generation());
        recordBaseline(active);
        rebuildIndexes(false);
    }

    private static String semanticHash(Map<Key, Entry> values) {
        String document = CanonicalJson.canonicalize(documentValue(values, 0));
        return hex(sha256(document.getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<Key, String> entrySignatures(Map<Key, Entry> values) {
        Map<Key, String> result = new LinkedHashMap<>();
        values.forEach((key, value) -> result.put(key, value.canonical(key)));
        return Map.copyOf(result);
    }

    private static Map<String, Object> documentValue(Map<Key, Entry> entries, long generation) {
        List<Map<String, Object>> values = entries.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Comparator.comparing(DurableRuntimeReceiptStore::keyText)))
            .map(entry -> encodeEntry(entry.getKey(), entry.getValue()))
            .toList();
        return Map.of("entries", values, "generation", generation, "kind", KIND, "version", VERSION);
    }

    private static Map<String, Object> encodeEntry(Key key, Entry entry) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("key", encodeKey(key));
        value.put("inputHash", entry.inputHash.canonicalText());
        value.put("state", entry.state.name().toLowerCase(Locale.ROOT));
        if (entry.outcomeValue != null) {
            value.put("outcome", entry.outcomeValue.canonicalValue());
        }
        value.put("auditState", entry.auditState.name().toLowerCase(Locale.ROOT));
        if (entry.audit != null) {
            value.put("audit", encodeAudit(entry.audit));
        }
        if (entry.provenance != null) {
            value.put("provenance", entry.provenance.canonicalValue());
        }
        if (entry.failure != null && !entry.failure.isBlank()) {
            value.put("failure", entry.failure);
        }
        return value;
    }

    private static Map<String, Object> encodeKey(Key key) {
        return Map.of(
            "provider", key.provider().canonicalText(),
            "planFingerprint", key.planFingerprint().canonicalText(),
            "binding", key.binding().canonical(),
            "executionFingerprint", key.executionFingerprint().canonicalText(),
            "authority", key.authorityIdentity(),
            "idempotencyKey", key.idempotencyKey(),
            "principal", key.principalReference(),
            "idempotencyKind", key.idempotencyKind().name().toLowerCase(Locale.ROOT));
    }

    private static Map<String, Object> encodeAudit(RuntimeLeaseInput.AuditEvent event) {
        return Map.of(
            "leaseId", event.leaseId().toString(),
            "deliveryId", event.deliveryId().toString(),
            "authorityReference", event.authorityReference(),
            "bindingReference", event.bindingReference(),
            "idempotencyReference", event.idempotencyReference(),
            "status", event.status().name().toLowerCase(Locale.ROOT),
            "sensitive", event.sensitive(),
            "phase", event.phase());
    }

    private static LoadedDocument decodeDocument(Object raw, String hash) {
        Map<String, Object> document = object(raw, "runtime receipt document");
        requireFields(document, DOCUMENT_FIELDS, "runtime receipt document");
        if (!KIND.equals(text(document.get("kind"), "runtime receipt kind")) || integer(document.get("version"), "runtime receipt version") != VERSION) {
            throw new IllegalArgumentException("Unsupported runtime receipt document");
        }
        long generation = document.containsKey("generation")
            ? integer(document.get("generation"), "runtime receipt generation") : 0;
        if (generation < 0) {
            throw new IllegalArgumentException("Runtime receipt generation cannot be negative");
        }
        Object rawEntries = document.get("entries");
        if (!(rawEntries instanceof List<?> values)) {
            throw new IllegalArgumentException("Runtime receipt entries must be an array");
        }
        Map<Key, Entry> result = new LinkedHashMap<>();
        boolean recovered = false;
        Set<OperationKey> operations = new HashSet<>();
        for (Object rawEntry : values) {
            Map<String, Object> entryValue = object(rawEntry, "runtime receipt entry");
            requireFields(entryValue, ENTRY_FIELDS, "runtime receipt entry");
            requireField(entryValue, "key", "runtime receipt entry");
            requireField(entryValue, "inputHash", "runtime receipt entry");
            requireField(entryValue, "state", "runtime receipt entry");
            requireField(entryValue, "auditState", "runtime receipt entry");
            Key key = decodeKey(entryValue.get("key"));
            Entry entry = new Entry(new ContentHash(text(entryValue.get("inputHash"), "input hash")));
            entry.state = enumValue(entryValue.get("state"), State.values(), "receipt state");
            entry.auditState = enumValue(entryValue.get("auditState"), AuditState.values(), "audit state");
            if (entryValue.containsKey("outcome")) {
                if (entry.state != State.COMPLETED) {
                    throw new IllegalArgumentException("Reserved runtime receipt cannot contain an outcome");
                }
                entry.outcomeValue = RuntimeResult.fromCanonical(object(entryValue.get("outcome"), "runtime receipt outcome"));
                entry.outcome.complete(entry.outcomeValue);
            } else if (entry.state == State.RESERVED) {
                recovered = true;
                entry.outcomeValue = RuntimeResult.recoveredReservation(keyText(key));
                entry.state = State.COMPLETED;
                entry.outcome.complete(entry.outcomeValue);
            } else {
                throw new IllegalArgumentException("Completed runtime receipt has no outcome");
            }
            entry.provenance = entryValue.containsKey("provenance")
                ? decodeProvenance(entryValue.get("provenance")) : null;
            if (entryValue.containsKey("outcome") && entry.provenance == null) {
                throw new IllegalArgumentException("Completed runtime receipt has no provenance");
            }
            if (entry.provenance != null) {
                requireCompleteProvenance(entry.provenance, entry.inputHash);
            }
            validateProvenance(key, entry);
            if (entryValue.containsKey("audit")) {
                entry.audit = decodeAudit(entryValue.get("audit"), entry.provenance);
            }
            if (entry.auditState != AuditState.NONE && entry.audit == null) {
                throw new IllegalArgumentException("Runtime receipt audit state has no audit event");
            }
            if (entry.auditState == AuditState.NONE && entry.audit != null) {
                throw new IllegalArgumentException("Runtime receipt audit event has no audit state");
            }
            if (entry.auditState != AuditState.NONE && entry.provenance == null) {
                throw new IllegalArgumentException("Runtime receipt audit state has no provenance");
            }
            entry.failure = entryValue.containsKey("failure") ? text(entryValue.get("failure"), "receipt failure") : "";
            if (!operations.add(OperationKey.of(key))) {
                throw new IllegalArgumentException("Duplicate runtime receipt operation");
            }
            if (result.putIfAbsent(key, entry) != null) {
                throw new IllegalArgumentException("Duplicate runtime receipt key");
            }
        }
        return new LoadedDocument(result, generation, recovered, hash);
    }

    private static Key decodeKey(Object raw) {
        Map<String, Object> value = object(raw, "runtime receipt key");
        requireFields(value, KEY_FIELDS, "runtime receipt key");
        String[] binding = text(value.get("binding"), "binding").split("#", -1);
        if (binding.length != 2) {
            throw new IllegalArgumentException("Invalid runtime receipt binding");
        }
        return new Key(
            ContractRef.parseCanonicalText(text(value.get("provider"), "provider"), ProviderId::of),
            new ContentHash(text(value.get("planFingerprint"), "plan fingerprint")),
            new RuntimeBindingKey(
                ContractRef.parseCanonicalText(binding[0], CapabilityId::of),
                ContractRef.parseCanonicalText(binding[1], OperationId::of)),
            new ContentHash(text(value.get("executionFingerprint"), "execution fingerprint")),
            text(value.get("authority"), "authority"),
            text(value.get("idempotencyKey"), "idempotency key"),
            optionalText(value.get("principal"), "principal"),
            value.containsKey("idempotencyKind")
                ? enumValue(value.get("idempotencyKind"), RuntimeReceiptStore.IdempotencyKind.values(), "idempotency kind")
                : RuntimeReceiptStore.IdempotencyKind.OPERATION_KEY);
    }

    private static RuntimeLeaseInput.AuditEvent decodeAudit(Object raw, RuntimeExecutionProvenance provenance) {
        Map<String, Object> value = object(raw, "runtime audit event");
        requireFields(value, AUDIT_FIELDS, "runtime audit event");
        RuntimeResult.Status status = switch (text(value.get("status"), "audit status")) {
            case "success" -> RuntimeResult.Status.SUCCESS;
            case "failure" -> RuntimeResult.Status.FAILURE;
            case "cancelled" -> RuntimeResult.Status.CANCELLED;
            default -> throw new IllegalArgumentException("Unknown audit status");
        };
        return new RuntimeLeaseInput.AuditEvent(
            UUID.fromString(text(value.get("leaseId"), "audit lease")),
            text(value.get("authorityReference"), "audit authority"),
            text(value.get("bindingReference"), "audit binding"),
            text(value.get("idempotencyReference"), "audit idempotency"),
            status,
            booleanValue(value.get("sensitive"), "audit sensitive"),
            text(value.get("phase"), "audit phase"), provenance,
            value.containsKey("deliveryId")
                ? UUID.fromString(text(value.get("deliveryId"), "audit delivery")) : null);
    }

    private static void requireAuditProvenance(RuntimeLeaseInput.AuditEvent event,
                                               RuntimeExecutionProvenance provenance) {
        if (event != null && (event.provenance() == null || !event.provenance().equals(provenance))) {
            throw new IllegalArgumentException("Runtime Audit Provenance Does Not Match Execution Provenance");
        }
    }

    private static void validateProvenance(Key key, Entry entry) {
        RuntimeExecutionProvenance provenance = entry.provenance;
        if (provenance == null) {
            return;
        }
        if (!key.provider().equals(provenance.provider())
            || !key.planFingerprint().equals(provenance.planFingerprint())
            || !key.binding().equals(provenance.binding())
            || !key.executionFingerprint().equals(provenance.executionFingerprint())
            || !key.authorityIdentity().equals(provenance.authorityIdentity())
            || !key.idempotencyKey().equals(provenance.idempotencyKey())
            || (!key.principalReference().isEmpty() && !key.principalReference().equals(provenance.principal().canonical()))
            || (provenance.inputHash() != null && !entry.inputHash.equals(provenance.inputHash()))) {
            throw new IllegalArgumentException("Runtime receipt provenance does not match its key");
        }
    }

    private static void validateProvenance(Key key, Entry entry, RuntimeExecutionProvenance candidate) {
        Objects.requireNonNull(candidate, "Runtime Provenance Is Required");
        if (entry.provenance != null && !entry.provenance.equals(candidate)) {
            throw new IllegalStateException("Runtime Receipt Provenance Changed After Reservation");
        }
        validateProvenance(key, entry);
    }

    private static void requireCompleteProvenance(RuntimeExecutionProvenance provenance, ContentHash inputHash) {
        if (provenance.inputHash() == null || !provenance.inputHash().equals(inputHash)
            || provenance.contextHash() == null || provenance.leaseId() == null
            || provenance.invocationId() == null || provenance.deadlineMillis() < 0) {
            throw new IllegalArgumentException("Runtime Receipt Provenance Is Incomplete");
        }
    }

    private Map.Entry<Key, Entry> findEquivalent(Key key) {
        Key existing = operations.get(OperationKey.of(key));
        return existing == null ? null : Map.entry(existing, entries.get(existing));
    }

    private static RuntimeExecutionProvenance decodeProvenance(Object raw) {
        Map<String, Object> value = object(raw, "runtime execution provenance");
        Set<String> fields = Set.of("authority", "principal", "binding", "provider", "providerVersion",
            "runtimeGeneration", "runtimeManifestHash", "catalogGeneration", "catalogHash", "planFingerprint",
            "executionFingerprint", "idempotencyKey", "invocationId", "mutationId", "inputHash", "contextHash",
            "deadlineMillis", "leaseId", "sessionReference", "creatorPrincipal", "creatorSessionReference");
        requireFields(value, fields, "runtime execution provenance");
        String authority = text(value.get("authority"), "provenance authority");
        return new RuntimeExecutionProvenance(
            authority,
            decodePrincipal(value.get("principal"), authority),
            decodeBindingKey(value.get("binding")),
            decodeProvider(value.get("provider")),
            text(value.get("providerVersion"), "provenance provider version"),
            integer(value.get("runtimeGeneration"), "provenance runtime generation"),
            new ContentHash(text(value.get("runtimeManifestHash"), "provenance runtime manifest hash")),
            integer(value.get("catalogGeneration"), "provenance catalog generation"),
            value.containsKey("catalogHash")
                ? new ContentHash(text(value.get("catalogHash"), "provenance catalog hash")) : null,
            new ContentHash(text(value.get("planFingerprint"), "provenance plan fingerprint")),
            new ContentHash(text(value.get("executionFingerprint"), "provenance execution fingerprint")),
            text(value.get("idempotencyKey"), "provenance idempotency key"),
            value.containsKey("invocationId")
                ? CorrelationId.parseCanonicalText(text(value.get("invocationId"), "provenance invocation id"))
                : CorrelationId.deterministic("legacy-runtime-invocation:" + text(value.get("idempotencyKey"), "provenance idempotency key")),
            value.containsKey("mutationId") ? text(value.get("mutationId"), "provenance mutation id") : null,
            value.containsKey("inputHash") ? new ContentHash(text(value.get("inputHash"), "provenance input hash")) : null,
            value.containsKey("contextHash")
                ? new ContentHash(text(value.get("contextHash"), "provenance context hash"))
                : ContentHash.of(CanonicalJson.sha256("runtime-context", Map.of())),
            value.containsKey("deadlineMillis")
                ? integer(value.get("deadlineMillis"), "provenance deadline") : RuntimeExecutionContext.NO_DEADLINE,
            value.containsKey("leaseId") ? UUID.fromString(text(value.get("leaseId"), "provenance lease id")) : null,
            value.containsKey("sessionReference") ? text(value.get("sessionReference"), "provenance session reference") : null,
            value.containsKey("creatorPrincipal") ? text(value.get("creatorPrincipal"), "provenance creator principal") : null,
            value.containsKey("creatorSessionReference")
                ? text(value.get("creatorSessionReference"), "provenance creator session reference") : null);
    }

    private static RuntimePrincipal decodePrincipal(Object raw, String authority) {
        Map<String, Object> value = object(raw, "runtime provenance principal");
        requireFields(value, Set.of("kind", "identity"), "runtime provenance principal");
        String kind = text(value.get("kind"), "provenance principal kind");
        if (!kind.equals(kind.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Provenance principal kind is not canonical");
        }
        RuntimePrincipal.Kind selected;
        try {
            selected = RuntimePrincipal.Kind.valueOf(kind.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Unknown provenance principal kind", exception);
        }
        String identity = text(value.get("identity"), "provenance principal identity");
        UUID token = UUID.nameUUIDFromBytes((authority + ":" + kind + ":" + identity)
            .getBytes(StandardCharsets.UTF_8));
        return new RuntimePrincipal(selected, identity, token, authority);
    }

    private static RuntimeBindingKey decodeBindingKey(Object raw) {
        Map<String, Object> value = object(raw, "runtime provenance binding");
        requireFields(value, Set.of("capability", "operation"), "runtime provenance binding");
        return new RuntimeBindingKey(
            decodeReference(value.get("capability"), "provenance capability", CapabilityId::of),
            decodeReference(value.get("operation"), "provenance operation", OperationId::of));
    }

    private static ContractRef<ProviderId> decodeProvider(Object raw) {
        return decodeReference(raw, "provenance provider", ProviderId::of);
    }

    private static <T extends LocalId> ContractRef<T> decodeReference(
        Object raw, String label, Function<String, T> factory) {
        Map<String, Object> value = object(raw, label);
        requireFields(value, Set.of("ownerId", "localId"), label);
        return ContractRef.of(
            OwnerId.of(text(value.get("ownerId"), label + " owner")),
            factory.apply(text(value.get("localId"), label + " id")));
    }

    private static String keyText(Key key) {
        return key.provider().canonicalText() + "|" + key.planFingerprint().canonicalText() + "|"
            + key.binding().canonical() + "|" + key.executionFingerprint().canonicalText() + "|"
            + key.authorityIdentity() + "|" + key.idempotencyKey() + "|" + key.principalReference()
            + "|" + key.idempotencyKind().name();
    }

    private static long nextGeneration(long current) {
        if (current == Long.MAX_VALUE) {
            throw new IllegalStateException("Runtime Receipt Generation Exhausted");
        }
        return current + 1;
    }

    private static boolean isAtomicTempSibling(Path parent, String targetName, Path candidate) {
        Path normalizedParent = parent.toAbsolutePath().normalize();
        Path normalizedCandidate = candidate.toAbsolutePath().normalize();
        return normalizedCandidate.getParent() != null
            && normalizedCandidate.getParent().equals(normalizedParent)
            && isAtomicTempName(normalizedCandidate.getFileName().toString(), targetName);
    }

    private static void writeAtomic(Path target, byte[] bytes, boolean replaceExisting) throws IOException {
        Path normalizedTarget = MigrationPaths.requirePath(target, "receipt file");
        byte[] content = Objects.requireNonNull(bytes, "bytes");
        requireDocumentSize(content.length, "Runtime Receipt Document");
        Path parent = normalizedTarget.getParent();
        if (parent == null) {
            throw new IOException("Runtime Receipt File Has No Parent");
        }
        ensureParent(normalizedTarget);
        if (Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            requireRegularFile(normalizedTarget, "Runtime Receipt File");
            if (!replaceExisting) {
                throw new FileAlreadyExistsException(normalizedTarget.toString());
            }
        } else if (!Files.notExists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Runtime Receipt File Could Not Be Inspected: " + normalizedTarget);
        }
        Path temporary = createAtomicTemp(parent, normalizedTarget.getFileName().toString(), content);
        try {
            verifyBytes(temporary, content, "Runtime Receipt Atomic Temp");
            if (replaceExisting) {
                Files.move(temporary, normalizedTarget, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(temporary, normalizedTarget, StandardCopyOption.ATOMIC_MOVE);
            }
            requireRegularFile(normalizedTarget, "Runtime Receipt File");
            verifyBytes(normalizedTarget, content, "Runtime Receipt File");
            StorageSafety.forceDirectory(parent);
        } catch (IOException | RuntimeException exception) {
            throw new IOException("Runtime Receipt Atomic Publication Failed: " + normalizedTarget, exception);
        }
    }

    private static Path createAtomicTemp(Path parent, String targetName, byte[] content) throws IOException {
        Path normalizedParent = requireDirectory(parent, "Runtime Receipt Parent");
        requireDocumentSize(content.length, "Runtime Receipt Atomic Temp");
        for (int attempt = 0; attempt < 128; attempt++) {
            Path temporary = normalizedParent.resolve(targetName + "-" + UUID.randomUUID() + ATOMIC_TEMP_SUFFIX)
                .toAbsolutePath().normalize();
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    int before = buffer.position();
                    int written = channel.write(buffer);
                    if (written <= 0 || buffer.position() == before) {
                        throw new IOException("Runtime Receipt Atomic Temp Write Made No Progress");
                    }
                }
                channel.force(true);
            } catch (FileAlreadyExistsException collision) {
                continue;
            }
            requireAtomicTempFile(temporary);
            return temporary;
        }
        throw new IOException("Unable To Reserve A Runtime Receipt Atomic Temp");
    }

    private static FileLockHandle acquireFileLock(Path target) throws IOException {
        Path normalizedTarget = MigrationPaths.requirePath(target, "receipt file");
        Path parent = normalizedTarget.getParent();
        if (parent == null) {
            throw new IOException("Runtime Receipt File Has No Parent");
        }
        ensureParent(normalizedTarget);
        String name = normalizedTarget.getFileName().toString();
        Path lockPath = parent.resolve(lockFileName(name)).toAbsolutePath().normalize();
        if (!lockPath.getParent().equals(parent)
            || lockPath.equals(parent)) {
            throw new IOException("Runtime Receipt Lock File Escaped Its Parent");
        }
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            requireRegularFile(lockPath, "Runtime Receipt Lock File");
        } else if (!Files.notExists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Runtime Receipt Lock File Could Not Be Inspected: " + lockPath);
        }
        ReentrantLock processLock = PROCESS_LOCKS.computeIfAbsent(lockPath, ignored -> new ReentrantLock());
        long deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS;
        try {
            if (!processLock.tryLock(DRAIN_TIMEOUT_NANOS, TimeUnit.NANOSECONDS)) {
                throw new IOException("Runtime Receipt Lock Timed Out");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Runtime Receipt Lock Was Interrupted", exception);
        }
        FileChannel channel = null;
        try {
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
            FileLock lock;
            while ((lock = channel.tryLock()) == null) {
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Runtime Receipt File Lock Timed Out");
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Runtime Receipt File Lock Was Interrupted", exception);
                }
            }
            return new FileLockHandle(processLock, channel, lock);
        } catch (IOException | RuntimeException exception) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    exception.addSuppressed(closeFailure);
                }
            }
            processLock.unlock();
            throw exception;
        }
    }

    private static String lockFileName(String targetName) {
        return targetName + LOCK_SUFFIX;
    }

    private static boolean recoverAtomicTemps(Path root, String targetName) throws IOException {
        Path normalizedRoot = requireDirectory(root, "Runtime Receipt Root");
        Path target = normalizedRoot.resolve(targetName).toAbsolutePath().normalize();
        if (!target.getParent().equals(normalizedRoot)) {
            throw new IOException("Runtime Receipt Target Escaped Its Root");
        }
        List<Path> temporaryFiles = new ArrayList<>();
        try (var children = Files.list(normalizedRoot)) {
            for (Path child : children.toList()) {
                String name = child.getFileName().toString();
                if (name.equals(targetName)) {
                    requireRegularFile(child, "Runtime Receipt File");
                } else if (name.equals(lockFileName(targetName))) {
                    requireRegularFile(child, "Runtime Receipt Lock File");
                } else if (name.equals(QUARANTINE_CONTAINER)) {
                    continue;
                } else if (isAtomicTempName(name, targetName)) {
                    requireAtomicTempFile(child);
                    temporaryFiles.add(child);
                } else if (name.startsWith(targetName)) {
                    throw new IOException("Runtime Receipt Root Contains An Unknown Target Entry: " + child);
                } else {
                    continue;
                }
            }
        }
        validateQuarantine(normalizedRoot, targetName);
        if (temporaryFiles.isEmpty()) {
            return false;
        }
        List<Candidate> candidates = new ArrayList<>();
        for (Path temporary : temporaryFiles) {
            requireAtomicTempFile(temporary);
            byte[] bytes = readBytesCapped(temporary, "Runtime Receipt Atomic Temp");
            LoadedDocument document = readDocument(temporary);
            verifyBytes(temporary, bytes, "Runtime Receipt Atomic Temp");
            if (!document.documentHash().equals(hex(sha256(bytes)))) {
                throw new IOException("Runtime Receipt Atomic Temp Checksum Changed: " + temporary);
            }
            candidates.add(new Candidate(temporary, document, bytes, semanticHash(document.entries())));
        }
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            promoteAbsentTarget(normalizedRoot, target, targetName, candidates);
            return true;
        }
        LoadedDocument targetDocument = readDocument(target);
        List<Candidate> newer = candidates.stream()
            .filter(candidate -> candidate.document().generation() > targetDocument.generation())
            .toList();
        String targetHash = semanticHash(targetDocument.entries());
        List<Candidate> conflicting = candidates.stream()
            .filter(candidate -> candidate.document().generation() == targetDocument.generation()
                && !candidate.contentHash().equals(targetHash))
            .toList();
        if (!conflicting.isEmpty()) {
            throw new IOException("Runtime Receipt Atomic Temps Conflict With The Active Generation");
        }
        if (newer.isEmpty()) {
            quarantineCandidates(normalizedRoot, targetName, candidates);
            return false;
        }
        Candidate selected = selectUnambiguousNewer(newer);
        List<Candidate> evidence = candidates.stream()
            .filter(candidate -> candidate != selected)
            .toList();
        validateQuarantineDestinations(normalizedRoot, targetName, evidence);
        promoteCandidate(selected, target, true);
        quarantineCandidates(normalizedRoot, targetName, evidence);
        return true;
    }

    private static void promoteAbsentTarget(Path root, Path target, String targetName,
                                             List<Candidate> candidates) throws IOException {
        Set<String> contentHashes = candidates.stream().map(Candidate::contentHash).collect(Collectors.toSet());
        if (contentHashes.size() != 1) {
            throw new IOException("Runtime Receipt Atomic Temps Contain Conflicting Crash Candidates");
        }
        Candidate selected = candidates.stream()
            .max(Comparator.comparingLong((Candidate candidate) -> candidate.document().generation())
                .thenComparing(candidate -> candidate.path().getFileName().toString()))
            .orElseThrow(() -> new IOException("Runtime Receipt Crash Candidate Is Missing"));
        List<Candidate> evidence = candidates.stream()
            .filter(candidate -> candidate != selected)
            .toList();
        validateQuarantineDestinations(root, targetName, evidence);
        promoteCandidate(selected, target, false);
        quarantineCandidates(root, targetName, evidence);
    }

    private static Candidate selectUnambiguousNewer(List<Candidate> candidates) throws IOException {
        Set<String> contentHashes = candidates.stream().map(Candidate::contentHash).collect(Collectors.toSet());
        if (contentHashes.size() != 1) {
            throw new IOException("Runtime Receipt Atomic Temps Contain Multiple Newer Candidates");
        }
        return candidates.stream()
            .max(Comparator.comparingLong((Candidate candidate) -> candidate.document().generation())
                .thenComparing(candidate -> candidate.path().getFileName().toString()))
            .orElseThrow(() -> new IOException("Runtime Receipt Newer Candidate Is Missing"));
    }

    private static void promoteCandidate(Candidate candidate, Path target, boolean replaceExisting) throws IOException {
        requireAtomicTempFile(candidate.path());
        verifyBytes(candidate.path(), candidate.bytes(), "Runtime Receipt Atomic Temp");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            requireRegularFile(target, "Runtime Receipt File");
            if (!replaceExisting) {
                throw new FileAlreadyExistsException(target.toString());
            }
        } else if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Runtime Receipt File Could Not Be Inspected: " + target);
        }
        try {
            if (replaceExisting) {
                Files.move(candidate.path(), target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(candidate.path(), target, StandardCopyOption.ATOMIC_MOVE);
            }
            requireRegularFile(target, "Runtime Receipt File");
            verifyBytes(target, candidate.bytes(), "Runtime Receipt Recovered File");
            StorageSafety.forceDirectory(target.getParent());
        } catch (IOException | RuntimeException exception) {
            throw new IOException("Runtime Receipt Atomic Recovery Publication Failed: " + target, exception);
        }
    }

    private static void validateQuarantineDestinations(Path root, String targetName,
                                                        List<Candidate> candidates) throws IOException {
        if (candidates.isEmpty()) {
            return;
        }
        Path container = root.resolve(QUARANTINE_CONTAINER).toAbsolutePath().normalize();
        if (Files.notExists(container, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(container);
        }
        requireDirectory(container, "Runtime Receipt Quarantine Container");
        Path quarantine = root.resolve(QUARANTINE_DIRECTORY).toAbsolutePath().normalize();
        if (Files.notExists(quarantine, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(quarantine);
        }
        requireDirectory(quarantine, "Runtime Receipt Quarantine");
        for (Candidate candidate : candidates) {
            Path source = candidate.path();
            Path destination = quarantine.resolve(source.getFileName().toString()).toAbsolutePath().normalize();
            if (!destination.getParent().equals(quarantine)
                || Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Runtime Receipt Quarantine Target Collides: " + destination);
            }
        }
    }

    private static void quarantineCandidates(Path root, String targetName,
                                             List<Candidate> candidates) throws IOException {
        if (candidates.isEmpty()) {
            return;
        }
        validateQuarantineDestinations(root, targetName, candidates);
        Path container = root.resolve(QUARANTINE_CONTAINER).toAbsolutePath().normalize();
        Path quarantine = root.resolve(QUARANTINE_DIRECTORY).toAbsolutePath().normalize();
        List<Candidate> ordered = candidates.stream()
            .sorted(Comparator.comparing(candidate -> candidate.path().getFileName().toString()))
            .toList();
        for (Candidate candidate : ordered) {
            requireAtomicTempFile(candidate.path());
            Path destination = quarantine.resolve(candidate.path().getFileName().toString())
                .toAbsolutePath().normalize();
            Files.move(candidate.path(), destination, StandardCopyOption.ATOMIC_MOVE);
            requireAtomicTempFile(destination);
            verifyBytes(destination, candidate.bytes(), "Runtime Receipt Quarantine Evidence");
        }
        StorageSafety.forceDirectory(quarantine);
        StorageSafety.forceDirectory(container);
        StorageSafety.forceDirectory(root);
        validateQuarantine(root, targetName);
    }

    private static void validateQuarantine(Path root, String targetName) throws IOException {
        Path container = root.resolve(QUARANTINE_CONTAINER).toAbsolutePath().normalize();
        if (Files.notExists(container, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        requireDirectory(container, "Runtime Receipt Quarantine Container");
        Path quarantine = root.resolve(QUARANTINE_DIRECTORY).toAbsolutePath().normalize();
        if (Files.notExists(quarantine, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        requireDirectory(quarantine, "Runtime Receipt Quarantine");
        try (var entries = Files.list(quarantine)) {
            for (Path child : entries.toList()) {
                if (!isAtomicTempName(child.getFileName().toString(), targetName)) {
                    throw new IOException("Runtime Receipt Quarantine Contains An Unknown Entry: " + child);
                }
                requireAtomicTempFile(child);
            }
        }
    }

    private static void requireAtomicTempFile(Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Runtime Receipt Atomic Temp Must Be A Regular Non-Symbolic-Link File: " + file);
        }
    }

    private static boolean isAtomicTempName(String name, String targetName) {
        if (name == null || !name.startsWith(targetName) || !name.endsWith(ATOMIC_TEMP_SUFFIX)) {
            return false;
        }
        String token = name.substring(targetName.length(), name.length() - ATOMIC_TEMP_SUFFIX.length());
        return isSafeGeneratedToken(token);
    }

    private static boolean isSafeGeneratedToken(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (!(character >= '0' && character <= '9') && !(character >= 'a' && character <= 'z')
                && !(character >= 'A' && character <= 'Z') && character != '_' && character != '-') {
                return false;
            }
        }
        return true;
    }

    private static void requireRegularFile(Path file, String label) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(label + " Must Be A Regular Non-Symbolic-Link File: " + file);
        }
    }

    private static void verifyBytes(Path file, byte[] expected, String label) throws IOException {
        byte[] actual = readBytesCapped(file, label);
        if (!Arrays.equals(actual, expected)) {
            throw new IOException(label + " Content Verification Failed: " + file);
        }
    }

    private static byte[] readBytesCapped(Path file, String label) throws IOException {
        long size = Files.size(file);
        if (size > MAX_DOCUMENT_BYTES) {
            throw new IOException(label + " Exceeds The Maximum Supported Size: " + file);
        }
        byte[] bytes = new byte[(int) size];
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            if (input.readNBytes(bytes, 0, bytes.length) != bytes.length || input.read() != -1) {
                throw new IOException(label + " Changed During Read: " + file);
            }
        }
        return bytes;
    }

    private static void requireDocumentSize(long size, String label) throws IOException {
        if (size > MAX_DOCUMENT_BYTES) {
            throw new IOException(label + " Exceeds The Maximum Supported Size");
        }
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 Is Unavailable", exception);
        }
    }

    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }

    private static void ensureParent(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent == null) {
            throw new IOException("Runtime Receipt File Has No Parent");
        }
        Files.createDirectories(parent);
        if (Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Runtime Receipt Parent Must Be A Non-Symbolic-Link Directory");
        }
    }

    private static void requireExisting(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Runtime Receipt File Is Missing: " + file);
        }
    }

    private static Path requireDirectory(Path path, String label) throws IOException {
        Path normalized = MigrationPaths.requirePath(path, label);
        if (Files.isSymbolicLink(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(label + " Must Be A Non-Symbolic-Link Directory");
        }
        return normalized;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object raw, String label) {
        if (!(raw instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException(label + " must be an object");
        }
        for (Object key : source.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException(label + " keys must be strings");
            }
        }
        return (Map<String, Object>) source;
    }

    private static void requireFields(Map<String, Object> value, Set<String> known, String label) {
        if (!known.containsAll(value.keySet())) {
            throw new IllegalArgumentException(label + " contains unknown fields");
        }
    }

    private static void requireField(Map<String, Object> value, String field, String label) {
        if (!value.containsKey(field) || value.get(field) == null) {
            throw new IllegalArgumentException(label + " is missing " + field);
        }
    }

    private static String text(Object raw, String label) {
        if (!(raw instanceof String value) || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(label + " must be canonical text");
        }
        return value;
    }

    private static String optionalText(Object raw, String label) {
        if (!(raw instanceof String value) || !value.equals(value.strip())) {
            throw new IllegalArgumentException(label + " must be canonical text");
        }
        return value;
    }

    private static boolean booleanValue(Object raw, String label) {
        if (!(raw instanceof Boolean value)) {
            throw new IllegalArgumentException(label + " must be boolean");
        }
        return value;
    }

    private static long integer(Object raw, String label) {
        if (raw instanceof Number number) {
            try {
                return number instanceof BigDecimal decimal ? decimal.longValueExact() : new BigDecimal(number.toString()).longValueExact();
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException(label + " must be an integer", exception);
            }
        }
        throw new IllegalArgumentException(label + " must be an integer");
    }

    private static <E extends Enum<E>> E enumValue(Object raw, E[] values, String label) {
        String value = text(raw, label);
        for (E candidate : values) {
            if (candidate.name().toLowerCase(Locale.ROOT).equals(value)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("Unknown " + label + ": " + value);
    }

    private static String reason(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private enum State {
        RESERVED,
        COMPLETED
    }

    private enum AuditState {
        NONE,
        PENDING,
        RECORDED
    }

    private record LoadedDocument(Map<Key, Entry> entries, long generation, boolean recovered, String documentHash) {
    }

    private record Candidate(Path path, LoadedDocument document, byte[] bytes, String contentHash) {
    }

    private static final class FileLockHandle implements AutoCloseable {
        private final ReentrantLock processLock;
        private final FileChannel channel;
        private final FileLock lock;

        private FileLockHandle(ReentrantLock processLock, FileChannel channel, FileLock lock) {
            this.processLock = processLock;
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            try {
                if (lock.isValid()) {
                    lock.release();
                }
            } catch (IOException exception) {
                failure = exception;
            }
            try {
                channel.close();
            } catch (IOException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            } finally {
                processLock.unlock();
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private record Delivery(Key key, RuntimeLeaseInput.AuditEvent event) {
    }

    private record DeadlineKey(String authority, String principal, CorrelationId invocation) {
    }

    private record OrderKey(String text, Key key) implements Comparable<OrderKey> {
        @Override
        public int compareTo(OrderKey other) {
            int order = text.compareTo(other.text);
            if (order != 0 || key.equals(other.key)) {
                return order;
            }
            return CanonicalJson.canonicalize(encodeKey(key)).compareTo(CanonicalJson.canonicalize(encodeKey(other.key)));
        }
    }

    private record OperationKey(IdempotencyKind kind, String authority, String idempotency,
                                ContractRef<ProviderId> provider, ContentHash plan, RuntimeBindingKey binding,
                                ContentHash execution) {
        private static OperationKey of(Key key) {
            boolean mutation = key.idempotencyKind() == IdempotencyKind.MUTATION_ID;
            return new OperationKey(key.idempotencyKind(), key.authorityIdentity(), key.idempotencyKey(),
                mutation ? null : key.provider(), mutation ? null : key.planFingerprint(),
                mutation ? null : key.binding(), mutation ? null : key.executionFingerprint());
        }
    }

    private static final class Entry {
        private final ContentHash inputHash;
        private final CompletableFuture<RuntimeResult> outcome = new CompletableFuture<>();
        private RuntimeResult outcomeValue;
        private State state = State.RESERVED;
        private AuditState auditState = AuditState.NONE;
        private RuntimeLeaseInput.AuditEvent audit;
        private RuntimeExecutionProvenance provenance;
        private String failure = "";
        private String canonical;
        private String recoveredCanonical;
        private OrderKey order;

        private Entry(ContentHash inputHash) {
            this.inputHash = Objects.requireNonNull(inputHash, "Input Hash Is Required");
        }

        private RuntimeResult outcome() {
            return outcomeValue;
        }

        private OrderKey order(Key key) {
            if (order == null) {
                order = new OrderKey(keyText(key), key);
            }
            return order;
        }

        private String canonical(Key key) {
            if (canonical == null) {
                canonical = CanonicalJson.canonicalize(encodeEntry(key, this));
            }
            return canonical;
        }

        private String recoveredCanonical(Key key) {
            if (recoveredCanonical == null) {
                if (state == State.RESERVED) {
                    Map<String, Object> value = encodeEntry(key, this);
                    value.put("state", "completed");
                    value.put("outcome", RuntimeResult.recoveredReservation(keyText(key)).canonicalValue());
                    recoveredCanonical = CanonicalJson.canonicalize(value);
                } else {
                    recoveredCanonical = canonical(key);
                }
            }
            return recoveredCanonical;
        }
    }

    private final class InvocationPermit implements RuntimeReceiptStore.InvocationLease {
        private final AtomicBoolean closed = new AtomicBoolean();

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            releaseInvocationLease();
        }
    }
}
