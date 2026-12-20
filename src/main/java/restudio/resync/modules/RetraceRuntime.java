package restudio.resync.modules;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Chest;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.CauldronLevelChangeEvent;
import org.bukkit.event.block.FluidLevelChangeEvent;
import org.bukkit.event.block.MoistureChangeEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.Inventory;
import restudio.resync.Log;
import restudio.resync.core.Session;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.modules.RetraceHistory.Cell;
import restudio.resync.modules.RetraceHistory.Column;
import restudio.resync.modules.RetraceHistory.Evidence;
import restudio.resync.modules.RetraceHistory.Observation;
import restudio.resync.modules.RetraceHistory.Space;
import restudio.resync.modules.RetraceHistory.Surface;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.RetraceSection.Provider;
import restudio.resync.protocol.RetraceSection.Tile;
import restudio.resync.protocol.RetraceSection;
import restudio.resync.server.ServerIdentityStore;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static restudio.resync.protocol.Retrace.*;

final class RetraceRuntime implements Listener, AutoCloseable {
    private static final int CAPTURES_PER_TICK = 3;
    private static final int MAX_BURST = 8;
    private static final int RECENT_LIMIT = 16;
    private static final int RECENT_TICKS = 100;
    private static final List<Action> SUPPORTED = List.of(Action.DISCOVER, Action.CAPABILITIES, Action.INSPECT,
        Action.PREVIEW, Action.EXECUTE, Action.UNDO, Action.REDO, Action.RECEIPT, Action.TRANSFERS, Action.COMPARE, Action.RESOLVE, Action.SECTION, Action.SURFACE, Action.EXPORT, Action.RESTORE, Action.PIN, Action.POLICY, Action.GET_POLICY, Action.MARK, Action.ACTIVITY, Action.HEATMAP, Action.HEATMAP_FINE, Action.PLAYER_ACTIVITY, Action.PLAYER_HEATMAP, Action.SURFACES, Action.SURFACE_PATCH, Action.SURFACE_SEEK, Action.SECTIONS, Action.SLICES, Action.TIMELINE, Action.PLAYER_TIMELINE, Action.TICKS, Action.PLAYER_TICKS,
        Action.REPAIR_TIMELINE, Action.REPAIR_SELECTION, Action.REPAIR_JOBS, Action.REPAIR_JOB, Action.REPAIR_APPLY, Action.REPAIR_FORCE_APPLY, Action.REPAIR_UNDO, Action.REPAIR_REDO, Action.REPAIR_PAUSE, Action.REPAIR_RESUME, Action.REPAIR_CANCEL);
    private final ModuleContext context;
    private final RetraceAccess access;
    private final ServerIdentityStore identity;
    private final RetraceRepairs repairs;
    private final Path directory;
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32),
        Thread.ofPlatform().daemon().name("ReSync-History").factory());
    private final ThreadPoolExecutor reader = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64),
        Thread.ofPlatform().daemon().name("ReSync-History-Reader").factory());
    private record SearchId(Session session, String id) {}
    private final Map<SearchId, RetraceSearch> searches = new HashMap<>();
    final RetraceNames names;
    private final LinkedHashMap<Cell, List<Evidence>> pending = new LinkedHashMap<>();
    private final RetraceSpread spread = new RetraceSpread(this);
    private final RetraceProviders providers = new RetraceProviders();
    private long catalog;
    private final RetraceSnapshot snapshots = new RetraceSnapshot();
    private final PaperSectionStamp nativeSections = new PaperSectionStamp();
    private final LinkedHashMap<Cell, Seen> sampled = new LinkedHashMap<>(128, 0.75f, true);
    private final Map<Column, Surface> surfaces = new LinkedHashMap<>();
    private final LinkedHashMap<Column, WeakReference<TerrainRevision>> admitted = new LinkedHashMap<>(128, 0.75f, true);
    private int surfaceBytes;
    private final LinkedHashMap<Cell, Long> recent = new LinkedHashMap<>();
    private int spare;
    private final Map<Cell, Long> lighting = new LinkedHashMap<>();
    private boolean reconciling;
    private int reservedChanges;
    private final Set<Cell> reserved = new LinkedHashSet<>();
    private final List<Runnable> settlements = new ArrayList<>();
    private final Cell[] cellCache = new Cell[512];
    private final HashMap<Cell, PaperSectionStamp.Stamp> scanStamps = new HashMap<>(256);
    private final LinkedHashSet<Cell> scanSelected = new LinkedHashSet<>(16);
    private final Location scanLocation = new Location(null, 0, 0, 0);
    private final ArrayList<Player> scanPlayers = new ArrayList<>(16);
    private volatile long published;
    private long inventoryTick;
    private int observer;

    private static final class Seen {
        final long tick;
        final long verified;
        final PaperSectionStamp.Stamp stamp;
        final long catalog;
        final List<Provider> mappings;
        final TerrainRevision.Section slice;
        long scannedTick;

        Seen(long tick, long verified, PaperSectionStamp.Stamp stamp, long catalog, List<Provider> mappings, TerrainRevision.Section slice, long scannedTick) {
            this.tick = tick;
            this.verified = verified;
            this.stamp = stamp;
            this.catalog = catalog;
            this.mappings = mappings;
            this.slice = slice;
            this.scannedTick = scannedTick;
        }
    }
    private record Capture(Cell cell, RetraceSnapshot.Sample snapshot, TerrainRevision surface, List<Evidence> evidence, List<Provider> mappings, List<Tile> tiles, boolean checkLight, boolean reuse) {}
    private volatile RetraceHistory history;
    private volatile boolean detached;
    private boolean archive;
    private boolean blind;
    private long admittedTick = -1;
    private CompletableFuture<Void> boundary;
    private volatile boolean closed;
    private volatile boolean failed;
    private boolean missed;
    private record Transition(Space space, long elapsed, boolean loaded) {}
    private final Map<String, Transition> changes = new LinkedHashMap<>();
    private long tick;
    private RetraceContainers containers;
    private final CaptureConfiguration configuration;
    private volatile CaptureSettings settings;
    private boolean changing;
    private final int started = Bukkit.getCurrentTick();

    RetraceRuntime(ModuleContext context, RetraceAccess access) {
        this.context = context;
        this.access = access;
        identity = context.getRequiredService(ServerIdentityStore.class);
        var path = context.getPlugin().getDataFolder().toPath().resolve("history");
        directory = path.resolve(identity.serverId().value().toString());
        names = new RetraceNames(directory);
        repairs = new RetraceRepairs(directory, context, this, writer);
        configuration = new CaptureConfiguration(path.getParent(), authority());
        try {
            settings = configuration.load(context.getConfig());
        } catch (IOException | RuntimeException error) {
            Log.error("Cannot Open Capture Settings", error);
        }
        containers = new RetraceContainers(settings);
        var initial = new ArrayList<Space>();
        if (enabled() || RetraceWorlds.archived(directory)) {
            try {
                for (World level : Bukkit.getWorlds()) {
                    boolean active = enabled() && settings.includes(level.getName());
                    if (!active && !RetraceWorlds.known(level, directory)) continue;
                    Space space = RetraceWorlds.identify(level, directory, false);
                    spaces.put(level, space);
                    if (active) initial.add(space);
                }
            } catch (IOException | RuntimeException error) {
                failed = true;
                Log.error("Retrace World Generation Unavailable", error);
            }
        }
        writer.execute(() -> {
            try {
                var opened = new RetraceHistory(path, identity.serverId().value());
                opened.repairs(task -> {
                    if (writer.getQueue().remainingCapacity() <= 8) throw new RejectedExecutionException();
                    writer.execute(task);
                });
                try { configuration.initialize(); }
                catch (IOException error) { Log.error("Cannot Publish Initial Capture Settings", error); }
                names.open();
                history = opened;
                for (Space space : initial) history.switchWorld(space, 0, true);
                repairs.recover();
            } catch (Exception failure) {
                failed = true;
                Log.error("Could Not Open Retrace History", failure);
            }
        });
        if (enabled()) {
            Bukkit.getPluginManager().registerEvents(this, context.getPlugin());
            if (settings.containers()) Bukkit.getPluginManager().registerEvents(containers, context.getPlugin());
        }
    }

    boolean enabled() { return detached ? archive && !closed && !failed : settings != null && settings.history() && current(); }

    CaptureSettings settings() { return settings; }

    CompletableFuture<CaptureSettings> configure(CaptureSettings proposal) {
        if (changing || detached || !current() || !settlements.isEmpty() || !reserved.isEmpty() || writer.getQueue().remainingCapacity() <= 6)
            throw new IllegalArgumentException("Capture Is Busy");
        if (settings == null || proposal.revision() != settings.revision() || !authority().equals(proposal.authority()))
            throw new IllegalArgumentException("Capture Settings Changed. Reload Before Saving");
        var identified = new IdentityHashMap<World, Space>();
        if (proposal.history() && (!settings.history() || !proposal.worlds().equals(settings.worlds()))) {
            try {
                for (World level : Bukkit.getWorlds()) if (proposal.includes(level.getName()))
                    identified.put(level, RetraceWorlds.identify(level, directory, false));
            } catch (IOException failure) {
                throw new IllegalArgumentException("World Identity Unavailable");
            }
        }
        changing = true;
        var result = new CompletableFuture<CaptureSettings>();
        submit(() -> configuration.commit(proposal)).whenComplete((saved, error) -> context.scheduleIfEnabled(() -> {
            changing = false;
            if (error != null || detached || !current()) {
                result.completeExceptionally(error == null ? new IllegalStateException("Capture Unavailable") : error);
                return;
            }
            try {
                applySettings(saved, identified);
                result.complete(saved);
            } catch (RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        }));
        return result;
    }

    private void applySettings(CaptureSettings next, Map<World, Space> identified) {
        var old = settings;
        if (old.history() == next.history() && old.worlds().equals(next.worlds()) && old.blocks() == next.blocks()
                && old.containers() == next.containers() && old.transfers() == next.transfers() && old.terrain() == next.terrain()) {
            settings = next;
            return;
        }
        boolean wasEnabled = enabled();
        if (wasEnabled) {
            missed = true;
            captureTick(true);
            HandlerList.unregisterAll(this);
            HandlerList.unregisterAll(containers);
            for (Space space : List.copyOf(spaces.values())) if (old.includes(space.name())) switchWorld(space, false);
        }
        settings = next;
        containers = new RetraceContainers(next);
        pending.clear();
        spread.reset();
        sampled.clear();
        recent.clear();
        spare = 0;
        lighting.clear();
        admitted.clear();
        surfaces.clear();
        surfaceBytes = 0;
        Arrays.fill(cellCache, null);
        advance();
        if (enabled()) {
            for (Player player : Bukkit.getOnlinePlayers()) observe(player);
            for (World world : Bukkit.getWorlds()) {
                if (!next.includes(world.getName())) continue;
                Space known = identified.getOrDefault(world, wasEnabled ? spaces.get(world) : null);
                if (known == null) identify(world, false);
                else {
                    spaces.put(world, known);
                    switchWorld(known, true);
                }
            }
            missed = true;
            Bukkit.getPluginManager().registerEvents(this, context.getPlugin());
            if (next.containers()) Bukkit.getPluginManager().registerEvents(containers, context.getPlugin());
        }
    }

    CompletableFuture<Long> historyBytes() { return submit(() -> history.storageBytes()); }

    private synchronized CompletableFuture<Void> boundary(long elapsed) {
        if (detached || settings == null || !settings.history() || elapsed <= admittedTick) return CompletableFuture.completedFuture(null);
        if (boundary == null) boundary = new CompletableFuture<>();
        return boundary;
    }

    private void advance() {
        CompletableFuture<Void> ready;
        synchronized (this) {
            admittedTick = tick;
            ready = boundary;
            boundary = null;
        }
        if (ready != null) ready.complete(null);
    }

    record Moment(String world, int serverTick, long incarnation) {
        Moment(String world, int serverTick) { this(world, serverTick, 0); }
    }

    CompletableFuture<Cut> at(String world, int serverTick) {
        return submit(() -> history.at(world, Integer.toUnsignedLong(serverTick - started)));
    }

    CompletableFuture<Reply> inspectBlock(RetraceContainers.Site site, Cut cut, long cursor, int limit, boolean transfers, boolean containers) {
        CompletableFuture<Void> ready = cut == null ? boundary(Integer.toUnsignedLong(Bukkit.getCurrentTick() - started))
            : CompletableFuture.completedFuture(null);
        return ready.thenCompose(ignored -> {
            if (detached || !enabled()) {
                return CompletableFuture.failedFuture(new RejectedExecutionException("History Unavailable"));
            }
            return inspectPage(site, cut, cursor, limit, transfers, containers, Coverage.EMPTY);
        });
    }

    private CompletableFuture<Reply> inspectPage(RetraceContainers.Site site, Cut cut, long cursor, int limit, boolean transfers, boolean containers, Coverage prior) {
        return query(() -> history.inspectBlock(site, cut, cursor, limit, transfers, containers)).thenCompose(page -> {
            Coverage coverage = prior == Coverage.GAP ? prior : page.coverage();
            if (page.next() != 0 && page.entries().isEmpty() && !detached)
                return inspectPage(site, page.cut(), page.next(), limit, transfers, containers, coverage);
            return CompletableFuture.completedFuture(coverage == page.coverage() ? page
                : new Reply(page.action(), page.cut(), page.status(), coverage, page.next(), page.message(), page.entries()));
        });
    }

    CompletableFuture<List<Cut>> cuts(List<Moment> moments) {
        var requests = List.copyOf(moments);
        long last = requests.isEmpty() ? 0 : Integer.toUnsignedLong(requests.getLast().serverTick() - started);
        return boundary(last).thenCompose(ignored -> submit(() -> {
            List<Cut> cuts = new ArrayList<>(requests.size());
            for (Moment moment : requests) cuts.add(history.at(moment.world(), Integer.toUnsignedLong(moment.serverTick() - started), moment.incarnation()));
            return List.copyOf(cuts);
        }));
    }

    CompletableFuture<Map<UUID, Long>> charges() {
        return submit(() -> history.charges());
    }

    CompletableFuture<Void> reconcile(Set<UUID> owners) {
        Set<UUID> live = Set.copyOf(owners);
        return submit(() -> {
            history.reconcile(live);
            return null;
        });
    }

    record Admission(UUID authority, long tick, long sequence, List<byte[]> digests) {}

    <T> CompletableFuture<T> query(Callable<T> work) { return submit(reader, work); }

    private <T> CompletableFuture<T> submit(Callable<T> work) { return submit(writer, work); }

    private <T> CompletableFuture<T> submit(ThreadPoolExecutor executor, Callable<T> work) {
        var result = new CompletableFuture<T>();
        try {
            executor.execute(() -> {
                try {
                    if (failed || history == null) throw new IOException("Retrace Unavailable");
                    result.complete(work.call());
                } catch (Exception failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException full) {
            result.completeExceptionally(full);
        }
        return result;
    }

    CompletableFuture<Admission> admit(UUID recording, List<byte[]> blobs) {
        return admit(recording, blobs, List.of());
    }

    CompletableFuture<Admission> admit(UUID recording, List<byte[]> blobs, List<Cut> cuts) {
        return admitOwned(recording, blobs.stream().map(byte[]::clone).toList(), cuts);
    }

    CompletableFuture<Admission> admitOwned(UUID recording, List<byte[]> blobs, List<Cut> cuts) {
        List<byte[]> immutable = List.copyOf(blobs);
        List<Cut> roots = cuts.stream().distinct().toList();
        if (immutable.size() > 16384 || roots.size() > 512 || immutable.stream().mapToLong(data -> data.length).sum() > 128L << 20)
            return CompletableFuture.failedFuture(new IOException("Recording History Page Too Large"));
        return submit(() -> history.admitOwned(recording, immutable, roots));
    }

    CompletableFuture<Admission> admitTerrain(UUID recording, RecordingFacts facts, List<Cut> cuts) {
        var roots = cuts.stream().distinct().toList();
        if (roots.size() > 512) return CompletableFuture.failedFuture(new IOException("Recording Cut Limit"));
        return submit(() -> history.admitTerrain(recording, facts, roots));
    }

    CompletableFuture<List<RetraceTerrain.Root>> readTerrain(RetraceTerrain source, List<byte[]> digests) {
        var ids = digests.stream().map(byte[]::clone).toList();
        return query(() -> history.readTerrain(source, ids));
    }

    CompletableFuture<List<byte[]>> read(List<byte[]> digests) {
        return readContent(digests).thenApply(items -> items.stream().map(Content::bytes).toList());
    }

    CompletableFuture<List<Content>> readContent(List<byte[]> digests) {
        var ids = digests.stream().map(byte[]::clone).toList();
        return query(() -> history.readContent(ids));
    }

    CompletableFuture<byte[]> read(byte[] digest) {
        return read(List.of(digest)).thenApply(List::getFirst);
    }

    CompletableFuture<Void> release(Set<UUID> recordings) {
        var owners = Set.copyOf(recordings);
        return submit(() -> {
            history.release(owners);
            return null;
        });
    }

    boolean permitted(Session session, Action action) {
        return !detached && current() && access.allows(session, action) && session.getSubscribedChannels().contains("player_tracking");
    }

    UUID authority() { return identity.serverId().value(); }

    RetraceHistory history() { return history; }

    long publication() { return published; }

    boolean canRepair(Cut cut, boolean inventory) {
        return enabled() && !changing && !detached && settings.includes(cut.dimension())
            && (inventory ? settings.containers() && settings.transfers() : settings.blocks());
    }

    boolean reserve(Set<Block> blocks, boolean preview) {
        if (reservedChanges + blocks.size() > RetraceRepairs.STEPS_PER_TICK || history.pressured() || writer.getQueue().remainingCapacity() <= 4) return false;
        if (!preview) {
            for (Block block : blocks) reserved.add(cell(block));
            reservedChanges += blocks.size();
        }
        return true;
    }

    boolean clean(Block block, long validated, Set<Cell> checked) {
        return clean(block, validated, checked, false);
    }

    boolean clean(Block block, long validated, Set<Cell> checked, boolean planned) {
        return clean(block, validated, checked, planned, false);
    }

    boolean clean(Block block, long validated, Set<Cell> checked, boolean planned, boolean custom) {
        Cell cell = cell(block);
        Seen seen = sampled.get(cell);
        if (missed || pending.containsKey(cell)) return false;
        if (seen == null) {
            if (!planned) return false;
            if (checked.add(cell)) {
                providers.refresh(context.getService(CustomContentService.class));
                if (nativeSections.read(block.getWorld(), cell.x(), cell.y(), cell.z(), null) == null) return false;
            }
            return custom || !providers.custom(block);
        }
        if (seen.tick > validated) return false;
        if (checked.add(cell) && (seen.catalog != providers.refresh(context.getService(CustomContentService.class))
                || seen.stamp == null || nativeSections.read(block.getWorld(), cell.x(), cell.y(), cell.z(), seen.stamp) != seen.stamp)) return false;
        if (custom) return true;
        if (providers.custom(block)) return false;
        int local = (block.getY() & 15) << 8 | (block.getZ() & 15) << 4 | block.getX() & 15;
        for (Provider mapping : seen.mappings) if (mapping.index() == local) return false;
        return true;
    }

    boolean reverse(Block block, Change change, UUID actor, UUID mutation, long validated) {
        return inventoryTick <= validated && !history.pressured() && writer.getQueue().remainingCapacity() > 4
                && containers.reverse(block, change.item(), change.after(), actor, mutation, mutation == null);
    }

    void repaired(Block block, RepairBlock before, String after, UUID actor, UUID mutation) {
        spread.replace(block);
        Cell cell = cell(block);
        int index = (block.getY() & 15) << 8 | (block.getZ() & 15) << 4 | block.getX() & 15;
        pending.computeIfAbsent(cell, key -> new ArrayList<>()).add(new Evidence(index, before.data(), after, actor, 10, mutation, 0, "", before.tile(), before.provider()));
    }

    void afterPublication(Runnable callback) { settlements.add(callback); }

    private boolean current() {
        return !closed && !failed && context.getService(ServerIdentityStore.class) == identity;
    }

    List<Action> actions(Session session) {
        if (!current()) return List.of();
        return SUPPORTED.stream().filter(action -> enabled() || switch (action) {
            case PREVIEW, EXECUTE, UNDO, REDO, REPAIR_TIMELINE, REPAIR_SELECTION, REPAIR_APPLY, REPAIR_FORCE_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_RESUME -> false;
            default -> true;
        }).filter(action -> access.allows(session, action)).toList();
    }

    private static final Map<World, Space> spaces = new IdentityHashMap<>();

    private void identify(World world, boolean reset) {
        try {
            Space next = RetraceWorlds.identify(world, directory, reset);
            spaces.put(world, next);
            switchWorld(next, true);
        } catch (IOException | RuntimeException error) {
            failed = true;
            Log.error("Retrace World Generation Unavailable", error);
        }
    }

    void loaded(World world) {
        if (enabled() && settings.includes(world.getName())) identify(world, false);
        else if (RetraceWorlds.known(world, directory)) {
            try {
                spaces.put(world, RetraceWorlds.identify(world, directory, false));
            } catch (IOException | RuntimeException error) {
                failed = true;
                Log.error("Retrace World Generation Unavailable", error);
            }
        }
    }

    void unloaded(World world) {
        Space removed = spaces.remove(world);
        if (removed != null && enabled() && settings.includes(world.getName())) switchWorld(removed, false);
    }

    private void switchWorld(Space space, boolean loaded) {
        containers.reset(space.name());
        spread.reset(space.name());
        sampled.keySet().removeIf(cell -> cell.space().name().equals(space.name()));
        recent.keySet().removeIf(cell -> cell.space().name().equals(space.name()));
        lighting.keySet().removeIf(cell -> cell.space().name().equals(space.name()));
        surfaces.keySet().removeIf(column -> column.space().name().equals(space.name()));
        admitted.keySet().removeIf(column -> column.space().name().equals(space.name()));
        surfaceBytes = surfaces.values().stream().mapToInt(surface -> surface.revision().estimatedBytes()).sum();
        long elapsed = Integer.toUnsignedLong(Bukkit.getCurrentTick() - started);
        changes.put(space.name(), new Transition(space, elapsed, loaded));
        publishWorlds();
    }

    private boolean publishWorlds() {
        if (changes.isEmpty()) return true;
        var transitions = List.copyOf(changes.values());
        try {
            writer.execute(() -> {
                for (Transition change : transitions) {
                    if (history != null) history.switchWorld(change.space, change.elapsed, change.loaded);
                }
            });
            changes.clear();
            return true;
        } catch (RejectedExecutionException full) {
            missed = true;
            return false;
        }
    }

    void reset(World world) {
        if (!Bukkit.isPrimaryThread() || !enabled()) throw new IllegalStateException("History Reset Requires The World Thread");
        identify(world, true);
        if (failed) throw new IllegalStateException("History Reset Failed");
    }

    static Space space(World world) {
        return spaces.computeIfAbsent(world, level -> {
            UUID id = level.getUID();
            String key = id + "/" + level.getName() + "/" + level.getMinHeight() + "/" + level.getMaxHeight();
            long incarnation = RetraceBlocks.Digest.of(key.getBytes(StandardCharsets.UTF_8)).a();
            return new Space(id, incarnation, level.getName(),
                new Bounds(-30000000, level.getMinHeight(), -30000000, 29999999, level.getMaxHeight() - 1, 29999999));
        });
    }

    void observe(Player player) {
        if (detached || !enabled() && (settings == null || !settings.replay().enabled())) return;
        UUID id = player.getUniqueId();
        String name = player.getName();
        long time = System.currentTimeMillis();
        submit(() -> {
            names.observe(id, name, time);
            return null;
        });
    }

    void cancel(Session session, String id) {
        var search = searches.remove(new SearchId(session, id));
        if (search != null) search.cancel();
    }

    void cancel(Session session) {
        searches.entrySet().removeIf(entry -> {
            if (entry.getKey().session != session) return false;
            entry.getValue().cancel();
            return true;
        });
    }

    void heartbeat(Session session, Consumer<String> progress) {
        for (var entry : List.copyOf(searches.entrySet())) {
            SearchId id = entry.getKey();
            if (id.session != session) continue;
            var search = entry.getValue();
            if (!permitted(session, search.current().action()) || search.containers() && !access.allows(session, "containers")) cancel(session, id.id);
            else progress.accept(id.id);
        }
    }

    void request(Session session, String id, String action, String encoded, String text, boolean jobs, PlayerRecordingStore recordings, Consumer<String> response) {
        if (detached) throw new RejectedExecutionException("History Unavailable");
        Action operation = Action.valueOf(action);
        List<Action> permitted = actions(session);
        List<Space> worlds = Bukkit.getWorlds().stream().map(RetraceRuntime::space).toList();
        boolean containers = access.allows(session, "containers");
        if (jobs && operation.search()) {
            if (encoded.length() > 16384) throw new IllegalArgumentException("Invalid History Search");
            Request request = Retrace.decodeRequest(encoded);
            if (request.action() != operation || text.length() > MAX_SEARCH_TEXT || !text.isBlank() && !(request.params() instanceof Filter))
                throw new IllegalArgumentException("Invalid History Search");
            if (!permitted.contains(operation)) {
                response.accept(Retrace.encode(refuse(request, Status.DENIED, "History Access Changed")));
                return;
            }
            SearchId key = new SearchId(session, id);
            if (history == null || searches.size() >= 48 || searches.containsKey(key)
                    || searches.keySet().stream().filter(k -> k.session == session).count() >= 12) {
                response.accept(Retrace.encode(refuse(request, Status.BUSY, "History Is Busy")));
                return;
            }
            var job = new RetraceSearch(reader, history, worlds, permitted, containers, request, names, text, reply ->
                deliver(session, request, data -> {
                    if (searches.get(key) != null && searches.get(key).original() == request) {
                        searches.remove(key);
                        response.accept(data);
                    }
                }, reply, containers));
            searches.put(key, job);
            try {
                reader.execute(job);
            } catch (RejectedExecutionException full) {
                searches.remove(key);
                response.accept(Retrace.encode(refuse(request, Status.BUSY, "History Is Busy")));
            }
            return;
        }
        var executor = operation.readOnly() ? reader : writer;
        if (executor == writer && writer.getQueue().remainingCapacity() <= 6) throw new RejectedExecutionException("History Queue Full");
        executor.execute(() -> {
            try {
                Request request = Retrace.decodeRequest(encoded);
                if (request.action() != operation) throw new IllegalArgumentException("Invalid Action");
                Reply reply;
                try {
                    if (!permitted.contains(operation)) reply = refuse(request, SUPPORTED.contains(operation) ? Status.DENIED : Status.UNSUPPORTED, "Action Unavailable");
                    else if (history == null || !current()) reply = refuse(request, Status.BUSY, "History Unavailable");
                    else if (operation.repairJob()) {
                        reply = repairs.jobs.request(session, request, worlds, containers, permitted.contains(Action.REPAIR_FORCE_APPLY));
                    } else if (operation == Action.PREVIEW || request.params() instanceof Repair) {
                        if (!history.valid(request.cut(), worlds)) reply = refuse(request, Status.STALE, "Unknown Committed Cut");
                        else {
                            Reply selection = operation == Action.PREVIEW ? history.read(request, worlds, permitted, containers) : null;
                            repairs.request(session, request, selection, containers, value -> deliver(session, request, response, value, containers));
                            return;
                        }
                    } else if (operation == Action.EXPORT || operation == Action.RESTORE || operation == Action.PIN
                            || operation == Action.GET_POLICY || operation == Action.POLICY || operation == Action.MARK) {
                        if (!history.valid(request.cut(), worlds)) reply = refuse(request, Status.STALE, "Unknown Committed Cut");
                        else {
                            context.scheduleIfEnabled(() -> {
                                if (!permitted(session, operation)) {
                                    response.accept(Retrace.encode(refuse(request, Status.DENIED, "Access Changed")));
                                    return;
                                }
                                recordings.submitTransfer(request, session.getSessionId(), () -> authorize(session, request),
                                    (value, error) -> deliver(session, request, response, error == null ? value : refuse(request, Status.FAILED, error), containers));
                            });
                            return;
                        }
                    } else reply = history.read(request, worlds, permitted, containers);
                } catch (IOException damaged) {
                    reply = refuse(request, Status.MISSING, "History Gap");
                } catch (IllegalArgumentException invalid) {
                    reply = refuse(request, Status.INVALID, "Invalid Request");
                }
                deliver(session, request, response, reply, containers);
            } catch (RuntimeException invalid) {
                if (!closed && !detached) context.scheduleIfEnabled(() -> response.accept(null));
            }
        });
    }

    private CompletableFuture<Boolean> authorize(Session session, Request request) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        if (detached || !current()) return CompletableFuture.completedFuture(false);
        try {
            if (!context.scheduleIfEnabled(() -> {
                World world = Bukkit.getWorld(request.cut().dimension());
                result.complete(permitted(session, request.action()) && authority().equals(request.cut().authority())
                    && world != null && space(world).id() == request.cut().incarnation());
            })) result.complete(false);
        } catch (RuntimeException unavailable) {
            result.complete(false);
        }
        return result;
    }

    private void deliver(Session session, Request request, Consumer<String> response, Reply reply, boolean containers) {
        if (closed || detached) return;
        String result = Retrace.encode(reply);
        context.scheduleIfEnabled(() -> {
            if (closed || detached) return;
            if (permitted(session, request.action()) && (!containers || access.allows(session, "containers"))) response.accept(result);
            else response.accept(Retrace.encode(refuse(request, Status.DENIED, "Access Changed")));
        });
    }

    private static Cell cell(Block block) {
        return new Cell(space(block.getWorld()), block.getX() >> 4, block.getY() >> 4, block.getZ() >> 4);
    }

    void surface(World world, int x, int z, TerrainRevision revision, boolean replay) {
        if (reconciling || !enabled() || !Bukkit.isPrimaryThread() || !settings.terrain() || !settings.includes(world.getName())) return;
        Column column = new Column(space(world), x, z);
        Surface previous = surfaces.get(column);
        if (previous != null && previous.revision() == revision && (replay || !previous.replay())) return;
        var accepted = admitted.get(column);
        if (previous == null && accepted != null && accepted.refersTo(revision)) return;
        int next = surfaceBytes + revision.estimatedBytes() - (previous == null ? 0 : previous.revision().estimatedBytes());
        if (previous == null && surfaces.size() >= 128 || next > 10 << 20) {
            missed = true;
            return;
        }
        surfaces.put(column, new Surface(revision, replay && (previous == null || previous.replay())));
        surfaceBytes = next;
    }

    private void admit(Column column, TerrainRevision revision) {
        var previous = admitted.get(column);
        if (previous != null && previous.refersTo(revision)) return;
        admitted.put(column, new WeakReference<>(revision));
        if (admitted.size() > 1024) admitted.pollFirstEntry();
    }

    void dirty(Block block) {
        if (!enabled() || reconciling || !settings.blocks() || !settings.includes(block.getWorld().getName())) return;
        Cell cell = cell(block);
        if (!sampled.containsKey(cell)) return;
        enqueue(cell);
    }

    private List<Evidence> enqueue(Cell cell) {
        if (pending.size() >= 256 && !pending.containsKey(cell)) {
            missed = true;
            return null;
        }
        return pending.computeIfAbsent(cell, key -> new ArrayList<>());
    }

    void changed(Block block, String before, String after, UUID actor, int cause, long group, String restriction) {
        changed(block, before, after, actor, cause, group, restriction, null);
    }

    private void changed(Block block, String before, String after, UUID actor, int cause, long group, String restriction, BlockState previous) {
        if (!settings.blocks() || !settings.includes(block.getWorld().getName())) return;
        List<Evidence> items = enqueue(cell(block));
        if (items == null || items.size() >= 256) {
            missed = true;
            return;
        }
        int index = (block.getY() & 15) << 8 | (block.getZ() & 15) << 4 | block.getX() & 15;
        String tile = previous == null ? "" : RepairBlock.capture(previous, settings.containers());
        var content = cause == 2 ? context.getService(CustomContentService.class) : null;
        String provider = content == null ? "" : content.historyBlock(block);
        items.add(new Evidence(index, before, after, actor, cause, null, group, restriction, tile, provider));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        UUID actor = event.getPlayer().getUniqueId();
        if (event instanceof BlockMultiPlaceEvent multiple) {
            var replaced = multiple.getReplacedBlockStates();
            if (replaced.size() > 64) {
                missed = true;
                return;
            }
            long group = UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE;
            for (var old : replaced) {
                Block block = old.getBlock();
                spread.replace(block);
                changed(block, old.getBlockData().getAsString(), block.getBlockData().getAsString(), actor, 1, group,
                        "", old);
            }
            return;
        }
        Block block = event.getBlockPlaced();
        BlockData before = event.getBlockReplacedState().getBlockData();
        if (!spread.placed(block, event.getPlayer(), before))
            changed(block, before.getAsString(), block.getBlockData().getAsString(), actor, 1, 0, "", event.getBlockReplacedState());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        Block block = event.getBlock();
        spread.replace(block);
        boolean drops = event.getExpToDrop() != 0 || event.isDropItems() && event.getPlayer().getGameMode() != GameMode.CREATIVE;
        if (!settings.blocks() || !settings.includes(block.getWorld().getName())) return;
        var data = block.getBlockData();
        var face = RepairBlock.partner(data);
        Block partner = null;
        if (face != null && block.getY() + face.getModY() >= block.getWorld().getMinHeight()
                && block.getY() + face.getModY() < block.getWorld().getMaxHeight()
                && block.getWorld().isChunkLoaded((block.getX() + face.getModX()) >> 4, (block.getZ() + face.getModZ()) >> 4)) {
            var other = block.getRelative(face);
            if (RepairBlock.pair(data, other.getBlockData())) partner = other;
        }
        long group = partner == null ? 0 : UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE;
        String restriction = drops ? "Drops Or Experience Are Not Accounted For" : "";
        broken(block, event.getPlayer().getUniqueId(), group, restriction);
        if (partner != null) {
            if (partner.getBlockData() instanceof Chest chest) {
                String original = chest.getAsString();
                chest.setType(Chest.Type.SINGLE);
                changed(partner, original, chest.getAsString(), event.getPlayer().getUniqueId(), 2, group, restriction, partner.getState());
            } else broken(partner, event.getPlayer().getUniqueId(), group, restriction);
        }
    }

    private void broken(Block block, UUID actor, long group, String restriction) {
        var data = block.getBlockData();
        String after = data instanceof Waterlogged water && water.isWaterlogged() ? "minecraft:water[level=0]" : "minecraft:air";
        changed(block, data.getAsString(), after, actor, 2, group, restriction, RepairBlock.tile(data) ? block.getState() : null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void signed(SignChangeEvent event) {
        if (settings.blocks() && settings.includes(event.getBlock().getWorld().getName())) enqueue(cell(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void opened(InventoryOpenEvent event) { lid(event.getInventory()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void closed(InventoryCloseEvent event) { lid(event.getInventory()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void power(BlockRedstoneEvent event) {
        if (event.getOldCurrent() != event.getNewCurrent()) dirty(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void level(CauldronLevelChangeEvent event) { dirty(event.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void fluid(FluidLevelChangeEvent event) {
        dirty(event.getBlock());
        spread.level(event.getBlock(), event.getNewData());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void emptied(PlayerBucketEmptyEvent event) { spread.empty(event); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void filled(PlayerBucketFillEvent event) { spread.fill(event.getBlock(), event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void flowed(BlockFromToEvent event) { spread.flow(event.getBlock(), event.getToBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void ignited(BlockIgniteEvent event) { spread.ignite(event); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void burned(BlockBurnEvent event) { spread.fire(event.getIgnitingBlock(), event.getBlock(), true); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void spread(BlockSpreadEvent event) {
        Material type = event.getNewState().getType();
        if (type == Material.FIRE || type == Material.SOUL_FIRE) spread.fire(event.getSource(), event.getBlock(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void faded(BlockFadeEvent event) { spread.fade(event.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void unload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        spread.unload(event.getWorld(), chunk.getX(), chunk.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moisture(MoistureChangeEvent event) { dirty(event.getBlock()); }

    private void lid(Inventory inventory) {
        var location = inventory.getLocation();
        if (location != null && location.isWorldLoaded() && location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4))
            dirty(location.getBlock());
    }

    private Cell internCell(Space space, int x, int y, int z) {
        int slot = ((int) space.id() * 31 ^ x * 73856093 ^ y * 19349663 ^ z * 83492791) & 511;
        Cell cached = cellCache[slot];
        if (cached != null && cached.x() == x && cached.y() == y && cached.z() == z && cached.space().equals(space)) return cached;
        cached = new Cell(space, x, y, z);
        cellCache[slot] = cached;
        return cached;
    }

    private Cell scan(LinkedHashSet<Cell> selected, Map<Cell, PaperSectionStamp.Stamp> scannedStamps) {
        Cell refresh = null;
        long oldest = Long.MAX_VALUE;
        scanPlayers.clear();
        scanPlayers.addAll(Bukkit.getOnlinePlayers());
        int scanned = 0;
        int playerCount = scanPlayers.size();
        int start = playerCount == 0 ? 0 : Math.floorMod(observer++, playerCount);
        Cell lastCenter = null;
        int lastNeighbor = 0;
        outer: for (int i = 0; i < playerCount; i++) {
            var player = scanPlayers.get((start + i) % playerCount);
            var location = player.getLocation(scanLocation);
            World world = player.getWorld();
            if (!settings.includes(world.getName())) continue;
            Space space = space(world);
            int minY = world.getMinHeight();
            int maxY = world.getMaxHeight();
            int minSection = minY >> 4;
            int baseX = location.getBlockX() >> 4;
            int baseZ = location.getBlockZ() >> 4;
            int base = location.getBlockY() >> 4;
            int local = location.getBlockY() & 15;
            int neighbor = local < 3 ? -1 : local > 12 ? 1 : 0;
            Cell center = internCell(space, baseX, base, baseZ);
            if (center.equals(lastCenter) && neighbor == lastNeighbor) continue;
            lastCenter = center;
            lastNeighbor = neighbor;
            boolean hasNeighbor = neighbor != 0 && (base + neighbor) * 16 >= minY && (base + neighbor) * 16 < maxY;
            boolean baseValid = base * 16 >= minY && base * 16 < maxY;
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (++scanned > 128) break outer;
                    int x = baseX + dx, z = baseZ + dz;
                    Object nmsChunk = null;
                    boolean checkedChunk = false;
                    if (baseValid) {
                        Cell cell = internCell(space, x, base, z);
                        Seen previous = sampled.get(cell);
                        if (previous == null || previous.scannedTick != tick) {
                            nmsChunk = nativeSections.chunk(world, x, z);
                            checkedChunk = true;
                            if (nmsChunk != null || !nativeSections.supported() && world.isChunkLoaded(x, z)) {
                                long age = scanAge(nmsChunk, base - minSection, cell, previous, selected, scannedStamps, -100 + dx * dx + dz * dz);
                                if (age < oldest) {
                                    oldest = age;
                                    refresh = cell;
                                }
                            }
                        }
                    }
                    if (hasNeighbor && Math.abs(dx) <= 1 && Math.abs(dz) <= 1) {
                        if (++scanned > 128) break outer;
                        int y = base + neighbor;
                        Cell cell = internCell(space, x, y, z);
                        Seen previous = sampled.get(cell);
                        if (previous == null || previous.scannedTick != tick) {
                            if (!checkedChunk) {
                                nmsChunk = nativeSections.chunk(world, x, z);
                                checkedChunk = true;
                            }
                            if (nmsChunk != null || !nativeSections.supported() && world.isChunkLoaded(x, z)) {
                                long age = scanAge(nmsChunk, y - minSection, cell, previous, selected, scannedStamps, -100 + dx * dx + dz * dz + 4);
                                if (age < oldest) {
                                    oldest = age;
                                    refresh = cell;
                                }
                            }
                        }
                    }
                }
            }
        }
        scanPlayers.clear();
        for (var it = recent.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            Cell cell = entry.getKey();
            Seen previous = sampled.get(cell);
            if (tick - entry.getValue() > RECENT_TICKS || previous == null || !nativeSections.supported()) {
                it.remove();
                continue;
            }
            if (previous.scannedTick == tick || selected.contains(cell)) continue;
            World world = Bukkit.getWorld(cell.space().name());
            Object chunk = world == null || !cell.space().equals(space(world)) ? null : nativeSections.chunk(world, cell.x(), cell.z());
            if (chunk == null) {
                it.remove();
                continue;
            }
            scanAge(chunk, cell.y() - (world.getMinHeight() >> 4), cell, previous, selected, scannedStamps, 0);
        }
        return refresh;
    }

    private long scanAge(Object nmsChunk, int sectionIndex, Cell cell, Seen previous, Set<Cell> selected,
                         Map<Cell, PaperSectionStamp.Stamp> stamps, int priority) {
        if (selected.contains(cell)) return Long.MAX_VALUE;
        if (previous == null) return priority;
        previous.scannedTick = tick;
        var current = nmsChunk != null ? nativeSections.readSection(nmsChunk, sectionIndex, previous.stamp) : null;
        if (current != null && previous.stamp != current) {
            stamps.put(cell, current);
            selected.add(cell);
            return Long.MAX_VALUE;
        }
        if (previous.catalog == catalog && tick - previous.tick < (current == null ? 5 : 100)) return Long.MAX_VALUE;
        stamps.put(cell, current);
        return previous.tick;
    }

    private record Selection(Cell cell, Chunk chunk, Seen previous, PaperSectionStamp.Stamp stamp, List<Evidence> evidence,
                             boolean changed, boolean checkLight) {}

    private Selection prepare(Cell cell, List<Evidence> evidence, PaperSectionStamp.Stamp scanned, ChunkModule chunks) {
        World world = Bukkit.getWorld(cell.space().name());
        if (world == null || !space(world).equals(cell.space()) || !world.isChunkLoaded(cell.x(), cell.z())
            || cell.y() * 16 < world.getMinHeight() || cell.y() * 16 >= world.getMaxHeight()) return null;
        Seen previous = sampled.get(cell);
        var stamp = scanned != null ? scanned : nativeSections.read(world, cell.x(), cell.y(), cell.z(), previous == null ? null : previous.stamp);
        boolean changed = previous == null || stamp == null || previous.stamp != stamp || !evidence.isEmpty();
        Long due = lighting.get(cell);
        boolean checkLight = due != null && due <= tick;
        if (checkLight) lighting.remove(cell);
        if (chunks != null && (changed || checkLight)) chunks.invalidateHistory(world, cell.x(), cell.z(), changed);
        return new Selection(cell, world.getChunkAt(cell.x(), cell.z()), previous, stamp, evidence, changed, checkLight);
    }

    private Capture capture(Selection selection, ChunkModule chunks) {
        Cell cell = selection.cell;
        Chunk chunk = selection.chunk;
        World world = chunk.getWorld();
        Seen previous = selection.previous;
        var stamp = selection.stamp;
        var evidence = selection.evidence;
        boolean changed = selection.changed, checkLight = selection.checkLight && !lighting.containsKey(cell);
        boolean refresh = changed || checkLight;
        var known = changed ? null : admitted.get(new Column(cell));
        TerrainRevision prior = known == null ? null : known.get();
        TerrainRevision surface;
        reconciling = true;
        try {
            surface = chunks == null ? null : refresh ? chunks.historyChunk(world, cell.x(), cell.y(), cell.z(), previous != null, prior)
                : chunks.nearChunk(world, cell.x(), cell.z());
        } finally {
            reconciling = false;
        }
        var snapshot = snapshots.detach(world, chunk, cell.y(), surface);
        if (snapshot == null) return null;
        List<Provider> mappings;
        List<Tile> tiles;
        try {
            mappings = providers.capture(world, cell, snapshot);
            tiles = RetraceTiles.capture(chunk, cell.y(), settings.containers());
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
        if (stamp != null && (previous != null && previous.stamp != stamp || !evidence.isEmpty())) {
            recent.putLast(cell, tick);
            if (recent.size() > RECENT_LIMIT) recent.pollFirstEntry();
        }
        if (previous != null && (stamp != previous.stamp || !evidence.isEmpty() || stamp == null && !checkLight)) {
            Long ready = tick + 3;
            for (Cell neighbor : sampled.keySet()) {
                if (neighbor.space().equals(cell.space()) && Math.abs(neighbor.x() - cell.x()) <= 1
                        && Math.abs(neighbor.z() - cell.z()) <= 1 && neighbor.y() <= cell.y() + 1)
                    lighting.put(neighbor, ready);
            }
        }
        boolean reuse = !changed && (snapshot.slice() != null ? previous.slice == snapshot.slice() : checkLight && tick - previous.verified < 100);
        sampled.put(cell, new Seen(tick, reuse ? previous.verified : tick, stamp, catalog, mappings, snapshot.slice(), tick));
        if (!refresh && prior == surface) surface = null;
        if (sampled.size() > 256) {
            Cell evicted = sampled.pollFirstEntry().getKey();
            lighting.remove(evicted);
            recent.remove(evicted);
        }
        return new Capture(cell, snapshot, surface, evidence, mappings, tiles, checkLight, reuse);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void tick(ServerTickEndEvent event) {
        captureTick(false);
    }

    private void captureTick(boolean last) {
        tick = Integer.toUnsignedLong(Bukkit.getCurrentTick() - started);
        try {
            spread.drain();
            if (enabled() && history != null && publishWorlds()) publishTick(last);
        } catch (RuntimeException failure) {
            missed = true;
            Log.error("History Sample Unavailable", failure);
        } finally {
            if (missed && !blind && history != null) {
                long elapsed = tick;
                try {
                    writer.execute(() -> history.blind(elapsed));
                    blind = true;
                } catch (RejectedExecutionException full) {
                    Log.warn("History Gap Delayed By Writer Pressure");
                }
            }
            advance();
        }
    }

    private void lose(Cell cell, List<Observation> lost) {
        sampled.remove(cell);
        recent.remove(cell);
        lighting.remove(cell);
        lost.add(new Observation(cell, null, null, List.of(), true));
    }

    private void publishTick(boolean last) {
        history.activity(!Bukkit.getOnlinePlayers().isEmpty(), writer.getQueue().size() > 2);
        if (!last && tick % 100 == 1 && writer.getQueue().remainingCapacity() > 2) {
            long bytes = settings.historyBytes();
            long seconds = settings.historySeconds();
            submit(() -> {
                history.maintain(bytes, seconds);
                return null;
            });
        }
        if (!last && (writer.getQueue().remainingCapacity() <= 4 || history.pressured()) && settlements.isEmpty()) {
            missed = true;
            return;
        }
        try {
            catalog = providers.refresh(context.getService(CustomContentService.class));
        } catch (RuntimeException | LinkageError failure) {
            missed = true;
            return;
        }
        var transfers = containers.drain();
        var unknown = containers.unsupported();
        if (!transfers.isEmpty()) inventoryTick = tick;
        missed |= containers.overflowed();
        var selected = scanSelected;
        selected.clear();
        selected.addAll(reserved);
        pending.forEach((cell, evidence) -> { if (!evidence.isEmpty()) selected.add(cell); });
        var scannedStamps = scanStamps;
        scannedStamps.clear();
        boolean scanning = !last && settings.blocks();
        Cell refresh = scanning ? scan(selected, scannedStamps) : null;
        selected.addAll(pending.keySet());
        int normal = CAPTURES_PER_TICK + reserved.size();
        int limit = normal + spare;
        int background = spare == 0 ? normal - 1 : normal;
        if (scanning && selected.size() < background) {
            for (var entry : lighting.entrySet()) {
                if (entry.getValue() <= tick) selected.add(entry.getKey());
                if (selected.size() >= background) break;
            }
            if (refresh != null && selected.size() < background) selected.add(refresh);
        }
        spare = Math.clamp(limit - selected.size(), 0, MAX_BURST - CAPTURES_PER_TICK);
        if (selected.isEmpty() && surfaces.isEmpty() && transfers.isEmpty() && unknown.isEmpty() && !missed && settlements.isEmpty()) {
            scannedStamps.clear();
            return;
        }
        var ready = List.copyOf(settlements);
        var lost = new ArrayList<Observation>();
        long elapsed = tick, now = System.currentTimeMillis();
        ChunkModule chunks = settings.terrain() && !selected.isEmpty() ? context.getService(ChunkModule.class) : null;
        var prepared = new ArrayList<Selection>(Math.min(limit, selected.size()));
        for (Cell cell : selected) {
            List<Evidence> evidence = pending.remove(cell);
            Selection selection = prepared.size() >= limit ? null
                : prepare(cell, evidence == null ? List.of() : List.copyOf(evidence), scannedStamps.get(cell), chunks);
            if (selection == null) lose(cell, lost);
            else prepared.add(selection);
        }
        var detached = new ArrayList<Capture>(prepared.size());
        for (Selection selection : prepared) {
            Capture capture = capture(selection, chunks);
            if (capture == null) lose(selection.cell, lost);
            else detached.add(capture);
        }
        selected.clear();
        scannedStamps.clear();
        for (Capture frame : detached) surfaces.remove(new Column(frame.cell));
        Map<Column, Surface> distant = surfaces.isEmpty() ? Map.of() : new LinkedHashMap<>(surfaces);
        surfaces.clear();
        surfaceBytes = 0;
        boolean gap = missed;
        missed = false;
        if (gap) {
            sampled.clear();
            recent.clear();
            spare = 0;
            lighting.clear();
            admitted.clear();
        }
        try {
            writer.execute(() -> {
                try {
                    if (failed) return;
                    var frames = new ArrayList<>(lost);
                    for (Capture frame : detached) {
                        try {
                            RetraceSection resident = history.resident(frame.cell);
                            var section = sample(frame, frame.reuse ? resident : null, resident);
                            frames.add(new Observation(frame.cell, section, frame.surface, frame.evidence, false, frame.checkLight,
                                index -> consistent(frame, section, index)));
                        } catch (RuntimeException invalid) {
                            frames.add(new Observation(frame.cell, null, null, List.of(), true));
                        }
                    }
                    history.publish(frames, distant, transfers, unknown, elapsed, now, gap);
                    published = elapsed;
                } catch (Exception failure) {
                    failed = true;
                    Log.error("Retrace Capture Stopped", failure);
                } finally {
                    ready.forEach(Runnable::run);
                }
            });
            distant.forEach((column, surface) -> admit(column, surface.revision()));
            for (Capture frame : detached) if (frame.surface != null) admit(new Column(frame.cell), frame.surface);
            blind = false;
            settlements.clear();
            reserved.clear();
            reservedChanges = 0;
        } catch (RejectedExecutionException full) {
            missed = true;
        }
    }

    private static boolean consistent(Capture frame, RetraceSection section, int index) {
        int x = index & 15, z = (index >> 4) & 15, y = frame.cell.y() * 16 + (index >> 8);
        var slice = frame.snapshot.slice();
        var captured = slice == null ? null : slice.state(index);
        BlockData state = captured == null ? frame.snapshot.section().getBlockData(x, y, z) : null;
        int emission = captured != null ? captured.emission() : state.getLightEmission();
        int block = section.blockLight(index), sky = section.skyLight(index);
        if (block < emission) return false;
        if (captured != null ? captured.collision() : state.isOccluding()) return block == emission && sky == 0;
        if (captured != null ? !captured.air() : !state.getMaterial().isAir()) return true;
        if (y < frame.cell.space().bounds().maxY()) {
            int above = frame.snapshot.skyAbove(x, y, z);
            if (sky < (above == 15 ? 15 : above - 1)) return false;
        }
        if (block == 0) return true;
        int adjacent = 0;
        if (x != 0) adjacent = Math.max(adjacent, section.blockLight(index - 1));
        if (x != 15) adjacent = Math.max(adjacent, section.blockLight(index + 1));
        if (z != 0) adjacent = Math.max(adjacent, section.blockLight(index - 16));
        if (z != 15) adjacent = Math.max(adjacent, section.blockLight(index + 16));
        if (index >= 256) adjacent = Math.max(adjacent, section.blockLight(index - 256));
        if (index < 3840) adjacent = Math.max(adjacent, section.blockLight(index + 256));
        return adjacent == block + 1;
    }

    private final int[] states = new int[4096], climate = new int[4096];
    private final byte[] emitted = new byte[4096], daylight = new byte[4096];

    private RetraceSection sampleTerrain(Capture frame, RetraceSection prior, RetraceSection resident) {
        if (prior != null) {
            if (prior.providers().equals(frame.mappings) && prior.tiles().equals(frame.tiles)) return prior;
            return prior.withAppearance(frame.mappings, frame.tiles);
        }
        var slice = frame.snapshot.slice();
        var palette = slice.palette();
        var blocks = new LinkedHashMap<String, Integer>();
        if (slice.bits() == 0) {
            blocks.put(palette[0].name(), 0);
            Arrays.fill(states, 0);
        } else {
            int[] ids = new int[palette.length];
            for (int i = 0; i < 4096; i++) {
                int id = slice.id(i);
                int mapped = ids[id];
                if (mapped == 0) {
                    mapped = 1 + blocks.computeIfAbsent(palette[id].name(), ignored -> blocks.size());
                    ids[id] = mapped;
                }
                states[i] = mapped - 1;
            }
        }
        var biomes = new LinkedHashMap<String, Integer>();
        String[] sectionBiomes = slice.biomes();
        if (sectionBiomes != null && sectionBiomes.length == 1) {
            biomes.put(sectionBiomes[0], 0);
            Arrays.fill(climate, 0);
        } else if (sectionBiomes != null && sectionBiomes.length == 64) {
            int[] biomeMap = new int[64];
            for (int b = 0; b < 64; b++) biomeMap[b] = biomes.computeIfAbsent(sectionBiomes[b], ignored -> biomes.size());
            for (int y = 0; y < 16; y++) {
                int by = (y >> 2) << 4;
                int yBase = y << 8;
                for (int z = 0; z < 16; z++) {
                    int bzy = by | ((z >> 2) << 2);
                    int zBase = yBase | (z << 4);
                    for (int x = 0; x < 16; x++) climate[zBase | x] = biomeMap[bzy | (x >> 2)];
                }
            }
        } else {
            for (int i = 0; i < 4096; i++) {
                int origin = i & 0xccc;
                if (origin == i) {
                    String biome = frame.snapshot.terrain().biome(i & 15, (frame.cell.y() << 4) + (i >> 8), (i >> 4) & 15);
                    climate[i] = biomes.computeIfAbsent(biome, ignored -> biomes.size());
                } else climate[i] = climate[origin];
            }
        }
        byte[] skyData = slice.sky(), blockData = slice.block();
        if (skyData.length == 1) {
            byte lo = (byte) (skyData[0] & 15), hi = (byte) ((skyData[0] & 255) >>> 4);
            if (lo == hi) Arrays.fill(daylight, lo);
            else for (int i = 0; i < 4096; i += 2) {
                daylight[i] = lo;
                daylight[i + 1] = hi;
            }
        } else {
            for (int i = 0, j = 0; i < 2048; i++, j += 2) {
                int pair = skyData[i] & 255;
                daylight[j] = (byte) (pair & 15);
                daylight[j + 1] = (byte) (pair >>> 4);
            }
        }
        if (blockData.length == 1) {
            byte lo = (byte) (blockData[0] & 15), hi = (byte) ((blockData[0] & 255) >>> 4);
            if (lo == hi) Arrays.fill(emitted, lo);
            else for (int i = 0; i < 4096; i += 2) {
                emitted[i] = lo;
                emitted[i + 1] = hi;
            }
        } else {
            for (int i = 0, j = 0; i < 2048; i++, j += 2) {
                int pair = blockData[i] & 255;
                emitted[j] = (byte) (pair & 15);
                emitted[j + 1] = (byte) (pair >>> 4);
            }
        }
        List<String> blockList = List.copyOf(blocks.keySet());
        List<String> biomeList = List.copyOf(biomes.keySet());
        if (resident != null && resident.matches(blockList, states, emitted, daylight, biomeList, climate, frame.mappings, frame.tiles)) {
            return resident;
        }
        return new RetraceSection(blockList, states, emitted, daylight, biomeList, climate, frame.mappings, frame.tiles);
    }

    private RetraceSection sample(Capture frame, RetraceSection prior, RetraceSection resident) {
        if (frame.snapshot.slice() != null) return sampleTerrain(frame, prior, resident);
        ChunkSnapshot snapshot = frame.snapshot.section();
        int base = frame.cell.y() * 16;
        var biomes = new LinkedHashMap<String, Integer>();
        boolean same = prior != null && prior.providers().equals(frame.mappings) && prior.tiles().equals(frame.tiles);
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, z = i >> 4 & 15, y = base + (i >> 8);
            int origin = i & 0xccc;
            if (origin == i) {
                String biome = snapshot.getBiome(x, y, z).getKey().toString();
                climate[i] = biomes.computeIfAbsent(biome, ignored -> biomes.size());
                same = same && biome.equals(prior.biome(i));
            } else climate[i] = climate[origin];
            emitted[i] = (byte) snapshot.getBlockEmittedLight(x, y, z);
            daylight[i] = (byte) snapshot.getBlockSkyLight(x, y, z);
            same = same && emitted[i] == prior.blockLight(i) && daylight[i] == prior.skyLight(i);
        }
        if (same) return prior;
        if (prior != null) return new RetraceSection(prior.blocks(), prior.states(), emitted, daylight,
            List.copyOf(biomes.keySet()), climate, frame.mappings, frame.tiles);
        var blocks = new LinkedHashMap<String, Integer>();
        var variants = new HashMap<BlockData, Integer>();
        int air = -1;
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, z = i >> 4 & 15, y = base + (i >> 8);
            if (snapshot.getBlockType(x, y, z) == Material.AIR) {
                if (air < 0) air = blocks.computeIfAbsent("minecraft:air", ignored -> blocks.size());
                states[i] = air;
                continue;
            }
            BlockData data = snapshot.getBlockData(x, y, z);
            Integer index = variants.get(data);
            if (index == null) {
                index = blocks.computeIfAbsent(data.getAsString(), ignored -> blocks.size());
                variants.put(data, index);
            }
            states[i] = index;
        }
        return new RetraceSection(List.copyOf(blocks.keySet()), states, emitted, daylight,
            List.copyOf(biomes.keySet()), climate, frame.mappings, frame.tiles);
    }

    void detach() {
        archive = enabled();
        if (archive) captureTick(true);
        searches.values().forEach(RetraceSearch::cancel);
        searches.clear();
        detached = true;
        advance();
        spread.reset();
        spaces.clear();
        Arrays.fill(cellCache, null);
        scanStamps.clear();
        scanSelected.clear();
        scanPlayers.clear();
        HandlerList.unregisterAll(this);
        HandlerList.unregisterAll(containers);
    }

    @Override public void close() {
        closed = true;
        reader.shutdown();
        writer.shutdown();
        boolean interrupted = false;
        try {
            while (!reader.isTerminated() || !writer.isTerminated()) {
                try {
                    if (!reader.awaitTermination(10, TimeUnit.SECONDS)) Log.warn("History Reader Is Still Draining");
                    if (!writer.awaitTermination(10, TimeUnit.SECONDS)) Log.warn("History Writer Is Still Draining");
                } catch (InterruptedException stopped) {
                    interrupted = true;
                }
            }
            if (history != null) history.close();
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Close Retrace History", failure);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
