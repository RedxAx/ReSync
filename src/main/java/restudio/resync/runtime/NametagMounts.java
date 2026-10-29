package restudio.resync.runtime;

import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.plugin.java.JavaPlugin;
import restudio.resync.Log;
import restudio.resync.api.Nametag.Target;
import restudio.resync.diagnostics.BoundedDiagnosticDeduplicator;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class NametagMounts extends PacketListenerAbstract {
    private final JavaPlugin plugin;
    private final PacketEventsAPI<?> packets;
    private final Map<Integer, Mount> vehicles = new ConcurrentHashMap<>();
    private final Map<Integer, Mount> displays = new ConcurrentHashMap<>();
    private final BoundedDiagnosticDeduplicator failures = new BoundedDiagnosticDeduplicator(64);
    private volatile boolean running;

    NametagMounts(JavaPlugin plugin, PacketEventsAPI<?> packets) {
        super(PacketListenerPriority.HIGHEST);
        this.plugin = plugin;
        this.packets = packets;
    }

    void start() {
        if (packets != null && packets.isInitialized()) {
            running = true;
            packets.getEventManager().registerListener(this);
        }
    }

    boolean available() {
        return running;
    }

    void sync(Target target, TextDisplay display) {
        if (!running) {
            throw new IllegalStateException("Client nametag attachments require the packet runtime");
        }
        Mount mount = displays.get(display.getEntityId());
        if (mount != null && mount.vehicle != target.entityId()) {
            remove(display);
            mount = null;
        }
        if (mount == null) {
            mount = new Mount(target.entityId(), display.getEntityId());
            if (vehicles.putIfAbsent(mount.vehicle, mount) != null) {
                throw new IllegalStateException("The target already has a client nametag attachment");
            }
            displays.put(mount.display, mount);
        }
        if (mount.failure != null) {
            throw new IllegalStateException("The nametag attachment could not be sent", mount.failure);
        }
        Set<Player> viewers = target.viewers();
        Set<UUID> desired = new HashSet<>();
        for (Player player : viewers) {
            if (player.isOnline() && player.getWorld() == display.getWorld()) {
                User user = packets.getPlayerManager().getUser(player);
                if (user != null) {
                    desired.add(player.getUniqueId());
                    View view = mount.views.get(player.getUniqueId());
                    if (view == null || view.user != user) {
                        view = new View(user, target.passengers().clone());
                        mount.views.put(player.getUniqueId(), view);
                        player.showEntity(plugin, display);
                    } else {
                        synchronized (view) {
                            if (!view.vehicle) {
                                view.vehicle = true;
                                if (view.display) {
                                    send(mount, view);
                                }
                            }
                        }
                    }
                }
            }
        }
        for (Map.Entry<UUID, View> entry : mount.views.entrySet()) {
            if (!desired.contains(entry.getKey())) {
                Player player = plugin.getServer().getPlayer(entry.getKey());
                if (player != null) {
                    player.hideEntity(plugin, display);
                }
                mount.views.remove(entry.getKey(), entry.getValue());
            }
        }
        if (mount.failure != null) {
            throw new IllegalStateException("The nametag attachment could not be sent", mount.failure);
        }
    }

    void remove(TextDisplay display) {
        Mount mount = displays.remove(display.getEntityId());
        if (mount != null) {
            vehicles.remove(mount.vehicle, mount);
            for (UUID viewer : mount.views.keySet()) {
                Player player = plugin.getServer().getPlayer(viewer);
                if (player != null) {
                    try {
                        player.hideEntity(plugin, display);
                    } catch (RuntimeException exception) {
                        report(exception);
                    }
                }
            }
            mount.views.clear();
        }
    }

    void forget(UUID player) {
        for (Mount mount : vehicles.values()) {
            mount.views.remove(player);
        }
    }

    void shutdown() {
        running = false;
        vehicles.clear();
        displays.clear();
        if (packets != null) {
            packets.getEventManager().unregisterListener(this);
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (!running || event.isCancelled() || vehicles.isEmpty()) {
            return;
        }
        try {
            if (event.getPacketType() == PacketType.Play.Server.ENTITY_TELEPORT) {
                cancelMovement(event, new WrapperPlayServerEntityTeleport(event).getEntityId());
            } else if (event.getPacketType() == PacketType.Play.Server.ENTITY_POSITION_SYNC) {
                cancelMovement(event, new WrapperPlayServerEntityPositionSync(event).getId());
            } else if (event.getPacketType() == PacketType.Play.Server.ENTITY_RELATIVE_MOVE) {
                cancelMovement(event, new WrapperPlayServerEntityRelativeMove(event).getEntityId());
            } else if (event.getPacketType() == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION) {
                cancelMovement(event, new WrapperPlayServerEntityRelativeMoveAndRotation(event).getEntityId());
            } else if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
                spawned(event, new WrapperPlayServerSpawnEntity(event).getEntityId());
            } else if (event.getPacketType() == PacketType.Play.Server.SPAWN_PLAYER) {
                spawned(event, new WrapperPlayServerSpawnPlayer(event).getEntityId());
            } else if (event.getPacketType() == PacketType.Play.Server.DESTROY_ENTITIES) {
                int[] ids = new WrapperPlayServerDestroyEntities(event).getEntityIds().clone();
                event.getTasksAfterSend().add(() -> {
                    if (running && !event.isCancelled()) {
                        for (int id : ids) {
                            destroyed(event.getUser(), id);
                        }
                    }
                });
            } else if (event.getPacketType() == PacketType.Play.Server.RESPAWN) {
                event.getTasksAfterSend().add(() -> {
                    if (running && !event.isCancelled()) {
                        for (Mount mount : vehicles.values()) {
                            View view = mount.views.get(event.getUser().getUUID());
                            if (view != null) {
                                synchronized (view) {
                                    view.vehicle = mount.vehicle == event.getUser().getEntityId();
                                    view.display = false;
                                }
                            }
                        }
                    }
                });
            } else if (event.getPacketType() == PacketType.Play.Server.SET_PASSENGERS) {
                WrapperPlayServerSetPassengers packet = new WrapperPlayServerSetPassengers(event);
                Mount mount = vehicles.get(packet.getEntityId());
                if (mount != null) {
                    View view = mount.views.get(event.getUser().getUUID());
                    if (view != null) {
                        synchronized (view) {
                            view.passengers = Arrays.stream(packet.getPassengers()).filter(id -> id != mount.display).toArray();
                            if (view.vehicle && view.display) {
                                packet.setPassengers(append(view.passengers, mount.display));
                                event.markForReEncode(true);
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException exception) {
            report(exception);
        }
    }

    private void cancelMovement(PacketSendEvent event, int id) {
        Mount mount = displays.get(id);
        if (mount != null) {
            View view = mount.views.get(event.getUser().getUUID());
            if (view != null && view.user == event.getUser()) {
                event.setCancelled(true);
            }
        }
    }

    private void spawned(PacketSendEvent event, int id) {
        Mount mount = vehicles.get(id);
        if (mount == null) {
            mount = displays.get(id);
        }
        if (mount == null) {
            return;
        }
        Mount current = mount;
        event.getTasksAfterSend().add(() -> {
            if (!running || vehicles.get(current.vehicle) != current || event.isCancelled()) {
                return;
            }
            View view = current.views.get(event.getUser().getUUID());
            if (view == null || view.user != event.getUser()) {
                return;
            }
            synchronized (view) {
                if (id == current.vehicle) {
                    view.vehicle = true;
                } else {
                    view.display = true;
                }
                if (view.vehicle && view.display) {
                    send(current, view);
                }
            }
        });
    }

    private void destroyed(User user, int id) {
        Mount mount = vehicles.get(id);
        if (mount == null) {
            mount = displays.get(id);
        }
        if (mount != null) {
            View view = mount.views.get(user.getUUID());
            if (view != null) {
                synchronized (view) {
                    if (id == mount.vehicle) {
                        view.vehicle = false;
                    } else {
                        view.display = false;
                    }
                }
            }
        }
    }

    private static int[] append(int[] passengers, int display) {
        int[] result = Arrays.copyOf(passengers, passengers.length + 1);
        result[passengers.length] = display;
        return result;
    }

    private void send(Mount mount, View view) {
        if (!running || vehicles.get(mount.vehicle) != mount || mount.views.get(view.user.getUUID()) != view) {
            return;
        }
        try {
            view.user.sendPacketSilently(new WrapperPlayServerSetPassengers(mount.vehicle, append(view.passengers, mount.display)));
        } catch (RuntimeException exception) {
            mount.failure = exception;
            report(exception);
        }
    }

    private void report(RuntimeException exception) {
        if (failures.add(exception.getClass().getName() + '|' + exception.getMessage())) {
            Log.warn("Failed to update a client nametag attachment: " + exception.getMessage(), exception);
        }
    }

    private static final class Mount {
        private final int vehicle;
        private final int display;
        private final Map<UUID, View> views = new ConcurrentHashMap<>();
        private volatile RuntimeException failure;

        private Mount(int vehicle, int display) {
            this.vehicle = vehicle;
            this.display = display;
        }
    }

    private static final class View {
        private final User user;
        private int[] passengers;
        private boolean vehicle = true;
        private boolean display;

        private View(User user, int[] passengers) {
            this.user = user;
            this.passengers = passengers;
        }
    }
}
