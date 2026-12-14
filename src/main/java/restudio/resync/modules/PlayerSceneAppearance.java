package restudio.resync.modules;

import com.google.gson.Gson;
import io.papermc.paper.datacomponent.DataComponentTypes;
import org.bukkit.Color;
import org.bukkit.DyeColor;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Axolotl;
import org.bukkit.entity.Bat;
import org.bukkit.entity.Bee;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Bogged;
import org.bukkit.entity.Cat;
import org.bukkit.entity.Chicken;
import org.bukkit.entity.Cow;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Display;
import org.bukkit.entity.EnderSignal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Fox;
import org.bukkit.entity.Frog;
import org.bukkit.entity.Ghast;
import org.bukkit.entity.Goat;
import org.bukkit.entity.Horse;
import org.bukkit.entity.IronGolem;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Llama;
import org.bukkit.entity.MushroomCow;
import org.bukkit.entity.OminousItemSpawner;
import org.bukkit.entity.Panda;
import org.bukkit.entity.Parrot;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.entity.PufferFish;
import org.bukkit.entity.Rabbit;
import org.bukkit.entity.Salmon;
import org.bukkit.entity.Sheep;
import org.bukkit.entity.Shulker;
import org.bukkit.entity.Sittable;
import org.bukkit.entity.SizedFireball;
import org.bukkit.entity.Slime;
import org.bukkit.entity.Snowman;
import org.bukkit.entity.Steerable;
import org.bukkit.entity.Strider;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.ThrowableProjectile;
import org.bukkit.entity.Trident;
import org.bukkit.entity.TropicalFish;
import org.bukkit.entity.Vex;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Wither;
import org.bukkit.entity.WitherSkull;
import org.bukkit.entity.Wolf;
import org.bukkit.entity.ZombieVillager;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Transformation;
import org.joml.Matrix4f;
import restudio.resync.customcontent.CustomContentAccess;
import restudio.resync.customcontent.CustomContentProvider.Furniture;
import restudio.resync.customcontent.ItemStackPreviewMetadata;
import restudio.resync.protocol.PlayerSceneTrait;
import restudio.resync.protocol.PlayerSceneView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static restudio.resync.protocol.PlayerSceneTrait.*;

final class PlayerSceneAppearance {
    private static final Gson JSON = new Gson();
    static final Set<String> VISUAL_COMPONENTS = Set.of("minecraft:item_model", "minecraft:custom_model_data", "minecraft:damage",
            "minecraft:max_damage", "minecraft:dyed_color", "minecraft:trim", "minecraft:banner_patterns", "minecraft:base_color",
            "minecraft:potion_contents", "minecraft:map_color", "minecraft:firework_explosion", "minecraft:enchantment_glint_override",
            "minecraft:profile", "minecraft:instrument", "minecraft:jukebox_playable", "minecraft:pot_decorations");
    private static final ClassValue<Optional<Method>> VARIANTS = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            for (String name : List.of("getVariant", "getWeatheringState", "isActive")) {
                try {
                    return Optional.of(type.getMethod(name));
                } catch (NoSuchMethodException unavailable) {
                    continue;
                }
            }
            return Optional.empty();
        }
    };

    private final List<Object> traits = new ArrayList<>(8);
    private final Map<UUID, ObjectState> objects = new HashMap<>();

    private static final class ObjectState {
        int age, seen, flags, color, detonation;
        ItemStack stack;
        Furniture display;
        BlockData block;
        Transformation transform;
        ItemDisplay.ItemDisplayTransform context;
        Display.Billboard billboard;
        List<Object> traits;
    }

    void prune(int tick) {
        if (!objects.isEmpty()) objects.values().removeIf(value -> value.seen != tick);
    }

    private ObjectState state(Entity entity) {
        UUID id = entity.getUniqueId();
        ObjectState state = objects.get(id);
        if (state == null) {
            state = new ObjectState();
            state.age = Math.max(0, entity.getTicksLived());
            objects.put(id, state);
        }
        return state;
    }

    Furniture display(ItemDisplay item, Player viewer, int tick) {
        ObjectState state = state(item);
        if (state.seen == tick && state.display != null) return state.display;
        var service = CustomContentAccess.getService();
        Furniture display = service == null ? null : service.furniture(item, viewer);
        if (display == null) {
            display = new Furniture(item.getItemStack(), item.getItemDisplayTransform(), item.getTransformation(), item.getBillboard(), item.getBrightness());
        }
        state.seen = tick;
        return state.display = display;
    }

    List<Object> object(Entity entity, Player viewer, int tick) {
        ObjectState state = state(entity);
        int flags = 0;
        if (entity instanceof AbstractArrow arrow) {
            if (arrow.isInBlock()) flags |= 1;
            if (arrow.isCritical()) flags |= 2;
            if (arrow instanceof Trident trident && trident.hasGlint()) flags |= 8;
        } else if (entity instanceof WitherSkull skull && skull.isCharged()) flags |= 4;
        Color tint = entity instanceof Arrow arrow ? arrow.getColor() : null;
        int color = tint == null ? -1 : tint.asRGB();
        ItemStack stack = entity instanceof Item item ? item.getItemStack() : state.stack;
        boolean changed = false;
        if (entity instanceof TNTPrimed tnt) {
            int fuse = Math.max(0, tnt.getFuseTicks());
            if (state.traits == null || state.detonation != tick + fuse) {
                state.detonation = tick + fuse;
                state.age = PlayerSceneView.DEFAULT_TNT_FUSE - fuse;
                changed = true;
            }
        } else if (entity instanceof Display display) {
            Furniture model = display instanceof ItemDisplay item ? display(item, viewer, tick) : null;
            Transformation transform = model == null ? display.getTransformation() : model.transform();
            Display.Billboard billboard = model == null ? display.getBillboard() : model.billboard();
            Display.Brightness brightness = model == null ? display.getBrightness() : model.brightness();
            if (brightness != null && brightness.getBlockLight() == 15) flags |= 16;
            BlockData block = display instanceof BlockDisplay blocks ? blocks.getBlock() : null;
            ItemDisplay.ItemDisplayTransform context = model == null ? null : model.context();
            if (model != null) {
                stack = model.stack();
                if (stack.getType().isAir()) return null;
            }
            changed = context != state.context || billboard != state.billboard || !transform.equals(state.transform) || !Objects.equals(block, state.block);
            if (changed) {
                state.context = context;
                state.billboard = billboard;
                state.transform = transform;
                state.block = block;
            }
        }
        state.seen = tick;
        if (!changed && state.traits != null && flags == state.flags && color == state.color && Objects.equals(stack, state.stack)) return state.traits;
        if (state.traits == null) {
            if (entity instanceof ThrowableProjectile thrown && !(entity instanceof Trident)) stack = thrown.getItem();
            else if (entity instanceof SizedFireball fireball) stack = fireball.getDisplayItem();
            else if (entity instanceof Firework rocket) stack = rocket.getItem();
            else if (entity instanceof EnderSignal eye) stack = eye.getItem();
            else if (entity instanceof OminousItemSpawner spawner) stack = spawner.getItem();
        }
        state.stack = stack == null ? null : stack.clone();
        state.flags = flags;
        state.color = color;
        traits.clear();
        value(AGE, state.age);
        if (state.transform != null) {
            if (state.context != null) value(DISPLAY_ITEM, state.context.name().toLowerCase(Locale.ROOT));
            if (state.block != null) value(DISPLAY_BLOCK, state.block.getAsString());
            if (state.billboard != Display.Billboard.FIXED) value(BILLBOARD, state.billboard.name().toLowerCase(Locale.ROOT));
            if ((flags & 16) != 0) flag(FULL_BRIGHT);
            Transformation transform = state.transform;
            Matrix4f matrix = new Matrix4f().translate(transform.getTranslation()).rotate(transform.getLeftRotation())
                    .scale(transform.getScale()).rotate(transform.getRightRotation());
            if ((matrix.determineProperties().properties() & Matrix4f.PROPERTY_IDENTITY) == 0 && matrix.isFinite()) {
                List<Float> values = new ArrayList<>(16);
                for (float part : matrix.get(new float[16])) values.add(part);
                value(DISPLAY_MATRIX, values);
            }
        }
        if ((flags & 1) != 0) flag(IN_GROUND);
        if ((flags & 2) != 0) flag(CRITICAL);
        if ((flags & 4) != 0) flag(CHARGED);
        if ((flags & 8) != 0) flag(GLINT);
        if (color != -1) value(TIPPED, color);
        if (stack != null && !stack.getType().isAir()) {
            Boolean glint = stack.getData(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE);
            if (glint != null ? glint : !stack.getEnchantments().isEmpty()) flag(GLINT);
            key(ITEM, stack.getType());
            if (stack.getAmount() > 1) value(COUNT, stack.getAmount());
            if (stack.hasItemMeta()) {
                Map<String, Object> metadata = ItemStackPreviewMetadata.fromStack(stack);
                metadata.remove("material");
                if (metadata.get("components") instanceof Map<?, ?> components) {
                    components.keySet().retainAll(VISUAL_COMPONENTS);
                    if (components.isEmpty() || JSON.toJson(components).length() > 4096) metadata.remove("components");
                }
                if (!metadata.isEmpty()) value(VISUAL, metadata);
            }
        }
        return state.traits = List.copyOf(traits);
    }

    List<Object> read(LivingEntity mob, String type, List<Object> previous) {
        traits.clear();
        capture(mob, type);
        return traits.equals(previous) ? previous : List.copyOf(traits);
    }

    private void capture(LivingEntity mob, String type) {
        if (mob instanceof Sittable sitting && sitting.isSitting()) flag(SITTING);
        if (mob instanceof Steerable steerable && steerable.hasSaddle()) flag(SADDLE);
        if (mob instanceof AbstractHorse horse) {
            ItemStack saddle = horse.getInventory().getSaddle();
            if (saddle != null && !saddle.getType().isAir()) flag(SADDLE);
        }
        boolean nautilus = type.equals("minecraft:nautilus") || type.equals("minecraft:zombie_nautilus");
        if (mob instanceof Horse || mob instanceof Llama || mob instanceof Wolf || type.equals("minecraft:happy_ghast") || nautilus) {
            var equipment = mob.getEquipment();
            if (equipment != null && mob.canUseEquipmentSlot(EquipmentSlot.BODY)) {
                ItemStack body = equipment.getItem(EquipmentSlot.BODY);
                if (!body.getType().isAir()) key(ARMOR, body.getType());
            }
            if (nautilus && equipment != null && mob.canUseEquipmentSlot(EquipmentSlot.SADDLE)
                    && !equipment.getItem(EquipmentSlot.SADDLE).getType().isAir()) flag(SADDLE);
        }
        switch (mob) {
            case Sheep sheep -> {
                color(sheep.getColor());
                if (sheep.isSheared()) flag(SHEARED);
                if ("jeb_".equals(sheep.getCustomName())) flag(JEB);
            }
            case Cat cat -> {
                key(VARIANT, cat.getCatType());
                if (cat.isTamed()) collar(cat.getCollarColor());
            }
            case Wolf wolf -> {
                key(VARIANT, wolf.getVariant());
                if (wolf.isTamed()) collar(wolf.getCollarColor());
                if (wolf.isAngry()) flag(ANGRY);
            }
            case Horse horse -> value(NUMBER, horse.getColor().ordinal() | horse.getStyle().ordinal() << 8);
            case Llama llama -> value(NUMBER, llama.getColor().ordinal());
            case Axolotl axolotl -> value(NUMBER, axolotl.getVariant().ordinal());
            case Frog frog -> {
                key(VARIANT, frog.getVariant());
                if (frog.isInWater()) flag(SWIMMING);
            }
            case Parrot parrot -> {
                value(NUMBER, parrot.getVariant().ordinal());
                if (parrot.isDancing()) flag(DANCING);
                if (!parrot.isOnGround() && !parrot.isSitting()) flag(FLYING);
            }
            case Rabbit rabbit -> {
                Rabbit.Type variant = rabbit.getRabbitType();
                value(RABBIT, variant == Rabbit.Type.THE_KILLER_BUNNY ? 99 : variant.ordinal());
                if ("Toast".equals(rabbit.getCustomName())) value(NAME, "Toast");
            }
            case TropicalFish fish -> {
                int pattern = fish.getPattern().ordinal();
                value(NUMBER, pattern / 6 | (pattern % 6) << 8 | fish.getBodyColor().ordinal() << 16 | fish.getPatternColor().ordinal() << 24);
            }
            case PufferFish fish -> value(PUFF, fish.getPuffState());
            case Shulker shulker -> color(shulker.getColor());
            case MushroomCow cow -> value(TYPE, lower(cow.getVariant()));
            case Fox fox -> {
                value(TYPE, lower(fox.getFoxType()));
                if (fox.isSleeping()) flag(SLEEPING);
            }
            case Panda panda -> {
                value(GENE, lower(panda.getCombinedGene()));
                if (panda.isScared()) flag(SCARED);
                if (panda.isEating()) flag(EATING);
            }
            case Villager villager -> {
                key(VILLAGE, villager.getVillagerType());
                key(PROFESSION, villager.getProfession());
                value(LEVEL, villager.getVillagerLevel());
            }
            case ZombieVillager villager -> {
                key(VILLAGE, villager.getVillagerType());
                key(PROFESSION, villager.getVillagerProfession());
            }
            case Bee bee -> {
                if (bee.hasNectar()) flag(NECTAR);
                if (bee.hasStung()) flag(STUNG);
                if (bee.getAnger() > 0) flag(ANGRY);
            }
            case Goat goat -> {
                if (!goat.hasLeftHorn()) off(LEFT_HORN);
                if (!goat.hasRightHorn()) off(RIGHT_HORN);
            }
            case IronGolem golem -> {
                double health = golem.getHealth() / golem.getMaxHealth();
                if (health < .75) value(CRACKS, health < .25 ? "high" : health < .5 ? "medium" : "low");
            }
            case Slime slime -> value(SIZE, slime.getSize());
            case Strider strider -> { if (strider.isShivering()) flag(SHIVERING); }
            case Snowman snowman -> { if (snowman.isDerp()) off(PUMPKIN); }
            case Bat bat -> { if (!bat.isAwake()) flag(RESTING); }
            case Bogged bogged -> { if (bogged.isSheared()) flag(BOGGED); }
            case Creeper creeper -> { if (creeper.isPowered()) flag(POWERED); }
            case Ghast ghast -> { if (ghast.isCharging()) flag(FIREBALL); }
            case Vex vex -> { if (vex.isCharging()) flag(CHARGING); }
            case Wither wither -> {
                if (wither.getInvulnerableTicks() > 0) flag(INVULNERABLE);
                if (wither.isCharged()) flag(ARMORED);
            }
            default -> {
                if (mob instanceof Cow || mob instanceof Chicken || mob instanceof Pig || mob instanceof Salmon
                        || type.equals("minecraft:zombie_nautilus") || type.equals("minecraft:copper_golem") || type.equals("minecraft:creaking")) {
                    Object value = variant(mob);
                    if (value instanceof Keyed variant) key(VARIANT, variant);
                    else if (value instanceof Enum<?> variant) {
                        if (mob instanceof Salmon) value(SALMON, lower(variant));
                        else if (type.equals("minecraft:copper_golem")) value(WEATHER, lower(variant));
                        else value(VARIANT, lower(variant));
                    } else if (Boolean.TRUE.equals(value)) flag(ACTIVE);
                }
            }
        }
    }

    private static Object variant(LivingEntity mob) {
        Method method = VARIANTS.get(mob.getClass()).orElse(null);
        if (method == null) return null;
        try {
            return method.invoke(mob);
        } catch (ReflectiveOperationException unavailable) {
            return null;
        }
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private void color(DyeColor color) {
        if (color != null) value(COLOR, color.ordinal());
    }

    private void collar(DyeColor color) {
        flag(TAME);
        value(COLLAR, color.ordinal());
    }

    private void key(PlayerSceneTrait trait, Keyed value) {
        if (value == null) return;
        NamespacedKey key = value.getKey();
        value(trait, key.getNamespace().equals("minecraft") ? key.getKey() : key.toString());
    }

    private void flag(PlayerSceneTrait trait) {
        traits.add(trait.code());
    }

    private void off(PlayerSceneTrait trait) {
        traits.add(-trait.code());
    }

    private void value(PlayerSceneTrait trait, Object value) {
        flag(trait);
        traits.add(value);
    }
}
