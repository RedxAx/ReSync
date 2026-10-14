package restudio.resync.server;

import org.junit.jupiter.api.Test;
import restudio.resync.api.OptionCatalogItem;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;
import restudio.resync.flow.type.TypedValue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CoreOptionCatalogSupportTest {
    private static final ServerId SERVER = new ServerId(UUID.randomUUID());

    @Test
    void registeredEnumOptionsPreserveTheirTypedCatalogIdentity() {
        for (String typeId : List.of("material", "difficulty", "gamemode", "entity_type", "display_slot", "text_decoration")) {
            TypeExpr type = TypeExpr.named(TypeReference.of("builtin", typeId));
            for (String identity : List.of("stone", "any")) {
                assertEquals(TypedValue.value(type, identity),
                    CoreOptionCatalogSupport.value(type, SERVER, new OptionCatalogItem(identity)));
            }
        }
    }

    @Test
    void unsupportedAndNonScalarTypesRemainRejected() {
        for (TypeExpr type : List.of(
            TypeExpr.named(TypeReference.of("builtin", "unknown")),
            TypeExpr.named(TypeReference.of("builtin", "location")),
            TypeExpr.named(TypeReference.of("builtin", "itemstack")),
            TypeExpr.named(TypeReference.of("other", "material")),
            TypeExpr.list(TypeExpr.named(TypeReference.of("builtin", "material"))))) {
            assertThrows(OptionQueryAuthority.Rejected.class,
                () -> CoreOptionCatalogSupport.value(type, SERVER, new OptionCatalogItem("stone")));
        }
    }

    @Test
    void preparedTypedOptionsRequireExactMaterialAndServerAuthority() {
        TypeExpr itemType = TypeExpr.named(TypeReference.of("builtin", "itemstack"));
        TypedValue snapshot = TypedValue.value(itemType, Map.of("format", "paper-item-v1", "data", "AA==", "material", "STONE", "amount", 1));
        OptionCatalogItem item = new OptionCatalogItem("stone", "Stone", "Stone Item", "stone", "Items", Map.of(), snapshot);
        assertEquals(snapshot, CoreOptionCatalogSupport.value(itemType, SERVER, item));
        assertThrows(OptionQueryAuthority.Rejected.class, () -> CoreOptionCatalogSupport.value(
            TypeExpr.named(TypeReference.of("builtin", "string")), SERVER, item));
        assertThrows(OptionQueryAuthority.Rejected.class, () -> CoreOptionCatalogSupport.value(itemType, SERVER,
            new OptionCatalogItem("stone", "Stone", "Stone Item", "", "", Map.of(), TypedValue.value(itemType, "STONE"))));
        TypeExpr resourceType = TypeExpr.resource(TypeReference.of("restudio.resync", "flow"));
        ServerResourceLocator foreign = new ServerResourceLocator(new ServerId(UUID.randomUUID()),
            ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of("flow")), "example");
        TypedValue nested = TypedValue.value(TypeExpr.list(resourceType), List.of(foreign));
        assertThrows(OptionQueryAuthority.Rejected.class, () -> CoreOptionCatalogSupport.value(nested.type(), SERVER,
            new OptionCatalogItem("foreign", "Foreign", "Foreign Resource", "", "", Map.of(), nested)));
    }

    @Test
    void primitiveOptionsStillRequireCanonicalValues() {
        for (String[] invalid : List.of(new String[]{"boolean", "yes"}, new String[]{"integer", "01"},
            new String[]{"number", "1.0"}, new String[]{"uuid", "invalid"})) {
            TypeExpr type = TypeExpr.named(TypeReference.of("builtin", invalid[0]));
            assertThrows(OptionQueryAuthority.Rejected.class,
                () -> CoreOptionCatalogSupport.value(type, SERVER, new OptionCatalogItem(invalid[1])));
        }
    }
}
