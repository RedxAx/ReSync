package restudio.resync.modules;

import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import com.destroystokyo.paper.event.player.PlayerUseUnknownEntityEvent;
import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.netty.channel.ChannelHelper;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSystemChatMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import restudio.resync.Log;
import restudio.resync.core.Session;
import restudio.resync.customcontent.CustomContentAccess;
import restudio.resync.customcontent.CustomContentProvider.FurnitureHit;
import restudio.resync.modules.PlayerPreviewScene.Actor;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static restudio.resync.protocol.PlayerControl.*;
import static restudio.resync.protocol.PlayerSceneView.SCALE;

final class PlayerImpersonation extends PacketListenerAbstract implements Listener {
    private static final long TIMEOUT = 3_000_000_000L;
    private static final String RELEASE = "resync.impersonation.release";
    private static final Component CONTROLLED = Component.text("Remotely is controlling your player.");
    private static final Component NOTICE = Component.text("Remotely is controlling your player. Press F or type /resync release to take control back.");
    private static final Component RELEASED = Component.text("You have control again.");
    private final Map<UUID, Control> active = new ConcurrentHashMap<>();
    private final PlayerTrackingModule tracking;
    private final Plugin plugin;
    private PaperPlayerInput input;
    private PacketEventsAPI<?> packets;

    PlayerImpersonation(PlayerTrackingModule tracking, Plugin plugin) {
        super(PacketListenerPriority.LOWEST);
        this.tracking = tracking;
        this.plugin = plugin;
    }

    static boolean available() {
        PacketEventsAPI<?> api = PacketEvents.getAPI();
        return api != null && api.isInitialized();
    }

    static final class Request {
        String playerId, viewId, action, requestId, lease, command, message;
        long sequence, containerId, motion;
        float yaw, pitch;
        int buttons, button, aimTick = Integer.MIN_VALUE;
        int hotbar = -1, rawSlot = -1;
    }

    record Result(String reason, Map<String, Object> data) {
        static final Result OK = new Result("", Map.of());
        static Result reject(String error) { return new Result(error, Map.of()); }
        boolean success() { return reason.isEmpty(); }
    }

    Result request(Session session, UUID id, Request request) {
        if (id == null) return Result.reject("InvalidPlayer");
        Control control = active.get(id);
        try {
            if (START.equals(request.action)) {
                if (control != null) return Result.reject("PlayerAlreadyControlled");
                for (Control current : active.values()) if (current.owner == session) return Result.reject("AlreadyControlling");
                if (!tracking.controlView(session, id, request.viewId)) return Result.reject("FirstPersonRequired");
                Player player = Bukkit.getPlayer(id);
                if (player == null || !player.isOnline() || !player.isValid() || player.isDead()) return Result.reject("PlayerOffline");
                if (!available() || PacketEvents.getAPI().getPlayerManager().getUser(player) == null) return Result.reject("ControlUnavailable");
                if (input == null) input = new PaperPlayerInput(player);
                control = new Control(session, request.viewId, player, request.motion);
                active.put(id, control);
                if (packets == null) {
                    packets = PacketEvents.getAPI();
                    packets.getEventManager().registerListener(this);
                    Bukkit.getPluginManager().registerEvents(this, plugin);
                }
                player.sendMessage(control.notice());
                player.sendActionBar(control.notice());
                Log.info("Remotely control started for " + id + " by " + session.getClientId());
                return new Result("", Map.of("lease", control.lease, "yaw", control.yaw, "pitch", control.pitch, "selectedSlot", player.getInventory().getHeldItemSlot(),
                        "chat", true, "predictInventory", true, "canRelease", player.hasPermission(RELEASE)));
            }
            if (control == null || control.owner != session || !control.lease.equals(request.lease)) return Result.reject("ControlEnded");
            if (STOP.equals(request.action)) {
                release(control);
                return Result.OK;
            }
            if (!control.current()) {
                release(control);
                return Result.reject("ControlEnded");
            }
            if (request.sequence <= control.sequence) return Result.reject("StaleInput");
            if (!Float.isFinite(request.yaw) || !Float.isFinite(request.pitch) || Math.abs(request.pitch) > 90
                    || (request.buttons & ~ALL) != 0 || request.hotbar < -1 || request.hotbar > 8) return Result.reject("InvalidInput");
            int tick = Bukkit.getCurrentTick();
            if (control.arrival != tick) {
                control.arrival = tick;
                control.requests = 0;
            }
            if (++control.requests > 12) return Result.reject("InputLimit");
            control.sequence = request.sequence;
            control.last = System.nanoTime();
            Result result = control.accept(request);
            if (!result.success()) return result;
            if ("swapHands".equals(request.command) || "drop".equals(request.command) || "dropStack".equals(request.command)) {
                return new Result("", Map.of("inventoryRevision", tracking.controlHands(control.player),
                        "selectedSlot", control.player.getInventory().getHeldItemSlot()));
            }
            if (request.hotbar >= 0) return new Result("", Map.of("selectedSlot", control.player.getInventory().getHeldItemSlot()));
            return result;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            if (control != null && control.owner == session) release(control);
            failed(failure);
            return Result.reject("ControlUnavailable");
        }
    }

    void close() {
        for (Control control : List.copyOf(active.values())) release(control);
    }

    void release(Session session) {
        for (Control control : active.values()) if (control.owner == session) release(control);
    }

    boolean inventory(InventoryView view) {
        if (active.isEmpty()) return false;
        Control control = active.get(view.getPlayer().getUniqueId());
        return control != null && control.inventory == view;
    }

    boolean controlling(UUID id) {
        return !active.isEmpty() && active.containsKey(id);
    }

    record Movement(String type, String v, long control, long input, int t, long epoch, double x, double y, double z, boolean grounded, boolean blocked) {}

    Movement movement(UUID id, Session session, int tick, long epoch, double x, double y, double z) {
        Control control = active.get(id);
        if (control == null || control.owner != session || control.motionId <= 0) return null;
        return new Movement("player_motion", control.view, control.motionId, Math.max(0, control.sequence), tick, epoch,
                x, y, z, control.player.isOnGround(), control.blocked);
    }

    private record Aim(int tick, Location eye, List<Actor> actors) {}

    void sample(UUID id, Session session, int tick, PlayerPreviewScene scene, Location eye, List<Actor> actors) {
        Control control = active.get(id);
        if (control == null || control.owner != session || !control.view.equals(scene.id())) return;
        control.history[Math.floorMod(tick, control.history.length)] = new Aim(tick, eye, actors);
    }

    void tick() {
        if (active.isEmpty()) return;
        for (Control control : active.values()) {
            try {
                if (!control.current()) release(control);
                else control.advance();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                release(control);
                failed(failure);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void finishMovement(ServerTickEndEvent event) {
        for (Control control : active.values()) {
            try {
                control.restoreMotion();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                release(control);
                failed(failure);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void velocity(PlayerVelocityEvent event) {
        Control control = active.get(event.getPlayer().getUniqueId());
        if (control != null && control.motion != null) control.motion = event.getVelocity().clone();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        Control control = active.get(event.getPlayer().getUniqueId());
        if (control == null) return;
        control.motion = null;
        Arrays.fill(control.history, null);
        control.blocked = false;
        control.jumpDelay = control.sprintWindow = 0;
    }

    private static void failed(Throwable failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        Log.warn("Remotely player control unavailable: " + cause);
    }

    private void release(Control control) {
        if (!active.remove(control.id, control)) return;
        if (active.isEmpty()) {
            HandlerList.unregisterAll(this);
            if (packets != null) packets.getEventManager().unregisterListener(this);
            packets = null;
        }
        Log.info("Remotely control ended for " + control.id + " by " + control.owner.getClientId());
        Player player = control.player;
        if (!player.isOnline() || player.isDead() || Bukkit.getPlayer(control.id) != player) return;
        try {
            control.restoreMotion();
            control.cancelActions();
            input.steer(control.handle, 0);
            if (player.isSprinting()) input.sprint(control.handle, false);
            if (control.inventory != null || !personal(player.getOpenInventory())) player.closeInventory();
            input.selected(control.handle, player.getInventory().getHeldItemSlot());
            input.sync(control.handle);
            player.updateInventory();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            failed(failure);
        }
        player.sendActionBar(RELEASED);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void command(PlayerCommandPreprocessEvent event) {
        if (!event.getMessage().trim().equalsIgnoreCase("/resync release")) return;
        Control control = active.get(event.getPlayer().getUniqueId());
        if (control == null) return;
        event.setCancelled(true);
        if (control.player.hasPermission(RELEASE)) release(control);
        else control.player.sendMessage(CONTROLLED);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        Control control = active.get(event.getPlayer().getUniqueId());
        if (control != null) release(control);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        Control control = active.get(event.getPlayer().getUniqueId());
        if (control != null) release(control);
    }

    @Override public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() != PacketType.Play.Server.SYSTEM_CHAT_MESSAGE || event.getUser() == null || event.isCancelled()) return;
        UUID id = event.getUser().getUUID();
        Control control = id == null ? null : active.get(id);
        if (control == null || control.feedbackLines <= 0) return;
        WrapperPlayServerSystemChatMessage packet = new WrapperPlayServerSystemChatMessage(event);
        if (packet.isOverlay()) return;
        Component line = packet.getMessage();
        if (line == null) return;
        control.feedbackLines--;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (active.get(id) == control && control.current()) tracking.controlFeedback(control.owner, control.player, line);
        });
    }

    @Override public void onPacketReceive(PacketReceiveEvent event) {
        if (!(event.getPacketType() instanceof PacketType.Play.Client type) || event.getUser() == null) return;
        UUID id = event.getUser().getUUID();
        Control control = id == null ? null : active.get(id);
        if (control == null) return;
        switch (type) {
            case PLAYER_DIGGING -> {
                if (new WrapperPlayClientPlayerDigging(event).getAction() == DiggingAction.SWAP_ITEM_WITH_OFFHAND) control.returning = true;
                event.setCancelled(true);
            }
            case PLAYER_POSITION, PLAYER_ROTATION, PLAYER_POSITION_AND_ROTATION, PLAYER_FLYING, PLAYER_INPUT, PLAYER_ABILITIES,
                 ENTITY_ACTION, VEHICLE_MOVE, STEER_BOAT, STEER_VEHICLE, ATTACK, INTERACT_ENTITY, ANIMATION, PUNCH, USE_ITEM, PLAYER_BLOCK_PLACEMENT,
                 HELD_ITEM_CHANGE, CLICK_WINDOW, CLOSE_WINDOW, CLICK_WINDOW_BUTTON, CREATIVE_INVENTORY_ACTION, PICK_ITEM_FROM_BLOCK,
                 PICK_ITEM_FROM_ENTITY, SELECT_TRADE, CRAFT_RECIPE_REQUEST, NAME_ITEM, SET_BEACON_EFFECT, SPECTATE -> event.setCancelled(true);
            default -> { }
        }
    }

    private static boolean personal(InventoryView view) {
        InventoryType type = view.getType();
        return type == InventoryType.CRAFTING || type == InventoryType.PLAYER || type == InventoryType.CREATIVE;
    }

    private final class Control {
        final Session owner;
        final String lease = UUID.randomUUID().toString();
        final String view;
        final long motionId;
        final UUID id;
        final Player player;
        final Object handle;
        final Aim[] history = new Aim[6];
        volatile boolean returning;
        int feedbackLines;
        long nextMessage, inventorySequence, inventoryId;
        long last = System.nanoTime(), sequence = -1;
        int buttons, pressed, previous = -1, ticks, arrival, requests;
        int useDelay, hitDelay, jumpDelay, sprintWindow;
        int lastAttack = Integer.MIN_VALUE;
        float yaw, pitch, progress;
        boolean using, blocked, furnitureAttack;
        Vector motion;
        Block mining;
        BlockFace side;
        InventoryView inventory;

        Control(Session owner, String view, Player player, long motionId) throws ReflectiveOperationException {
            this.owner = owner;
            this.motionId = motionId;
            this.view = view;
            this.player = player;
            id = player.getUniqueId();
            handle = input.handle(player);
            Location pose = player.getLocation();
            yaw = pose.getYaw();
            pitch = pose.getPitch();
            using = player.hasActiveItem();
        }

        Component notice() {
            return player.hasPermission(RELEASE) ? NOTICE : CONTROLLED;
        }

        boolean current() {
            if (returning) {
                if (player.hasPermission(RELEASE)) return false;
                returning = false;
                player.updateInventory();
            }
            return player.isOnline() && player.isValid() && !player.isDead() && Bukkit.getPlayer(id) == player
                    && packets == PacketEvents.getAPI() && packets.isInitialized() && System.nanoTime() - last < TIMEOUT
                    && tracking.controlView(owner, id, view);
        }

        Result accept(Request request) throws ReflectiveOperationException {
            String command = request.command == null ? "" : request.command;
            InventoryView current = player.getOpenInventory();
            boolean screen = inventory == current || !personal(current);
            if (screen) {
                buttons = pressed = 0;
                if (command.isEmpty()) return Result.OK;
                long container = inventory == current && request.containerId == -inventorySequence ? inventoryId : request.containerId;
                if (!tracking.controlContainer(id, current, container, request.rawSlot)) return Result.reject("ContainerChanged");
                if ("close".equals(command)) {
                    inventory = null;
                    player.closeInventory();
                    tracking.controlClick(player);
                    return Result.OK;
                }
                String mode = switch (command) {
                    case "pickup" -> "PICKUP";
                    case "shift" -> "QUICK_MOVE";
                    case "swap" -> "SWAP";
                    case "throw" -> "THROW";
                    case "double" -> "PICKUP_ALL";
                    default -> null;
                };
                if (mode == null || request.rawSlot < 0 && !(request.rawSlot == -999 && mode.equals("PICKUP"))
                        || (mode.equals("SWAP") ? request.button != 40 && (request.button < 0 || request.button > 8)
                        : request.button < 0 || request.button > 1)) return Result.reject("InvalidClick");
                input.click(handle, mode, request.rawSlot, request.button);
                return new Result("", Map.of("containerRevision", tracking.controlClick(player)));
            }
            if (request.containerId != 0 && !command.isEmpty()) return Result.reject("ContainerChanged");
            if ("chat".equals(command)) {
                String text = request.message;
                if (text == null || text.isBlank() || text.length() > 256 || text.codePoints().anyMatch(c ->
                        c < 32 || c == 127 || c == 167 || c >= 0xD800 && c <= 0xDFFF)) return Result.reject("InvalidMessage");
                if (System.nanoTime() < nextMessage) return Result.reject("ChatRateLimit");
                nextMessage = System.nanoTime() + 250_000_000L;
                if (!text.startsWith("/")) {
                    player.chat(text);
                    return Result.OK;
                }
                var user = packets.getPlayerManager().getUser(player);
                if (user == null) return Result.reject("ControlEnded");
                Object channel = user.getChannel();
                ChannelHelper.runInEventLoop(channel, () -> feedbackLines = 32);
                try {
                    player.chat(text);
                } finally {
                    ChannelHelper.runInEventLoop(channel, () -> feedbackLines = 0);
                }
                return Result.OK;
            }
            if ("inventory".equals(command)) {
                cancelActions();
                buttons = pressed = 0;
                inventory = current;
                inventorySequence = request.sequence;
                inventoryId = tracking.controlInventory(player);
                return Result.OK;
            }
            if (request.hotbar >= 0 && request.hotbar != player.getInventory().getHeldItemSlot()) {
                cancelActions();
                input.hotbar(handle, player, request.hotbar);
            }
            switch (command) {
                case "drop" -> action("DROP_ITEM");
                case "dropStack" -> action("DROP_ALL_ITEMS");
                case "swapHands" -> action("SWAP_ITEM_WITH_OFFHAND");
                case "fly" -> {
                    if (player.getAllowFlight() && player.getGameMode() != GameMode.SPECTATOR) {
                        boolean fly = !player.isFlying();
                        if (new PlayerToggleFlightEvent(player, fly).callEvent()) player.setFlying(fly);
                    }
                }
                case "" -> { }
                default -> { return Result.reject("InvalidCommand"); }
            }
            yaw = request.yaw % 360;
            pitch = request.pitch;
            int down = ~buttons & request.buttons;
            pressed |= down & ~ATTACK;
            buttons = request.buttons;
            if ((buttons & ATTACK) == 0 || (down & ATTACK) != 0) furnitureAttack = false;
            if ((down & ATTACK) != 0 && !player.hasActiveItem() && lastAttack != Bukkit.getCurrentTick()) {
                lastAttack = Bukkit.getCurrentTick();
                input.face(handle, yaw, pitch);
                return attack(true, request.aimTick);
            }
            if ((buttons & ATTACK) == 0) abort();
            return Result.OK;
        }

        void advance() throws ReflectiveOperationException {
            InventoryView menu = player.getOpenInventory();
            if (inventory != null && inventory != menu) inventory = null;
            if (inventory != null || !personal(menu)) {
                buttons = pressed = 0;
                cancelActions();
            }
            int keys = buttons | pressed;
            if (keys != previous) input.steer(handle, keys);
            updateSprint(keys);
            move(keys);
            if (active.get(id) != this || player.isDead()) return;
            if ((keys & ATTACK) == 0 || player.hasActiveItem()) abort();
            else if (!furnitureAttack && lastAttack != Bukkit.getCurrentTick() && hitDelay == 0) attack(false, 0);
            if ((keys & USE) != 0 && (keys & ATTACK) == 0) {
                if (useDelay == 0 && !player.hasActiveItem()) use();
            } else if (using) releaseItem();
            if (active.get(id) == this && !player.isDead()) suspendMotion();
            previous = keys;
            pressed = 0;
            if (hitDelay > 0) hitDelay--;
            if (useDelay > 0) useDelay--;
            if (jumpDelay > 0) jumpDelay--;
            if (++ticks % 20 == 0) player.sendActionBar(notice());
        }

        private void suspendMotion() throws ReflectiveOperationException {
            if (player.isInsideVehicle() || player.isSleeping()) return;
            motion = player.getVelocity();
            input.velocity(handle, 0, 0, 0);
        }

        private void restoreMotion() throws ReflectiveOperationException {
            Vector v = motion;
            motion = null;
            if (v == null || player.isInsideVehicle() || player.isSleeping()) return;
            boolean still = v.getX() * v.getX() + v.getZ() * v.getZ() < 9.0e-6;
            input.velocity(handle, still ? 0 : v.getX(), Math.abs(v.getY()) < .003 ? 0 : v.getY(), still ? 0 : v.getZ());
        }

        private void updateSprint(int keys) throws ReflectiveOperationException {
            boolean forward = (keys & (FORWARD | BACK)) == FORWARD;
            boolean swimming = player.isSwimming();
            boolean underwater = player.isInWater() && input.underwater(handle);
            boolean allowed = (player.getFoodLevel() > 6 || player.getAllowFlight()) && !input.restricted(handle)
                    && (swimming || player.isFlying() || !player.isInWater() || underwater);
            boolean slow = !player.isFlying() && !underwater && (player.isSneaking() || input.crawling(handle));
            boolean start = allowed && forward && !slow && !player.hasActiveItem() && (!player.isGliding() || underwater);
            if (sprintWindow > 0) sprintWindow--;
            if (slow || (keys & BACK) != 0 || player.hasActiveItem()) sprintWindow = 0;
            boolean tapped = start && (previous & FORWARD) == 0 && (player.isOnGround() || underwater);
            boolean sprint = player.isSprinting();
            boolean requested = sprint ? allowed && (forward || swimming && !player.isOnGround() && !player.isSneaking())
                    && (!blocked || swimming) && !slow : start && ((keys & SPRINT) != 0 || tapped && sprintWindow > 0) && !blocked;
            if (tapped) sprintWindow = requested ? 0 : 7;
            if (sprint != requested) input.sprint(handle, requested);
        }

        private void move(int keys) throws ReflectiveOperationException {
            Location from = player.getLocation();
            boolean grounded = player.isOnGround();
            input.face(handle, yaw, pitch);
            boolean jump = (keys & JUMP) != 0;
            if (!jump) jumpDelay = 0;
            if (!player.isInsideVehicle() && !player.isSleeping()) {
                boolean flying = player.isFlying();
                boolean water = player.isInWater();
                boolean liquid = water || player.isInLava();
                if (flying || liquid && (!grounded || input.submerged(handle, water))) {
                    int vertical = (jump ? 1 : 0) - ((flying || water) && player.isSneaking() ? 1 : 0);
                    if (vertical != 0) {
                        Vector v = player.getVelocity();
                        double delta = flying ? player.getFlySpeed() * 1.5f : .04f;
                        input.velocity(handle, v.getX(), v.getY() + vertical * delta, v.getZ());
                    }
                } else if (jump && grounded && jumpDelay == 0) {
                    Location next = player.getLocation().add(0, attribute(Attribute.JUMP_STRENGTH, .42), 0);
                    PlayerJumpEvent event = new PlayerJumpEvent(player, from.clone(), next);
                    boolean allowed = event.callEvent();
                    if (!current() || player.getWorld() != from.getWorld() || from.distanceSquared(player.getLocation()) != 0) return;
                    if (allowed) input.jump(handle);
                    jumpDelay = 10;
                }
                int forward = axis(keys, FORWARD, BACK);
                int strafe = axis(keys, LEFT, RIGHT);
                float scale = .98f;
                if (player.hasActiveItem()) scale *= .2f;
                if (!flying && (player.isSneaking() || input.crawling(handle))) scale *= (float) attribute(Attribute.SNEAKING_SPEED, .3);
                if (forward != 0 && strafe != 0) scale = Math.min(scale, (float) Math.sqrt(.5));
                input.travel(handle, strafe * scale, forward * scale, jump);
                blocked = input.blocked(handle);
            }
            Location to = player.getLocation();
            if (from.getWorld() != to.getWorld() || !current()) return;
            if (!from.equals(to)) {
                PlayerMoveEvent event = new PlayerMoveEvent(player, from.clone(), to.clone());
                boolean allowed = event.callEvent();
                if (!player.getLocation().equals(to) || !current()) return;
                if (!allowed) {
                    input.cancelMove(handle, from, grounded);
                    yaw = from.getYaw();
                    pitch = from.getPitch();
                } else if (!to.equals(event.getTo())) {
                    player.teleport(event.getTo());
                    return;
                } else if (from.distanceSquared(to) > 0) {
                    input.moved(handle, from, to, player.isOnGround());
                    if (player.isOnGround() && player.isFlying() && player.getGameMode() != GameMode.SPECTATOR
                            && new PlayerToggleFlightEvent(player, false).callEvent()) player.setFlying(false);
                }
                input.sync(handle);
            } else if (ticks % 5 == 0) input.sync(handle);
        }

        private int axis(int mask, int positive, int negative) {
            return ((mask & positive) == 0 ? 0 : 1) - ((mask & negative) == 0 ? 0 : 1);
        }

        private double attribute(Attribute key, double fallback) {
            var attribute = player.getAttribute(key);
            return attribute == null ? fallback : attribute.getValue();
        }

        private record Target(RayTraceResult hit, FurnitureHit furniture) {}

        private Target target(RayTraceResult previous) {
            Location eye = player.getEyeLocation();
            Vector direction = eye.getDirection();
            double blockRange = Math.min(64, attribute(Attribute.BLOCK_INTERACTION_RANGE, 4.5));
            double entityRange = Math.min(64, attribute(Attribute.ENTITY_INTERACTION_RANGE, 3));
            RayTraceResult block = player.getWorld().rayTraceBlocks(eye, direction, blockRange, FluidCollisionMode.NEVER, false);
            if (block != null) {
                blockRange = block.getHitPosition().distance(eye.toVector());
                entityRange = Math.min(entityRange, blockRange);
            }
            RayTraceResult entity = previous != null ? previous : player.getWorld().rayTraceEntities(eye, direction, entityRange, this::canHit);
            var service = CustomContentAccess.getService();
            if (service != null && player.getGameMode() != GameMode.SPECTATOR) {
                if (entity != null) {
                    double distance = entity.getHitPosition().distance(eye.toVector());
                    blockRange = Math.min(blockRange, distance);
                    entityRange = Math.min(entityRange, distance);
                }
                FurnitureHit furniture = service.traceFurniture(player, eye, direction, blockRange, entityRange);
                if (furniture != null) return new Target(furniture.hit(), furniture);
            }
            return new Target(entity == null ? block : entity, null);
        }

        private boolean canHit(Entity target) {
            return target != player && target != player.getVehicle() && target.isValid() && !target.isDead() && player.canSee(target)
                    && (!(target instanceof Player other) || other.getGameMode() != GameMode.SPECTATOR)
                    && (target instanceof LivingEntity || target instanceof Hanging || target instanceof Vehicle
                        || target instanceof EnderCrystal || target instanceof Interaction);
        }

        private RayTraceResult previousTarget(int tick) {
            int age = Bukkit.getCurrentTick() - tick;
            if (age <= 0 || age >= history.length) return null;
            Aim aim = history[Math.floorMod(tick, history.length)];
            if (aim == null || aim.tick != tick || aim.actors.isEmpty() || aim.eye.getWorld() != player.getWorld()) return null;
            Location current = player.getEyeLocation();
            Vector direction = current.getDirection();
            Vector origin = aim.eye.toVector();
            double range = Math.min(64, attribute(Attribute.ENTITY_INTERACTION_RANGE, 3));
            RayTraceResult obstruction = player.getWorld().rayTraceBlocks(aim.eye, direction, range, FluidCollisionMode.NEVER, false);
            double best = obstruction == null ? range : obstruction.getHitPosition().distance(origin);
            RayTraceResult result = null;
            for (Actor sample : aim.actors) {
                double x = sample.x() / (double) SCALE, y = sample.y() / (double) SCALE, z = sample.z() / (double) SCALE;
                if (Math.abs(origin.getX() - x) > best + 4 || Math.abs(origin.getZ() - z) > best + 4) continue;
                Entity entity = player.getWorld().getEntity(sample.id());
                if (entity == null || !canHit(entity)) continue;
                Location now = entity.getLocation();
                Vector shift = new Vector(x - now.getX(), y - now.getY(), z - now.getZ());
                if (shift.lengthSquared() > 9) continue;
                BoundingBox box = entity.getBoundingBox().shift(shift);
                RayTraceResult hit = box.rayTrace(origin, direction, best);
                boolean inside = box.contains(origin);
                if (hit == null && !inside) continue;
                Vector point = inside ? origin.clone() : hit.getHitPosition();
                double distance = point.distance(origin);
                point.subtract(shift);
                Vector line = point.clone().subtract(current.toVector());
                double length = line.length();
                if (length > range || length > .001 && player.getWorld().rayTraceBlocks(current, line.normalize(), length,
                        FluidCollisionMode.NEVER, false) != null) continue;
                best = distance;
                result = new RayTraceResult(point, entity);
            }
            return result;
        }

        private Result attack(boolean initial, int aimTick) throws ReflectiveOperationException {
            Target target = target(initial ? previousTarget(aimTick) : null);
            RayTraceResult hit = target.hit();
            Block block = hit == null ? null : hit.getHitBlock();
            if (block == null || !block.equals(mining)) abort();
            if (target.furniture() != null) {
                furnitureAttack = true;
                if (mining != null || block == null && !initial) return Result.OK;
                if (block != null) {
                    input.action(handle, "START_DESTROY_BLOCK", block, hit.getHitBlockFace());
                    if (player.getGameMode() != GameMode.CREATIVE) {
                        mining = block;
                        side = hit.getHitBlockFace();
                    }
                } else {
                    new PlayerUseUnknownEntityEvent(player, target.furniture().packetId(), true, EquipmentSlot.HAND, null).callEvent();
                }
                input.punch(handle);
                return initial ? new Result("", Map.of("breakSpeed", 0)) : Result.OK;
            }
            if (block == null) {
                if (!initial) return Result.OK;
                Entity entity = hit == null ? null : hit.getHitEntity();
                if (entity != null) input.entity(handle, entity, hit.getHitPosition(), true, player.isSneaking(), false);
                input.punch(handle);
                return new Result("", entity == null ? Map.of("breakSpeed", 0) : Map.of("breakSpeed", 0, "hitEntity", entity.getUniqueId().toString()));
            }
            if (player.getGameMode() == GameMode.CREATIVE) {
                abort();
                input.action(handle, "START_DESTROY_BLOCK", block, hit.getHitBlockFace());
                hitDelay = block.isEmpty() ? 2 : 5;
                input.punch(handle);
                return initial ? new Result("", Map.of("breakSpeed", 0)) : Result.OK;
            }
            float speed = block.getBreakSpeed(player);
            if (mining == null) {
                hitDelay = 0;
                mining = block;
                side = hit.getHitBlockFace();
                progress = 0;
                input.action(handle, "START_DESTROY_BLOCK", mining, side);
                if (block.isEmpty()) {
                    mining = null;
                    hitDelay = 5;
                }
            } else {
                progress += speed;
                if (progress >= 1) {
                    input.action(handle, "STOP_DESTROY_BLOCK", mining, side);
                    mining = null;
                    hitDelay = 5;
                }
            }
            input.punch(handle);
            return initial ? new Result("", Map.of("breakSpeed", Math.clamp(speed, 0f, 1f))) : Result.OK;
        }

        private void use() throws ReflectiveOperationException {
            useDelay = 4;
            Target target = target(null);
            RayTraceResult hit = target.hit();
            ItemStack main = player.getInventory().getItemInMainHand();
            ItemStack off = player.getInventory().getItemInOffHand();
            boolean other = !off.getType().isAir() && (main.getType().isAir() || !main.getType().isBlock()
                    && (off.getType().isBlock() || off.getType().isEdible() || off.getType().name().equals("SHIELD")));
            boolean offhand = main.getType().isAir() && !off.getType().isAir();
            if (target.furniture() != null && target.furniture().packetId() != null) {
                new PlayerUseUnknownEntityEvent(player, target.furniture().packetId(), false,
                        offhand ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND, target.furniture().offset()).callEvent();
            } else if (hit != null && hit.getHitEntity() != null) {
                input.entity(handle, hit.getHitEntity(), hit.getHitPosition(), false, player.isSneaking(), offhand);
            } else if (hit != null && hit.getHitBlock() != null) {
                Block block = hit.getHitBlock();
                offhand = other && !block.getType().isInteractable();
                input.place(handle, offhand, block, hit.getHitBlockFace(), hit.getHitPosition());
                if (target.furniture() == null && personal(player.getOpenInventory()) && !player.hasActiveItem() && !block.getType().isInteractable()
                        && !(offhand ? off : main).getType().isBlock()) input.use(handle, offhand, yaw, pitch);
            } else {
                if (!main.getType().isAir()) input.use(handle, false, yaw, pitch);
                if (other && !player.hasActiveItem() && (main.getType().isAir() || main.getType() == player.getInventory().getItemInMainHand().getType()
                        && !player.hasCooldown(main.getType()))) {
                    offhand = true;
                    input.use(handle, true, yaw, pitch);
                }
            }
            using = player.hasActiveItem();
            if (!using) input.swing(handle, player, offhand);
        }

        private void action(String name) throws ReflectiveOperationException {
            input.action(handle, name, null, BlockFace.DOWN);
        }

        private void releaseItem() throws ReflectiveOperationException {
            if (player.hasActiveItem()) action("RELEASE_USE_ITEM");
            using = false;
        }

        private void abort() throws ReflectiveOperationException {
            if (mining == null) return;
            input.action(handle, "ABORT_DESTROY_BLOCK", mining, side);
            mining = null;
        }

        private void cancelActions() throws ReflectiveOperationException {
            abort();
            if (using && player.hasActiveItem()) player.clearActiveItem();
            using = false;
        }
    }
}
