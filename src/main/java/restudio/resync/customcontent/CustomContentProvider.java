package restudio.resync.customcontent;

import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;
import restudio.flow.data.CustomContentDefinition;

import java.util.List;

public interface CustomContentProvider {
    String getId();

    boolean isAvailable();

    ItemStack createItem(CustomContentDefinition definition, int amount);

    default List<String> itemIds() {
        return List.of();
    }

    default List<String> blockIds() {
        return List.of();
    }

    default List<String> furnitureIds() {
        return List.of();
    }

    default List<String> armorIds() {
        return List.of();
    }

    default ItemStack createExternalItem(String itemId, int amount) {
        return null;
    }

    default long itemCatalogRevision() {
        return 0L;
    }

    default boolean matchesExternalItem(ItemStack item, String itemId) {
        return false;
    }

    default boolean matchesExternalBlock(Location location, String blockId) {
        return false;
    }

    String identifyItem(ItemStack item);

    String identifyBlock(Location location);

    void markPlacedBlock(Location location, CustomContentDefinition definition);

    void clearPlacedBlock(Location location);
}
