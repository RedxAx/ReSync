package restudio.resync.customcontent;

import com.nexomc.nexo.api.NexoBlocks;
import com.nexomc.nexo.api.NexoFurniture;
import com.nexomc.nexo.api.NexoItems;
import com.nexomc.nexo.api.events.NexoItemsLoadedEvent;
import com.nexomc.nexo.items.ItemBuilder;
import com.nexomc.nexo.mechanics.custom_block.CustomBlockMechanic;
import com.nexomc.nexo.mechanics.furniture.FurnitureMechanic;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import restudio.flow.data.CustomContentDefinition;
import restudio.resync.Log;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class NexoContentProvider implements CustomContentProvider, Listener {
    private static final Method ITEM_OVERRIDE = itemOverride();
    private static final Quaternionf IDENTITY = new Quaternionf();
    private static final Vector3f ZERO = new Vector3f();
    private static final Vector3f UNIT = new Vector3f(1);
    private final CustomContentStorage contentStorage;
    private final VanillaContentProvider vanillaProvider;
    private Object itemRegistry;
    private long itemRevision;

    public NexoContentProvider(CustomContentStorage contentStorage, VanillaContentProvider vanillaProvider) {
        this.contentStorage = contentStorage;
        this.vanillaProvider = vanillaProvider;
    }

    @Override
    public String getId() {
        return "nexo";
    }

    @Override
    public boolean isAvailable() {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("Nexo");
        return plugin != null && plugin.isEnabled();
    }

    @Override
    public ItemStack createItem(CustomContentDefinition definition, int amount) {
        if (!isAvailable()) {
            return null;
        }
        String itemId = externalId(definition);
        if (itemId.isBlank()) {
            return null;
        }
        try {
            ItemBuilder builder = NexoItems.itemFromId(itemId);
            if (builder == null) {
                return null;
            }
            ItemStack item = builder.build();
            if (item == null) {
                return null;
            }
            item = item.clone();
            item.setAmount(Math.max(1, amount));
            return vanillaProvider.stampItem(item, definition);
        } catch (Throwable throwable) {
            Log.warn("Failed to create Nexo item " + itemId + ": " + throwable.getMessage());
            return null;
        }
    }

    @Override
    public ItemStack createExternalItem(String itemId, int amount) {
        if (!isAvailable() || itemId == null || itemId.isBlank()) {
            return null;
        }
        try {
            ItemBuilder builder = NexoItems.itemFromId(itemId);
            if (builder == null) {
                return null;
            }
            ItemStack item = builder.build();
            if (item != null) {
                item = item.clone();
                item.setAmount(Math.max(1, amount));
            }
            return item;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method itemOverride() {
        try {
            return NexoFurniture.class.getMethod("overrideItem", ItemDisplay.class, FurnitureMechanic.class, Player.class, ItemStack.class);
        } catch (NoSuchMethodException | LinkageError unavailable) {
            return null;
        }
    }

    @Override
    public FurnitureHit traceFurniture(Player viewer, Location eye, Vector direction, double blockRange, double entityRange) {
        return NexoHitboxes.trace(viewer, eye, direction, blockRange, entityRange);
    }

    @Override
    public Furniture furniture(ItemDisplay display, Player viewer) {
        try {
            ItemStack stack = NexoFurniture.furnitureItem(display);
            if (stack == null) return null;
            FurnitureMechanic mechanic = NexoFurniture.furnitureMechanic(display);
            if (mechanic == null) return null;
            if (ITEM_OVERRIDE != null && viewer != null) {
                ItemStack override = (ItemStack) ITEM_OVERRIDE.invoke(null, display, mechanic, viewer, stack);
                if (override != null) stack = override;
            }
            var properties = mechanic.getProperties();
            Transformation transform = display.getTransformation();
            if (ZERO.equals(transform.getTranslation())) transform.getTranslation().set(properties.getTranslation());
            if (UNIT.equals(transform.getScale())) transform.getScale().set(properties.getScale());
            if (IDENTITY.equals(transform.getLeftRotation())) transform.getLeftRotation().set(properties.getLeftRotation());
            if (IDENTITY.equals(transform.getRightRotation())) transform.getRightRotation().set(properties.getRightRotation());
            return new Furniture(stack, properties.getDisplayTransform(), transform,
                    properties.getTrackingRotation() != null ? properties.getTrackingRotation() : display.getBillboard(),
                    properties.getBrightness() != null ? properties.getBrightness() : display.getBrightness());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    @Override
    public String identifyItem(ItemStack item) {
        if (!isAvailable() || item == null) {
            return null;
        }
        String stamped = vanillaProvider.identifyItem(item);
        if (isNexoDefinition(stamped)) {
            return stamped;
        }
        try {
            String itemId = NexoItems.idFromItem(item);
            return contentIdForExternal(itemId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean carrier(Material type) {
        return switch (type.name()) {
            case "NOTE_BLOCK", "TRIPWIRE", "BARRIER", "CHORUS_PLANT", "MUSHROOM_STEM", "RED_MUSHROOM_BLOCK", "BROWN_MUSHROOM_BLOCK" -> true;
            default -> false;
        };
    }

    @Override
    public Mapping historicalBlock(Location location) {
        CustomBlockMechanic block = NexoBlocks.customBlockMechanic(location);
        if (block != null) return new Mapping("block", block.getItemID());
        FurnitureMechanic furniture = NexoFurniture.furnitureMechanic(location);
        return furniture == null ? null : new Mapping("hitbox", furniture.getItemID());
    }

    @Override
    public boolean canRestoreBlock(String id, BlockData data) {
        var mechanic = NexoBlocks.customBlockMechanic(data);
        return mechanic != null && id.equals(mechanic.getItemID());
    }

    @Override
    public void restoreBlock(Location location, String id, BlockData data) {
        NexoBlocks.place(id, location);
        if (!matchesExternalBlock(location, id)) throw new IllegalStateException("Nexo Block Placement Failed");
        location.getBlock().setBlockData(data, false);
    }

    @Override
    public void removeBlock(Location location, String id) {
        if (!matchesExternalBlock(location, id) || !NexoBlocks.remove(location, null, false))
            throw new IllegalStateException("Nexo Block Removal Failed");
    }

    @Override
    public String historicalFurniture(ItemDisplay display) {
        FurnitureMechanic mechanic = NexoFurniture.furnitureMechanic(display);
        return mechanic == null ? null : mechanic.getItemID();
    }

    @Override
    public String identifyBlock(Location location) {
        if (!isAvailable() || location == null) {
            return null;
        }
        String stamped = vanillaProvider.identifyBlock(location);
        if (isNexoDefinition(stamped)) {
            return stamped;
        }
        try {
            CustomBlockMechanic blockMechanic = NexoBlocks.customBlockMechanic(location);
            if (blockMechanic != null) {
                return contentIdForExternal(blockMechanic.getItemID());
            }
            FurnitureMechanic furnitureMechanic = NexoFurniture.furnitureMechanic(location);
            if (furnitureMechanic != null) {
                return contentIdForExternal(furnitureMechanic.getItemID());
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Override
    public void markPlacedBlock(Location location, CustomContentDefinition definition) {
        vanillaProvider.markPlacedBlock(location, definition);
    }

    @Override
    public void clearPlacedBlock(Location location) {
        vanillaProvider.clearPlacedBlock(location);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public synchronized void onItemsLoaded(NexoItemsLoadedEvent event) {
        itemRevision++;
    }

    @Override
    public synchronized long itemCatalogRevision() {
        Object registry = isAvailable() ? NexoItems.entries() : null;
        if (registry != itemRegistry) {
            itemRegistry = registry;
            itemRevision++;
        }
        return itemRevision;
    }

    @Override
    public List<String> itemIds() {
        if (!isAvailable()) {
            return List.of();
        }
        try {
            Set<String> excluded = new HashSet<>();
            excluded.addAll(lowerSet(blockIds()));
            excluded.addAll(lowerSet(furnitureIds()));
            excluded.addAll(lowerSet(armorIds()));
            return NexoItems.itemNames().stream()
                .filter(id -> id != null && !excluded.contains(id.toLowerCase(Locale.ROOT)))
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    @Override
    public List<String> blockIds() {
        if (!isAvailable()) {
            return List.of();
        }
        try {
            return Arrays.stream(NexoBlocks.blockIDs()).sorted(String.CASE_INSENSITIVE_ORDER).toList();
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    @Override
    public List<String> furnitureIds() {
        if (!isAvailable()) {
            return List.of();
        }
        try {
            return Arrays.stream(NexoFurniture.furnitureIDs()).sorted(String.CASE_INSENSITIVE_ORDER).toList();
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    @Override
    public List<String> armorIds() {
        if (!isAvailable()) {
            return List.of();
        }
        try {
            return NexoItems.itemNames().stream()
                .filter(this::isArmorItem)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    public List<String> blockContentIds() {
        Set<String> values = new LinkedHashSet<>();
        values.addAll(blockIds());
        values.addAll(furnitureIds());
        return values.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    @Override
    public boolean matchesExternalItem(ItemStack item, String externalId) {
        if (!isAvailable() || item == null || externalId == null) {
            return false;
        }
        try {
            return externalId.equalsIgnoreCase(NexoItems.idFromItem(item));
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean matchesExternalBlock(Location location, String externalId) {
        if (!isAvailable() || location == null || externalId == null) {
            return false;
        }
        try {
            CustomBlockMechanic block = NexoBlocks.customBlockMechanic(location);
            if (block != null && externalId.equalsIgnoreCase(block.getItemID())) {
                return true;
            }
            FurnitureMechanic furniture = NexoFurniture.furnitureMechanic(location);
            return furniture != null && externalId.equalsIgnoreCase(furniture.getItemID());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isArmorItem(String itemId) {
        if (itemId == null || itemId.isBlank()) {
            return false;
        }
        try {
            ItemBuilder builder = NexoItems.itemFromId(itemId);
            if (builder == null) {
                return false;
            }
            ItemStack item = builder.build();
            return item != null && isArmorMaterial(item.getType());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isArmorMaterial(Material material) {
        if (material == null) {
            return false;
        }
        String name = material.name();
        return name.endsWith("_HELMET")
            || name.endsWith("_CHESTPLATE")
            || name.endsWith("_LEGGINGS")
            || name.endsWith("_BOOTS")
            || name.equals("TURTLE_HELMET");
    }

    private Set<String> lowerSet(List<String> values) {
        Set<String> set = new HashSet<>();
        for (String value : values) {
            if (value != null) {
                set.add(value.toLowerCase(Locale.ROOT));
            }
        }
        return set;
    }

    private String contentIdForExternal(String externalId) {
        if (externalId == null || externalId.isBlank()) {
            return null;
        }
        for (CustomContentDefinition definition : contentStorage.getAll()) {
            if (definition != null && "nexo".equalsIgnoreCase(definition.getProvider()) && externalId.equalsIgnoreCase(externalId(definition))) {
                return definition.getId();
            }
        }
        return null;
    }

    private boolean isNexoDefinition(String contentId) {
        if (contentId == null || contentId.isBlank()) {
            return false;
        }
        CustomContentDefinition definition = contentStorage.get(contentId);
        return definition != null && "nexo".equalsIgnoreCase(definition.getProvider());
    }

    private String externalId(CustomContentDefinition definition) {
        if (definition == null) {
            return "";
        }
        String externalId = definition.getExternalId();
        String value = externalId != null && !externalId.isBlank() ? externalId : definition.getId();
        return value != null ? value.toLowerCase(Locale.ROOT).trim() : "";
    }
}
