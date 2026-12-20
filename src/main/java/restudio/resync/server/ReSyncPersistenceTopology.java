package restudio.resync.server;

import restudio.resync.migration.PersistenceExternalInput;
import restudio.resync.migration.PersistenceParticipant;
import restudio.resync.migration.PersistenceParticipantClassification;
import restudio.resync.migration.PersistenceRootReadiness;
import restudio.resync.migration.ReSyncPersistenceCoordinator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class ReSyncPersistenceTopology {
    private ReSyncPersistenceTopology() {
    }

    public static Registration register(ReSyncPersistenceCoordinator coordinator, Path dataRoot, Collection<Binding> bindings) throws IOException {
        Objects.requireNonNull(coordinator, "coordinator");
        Path root = requirePath(dataRoot, "dataRoot");
        List<PersistenceExternalInput.Input> inputs = PersistenceExternalInput.forDataRoot(root);
        coordinator.registerExternalInputs(inputs);
        Map<String, PersistenceParticipant> registered = new LinkedHashMap<>();
        coordinator.registeredParticipants().forEach(participant -> registered.put(participant.owner(), participant));
        List<PersistenceParticipant> additions = new ArrayList<>();
        List<PersistenceRootReadiness.Owner> owners = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Binding binding : bindings.stream().sorted(Comparator.comparing(Binding::owner)).toList()) {
            if (!seen.add(binding.owner())) throw new IllegalArgumentException("Persistence Owner Is Already Bound: " + binding.owner());
            PersistenceParticipant participant = binding.participant();
            PersistenceParticipant existing = registered.get(binding.owner());
            if (participant == null) participant = existing;
            String failure = binding.unavailableReason();
            if (participant != null) {
                if (!participant.owner().equals(binding.owner()) || !requirePath(participant.root(), "participant root").equals(binding.root())
                    || participant.classification() != binding.classification()) throw new IllegalArgumentException("Persistence Binding Does Not Match Participant: " + binding.owner());
                if (existing != null && existing != participant) throw new IllegalArgumentException("Persistence Binding Uses A Different Registered Participant: " + binding.owner());
                if (binding.required() && !participant.rootMayBeAbsent() && Files.notExists(binding.root())) {
                    failure = "Required Persistence Root Is Missing";
                } else if (existing == null) {
                    additions.add(participant);
                }
            } else if (failure.isBlank()) {
                failure = "Persistence Participant Is Unavailable";
            }
            owners.add(failure.isBlank()
                ? PersistenceRootReadiness.Owner.registered(binding.owner(), binding.root(), binding.required(), binding.classification())
                : PersistenceRootReadiness.Owner.unavailable(binding.owner(), binding.root(), binding.required(), binding.classification(), failure));
        }
        coordinator.registerAll(additions);
        for (PersistenceParticipant participant : registered.values()) {
            if (seen.add(participant.owner())) owners.add(PersistenceRootReadiness.Owner.registered(participant.owner(), participant.root(),
                participant.classification() != PersistenceParticipantClassification.DERIVED_CACHE, participant.classification()));
        }
        PersistenceRootReadiness readiness = new PersistenceRootReadiness(owners, List.of(), inputs);
        if (!readiness.complete()) return new Registration(false, List.of(), List.of(), Map.of(), readiness);
        try {
            coordinator.seal(readiness);
            return new Registration(true, List.of(), List.of(), Map.of(), readiness);
        } catch (IOException | RuntimeException failure) {
            owners.add(PersistenceRootReadiness.Owner.unavailable("resync.persistence.seal", root, true, reason(failure)));
            return new Registration(false, List.of(), List.of(), Map.of(), new PersistenceRootReadiness(owners, List.of(), inputs));
        }
    }

    public static Registration refresh(ReSyncPersistenceCoordinator coordinator, Registration registration) {
        if (registration == null) return null;
        Map<String, PersistenceParticipant> live = new LinkedHashMap<>();
        coordinator.registeredParticipants().forEach(participant -> live.put(participant.owner(), participant));
        List<PersistenceRootReadiness.Owner> owners = new ArrayList<>();
        for (PersistenceRootReadiness.Owner owner : registration.readiness().owners()) {
            PersistenceParticipant participant = live.remove(owner.owner());
            if (participant == null || (!registration.sealed() && owner.required() && owner.state() == PersistenceRootReadiness.State.UNAVAILABLE)) {
                owners.add(owner);
                continue;
            }
            try {
                participant.healthCheck();
                participant.readinessCheck();
                owners.add(PersistenceRootReadiness.Owner.registered(owner.owner(), participant.root(), owner.required(), participant.classification()));
            } catch (IOException | RuntimeException failure) {
                owners.add(PersistenceRootReadiness.Owner.unavailable(owner.owner(), participant.root(), owner.required(), participant.classification(), reason(failure)));
            }
        }
        for (PersistenceParticipant participant : live.values()) owners.add(PersistenceRootReadiness.Owner.registered(participant.owner(), participant.root(),
            participant.classification() != PersistenceParticipantClassification.DERIVED_CACHE, participant.classification()));
        return registration.withReadiness(new PersistenceRootReadiness(owners, registration.readiness().uncoveredWriters(), registration.readiness().externalInputs()));
    }

    public static Registration failClosed(Path dataRoot, String reason) {
        String failure = reason == null || reason.isBlank() ? "Persistence Topology Is Unavailable" : reason.trim();
        return new Registration(false, List.of(), List.of(), Map.of(), new PersistenceRootReadiness(List.of(
            PersistenceRootReadiness.Owner.unavailable("resync.root", dataRoot, true, failure))));
    }

    private static Path requirePath(Path path, String name) { return Objects.requireNonNull(path, name).toAbsolutePath().normalize(); }
    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " Must Not Be Blank");
        return value.trim();
    }
    private static String reason(Exception failure) { return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage(); }

    public static Binding required(String owner, Path root, PersistenceParticipant participant) {
        return new Binding(owner, root, true, false, false, participant);
    }

    public static Binding optional(String owner, Path root, PersistenceParticipant participant) {
        return new Binding(owner, root, false, false, false, participant);
    }

    public static Binding safeNoOp(String owner, Path root, PersistenceParticipant participant) {
        return new Binding(owner, root, true, true, false, participant);
    }

    public static Binding requiredForRestore(String owner, Path root, PersistenceParticipant participant) {
        return new Binding(owner, root, true, false, true, participant);
    }

    public static Binding derivedCache(String owner, Path root, PersistenceParticipant participant) {
        return new Binding(owner, root, false, false, false, participant, "", PersistenceParticipantClassification.DERIVED_CACHE);
    }

    public static Binding derivedUnavailable(String owner, Path root, String reason) {
        return new Binding(owner, root, false, false, false, null, reason, PersistenceParticipantClassification.DERIVED_CACHE);
    }

    public static Binding derivedUnavailable(String owner, Path root, PersistenceParticipant participant, String reason) {
        return new Binding(owner, root, false, false, false, participant, reason, PersistenceParticipantClassification.DERIVED_CACHE);
    }

    public static Binding unavailable(String owner, Path root, String reason) {
        return new Binding(owner, root, true, false, true, null, reason);
    }

    public record Binding(String owner, Path root, boolean required, boolean safeNoOp, boolean restoreSafe, PersistenceParticipant participant,
                          String unavailableReason, PersistenceParticipantClassification classification) {
        public Binding(String owner, Path root, boolean required, boolean safeNoOp, PersistenceParticipant participant) {
            this(owner, root, required, safeNoOp, false, participant, "", PersistenceParticipantClassification.AUTHORITATIVE);
        }

        public Binding(String owner, Path root, boolean required, boolean safeNoOp, boolean restoreSafe, PersistenceParticipant participant) {
            this(owner, root, required, safeNoOp, restoreSafe, participant, "", PersistenceParticipantClassification.AUTHORITATIVE);
        }

        public Binding(String owner, Path root, boolean required, boolean safeNoOp, boolean restoreSafe,
                       PersistenceParticipant participant, String unavailableReason) {
            this(owner, root, required, safeNoOp, restoreSafe, participant, unavailableReason,
                PersistenceParticipantClassification.AUTHORITATIVE);
        }

        public Binding {
            owner = requireText(owner, "owner");
            root = requirePath(root, "root");
            unavailableReason = unavailableReason == null ? "" : unavailableReason.trim();
            classification = Objects.requireNonNull(classification, "classification");
            if (participant == null && unavailableReason.isBlank()) {
                unavailableReason = "No Persistence Participant Is Configured";
            }
        }
    }

    public record Registration(boolean sealed, List<String> registeredOwners, List<String> unavailableOwners, Map<String, String> unavailableReasons,
                               PersistenceRootReadiness readiness) {
        public Registration(boolean sealed, List<String> registeredOwners, List<String> unavailableOwners) {
            this(sealed, registeredOwners, unavailableOwners, defaultReasons(unavailableOwners), PersistenceRootReadiness.empty());
        }

        public Registration(boolean sealed, List<String> registeredOwners, List<String> unavailableOwners, Map<String, String> unavailableReasons) {
            this(sealed, registeredOwners, unavailableOwners, unavailableReasons, PersistenceRootReadiness.empty());
        }

        public Registration {
            registeredOwners = List.copyOf(registeredOwners == null ? List.of() : registeredOwners);
            unavailableOwners = List.copyOf(unavailableOwners == null ? List.of() : unavailableOwners);
            unavailableReasons = Collections.unmodifiableMap(new LinkedHashMap<>(unavailableReasons == null ? Map.of() : unavailableReasons));
            readiness = readiness == null ? PersistenceRootReadiness.empty() : readiness;
            if (!readiness.owners().isEmpty()) {
                registeredOwners = readiness.owners().stream()
                    .filter(owner -> owner.state() == PersistenceRootReadiness.State.REGISTERED)
                    .map(PersistenceRootReadiness.Owner::owner)
                    .toList();
                unavailableOwners = readiness.unavailableOwners().stream()
                    .map(PersistenceRootReadiness.Owner::owner)
                    .toList();
                unavailableReasons = readiness.unavailableReasons();
            }
        }

        public Registration withReadiness(PersistenceRootReadiness readiness) {
            return new Registration(sealed, List.of(), List.of(), Map.of(), readiness);
        }

        private static Map<String, String> defaultReasons(List<String> owners) {
            Map<String, String> reasons = new LinkedHashMap<>();
            if (owners != null) {
                owners.stream().filter(Objects::nonNull).forEach(owner -> reasons.put(owner, "Persistence Participant Is Unavailable"));
            }
            return reasons;
        }
    }
}
