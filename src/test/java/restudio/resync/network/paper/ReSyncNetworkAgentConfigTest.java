package restudio.resync.network.paper;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReSyncNetworkAgentConfigTest {
    @TempDir
    Path directory;

    @Test
    void rejectsAmbiguousOrInvalidHubEndpoints() throws Exception {
        for (String endpoint : new String[]{"ws:///hub", "ws://127.0.0.1:0", "ws://127.0.0.1:70000", "ws://user:secret@127.0.0.1:12442", "ws://127.0.0.1:12442?token=value", "ws://127.0.0.1:12442#hub"}) {
            Files.writeString(directory.resolve("resync.properties"), "network.enabled=true\nnetwork.id=test\nnetwork.node-id=backend\nnetwork.enrollment-token=token\nnetwork.hub-url=" + endpoint + "\n");
            assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory), endpoint);
        }
    }

    @Test
    void loadsLoopbackEnrollmentConfigurationAndPersistsCredential() throws Exception {
        Files.writeString(directory.resolve("resync.properties"), """
            network.enabled=true
            network.chat.enabled=true
            network.chat.channel-mode=ALLOW_LIST
            network.chat.channels=global, Staff
            network.chat.retention-millis=45000
            network.resources.enabled=true
            network.resources.type-mode=DENY_LIST
            network.resources.types=world, CUSTOM_CONTENT
            network.resources.conflict-policy=LOCAL_WINS
            network.path-sync.ids=luckperms,server-settings
            network.path-sync.luckperms.enabled=filtered
            network.path-sync.luckperms.name=LuckPerms
            network.path-sync.luckperms.paths=+plugins%2FLuckPerms,-plugins%2FLuckPerms%2Fcache,+plugins%2FLuckPerms%2Fcache%2Fshared%2Cdata
            network.path-sync.luckperms.conflict-policy=LOCAL_WINS
            network.path-sync.luckperms.command-count=1
            network.path-sync.luckperms.command.0=lp reload
            network.path-sync.server-settings.enabled=false
            network.path-sync.server-settings.name=Server Settings
            network.path-sync.server-settings.paths=server.properties
            network.id=network-one
            network.node-id=lobby-one
            network.display-name=Lobby
            network.hub-url=ws://127.0.0.1:12442
            network.enrollment-token=one-time-token
            network.credential-file=network/node.credential
            network.capacity=100
            network.maximum-frame-bytes=1048576
            network.maximum-payload-bytes=524288
            network.heartbeat-interval-ticks=100
            network.reconnect-delay-ticks=100
            """);

        ReSyncNetworkAgentConfig config = ReSyncNetworkAgentConfig.load(directory);
        NetworkCredentialStore credentialStore = new NetworkCredentialStore(config.credentialFile(), config.credential());
        credentialStore.save("issued-credential");
        ReSyncNetworkAgentConfig reloaded = ReSyncNetworkAgentConfig.load(directory);

        assertTrue(config.enabled());
        assertTrue(config.chatEnabled());
        assertEquals(ReSyncNetworkAgentConfig.SelectionMode.ALLOW_LIST, config.chat().channelMode());
        assertEquals(45000, config.chat().retentionMillis());
        assertTrue(config.chat().includes("GLOBAL"));
        assertTrue(config.chat().includes("staff"));
        assertFalse(config.chat().includes("local"));
        assertTrue(config.resourcesEnabled());
        assertEquals(ReSyncNetworkAgentConfig.SelectionMode.DENY_LIST, config.resources().typeMode());
        assertEquals(ReSyncNetworkAgentConfig.ResourceConflictPolicy.LOCAL_WINS, config.resources().conflictPolicy());
        assertFalse(config.resources().includes("world"));
        assertFalse(config.resources().includes("custom_content"));
        assertTrue(config.resources().includes("chat"));
        assertTrue(config.pathsEnabled());
        assertEquals(2, config.pathSyncs().size());
        var selection = config.pathSyncs().getFirst();
        assertTrue(selection.includes("plugins/LuckPerms/config.yml"));
        assertTrue(selection.includes("plugins/LuckPerms/cache-old/index"));
        assertFalse(selection.includes("plugins/LuckPerms/cache/private"));
        assertTrue(selection.includes("plugins/LuckPerms/cache/shared,data"));
        assertFalse(selection.includes("plugins/Other/config.yml"));
        assertEquals(ReSyncNetworkAgentConfig.ResourceConflictPolicy.LOCAL_WINS, config.pathSyncs().getFirst().conflictPolicy());
        assertEquals("lp reload", config.pathSyncs().getFirst().commands().getFirst());
        assertFalse(config.pathSyncs().get(1).enabled());
        assertEquals("ws://127.0.0.1:12442", config.hubUrl());
        assertEquals(100, config.capacity());
        assertEquals("issued-credential", reloaded.credential());
        assertTrue(Files.exists(directory.resolve("network/node.credential")));

        credentialStore.clear();
        assertFalse(Files.exists(directory.resolve("network/node.credential")));
    }

    @Test
    void loadsStablePropertiesAndMutableCredentialFromSeparateRoots() throws Exception {
        Path operatorRoot = Files.createDirectory(directory.resolve("operator"));
        Path activeRoot = Files.createDirectory(directory.resolve("active"));
        Files.createDirectories(operatorRoot.resolve("network"));
        Files.createDirectories(activeRoot.resolve("network"));
        Files.writeString(operatorRoot.resolve("resync.properties"), """
            network.enabled=true
            network.id=network-one
            network.node-id=lobby-one
            network.hub-url=ws://127.0.0.1:12442
            network.enrollment-token=operator-token
            network.display-name=Operator
            network.credential-file=network/node.credential
            """);
        Files.writeString(activeRoot.resolve("resync.properties"), """
            network.id=active-value
            network.hub-url=ws://10.0.0.10:12442
            """);
        Files.writeString(operatorRoot.resolve("network/node.credential"), "operator-credential");
        Files.writeString(activeRoot.resolve("network/node.credential"), "active-credential");

        ReSyncNetworkAgentConfig config = ReSyncNetworkAgentConfig.load(operatorRoot, activeRoot);

        assertEquals("network-one", config.networkId());
        assertEquals("Operator", config.displayName());
        assertEquals("active-credential", config.credential());
        assertEquals(activeRoot.resolve("network/node.credential").toAbsolutePath().normalize(), config.credentialFile());
    }

    @Test
    void defaultsToDisabledWithoutConfiguration() throws Exception {
        ReSyncNetworkAgentConfig config = ReSyncNetworkAgentConfig.load(directory);

        assertFalse(config.enabled());
        assertFalse(config.chatEnabled());
        assertFalse(config.resourcesEnabled());
        assertFalse(config.pathsEnabled());
        assertEquals(ReSyncNetworkAgentConfig.SelectionMode.ALL, config.chat().channelMode());
        assertEquals(120000, config.chat().retentionMillis());
        assertEquals(ReSyncNetworkAgentConfig.SelectionMode.ALL, config.resources().typeMode());
        assertEquals(ReSyncNetworkAgentConfig.ResourceConflictPolicy.NETWORK_WINS, config.resources().conflictPolicy());

        ReSyncNetworkAgentConfig.ResourcePolicy chatResources = config.resources().withIncluded("CHAT");
        assertTrue(chatResources.enabled());
        assertTrue(chatResources.includes("chat"));
        assertFalse(chatResources.includes("world"));
    }

    @Test
    void rejectsInsecureCrossHostWebSocket() throws Exception {
        Files.writeString(directory.resolve("resync.properties"), """
            network.enabled=true
            network.id=network-one
            network.node-id=lobby-one
            network.hub-url=ws://10.0.0.10:12442
            network.enrollment-token=one-time-token
            """);

        assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory));
    }

    @Test
    void rejectsInvalidNetworkPolicies() throws Exception {
        Files.writeString(directory.resolve("resync.properties"), "network.chat.channel-mode=SOME_CHANNELS");

        assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory));

        Files.writeString(directory.resolve("resync.properties"), """
            network.path-sync.ids=unsafe
            network.path-sync.unsafe.enabled=true
            network.path-sync.unsafe.name=Unsafe
            network.path-sync.unsafe.paths=../secrets
            """);

        assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory));

        Files.writeString(directory.resolve("resync.properties"), """
            network.path-sync.ids=everything
            network.path-sync.everything.enabled=true
            network.path-sync.everything.name=Everything
            network.path-sync.everything.paths=.
            """);

        assertEquals(Set.of("."), ReSyncNetworkAgentConfig.load(directory).pathSyncs().getFirst().entries());

        Files.writeString(directory.resolve("resync.properties"), """
            network.path-sync.ids=everything,plugin
            network.path-sync.everything.enabled=true
            network.path-sync.everything.name=Everything
            network.path-sync.everything.paths=.
            network.path-sync.plugin.enabled=true
            network.path-sync.plugin.name=Plugin
            network.path-sync.plugin.paths=plugins/LuckPerms
            """);

        assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory));

        Files.writeString(directory.resolve("resync.properties"), "network.chat.retention-millis=0");

        assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory));

        Files.writeString(directory.resolve("resync.properties"), "network.chat.retention-millis=31536000001");

        assertThrows(IllegalArgumentException.class, () -> ReSyncNetworkAgentConfig.load(directory));
    }

    @Test
    void rejectsACredentialPathThatIsNotARegularNonSymbolicFile() throws Exception {
        Files.writeString(directory.resolve("resync.properties"), """
            network.credential-file=network/node.credential
            """);
        Files.createDirectories(directory.resolve("network/node.credential"));

        assertThrows(IOException.class, () -> ReSyncNetworkAgentConfig.load(directory));
    }

    @Test
    void rejectsACredentialSymbolicLinkBeforeReadingItsTarget() throws Exception {
        Files.writeString(directory.resolve("resync.properties"), """
            network.credential-file=network/node.credential
            """);
        Files.createDirectories(directory.resolve("network"));
        Path target = directory.resolve("outside-credential");
        Files.writeString(target, "secret");
        try {
            Files.createSymbolicLink(directory.resolve("network/node.credential"), target);
        } catch (UnsupportedOperationException | IOException exception) {
            Assumptions.assumeTrue(false);
        }

        assertThrows(IOException.class, () -> ReSyncNetworkAgentConfig.load(directory));
        assertEquals("secret", Files.readString(target));
    }
}
