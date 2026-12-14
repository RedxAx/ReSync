package restudio.resync.modules;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BrewingStand;
import org.bukkit.block.Container;
import org.bukkit.block.Crafter;
import org.bukkit.block.Furnace;
import org.bukkit.block.data.type.Chest;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.Lootable;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;

final class LiveBlockContainer {
    record Snapshot(String menu, Component title, ItemStack[] contents, Map<String, Integer> properties) {}
    record Result(String status, Snapshot snapshot) {
        Result(String status) { this(status, null); }
    }

    static Result read(JsonObject request) {
        String name = request.has("world") && request.get("world").isJsonPrimitive() && request.get("world").getAsJsonPrimitive().isString()
            ? request.get("world").getAsString() : "";
        if (name.isBlank() || name.length() > 256) return new Result("invalid");
        int x = coordinate(request.get("x")), y = coordinate(request.get("y")), z = coordinate(request.get("z"));
        if (x < -30_000_000 || x >= 30_000_000 || z < -30_000_000 || z >= 30_000_000 || y == Integer.MIN_VALUE) return new Result("invalid");
        World world = Bukkit.getWorld(name);
        if (world == null) world = Bukkit.getWorlds().stream().filter(candidate -> candidate.getKey().toString().equals(name)).findFirst().orElse(null);
        if (world == null || !world.isChunkLoaded(x >> 4, z >> 4)) return new Result("unloaded");
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) return new Result("invalid");
        Block block = world.getBlockAt(x, y, z);
        String type = block.getType().name();
        String menu = switch (type) {
            case "CHEST", "TRAPPED_CHEST", "BARREL" -> "generic_9x3";
            case "DISPENSER", "DROPPER" -> "generic_3x3";
            case "CRAFTER" -> "crafter_3x3";
            case "FURNACE", "BLAST_FURNACE", "SMOKER", "BREWING_STAND", "HOPPER" -> type.toLowerCase(Locale.ROOT);
            default -> type.endsWith("SHULKER_BOX") ? "shulker_box" : "";
        };
        if (menu.isEmpty()) return new Result("not_container");
        if (!(block.getState() instanceof Container container)) return new Result("unavailable");
        if (pendingLoot(container)) return new Result("loot_pending");
        if (container.getBlockData() instanceof Chest chest && chest.getType() != Chest.Type.SINGLE) {
            return doubleChest(world, block, container, chest);
        }
        return new Result("ok", new Snapshot(menu, title(container, title(type)), container.getSnapshotInventory().getContents(), properties(container)));
    }

    private static Result doubleChest(World world, Block block, Container container, Chest chest) {
        BlockFace direction = chest.getFacing();
        boolean left = chest.getType() == Chest.Type.LEFT;
        int x = block.getX() + (left ? -direction.getModZ() : direction.getModZ());
        int z = block.getZ() + (left ? direction.getModX() : -direction.getModX());
        if (!world.isChunkLoaded(x >> 4, z >> 4)) return new Result("partner_unloaded");
        Block neighbor = world.getBlockAt(x, block.getY(), z);
        if (neighbor.getType() != block.getType() || !(neighbor.getState() instanceof Container other)
            || !(other.getBlockData() instanceof Chest opposite) || opposite.getFacing() != direction
            || opposite.getType() != (left ? Chest.Type.RIGHT : Chest.Type.LEFT)) return new Result("unavailable");
        if (pendingLoot(other)) return new Result("loot_pending");
        Container first = left ? other : container;
        Container second = left ? container : other;
        ItemStack[] firstItems = first.getSnapshotInventory().getContents();
        ItemStack[] secondItems = second.getSnapshotInventory().getContents();
        if (firstItems.length != 27 || secondItems.length != 27) return new Result("unavailable");
        ItemStack[] contents = Arrays.copyOf(firstItems, 54);
        System.arraycopy(secondItems, 0, contents, 27, 27);
        Component title = first.customName();
        return new Result("ok", new Snapshot("generic_9x6", title == null ? title(second, "Large Chest") : title, contents, Map.of()));
    }

    private static Map<String, Integer> properties(Container container) {
        if (container instanceof Furnace furnace) return Map.of("cookProgress", (int) furnace.getCookTime(), "cookDuration", furnace.getCookTimeTotal());
        if (container instanceof BrewingStand brewing) return Map.of("brewTicks", brewing.getBrewingTime(), "brewDuration", brewing.getRecipeBrewTime(), "fuelLevel", brewing.getFuelLevel());
        if (container instanceof Crafter crafter) {
            int disabled = 0;
            for (int slot = 0; slot < 9; slot++) if (crafter.isSlotDisabled(slot)) disabled |= 1 << slot;
            return Map.of("disabledSlots", disabled, "powered", crafter.isTriggered() ? 1 : 0);
        }
        return Map.of();
    }

    private static boolean pendingLoot(Container container) {
        return container instanceof Lootable loot && loot.getLootTable() != null;
    }

    private static Component title(Container container, String fallback) {
        Component name = container.customName();
        return name == null ? Component.text(fallback) : name;
    }

    private static String title(String type) {
        StringBuilder text = new StringBuilder();
        for (String word : type.split("_")) {
            if (!text.isEmpty()) text.append(' ');
            text.append(word.charAt(0)).append(word.substring(1).toLowerCase(Locale.ROOT));
        }
        return text.toString();
    }

    private static int coordinate(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return Integer.MIN_VALUE;
        try {
            return Integer.parseInt(value.getAsString());
        } catch (NumberFormatException ignored) {
            return Integer.MIN_VALUE;
        }
    }
}
