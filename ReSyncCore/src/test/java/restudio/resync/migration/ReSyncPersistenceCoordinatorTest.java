package restudio.resync.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.flow.cache.CatalogPublicationReceiptStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ReSyncPersistenceCoordinatorTest {
    private static final String CATALOG_CHECKSUM = "a".repeat(64);

    @TempDir
    Path temporary;

    @Test
    void promotesPendingDerivedOwnersByExactModuleSubsets() throws IOException {
        Path dataRoot = Files.createDirectory(temporary.resolve("derived-subsets"));
        Path authoritativeRoot = Files.createDirectory(dataRoot.resolve("authoritative"));
        Path generatedRoot = Files.createDirectory(dataRoot.resolve("generated"));
        Path installedRoot = Files.createDirectory(dataRoot.resolve("installed"));
        Path otherRoot = Files.createDirectory(dataRoot.resolve("other"));
        ReSyncPersistenceCoordinator coordinator = new ReSyncPersistenceCoordinator(dataRoot, false);
        StartupParticipant authoritative = new StartupParticipant(
            "authoritative", authoritativeRoot, "authoritative", PersistenceParticipantClassification.AUTHORITATIVE,
            new AtomicBoolean(true));
        AtomicBoolean generatedAvailable = new AtomicBoolean();
        AtomicBoolean installedAvailable = new AtomicBoolean();
        AtomicBoolean otherAvailable = new AtomicBoolean();
        StartupParticipant generated = new StartupParticipant(
            "worldgen.generated", generatedRoot, "generated", PersistenceParticipantClassification.DERIVED_CACHE,
            generatedAvailable);
        StartupParticipant installed = new StartupParticipant(
            "worldgen.installed", installedRoot, "installed", PersistenceParticipantClassification.DERIVED_CACHE,
            installedAvailable);
        StartupParticipant other = new StartupParticipant(
            "other.derived", otherRoot, "other", PersistenceParticipantClassification.DERIVED_CACHE, otherAvailable);
        coordinator.register(authoritative);
        coordinator.register(generated);
        coordinator.register(installed);
        coordinator.register(other);
        PersistenceRootReadiness declared = new PersistenceRootReadiness(List.of(
            PersistenceRootReadiness.Owner.registered("authoritative", authoritativeRoot, true,
                PersistenceParticipantClassification.AUTHORITATIVE),
            PersistenceRootReadiness.Owner.unavailable("worldgen.generated", generatedRoot, false,
                PersistenceParticipantClassification.DERIVED_CACHE, "Generated output requires repair"),
            PersistenceRootReadiness.Owner.unavailable("worldgen.installed", installedRoot, false,
                PersistenceParticipantClassification.DERIVED_CACHE, "Installed output requires repair"),
            PersistenceRootReadiness.Owner.unavailable("other.derived", otherRoot, false,
                PersistenceParticipantClassification.DERIVED_CACHE, "Other output requires repair")));

        ReSyncPersistenceCoordinator.ReadinessProof initial = coordinator.seal(declared);
        AtomicInteger preparations = new AtomicInteger();
        ReSyncPersistenceCoordinator.ReadinessProof empty = coordinator.completeStartupActivation(
            initial, Set.of(), context -> preparations.incrementAndGet());

        assertTrue(empty == initial);
        assertEquals(0, preparations.get());
        assertTrue(coordinator.publishReadinessCertificate(initial).isEmpty());
        assertThrows(IllegalStateException.class, () -> coordinator.completeStartupActivation(
            initial, Set.of("authoritative"), context -> preparations.incrementAndGet()));
        assertEquals(0, preparations.get());

        ReSyncPersistenceCoordinator.ReadinessProof generatedProof = coordinator.completeStartupActivation(
            initial, Set.of("worldgen.generated"), context -> {
                assertEquals(Set.of("worldgen.generated"), context.owners());
                generatedAvailable.set(true);
                preparations.incrementAndGet();
            });

        assertEquals(PersistenceRootReadiness.State.REGISTERED,
            generatedProof.readiness().owner("worldgen.generated").state());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE,
            generatedProof.readiness().owner("worldgen.installed").state());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE,
            generatedProof.readiness().owner("other.derived").state());
        assertTrue(coordinator.publishReadinessCertificate(generatedProof).isEmpty());
        assertThrows(IllegalStateException.class, () -> coordinator.completeStartupActivation(
            generatedProof, Set.of("worldgen.generated"), context -> preparations.incrementAndGet()));

        ReSyncPersistenceCoordinator.ReadinessProof installedProof = coordinator.completeStartupActivation(
            generatedProof, Set.of("worldgen.installed"), context -> {
                assertEquals(Set.of("worldgen.installed"), context.owners());
                installedAvailable.set(true);
                preparations.incrementAndGet();
            });

        assertEquals(PersistenceRootReadiness.State.REGISTERED,
            installedProof.readiness().owner("worldgen.installed").state());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE,
            installedProof.readiness().owner("other.derived").state());
        assertTrue(coordinator.publishReadinessCertificate(installedProof).isEmpty());

        ReSyncPersistenceCoordinator.ReadinessProof complete = coordinator.completeStartupActivation(
            installedProof, Set.of("other.derived"), context -> {
                assertEquals(Set.of("other.derived"), context.owners());
                otherAvailable.set(true);
                preparations.incrementAndGet();
            });

        assertEquals(3, preparations.get());
        assertEquals(PersistenceRootReadiness.State.REGISTERED,
            complete.readiness().owner("other.derived").state());
        assertTrue(coordinator.publishReadinessCertificate(complete).isPresent());
        assertTrue(coordinator.restoreReady());
        coordinator.close();
    }

    @Test
    void staleProofAndWrongDerivedOwnerFailBeforePreparation() throws IOException {
        DeferredStartupFixture fixture = deferredStartupFixture("invalid-preparation");
        AtomicInteger preparations = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> fixture.coordinator.completeStartupActivation(
            fixture.proof, Set.of("authoritative"), context -> preparations.incrementAndGet()));
        assertEquals(0, preparations.get());
        assertTrue(fixture.coordinator.currentValidatedReadinessProof(fixture.proof.readiness()).isPresent());

        fixture.coordinator.invalidateReadinessCertificate();
        assertThrows(IllegalStateException.class, () -> fixture.coordinator.completeStartupActivation(
            fixture.proof, Set.of("derived"), context -> preparations.incrementAndGet()));
        assertEquals(0, preparations.get());
        assertFalse(fixture.derived.open.get());
    }

    @Test
    void heldMutationLeaseRejectsDerivedPreparationBeforeCallback() throws IOException {
        DeferredStartupFixture fixture = deferredStartupFixture("mutation-held-preparation");
        AtomicInteger preparations = new AtomicInteger();

        try (MigrationFence.MutationLease ignored = fixture.fence.beginMutation()) {
            assertThrows(IllegalStateException.class, () -> fixture.coordinator.completeStartupActivation(
                fixture.proof, Set.of("derived"), context -> preparations.incrementAndGet()));
        }

        assertEquals(0, preparations.get());
        assertTrue(fixture.coordinator.currentValidatedReadinessProof(fixture.proof.readiness()).isPresent());
        assertFalse(fixture.derived.open.get());
    }

    @Test
    void rejectsAnUnregisteredAuthorityWithTheSameOwnerAndRoot() throws IOException {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-authority-identity"));
        CatalogPublicationReceiptStore registered = new CatalogPublicationReceiptStore(dataRoot,
            dataRoot.resolve(CatalogPublicationReceiptStore.FILE_NAME));
        CatalogPublicationReceiptStore alternate = new CatalogPublicationReceiptStore(dataRoot,
            dataRoot.resolve(CatalogPublicationReceiptStore.FILE_NAME));
        ReSyncPersistenceCoordinator coordinator = new ReSyncPersistenceCoordinator(dataRoot, false);
        coordinator.register(registered);
        coordinator.seal();

        coordinator.requireRegisteredParticipant(registered);
        assertThrows(IllegalArgumentException.class, () -> coordinator.requireRegisteredParticipant(alternate));
        coordinator.close();
    }

    @Test
    void rejectsInvalidBatchWithoutPartialRegistrationOrReadinessInvalidation() throws IOException {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-registration-invalid"));
        Path validRoot = Files.createDirectory(dataRoot.resolve("valid"));
        ReSyncPersistenceCoordinator coordinator = new ReSyncPersistenceCoordinator(dataRoot, false);

        long generation = coordinator.readinessGeneration();

        assertThrows(NullPointerException.class, () -> coordinator.registerAll(Arrays.asList(
            participant("valid", validRoot), null)));

        assertTrue(coordinator.registeredParticipants().isEmpty());
        assertEquals(generation, coordinator.readinessGeneration());
    }

    @Test
    void rejectsDuplicateOwnerBatchWithoutPartialRegistrationOrReadinessInvalidation() throws IOException {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-registration-duplicate"));
        Path firstRoot = Files.createDirectory(dataRoot.resolve("first"));
        Path secondRoot = Files.createDirectory(dataRoot.resolve("second"));
        ReSyncPersistenceCoordinator coordinator = new ReSyncPersistenceCoordinator(dataRoot, false);

        long generation = coordinator.readinessGeneration();

        assertThrows(IllegalArgumentException.class, () -> coordinator.registerAll(List.of(
            participant("duplicate", firstRoot), participant("duplicate", secondRoot))));

        assertTrue(coordinator.registeredParticipants().isEmpty());
        assertEquals(generation, coordinator.readinessGeneration());
    }


    private PersistenceParticipant participant(String owner, Path root) {
        return new PersistenceParticipant() {
            @Override
            public String owner() {
                return owner;
            }

            @Override
            public Path root() {
                return root;
            }
        };
    }

    private DeferredStartupFixture deferredStartupFixture(String id) throws IOException {
        Path dataRoot = Files.createDirectory(temporary.resolve(id));
        Path authoritativeRoot = Files.createDirectory(dataRoot.resolve("authoritative"));
        Path derivedRoot = Files.createDirectory(dataRoot.resolve("derived"));
        ReSyncPersistenceCoordinator coordinator = new ReSyncPersistenceCoordinator(dataRoot, false);
        MigrationFence fence = coordinator.fence();
        StartupParticipant authoritative = new StartupParticipant(
            "authoritative", authoritativeRoot, "authoritative", PersistenceParticipantClassification.AUTHORITATIVE,
            new AtomicBoolean(true));
        AtomicBoolean derivedAvailable = new AtomicBoolean();
        StartupParticipant derived = new StartupParticipant(
            "derived", derivedRoot, "derived", PersistenceParticipantClassification.DERIVED_CACHE, derivedAvailable);
        coordinator.register(authoritative);
        coordinator.register(derived);
        PersistenceRootReadiness readiness = new PersistenceRootReadiness(List.of(
            PersistenceRootReadiness.Owner.registered("authoritative", authoritativeRoot, true,
                PersistenceParticipantClassification.AUTHORITATIVE),
            PersistenceRootReadiness.Owner.unavailable("derived", derivedRoot, false,
                PersistenceParticipantClassification.DERIVED_CACHE, "Derived output requires startup rebuild")));
        ReSyncPersistenceCoordinator.ReadinessProof proof = coordinator.seal(readiness);
        return new DeferredStartupFixture(coordinator, fence, proof, derived, derivedAvailable);
    }

    private static final class StartupParticipant implements RebindablePersistenceParticipant {
        private final String owner;
        private final String relativeRoot;
        private final PersistenceParticipantClassification classification;
        private final AtomicBoolean available;
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final AtomicInteger flushes = new AtomicInteger();
        private final AtomicInteger resumes = new AtomicInteger();
        private final AtomicInteger healthChecks = new AtomicInteger();
        private final AtomicInteger readinessChecks = new AtomicInteger();
        private Path activeRoot;

        private StartupParticipant(String owner, Path root, String relativeRoot,
                                   PersistenceParticipantClassification classification, AtomicBoolean available) {
            this.owner = owner;
            this.activeRoot = root;
            this.relativeRoot = relativeRoot;
            this.classification = classification;
            this.available = available;
        }

        @Override
        public String owner() {
            return owner;
        }

        @Override
        public Path root() {
            return activeRoot;
        }

        @Override
        public PersistenceParticipantClassification classification() {
            return classification;
        }

        @Override
        public void flush() throws IOException {
            flushes.incrementAndGet();
            requireAvailable();
        }

        @Override
        public void quiesce() {
            open.set(false);
        }

        @Override
        public void resume() {
            resumes.incrementAndGet();
            open.set(true);
        }

        @Override
        public void rebind(Path activeRoot) {
            this.activeRoot = activeRoot.resolve(relativeRoot);
        }

        @Override
        public void healthCheck() throws IOException {
            healthChecks.incrementAndGet();
            requireAvailable();
        }

        @Override
        public void readinessCheck() throws IOException {
            readinessChecks.incrementAndGet();
            requireAvailable();
        }

        private void requireAvailable() throws IOException {
            if (!available.get()) {
                throw new IOException("Participant is unavailable");
            }
        }
    }

    private record DeferredStartupFixture(ReSyncPersistenceCoordinator coordinator, MigrationFence fence,
                                          ReSyncPersistenceCoordinator.ReadinessProof proof,
                                          StartupParticipant derived, AtomicBoolean derivedAvailable) {
    }

}
