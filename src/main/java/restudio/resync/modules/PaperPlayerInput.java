package restudio.resync.modules;

import io.papermc.paper.event.player.PlayerArmSwingEvent;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.Vector;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

import static restudio.resync.protocol.PlayerControl.*;

final class PaperPlayerInput {
    private static final String GAME = "net.minecraft.network.protocol.game.";
    private final Class<?> player = Class.forName("net.minecraft.server.level.ServerPlayer");
    private final Class<?> entity = Class.forName("net.minecraft.world.entity.Entity");
    private final Class<?> vector = Class.forName("net.minecraft.world.phys.Vec3");
    private final Class<?> position = Class.forName("net.minecraft.core.BlockPos");
    private final Class<?> direction = Class.forName("net.minecraft.core.Direction");
    private final Class<?> hand = Class.forName("net.minecraft.world.InteractionHand");
    private final Class<?> movement = Class.forName("net.minecraft.world.entity.PositionMoveRotation");
    private final Class<?> input = Class.forName("net.minecraft.world.entity.player.Input");
    private final Class<?> hashedStack = Class.forName("net.minecraft.network.HashedStack");
    private final Class<?> blockHit = Class.forName("net.minecraft.world.phys.BlockHitResult");
    private final Class<?> action = Class.forName(GAME + "ServerboundPlayerActionPacket$Action");
    private final Class<?> command = Class.forName(GAME + "ServerboundPlayerCommandPacket$Action");
    private final Class<?> interact = Class.forName(GAME + "ServerboundInteractPacket");
    private final Field connection = player.getField("connection");
    private final Class<?> listener = connection.getType();
    private final Field menu = player.getField("containerMenu");
    private final Field menuId = menu.getType().getField("containerId");
    private final Method menuState = menu.getType().getMethod("getStateId");
    private final Method broadcast = menu.getType().getMethod("broadcastFullState");
    private final Object emptyStack = hashedStack.getField("EMPTY").get(null);
    private final Object emptyMap = Class.forName("it.unimi.dsi.fastutil.ints.Int2ObjectMaps").getField("EMPTY_MAP").get(null);
    private final Constructor<?> blockPos = position.getConstructor(int.class, int.class, int.class);
    private final Constructor<?> vec = vector.getConstructor(double.class, double.class, double.class);
    private final Constructor<?> hit = blockHit.getConstructor(vector, direction, position, boolean.class);
    private final Constructor<?> keys = input.getConstructor(boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class);
    private final Constructor<?> held = Class.forName(GAME + "ClientboundSetHeldSlotPacket").getConstructor(int.class);
    private final Constructor<?> correction = Class.forName(GAME + "ClientboundPlayerPositionPacket").getConstructor(int.class, movement, Set.class);
    private final Method pose = movement.getMethod("of", entity);
    private final Method send = listener.getMethod("send", Class.forName("net.minecraft.network.protocol.Packet"));
    private final Method travel = player.getMethod("travel", vector);
    private final Method yaw = player.getMethod("setYRot", float.class);
    private final Method pitch = player.getMethod("setXRot", float.class);
    private final Method head = player.getMethod("setYHeadRot", float.class);
    private final Method velocity = player.getMethod("setDeltaMovement", double.class, double.class, double.class);
    private final Method known = player.getMethod("setKnownMovement", vector);
    private final Method restricted = player.getMethod("isMobilityRestricted");
    private final Method crawl = player.getMethod("isVisuallyCrawling");
    private final Class<?> fluids = Class.forName("net.minecraft.tags.FluidTags");
    private final Object water = fluids.getField("WATER").get(null);
    private final Object lava = fluids.getField("LAVA").get(null);
    private final Method fluidHeight = player.getMethod("getFluidHeight", Class.forName("net.minecraft.tags.TagKey"));
    private final Method jumpThreshold = player.getMethod("getFluidJumpThreshold");
    private final Method underwater = player.getMethod("isUnderWater");
    private final Method jumping = player.getMethod("setJumping", boolean.class);
    private final Field collision = entity.getField("horizontalCollision");
    private final Field minor = entity.getField("minorHorizontalCollision");
    private final Method jump = player.getMethod("jumpFromGround");
    private final Method groundedState = player.getMethod("setOnGround", boolean.class);
    private final Method restore = player.getMethod("absSnapTo", double.class, double.class, double.class, float.class, float.class);
    private final Method statistics = player.getMethod("checkMovementStatistics", double.class, double.class, double.class);
    private final Method fall = fallMethod();
    private final boolean legacyFall = fall.getParameterCount() == 4;
    private final Method level = player.getMethod("level");
    private final Method source = level.getReturnType().getMethod("getChunkSource");
    private final Method follow = source.getReturnType().getMethod("move", player);
    private final Packet use = packet("UseItem", hand, int.class, float.class, float.class);
    private final Packet place = packet("UseItemOn", hand, blockHit, int.class);
    private final Packet dig = packet("PlayerAction", action, position, direction, int.class);
    private final Packet swing;
    private final Packet punch;
    private final Packet carried = packet("SetCarriedItem", int.class);
    private final Packet move = packet("PlayerInput", input);
    private final Packet sprint = packet("PlayerCommand", entity, command);
    private final Packet click;
    private final Class<?> clickType;
    private final Method entityHandle;
    private final Method playerHandle;
    private final Method attackLegacy, interactLegacy, handleInteract;
    private final Packet attack, interaction;

    PaperPlayerInput(Player sample) throws ReflectiveOperationException {
        Class<?> swingPacket = null;
        try {
            swingPacket = Class.forName(GAME + "ServerboundSwingPacket");
        } catch (ClassNotFoundException ignored) {
        }
        if (swingPacket == null) {
            swing = null;
            punch = packet("Punch");
        } else {
            swing = new Packet(swingPacket.getConstructor(hand), listener.getMethod("handleAnimate", swingPacket), null);
            punch = null;
        }
        playerHandle = sample.getClass().getMethod("getHandle");
        Class<?> craft = sample.getClass();
        while (craft.getSuperclass() != null && Entity.class.isAssignableFrom(craft.getSuperclass())) craft = craft.getSuperclass();
        entityHandle = craft.getMethod("getHandle");
        Class<?> clickPacket = Class.forName(GAME + "ServerboundContainerClickPacket");
        Constructor<?> create = clickPacket.getConstructors()[0];
        clickType = create.getParameterTypes()[4];
        click = packet("ContainerClick", int.class, int.class, short.class, byte.class, clickType,
                Class.forName("it.unimi.dsi.fastutil.ints.Int2ObjectMap"), hashedStack);
        handleInteract = listener.getMethod("handleInteract", interact);
        if (interact.isRecord()) {
            attack = packet("Attack", int.class);
            interaction = packet("Interact", int.class, hand, vector, boolean.class);
            attackLegacy = interactLegacy = null;
        } else {
            attack = interaction = null;
            attackLegacy = interact.getMethod("createAttackPacket", entity, boolean.class);
            interactLegacy = interact.getMethod("createInteractionPacket", entity, boolean.class, hand);
        }
    }

    private Method fallMethod() throws NoSuchMethodException {
        try {
            return player.getMethod("updateFallDistanceAndCheckFallDamageForClientControlledEntity", vector, boolean.class);
        } catch (NoSuchMethodException ignored) {
            return player.getMethod("doCheckFallDamage", double.class, double.class, double.class, boolean.class);
        }
    }

    private Packet packet(String name, Class<?>... args) throws ReflectiveOperationException {
        Class<?> type = Class.forName(GAME + "Serverbound" + name + "Packet");
        Field timestamp = null;
        if (name.startsWith("UseItem")) {
            try {
                timestamp = type.getField("timestamp");
            } catch (NoSuchFieldException ignored) {
            }
        }
        return new Packet(type.getConstructor(args), listener.getMethod("handle" + name, type), timestamp);
    }

    private record Packet(Constructor<?> create, Method handle, Field timestamp) {
        void apply(Object connection, Object... args) throws ReflectiveOperationException {
            Object value = create.newInstance(args);
            if (timestamp != null) timestamp.setLong(value, System.currentTimeMillis());
            handle.invoke(connection, value);
        }
    }

    private static Object value(Class<?> type, String name) {
        for (Object constant : type.getEnumConstants()) if (((Enum<?>) constant).name().equals(name)) return constant;
        throw new IllegalArgumentException(name);
    }

    Object handle(Player target) throws ReflectiveOperationException { return playerHandle.invoke(target); }

    void steer(Object handle, int mask) throws ReflectiveOperationException {
        move.apply(connection.get(handle), keys.newInstance((mask & FORWARD) != 0, (mask & BACK) != 0, (mask & LEFT) != 0, (mask & RIGHT) != 0,
                (mask & JUMP) != 0, (mask & SNEAK) != 0, (mask & SPRINT) != 0));
    }

    void sprint(Object handle, boolean pressed) throws ReflectiveOperationException {
        sprint.apply(connection.get(handle), handle, value(command, pressed ? "START_SPRINTING" : "STOP_SPRINTING"));
    }

    void face(Object handle, float angle, float tilt) throws ReflectiveOperationException {
        yaw.invoke(handle, angle);
        head.invoke(handle, angle);
        pitch.invoke(handle, tilt);
    }

    boolean restricted(Object handle) throws ReflectiveOperationException { return (boolean) restricted.invoke(handle); }
    boolean crawling(Object handle) throws ReflectiveOperationException { return (boolean) crawl.invoke(handle); }
    boolean underwater(Object handle) throws ReflectiveOperationException { return (boolean) underwater.invoke(handle); }
    boolean blocked(Object handle) throws ReflectiveOperationException { return collision.getBoolean(handle) && !minor.getBoolean(handle); }

    boolean submerged(Object handle, boolean inWater) throws ReflectiveOperationException {
        return (double) fluidHeight.invoke(handle, inWater ? water : lava) > (double) jumpThreshold.invoke(handle);
    }

    void travel(Object handle, double strafe, double forward, boolean jump) throws ReflectiveOperationException {
        if (jump) jumping.invoke(handle, true);
        try {
            travel.invoke(handle, vec.newInstance(strafe, 0d, forward));
        } finally {
            if (jump) jumping.invoke(handle, false);
        }
    }

    void jump(Object handle) throws ReflectiveOperationException { jump.invoke(handle); }

    void velocity(Object handle, double x, double y, double z) throws ReflectiveOperationException { velocity.invoke(handle, x, y, z); }

    void moved(Object handle, Location from, Location to, boolean grounded) throws ReflectiveOperationException {
        double dx = to.getX() - from.getX(), dy = to.getY() - from.getY(), dz = to.getZ() - from.getZ();
        Object delta = vec.newInstance(dx, dy, dz);
        known.invoke(handle, delta);
        follow.invoke(source.invoke(level.invoke(handle)), handle);
        if (legacyFall) fall.invoke(handle, dx, dy, dz, grounded);
        else fall.invoke(handle, delta, grounded);
        statistics.invoke(handle, dx, dy, dz);
    }

    void cancelMove(Object handle, Location from, boolean grounded) throws ReflectiveOperationException {
        restore.invoke(handle, from.getX(), from.getY(), from.getZ(), from.getYaw(), from.getPitch());
        head.invoke(handle, from.getYaw());
        groundedState.invoke(handle, grounded);
        velocity(handle, 0, 0, 0);
    }

    void sync(Object handle) throws ReflectiveOperationException {
        send.invoke(connection.get(handle), correction.newInstance(-1, pose.invoke(null, handle), Set.of()));
    }

    void hotbar(Object handle, Player target, int slot) throws ReflectiveOperationException {
        carried.apply(connection.get(handle), slot);
        selected(handle, target.getInventory().getHeldItemSlot());
    }

    void selected(Object handle, int slot) throws ReflectiveOperationException {
        send.invoke(connection.get(handle), held.newInstance(slot));
    }

    void punch(Object handle) throws ReflectiveOperationException {
        if (punch != null) punch.apply(connection.get(handle));
        else swing.apply(connection.get(handle), value(hand, "MAIN_HAND"));
    }

    void swing(Object handle, Player target, boolean offhand) throws ReflectiveOperationException {
        if (swing != null) {
            swing.apply(connection.get(handle), value(hand, offhand ? "OFF_HAND" : "MAIN_HAND"));
        } else if (new PlayerArmSwingEvent(target, offhand ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND).callEvent()) {
            if (offhand) target.swingOffHand();
            else target.swingMainHand();
        }
    }

    void click(Object handle, String mode, int slot, int button) throws ReflectiveOperationException {
        Object current = menu.get(handle);
        click.apply(connection.get(handle), menuId.getInt(current), menuState.invoke(current), (short) slot, (byte) button,
                value(clickType, mode), emptyMap, emptyStack);
        if (menu.get(handle) == current) broadcast.invoke(current);
    }

    void entity(Object handle, Entity target, Vector point, boolean left, boolean shift, boolean offhand) throws ReflectiveOperationException {
        Object listener = connection.get(handle);
        Object arm = value(hand, offhand ? "OFF_HAND" : "MAIN_HAND");
        if (attackLegacy != null) {
            Object entity = entityHandle.invoke(target);
            handleInteract.invoke(listener, left ? attackLegacy.invoke(null, entity, shift) : interactLegacy.invoke(null, entity, shift, arm));
        } else if (left) {
            attack.apply(listener, target.getEntityId());
        } else {
            Vector offset = point.clone().subtract(target.getLocation().toVector());
            interaction.apply(listener, target.getEntityId(), arm, vector(offset), shift);
        }
    }

    void action(Object handle, String name, Block target, BlockFace face) throws ReflectiveOperationException {
        Object pos = target == null ? blockPos.newInstance(0, 0, 0) : position(target);
        dig.apply(connection.get(handle), value(action, name), pos, value(direction, face.name()), 0);
    }

    void use(Object handle, boolean offhand, float angle, float tilt) throws ReflectiveOperationException {
        use.apply(connection.get(handle), value(hand, offhand ? "OFF_HAND" : "MAIN_HAND"), 0, angle, tilt);
    }

    void place(Object handle, boolean offhand, Block block, BlockFace face, Vector point) throws ReflectiveOperationException {
        Object result = hit.newInstance(vector(point), value(direction, face.name()), position(block), false);
        place.apply(connection.get(handle), value(hand, offhand ? "OFF_HAND" : "MAIN_HAND"), result, 0);
    }

    private Object position(Block block) throws ReflectiveOperationException { return blockPos.newInstance(block.getX(), block.getY(), block.getZ()); }
    private Object vector(Vector point) throws ReflectiveOperationException { return vec.newInstance(point.getX(), point.getY(), point.getZ()); }
}
