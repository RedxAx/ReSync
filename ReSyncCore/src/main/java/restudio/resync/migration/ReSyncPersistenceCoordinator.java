package restudio.resync.migration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class ReSyncPersistenceCoordinator {
    private final Path dataRoot;
    private final boolean freshInstall;
    private final MigrationFence fence = new MigrationFence();
    private final PersistenceParticipantRegistry participants;
    private final AuthorityEpochStore authorityEpochStore;
    private final Map<String, EphemeralLifecycleParticipant> ephemeral = new LinkedHashMap<>();
    private volatile boolean sealed;
    private boolean startupComplete;
    private volatile long generation = 1L;
    private volatile long authorityEpoch;
    private long preparationGeneration;
    private ReadinessProof proof;
    private volatile PersistenceReadinessCertificate certificate;
    private DerivedStartupContext preparation;

    public ReSyncPersistenceCoordinator(Path dataRoot, boolean freshInstall) throws IOException {
        this.dataRoot = MigrationPaths.requirePath(dataRoot, "dataRoot");
        Files.createDirectories(this.dataRoot);
        this.freshInstall = freshInstall;
        participants = new PersistenceParticipantRegistry(this.dataRoot);
        authorityEpochStore = new AuthorityEpochStore(this.dataRoot);
    }

    public synchronized void register(PersistenceParticipant participant) { registerAll(List.of(participant)); }

    public synchronized void registerAll(Collection<? extends PersistenceParticipant> candidates) {
        requireOpen();
        if (sealed) throw new IllegalStateException("Persistence Registration Is Sealed");
        participants.registerAll(candidates);
        invalidateReadinessCertificate();
    }

    public synchronized void registerExternalInputs(Collection<PersistenceExternalInput.Input> inputs) {
        requireOpen();
        participants.registerExternalInputs(inputs);
        invalidateReadinessCertificate();
    }

    public synchronized void registerEphemeral(EphemeralLifecycleParticipant participant) {
        requireOpen();
        String owner = MigrationCanonical.requireText(participant.owner(), "ephemeral participant owner");
        if (ephemeral.putIfAbsent(owner, participant) != null) throw new IllegalArgumentException("Ephemeral Participant Is Already Registered: " + owner);
        invalidateReadinessCertificate();
    }

    public synchronized Collection<EphemeralLifecycleParticipant> ephemeralParticipants() { return List.copyOf(ephemeral.values()); }

    public synchronized void seal() throws IOException {
        seal(Set.of());
    }

    private void seal(Set<String> deferred) throws IOException {
        requireOpen();
        if (sealed) return;
        invalidateReadinessCertificate();
        try (MigrationFence.MigrationLease lease = fence.acquireMigration()) {
            participants.flushAll(deferred);
            participants.quiesceAll();
            participants.rebindAll(dataRoot);
            for (PersistenceParticipant participant : participants.lifecycleParticipants()) {
                if (participant.classification() != PersistenceParticipantClassification.DERIVED_CACHE && !deferred.contains(participant.owner())) participant.healthCheck();
            }
            participants.resumeAll(deferred);
            authorityEpoch = authorityEpochStore.bind(dataRoot);
            sealed = true;
        }
    }

    public synchronized ReadinessProof seal(PersistenceRootReadiness readiness) throws IOException {
        Objects.requireNonNull(readiness, "readiness");
        Set<String> deferred = deferredOwners(readiness);
        derivedScope(deferred);
        seal(deferred);
        return validateRestoreReadiness(readiness).orElseThrow(() -> new MigrationException("Persistence Readiness Is Incomplete"));
    }

    public Path dataRoot() { return dataRoot; }
    public Path activeDataRoot() throws IOException { return dataRoot; }
    public synchronized Path prepareActiveRoot() throws IOException { requireOpen(); authorityEpoch = authorityEpochStore.bind(dataRoot); return dataRoot; }
    public boolean freshBootstrap() { return freshInstall; }
    public synchronized boolean freshDerivedRepairAuthorized() { return freshInstall && !startupComplete && sealed && !shutdownStarted(); }
    public AuthorityEpochStore authorityEpochStore() { return authorityEpochStore; }
    public MigrationFence fence() { return fence; }
    public PersistenceParticipantRegistry participants() { return participants; }
    public Collection<PersistenceParticipant> registeredParticipants() { return participants.participants(); }
    public void requireRegisteredParticipant(PersistenceParticipant participant) { participants.requireRegisteredParticipant(participant); }
    public synchronized boolean sealed() { return sealed; }
    public synchronized long readinessGeneration() { return generation; }

    public long authorityEpoch() throws IOException {
        long current = authorityEpoch;
        if (current < 1L) throw new IllegalStateException("Authority Epoch Is Not Bound");
        return current;
    }

    public synchronized long invalidateReadinessCertificate() {
        certificate = null;
        proof = null;
        generation = Math.addExact(generation, 1L);
        return generation;
    }

    public synchronized Optional<ReadinessProof> validateRestoreReadiness(PersistenceRootReadiness readiness) {
        Objects.requireNonNull(readiness, "readiness");
        if (!sealed || shutdownStarted() || !readiness.complete()) return Optional.empty();
        if (proof != null && proof.readiness() == readiness && valid(proof)) return Optional.of(proof);
        Map<String, PersistenceParticipant> registered = new LinkedHashMap<>();
        for (PersistenceParticipant participant : participants.participants()) registered.put(participant.owner(), participant);
        for (PersistenceRootReadiness.Owner owner : readiness.owners()) {
            PersistenceParticipant participant = registered.remove(owner.owner());
            if (participant == null) {
                if (owner.state() == PersistenceRootReadiness.State.REGISTERED) return Optional.empty();
                continue;
            }
            if (!owner.root().equals(participant.root().toAbsolutePath().normalize()) || owner.classification() != participant.classification()) return Optional.empty();
            if (owner.state() != PersistenceRootReadiness.State.REGISTERED && participant.classification() != PersistenceParticipantClassification.DERIVED_CACHE) return Optional.empty();
        }
        if (!registered.isEmpty()) return Optional.empty();
        Set<String> deferred = deferredOwners(readiness);
        try {
            for (PersistenceParticipant participant : participants.lifecycleParticipants()) {
                if (!deferred.contains(participant.owner())) participant.readinessCheck();
            }
        } catch (IOException | RuntimeException failure) {
            invalidateReadinessCertificate();
            return Optional.empty();
        }
        certificate = null;
        proof = new ReadinessProof(generation, authorityEpoch, dataRoot, readiness, participants.rebindStatus(), ephemeralHealth(), 0L);
        return Optional.of(proof);
    }

    public synchronized Optional<ReadinessProof> currentValidatedReadinessProof(PersistenceRootReadiness readiness) {
        return proof != null && proof.readiness() == readiness && valid(proof) ? Optional.of(proof) : Optional.empty();
    }

    private boolean valid(ReadinessProof candidate) {
        return candidate != null && sealed && !shutdownStarted() && candidate.generation() == generation && candidate.readiness().complete();
    }

    public synchronized Optional<PersistenceReadinessCertificate> publishReadinessCertificate(ReadinessProof candidate) {
        if (candidate != proof || !valid(candidate) || pendingDerived(candidate.readiness())) return Optional.empty();
        if (certificate == null) certificate = new PersistenceReadinessCertificate(candidate.generation(), candidate.topologyEpoch(), candidate.authorityEpoch(),
            dataRoot, candidate.readiness(), candidate.rebind(), candidate.derivationGeneration(), candidate.ephemeralLifecycles());
        return Optional.of(certificate);
    }

    public synchronized Optional<PersistenceReadinessCertificate> publishReadinessCertificate(PersistenceRootReadiness readiness, long validationGeneration) throws IOException {
        return validationGeneration == generation ? validateRestoreReadiness(readiness).flatMap(this::publishReadinessCertificate) : Optional.empty();
    }

    public synchronized Optional<PersistenceReadinessCertificate> currentReadinessCertificate() {
        return certificate != null && sealed && !shutdownStarted() && certificate.generation() == generation ? Optional.of(certificate) : Optional.empty();
    }

    public synchronized Optional<PersistenceReadinessCertificate> currentReadinessCertificate(PersistenceRootReadiness readiness) {
        return currentReadinessCertificate().filter(value -> value.readiness() == readiness);
    }

    public synchronized Optional<PersistenceReadinessCertificate> readinessCertificate() { return currentReadinessCertificate(); }
    public synchronized boolean restoreReady() {
        if (!valid(proof) || pendingDerived(proof.readiness())) return false;
        invalidateReadinessCertificate();
        try {
            participants.readinessCheckAll();
            return true;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    public synchronized void completeStartupActivation() {
        requireSealed();
        startupComplete = true;
    }

    public synchronized ReadinessProof completeStartupActivation(PersistenceRootReadiness readiness) {
        ReadinessProof current = validateRestoreReadiness(readiness).orElseThrow(() -> new IllegalStateException("Persistence Readiness Is Incomplete"));
        startupComplete = true;
        return current;
    }

    public synchronized ReadinessProof deriveStartupReadiness(ReadinessProof current, Collection<String> owners) {
        requireProof(current);
        Set<String> scope = derivedScope(owners);
        if (scope.isEmpty()) return current;
        try {
            for (PersistenceParticipant participant : participants.lifecycleParticipants()) {
                if (scope.contains(participant.owner())) participant.readinessCheck();
            }
        } catch (IOException | RuntimeException failure) {
            invalidateReadinessCertificate();
            throw new IllegalStateException("Derived Participant Is Unavailable", failure);
        }
        List<PersistenceRootReadiness.Owner> updated = current.readiness().owners().stream().map(owner -> scope.contains(owner.owner())
            ? PersistenceRootReadiness.Owner.registered(owner.owner(), owner.root(), owner.required(), owner.classification()) : owner).toList();
        PersistenceRootReadiness readiness = new PersistenceRootReadiness(updated, current.readiness().uncoveredWriters(), current.readiness().externalInputs());
        certificate = null;
        proof = new ReadinessProof(generation, authorityEpoch, dataRoot, readiness, participants.rebindStatus(), current.ephemeralLifecycles(), current.derivationGeneration() + 1L);
        return proof;
    }

    public ReadinessProof completeStartupActivation(ReadinessProof current, Collection<String> owners) {
        return completeStartupActivation(current, owners, context -> {});
    }

    public ReadinessProof completeStartupActivation(ReadinessProof current, Collection<String> owners, DerivedStartupPreparation callback) {
        Objects.requireNonNull(callback, "preparation");
        try (MigrationFence.MigrationLease lease = fence.acquireMigration()) {
            DerivedStartupContext context;
            synchronized (this) {
                requireProof(current);
                if (preparation != null) throw new IllegalStateException("Derived Startup Preparation Is Already Active");
                Set<String> scope = derivedScope(owners);
                if (scope.isEmpty()) {
                    if (!pendingDerived(current.readiness())) startupComplete = true;
                    return current;
                }
                for (String owner : scope) {
                    PersistenceRootReadiness.Owner state = current.readiness().owner(owner);
                    if (state == null || state.state() != PersistenceRootReadiness.State.UNAVAILABLE) {
                        throw new IllegalStateException("Derived Owner Does Not Require Startup Preparation: " + owner);
                    }
                }
                context = new DerivedStartupContext(current, scope, ++preparationGeneration);
                preparation = context;
            }
            List<PersistenceParticipant> selected = participants.lifecycleParticipants().stream().filter(participant -> context.owners.contains(participant.owner())).toList();
            try {
                for (int i = selected.size() - 1; i >= 0; i--) selected.get(i).quiesce();
                callback.prepare(context);
                synchronized (this) {
                    context.verify();
                    for (PersistenceParticipant participant : selected) participant.resume();
                    ReadinessProof result = deriveStartupReadiness(current, context.owners);
                    startupComplete = !pendingDerived(result.readiness());
                    return result;
                }
            } catch (IOException | RuntimeException failure) {
                synchronized (this) { invalidateReadinessCertificate(); }
                for (int i = selected.size() - 1; i >= 0; i--) {
                    try { selected.get(i).quiesce(); } catch (IOException | RuntimeException quiesceFailure) { failure.addSuppressed(quiesceFailure); }
                }
                throw failure;
            } finally {
                synchronized (this) { preparation = null; }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Derived Startup Preparation Failed", failure);
        }
    }

    private Set<String> deferredOwners(PersistenceRootReadiness readiness) {
        Set<String> registered = participants.participants().stream().map(PersistenceParticipant::owner)
            .collect(Collectors.toUnmodifiableSet());
        return readiness.unavailableOwners().stream()
            .filter(owner -> owner.classification() == PersistenceParticipantClassification.DERIVED_CACHE
                && registered.contains(owner.owner()))
            .map(PersistenceRootReadiness.Owner::owner).collect(Collectors.toUnmodifiableSet());
    }

    private boolean pendingDerived(PersistenceRootReadiness readiness) {
        return !deferredOwners(readiness).isEmpty();
    }

    private Set<String> derivedScope(Collection<String> owners) {
        Set<String> scope = owners == null ? Set.of() : Set.copyOf(owners);
        for (String owner : scope) {
            PersistenceParticipant participant = participants.participants().stream().filter(value -> value.owner().equals(owner)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Derived Participant Is Not Registered: " + owner));
            if (participant.classification() != PersistenceParticipantClassification.DERIVED_CACHE) throw new IllegalStateException("Participant Is Not A Derived Cache: " + owner);
        }
        return scope;
    }

    public ReadinessObservation readinessObservation() { return new ReadinessObservation(generation, certificate, authorityEpoch, sealed, shutdownStatus()); }

    public boolean isCurrent(ReadinessObservation observation) {
        return observation != null && observation.owner == this && observation.generation == generation && observation.certificate == certificate
            && observation.authorityEpoch == authorityEpoch && observation.sealed == sealed && observation.shutdown == shutdownStatus();
    }

    public synchronized PersistenceShutdownStatus beginShutdown() {
        if (!shutdownStarted()) {
            invalidateReadinessCertificate();
            fence.closeMutations();
            participants.beginShutdown();
        }
        return shutdownStatus();
    }

    public synchronized PersistenceShutdownStatus quiesce() throws IOException {
        if (shutdownStatus().state() == PersistenceShutdownStatus.State.QUIESCED || shutdownStatus().closed()) return shutdownStatus();
        beginShutdown();
        List<EphemeralLifecycleParticipant> prepared = new ArrayList<>();
        String phase = "fence";
        try (MigrationFence.MigrationLease lease = fence.acquireMigration()) {
            phase = "quiesce";
            for (EphemeralLifecycleParticipant participant : ephemeral.values()) {
                EphemeralLifecycleParticipant.Health health = participant.lifecycleHealth();
                if (health != null && "CLOSED".equalsIgnoreCase(health.state()) && health.physicalTasks() == 0 && health.reason().isBlank()) continue;
                participant.prepareSnapshot().toCompletableFuture().get(30, TimeUnit.SECONDS);
                prepared.add(participant);
                participant.healthCheck();
            }
            return participants.quiesceForShutdown();
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            for (int i = prepared.size() - 1; i >= 0; i--) {
                try { prepared.get(i).resumeAfterSnapshot(); } catch (RuntimeException resumeFailure) { failure.addSuppressed(resumeFailure); }
            }
            participants.failShutdown(phase, failure);
            if (failure instanceof IllegalStateException state) throw state;
            if (failure instanceof IOException io) throw io;
            throw new IOException("Persistence Shutdown Failed", failure);
        }
    }

    public synchronized PersistenceShutdownStatus close() throws IOException {
        if (shutdownStatus().closed() || shutdownStatus().state() == PersistenceShutdownStatus.State.FAILED) return shutdownStatus();
        if (shutdownStatus().state() != PersistenceShutdownStatus.State.QUIESCED) quiesce();
        try (MigrationFence.MigrationLease lease = fence.acquireMigration()) { return participants.closeForShutdown(); }
    }

    public synchronized PersistenceShutdownStatus retryClose() throws IOException {
        if (shutdownStatus().state() == PersistenceShutdownStatus.State.FAILED) participants.retryShutdown();
        return close();
    }

    public PersistenceShutdownStatus shutdown() throws IOException { return close(); }
    public PersistenceShutdownStatus shutdownStatus() { return participants.shutdownStatus(); }
    public boolean shutdownStarted() { return participants.shutdownStarted(); }

    private List<PersistenceReadinessCertificate.Ephemeral> ephemeralHealth() {
        return ephemeral.values().stream().map(participant -> {
            EphemeralLifecycleParticipant.Health health = participant.lifecycleHealth();
            return new PersistenceReadinessCertificate.Ephemeral(participant.owner(), health != null && health.available(),
                health == null ? "UNKNOWN" : health.state(), health == null ? 0 : health.physicalTasks(), health == null ? "Lifecycle Health Is Unavailable" : health.reason());
        }).toList();
    }

    private void requireOpen() { if (shutdownStarted()) throw new IllegalStateException("Persistence Coordinator Is Shutting Down"); }
    private void requireSealed() { requireOpen(); if (!sealed) throw new IllegalStateException("Persistence Coordinator Is Not Sealed"); }
    private void requireProof(ReadinessProof candidate) { if (candidate != proof || !valid(candidate)) throw new IllegalStateException("Persistence Readiness Proof Is Stale"); }

    @FunctionalInterface
    public interface DerivedStartupPreparation { void prepare(DerivedStartupContext context) throws IOException; }

    public final class DerivedStartupContext {
        private final ReadinessProof current;
        private final Set<String> owners;
        private final long preparationGeneration;
        private final Thread thread = Thread.currentThread();
        private DerivedStartupContext(ReadinessProof current, Set<String> owners, long preparationGeneration) {
            this.current = current;
            this.owners = owners;
            this.preparationGeneration = preparationGeneration;
        }
        public Set<String> owners() { return owners; }
        public Path activeRoot() { return dataRoot; }
        public long generation() { return current.generation(); }
        public long topologyEpoch() { return current.topologyEpoch(); }
        public long authorityEpoch() { return current.authorityEpoch(); }
        public long preparationGeneration() { return preparationGeneration; }
        public void verify() {
            synchronized (ReSyncPersistenceCoordinator.this) {
                if (preparation != this || thread != Thread.currentThread() || !fence.migrationActive()) throw new IllegalStateException("Derived Startup Context Is Not Active");
                requireProof(current);
            }
        }
        public void requireOwner(String owner) { verify(); if (!owners.contains(owner)) throw new IllegalStateException("Derived Startup Owner Is Outside Scope: " + owner); }
        public void requireActiveRoot(Path root) { verify(); if (!dataRoot.equals(root.toAbsolutePath().normalize())) throw new IllegalStateException("Derived Startup Root Does Not Match"); }
    }

    public final class ReadinessObservation {
        private final ReSyncPersistenceCoordinator owner = ReSyncPersistenceCoordinator.this;
        private final long generation;
        private final PersistenceReadinessCertificate certificate;
        private final long authorityEpoch;
        private final boolean sealed;
        private final PersistenceShutdownStatus shutdown;
        private ReadinessObservation(long generation, PersistenceReadinessCertificate certificate, long authorityEpoch, boolean sealed, PersistenceShutdownStatus shutdown) {
            this.generation = generation;
            this.certificate = certificate;
            this.authorityEpoch = authorityEpoch;
            this.sealed = sealed;
            this.shutdown = shutdown;
        }
        public long authorityEpoch() {
            if (authorityEpoch < 1L) throw new IllegalStateException("Authority Epoch Is Not Bound");
            return authorityEpoch;
        }
    }

    public record ReadinessProof(long generation, long authorityEpoch, Path activeRoot, PersistenceRootReadiness readiness,
                                 PersistenceRebindStatus rebind, List<PersistenceReadinessCertificate.Ephemeral> ephemeralLifecycles, long derivationGeneration) {
        public long validationGeneration() { return generation; }
        public long topologyEpoch() { return 1L; }
    }
}
