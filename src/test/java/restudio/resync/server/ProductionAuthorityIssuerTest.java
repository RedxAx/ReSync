package restudio.resync.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.migration.AuthorityUseGrant;
import restudio.resync.migration.ProductionAuthorityBundle;
import restudio.resync.migration.ProductionAuthorityTrustAnchor;
import restudio.resync.flow.catalog.CatalogVersion;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.SnapshotId;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionAuthorityIssuerTest {
    private static final Instant NOW = Instant.parse("2026-08-17T12:00:00Z");

    @Test
    void issuerUsesTheIdentityOwnedAuthorityStore(@TempDir Path temporary) throws Exception {
        Path firstRoot = Files.createDirectories(temporary.resolve("first"));
        ServerIdentityStore firstIdentity = ServerIdentityStore.open(firstRoot.resolve(ServerIdentityStore.FILE_NAME));
        ProductionAuthorityKeyStore firstStore = firstIdentity.productionAuthorityKeyStore();
        ProductionAuthorityIssuer firstIssuer = new ProductionAuthorityIssuer(firstIdentity,
            Clock.fixed(NOW, ZoneOffset.UTC));
        ProductionAuthorityIssuer repeatedIssuer = new ProductionAuthorityIssuer(firstIdentity,
            Clock.fixed(NOW, ZoneOffset.UTC));

        assertSame(firstStore, firstIssuer.authorityStore());
        assertSame(firstStore, repeatedIssuer.authorityStore());
        ProductionAuthorityTrustAnchor anchor = firstIssuer.exportTrustAnchor();
        assertEquals(anchor.publicKey(), firstIdentity.productionAuthoritySigner().signingPublicKey());

        ServerIdentityStore reopenedIdentity = ServerIdentityStore.open(firstRoot.resolve(ServerIdentityStore.FILE_NAME));
        ProductionAuthorityIssuer reopenedIssuer = new ProductionAuthorityIssuer(reopenedIdentity,
            Clock.fixed(NOW, ZoneOffset.UTC));
        assertNotSame(firstStore, reopenedIssuer.authorityStore());

        Path secondRoot = Files.createDirectories(temporary.resolve("second"));
        ServerIdentityStore secondIdentity = ServerIdentityStore.open(secondRoot.resolve(ServerIdentityStore.FILE_NAME));
        ProductionAuthorityIssuer secondIssuer = new ProductionAuthorityIssuer(secondIdentity,
            Clock.fixed(NOW, ZoneOffset.UTC));
        assertNotSame(firstStore, secondIssuer.authorityStore());
        assertNotEquals(firstIdentity.serverId(), secondIdentity.serverId());
    }

    @Test
    void bootstrapMaterialUsesOneVerifiedAnchorForTheTrustedAuthority(@TempDir Path temporary) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("bootstrap-material"));
        ServerIdentityStore identity = ServerIdentityStore.open(root.resolve(ServerIdentityStore.FILE_NAME));
        ProductionAuthorityIssuer issuer = new ProductionAuthorityIssuer(identity, Clock.fixed(NOW, ZoneOffset.UTC));

        ProductionAuthorityIssuer.VerifiedAuthorityMaterial material = issuer.verifiedAuthorityMaterial();

        assertEquals(material.trustAnchor().serverId(), material.trustedAuthority().serverId());
        assertEquals(material.trustAnchor().installAuthorityHash(), material.trustedAuthority().installAuthorityHash());
        assertEquals(material.trustAnchor().publicKey(), material.trustedAuthority().trustedPublicKey());
        assertTrue(material.trustedAuthority().matchesDurableInstall(root));
    }

    @Test
    void sameRootRebindPreservesTheIssuerAndItsGrants(@TempDir Path temporary) throws Exception {
        Fixture fixture = fixture(temporary.resolve("active"));
        ProductionAuthorityKeyStore activeStore = fixture.issuer.authorityStore();

        fixture.identity.quiesce();
        fixture.identity.rebind(fixture.root);
        fixture.identity.resume();

        assertSame(activeStore, fixture.issuer.authorityStore());
        assertSame(activeStore, fixture.identity.productionAuthorityKeyStore());
        assertEquals(activeStore.trustAnchorPath(), fixture.issuer.trustAnchorPath());
        assertEquals(fixture.anchor.canonical(), fixture.issuer.exportTrustAnchor().canonical());
        AuthorityUseGrant grant = fixture.issuer.issueUseGrant(fixture.root, "migration-rebind", "d".repeat(64),
            fixture.planHash, "grant-rebind");
        assertTrue(grant.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-rebind", "d".repeat(64),
            fixture.planHash, NOW));
        assertTrue(Files.isRegularFile(fixture.issuer.grantPath("grant-rebind", fixture.root), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void rejectedRootChangeCannotRedirectInFlightOrSubsequentGrants(@TempDir Path temporary) throws Exception {
        BlockingClock clock = new BlockingClock(NOW);
        Fixture fixture = fixture(temporary.resolve("active"), clock);
        Path candidate = Files.createDirectories(temporary.resolve("candidate"));
        Files.copy(fixture.identity.path(), candidate.resolve(ServerIdentityStore.FILE_NAME));
        Files.copy(fixture.identity.installSignalPath(), candidate.resolve(ServerIdentityStore.INSTALL_SIGNAL_FILE));
        Path anchor = candidate.resolve(ProductionAuthorityKeyStore.TRUST_ANCHOR_RELATIVE_PATH);
        Files.createDirectories(anchor.getParent());
        Files.copy(fixture.issuer.trustAnchorPath(), anchor);
        Files.copy(fixture.root.resolve(ServerIdentityStore.AUTHORITY_FILE), candidate.resolve(ServerIdentityStore.AUTHORITY_FILE));

        var executor = Executors.newFixedThreadPool(2);
        try {
            var pending = executor.submit(() -> fixture.issuer.issueUseGrant(fixture.root, "migration-active",
                "d".repeat(64), fixture.planHash, "grant-active"));
            assertTrue(clock.awaitBlocked());
            var rebind = executor.submit(() -> {
                fixture.identity.quiesce();
                try {
                    IOException rejection = assertThrows(IOException.class, () -> fixture.identity.rebind(candidate));
                    assertEquals("ReSync Install Identity Uses A Fixed Data Root", rejection.getMessage());
                } finally {
                    fixture.identity.resume();
                }
                return null;
            });
            rebind.get(10, TimeUnit.SECONDS);
            clock.release();
            AuthorityUseGrant active = pending.get(10, TimeUnit.SECONDS);
            AuthorityUseGrant next = fixture.issuer.issueUseGrant(fixture.root, "migration-next", "e".repeat(64),
                fixture.planHash, "grant-next");
            assertTrue(active.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-active", "d".repeat(64), fixture.planHash, NOW));
            assertTrue(next.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-next", "e".repeat(64), fixture.planHash, NOW));
            for (AuthorityUseGrant grant : List.of(active, next)) {
                assertTrue(Files.isRegularFile(fixture.issuer.grantPath(grant.grantId(), fixture.root), LinkOption.NOFOLLOW_LINKS));
                assertFalse(Files.exists(fixture.issuer.grantPath(grant.grantId(), candidate), LinkOption.NOFOLLOW_LINKS));
            }
        } finally {
            clock.release();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void issuesAnExactShortLivedGrantWithoutPrivateMaterial(@TempDir Path temporary) throws Exception {
        Fixture fixture = fixture(temporary.resolve("source"));
        AuthorityUseGrant grant = fixture.issuer.issueUseGrant(fixture.root, "migration-a", "d".repeat(64),
            fixture.planHash, "grant-a");
        assertTrue(grant.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-a", "d".repeat(64),
            fixture.planHash, NOW));
        assertEquals(fixture.bundle.bundleHash(), grant.bundleHash());
        assertEquals(fixture.bundle.snapshotId(), grant.snapshotId());
        assertEquals(fixture.issuer.grantPath("grant-a", fixture.root), fixture.issuer.grantPath("grant-a", fixture.root));
        assertTrue(Files.isRegularFile(fixture.issuer.grantPath("grant-a", fixture.root), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.readString(fixture.issuer.trustAnchorPath()).contains("private-key"));
        assertFalse(Files.readString(fixture.issuer.grantPath("grant-a", fixture.root)).contains("private-key"));
        assertEquals(NOW.plus(ProductionAuthorityIssuer.MAX_GRANT_LIFETIME), grant.expiresAt());
        assertEquals(grant, fixture.issuer.issueUseGrant(fixture.root, "migration-a", "d".repeat(64),
            fixture.planHash, "grant-a"));
    }

    @Test
    void rejectsForeignSourceBundleAndLongExpiry(@TempDir Path temporary) throws Exception {
        Fixture fixture = fixture(temporary.resolve("source"));
        Fixture foreign = fixture(temporary.resolve("foreign"));
        assertThrows(Exception.class, () -> fixture.issuer.issueUseGrant(foreign.root, "migration-a", "d".repeat(64),
            fixture.planHash, "foreign-grant"));
        assertThrows(IllegalArgumentException.class, () -> fixture.issuer.issueUseGrant(fixture.root, "migration-a",
            "d".repeat(64), fixture.planHash, "long-grant", Duration.ofMinutes(6)));
    }

    @Test
    void grantBindsPathMigrationInvocationAndPlan(@TempDir Path temporary) throws Exception {
        Fixture fixture = fixture(temporary.resolve("source"));
        AuthorityUseGrant grant = fixture.issuer.issueUseGrant(fixture.root, "migration-a", "d".repeat(64),
            fixture.planHash, "binding-grant");
        Path foreign = Files.createDirectory(temporary.resolve("other"));
        assertFalse(grant.verify(fixture.anchor, fixture.bundle, foreign, "migration-a", "d".repeat(64),
            fixture.planHash, NOW));
        assertFalse(grant.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-b", "d".repeat(64),
            fixture.planHash, NOW));
        assertFalse(grant.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-a", "e".repeat(64),
            fixture.planHash, NOW));
        assertFalse(grant.verify(fixture.anchor, fixture.bundle, fixture.root, "migration-a", "d".repeat(64),
            "f".repeat(64), NOW));
    }

    private static Fixture fixture(Path root) throws Exception {
        return fixture(root, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Fixture fixture(Path root, Clock clock) throws Exception {
        Files.createDirectories(root);
        ServerIdentityStore identity = ServerIdentityStore.open(root.resolve(ServerIdentityStore.FILE_NAME));
        ProductionAuthorityIssuer issuer = new ProductionAuthorityIssuer(identity, clock);
        ProductionAuthorityTrustAnchor anchor = issuer.exportTrustAnchor();
        ProductionAuthorityBundle bundle = ProductionAuthorityBundle.create(identity.productionAuthoritySigner(), anchor,
            SnapshotId.deterministic("issuer-test-snapshot"), NOW, ContentHash.of("a".repeat(64)), 1,
            new CatalogVersion(1, 0), ContentHash.of("b".repeat(64)), 1, "c".repeat(64), 1);
        bundle.write(ProductionAuthorityBundle.path(root));
        String planHash = AuthorityUseGrant.planPreimageHash(
            "format=1\nplan\n".getBytes(StandardCharsets.UTF_8));
        return new Fixture(root, identity, issuer, anchor, bundle, planHash);
    }

    private record Fixture(Path root, ServerIdentityStore identity, ProductionAuthorityIssuer issuer, ProductionAuthorityTrustAnchor anchor,
                           ProductionAuthorityBundle bundle, String planHash) {
    }

    private static final class BlockingClock extends Clock {
        private final Instant instant;
        private final CountDownLatch blocked = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicBoolean firstRead = new AtomicBoolean(true);

        private BlockingClock(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return ZoneOffset.UTC.equals(zone) ? this : Clock.fixed(instant, zone);
        }

        @Override
        public Instant instant() {
            if (firstRead.compareAndSet(true, false)) {
                blocked.countDown();
                try {
                    released.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Blocking Clock Was Interrupted", exception);
                }
            }
            return instant;
        }

        private boolean awaitBlocked() throws InterruptedException {
            return blocked.await(10, TimeUnit.SECONDS);
        }

        private void release() {
            released.countDown();
        }
    }
}
