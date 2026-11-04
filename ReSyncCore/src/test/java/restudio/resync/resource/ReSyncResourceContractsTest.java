package restudio.resync.resource;

import org.junit.jupiter.api.Test;
import restudio.resync.flow.resource.ResourceNames;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReSyncResourceContractsTest {
    @Test
    void resourceKeyNormalizesTypeAndKeepsTypedIdentity() {
        ReSyncResourceKey flow = new ReSyncResourceKey(" Flow ", "shared");
        ReSyncResourceKey function = new ReSyncResourceKey("function", "shared");

        assertEquals("flow", flow.type());
        assertEquals("shared", flow.id());
        assertThrows(IllegalArgumentException.class, () -> new ReSyncResourceKey(" ", "shared"));
        assertNotEquals(flow, function);
    }

    @Test
    void resourceNamesResolveTypedNamesAndPathsWithoutChangingPermanentIdentity() {
        String first = "r_00000000000000000000000000000001";
        String second = "r_00000000000000000000000000000002";
        ResourceNames names = new ResourceNames("1:create", List.of(
            new ResourceNames.Entry(ResourceNames.key("gui", first), "Décor Menu", "GUIs/Décor Menu.json"),
            new ResourceNames.Entry(ResourceNames.key("gui", second), "Décor Menu", "Shop/Décor Menu.json"),
            new ResourceNames.Entry(ResourceNames.key("flow", first), "Open Shop", "Blueprints/Flows/Open Shop.json")));
        Set<String> ids = Set.of(first, second);

        assertEquals("GUIs/Décor Menu", names.label("gui", first));
        assertEquals(Set.of(first, second), Set.copyOf(names.matches("gui", "décor menu", ids)));
        assertEquals(List.of(second), names.matches("gui", "Shop/Décor Menu", ids));
        assertEquals(List.of(first), names.matches("gui", first, ids));
        assertEquals(List.of(), names.matches("gui", "Open Shop", ids));
        assertEquals(List.of(first), names.matches("gui", "Décor Menu", Set.of(first)));
        assertEquals("Unnamed Resource", ResourceNames.empty().label("gui", first));
        assertEquals("legacy", ResourceNames.empty().label("gui", "legacy"));
        ResourceNames renamed = new ResourceNames("2:rename", List.of(new ResourceNames.Entry(ResourceNames.key("gui", first),
            "New Menu", "Moved/New Menu.json")));
        assertEquals(List.of(), renamed.matches("gui", "Décor Menu", ids));
        assertEquals(List.of(first), renamed.matches("gui", "Moved/New Menu", ids));
        assertEquals(first, renamed.entry(ResourceNames.key("gui", first)).key().id());
        assertNotEquals(names.stamp(), renamed.stamp());
    }

    @Test
    void recipeKindsAreSharedAcrossClientsAndRuntime() {
        assertEquals(RecipeSchema.Kind.SHAPED, RecipeSchema.kind("shaped"));
        assertEquals(RecipeSchema.Kind.LIST, RecipeSchema.kind("campfire_cooking"));
        assertEquals(RecipeSchema.Kind.SMITHING, RecipeSchema.kind("smithing_transform"));
        assertEquals(RecipeSchema.Kind.UNKNOWN, RecipeSchema.kind("custom"));
    }
}
