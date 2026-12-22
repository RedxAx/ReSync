package restudio.resync.modules;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleBlockStateData;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleColorData;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleData;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleDustColorTransitionData;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleDustData;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleItemStackData;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleSpellData;
import com.github.retrooper.packetevents.protocol.sound.Sound;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntitySoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerExplosion;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerParticle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSoundEffect;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.BreezeWindCharge;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static restudio.resync.protocol.PlayerSceneView.MAX_PARTICLES;
import static restudio.resync.protocol.PlayerSceneView.PARTICLE_RANGE;
import static restudio.resync.protocol.PlayerSceneView.SCALE;

final class PlayerSceneEffects extends PacketListenerAbstract implements Listener {
    private static final int BREAK_BLOCK = 2001, SMASH_ATTACK = 2013;
    private record Route(List<PlayerSceneEncoder> views, boolean particles, boolean sounds) {
        Route(List<PlayerSceneEncoder> views) {
            this(views, views.stream().anyMatch(PlayerSceneEncoder::particlesEnabled), views.stream().anyMatch(PlayerSceneEncoder::soundsEnabled));
        }
    }

    private volatile Map<UUID, Route> routes = Map.of();
    private PacketEventsAPI<?> packets;

    PlayerSceneEffects() {
        super(PacketListenerPriority.MONITOR);
    }

    void watch(Plugin plugin, Map<UUID, List<PlayerSceneEncoder>> next) {
        boolean active = !routes.isEmpty();
        var updated = new HashMap<UUID, Route>();
        next.forEach((id, views) -> updated.put(id, new Route(views)));
        routes = updated;
        if (next.isEmpty()) {
            if (active) HandlerList.unregisterAll(this);
            if (packets != null) packets.getEventManager().unregisterListener(this);
            packets = null;
            return;
        }
        if (!active) Bukkit.getPluginManager().registerEvents(this, plugin);
        PacketEventsAPI<?> api = PacketEvents.getAPI();
        if (packets == null && api != null && api.isInitialized()) {
            api.getEventManager().registerListener(this);
            packets = api;
        }
    }

    @Override public void onPacketSend(PacketSendEvent event) {
        var type = event.getPacketType();
        if (type != PacketType.Play.Server.PARTICLE && type != PacketType.Play.Server.EXPLOSION && type != PacketType.Play.Server.EFFECT
                && type != PacketType.Play.Server.SOUND_EFFECT && type != PacketType.Play.Server.ENTITY_SOUND_EFFECT) return;
        if (event.isCancelled() || event.getUser() == null) return;
        UUID viewer = event.getUser().getUUID();
        if (viewer == null) return;
        Route route = routes.get(viewer);
        if (route == null) return;
        Cue cue = null;
        Burst burst = null;
        if (type == PacketType.Play.Server.SOUND_EFFECT) {
            if (!route.sounds) return;
            var packet = new WrapperPlayServerSoundEffect(event);
            var pos = packet.getPosition();
            cue = Cue.of(packet.getSound(), pos.x, pos.y, pos.z, -1, packet.getVolume(), packet.getPitch());
        } else if (type == PacketType.Play.Server.ENTITY_SOUND_EFFECT) {
            if (!route.sounds) return;
            var packet = new WrapperPlayServerEntitySoundEffect(event);
            cue = Cue.of(packet.getSound(), 0, 0, 0, packet.getEntityId(), packet.getVolume(), packet.getPitch());
        } else if (type == PacketType.Play.Server.EXPLOSION) {
            if (!route.particles && !route.sounds) return;
            var packet = new WrapperPlayServerExplosion(event);
            if (route.particles) burst = explosion(packet);
            if (route.sounds && packet.isPlaySound()) {
                var pos = packet.getPosition();
                cue = Cue.of(packet.getExplosionSoundOrNull(), pos.x, pos.y, pos.z, -1, 4, 1);
            }
        } else if (type == PacketType.Play.Server.EFFECT) {
            var packet = new WrapperPlayServerEffect(event);
            if (route.particles) burst = levelEvent(packet);
            if (route.sounds && packet.getType() == BREAK_BLOCK) {
                var pos = packet.getPosition();
                cue = new Cue(null, pos.x + .5, pos.y + .5, pos.z + .5, -1, 0, 0, packet.getData());
            }
        } else if (route.particles) burst = particle(event);
        if (burst == null && cue == null) return;
        for (var view : route.views) {
            if (burst != null) view.particle(burst);
            if (cue != null) view.sound(cue);
        }
    }

    private static Burst levelEvent(WrapperPlayServerEffect packet) {
        var pos = packet.getPosition();
        return switch (packet.getType()) {
            case SMASH_ATTACK -> smash(pos.x, pos.y, pos.z, packet.getData());
            case BREAK_BLOCK -> new Burst("block", pos.x + .5, pos.y + .5, pos.z + .5, MAX_PARTICLES, .28f, .28f, .28f, .12f,
                    blockState(WrappedBlockState.getByGlobalId(packet.getData(), false)));
            default -> null;
        };
    }

    private static Burst explosion(WrapperPlayServerExplosion packet) {
        var particle = packet.getParticleOrNull();
        if (particle == null) return null;
        var pos = packet.getPosition();
        return new Burst(particle.getType().getName().getKey(), pos.x, pos.y, pos.z, 0, 1, 0, 0, 1, data(particle.getData()));
    }

    private static Burst particle(PacketSendEvent event) {
        var packet = new WrapperPlayServerParticle(event);
        var position = packet.getPosition();
        var offset = packet.getOffset();
        float speed = packet.getMaxSpeed();
        if (!Double.isFinite(position.x) || !Double.isFinite(position.y) || !Double.isFinite(position.z)
                || !Float.isFinite(offset.x) || !Float.isFinite(offset.y) || !Float.isFinite(offset.z) || !Float.isFinite(speed)) return null;
        var particle = packet.getParticle();
        return new Burst(particle.getType().getName().getKey(), position.x, position.y, position.z,
                Math.clamp(packet.getParticleCount(), 0, MAX_PARTICLES), offset.x, offset.y, offset.z, speed, data(particle.getData()));
    }

    private static String blockState(WrappedBlockState block) {
        String state = block.toString();
        if (state == null) state = block.getType().getName();
        return state.startsWith("minecraft:") ? state : "minecraft:" + state;
    }

    private static Object data(ParticleData data) {
        return switch (data) {
            case ParticleBlockStateData block -> blockState(block.getBlockState());
            case ParticleItemStackData item -> item.getItemStack().getType().getName().toString();
            case ParticleColorData color -> color.getColor() & 0xFFFFFF;
            case ParticleDustData dust -> new Dust(dust.getColor().asRGB(), dust.getScale());
            case ParticleDustColorTransitionData dust -> new Dust(dust.getStart().asRGB(), dust.getScale());
            case ParticleSpellData spell -> spell.getColor().asRGB();
            case null, default -> null;
        };
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void hurt(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof LivingEntity entity) || event.getDamage() <= 0) return;
        if (packets == null && event instanceof EntityDamageByEntityEvent attack && attack.getDamager() instanceof Player player
                && attack.getCause() == EntityDamageEvent.DamageCause.ENTITY_ATTACK && player.getFallDistance() > 1.5 && !player.isGliding()) {
            var item = player.getInventory().getItemInMainHand();
            if (item.getType() == Material.MACE) {
                Location floor = entity.getLocation().subtract(0, .2, 0);
                emit(floor.getWorld(), smash(floor.getBlockX(), floor.getBlockY(), floor.getBlockZ(), 750));
                if (item.containsEnchantment(Enchantment.WIND_BURST)) emit(player.getWorld(), gust(player.getLocation(), true));
            }
        }
        UUID id = entity.getUniqueId();
        boolean sampled = false;
        Burst critical = null, enchanted = null, indicators = null;
        for (var entry : routes.entrySet()) {
            for (PlayerSceneEncoder view : entry.getValue().views) {
                int mask = view.actor(id);
                if (mask == 0 && !id.equals(entry.getKey())) continue;
                view.signal(mask, false);
                if (!view.particlesEnabled()) continue;
                if (!sampled) {
                    sampled = true;
                    Location location = entity.getLocation().add(0, entity.getHeight() * .5, 0);
                    if (event instanceof EntityDamageByEntityEvent attack) {
                        if (attack.isCritical()) critical = burst("crit", location, 12, .22f, .34f, .12f, null);
                        if (attack.getDamager() instanceof Player player && !player.getInventory().getItemInMainHand().getEnchantments().isEmpty())
                            enchanted = burst("enchanted_hit", location, 12, .22f, .34f, .12f, null);
                    }
                    if (packets == null && event.getFinalDamage() > 2) {
                        int count = Math.min(MAX_PARTICLES, (int) (event.getFinalDamage() * .5));
                        indicators = burst("damage_indicator", location, count, .1f, 0, .2f, null);
                    }
                }
                UUID source = id.equals(entry.getKey()) ? null : id;
                if (critical != null) view.particle(critical, source);
                if (enchanted != null) view.particle(enchanted, source);
                if (indicators != null) view.particle(indicators, source);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(EntityDeathEvent event) {
        UUID id = event.getEntity().getUniqueId();
        for (var route : routes.values()) for (var view : route.views) view.signal(view.actor(id), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void resurrect(EntityResurrectEvent event) {
        LivingEntity entity = event.getEntity();
        emit(entity, burst("totem_of_undying", entity.getLocation().add(0, entity.getHeight() * .5, 0), MAX_PARTICLES, .25f, .5f, .25f, null));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        if (!event.getItem().getType().isEdible()) return;
        Location mouth = event.getPlayer().getEyeLocation();
        mouth.add(mouth.getDirection().multiply(.5)).subtract(0, .25, 0);
        emit(event.getPlayer(), burst("item", mouth, 16, .08f, .08f, .08f, event.getItem().getType().getKey().toString()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) {
        Block block = event.getBlock();
        var viewers = routes.get(event.getPlayer().getUniqueId());
        if (packets != null && (viewers == null || !viewers.particles && !viewers.sounds)) return;
        BlockData data = block.getBlockData();
        Location center = block.getLocation().add(.5, .5, .5);
        Burst burst = packets == null || viewers.particles ? burst("block", center, MAX_PARTICLES, .28f, .28f, .12f, data.getAsString()) : null;
        Cue cue = packets == null || viewers.sounds ? Cue.broken(data, center.getX(), center.getY(), center.getZ()) : null;
        if (packets == null) {
            String world = block.getWorld().getName();
            for (var route : routes.values()) for (var view : route.views) {
                if (!view.inWorld(world)) continue;
                view.particle(burst);
                view.sound(cue);
            }
        } else for (var view : viewers.views) {
            if (burst != null) view.particle(burst);
            if (cue != null) view.sound(cue);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void wind(ProjectileHitEvent event) {
        if (packets != null) return;
        var projectile = event.getEntity();
        if (projectile instanceof WindCharge || projectile instanceof BreezeWindCharge)
            emit(projectile.getWorld(), gust(projectile.getLocation(), projectile instanceof BreezeWindCharge));
    }

    private static Burst gust(Location at, boolean large) {
        return new Burst(large ? "gust_emitter_large" : "gust_emitter_small", at.getX(), at.getY(), at.getZ(), 0, 1, 0, 0, 1, null);
    }

    private static Burst smash(int x, int y, int z, int count) {
        return new Burst("smash_attack", x + .5, y + 1, z + .5, 1, 0, 0, 0, Math.clamp(count, 1, 750), null);
    }

    private void emit(World world, Burst burst) {
        for (var route : routes.values()) {
            if (!route.particles) continue;
            for (var view : route.views) if (view.inWorld(world.getName())) view.particle(burst);
        }
    }

    private void emit(LivingEntity source, Burst burst) {
        UUID id = source.getUniqueId();
        for (var entry : routes.entrySet()) {
            if (!entry.getValue().particles) continue;
            for (var view : entry.getValue().views) {
                if (id.equals(entry.getKey()) || view.actor(id) != 0) view.particle(burst, id.equals(entry.getKey()) ? null : id);
            }
        }
    }

    private static Burst burst(String path, Location at, int count, float spread, float height, float speed, Object data) {
        return new Burst(path, at.getX(), at.getY(), at.getZ(), count, spread, height, spread, speed, data);
    }

    private record Dust(int color, float scale) {}

    private static boolean inRange(long dx, long dy, long dz) {
        int range = PARTICLE_RANGE * SCALE;
        return dx >= -range && dx <= range && dy >= -range && dy <= range && dz >= -range && dz <= range
                && dx * dx + dy * dy + dz * dz <= range * range;
    }

    record Cue(String id, double x, double y, double z, int entity, float volume, float pitch, int blockState) {
        static Cue broken(BlockData data, double x, double y, double z) {
            var group = data.getSoundGroup();
            return new Cue(group.getBreakSound().getKey().toString(), x, y, z, -1, (group.getVolume() + 1) * .5f, group.getPitch() * .8f, -1);
        }

        static Cue of(Sound sound, double x, double y, double z, int entity, float volume, float pitch) {
            if (sound == null || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(volume) || volume <= 0 || !Float.isFinite(pitch)) return null;
            String id = sound.getSoundId().toString();
            if (id.length() > 256 || "minecraft:intentionally_empty".equals(id)) return null;
            return new Cue(id, x, y, z, entity, Math.min(volume, 16), Math.clamp(pitch, .5f, 2f), -1);
        }

        Object[] row(Player player, long px, long py, long pz) {
            double sx = x, sy = y, sz = z;
            if (entity >= 0) {
                var source = entity == player.getEntityId() ? player : SpigotConversionUtil.getEntityById(player.getWorld(), entity);
                if (source == null || source != player && !PlayerPreviewScene.shown(player, source)) return null;
                Location at = source.getLocation();
                sx = at.getX();
                sy = at.getY();
                sz = at.getZ();
            }
            long dx = Math.round(sx * SCALE) - px, dy = Math.round(sy * SCALE) - py, dz = Math.round(sz * SCALE) - pz;
            if (!inRange(dx, dy, dz)) return null;
            if (!player.isChunkSent(Chunk.getChunkKey((int) Math.floor(sx) >> 4, (int) Math.floor(sz) >> 4))) return null;
            if (blockState >= 0) {
                var data = SpigotConversionUtil.toBukkitBlockData(WrappedBlockState.getByGlobalId(blockState, false));
                Cue cue = broken(data, sx, sy, sz);
                return new Object[]{cue.id, dx, dy, dz, cue.volume, cue.pitch};
            }
            return new Object[]{id, dx, dy, dz, volume, pitch};
        }
    }

    record Burst(String path, double x, double y, double z, int count, float sx, float sy, float sz, float speed, Object data) {
        boolean near(long px, long py, long pz) {
            double dx = x * SCALE - px, dy = y * SCALE - py, dz = z * SCALE - pz;
            int range = PARTICLE_RANGE * SCALE;
            return dx * dx + dy * dy + dz * dz <= range * range;
        }

        Object[] row(long px, long py, long pz, String worldName, boolean particleScale) {
            long dx = Math.round(x * SCALE) - px, dy = Math.round(y * SCALE) - py, dz = Math.round(z * SCALE) - pz;
            if (!inRange(dx, dy, dz)) return null;
            Object value = data;
            if (data instanceof Dust dust) {
                if (particleScale && dust.scale != 1 && Float.isFinite(dust.scale))
                    return new Object[]{path, dx, dy, dz, count, sx, sy, sz, speed, dust.color, Math.clamp(dust.scale, .01f, 4)};
                value = dust.color;
            } else if (path.equals("smash_attack")) {
                int bx = (int) Math.floor(x), by = (int) y - 1, bz = (int) Math.floor(z);
                World world = Bukkit.getWorld(worldName);
                if (world == null || by < world.getMinHeight() || by >= world.getMaxHeight() || !world.isChunkLoaded(bx >> 4, bz >> 4)) return null;
                var block = world.getBlockData(bx, by, bz);
                if (block.getMaterial().isAir()) return null;
                value = block.getAsString();
            }
            return value == null ? new Object[]{path, dx, dy, dz, count, sx, sy, sz, speed}
                    : new Object[]{path, dx, dy, dz, count, sx, sy, sz, speed, value};
        }
    }
}
