package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Chest;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.PitcherCrop;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.loot.Lootable;
import restudio.resync.customcontent.CustomContentService;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Base64;
import java.util.EnumMap;

record RepairBlock(String data, String tile, String provider) {
    private static final EnumMap<Material, Boolean> TILES = new EnumMap<>(Material.class);

    static RepairBlock read(String packed) {
        int split = packed.indexOf('\t');
        if (split < 0) return new RepairBlock(packed, "", "");
        int end = packed.indexOf('\t', split + 1);
        return new RepairBlock(packed.substring(0, split), packed.substring(split + 1, end), packed.substring(end + 1));
    }

    String packed() {
        return tile.isEmpty() && provider.isEmpty() ? data : data + "\t" + tile + "\t" + provider;
    }

    static boolean tile(BlockData data) {
        return TILES.computeIfAbsent(data.getMaterial(), ignored -> data.createBlockState() instanceof TileState);
    }

    static Inventory inventory(BlockState state) {
        return state instanceof InventoryHolder holder ? holder.getInventory() : null;
    }

    static String capture(BlockState state, boolean containers) {
        if (!(state instanceof TileState) || !containers && state instanceof InventoryHolder || Codec.INSTANCE == null) return "";
        try {
            var codec = Codec.INSTANCE;
            var bytes = new ByteArrayOutputStream();
            codec.write.invoke(null, codec.save.invoke(state), bytes);
            if (bytes.size() > 5600) return "";
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (ReflectiveOperationException | RuntimeException error) {
            return "";
        }
    }

    private record Codec(Method save, Method load, Method write, Method read, Method limit) {
        static final Codec INSTANCE = create();

        private static Codec create() {
            try {
                var state = Class.forName(Bukkit.getServer().getClass().getPackageName() + ".block.CraftBlockEntityState");
                var save = state.getMethod("getSnapshotNBT");
                var tag = save.getReturnType();
                var io = Class.forName("net.minecraft.nbt.NbtIo");
                var limit = Class.forName("net.minecraft.nbt.NbtAccounter");
                return new Codec(save, state.getMethod("loadData", tag), io.getMethod("writeCompressed", tag, OutputStream.class),
                    io.getMethod("readCompressed", InputStream.class, limit), limit.getMethod("create", long.class));
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                return null;
            }
        }
    }

    boolean available(CustomContentService content, BlockData target) {
        return provider.isEmpty() || content != null && content.canRestoreBlock(provider, target);
    }

    void write(Block block, BlockData target, CustomContentService content, String previous) {
        if (!previous.isEmpty()) content.removeHistoryBlock(block.getLocation(), previous);
        if (!provider.isEmpty()) content.restoreHistoryBlock(block.getLocation(), provider, target);
        else block.setBlockData(target, false);
        if (tile.isEmpty()) return;
        try {
            var state = block.getState();
            var codec = Codec.INSTANCE;
            var bytes = new ByteArrayInputStream(Base64.getDecoder().decode(tile));
            codec.load.invoke(state, codec.read.invoke(null, bytes, codec.limit.invoke(null, 4L << 20)));
            if (!state.update(true, false)) throw new IllegalStateException("Block Data Was Not Restored");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Block Data Could Not Be Restored", failure);
        }
    }

    static BlockFace partner(BlockData data) {
        if (data instanceof Chest chest && chest.getType() != Chest.Type.SINGLE) {
            int side = chest.getType() == Chest.Type.LEFT ? 1 : -1;
            return switch (chest.getFacing()) {
                case NORTH -> side == 1 ? BlockFace.EAST : BlockFace.WEST;
                case SOUTH -> side == 1 ? BlockFace.WEST : BlockFace.EAST;
                case EAST -> side == 1 ? BlockFace.SOUTH : BlockFace.NORTH;
                default -> side == 1 ? BlockFace.NORTH : BlockFace.SOUTH;
            };
        }
        if (data instanceof Bed bed) return bed.getPart() == Bed.Part.FOOT ? bed.getFacing() : bed.getFacing().getOppositeFace();
        if (data instanceof Bisected half && !(data instanceof Stairs || data instanceof TrapDoor)
                && (!(data instanceof PitcherCrop crop) || crop.getAge() >= 3))
            return half.getHalf() == Bisected.Half.TOP ? BlockFace.DOWN : BlockFace.UP;
        return null;
    }

    static boolean pair(BlockData a, BlockData b) {
        if (a.getMaterial() != b.getMaterial() || partner(a) == null || partner(b) != partner(a).getOppositeFace()) return false;
        if (a instanceof Chest first && b instanceof Chest second)
            return first.getType() != second.getType() && first.getFacing() == second.getFacing();
        if (a instanceof Door first && b instanceof Door second)
            return first.getFacing() == second.getFacing() && first.getHinge() == second.getHinge() && first.isOpen() == second.isOpen()
                && first.isPowered() == second.isPowered();
        return !(a instanceof Bed first) || b instanceof Bed second && first.getFacing() == second.getFacing() && first.getPart() != second.getPart();
    }

    static boolean pendingLoot(BlockState state) {
        return state instanceof Lootable loot && loot.getLootTable() != null;
    }
}
