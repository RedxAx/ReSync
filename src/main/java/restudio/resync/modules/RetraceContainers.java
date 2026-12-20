package restudio.resync.modules;

import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import restudio.resync.modules.RetraceHistory.Space;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.Retrace.ItemTransfer;
import restudio.resync.protocol.TransferSlots;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static restudio.resync.protocol.TransferSlots.counts;

final class RetraceContainers implements Listener {
    private final CaptureSettings settings;

    RetraceContainers(CaptureSettings settings) { this.settings = settings; }


    record Site(Space space, int x, int y, int z) {
        static Site at(Inventory inventory) {
            Location location = inventory.getLocation();
            if (location == null || !location.isWorldLoaded()) return null;
            return new Site(RetraceRuntime.space(location.getWorld()), location.getBlockX(), location.getBlockY(), location.getBlockZ());
        }

        String key() { return "block:" + space.id() + ":" + x + ":" + y + ":" + z; }
    }

    record Move(Site site, Site other, UUID player, ItemTransfer item, String before, String after, UUID mutation) {}
    private record Side(Inventory inventory, String key, ItemStack[] before) {
        Side(Inventory inventory, String key) {
            this(inventory, key, copy(inventory));
        }

        private static ItemStack[] copy(Inventory inventory) {
            ItemStack[] slots = inventory.getContents();
            for (int i = 0; i < slots.length; i++) if (slots[i] != null) slots[i] = slots[i].clone();
            return slots;
        }
    }

    private record Watch(Site site, Site other, UUID player, Side left, Side right) {
        Move gap() { return new Move(site, other, null, null, "", "", null); }
    }
    private record Hopper(Watch watch, ItemStack offered, int tick, int index) {}
    private record Unit(ItemStack item, String identity, String components) {}
    private final Map<UUID, Watch> open = new HashMap<>();
    private final Map<Site, Hopper> hoppers = new HashMap<>();
    private final Set<Site> uncertain = new LinkedHashSet<>();
    private final LinkedHashMap<Site, String> keys = new LinkedHashMap<>(128, 0.75f, true);
    private final LinkedHashMap<Material, Unit> units = new LinkedHashMap<>(32, 0.75f, true);
    private final List<Move> moves = new ArrayList<>();

    private record Slot(UUID player, int index) {}
    private record Link(Site site, ItemStack stack) {}
    private final LinkedHashMap<Slot, Link> links = new LinkedHashMap<>();
    private final Set<Space> unsupported = new LinkedHashSet<>();
    private final Map<Site, UUID> viewers = new HashMap<>();
    private boolean overflow;

    private void remember(UUID id, int index, Site site, ItemStack stack) {
        links.put(new Slot(id, index), new Link(site, amount(stack) == 0 ? null : stack.clone()));
        if (links.size() > 1024) links.pollFirstEntry();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void slot(PlayerInventorySlotChangeEvent event) {
        if (links.isEmpty() || event.getRawSlot() < event.getPlayer().getOpenInventory().getTopInventory().getSize()) return;
        Slot slot = new Slot(event.getPlayer().getUniqueId(), event.getSlot());
        Link link = links.get(slot);
        if (link != null && !matches(event.getNewItemStack(), link.stack, amount(link.stack))) links.remove(slot);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Watch watch = open.get(id);
        if (watch != null) interrupt(watch.site);
        links.keySet().removeIf(slot -> slot.player.equals(id));
    }

    Set<Space> unsupported() {
        var result = Set.copyOf(unsupported);
        unsupported.clear();
        return result;
    }

    private void gap(Site site, Site other) {
        if (site == null || moves.size() >= 128) overflow = true;
        else moves.add(new Move(site, site.equals(other) ? null : other, null, null, "", "", null));
    }

    private boolean interrupt(Site site) {
        UUID id = viewers.remove(site);
        if (id == null || open.remove(id) == null) return false;
        gap(site, null);
        return true;
    }

    void reset(String name) {
        for (Site site : List.copyOf(viewers.keySet())) if (site.space.name().equals(name)) interrupt(site);
        links.values().removeIf(link -> link.site.space.name().equals(name));
        hoppers.values().removeIf(h -> h.watch.site.space.name().equals(name) || h.watch.other.space.name().equals(name));
        keys.keySet().removeIf(site -> site.space.name().equals(name));
        units.clear();
    }

    private void settle(UUID id) {
        Watch watch = open.remove(id);
        if (watch == null) return;
        viewers.remove(watch.site, id);
        try {
            Move move = compare(watch, null, null);
            if (move != null) moves.add(move);
        } catch (RuntimeException invalid) {
            gap(watch.site, null);
        }
    }

    private void begin(InventoryView view) {
        if (!(view.getPlayer() instanceof Player player) || !settings.includes(player.getWorld().getName())) return;
        Inventory top = view.getTopInventory();
        if (top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.CREATIVE || top.getType() == InventoryType.PLAYER) return;
        Site site = Site.at(top);
        if (site != null && !settings.includes(site.space.name())) return;
        if (site == null || !(top.getHolder() instanceof Container)) {
            if (unsupported.size() < 64) unsupported.add(RetraceRuntime.space(player.getWorld()));
            else overflow = true;
            return;
        }
        if (hoppers.containsKey(site) || uncertain.contains(site)) {
            discard(hoppers.get(site));
            if (!interrupt(site)) gap(site, null);
            return;
        }
        if (top.getViewers().size() > 1) {
            if (!interrupt(site)) gap(site, null);
            return;
        }
        UUID id = player.getUniqueId();
        Watch previous = open.get(id);
        boolean cursor = view.getCursor() != null && !view.getCursor().getType().isAir();
        if (previous != null) {
            if (previous.site.equals(site) && cursor) return;
            settle(id);
        }
        interrupt(site);
        if (open.size() >= 64 || top.getSize() > 256 || cursor) {
            gap(site, null);
            return;
        }
        viewers.put(site, id);
        open.put(id, new Watch(site, null, id, new Side(top, key(site)), new Side(player.getInventory(), "player:" + id)));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void clicked(InventoryClickEvent event) { begin(event.getView()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void dragged(InventoryDragEvent event) { begin(event.getView()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void closed(InventoryCloseEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (event.getPlayer().getItemOnCursor().getType().isAir()) settle(id);
        else {
            Watch watch = open.get(id);
            if (watch != null) interrupt(watch.site);
        }
    }

    private String key(Site site) {
        String key = keys.computeIfAbsent(site, Site::key);
        if (keys.size() > 256) keys.pollFirstEntry();
        return key;
    }

    private void forget(Hopper hopper) {
        hoppers.remove(hopper.watch.site);
        hoppers.remove(hopper.watch.other);
    }

    private void discard(Hopper hopper) {
        if (hopper == null) return;
        forget(hopper);
        uncertain.add(hopper.watch.site);
        uncertain.add(hopper.watch.other);
    }

    private boolean finish(Hopper hopper, Side boundary) {
        Watch watch = hopper.watch;
        if (hopper.tick != Bukkit.getCurrentTick()) return false;
        try {
            if (!watch.site.equals(Site.at(watch.left.inventory)) || !watch.other.equals(Site.at(watch.right.inventory))) return false;
            Move result = compare(watch, hopper.offered, boundary);
            if (result == null || result.item == null) return false;
            moves.set(hopper.index, result);
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moved(InventoryMoveItemEvent event) {
        if (!settings.transfers()) return;
        Inventory source = event.getSource(), destination = event.getDestination();
        Site from = Site.at(source), to = Site.at(destination);
        if (from != null && !settings.includes(from.space.name()) || to != null && !settings.includes(to.space.name())) return;
        if (from != null) interrupt(from);
        if (to != null) interrupt(to);
        Hopper outgoing = hoppers.get(from), incoming = hoppers.get(to);
        if (outgoing != null || from == null || to == null || from.equals(to) || uncertain.contains(from) || uncertain.contains(to)
                || moves.size() >= 128 || incoming == null && hoppers.size() >= 128 || source.getSize() > 256 || destination.getSize() > 256) {
            discard(outgoing);
            discard(incoming);
            if (from == null) gap(to, null);
            else gap(from, to);
            return;
        }
        int index = moves.size();
        gap(from, to);
        try {
            Side right = new Side(destination, key(to));
            if (incoming != null) {
                Watch previous = incoming.watch;
                Side shared = previous.site.equals(to) ? previous.left : previous.right;
                if (!shared.inventory.equals(destination) || !finish(incoming, right)) {
                    discard(incoming);
                    return;
                }
                forget(incoming);
            }
            ItemStack offered = event.getItem();
            if (amount(offered) == 0) return;
            Watch watch = new Watch(from, to, null, new Side(source, key(from)), right);
            Hopper hopper = new Hopper(watch, offered.clone(), Bukkit.getCurrentTick(), index);
            hoppers.put(from, hopper);
            hoppers.put(to, hopper);
        } catch (RuntimeException invalid) {
            discard(incoming);
        }
    }

    boolean overflowed() {
        boolean lost = overflow;
        overflow = false;
        return lost;
    }

    List<Move> drain() {
        for (var entry : List.copyOf(open.entrySet())) {
            if (entry.getValue().right.inventory.getHolder() instanceof Player player && player.getItemOnCursor().getType().isAir()) settle(entry.getKey());
        }
        for (var entry : hoppers.entrySet()) {
            Hopper hopper = entry.getValue();
            if (entry.getKey().equals(hopper.watch.site)) finish(hopper, null);
        }
        hoppers.clear();
        uncertain.clear();
        List<Move> result = List.copyOf(moves);
        moves.clear();
        return result;
    }

    private record Delta(Side side, int slot, ItemStack item, int amount) {}

    private static void collect(Side side, Side boundary, List<Delta> changes) {
        ItemStack[] captured = boundary != null && side.key.equals(boundary.key) ? boundary.before : null;
        if (side.inventory.getSize() != side.before.length || captured != null && captured.length != side.before.length)
            throw new IllegalStateException("Inventory Size Changed");
        for (int slot = 0; slot < side.before.length && changes.size() <= 2; slot++) {
            ItemStack before = side.before[slot], after = captured == null ? side.inventory.getItem(slot) : captured[slot];
            if (before != null && after != null && !before.isSimilar(after)) {
                changes.add(new Delta(side, slot, before, -before.getAmount()));
                changes.add(new Delta(side, slot, after, after.getAmount()));
            } else {
                int amount = (after == null ? 0 : after.getAmount()) - (before == null ? 0 : before.getAmount());
                if (amount != 0) changes.add(new Delta(side, slot, before == null ? after : before, amount));
            }
        }
    }

    private Unit unit(ItemStack item) {
        Material type = item.getType();
        Unit cached = units.get(type);
        if (cached != null && cached.item.isSimilar(item)) return cached;
        ItemStack single = item.clone();
        single.setAmount(1);
        byte[] bytes = single.serializeAsBytes();
        if (bytes.length > 6144) return null;
        Unit result = new Unit(single, type.getKey().toString(), Base64.getEncoder().encodeToString(bytes));
        units.put(type, result);
        if (units.size() > 32) units.pollFirstEntry();
        return result;
    }

    private Move compare(Watch watch, ItemStack offered, Side boundary) {
        List<Delta> changes = new ArrayList<>(2);
        collect(watch.left, boundary, changes);
        collect(watch.right, boundary, changes);
        if (changes.isEmpty()) return null;
        if (offered == null && moves.size() >= 128) {
            overflow = true;
            return null;
        }
        if (changes.size() != 2) return watch.gap();
        Delta from = changes.getFirst().amount < 0 ? changes.getFirst() : changes.getLast();
        Delta to = changes.getFirst() == from ? changes.getLast() : changes.getFirst();
        if (from.amount >= 0 || to.amount != -from.amount || from.side == to.side || !from.item.isSimilar(to.item)) return watch.gap();
        if (offered != null && (from.side != watch.left || to.amount > offered.getAmount() || !offered.isSimilar(from.item))) return watch.gap();
        Unit unit = unit(from.item);
        if (unit == null) return watch.gap();
        var transfer = new ItemTransfer(from.side.key, from.slot, to.side.key, to.slot, unit.identity, unit.components, to.amount);
        int source = amount(from.side.before[from.slot]);
        int destination = amount(to.side.before[to.slot]);
        if (watch.player != null) {
            int slot = from.side == watch.right ? from.slot : to.slot;
            remember(watch.player, slot, watch.site, watch.right.inventory.getItem(slot));
        }
        String before = TransferSlots.before(source, destination, snapshot(from), snapshot(to));
        return new Move(watch.site, watch.other, watch.player, transfer, before, counts(source - to.amount, destination + to.amount), null);
    }

    private static TransferSlots.Container snapshot(Delta delta) {
        Side side = delta.side;
        if (!side.key.startsWith("block:") || !(side.inventory.getHolder(false) instanceof Container container)) return null;
        return snapshot(container, side.before, delta.slot);
    }

    private static TransferSlots.Container snapshot(Container container, ItemStack[] items, int changed) {
        var stacks = new ArrayList<TransferSlots.Stack>();
        for (int i = 0; i < items.length; i++) {
            if (i == changed || amount(items[i]) == 0) continue;
            stacks.add(new TransferSlots.Stack(i, items[i].getType().getKey().toString(), items[i].getAmount()));
        }
        return new TransferSlots.Container(container.getType().getKey().toString(), items.length, stacks);
    }

    private static int amount(ItemStack item) { return item == null || item.getType().isAir() ? 0 : item.getAmount(); }

    private static ItemStack stack(ItemStack unit, int count) {
        if (count == 0) return null;
        var item = unit.clone();
        item.setAmount(count);
        return item;
    }

    private static boolean matches(ItemStack item, ItemStack unit, int count) {
        return amount(item) == count && (count == 0 || item.isSimilar(unit));
    }

    boolean reverse(Block block, ItemTransfer item, String expected, UUID actor, UUID mutation, boolean preview) {
        if (item == null || !expected.startsWith("slots:") || overflow || moves.size() >= 128) return false;
        if (!(block.getState() instanceof Container container)
                || !(container instanceof Chest || container instanceof Barrel || container instanceof ShulkerBox)) return false;
        if (container instanceof Chest chest && chest.getInventory().getSize() != chest.getBlockInventory().getSize()) return false;
        Inventory storage = container.getInventory();
        Site site = Site.at(storage);
        if (site == null || viewers.containsKey(site) || !storage.getViewers().isEmpty()) return false;
        if (hoppers.containsKey(site) || uncertain.contains(site)) return false;
        for (Move move : moves) if (site.equals(move.site) || site.equals(move.other)) return false;
        boolean fromBlock = site.key().equals(item.source());
        if (!fromBlock && !site.key().equals(item.destination())) return false;
        String peer = fromBlock ? item.destination() : item.source();
        if (!peer.startsWith("player:")) return false;
        UUID id = UUID.fromString(peer.substring(7));
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline() || open.containsKey(id) || !player.getItemOnCursor().getType().isAir()) return false;
        int playerSlot = fromBlock ? item.destinationSlot() : item.sourceSlot();
        if (playerSlot < 0 || playerSlot >= 36) return false;
        Link link = links.get(new Slot(id, playerSlot));
        if (actor != null && (link == null || !link.site.equals(site))) return false;
        Inventory source = fromBlock ? storage : player.getInventory();
        Inventory destination = fromBlock ? player.getInventory() : storage;
        int a = item.sourceSlot(), b = item.destinationSlot();
        if (a < 0 || a >= source.getSize() || b < 0 || b >= destination.getSize()) return false;
        ItemStack unit = ItemStack.deserializeBytes(Base64.getDecoder().decode(item.components()));
        if (unit.getAmount() != 1 || !unit.getType().getKey().toString().equals(item.identity())) return false;
        ItemStack left = source.getItem(a), right = destination.getItem(b);
        int l = amount(left), r = amount(right);
        int count = item.amount();
        if (!counts(l, r).equals(expected) || count > r || count > Math.min(unit.getMaxStackSize(), source.getMaxStackSize()) - l
                || !matches(left, unit, l) || !matches(right, unit, r)) return false;
        if (preview) return true;
        var contents = snapshot(container, storage.getContents(), fromBlock ? a : b);
        String before = TransferSlots.before(r, l, fromBlock ? null : contents, fromBlock ? contents : null);
        var reversed = new ItemTransfer(item.destination(), b, item.source(), a, item.identity(), item.components(), count);
        try {
            destination.setItem(b, stack(unit, r - count));
            source.setItem(a, stack(unit, l + count));
            if (!matches(destination.getItem(b), unit, r - count) || !matches(source.getItem(a), unit, l + count))
                throw new IllegalStateException("Inventory Transfer Could Not Settle");
        } catch (RuntimeException error) {
            source.setItem(a, stack(unit, l));
            destination.setItem(b, stack(unit, r));
            gap(site, null);
            throw error;
        }
        remember(id, playerSlot, site, player.getInventory().getItem(playerSlot));
        moves.add(new Move(site, null, actor, reversed, before, counts(r - count, l + count), mutation));
        return true;
    }
}
