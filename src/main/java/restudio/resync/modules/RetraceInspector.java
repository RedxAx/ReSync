package restudio.resync.modules;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import restudio.resync.modules.RetraceContainers.Site;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.ItemTransfer;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Status;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

public final class RetraceInspector implements TabExecutor, Listener, AutoCloseable {
    private static final String INSPECT = "resync.retrace.inspect";
    private static final String CONTAINERS = "resync.retrace.containers";
    private static final int PAGE_SIZE = 6;
    private static final int PAGE_MEMORY = 64;
    private static final List<String> COMMANDS = List.of("inspect", "at", "next", "prev", "off", "help");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static RetraceInspector active;

    private final ModuleContext context;
    private final RetraceRuntime history;
    private final PluginCommand command;
    private final Function<UUID, String> playerName;
    private final Map<UUID, Viewer> viewers = new HashMap<>();

    private enum Direction { FIRST, OLDER, NEWER }

    private record Page(Site site, boolean transfers, boolean containers, Cut cut, long cursor, long next, int number, UUID token) {}

    private static final class Viewer {
        final ArrayDeque<Long> previous = new ArrayDeque<>();
        final boolean inspecting;
        boolean pending;
        Page page;

        Viewer(boolean inspecting) { this.inspecting = inspecting; }
    }

    RetraceInspector(ModuleContext context, RetraceRuntime history, Function<UUID, String> playerName) {
        this.context = context;
        this.history = history;
        this.playerName = playerName;
        command = context.getPlugin().getCommand("retrace");
        if (command == null) throw new IllegalStateException("Retrace Command Is Missing");
        command.setExecutor(this);
        command.setTabCompleter(this);
        Bukkit.getPluginManager().registerEvents(this, context.getPlugin());
        active = this;
    }

    private static boolean blockClick(PlayerInteractEvent event) {
        return event.getAction() == Action.LEFT_CLICK_BLOCK || event.getAction() == Action.RIGHT_CLICK_BLOCK;
    }

    public static boolean consumes(PlayerInteractEvent event) {
        return blockClick(event) && inspecting(event.getPlayer());
    }

    public static boolean inspecting(Player player) {
        return active != null && active.inspector(player) != null;
    }

    private Viewer inspector(Player player) {
        Viewer viewer = viewers.get(player.getUniqueId());
        if (viewer == null || !viewer.inspecting) return null;
        if (player.hasPermission(INSPECT) && history.enabled()) return viewer;
        viewers.remove(player.getUniqueId());
        return null;
    }

    @Override public boolean onCommand(CommandSender sender, Command invoked, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            message(sender, "Use This Command In Game", NamedTextColor.YELLOW);
            return true;
        }
        if (!player.hasPermission(INSPECT)) {
            viewers.remove(player.getUniqueId());
            message(player, "History Inspection Access Required", NamedTextColor.RED);
            return true;
        }
        String verb = args.length == 0 ? "inspect" : args[0].toLowerCase(Locale.ROOT);
        if (verb.equals("help")) {
            help(player);
            return true;
        }
        if (verb.equals("off") && args.length == 1) {
            off(player);
            return true;
        }
        if (!history.enabled()) {
            viewers.remove(player.getUniqueId());
            message(player, "World History Is Unavailable", NamedTextColor.YELLOW);
            return true;
        }
        switch (verb) {
            case "inspect", "i" -> {
                if (args.length > 1) help(player);
                else if (inspector(player) != null) off(player);
                else {
                    viewers.put(player.getUniqueId(), new Viewer(true));
                    player.sendMessage(Component.text("[Retrace] Inspector On ", NamedTextColor.GREEN)
                        .append(button("Turn Off", "/resync:retrace off")));
                    controls(player);
                }
            }
            case "at" -> coordinates(player, args);
            case "next", "prev" -> navigate(player, args, verb.equals("next") ? Direction.OLDER : Direction.NEWER);
            default -> help(player);
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command invoked, String alias, String[] args) {
        if (!sender.hasPermission(INSPECT)) return List.of();
        if (args.length == 1) return COMMANDS.stream().filter(value -> starts(value, args[0])).toList();
        if (args.length == 5 && args[0].equalsIgnoreCase("at")) {
            return Bukkit.getWorlds().stream().map(World::getName).filter(value -> starts(value, args[4])).toList();
        }
        return List.of();
    }

    private static boolean starts(String value, String prefix) {
        return value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static void controls(Player player) {
        player.sendMessage(Component.text("Left-Click For Block History. Right-Click A Face For The Adjacent Position.", NamedTextColor.GRAY));
        player.sendMessage(Component.text("Right-Click A Container For Item History. Sneak To Inspect Its Adjacent Position.", NamedTextColor.GRAY));
    }

    private static void help(Player player) {
        message(player, "/retrace inspect (or /rt i) Toggles Inspection", NamedTextColor.AQUA);
        controls(player);
        player.sendMessage(Component.text("/rt at <x> <y> <z> [world] Opens Exact History", NamedTextColor.GRAY)
            .clickEvent(ClickEvent.suggestCommand("/retrace at ")));
        player.sendMessage(Component.text("/rt next, /rt prev Browse Pages. /rt off Exits Inspection.", NamedTextColor.GRAY));
    }

    private void off(Player player) {
        viewers.remove(player.getUniqueId());
        message(player, "Inspector Off", NamedTextColor.GREEN);
    }

    private void coordinates(Player player, String[] args) {
        if (args.length != 4 && args.length != 5) {
            message(player, "Use /rt at <x> <y> <z> [world]", NamedTextColor.YELLOW);
            return;
        }
        World world = args.length == 5 ? Bukkit.getWorld(args[4]) : player.getWorld();
        if (world == null) {
            message(player, "World Is Unavailable", NamedTextColor.YELLOW);
            return;
        }
        try {
            select(player, world, Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]), false);
        } catch (NumberFormatException invalid) {
            message(player, "Enter Whole Block Coordinates", NamedTextColor.YELLOW);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void interact(PlayerInteractEvent event) {
        if (!blockClick(event)) return;
        Player player = event.getPlayer();
        if (inspector(player) == null) return;
        event.setUseInteractedBlock(Event.Result.DENY);
        event.setUseItemInHand(Event.Result.DENY);
        Block clicked = event.getClickedBlock();
        if (clicked == null || event.getHand() == EquipmentSlot.OFF_HAND) return;
        boolean right = event.getAction() == Action.RIGHT_CLICK_BLOCK;
        boolean container = right && !player.isSneaking() && clicked.getState(false) instanceof Container;
        var face = event.getBlockFace();
        int x = clicked.getX(), y = clicked.getY(), z = clicked.getZ();
        if (right && !container) {
            x += face.getModX();
            y += face.getModY();
            z += face.getModZ();
        }
        select(player, clicked.getWorld(), x, y, z, container);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void damage(BlockDamageEvent event) {
        if (inspector(event.getPlayer()) != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void breakBlock(BlockBreakEvent event) {
        if (inspector(event.getPlayer()) != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        viewers.remove(event.getPlayer().getUniqueId());
    }

    private void select(Player player, World world, int x, int y, int z, boolean transfers) {
        var space = RetraceRuntime.space(world);
        if (!space.bounds().contains(x, y, z)) {
            message(player, "Position Is Outside The World", NamedTextColor.YELLOW);
            return;
        }
        if (transfers && !player.hasPermission(CONTAINERS)) {
            message(player, "Container History Access Required", NamedTextColor.RED);
            return;
        }
        Viewer viewer = viewers.computeIfAbsent(player.getUniqueId(), id -> new Viewer(false));
        lookup(player, viewer, new Site(space, x, y, z), transfers, Direction.FIRST);
    }

    private void navigate(Player player, String[] args, Direction direction) {
        Viewer viewer = viewers.get(player.getUniqueId());
        Page page = viewer == null ? null : viewer.page;
        if (page == null) {
            message(player, "Inspect A Position First", NamedTextColor.YELLOW);
            return;
        }
        if (args.length > 2 || args.length == 2 && !page.token.toString().equals(args[1])) {
            message(player, "Use The Controls From The Latest History Page", NamedTextColor.YELLOW);
            return;
        }
        if (direction == Direction.OLDER ? page.next == 0 : viewer.previous.isEmpty()) {
            message(player, direction == Direction.OLDER ? "No Older Page" : "No Newer Page", NamedTextColor.YELLOW);
            return;
        }
        boolean containers = player.hasPermission(CONTAINERS);
        if (page.transfers && !containers) {
            viewer.page = null;
            viewer.previous.clear();
            message(player, "Container History Access Required", NamedTextColor.RED);
            return;
        }
        lookup(player, viewer, page.site, page.transfers, page.containers == containers ? direction : Direction.FIRST);
    }

    private void lookup(Player player, Viewer viewer, Site site, boolean transfers, Direction direction) {
        if (viewer.pending) {
            player.sendActionBar(Component.text("Loading History", NamedTextColor.GRAY));
            return;
        }
        if (!current(site)) {
            message(player, "World Changed. Inspect This Position Again.", NamedTextColor.YELLOW);
            return;
        }
        Page previous = viewer.page;
        Cut cut = direction == Direction.FIRST ? null : previous.cut;
        long cursor = switch (direction) {
            case FIRST -> 0;
            case OLDER -> previous.next;
            case NEWER -> viewer.previous.getLast();
        };
        UUID id = player.getUniqueId();
        boolean containers = player.hasPermission(CONTAINERS);
        viewer.pending = true;
        history.inspectBlock(site, cut, cursor, PAGE_SIZE, transfers, containers).whenComplete((reply, failure) ->
            context.scheduleIfEnabled(() -> deliver(id, viewer, site, transfers, containers, direction, cursor, reply, failure)));
    }

    private void deliver(UUID id, Viewer viewer, Site site, boolean transfers, boolean containers, Direction direction, long cursor, Reply reply, Throwable failure) {
        if (viewers.get(id) != viewer) return;
        viewer.pending = false;
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline() || !player.hasPermission(INSPECT) || !history.enabled()) {
            viewers.remove(id);
            return;
        }
        if (containers && !player.hasPermission(CONTAINERS)) {
            viewer.page = null;
            viewer.previous.clear();
            message(player, "Container Access Changed. Inspect This Position Again.", NamedTextColor.YELLOW);
            return;
        }
        if (!current(site)) {
            message(player, "World Changed. Inspect This Position Again.", NamedTextColor.YELLOW);
            return;
        }
        if (failure != null) {
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
            message(player, cause instanceof RejectedExecutionException ? "History Is Busy. Try Again." : "This History Could Not Be Read", NamedTextColor.YELLOW);
            return;
        }
        if (reply.status() != Status.OK) {
            message(player, reply.message().isBlank() ? "This History Is Unavailable" : reply.message(), NamedTextColor.YELLOW);
            return;
        }
        int number = switch (direction) {
            case FIRST -> 1;
            case OLDER -> viewer.page.number + 1;
            case NEWER -> viewer.page.number - 1;
        };
        switch (direction) {
            case FIRST -> viewer.previous.clear();
            case OLDER -> {
                viewer.previous.addLast(viewer.page.cursor);
                if (viewer.previous.size() > PAGE_MEMORY) viewer.previous.removeFirst();
            }
            case NEWER -> viewer.previous.removeLast();
        }
        viewer.page = new Page(site, transfers, containers, reply.cut(), cursor, reply.next(), number, UUID.randomUUID());
        show(player, viewer, reply);
    }

    private static boolean current(Site site) {
        World world = Bukkit.getWorld(site.space().uid());
        return world != null && RetraceRuntime.space(world).equals(site.space());
    }

    private void show(Player player, Viewer viewer, Reply reply) {
        Page page = viewer.page;
        Site site = page.site;
        String coordinates = site.x() + " " + site.y() + " " + site.z();
        player.sendMessage(Component.text(page.transfers ? "[Retrace] Container " : "[Retrace] Block ", NamedTextColor.AQUA)
            .append(Component.text(site.space().name() + " " + coordinates, NamedTextColor.WHITE)
                .clickEvent(ClickEvent.copyToClipboard(coordinates)))
            .append(Component.text(" • Page " + page.number, NamedTextColor.GRAY)));
        switch (reply.coverage()) {
            case GAP -> message(player, "History Coverage Is Incomplete", NamedTextColor.YELLOW);
            case UNSEEN -> message(player, "This Section Has No Recorded Coverage", NamedTextColor.YELLOW);
            case HIDDEN -> message(player, "Some History Is Restricted", NamedTextColor.YELLOW);
            default -> { }
        }
        boolean changes = false;
        for (var entry : reply.entries()) {
            if (entry instanceof Change change && change.action() != Retrace.COVERAGE_GAP) {
                player.sendMessage(row(site, change));
                changes = true;
            }
        }
        if (!changes && reply.coverage() != Retrace.Coverage.UNSEEN) {
            String empty = page.transfers ? "No Recorded Item Transfers On This Page" : "No Recorded Changes On This Page";
            player.sendMessage(Component.text(empty, NamedTextColor.GRAY));
        }
        Component links = Component.empty();
        if (!viewer.previous.isEmpty()) links = links.append(button("Newer", "/resync:retrace prev " + page.token));
        if (page.next != 0) {
            if (!viewer.previous.isEmpty()) links = links.append(Component.space());
            links = links.append(button("Older", "/resync:retrace next " + page.token));
        }
        if (page.next != 0 || !viewer.previous.isEmpty()) player.sendMessage(links);
    }

    private Component row(Site site, Change change) {
        String actor = actor(change.actorId());
        String summary;
        Component details = Component.text(TIME.format(Instant.ofEpochMilli(change.time())), NamedTextColor.GRAY)
            .append(Component.newline()).append(Component.text("Actor " + actor, NamedTextColor.AQUA));
        if (change.actorId() != null) details = details.append(Component.newline()).append(Component.text(change.actorId().toString(), NamedTextColor.GRAY));
        ItemTransfer item = change.item();
        if (item != null) {
            boolean source = site.key().equals(item.source()), target = site.key().equals(item.destination());
            String verb = source && target ? "Moved " : source ? "Took " : target ? "Added " : "Transferred ";
            summary = verb + item.amount() + " × " + name(item.identity());
            details = details.append(Component.newline()).append(Component.text("From " + endpoint(item.source(), item.sourceSlot())))
                .append(Component.newline()).append(Component.text("To " + endpoint(item.destination(), item.destinationSlot())));
        } else {
            String before = name(change.before()), after = name(change.after());
            String transition = before.equals(after) ? after : before + " → " + after;
            summary = switch (change.cause()) {
                case 1 -> "Placed " + after;
                case 2 -> "Broke " + before;
                case 10 -> "Repaired " + transition;
                default -> "Changed " + transition;
            };
            details = details.append(Component.newline()).append(Component.text("Before " + clip(change.before())))
                .append(Component.newline()).append(Component.text("After " + clip(change.after())));
        }
        if (change.impact() != null && !change.impact().reason().isBlank()) {
            details = details.append(Component.newline()).append(Component.text(change.impact().reason(), NamedTextColor.YELLOW));
        }
        return Component.text("[" + age(change.time()) + "] ", NamedTextColor.DARK_GRAY)
            .append(Component.text(actor, NamedTextColor.AQUA)).append(Component.text(" " + summary, NamedTextColor.GRAY))
            .hoverEvent(HoverEvent.showText(details));
    }

    private String actor(UUID id) {
        if (id == null) return "Unknown Actor";
        if (id.equals(history.authority())) return "Server";
        String name = playerName.apply(id);
        return name == null || name.isBlank() ? id.toString() : name;
    }

    private String endpoint(String key, int slot) {
        String name = key;
        if (key.startsWith("player:")) {
            try {
                name = actor(UUID.fromString(key.substring(7))) + " Inventory";
            } catch (IllegalArgumentException invalid) {
                name = "Player Inventory";
            }
        } else if (key.startsWith("block:")) {
            String[] parts = key.split(":", 5);
            if (parts.length == 5) name = "Container " + parts[2] + " " + parts[3] + " " + parts[4];
        }
        return clip(name) + " • Slot " + (slot + 1);
    }

    private static String name(String value) {
        if (value.isBlank()) return "Unknown State";
        int properties = value.indexOf('[');
        if (properties > 0) value = value.substring(0, properties);
        if (value.startsWith("minecraft:")) value = value.substring(10);
        return clip(value.replace('_', ' '));
    }

    private static String clip(String value) {
        return value.length() > 160 ? value.substring(0, 159) + "…" : value;
    }

    private static String age(long time) {
        long seconds = Math.max(0, (System.currentTimeMillis() - time) / 1000);
        if (seconds < 5) return "Just Now";
        if (seconds < 60) return seconds + "s Ago";
        if (seconds < 3600) return seconds / 60 + "m Ago";
        if (seconds < 86400) return seconds / 3600 + "h Ago";
        return seconds / 86400 + "d Ago";
    }

    private static Component button(String label, String command) {
        return Component.text("[" + label + "]", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(command));
    }

    private static void message(CommandSender sender, String label, NamedTextColor color) {
        sender.sendMessage(Component.text("[Retrace] " + label, color));
    }

    @Override public void close() {
        if (active == this) active = null;
        viewers.clear();
        HandlerList.unregisterAll(this);
        if (command.getExecutor() == this) command.setExecutor(null);
        if (command.getTabCompleter() == this) command.setTabCompleter(null);
    }
}
