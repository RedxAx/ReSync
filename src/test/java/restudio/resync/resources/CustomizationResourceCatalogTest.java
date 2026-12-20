package restudio.resync.resources;

import org.junit.jupiter.api.Test;
import restudio.resync.customization.ReSyncJsonResourceStorage;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomizationResourceCatalogTest {
    @Test
    void customizationResourcePacketsAreReservedAndUnique() {
        Set<Byte> packets = new HashSet<>();
        for (ReSyncManagedResource resource : ReSyncResourceCatalog.all()) {
            if (resource.flowPackets() == null) {
                continue;
            }
            assertTrue(packets.add(resource.flowPackets().request()), resource.typeId() + " request");
            assertTrue(packets.add(resource.flowPackets().listRequest()), resource.typeId() + " list request");
            assertTrue(packets.add(resource.flowPackets().data()), resource.typeId() + " data");
            assertTrue(packets.add(resource.flowPackets().list()), resource.typeId() + " list");
            assertTrue(packets.add(resource.flowPackets().save()), resource.typeId() + " save");
            assertTrue(packets.add(resource.flowPackets().delete()), resource.typeId() + " delete");
            assertTrue(packets.add(resource.flowPackets().saveAck()), resource.typeId() + " save ack");
        }
    }

    @Test
    void planResourceTypesRegisterExpectedFlowPackets() {
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xA8));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xAD));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xB3));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xB4));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xBA));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0x67));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0x6D));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xBD));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xCA));
        assertNotNull(ReSyncResourceCatalog.byFlowPacket((byte) 0xD1));
    }

    @Test
    void chatProfilesUseTheSharedJsonResourceLifecycle() {
        ReSyncManagedResource chat = ReSyncResourceCatalog.byType(ReSyncResourceCatalog.CHAT);

        assertNotNull(chat);
        assertTrue(chat.jsonStorageSupported());
        assertTrue(ReSyncJsonResourceStorage.resourceTypesStatic().contains(ReSyncResourceCatalog.CHAT));
    }
}
