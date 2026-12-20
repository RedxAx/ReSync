package restudio.resync.migration;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class PersistenceParticipantRegistry {
    private final Map<String, PersistenceParticipant> participants = new LinkedHashMap<>();
    private final Map<String, PersistenceExternalInput.Input> externalInputs = new LinkedHashMap<>();
    private volatile PersistenceShutdownStatus shutdown = PersistenceShutdownStatus.open();
    private PersistenceRebindStatus rebind = PersistenceRebindStatus.notAttempted();
    private Set<String> shutdownQuiesced = Set.of();
    private List<PersistenceParticipant> ordered;

    public PersistenceParticipantRegistry() {}

    public PersistenceParticipantRegistry(Path root) { Objects.requireNonNull(root, "root"); }
    public synchronized void register(PersistenceParticipant participant) {
        registerAll(List.of(participant));
    }
    public synchronized void registerAll(Collection<? extends PersistenceParticipant> candidates) {
        requireOpen();
        Set<String> owners = new LinkedHashSet<>(participants.keySet());
        for (PersistenceParticipant participant : candidates) {
            String owner = MigrationCanonical.requireText(participant.owner(), "participant owner");
            if (!owners.add(owner)) throw new IllegalArgumentException("Participant Owner Is Already Registered: " + owner);
        }
        candidates.forEach(participant -> participants.put(MigrationCanonical.requireText(participant.owner(), "participant owner"), participant));
        ordered = null;
    }
    public synchronized Collection<PersistenceParticipant> participants() {
        return participants.values().stream().sorted(Comparator.comparing(PersistenceParticipant::owner)).toList();
    }
    public synchronized void requireRegisteredParticipant(PersistenceParticipant participant) {
        requireOpen();
        if (participants.get(participant.owner()) != participant) throw new IllegalArgumentException("Persistence Participant Is Not Registered: " + participant.owner());
    }

    public synchronized void registerExternalInputs(Collection<PersistenceExternalInput.Input> inputs) {
        requireOpen();
        for (PersistenceExternalInput.Input input : inputs == null ? List.<PersistenceExternalInput.Input>of() : inputs) externalInputs.put(input.id(), input);
    }

    public synchronized List<PersistenceExternalInput.Input> externalInputs() { return List.copyOf(externalInputs.values()); }

    public synchronized void flushAll() throws IOException {
        flushAll(Set.of());
    }

    synchronized void flushAll(Set<String> deferred) throws IOException {
        requireOpen();
        for (PersistenceParticipant participant : order()) {
            if (!deferred.contains(participant.owner()) && participant.classification() != PersistenceParticipantClassification.DERIVED_CACHE) participant.flush();
        }
    }

    public synchronized void quiesceAll() throws IOException {
        requireOpen();
        List<String> quiesced = new ArrayList<>();
        try {
            for (PersistenceParticipant participant : reverseOrder()) {
                participant.quiesce();
                quiesced.add(participant.owner());
            }
        } catch (IOException | RuntimeException failure) {
            resumeFailed(quiesced, new LinkedHashMap<>(), failure);
            throw failure;
        }
    }

    public synchronized void rebindAll(Path root) throws IOException {
        requireOpen();
        Path normalized = MigrationPaths.requirePath(root, "root");
        List<String> rebound = new ArrayList<>();
        for (PersistenceParticipant participant : order()) {
            participant.rebind(normalized);
            rebound.add(participant.owner());
        }
        rebind = PersistenceRebindStatus.committed(normalized, rebound);
    }

    public synchronized void resumeAll() throws IOException {
        resumeAll(Set.of());
    }

    synchronized void resumeAll(Set<String> deferred) throws IOException {
        requireOpen();
        List<PersistenceParticipant> opened = new ArrayList<>();
        for (PersistenceParticipant participant : order()) {
            if (deferred.contains(participant.owner())) continue;
            try {
                participant.resume();
                opened.add(participant);
            } catch (IOException | RuntimeException failure) {
                for (PersistenceParticipant previous : opened.reversed()) {
                    try { previous.quiesce(); } catch (IOException | RuntimeException rollback) { failure.addSuppressed(rollback); }
                }
                throw new MigrationException("Cannot Resume " + participant.owner() + ": " + reason(failure)
                    + (failure.getCause() == null ? "" : ": " + failure.getCause().getMessage()), failure);
            }
        }
    }

    public synchronized void healthCheckAll() throws IOException {
        requireOpen();
        for (PersistenceParticipant participant : order()) participant.healthCheck();
    }

    public synchronized void readinessCheckAll() throws IOException {
        requireOpen();
        for (PersistenceParticipant participant : order()) {
            try { participant.readinessCheck(); }
            catch (IOException failure) { throw new MigrationException("Readiness Check Failed: " + participant.owner(), failure); }
        }
    }

    public synchronized PersistenceRebindStatus rebindStatus() { return rebind; }

    public synchronized void beginShutdown() {
        if (!shutdown.started()) shutdown = PersistenceShutdownStatus.quiescing();
    }

    public synchronized void retryShutdown() throws IOException {
        if (shutdown.state() != PersistenceShutdownStatus.State.FAILED) return;
        Map<String, String> failures = new LinkedHashMap<>();
        IOException failure = new IOException("Persistence Shutdown Retry Resume Failed");
        shutdownQuiesced = resumeFailed(shutdownQuiesced, failures, failure);
        if (!shutdownQuiesced.isEmpty()) {
            shutdown = PersistenceShutdownStatus.failed(shutdown.flushedOwners(), shutdown.quiescedOwners(), failures, failure.getMessage());
            throw failure;
        }
        shutdown = PersistenceShutdownStatus.quiescing();
    }

    public synchronized PersistenceShutdownStatus quiesceForShutdown() throws IOException {
        requireState(PersistenceShutdownStatus.State.QUIESCING);
        List<String> flushed = new ArrayList<>();
        List<String> quiesced = new ArrayList<>();
        Map<String, String> failures = new LinkedHashMap<>();
        String phase = "flush";
        String owner = "lifecycle";
        try {
            for (PersistenceParticipant participant : order()) {
                if (participant.classification() == PersistenceParticipantClassification.DERIVED_CACHE) continue;
                owner = participant.owner();
                participant.flush();
                flushed.add(owner);
            }
            phase = "quiesce";
            for (PersistenceParticipant participant : reverseOrder()) {
                owner = participant.owner();
                participant.quiesce();
                quiesced.add(owner);
            }
            phase = "health check";
            for (PersistenceParticipant participant : order()) {
                if (participant.classification() == PersistenceParticipantClassification.DERIVED_CACHE) continue;
                owner = participant.owner();
                participant.healthCheck();
            }
        } catch (IOException | RuntimeException failure) {
            failures.put(owner, phase + ": " + reason(failure));
            shutdownQuiesced = resumeFailed(quiesced, failures, failure);
            shutdown = PersistenceShutdownStatus.failed(flushed, quiesced, failures, phase + " failed for " + owner);
            throw new MigrationException("Persistence Shutdown Failed: " + owner, failure);
        }
        shutdownQuiesced = Set.copyOf(quiesced);
        shutdown = PersistenceShutdownStatus.quiesced(flushed, quiesced);
        return shutdown;
    }

    public synchronized PersistenceShutdownStatus closeForShutdown() {
        if (shutdown.closed()) return shutdown;
        requireState(PersistenceShutdownStatus.State.QUIESCED);
        Map<String, String> failures = new LinkedHashMap<>();
        try {
            for (PersistenceParticipant participant : reverseOrder()) {
                if (!(participant instanceof CloseablePersistenceParticipant closeable)) continue;
                try {
                    closeable.close();
                } catch (IOException | RuntimeException failure) {
                    failures.put(participant.owner(), "close: " + reason(failure));
                }
            }
        } catch (IOException failure) {
            failures.put("lifecycle", reason(failure));
        }
        shutdown = failures.isEmpty()
            ? PersistenceShutdownStatus.closed(shutdown.flushedOwners(), shutdown.quiescedOwners())
            : PersistenceShutdownStatus.failed(shutdown.flushedOwners(), shutdown.quiescedOwners(), failures, "Persistence Participant Close Failed");
        if (failures.isEmpty()) shutdownQuiesced = Set.of();
        return shutdown;
    }

    public synchronized PersistenceShutdownStatus failShutdown(String phase, Exception failure) {
        if (!shutdown.closed() && shutdown.state() != PersistenceShutdownStatus.State.FAILED) shutdown = PersistenceShutdownStatus.failed(shutdown.flushedOwners(), shutdown.quiescedOwners(), Map.of("coordinator", phase + ": " + reason(failure)), phase + ": " + reason(failure));
        return shutdown;
    }

    public PersistenceShutdownStatus shutdownStatus() { return shutdown; }
    public boolean shutdownStarted() { return shutdown.started(); }

    private Set<String> resumeFailed(Collection<String> owners, Map<String, String> failures, Exception primary) {
        Set<String> remaining = new LinkedHashSet<>(owners);
        try {
            for (PersistenceParticipant participant : order()) {
                if (!remaining.contains(participant.owner())) continue;
                try {
                    participant.resume();
                    remaining.remove(participant.owner());
                } catch (IOException | RuntimeException failure) {
                    failures.put(participant.owner(), "resume: " + reason(failure));
                    primary.addSuppressed(failure);
                }
            }
        } catch (IOException failure) {
            failures.put("lifecycle", reason(failure));
            primary.addSuppressed(failure);
        }
        return Set.copyOf(remaining);
    }

    synchronized List<PersistenceParticipant> lifecycleParticipants() throws IOException { return order(); }

    private List<PersistenceParticipant> order() throws IOException {
        if (ordered != null) return ordered;
        List<PersistenceParticipant> pending = new ArrayList<>(participants());
        pending.sort(Comparator.comparing(PersistenceParticipant::classification).thenComparing(PersistenceParticipant::owner));
        List<PersistenceParticipant> result = new ArrayList<>();
        Set<String> ready = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            boolean progressed = false;
            for (PersistenceParticipant participant : List.copyOf(pending)) {
                Set<String> dependencies = Objects.requireNonNull(participant.resumeDependencies(), "resume dependencies");
                if (!participants.keySet().containsAll(dependencies)) throw new MigrationException("Persistence Resume Dependency Is Not Registered: " + participant.owner());
                if (!ready.containsAll(dependencies)) continue;
                result.add(participant);
                ready.add(participant.owner());
                pending.remove(participant);
                progressed = true;
            }
            if (!progressed) throw new MigrationException("Persistence Resume Dependency Cycle: " + pending.stream().map(PersistenceParticipant::owner).toList());
        }
        ordered = List.copyOf(result);
        return ordered;
    }

    private List<PersistenceParticipant> reverseOrder() throws IOException {
        List<PersistenceParticipant> result = new ArrayList<>(order());
        Collections.reverse(result);
        return result;
    }

    private void requireOpen() {
        if (shutdown.started()) throw new IllegalStateException("Persistence Participant Registry Is " + shutdown.state());
    }

    private void requireState(PersistenceShutdownStatus.State state) {
        if (shutdown.state() != state) throw new IllegalStateException("Persistence Participant Registry Expected " + state);
    }

    private static String reason(Exception failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
