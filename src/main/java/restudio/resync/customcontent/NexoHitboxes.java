package restudio.resync.customcontent;

import com.nexomc.nexo.mechanics.furniture.FurnitureHitboxEntity;
import com.nexomc.nexo.mechanics.furniture.IFurniturePacketManager;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import restudio.resync.customcontent.CustomContentProvider.FurnitureHit;

import java.lang.reflect.Method;
import java.util.Map;

final class NexoHitboxes {
    private static final Index BARRIERS = Index.open("BarrierHitboxLocation");
    private static final Index[] ENTITIES = {Index.open("InteractionHitboxId"), Index.open("ShulkerHitboxId"), Index.open("GhastHitboxId")};

    private record Index(Object entries, Method get) {
        static Index open(String name) {
            try {
                var manager = IFurniturePacketManager.Companion;
                Object entries = manager.getClass().getMethod("get" + name + "Map").invoke(manager);
                return new Index(entries, entries instanceof Map<?, ?> ? null : entries.getClass().getMethod("get", Entity.class));
            } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
                return new Index(null, null);
            }
        }

        Object lookup(ItemDisplay base) throws ReflectiveOperationException {
            if (entries == null) return null;
            return entries instanceof Map<?, ?> legacy ? legacy.get(base.getUniqueId()) : get.invoke(entries, base);
        }
    }

    static FurnitureHit trace(Player viewer, Location eye, Vector direction, double blockRange, double entityRange) {
        Vector origin = eye.toVector();
        FurnitureHit nearest = null;
        double best = Double.POSITIVE_INFINITY;
        var world = viewer.getWorld();
        for (ItemDisplay base : world.getNearbyEntitiesByType(ItemDisplay.class, eye, Math.max(blockRange, entityRange) + 4)) {
            if (!base.isValid() || !viewer.canSee(base)) continue;
            try {
                if (BARRIERS.lookup(base) instanceof Location[] locations) {
                    for (Location location : locations) {
                        if (location.getWorld() != world || !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) continue;
                        var block = location.getBlock();
                        if (!block.isEmpty()) continue;
                        var hit = BoundingBox.of(block).rayTrace(origin, direction, Math.min(blockRange, best));
                        if (hit == null || hit.getHitBlockFace() == null) continue;
                        double distance = hit.getHitPosition().distance(origin);
                        if (distance >= best) continue;
                        best = distance;
                        nearest = new FurnitureHit(new RayTraceResult(hit.getHitPosition(), block, hit.getHitBlockFace()), null, null);
                    }
                }
                for (Index index : ENTITIES) {
                    if (!(index.lookup(base) instanceof FurnitureHitboxEntity group)) continue;
                    var boxes = group.getBoundingBoxes();
                    var ids = group.getEntityIds();
                    for (int i = 0, size = Math.min(boxes.size(), ids.size()); i < size; i++) {
                        BoundingBox box = boxes.get(i);
                        var hit = box.rayTrace(origin, direction, Math.min(entityRange, best));
                        if (hit == null) continue;
                        double distance = hit.getHitPosition().distance(origin);
                        if (distance >= best) continue;
                        best = distance;
                        nearest = new FurnitureHit(hit, ids.getInt(i), hit.getHitPosition().subtract(box.getCenter()));
                    }
                }
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                return nearest;
            }
        }
        return nearest;
    }
}
