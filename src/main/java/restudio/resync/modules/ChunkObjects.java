package restudio.resync.modules;

import com.google.gson.Gson;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import restudio.resync.protocol.MapObjects;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

final class ChunkObjects {
    private static final Gson JSON = new Gson();
    static final byte[] EMPTY = new byte[0];

    static boolean visible(Entity entity) {
        if (entity instanceof ItemDisplay) return true;
        if (!(entity instanceof Item item)) return false;
        var meta = item.getItemStack().getItemMeta();
        return meta != null && (meta.hasItemModel() || meta.hasCustomModelDataComponent());
    }

    static byte[] capture(World world, int x, int z) {
        if (world == null || !world.isChunkLoaded(x, z)) return EMPTY;
        var chunk = world.getChunkAt(x, z);
        if (!chunk.isEntitiesLoaded()) return EMPTY;
        int tick = Bukkit.getCurrentTick();
        PlayerSceneAppearance appearance = null;
        ByteArrayOutputStream result = null;
        int count = 0;
        for (Entity entity : chunk.getEntities()) {
            if (!entity.isValid() || !visible(entity)) continue;
            var at = entity.getLocation();
            if (at.getBlockX() >> 4 != x || at.getBlockZ() >> 4 != z) continue;
            if (appearance == null) appearance = new PlayerSceneAppearance();
            var traits = appearance.object(entity, null, tick);
            if (traits == null) continue;
            byte[] row = JSON.toJson(List.of(entity.getUniqueId().toString(), entity instanceof ItemDisplay ? "minecraft:item_display" : "minecraft:item",
                    at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch(), traits)).getBytes(StandardCharsets.UTF_8);
            if (row.length + (result == null ? 2 : result.size() + 2) > MapObjects.MAX_BYTES) continue;
            if (result == null) {
                result = new ByteArrayOutputStream();
                result.write('[');
            } else result.write(',');
            result.writeBytes(row);
            if (++count == MapObjects.MAX_ENTITIES) break;
        }
        if (result == null) return EMPTY;
        result.write(']');
        return result.toByteArray();
    }

    private ChunkObjects() {}
}
