package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.migration.PersistenceParticipant;
import restudio.resync.migration.PersistenceParticipantClassification;
import restudio.resync.migration.PersistenceRootReadiness;
import restudio.resync.migration.ProductionAuthorityBundle;
import restudio.resync.migration.ProductionAuthorityBundlePersistenceParticipant;
import restudio.resync.migration.RebindablePersistenceParticipant;
import restudio.resync.migration.ReSyncPersistenceCoordinator;
import restudio.resync.worldgen.WorldGenGeneratedOutputPolicy;
import restudio.resync.worldgen.datapack.WorldGenDatapackInstaller;
import restudio.resync.worldgen.datapack.WorldGenInstalledDatapackCapability;
import restudio.resync.worldgen.datapack.WorldGenInstalledDatapackPersistenceParticipant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReSyncPersistenceTopologyTest {
    @TempDir
    Path temporary;

    @Test
    void registersIdentityAndAuthorityParticipants() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-authority-ownership"));
        ServerIdentityStore identity = ServerIdentityStore.open(dataRoot.resolve(ServerIdentityStore.FILE_NAME));
        ProductionAuthorityBundle.TrustedAuthority trustedAuthority =
            ProductionAuthorityBundle.TrustedAuthority.from(dataRoot, identity.productionAuthoritySigner());
        ProductionAuthorityBundlePersistenceParticipant authority =
            new ProductionAuthorityBundlePersistenceParticipant(dataRoot, trustedAuthority, false, false);

        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.requiredForRestore(ServerIdentityStore.OWNER, identity.root(), identity),
                ReSyncPersistenceTopology.derivedCache(
                    ProductionAuthorityBundlePersistenceParticipant.OWNER, authority.root(), authority)));

        assertTrue(result.sealed(), result.unavailableReasons().toString());
        assertEquals(List.of(ProductionAuthorityBundlePersistenceParticipant.OWNER, ServerIdentityStore.OWNER),
            result.registeredOwners());
        assertTrue(result.unavailableOwners().isEmpty());
        assertTrue(coordinator.sealed());
        ReSyncPersistenceCoordinator.ReadinessProof proof = coordinator
            .currentValidatedReadinessProof(result.readiness()).orElseThrow();
        assertEquals(1L, proof.topologyEpoch());
        assertEquals(0L, proof.derivationGeneration());
    }

    @Test
    void registersExistingRestoreSafeParticipantAndSeals() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.requiredForRestore("runtime.state", stateRoot, restoreSafeParticipant("runtime.state", dataRoot, stateRoot)))
        );

        assertTrue(result.sealed());
        assertEquals(List.of("runtime.state"), result.registeredOwners());
        assertTrue(result.unavailableOwners().isEmpty());
        assertTrue(coordinator.sealed());
        assertTrue(coordinator.restoreReady());
    }

    @Test
    void retainsExistingParticipantIdentityAndRegistersEveryMissingOwner() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-batched-registration"));
        Path existingRoot = Files.createDirectory(dataRoot.resolve("existing"));
        Path firstRoot = Files.createDirectory(dataRoot.resolve("first"));
        Path secondRoot = Files.createDirectory(dataRoot.resolve("second"));
        PersistenceParticipant existing = implicitParticipant("existing", existingRoot);
        PersistenceParticipant first = implicitParticipant("first", firstRoot);
        PersistenceParticipant second = implicitParticipant("second", secondRoot);
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        coordinator.register(existing);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.safeNoOp("second", secondRoot, second),
                ReSyncPersistenceTopology.safeNoOp("existing", existingRoot, existing),
                ReSyncPersistenceTopology.safeNoOp("first", firstRoot, first)));

        assertTrue(result.sealed(), result.unavailableReasons().toString());
        assertEquals(List.of("existing", "first", "second"), result.registeredOwners());
        assertEquals(List.of("existing", "first", "second"), coordinator.registeredParticipants().stream()
            .map(PersistenceParticipant::owner).toList());
        coordinator.requireRegisteredParticipant(existing);
        coordinator.requireRegisteredParticipant(first);
        coordinator.requireRegisteredParticipant(second);
    }

    @Test
    void leavesCoordinatorOpenWhenRequiredRootIsMissing() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        Path missingRoot = dataRoot.resolve("missing");
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.required("runtime.state", missingRoot, explicitParticipant("runtime.state", missingRoot)))
        );

        assertFalse(result.sealed());
        assertEquals(List.of("runtime.state"), result.unavailableOwners());
        assertFalse(coordinator.sealed());
        assertTrue(coordinator.registeredParticipants().isEmpty());
    }

    @Test
    void registersARebindableRegularFileParticipantWithoutClaimingItsParentDirectory() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-file-root"));
        Path configurationFile = dataRoot.resolve("config.properties");
        Files.writeString(configurationFile, "resync.enabled=true\n");
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(coordinator, dataRoot, List.of(ReSyncPersistenceTopology.requiredForRestore(
                "resync.configuration", configurationFile, restoreSafeParticipant("resync.configuration", dataRoot, configurationFile))));

        assertTrue(result.sealed());
        assertEquals(List.of("resync.configuration"), result.registeredOwners());
        assertTrue(result.unavailableOwners().isEmpty());
        assertEquals(List.of("resync.configuration"), coordinator.registeredParticipants().stream()
            .map(PersistenceParticipant::owner).toList());
    }

    @Test
    void leavesCoordinatorOpenWhenRequiredRootHasNoBoundParticipant() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        Path missingRoot = dataRoot.resolve("runtime");
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.required("resync.runtime", missingRoot, null))
        );

        assertFalse(result.sealed());
        assertEquals(List.of("resync.runtime"), result.unavailableOwners());
        assertTrue(result.registeredOwners().isEmpty());
        assertFalse(coordinator.sealed());
        assertTrue(coordinator.registeredParticipants().isEmpty());
    }

    @Test
    void classifiesUnavailableGeneratedOutputAsOptionalDerivedCache() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-derived-cache"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        Path generatedRoot = dataRoot.resolve("worldgen").resolve("generated");
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.safeNoOp("runtime.state", stateRoot, implicitParticipant("runtime.state", stateRoot)),
                ReSyncPersistenceTopology.derivedUnavailable("resync.worldgen.generated", generatedRoot,
                    "WorldGen generated output will be rebuilt")));

        assertTrue(result.sealed());
        PersistenceRootReadiness.Owner owner = result.readiness().owner("resync.worldgen.generated");
        assertEquals(PersistenceParticipantClassification.DERIVED_CACHE, owner.classification());
        assertFalse(owner.required());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE, owner.state());
        assertTrue(result.readiness().complete());
    }

    @Test
    void sealsRestoreSafeTopologyWithUnregisteredOptionalDerivedOwner() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-derived-absent"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        Path generatedRoot = dataRoot.resolve("worldgen").resolve("generated");
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        RebindablePersistenceParticipant state = restoreSafeParticipant("runtime.state", dataRoot, stateRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.requiredForRestore(state.owner(), state.root(), state),
                ReSyncPersistenceTopology.derivedUnavailable("runtime.optional", generatedRoot,
                    "Optional derived owner is not installed")));

        assertTrue(result.sealed());
        assertTrue(coordinator.sealed());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE,
            result.readiness().owner("runtime.optional").state());
        assertTrue(coordinator.currentValidatedReadinessProof(result.readiness()).isPresent());
    }

    @Test
    void refreshesAllLiveParticipantsWhilePreservingReadinessMetadataAndInventory() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-refresh"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        Path derivedRoot = Files.createDirectory(dataRoot.resolve("derived"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        RefreshParticipant state = new RefreshParticipant("runtime.state", stateRoot,
            PersistenceParticipantClassification.AUTHORITATIVE);
        RefreshParticipant derived = new RefreshParticipant("runtime.derived", derivedRoot,
            PersistenceParticipantClassification.DERIVED_CACHE);
        PersistenceRootReadiness.UncoveredWriter writer = PersistenceRootReadiness.UncoveredWriter.externalAffected(
            "external.writer", temporary.resolve("external-writer"), "External writer remains outside persistence", "operator");

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(coordinator, dataRoot, List.of(
                ReSyncPersistenceTopology.requiredForRestore(state.owner(), state.root(), state),
                ReSyncPersistenceTopology.derivedUnavailable(derived.owner(), derived.root(), derived, "Derived output is pending")));

        ReSyncPersistenceTopology.Registration refreshed = ReSyncPersistenceTopology.refresh(coordinator, registration);

        assertTrue(refreshed.sealed());
        assertEquals(PersistenceRootReadiness.State.REGISTERED, refreshed.readiness().owner(state.owner()).state());
        assertTrue(refreshed.readiness().owner(state.owner()).required());
        assertEquals(PersistenceParticipantClassification.AUTHORITATIVE,
            refreshed.readiness().owner(state.owner()).classification());
        assertEquals(PersistenceRootReadiness.State.REGISTERED, refreshed.readiness().owner(derived.owner()).state());
        assertFalse(refreshed.readiness().owner(derived.owner()).required());
        assertEquals(PersistenceParticipantClassification.DERIVED_CACHE,
            refreshed.readiness().owner(derived.owner()).classification());
        assertEquals(registration.readiness().uncoveredWriters(), refreshed.readiness().uncoveredWriters());
        assertEquals(registration.readiness().externalInputs(), refreshed.readiness().externalInputs());
    }

    @Test
    void refreshesLiveParticipantRootsForFutureAuthorityComparisons() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-refresh-root"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        Path movedRoot = Files.createDirectory(dataRoot.resolve("moved-state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        RefreshParticipant state = new RefreshParticipant("runtime.state", stateRoot,
            PersistenceParticipantClassification.AUTHORITATIVE);
        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.requiredForRestore(state.owner(), state.root(), state)));

        state.move(movedRoot);
        ReSyncPersistenceTopology.Registration refreshed = ReSyncPersistenceTopology.refresh(coordinator, registration);

        assertEquals(movedRoot, refreshed.readiness().owner(state.owner()).root());
        assertEquals(PersistenceRootReadiness.State.REGISTERED, refreshed.readiness().owner(state.owner()).state());
    }

    @Test
    void refreshesUnavailableStateAndReasonFromLiveParticipants() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-refresh-failure"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        RefreshParticipant state = new RefreshParticipant("runtime.state", stateRoot,
            PersistenceParticipantClassification.AUTHORITATIVE);
        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.requiredForRestore(state.owner(), state.root(), state)));

        state.fail("Live participant health failed");
        ReSyncPersistenceTopology.Registration refreshed = ReSyncPersistenceTopology.refresh(coordinator, registration);

        PersistenceRootReadiness.Owner owner = refreshed.readiness().owner(state.owner());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE, owner.state());
        assertEquals("Live participant health failed", owner.reason());
        assertEquals(List.of(state.owner()), refreshed.unavailableOwners());
        assertEquals("Live participant health failed", refreshed.unavailableReasons().get(state.owner()));
    }

    @Test
    void retainsUnavailableDerivedParticipantForLifecycleWithoutReportingReadiness() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-derived-lifecycle"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        Path generatedRoot = Files.createDirectories(dataRoot.resolve("worldgen").resolve("generated"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        PersistenceParticipant participant = derivedParticipant("resync.worldgen.generated", generatedRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.safeNoOp("runtime.state", stateRoot, implicitParticipant("runtime.state", stateRoot)),
                ReSyncPersistenceTopology.derivedUnavailable(participant.owner(), generatedRoot, participant,
                    "WorldGen generated output will be rebuilt")));

        assertTrue(result.sealed());
        assertFalse(result.registeredOwners().contains(participant.owner()));
        assertTrue(result.unavailableOwners().contains(participant.owner()));
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE, result.readiness().owner(participant.owner()).state());
        assertTrue(coordinator.registeredParticipants().stream().anyMatch(registered -> registered == participant));
    }

    @Test
    void registersAnUnavailableDerivedBindingWithoutReportingItAsReady() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-derived-participant"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        Path generatedRoot = Files.createDirectories(dataRoot.resolve("worldgen").resolve("generated"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.safeNoOp("runtime.state", stateRoot, implicitParticipant("runtime.state", stateRoot)),
                ReSyncPersistenceTopology.derivedUnavailable(
                    WorldGenGeneratedOutputPolicy.OWNER, generatedRoot, "WorldGen rebuild recipe is unavailable")));

        assertTrue(result.sealed());
        assertEquals(List.of("runtime.state"), result.registeredOwners());
        assertEquals(List.of(WorldGenGeneratedOutputPolicy.OWNER), result.unavailableOwners());
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE,
            result.readiness().owner(WorldGenGeneratedOutputPolicy.OWNER).state());
        assertTrue(coordinator.registeredParticipants().stream()
            .noneMatch(participant -> participant.owner().equals(WorldGenGeneratedOutputPolicy.OWNER)));
        assertFalse(coordinator.restoreReady());
        coordinator.close();
    }

    @Test
    void bindsInstalledDatapackLifecycleToItsSharedCapabilityOwner() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-installed-datapack"));
        Path worlds = Files.createDirectory(temporary.resolve("worlds"));
        WorldGenDatapackInstaller installer = new WorldGenDatapackInstaller(
            worlds, "26.2", ignored -> false, WorldGenDatapackInstaller.DirectoryDurability.noop());
        WorldGenInstalledDatapackPersistenceParticipant participant =
            new WorldGenInstalledDatapackPersistenceParticipant(dataRoot, installer);
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(
                ReSyncPersistenceTopology.safeNoOp("runtime.state", stateRoot, implicitParticipant("runtime.state", stateRoot)),
                ReSyncPersistenceTopology.derivedCache(WorldGenInstalledDatapackCapability.OWNER, participant.root(), participant)));

        assertTrue(result.sealed());
        assertEquals(WorldGenInstalledDatapackCapability.OWNER, participant.owner());
        assertTrue(result.registeredOwners().contains(WorldGenInstalledDatapackCapability.OWNER));
        assertTrue(coordinator.participants().participants().stream()
            .anyMatch(registered -> registered == participant
                && registered.owner().equals(WorldGenInstalledDatapackCapability.OWNER)
                && registered.root().equals(participant.root())));
        coordinator.close();
    }

    @Test
    void recordsWhyAnExplicitlyUnavailableParticipantCannotSealTheCoordinator() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.unavailable(
                "resync.network", dataRoot.resolve("network"), "Live services cannot atomically rebind"))
        );

        assertFalse(result.sealed());
        assertEquals(List.of("resync.network"), result.unavailableOwners());
        assertEquals("Live services cannot atomically rebind", result.unavailableReasons().get("resync.network"));
        assertTrue(coordinator.registeredParticipants().isEmpty());
    }

    @Test
    void refreshPreservesRequiredRegistrationFailure() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync-refresh-required-gap"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);
        PersistenceParticipant participant = explicitParticipant("runtime.state", stateRoot);
        coordinator.register(participant);

        ReSyncPersistenceTopology.Registration registration = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.requiredForRestore("runtime.state", stateRoot, participant))
        );
        ReSyncPersistenceTopology.Registration refreshed = ReSyncPersistenceTopology.refresh(coordinator, registration);

        assertFalse(refreshed.sealed());
        assertEquals(List.of("runtime.state"), refreshed.unavailableOwners());
        assertEquals("Participant Does Not Prove Atomic Rebind", refreshed.unavailableReasons().get("runtime.state"));
        assertEquals(PersistenceRootReadiness.State.UNAVAILABLE,
            refreshed.readiness().owner("runtime.state").state());
    }

    @Test
    void permitsAnExplicitlyApprovedNoOpOnlyForTheDeclaredBinding() throws Exception {
        Path dataRoot = Files.createDirectory(temporary.resolve("resync"));
        Path stateRoot = Files.createDirectory(dataRoot.resolve("state"));
        ReSyncPersistenceCoordinator coordinator = coordinator(dataRoot);

        ReSyncPersistenceTopology.Registration result = ReSyncPersistenceTopology.register(
            coordinator,
            dataRoot,
            List.of(ReSyncPersistenceTopology.safeNoOp("runtime.state", stateRoot, implicitParticipant("runtime.state", stateRoot)))
        );

        assertTrue(result.sealed());
        assertEquals(List.of("runtime.state"), result.registeredOwners());
        assertTrue(result.unavailableOwners().isEmpty());
        assertTrue(coordinator.currentValidatedReadinessProof(result.readiness()).isEmpty());
        assertFalse(coordinator.restoreReady());
    }

    private ReSyncPersistenceCoordinator coordinator(Path dataRoot) throws IOException {
        return new ReSyncPersistenceCoordinator(dataRoot, false);
    }

    private Properties properties(String key, String value) {
        Properties properties = new Properties();
        properties.setProperty(key, value);
        return properties;
    }

    private RebindablePersistenceParticipant restoreSafeParticipant(String owner, Path scopeRoot, Path root) {
        Path normalizedScope = scopeRoot.toAbsolutePath().normalize();
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path relative = normalizedScope.relativize(normalizedRoot);
        return new RebindablePersistenceParticipant() {
            private Path activeRoot = normalizedRoot;

            @Override
            public String owner() {
                return owner;
            }

            @Override
            public Path root() {
                return activeRoot;
            }

            @Override
            public void flush() {
            }

            @Override
            public void quiesce() {
            }

            @Override
            public void resume() {
            }

            @Override
            public void rebind(Path activeRoot) {
                this.activeRoot = activeRoot.resolve(relative).normalize();
            }

            @Override
            public void healthCheck() {
            }
        };
    }

    private PersistenceParticipant explicitParticipant(String owner, Path root) {
        return new PersistenceParticipant() {
            @Override
            public String owner() {
                return owner;
            }

            @Override
            public Path root() {
                return root;
            }

            @Override
            public void flush() {
            }

            @Override
            public void quiesce() {
            }

            @Override
            public void resume() {
            }

            @Override
            public void rebind(Path activeRoot) {
            }

            @Override
            public void healthCheck() {
            }
        };
    }

    private PersistenceParticipant derivedParticipant(String owner, Path root) {
        return new PersistenceParticipant() {
            @Override
            public String owner() {
                return owner;
            }

            @Override
            public Path root() {
                return root;
            }

            @Override
            public PersistenceParticipantClassification classification() {
                return PersistenceParticipantClassification.DERIVED_CACHE;
            }

            @Override
            public void flush() {
            }

            @Override
            public void quiesce() {
            }

            @Override
            public void resume() {
            }

            @Override
            public void rebind(Path activeRoot) {
            }

            @Override
            public void healthCheck() {
            }
        };
    }

    private PersistenceParticipant implicitParticipant(String owner, Path root) {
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

    private static final class RefreshParticipant implements RebindablePersistenceParticipant {
        private final String owner;
        private final Path scopeRoot;
        private final Path relativeRoot;
        private final PersistenceParticipantClassification classification;
        private Path root;
        private String failure = "";

        private RefreshParticipant(String owner, Path root, PersistenceParticipantClassification classification) {
            this.owner = owner;
            this.root = root.toAbsolutePath().normalize();
            this.scopeRoot = this.root.getParent();
            this.relativeRoot = scopeRoot.relativize(this.root);
            this.classification = classification;
        }

        @Override
        public String owner() {
            return owner;
        }

        @Override
        public Path root() {
            return root;
        }

        @Override
        public PersistenceParticipantClassification classification() {
            return classification;
        }

        @Override
        public void flush() {
        }

        @Override
        public void quiesce() {
        }

        @Override
        public void resume() {
        }

        @Override
        public void rebind(Path activeRoot) {
            root = activeRoot.resolve(relativeRoot).normalize();
        }

        @Override
        public void healthCheck() throws IOException {
            if (!failure.isBlank()) {
                throw new IOException(failure);
            }
        }

        private void move(Path nextRoot) {
            root = nextRoot.toAbsolutePath().normalize();
        }

        private void fail(String reason) {
            failure = reason;
        }
    }

}
