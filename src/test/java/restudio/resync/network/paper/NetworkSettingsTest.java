package restudio.resync.network.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkSettingsTest {
    @TempDir
    Path plugins;

    @Test
    void preservesOnlyMatchingGeneratedSettingsBeforeFreshBootstrap() throws Exception {
        Path operator = Files.createDirectory(plugins.resolve("ReSync"));
        Path coordination = plugins.resolve(".resync-coordination");
        String previous = "network.enabled=true\nnetwork.id=network\nnetwork.node-id=lobby\nnetwork.enrollment-token=old-token\n";
        Files.writeString(operator.resolve("resync.properties"), previous);
        Files.writeString(plugins.resolve(NetworkSettings.FILE_NAME), "network.config-version=1\nnetwork.id=network\nnetwork.node-id=lobby\nnetwork.enabled=false\n");

        NetworkSettings.prepareBootstrap(operator, coordination);

        assertFalse(Files.exists(operator));
        assertEquals(previous, Files.readString(plugins.resolve(NetworkSettings.LEGACY_FILE_NAME)));
        assertFalse(ReSyncNetworkAgentConfig.load(operator).enabled());
        NetworkSettings.prepareBootstrap(operator, coordination);
        assertEquals(previous, Files.readString(plugins.resolve(NetworkSettings.LEGACY_FILE_NAME)));
    }

    @Test
    void neverMovesActualLegacyDataOrSettingsForAnotherNetwork() throws Exception {
        Path operator = Files.createDirectory(plugins.resolve("ReSync"));
        Path coordination = plugins.resolve(".resync-coordination");
        String previous = "network.id=old-network\nnetwork.node-id=lobby\n";
        Files.writeString(operator.resolve("resync.properties"), previous);
        Files.writeString(plugins.resolve(NetworkSettings.FILE_NAME), "network.config-version=1\nnetwork.id=new-network\nnetwork.node-id=lobby\n");
        NetworkSettings.prepareBootstrap(operator, coordination);
        assertEquals(previous, Files.readString(operator.resolve("resync.properties")));
        assertEquals(previous, Files.readString(operator.resolve("resync.properties")));
        assertEquals("network.config-version=1\nnetwork.id=new-network\nnetwork.node-id=lobby\n",
            Files.readString(plugins.resolve(NetworkSettings.FILE_NAME)));

        Files.writeString(plugins.resolve(NetworkSettings.FILE_NAME), "network.config-version=1\nnetwork.id=old-network\nnetwork.node-id=lobby\n");
        Files.writeString(operator.resolve("resync.properties"), previous + "enabled=true\n");
        NetworkSettings.prepareBootstrap(operator, coordination);
        assertTrue(Files.readString(operator.resolve("resync.properties")).contains("enabled=true"));
        Files.writeString(operator.resolve("resync.properties"), previous);
        Files.createDirectory(coordination);
        NetworkSettings.prepareBootstrap(operator, coordination);
        assertEquals(previous, Files.readString(operator.resolve("resync.properties")));
        Files.delete(coordination);
        Files.createDirectory(operator.resolve("assets"));
        NetworkSettings.prepareBootstrap(operator, coordination);
        assertTrue(Files.exists(operator.resolve("assets")));
        assertFalse(Files.exists(plugins.resolve(NetworkSettings.LEGACY_FILE_NAME)));
        assertTrue(Files.isDirectory(operator.resolve("assets")));
        Path legacy = operator.resolve("assets/legacy.json");
        Files.writeString(legacy, "preserve");
        NetworkSettings.prepareBootstrap(operator, coordination);
        assertEquals("preserve", Files.readString(legacy));
        assertEquals(previous, Files.readString(operator.resolve("resync.properties")));
        assertFalse(Files.exists(plugins.resolve(NetworkSettings.LEGACY_FILE_NAME)));
    }

    @Test
    void managedSettingsReplaceLegacySettingsWithoutResurrectingRemovedValues() throws Exception {
        Path operator = Files.createDirectory(plugins.resolve("ReSync"));
        Files.writeString(operator.resolve("resync.properties"), "network.enabled=true\nnetwork.id=old-network\nnetwork.enrollment-token=old-token\n");
        assertEquals("old-network", NetworkSettings.load(operator).getProperty("network.id"));
        Files.writeString(plugins.resolve(NetworkSettings.FILE_NAME), "network.config-version=1\nnetwork.enabled=false\n");

        ReSyncNetworkAgentConfig disabled = ReSyncNetworkAgentConfig.load(operator);
        assertFalse(disabled.enabled());
        assertEquals("", disabled.networkId());
        assertEquals("", disabled.enrollmentToken());
    }

    @Test
    void rejectsUnsupportedUnboundedAndLinkedManagedSettings() throws Exception {
        Path operator = plugins.resolve("ReSync");
        Path managed = plugins.resolve(NetworkSettings.FILE_NAME);
        Files.writeString(managed, "network.config-version=2\n");
        assertThrows(IOException.class, () -> NetworkSettings.load(operator));
        Files.writeString(managed, "network.config-version=1\nother.setting=value\n");
        assertThrows(IOException.class, () -> NetworkSettings.load(operator));
        Files.writeString(managed, "x".repeat(1_048_577));
        assertThrows(IOException.class, () -> NetworkSettings.load(operator));
        Files.delete(managed);
        Path original = plugins.resolve("original.properties");
        Files.writeString(original, "network.enabled=false\n");
        Files.createSymbolicLink(managed, original);
        assertThrows(IOException.class, () -> NetworkSettings.load(operator));
        assertEquals("network.enabled=false\n", Files.readString(original));
    }
}
