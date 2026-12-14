package restudio.resync.modules;

import com.google.gson.Gson;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.util.BoundingBox;
import org.joml.Matrix4f;
import restudio.resync.customcontent.CustomContentProvider;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.customcontent.ItemStackPreviewMetadata;
import restudio.resync.modules.RetraceHistory.Cell;
import restudio.resync.protocol.RetraceSection.Provider;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

final class RetraceProviders {
    private static final Gson JSON = new Gson();
    private record Region(String world, int x, int y, int z) {}
    private record Placed(int x, int y, int z, String id) {}
    private final Map<Region, List<Placed>> placements = new HashMap<>();
    private Map<String, String> known;
    private List<CustomContentProvider> providers = List.of();
    private CustomContentService content;
    private long revision;
    private long stamp;

    long refresh(CustomContentService service) {
        if (service == null) {
            if (content != null) {
                known = null;
                content = null;
                providers = List.of();
                placements.clear();
                revision++;
            }
            return revision;
        }
        var active = service.historyProviders();
        long next = 0;
        for (var provider : active) next = 31 * next + provider.itemCatalogRevision();
        if (content != service || stamp != next || !active.equals(providers)) {
            content = service;
            providers = active;
            stamp = next;
            revision++;
        }
        var current = service.placedBlocks();
        if (known != current) {
            placements.clear();
            current.forEach((key, id) -> {
                int c = key.lastIndexOf(':'), b = key.lastIndexOf(':', c - 1), a = key.lastIndexOf(':', b - 1);
                int x = Integer.parseInt(key.substring(a + 1, b)), y = Integer.parseInt(key.substring(b + 1, c)), z = Integer.parseInt(key.substring(c + 1));
                var region = new Region(key.substring(0, a), x >> 4, y >> 4, z >> 4);
                placements.computeIfAbsent(region, ignored -> new ArrayList<>()).add(new Placed(x, y, z, id));
            });
            known = current;
            revision++;
        }
        return revision;
    }

    boolean custom(Block block) {
        if (content == null) return false;
        if (known.containsKey(block.getWorld().getName() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ())) return true;
        for (var provider : providers) if (provider.carrier(block.getType()) && provider.historicalBlock(block.getLocation()) != null) return true;
        return false;
    }

    private static int index(int x, int y, int z) { return (y & 15) << 8 | (z & 15) << 4 | (x & 15); }

    List<Provider> capture(World world, Cell cell, RetraceSnapshot.Sample snapshot) {
        if (content == null || providers.isEmpty() && placements.isEmpty()) return List.of();
        var result = new TreeMap<Integer, Provider>();
        var region = new Region(world.getName(), cell.x(), cell.y(), cell.z());
        for (Placed entry : placements.getOrDefault(region, List.of())) {
            var location = new Location(world, entry.x, entry.y, entry.z);
            var placement = content.placement(location, entry.id);
            if (placement == null) continue;
            int index = index(entry.x, entry.y, entry.z);
            result.put(index, new Provider(index, placement.provider(), "block", placement.id(), location.getBlock().getBlockData().getAsString()));
        }
        int x = cell.x() << 4, y = cell.y() << 4, z = cell.z() << 4;
        for (var provider : providers) {
            for (int i = 0; i < 4096; i++) {
                int dx = i & 15, dz = i >> 4 & 15, dy = y + (i >> 8);
                if (!provider.carrier(snapshot.type(dx, dy, dz))) continue;
                var entry = provider.historicalBlock(new Location(world, x + dx, dy, z + dz));
                if (entry == null) continue;
                String variant = snapshot.variant(dx, dy, dz);
                result.put(i, new Provider(i, provider.getId(), entry.kind(), entry.id(), variant));
            }
            var bounds = new BoundingBox(x, y, z, x + 16, y + 16, z + 16);
            for (var entity : world.getNearbyEntities(bounds, candidate -> candidate instanceof ItemDisplay)) {
                var display = (ItemDisplay) entity;
                Location at = entity.getLocation();
                if (!bounds.contains(at.toVector())) continue;
                String id = provider.historicalFurniture(display);
                if (id == null) continue;
                int index = index(at.getBlockX(), at.getBlockY(), at.getBlockZ());
                Provider old = result.get(index);
                if (old != null && old.variant().startsWith("{")) throw new IllegalArgumentException("Overlapping Furniture");
                result.put(index, new Provider(index, provider.getId(), "furniture", id, furniture(display, at)));
            }
        }
        return List.copyOf(result.values());
    }

    private static String furniture(ItemDisplay display, Location at) {
        var stack = display.getItemStack();
        var metadata = ItemStackPreviewMetadata.fromStack(stack);
        var model = new LinkedHashMap<String, Object>();
        model.put("item", stack.getType().getKey().toString());
        model.put("context", display.getItemDisplayTransform().name().toLowerCase(Locale.ROOT));
        if (metadata.containsKey("customModelData")) model.put("modelData", metadata.get("customModelData"));
        if (metadata.get("components") instanceof Map<?, ?> components) {
            components.keySet().retainAll(PlayerSceneAppearance.VISUAL_COMPONENTS);
            if (!components.isEmpty()) model.put("components", components);
        }
        var transform = display.getTransformation();
        var matrix = new Matrix4f().translate((float) (at.getX() - at.getBlockX()), (float) (at.getY() - at.getBlockY()), (float) (at.getZ() - at.getBlockZ()))
            .rotateY((float) Math.toRadians(-at.getYaw())).rotateX((float) Math.toRadians(at.getPitch()))
            .translate(transform.getTranslation()).rotate(transform.getLeftRotation()).scale(transform.getScale()).rotate(transform.getRightRotation());
        model.put("matrix", matrix.get(new float[16]));
        return JSON.toJson(model);
    }
}
