package restudio.resync.worldgen.runtime;

import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.SpawnCategory;
import org.bukkit.entity.WaterMob;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.BoundingBox;

import restudio.resync.worldgen.data.WorldGenSpawnRule;
import restudio.resync.worldgen.pipeline.EvalContext;
import restudio.resync.worldgen.pipeline.TerrainPipeline;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public class WorldGenRuntimeListener implements Listener {
    private static final int MAX_WORLDGEN_ENTITY_TOTAL = 96;
    private static final int MAX_WORLDGEN_ENTITY_NEARBY = 10;
    private static final long SPAWN_COOLDOWN_MILLIS = 1500L;
    private record SpawnAdmission(TerrainPipeline pipeline, WorldGenSpawnRule rule, EntityType type, Location location) {
    }

    private final ThreadLocal<SpawnAdmission> admission = new ThreadLocal<>();
    private final Plugin plugin;
    private final Map<String, Long> spawnCooldowns = new ConcurrentHashMap<>();

    public WorldGenRuntimeListener(Plugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (!event.isCancelled()) {
            String worldName = event.getWorld().getName();
            WorldGenRuntimeRegistry.unregister(worldName);
            spawnCooldowns.keySet().removeIf(key -> key.startsWith(worldName + ":"));
        }
    }

    @EventHandler
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        SpawnAdmission pending = admission.get();
        if (pending != null && event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.CUSTOM
            && event.getEntityType() == pending.type() && event.getLocation().getWorld() == pending.location().getWorld()
            && event.getLocation().distanceSquared(pending.location()) < 0.000001) {
            if (!matches(pending.pipeline(), pending.rule(), event.getLocation()) || !validSpace(pending.rule(), event.getEntity())) {
                event.setCancelled(true);
            }
            return;
        }
        TerrainPipeline pipeline = WorldGenRuntimeRegistry.get(event.getLocation().getWorld());
        if (pipeline == null || event.getSpawnReason() != CreatureSpawnEvent.SpawnReason.NATURAL) {
            return;
        }
        Location location = event.getLocation();
        String biome = pipeline.getBiomeChoice(location.getBlockX(), location.getBlockY(), location.getBlockZ(), location.getWorld().getSeed(), location.getWorld()).biomeId();
        if (pipeline.isVanillaSpawnsEnabled(biome)) {
            return;
        }
        event.setCancelled(true);
        if (pipeline.getSpawnRules().isEmpty()) {
            return;
        }
        WorldGenSpawnRule rule = selectRule(pipeline, pipeline.getSpawnRules(), event.getLocation(), event.getEntity());
        if (rule == null || !canAttemptSpawn(event.getLocation(), rule.getCategory())) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> spawnRule(pipeline, rule, event.getLocation()));
    }

    private boolean canAttemptSpawn(Location location, String category) {
        if (location == null || location.getWorld() == null) {
            return false;
        }
        String key = location.getWorld().getName() + ":" + (location.getBlockX() >> 4) + ":" + (location.getBlockZ() >> 4) + ":" + category;
        long now = System.currentTimeMillis();
        Long previous = spawnCooldowns.get(key);
        if (previous != null && now - previous < SPAWN_COOLDOWN_MILLIS) {
            return false;
        }
        spawnCooldowns.put(key, now);
        return true;
    }

    private WorldGenSpawnRule selectRule(TerrainPipeline pipeline, List<WorldGenSpawnRule> rules, Location location, LivingEntity original) {
        if (rules == null || rules.isEmpty() || location == null) {
            return null;
        }
        long total = 0;
        List<WorldGenSpawnRule> eligible = new ArrayList<>();
        for (WorldGenSpawnRule rule : rules) {
            if (matchesCategory(rule, original) && matches(pipeline, rule, location)) {
                eligible.add(rule);
                total += Math.max(1, rule.getWeight());
            }
        }
        if (total <= 0) return null;
        long pick = ThreadLocalRandom.current().nextLong(total);
        for (WorldGenSpawnRule rule : eligible) {
            pick -= Math.max(1, rule.getWeight());
            if (pick < 0) return rule;
        }
        return null;
    }

    private boolean matchesCategory(WorldGenSpawnRule rule, LivingEntity original) {
        if (rule == null || rule.getCategory() == null || original == null) {
            return false;
        }
        SpawnCategory category = switch (rule.getCategory().toLowerCase(Locale.ROOT)) {
            case "monster" -> SpawnCategory.MONSTER;
            case "creature" -> SpawnCategory.ANIMAL;
            case "ambient" -> SpawnCategory.AMBIENT;
            case "axolotls" -> SpawnCategory.AXOLOTL;
            case "underground_water_creature" -> SpawnCategory.WATER_UNDERGROUND_CREATURE;
            case "water_creature" -> SpawnCategory.WATER_ANIMAL;
            case "water_ambient" -> SpawnCategory.WATER_AMBIENT;
            case "misc" -> SpawnCategory.MISC;
            default -> null;
        };
        return category != null && original.getSpawnCategory() == category;
    }

    private boolean matches(TerrainPipeline pipeline, WorldGenSpawnRule rule, Location location) {
        if (rule == null || location == null || location.getWorld() == null) return false;
        World world = location.getWorld();
        EvalContext context = new EvalContext(location.getBlockX(), location.getBlockY(), location.getBlockZ(), world.getSeed(), world);
        PlacementRules placement = rule.getPlacementRules();
        if (location.getY() < placement.number("min_y", pipeline, context, rule.getMinY())
            || location.getY() > placement.number("max_y", pipeline, context, rule.getMaxY())) return false;
        Block below = world.getBlockAt(location.getBlockX(), location.getBlockY() - 1, location.getBlockZ());
        if (!placement.matches(pipeline, context, () -> slope(location), below.getType())) return false;
        long densitySeed = world.getSeed() ^ location.getBlockX() * 341873128712L ^ location.getBlockZ() * 132897987541L
            ^ location.getBlockY() * 8311511L ^ world.getFullTime() * 73428767L ^ Objects.hashCode(rule.getEntityType());
        double densitySample = (mix(densitySeed) >>> 11) * 0x1.0p-53;
        if (densitySample >= placement.density(pipeline, context)) return false;
        if (placement.anchor() == PlacementRules.Anchor.SURFACE || placement.anchor() == PlacementRules.Anchor.UNDERGROUND) {
            int surface = world.getHighestBlockYAt(location.getBlockX(), location.getBlockZ(), HeightMap.OCEAN_FLOOR);
            if (placement.anchor() == PlacementRules.Anchor.SURFACE && location.getBlockY() - 1 != surface
                || placement.anchor() == PlacementRules.Anchor.UNDERGROUND && location.getBlockY() >= surface) return false;
        }
        if (placement.anchor() == PlacementRules.Anchor.SUBMERGED && location.getBlock().getType() != Material.WATER) return false;
        if (location.getBlock().getLightLevel() < placement.number("min_light", pipeline, context, rule.getMinLight())
            || location.getBlock().getLightLevel() > placement.number("max_light", pipeline, context, rule.getMaxLight())) {
            return false;
        }
        if (rule.getBlockBelow() != null && !rule.getBlockBelow().isBlank()) {
            Material required = rule.getBlockBelowMaterial();
            if (required == null || location.clone().subtract(0, 1, 0).getBlock().getType() != required) {
                return false;
            }
        }
        long time = location.getWorld().getTime();
        if ("day".equalsIgnoreCase(rule.getTime()) && time >= 12300 && time <= 23850) {
            return false;
        }
        if ("night".equalsIgnoreCase(rule.getTime()) && (time < 12300 || time > 23850)) {
            return false;
        }
        if ("clear".equalsIgnoreCase(rule.getWeather()) && location.getWorld().hasStorm()) {
            return false;
        }
        if ("rain".equalsIgnoreCase(rule.getWeather()) && (!location.getWorld().hasStorm() || location.getWorld().isThundering())) {
            return false;
        }
        if ("thunder".equalsIgnoreCase(rule.getWeather()) && !location.getWorld().isThundering()) {
            return false;
        }
        String biomeId = pipeline.getBiomeChoice(location.getBlockX(), location.getBlockY(), location.getBlockZ(), world.getSeed(), world).biomeId();
        Object requiredBiome = placement.value("biome", pipeline, context, "");
        String requiredId = PlacementRules.biomeId(requiredBiome);
        if (!requiredId.isBlank()) return requiredId.equalsIgnoreCase(biomeId);
        if (rule.getBiomeFilters() != null && !rule.getBiomeFilters().isEmpty()) {
            return rule.getBiomeFilters().stream().anyMatch(filter -> filter != null && PlacementRules.biomeId(filter).equalsIgnoreCase(biomeId));
        }
        return true;
    }

    private void spawnRule(TerrainPipeline pipeline, WorldGenSpawnRule rule, Location location) {
        if (location == null || location.getWorld() == null || Bukkit.getWorld(location.getWorld().getUID()) != location.getWorld()
            || WorldGenRuntimeRegistry.get(location.getWorld()) != pipeline || !location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            return;
        }
        EntityType type = pipeline.entityType(rule.getEntityType(), EntityType.ZOMBIE);
        if (type.getEntityClass() == null || !LivingEntity.class.isAssignableFrom(type.getEntityClass()) || !canSpawnMore(location, type)) {
            return;
        }
        int minGroup = Math.max(1, Math.min(4, rule.getMinGroup()));
        int maxGroup = Math.max(minGroup, Math.min(4, rule.getMaxGroup()));
        int count = ThreadLocalRandom.current().nextInt(minGroup, maxGroup + 1);
        for (int i = 0; i < count; i++) {
            if (!canSpawnMore(location, type)) {
                return;
            }
            Location spawnLocation = location.clone().add(ThreadLocalRandom.current().nextDouble(-2, 2), 0, ThreadLocalRandom.current().nextDouble(-2, 2));
            if (spawnLocation.getWorld() != null && type.isSpawnable()
                && spawnLocation.getWorld().isChunkLoaded(spawnLocation.getBlockX() >> 4, spawnLocation.getBlockZ() >> 4)
                && matches(pipeline, rule, spawnLocation)) {
                SpawnAdmission previous = admission.get();
                admission.set(new SpawnAdmission(pipeline, rule, type, spawnLocation.clone()));
                try {
                    spawnLocation.getWorld().spawnEntity(spawnLocation, type);
                } finally {
                    if (previous == null) admission.remove();
                    else admission.set(previous);
                }
            }
        }
    }

    private boolean validSpace(WorldGenSpawnRule rule, LivingEntity entity) {
        Location location = entity.getLocation();
        World world = location.getWorld();
        if (world == null) return false;
        BoundingBox bounds = entity.getBoundingBox();
        if (bounds.getMinY() < world.getMinHeight() || bounds.getMaxY() > world.getMaxHeight()) return false;
        boolean water = "water_creature".equalsIgnoreCase(rule.getCategory()) || "water_ambient".equalsIgnoreCase(rule.getCategory())
            || "underground_water_creature".equalsIgnoreCase(rule.getCategory()) || "axolotls".equalsIgnoreCase(rule.getCategory());
        water |= entity instanceof WaterMob || entity.getType() == EntityType.GUARDIAN || entity.getType() == EntityType.ELDER_GUARDIAN;
        boolean amphibious = entity.getType() == EntityType.DROWNED || entity.getType() == EntityType.TURTLE || entity.getType() == EntityType.FROG;
        boolean lava = entity.getType() == EntityType.STRIDER || entity.getType() == EntityType.MAGMA_CUBE || entity.getType() == EntityType.BLAZE;
        boolean flying = (entity.getType() == EntityType.GHAST || entity.getType() == EntityType.PHANTOM || entity.getType() == EntityType.WITHER
            || entity.getType() == EntityType.ENDER_DRAGON) || "ambient".equalsIgnoreCase(rule.getCategory()) || entity.getType() == EntityType.VEX
            || entity.getType() == EntityType.ALLAY || entity.getType() == EntityType.BEE;
        for (int x = (int) Math.floor(bounds.getMinX()); x < Math.ceil(bounds.getMaxX()); x++) {
            for (int z = (int) Math.floor(bounds.getMinZ()); z < Math.ceil(bounds.getMaxZ()); z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
                for (int y = (int) Math.floor(bounds.getMinY()); y < Math.ceil(bounds.getMaxY()); y++) {
                    Block block = world.getBlockAt(x, y, z);
                    if (block.getCollisionShape().overlaps(bounds.clone().shift(-x, -y, -z)) || !lava && block.getType() == Material.LAVA
                        || water && block.getType() != Material.WATER || !water && !amphibious && block.getType() == Material.WATER) return false;
                }
            }
        }
        return water || flying || amphibious && location.getBlock().getType() == Material.WATER
            || lava && location.getBlock().getType() == Material.LAVA
            || world.getBlockAt(location.getBlockX(), location.getBlockY() - 1, location.getBlockZ()).getType().isSolid();
    }

    private double slope(Location location) {
        World world = location.getWorld();
        int x = location.getBlockX();
        int z = location.getBlockZ();
        int origin = world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR);
        int difference = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (Math.abs(dx) + Math.abs(dz) != 1) continue;
                if (!world.isChunkLoaded((x + dx) >> 4, (z + dz) >> 4)) return Double.NaN;
                difference = Math.max(difference, Math.abs(world.getHighestBlockYAt(x + dx, z + dz, HeightMap.OCEAN_FLOOR) - origin));
            }
        }
        return Math.toDegrees(Math.atan(difference));
    }

    private static long mix(long value) {
        value = (value ^ value >>> 30) * 0xbf58476d1ce4e5b9L;
        value = (value ^ value >>> 27) * 0x94d049bb133111ebL;
        return value ^ value >>> 31;
    }

    private boolean canSpawnMore(Location location, EntityType type) {
        if (location == null || location.getWorld() == null || type == null) {
            return false;
        }
        World world = location.getWorld();
        long total = world.getLivingEntities().stream().filter(entity -> entity.getType() == type).count();
        if (total >= MAX_WORLDGEN_ENTITY_TOTAL) {
            return false;
        }
        long nearby = world.getNearbyEntities(location, 32, 16, 32).stream()
            .filter(LivingEntity.class::isInstance)
            .filter(entity -> entity.getType() == type)
            .count();
        return nearby < MAX_WORLDGEN_ENTITY_NEARBY;
    }
}
