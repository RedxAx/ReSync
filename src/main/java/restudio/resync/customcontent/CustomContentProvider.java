package restudio.resync.customcontent;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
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

    record Furniture(ItemStack stack, ItemDisplay.ItemDisplayTransform context, Transformation transform, Display.Billboard billboard, Display.Brightness brightness) {
    }

    record FurnitureHit(RayTraceResult hit, Integer packetId, Vector offset) {}

    default FurnitureHit traceFurniture(Player viewer, Location eye, Vector direction, double blockRange, double entityRange) {
        return null;
    }

    default Furniture furniture(ItemDisplay display, Player viewer) {
        return null;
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

    record Mapping(String kind, String id) {}

    default boolean carrier(Material type) { return !type.isAir(); }

    default Mapping historicalBlock(Location location) {
        String id = identifyBlock(location);
        return id == null ? null : new Mapping("block", id);
    }

    default boolean canRestoreBlock(String id, BlockData data) { return false; }

    default void restoreBlock(Location location, String id, BlockData data) { throw new UnsupportedOperationException(); }

    default void removeBlock(Location location, String id) { throw new UnsupportedOperationException(); }

    default String historicalFurniture(ItemDisplay display) { return null; }

    void markPlacedBlock(Location location, CustomContentDefinition definition);

    void clearPlacedBlock(Location location);
}
