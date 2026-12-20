package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import restudio.resync.modules.RetraceHistory.Column;

import java.util.LinkedHashMap;
import java.util.UUID;

import static restudio.resync.protocol.Retrace.FIRE;
import static restudio.resync.protocol.Retrace.FLUID;

final class RetraceSpread {
    private static final int LIFETIME = 6000;
    private static final int MAX_COLUMNS = 128;
    private static final int MAX_POSITIONS = 256;
    private static final int MAX_PENDING = 1024;
    private record Origin(UUID actor, int started) {
        Origin(Player player) { this(player.getUniqueId(), Bukkit.getCurrentTick()); }
    }
    private record Source(Origin origin, Material material) {}
    private record Effect(Origin origin, String before, Material expected, int cause, boolean burn) {}
    private final LinkedHashMap<Column, LinkedHashMap<Integer, Source>> sources = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<Block, Effect> pending = new LinkedHashMap<>();
    private final RetraceRuntime runtime;

    RetraceSpread(RetraceRuntime runtime) { this.runtime = runtime; }

    void reset() {
        sources.clear();
        pending.clear();
    }

    void unload(World world, int x, int z) {
        if (!sources.isEmpty()) sources.remove(new Column(RetraceRuntime.space(world), x, z));
        if (!pending.isEmpty()) pending.keySet().removeIf(b -> b.getWorld() == world && b.getX() >> 4 == x && b.getZ() >> 4 == z);
    }

    void reset(String name) {
        sources.keySet().removeIf(column -> column.space().name().equals(name));
        pending.keySet().removeIf(block -> block.getWorld().getName().equals(name));
    }

    private static Column column(Block block) {
        return new Column(RetraceRuntime.space(block.getWorld()), block.getX() >> 4, block.getZ() >> 4);
    }

    private static int position(Block block) {
        return block.getY() << 8 | (block.getZ() & 15) << 4 | block.getX() & 15;
    }

    private static boolean fire(Material type) { return type == Material.FIRE || type == Material.SOUL_FIRE; }

    private static Material material(BlockData data) {
        if (data instanceof Waterlogged water && water.isWaterlogged()) return Material.WATER;
        return data.getMaterial();
    }

    private void forget(Block block) {
        if (sources.isEmpty()) return;
        var positions = sources.get(column(block));
        if (positions != null) positions.remove(position(block));
    }

    void replace(Block block) {
        if (!pending.isEmpty()) pending.remove(block);
        forget(block);
    }

    private Origin source(Block block) {
        if (block == null) return null;
        if (!pending.isEmpty()) {
            Effect effect = pending.remove(block);
            if (effect != null) finish(block, effect);
        }
        if (sources.isEmpty()) return null;
        var positions = sources.get(column(block));
        if (positions == null) return null;
        int index = position(block);
        var source = positions.get(index);
        if (source == null) return null;
        if (Integer.toUnsignedLong(Bukkit.getCurrentTick() - source.origin.started) > LIFETIME || material(block.getBlockData()) != source.material) {
            positions.remove(index);
            return null;
        }
        return source.origin;
    }

    private void track(Block block, Origin origin, Material expected, int cause, boolean burn) {
        if (origin == null) {
            replace(block);
            return;
        }
        if (!runtime.settings().blocks() || !runtime.settings().includes(block.getWorld().getName())) return;
        String before = block.getBlockData().getAsString();
        Effect old = pending.remove(block);
        if (old != null && !old.before.equals(before)) finish(block, old);
        forget(block);
        if (pending.size() < MAX_PENDING) pending.put(block, new Effect(origin, before, expected, cause, burn));
    }

    boolean placed(Block block, Player player, BlockData before) {
        replace(block);
        Material type = block.getType();
        if (!fire(type) && type != Material.WATER && type != Material.LAVA) return false;
        if (pending.size() < MAX_PENDING && runtime.settings().blocks() && runtime.settings().includes(block.getWorld().getName()))
            pending.put(block, new Effect(new Origin(player), before.getAsString(), type, fire(type) ? FIRE : FLUID, false));
        return true;
    }

    void empty(PlayerBucketEmptyEvent event) {
        Material fluid = switch (event.getBucket()) {
            case LAVA_BUCKET -> Material.LAVA;
            case WATER_BUCKET, COD_BUCKET, SALMON_BUCKET, PUFFERFISH_BUCKET, TROPICAL_FISH_BUCKET, AXOLOTL_BUCKET, TADPOLE_BUCKET -> Material.WATER;
            default -> null;
        };
        if (fluid != null) track(event.getBlock(), new Origin(event.getPlayer()), fluid, FLUID, false);
    }

    void fill(Block block, Player player) {
        Material type = material(block.getBlockData());
        if (type == Material.WATER || type == Material.LAVA) track(block, new Origin(player), Material.AIR, FLUID, false);
    }

    void flow(Block from, Block to) {
        if (pending.isEmpty() && sources.isEmpty()) return;
        Origin origin = source(from);
        if (origin == null) {
            replace(to);
            return;
        }
        Material type = material(from.getBlockData());
        if (type != Material.WATER && type != Material.LAVA) return;
        if (type == material(to.getBlockData())) {
            Origin other = source(to);
            if (other == null || !other.actor.equals(origin.actor)) origin = null;
        }
        track(to, origin, type, FLUID, false);
    }

    void level(Block block, BlockData next) {
        Origin origin = source(block);
        if (origin == null) return;
        Material type = material(next);
        if (type != Material.AIR && (type != material(block.getBlockData()) || next instanceof Levelled level && level.getLevel() == 0)) {
            replace(block);
            return;
        }
        track(block, origin, type, FLUID, false);
    }

    void ignite(BlockIgniteEvent event) {
        if (event.getCause() == BlockIgniteEvent.IgniteCause.SPREAD) return;
        Origin origin = event.getPlayer() != null ? new Origin(event.getPlayer())
            : event.getCause() == BlockIgniteEvent.IgniteCause.LAVA ? source(event.getIgnitingBlock()) : null;
        track(event.getBlock(), origin, Material.FIRE, FIRE, false);
    }

    void fire(Block from, Block to, boolean burn) {
        track(to, source(from), Material.FIRE, FIRE, burn);
    }

    void fade(Block block) {
        if (fire(block.getType())) track(block, source(block), Material.AIR, FIRE, false);
    }

    void drain() {
        if (pending.isEmpty()) return;
        try {
            pending.forEach(this::finish);
        } finally {
            pending.clear();
        }
    }

    private void finish(Block block, Effect effect) {
        BlockData data = block.getBlockData();
        Material type = material(data);
        boolean removed = type.isAir() || data instanceof Waterlogged water && !water.isWaterlogged() && effect.before.contains("waterlogged=true");
        if (effect.expected != type && !(effect.expected == Material.FIRE && fire(type))
                && !((effect.burn || effect.expected == Material.AIR) && removed)) return;
        String after = data.getAsString();
        if (effect.before.equals(after)) return;
        if (!removed) {
            var positions = sources.computeIfAbsent(column(block), ignored -> new LinkedHashMap<>());
            positions.put(position(block), new Source(effect.origin, type));
            if (positions.size() > MAX_POSITIONS) positions.pollFirstEntry();
            if (sources.size() > MAX_COLUMNS) sources.pollFirstEntry();
        }
        runtime.changed(block, effect.before, after, effect.origin.actor, effect.cause, 0, "");
    }
}
