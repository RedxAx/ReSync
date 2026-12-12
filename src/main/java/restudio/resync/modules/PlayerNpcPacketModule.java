package restudio.resync.modules;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import com.github.retrooper.packetevents.util.adventure.AdventureConversionInjector;
import io.github.retrooper.packetevents.bukkit.InternalGlobalBukkitListener;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;
import io.github.retrooper.packetevents.injector.SpigotChannelInjector;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.bukkit.Bukkit;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import restudio.resync.Log;
import restudio.resync.runtime.NpcService;
import restudio.resync.runtime.PlayerNpcPacketRuntime;
import restudio.resync.runtime.PlayerNpcRuntime;
import restudio.resync.runtime.RuntimeNotificationService;
import restudio.resync.runtime.ToastRuntime;
import restudio.resync.server.MinecraftRuntimeVersion;

public class PlayerNpcPacketModule implements Module {
    private static final ModuleMetadata METADATA = ModuleMetadata.of("playerNpcPackets", "PlayerNpcs");
    private static final Object LIFECYCLE = new Object();
    private static final Map<Plugin, Preload> WARMUPS = new IdentityHashMap<>();
    private static final long LOAD_TIMEOUT_SECONDS = 30;
    private static final long CANCEL_TIMEOUT_SECONDS = 3;
    private static Preload owner;
    private PacketEventsAPI<Plugin> packetEvents;
    private PlayerNpcPacketRuntime runtime;
    private ToastRuntime toasts;
    private Preload preload;

    public static void warmup(Plugin plugin) {
        if (!supportsRuntime(MinecraftRuntimeVersion.id())) return;
        synchronized (LIFECYCLE) {
            if (owner != null && owner.plugin == plugin && !owner.cancelled) {
                return;
            }
        }
        prepare(plugin);
    }

    public static void cancelWarmup(Plugin plugin) {
        Preload pending;
        synchronized (LIFECYCLE) {
            pending = WARMUPS.get(plugin);
            if (pending == null && owner != null && owner.plugin == plugin && owner.cancelled) {
                pending = owner;
            }
        }
        if (pending == null) return;
        abandon(pending);
        if (plugin.isEnabled()) return;
        synchronized (LIFECYCLE) {
            if (owner != pending || pending.initializing || pending.released.isDone()) return;
        }
        try {
            pending.released.get(CANCEL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException exception) {
            plugin.getLogger().warning("Failed to finish PacketEvents preload cleanup: " + exception);
        }
    }

    private static Preload prepare(Plugin plugin) {
        Preload pending;
        synchronized (LIFECYCLE) {
            pending = WARMUPS.get(Objects.requireNonNull(plugin, "plugin"));
            if (pending != null && !pending.cancelled) {
                return pending;
            }
            if (owner != null && owner.plugin == plugin && !owner.cancelled && owner.claimant != null) {
                throw new IllegalStateException("Player NPC packet runtime already owns PacketEvents");
            }
            pending = new Preload(plugin);
            WARMUPS.put(plugin, pending);
        }
        begin(pending);
        return pending;
    }

    private static void begin(Preload pending) {
        CompletableFuture<?> predecessor = null;
        synchronized (LIFECYCLE) {
            if (pending.cancelled) {
                return;
            }
            PacketEventsAPI<?> existing = PacketEvents.getAPI();
            if (owner != null && owner.cancelled) {
                if (owner.released.isDone()) {
                    abandon(pending);
                    return;
                }
                predecessor = owner.released;
            } else if (existing != null) {
                pending.api = cast(existing);
                pending.ready.complete(pending.api);
                return;
            } else if (owner != null) {
                if (owner.ready.isDone()) {
                    pending.ready.completeExceptionally(new IllegalStateException("PacketEvents owner lost its API"));
                    pending.cancelled = true;
                    WARMUPS.remove(pending.plugin, pending);
                    pending.released.complete(null);
                    return;
                }
                predecessor = owner.ready;
            } else {
                owner = pending;
                pending.owned = true;
                pending.loading = true;
            }
        }
        if (predecessor != null) {
            predecessor.whenComplete((ignored, failure) -> begin(pending));
        } else {
            try {
                Thread thread = new Thread(() -> load(pending), "ReSync-PacketEvents-Load");
                thread.setDaemon(true);
                thread.start();
            } catch (RuntimeException | Error failure) {
                synchronized (LIFECYCLE) {
                    pending.loading = false;
                    pending.cancelled = true;
                    pending.cleanupStarted = true;
                    pending.ready.completeExceptionally(failure);
                    WARMUPS.remove(pending.plugin, pending);
                    if (owner == pending) {
                        owner = null;
                    }
                }
                pending.released.complete(null);
            }
        }
    }

    private static void load(Preload pending) {
        try {
            PacketEventsSettings settings = new PacketEventsSettings()
                .checkForUpdates(false)
                .bStats(false)
                .debug(false)
                .kickOnPacketException(false)
                .kickIfTerminated(false);
            PacketEventsAPI<Plugin> api = SpigotPacketEventsBuilder.buildNoCache(pending.plugin, settings);
            synchronized (LIFECYCLE) {
                if (pending.cancelled || owner != pending) {
                    return;
                }
                PacketEventsAPI<?> existing = PacketEvents.getAPI();
                if (existing != null) {
                    pending.api = cast(existing);
                    pending.owned = false;
                    owner = null;
                } else {
                    pending.api = api;
                    PacketEvents.setAPI(api);
                }
            }
            if (pending.owned) {
                api.load();
            }
        } catch (Throwable failure) {
            synchronized (LIFECYCLE) {
                pending.cancelled = true;
                pending.ready.completeExceptionally(failure);
                WARMUPS.remove(pending.plugin, pending);
            }
        } finally {
            synchronized (LIFECYCLE) {
                pending.loading = false;
                if (!pending.cancelled) {
                    pending.ready.complete(pending.api);
                }
            }
            cleanAbandoned(pending);
        }
    }

    private static void abandon(Preload pending) {
        synchronized (LIFECYCLE) {
            pending.cancelled = true;
            WARMUPS.remove(pending.plugin, pending);
            pending.ready.completeExceptionally(new CancellationException("PacketEvents preload was cancelled"));
        }
        cleanAbandoned(pending);
    }

    private static void cleanAbandoned(Preload pending) {
        synchronized (LIFECYCLE) {
            if (!pending.cancelled || pending.loading || pending.initializing || pending.cleanupStarted) {
                return;
            }
            pending.cleanupStarted = true;
            if (!pending.owned) {
                pending.released.complete(null);
                return;
            }
        }
        Thread thread = new Thread(() -> {
            try {
                PacketEventsAPI<Plugin> api;
                synchronized (LIFECYCLE) {
                    api = owner == pending && PacketEvents.getAPI() == pending.api ? pending.api : null;
                }
                if (api != null) {
                    try {
                        if (api.isInitialized()) {
                            api.terminate();
                        } else {
                            try {
                                var injector = api.getInjector();
                                if (!(injector instanceof SpigotChannelInjector spigot) || !spigot.injectedConnectionChannels.isEmpty()) {
                                    injector.uninject();
                                }
                            } finally {
                                try {
                                    api.getEventManager().unregisterAllListeners();
                                } finally {
                                    AdventureConversionInjector.uninject();
                                }
                            }
                        }
                    } finally {
                        if (PacketEvents.getAPI() == api) {
                            for (RegisteredListener listener : HandlerList.getRegisteredListeners(pending.plugin)) {
                                if (listener.getListener().getClass().getPackageName().equals(InternalGlobalBukkitListener.class.getPackageName())) {
                                    HandlerList.unregisterAll(listener.getListener());
                                }
                            }
                        }
                    }
                }
            } catch (Throwable failure) {
                pending.plugin.getLogger().warning("Failed to clean up Player NPC PacketEvents: " + failure);
            } finally {
                synchronized (LIFECYCLE) {
                    if (owner == pending && releaseOwnedPacketEvents(pending.api)) {
                        owner = null;
                    }
                }
                pending.released.complete(null);
            }
        }, "ReSync-PacketEvents-Cleanup");
        thread.setDaemon(true);
        thread.start();
    }

    static boolean releaseOwnedPacketEvents(PacketEventsAPI<?> api) {
        if (api == null || PacketEvents.getAPI() != api) return true;
        try {
            if (Bukkit.getServer() != null && Bukkit.isStopping()) return false;
        } catch (RuntimeException ignored) {
        }
        PacketEvents.setAPI(null);
        return true;
    }

    private static final class Preload {
        private final Plugin plugin;
        private final CompletableFuture<PacketEventsAPI<Plugin>> ready = new CompletableFuture<>();
        private final CompletableFuture<Void> released = new CompletableFuture<>();
        private PacketEventsAPI<Plugin> api;
        private PlayerNpcPacketModule claimant;
        private boolean owned;
        private boolean loading;
        private boolean initializing;
        private boolean cancelled;
        private boolean cleanupStarted;

        private Preload(Plugin plugin) {
            this.plugin = plugin;
        }
    }

    @Override
    public ModuleMetadata getMetadata() {
        return METADATA;
    }

    @Override
    public void initialize(ModuleContext context) {
        if (preload != null || toasts != null) {
            return;
        }
        context.registerService(PlayerNpcPacketModule.class, this);
        try {
            if (context.getService(RuntimeNotificationService.class) == null) {
                context.registerService(RuntimeNotificationService.class, new RuntimeNotificationService(context));
            }
            String minecraftVersion = MinecraftRuntimeVersion.id();
            if (!supportsRuntime(minecraftVersion)) {
                throw new IllegalStateException("PacketEvents does not support Minecraft " + minecraftVersion);
            }
            Preload pending = prepare(context.getPlugin());
            synchronized (LIFECYCLE) {
                if (pending.claimant != null && pending.claimant != this) {
                    throw new IllegalStateException("PacketEvents preload was already claimed");
                }
                pending.claimant = this;
                preload = pending;
            }
        } catch (Throwable error) {
            disable(context, error);
        }
    }

    PacketEventsAPI<Plugin> completeInitialization(ModuleContext context) {
        Preload attempt = preload;
        if (attempt == null || runtime != null) {
            return packetEvents;
        }
        try {
            try {
                packetEvents = attempt.ready.get(LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw exception;
            } catch (TimeoutException exception) {
                throw new IllegalStateException("PacketEvents preload exceeded " + LOAD_TIMEOUT_SECONDS + " seconds", exception);
            }
            synchronized (LIFECYCLE) {
                if (attempt.cancelled || WARMUPS.get(context.getPlugin()) != attempt || PacketEvents.getAPI() != packetEvents) {
                    throw new IllegalStateException("PacketEvents preload ownership changed");
                }
                attempt.initializing = true;
            }
            if (attempt.owned) {
                assertSupported(packetEvents);
                assertCompatibility();
                packetEvents.init();
                if (!packetEvents.isInitialized() || !context.getPlugin().isEnabled()) {
                    throw new IllegalStateException("PacketEvents did not initialize for this server version");
                }
            } else {
                if (!packetEvents.isInitialized()) {
                    throw new IllegalStateException("PacketEvents is not initialized");
                }
            }
            toasts = new ToastRuntime(packetEvents, "");
            context.registerService(ToastRuntime.class, toasts);
            runtime = new PlayerNpcPacketRuntime(context.getPlugin(), packetEvents, (id, player, location, leftClick, shifting) -> {
                PlayerNpcRuntime runtimeService = context.getService(PlayerNpcRuntime.class);
                if (runtimeService == null || !runtimeService.isActive(id)) {
                    return;
                }
                NpcService npcService = context.getService(NpcService.class);
                if (npcService != null) {
                    npcService.packetInteract(id, player, location, leftClick, shifting);
                }
            });
            context.registerService(PlayerNpcRuntime.class, runtime);
            synchronized (LIFECYCLE) {
                if (attempt.cancelled || !context.getPlugin().isEnabled() || PacketEvents.getAPI() != packetEvents) {
                    throw new IllegalStateException("PacketEvents initialization was cancelled");
                }
                WARMUPS.remove(context.getPlugin(), attempt);
            }
            Log.info("Player NPC packet runtime enabled");
        } catch (Throwable error) {
            disable(context, error);
        } finally {
            synchronized (LIFECYCLE) {
                attempt.initializing = false;
            }
            cleanAbandoned(attempt);
        }
        return packetEvents;
    }

    private void disable(ModuleContext context, Throwable error) {
        String message = "ReSync Player NPCs do not support this server version: " + clean(error);
        cleanup();
        RuntimeNotificationService notifications = context.getService(RuntimeNotificationService.class);
        toasts = new ToastRuntime(null, "Toasts do not support this server version: " + clean(error));
        context.registerService(ToastRuntime.class, toasts);
        context.registerService(PlayerNpcRuntime.class, PlayerNpcRuntime.disabled(message, notifications));
        if (notifications != null) {
            notifications.broadcastError(message);
        } else {
            Log.warn(message, error);
        }
    }

    @Override
    public void start(ModuleContext context) {
        completeInitialization(context);
        if (runtime != null) {
            Bukkit.getPluginManager().registerEvents(runtime, context.getPlugin());
        }
    }

    @Override
    public void stop(ModuleContext context) {
        cleanup();
    }

    @SuppressWarnings("unchecked")
    private static PacketEventsAPI<Plugin> cast(PacketEventsAPI<?> api) {
        return (PacketEventsAPI<Plugin>) api;
    }

    private void cleanup() {
        try {
            if (toasts != null) {
                toasts.shutdown();
            }
        } catch (RuntimeException failure) {
            Log.warn("Failed to stop Player NPC toasts: " + clean(failure), failure);
        } finally {
            toasts = null;
            try {
                if (runtime != null) {
                    HandlerList.unregisterAll(runtime);
                    runtime.shutdown();
                }
            } catch (RuntimeException failure) {
                Log.warn("Failed to stop the Player NPC packet runtime: " + clean(failure), failure);
            } finally {
                runtime = null;
                packetEvents = null;
                Preload previous = preload;
                preload = null;
                if (previous != null) {
                    abandon(previous);
                }
            }
        }
    }

    private void assertSupported(PacketEventsAPI<Plugin> api) {
        ServerVersion version = api.getServerManager().getVersion();
        if (isUnsupportedServerVersion(version)) {
            throw new IllegalStateException("PacketEvents does not support " + version.getReleaseName());
        }
    }

    private static boolean supportsRuntime(String id) {
        for (ServerVersion version : ServerVersion.reversedValues()) {
            if (!isUnsupportedServerVersion(version) && version.getReleaseName().equals(id)) return true;
        }
        return false;
    }

    private static boolean isUnsupportedServerVersion(ServerVersion version) {
        return version == ServerVersion.ERROR || version.isNewerThan(maxSupportedServerVersion());
    }

    private static ServerVersion maxSupportedServerVersion() {
        return ServerVersion.V_26_4;
    }

    private void assertCompatibility() {
        assertMinimumPluginVersion("ViaVersion", 4, 5);
        assertMinimumPluginVersion("ProtocolLib", 5, 0);
    }

    private void assertMinimumPluginVersion(String pluginName, int minimumMajor, int minimumMinor) {
        Plugin plugin = Bukkit.getPluginManager().getPlugin(pluginName);
        if (plugin == null) {
            return;
        }
        int[] version = version(plugin.getDescription().getVersion());
        if (version[0] < minimumMajor || version[0] == minimumMajor && version[1] < minimumMinor) {
            throw new IllegalStateException(pluginName + " " + plugin.getDescription().getVersion() + " is not supported by PacketEvents");
        }
    }

    private int[] version(String value) {
        String[] parts = value == null ? new String[0] : value.split("\\.", 3);
        return new int[] {part(parts, 0), part(parts, 1)};
    }

    private int part(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }
        try {
            return Integer.parseInt(parts[index].replaceAll("[^0-9].*$", ""));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private String clean(Throwable error) {
        if (error instanceof ExecutionException && error.getCause() != null) {
            error = error.getCause();
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            message = error.getClass().getSimpleName();
        }
        return message;
    }
}
