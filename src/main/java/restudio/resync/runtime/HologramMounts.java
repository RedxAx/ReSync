package restudio.resync.runtime;

import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

final class HologramMounts {
    private final Object gate = new Object();
    private final PacketEventsAPI<?> packets;
    private final Logger logger;
    private final Map<UUID, Mount> owners = new LinkedHashMap<>();
    private final Map<Integer, Mount> entities = new ConcurrentHashMap<>();
    private final PacketListenerAbstract listener;
    private volatile boolean running;

    HologramMounts(JavaPlugin plugin, PacketEventsAPI<?> packets) {
        this.packets = packets;
        logger = Objects.requireNonNull(plugin, "plugin").getLogger();
        listener = new PacketListenerAbstract(PacketListenerPriority.HIGHEST) {
            @Override
            public void onPacketSend(PacketSendEvent event) {
                intercept(event);
            }
        };
    }

    void start() {
        main();
        if (running) return;
        if (packets == null || !packets.isInitialized()) return;
        packets.getEventManager().registerListener(listener);
        synchronized (gate) { running = true; }
    }

    boolean available() {
        return running && packets != null && packets.isInitialized();
    }

    void sync(UUID owner, int vehicleId, int[] passengers, int anchorId, List<Integer> displays, Collection<Player> desired) {
        main();
        if (!available()) throw new IllegalStateException("Hologram packet runtime is unavailable");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(passengers, "passengers");
        Objects.requireNonNull(displays, "displays");
        Objects.requireNonNull(desired, "viewers");
        if (vehicleId < 0 || anchorId < 0 || vehicleId == anchorId || displays.contains(vehicleId) || displays.contains(anchorId)) {
            throw new IllegalArgumentException("Hologram mount entities must be distinct");
        }
        Mount previous = owners.get(owner);
        if (previous != null && previous.failure.get() != null) throw previous.failure.get();
        if (previous != null && (previous.vehicle != vehicleId || previous.anchor != anchorId)) {
            remove(owner);
            previous = null;
        }
        Map<UUID, Viewer> viewers = new LinkedHashMap<>();
        boolean passengersChanged = previous != null && !Arrays.equals(previous.passengers, passengers);
        boolean changed = previous == null || passengersChanged || !previous.displays.equals(displays);
        for (Player player : desired) {
            if (player == null || !player.isOnline()) continue;
            User user = packets.getPlayerManager().getUser(player);
            if (user == null) throw new IllegalStateException("Hologram viewer packet session is unavailable");
            UUID id = player.getUniqueId();
            Viewer old = previous == null ? null : previous.viewers.get(id);
            Viewer viewer = old != null && old.player == player && old.user == user ? old : new Viewer(player, user, passengers);
            viewers.put(id, viewer);
            if (viewer != old) changed = true;
        }
        if (previous != null && previous.viewers.size() != viewers.size()) changed = true;
        Mount current = previous;
        if (changed) {
            current = new Mount(owner, vehicleId, passengers, anchorId, displays, viewers);
            ensureFree(current, previous);
            if (previous != null) withdraw(previous);
            owners.put(owner, current);
            publish(current);
            for (Viewer viewer : viewers.values()) viewer.generation.incrementAndGet();
        }
        if (current == null) return;
        RuntimeException failure = null;
        if (previous != null) for (Map.Entry<UUID, Viewer> entry : previous.viewers.entrySet()) {
            if (viewers.get(entry.getKey()) == entry.getValue()) continue;
            try { restore(previous, entry.getValue()); }
            catch (RuntimeException exception) { failure = combine(failure, exception); }
        }
        for (Viewer viewer : current.viewers.values()) {
            long generation = viewer.generation.get();
            if (viewer.sent == generation) continue;
            try {
                if (passengersChanged) viewer.passengers.set(current.passengers.clone());
                send(viewer, current.anchor, current.displayIds);
                send(viewer, current.vehicle, append(viewer.passengers.get(), current.anchor));
                viewer.sent = generation;
            } catch (RuntimeException exception) { failure = combine(failure, exception); }
        }
        if (failure != null) {
            current.failure.compareAndSet(null, failure);
            throw failure;
        }
    }

    void remove(UUID owner) {
        main();
        Mount mount = owners.remove(owner);
        if (mount == null) return;
        withdraw(mount);
        RuntimeException failure = null;
        for (Viewer viewer : mount.viewers.values()) {
            try { restore(mount, viewer); }
            catch (RuntimeException exception) { failure = combine(failure, exception); }
        }
        if (failure != null) throw failure;
    }

    void forget(Player player) {
        main();
        RuntimeException failure = null;
        for (Mount mount : List.copyOf(owners.values())) {
            Viewer viewer = mount.viewers.get(player.getUniqueId());
            if (viewer == null || viewer.player != player) continue;
            Map<UUID, Viewer> next = new HashMap<>(mount.viewers);
            next.remove(player.getUniqueId());
            Mount replacement = new Mount(mount.owner, mount.vehicle, mount.passengers, mount.anchor, mount.displays, next);
            replacement.failure.set(mount.failure.get());
            withdraw(mount);
            owners.put(mount.owner, replacement);
            publish(replacement);
            try { restore(mount, viewer); }
            catch (RuntimeException exception) { failure = combine(failure, exception); }
        }
        if (failure != null) throw failure;
    }

    void shutdown() {
        main();
        synchronized (gate) { running = false; }
        if (packets != null) packets.getEventManager().unregisterListener(listener);
        RuntimeException failure = null;
        for (UUID owner : List.copyOf(owners.keySet())) {
            try { remove(owner); }
            catch (RuntimeException exception) { failure = combine(failure, exception); }
        }
        entities.clear();
        if (failure != null) throw failure;
    }

    private void intercept(PacketSendEvent event) {
        if (!running || entities.isEmpty()) return;
        User user = event.getUser();
        if (user == null) return;
        if (event.getPacketType() == PacketType.Play.Server.SET_PASSENGERS) {
            WrapperPlayServerSetPassengers packet = new WrapperPlayServerSetPassengers(event);
            Mount mount;
            RuntimeException failure = null;
            synchronized (gate) {
                mount = entities.get(packet.getEntityId());
                if (mount == null || mount.vehicle != packet.getEntityId()) return;
                Viewer viewer = mount.viewers.get(user.getUUID());
                if (viewer == null || viewer.user != user || !current(mount, packet.getEntityId())) return;
                try {
                    int[] original = nativePassengers(packet.getPassengers(), mount.anchor);
                    viewer.passengers.set(original);
                    packet.setPassengers(append(original, mount.anchor));
                    event.setLastUsedWrapper(packet);
                    event.markForReEncode(true);
                } catch (RuntimeException exception) {
                    RuntimeException next = new IllegalStateException("Hologram mount packet failed", exception);
                    if (mount.failure.compareAndSet(null, next)) failure = next;
                }
            }
            if (failure != null) logger.log(Level.WARNING, failure.getMessage(), failure);
        } else if (event.getPacketType() == PacketType.Play.Server.DESTROY_ENTITIES) {
            for (int entity : new WrapperPlayServerDestroyEntities(event).getEntityIds()) invalidate(entity, user);
        } else if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
            invalidate(new WrapperPlayServerSpawnEntity(event).getEntityId(), user);
        } else if (event.getPacketType() == PacketType.Play.Server.SPAWN_PLAYER) {
            invalidate(new WrapperPlayServerSpawnPlayer(event).getEntityId(), user);
        }
    }

    private boolean current(Mount mount, int entity) {
        return running && entities.get(entity) == mount;
    }

    private void invalidate(int entity, User user) {
        synchronized (gate) {
            Mount mount = entities.get(entity);
            if (mount == null) return;
            Viewer viewer = mount.viewers.get(user.getUUID());
            if (viewer != null && viewer.user == user && current(mount, entity)) viewer.generation.incrementAndGet();
        }
    }

    private void ensureFree(Mount mount, Mount previous) {
        checkFree(mount.vehicle, previous);
        checkFree(mount.anchor, previous);
        for (int entity : mount.displayIds) checkFree(entity, previous);
    }

    private void checkFree(int entity, Mount previous) {
        Mount existing = entities.get(entity);
        if (existing != null && existing != previous) throw new IllegalStateException("Hologram mount entity is already owned");
    }

    private void publish(Mount mount) {
        synchronized (gate) {
            entities.put(mount.vehicle, mount);
            entities.put(mount.anchor, mount);
            for (int entity : mount.displayIds) entities.put(entity, mount);
        }
    }

    private void withdraw(Mount mount) {
        synchronized (gate) {
            entities.remove(mount.vehicle, mount);
            entities.remove(mount.anchor, mount);
            for (int entity : mount.displayIds) entities.remove(entity, mount);
        }
    }

    private void restore(Mount mount, Viewer viewer) {
        if (!viewer.player.isOnline() || packets == null || !packets.isInitialized()
            || packets.getPlayerManager().getUser(viewer.player) != viewer.user) return;
        send(viewer, mount.vehicle, viewer.passengers.get());
    }

    private void send(Viewer viewer, int vehicle, int[] passengers) {
        if (!viewer.player.isOnline() || packets.getPlayerManager().getUser(viewer.player) != viewer.user) {
            throw new IllegalStateException("Hologram viewer packet session has changed");
        }
        packets.getPlayerManager().sendPacketSilently(viewer.player, new WrapperPlayServerSetPassengers(vehicle, passengers.clone()));
    }

    private static int[] nativePassengers(int[] passengers, int anchor) {
        int count = 0;
        for (int passenger : passengers) if (passenger != anchor) count++;
        if (count == passengers.length) return passengers.clone();
        int[] original = new int[count];
        int index = 0;
        for (int passenger : passengers) if (passenger != anchor) original[index++] = passenger;
        return original;
    }

    private static int[] append(int[] passengers, int anchor) {
        for (int passenger : passengers) if (passenger == anchor) return passengers.clone();
        int[] combined = Arrays.copyOf(passengers, passengers.length + 1);
        combined[passengers.length] = anchor;
        return combined;
    }

    private static RuntimeException combine(RuntimeException failure, RuntimeException next) {
        if (failure == null) return next;
        if (failure != next) failure.addSuppressed(next);
        return failure;
    }

    private static void main() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Hologram mounts require the server thread");
    }

    private static final class Mount {
        private final UUID owner;
        private final int vehicle;
        private final int[] passengers;
        private final int anchor;
        private final List<Integer> displays;
        private final int[] displayIds;
        private final Map<UUID, Viewer> viewers;
        private final AtomicReference<RuntimeException> failure = new AtomicReference<>();

        private Mount(UUID owner, int vehicle, int[] passengers, int anchor, List<Integer> displays, Map<UUID, Viewer> viewers) {
            this.owner = owner;
            this.vehicle = vehicle;
            this.passengers = passengers.clone();
            this.anchor = anchor;
            this.displays = List.copyOf(displays);
            displayIds = displays.stream().mapToInt(Integer::intValue).toArray();
            this.viewers = Map.copyOf(viewers);
        }
    }

    private static final class Viewer {
        private final Player player;
        private final User user;
        private final AtomicReference<int[]> passengers;
        private final AtomicLong generation = new AtomicLong();
        private long sent = Long.MIN_VALUE;

        private Viewer(Player player, User user, int[] passengers) {
            this.player = player;
            this.user = user;
            this.passengers = new AtomicReference<>(passengers.clone());
        }
    }
}
