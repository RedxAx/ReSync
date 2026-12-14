package restudio.resync.runtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.github.retrooper.packetevents.PacketEventsAPI;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import restudio.resync.Log;
import restudio.resync.api.Hologram;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceListener;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceSnapshot;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceSnapshotValue;
import restudio.resync.customization.ReSyncJsonResourceStorage;
import restudio.resync.diagnostics.BoundedDiagnosticDeduplicator;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.hologram.HologramObjectEdit;
import restudio.resync.hologram.HologramPages;
import restudio.resync.hologram.HologramDefinition.TextAnimation;
import restudio.resync.network.paper.PaperPlayerDataMutationAdmission;
import restudio.resync.resources.JsonAssetStore.AssetStamp;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.protocol.ReSyncProtocolContract;
import restudio.resync.text.ReTextService.ReTextKind;
import restudio.resync.text.ReTextService.ReTextResource;
import restudio.resync.text.ReTextService.ReTextTemplate;
import restudio.resync.text.ReTextService;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class HologramService implements Hologram, Listener {
    private static final int MAX_ATTACHMENTS = 4096;
    private static final int MAX_TEXT = 65536;
    private static final Pattern ANIMATION = Pattern.compile("%resync_animation[:_]([^%]+)%", Pattern.CASE_INSENSITIVE);
    private static final Pattern RESOURCE = Pattern.compile("%resync_text[:_]([^%]+)%", Pattern.CASE_INSENSITIVE);
    private static final Pattern TEXT_REFERENCE = Pattern.compile("%resync_(?:animation|text)[:_][^%]+%", Pattern.CASE_INSENSITIVE);
    private static final Pattern TARGET_TOKEN = Pattern.compile("\\{(entity_name|entity_uuid|player_name|health|max_health)\\}");
    private final JavaPlugin plugin;
    private final ReSyncJsonResourceStorage storage;
    private final ReTextService text;
    private final CustomContentService items;
    private final RuntimeActionDispatcher dispatcher;
    private final HologramMounts mounts;
    private CustomContentService.ItemRevision itemRevision;
    private final Map<String, ItemStack> itemStacks = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, PreviewBatch> textPreviews = new LinkedHashMap<>(16, 0.75f, true);
    private final Executor io;
    private final NamespacedKey assignmentKey;
    private final PaperPlayerDataMutationAdmission playerData = PaperPlayerDataMutationAdmission.shared();
    private final Map<UUID, PlayerChoice> players = new LinkedHashMap<>();
    private final Map<UUID, Binding> bindings = new LinkedHashMap<>();
    private final Map<PlacementKey, Set<UUID>> placementIds = new HashMap<>();
    private int viewerSlots;
    private final Map<UUID, Entity> removals = new HashMap<>();
    private final Map<UUID, UUID> removalOwners = new HashMap<>();
    private final Map<UUID, Binding> projections = new HashMap<>();
    private final AtomicReference<Catalog> catalog = new AtomicReference<>();
    private final AtomicLong changes = new AtomicLong();
    private final AtomicBoolean captureQueued = new AtomicBoolean();
    private final BoundedDiagnosticDeduplicator reportedFailures = new BoundedDiagnosticDeduplicator(64);
    private final ResourceListener listener;
    private volatile boolean running;
    private long tick;
    private BukkitTask task;
    private Catalog selectedCatalog;
    private Catalog placedCatalog;
    private int placementCursor;

    public HologramService(JavaPlugin plugin, ReSyncJsonResourceStorage storage, ReTextService text, Executor io, CustomContentService items, RuntimeActionDispatcher dispatcher, PacketEventsAPI<?> packets) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.text = Objects.requireNonNull(text, "text");
        this.io = Objects.requireNonNull(io, "io");
        this.items = Objects.requireNonNull(items, "items");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.mounts = new HologramMounts(plugin, packets);
        this.assignmentKey = new NamespacedKey(plugin, "nametag_assignment");
        listener = (type, id, value, deleted) -> {
            if (HologramDefinition.TYPE.equals(type) || ReSyncResourceCatalog.TEXT_TEMPLATE.equals(type)) {
                changes.incrementAndGet();
                requestCapture();
            }
        };
    }

    public void start() {
        requireMainThread();
        if (running) {
            return;
        }
        running = true;
        removeDisplays();
        changes.incrementAndGet();
        storage.addListener(listener);
        try {
            mounts.start();
            for (Player player : Bukkit.getOnlinePlayers()) {
                remember(player);
            }
            task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
            requestCapture();
        } catch (RuntimeException exception) {
            shutdown();
            throw exception;
        }
    }

    public void shutdown() {
        requireMainThread();
        running = false;
        changes.incrementAndGet();
        catalog.set(null);
        storage.removeListener(listener);
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (Binding binding : List.copyOf(bindings.values())) {
            hide(binding);
        }
        try {
            mounts.shutdown();
        } catch (RuntimeException exception) {
            report("stop hologram mounts", exception);
        }
        bindings.clear();
        placementIds.clear();
        players.clear();
        selectedCatalog = null;
        placedCatalog = null;
        placementCursor = 0;
        itemRevision = null;
        itemStacks.clear();
        textPreviews.clear();
        projections.clear();
        removeDisplays();
        HandlerList.unregisterAll(this);
        if (!removals.isEmpty()) {
            throw new IllegalStateException("The server rejected removal of " + removals.size() + " hologram entities");
        }
    }

    @Override
    public Result attach(Entity entity, String definitionId) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        }
        if (entity == null || entity instanceof Display || !entity.isValid() || entity.isDead()) {
            return failure(false, Failure.INVALID_TARGET, "A live non-display entity is required");
        }
        if (!running) {
            return failure(false, Failure.STOPPED, "Hologram runtime is stopped");
        }
        if (definitionId == null || definitionId.isBlank()) {
            return failure(false, Failure.INVALID_REFERENCE, "A hologram definition ID is required");
        }
        if (!bindings.containsKey(entity.getUniqueId()) && bindings.size() >= MAX_ATTACHMENTS) {
            return failure(false, Failure.LIMIT_REACHED, "The server hologram attachment limit is reached");
        }
        if (entity instanceof Player player) {
            Catalog current = currentCatalog();
            if (current != null) {
                Definition definition = current.definitions.get(definitionId.trim());
                if (definition == null || definition.value == null) {
                    return failure(false, definition == null ? Failure.DEFINITION_MISSING : Failure.DEFINITION_INVALID,
                        definition == null ? "Hologram definition " + definitionId + " does not exist" : definition.error);
                }
            }
            Result saved = saveChoice(player, definitionId.trim());
            if (!saved.successful()) {
                return saved;
            }
        }
        Binding existing = bindings.get(entity.getUniqueId());
        if (existing != null && existing.target instanceof EntityTarget target && target.entity == entity) {
            return attach(target, definitionId);
        }
        if (existing != null) {
            release(entity.getUniqueId());
        }
        return attach(new EntityTarget(entity), definitionId);
    }

    @Override
    public Result attach(Target target, String definitionId) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        }
        if (!running) {
            return failure(false, Failure.STOPPED, "Hologram runtime is stopped");
        }
        if (definitionId == null || definitionId.isBlank()) {
            return failure(false, Failure.INVALID_REFERENCE, "A hologram definition ID is required");
        }
        if (target == null || target.id() == null || !(target instanceof WorldTarget) && target.entityId() < 0) {
            return failure(false, Failure.INVALID_TARGET, "A stable target UUID and client entity ID are required");
        }
        UUID id = target.id();
        String reference = definitionId.trim();
        Binding existing = bindings.get(id);
        if (existing != null && existing.savedPlacement && !(target instanceof WorldTarget)) {
            return failure(false, Failure.INVALID_TARGET, "This target ID belongs to a saved world hologram");
        }
        if (existing != null && existing.target == target && existing.definitionId.equals(reference)) {
            update(existing, currentCatalog(), false);
            return failure(bindings.get(id) == existing, existing.failure, existing.detail);
        }
        if (!bindings.containsKey(id) && bindings.size() >= MAX_ATTACHMENTS) {
            return failure(false, Failure.LIMIT_REACHED, "The server hologram attachment limit is reached");
        }
        Binding previous = bindings.remove(id);
        if (previous != null) {
            unindexPlacement(previous);
            hide(previous);
        }
        Binding binding = new Binding(id, target, reference);
        if (previous != null && previous.definitionId.equals(reference)) {
            binding.pages = previous.pages;
            binding.pageDefinition = previous.pageDefinition;
            binding.pageStartedAt = previous.pageStartedAt;
        }
        bindings.put(id, binding);
        indexPlacement(binding);
        update(binding, currentCatalog(), true);
        return failure(bindings.get(id) == binding, binding.failure, binding.detail);
    }

    @Override
    public Result place(UUID instanceId, Location location, String definitionId) {
        if (!Bukkit.isPrimaryThread()) return failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        if (!running) return failure(false, Failure.STOPPED, "Hologram runtime is stopped");
        if (instanceId == null || location == null || location.getWorld() == null || !Double.isFinite(location.getX())
            || !Double.isFinite(location.getY()) || !Double.isFinite(location.getZ()) || !Float.isFinite(location.getYaw()) || !Float.isFinite(location.getPitch())) {
            return failure(false, Failure.INVALID_TARGET, "A stable instance ID and finite world location are required");
        }
        if (Bukkit.getEntity(instanceId) != null || bindings.containsKey(instanceId) && !(bindings.get(instanceId).target instanceof WorldTarget)) {
            return failure(false, Failure.INVALID_TARGET, "This instance ID is already used by an entity");
        }
        Binding existing = bindings.get(instanceId);
        if (existing != null && existing.savedPlacement) {
            return failure(false, Failure.PERSISTENCE_FAILED, "Saved placements must be moved through their hologram definition");
        }
        return attach(new WorldTarget(instanceId, location.getWorld().getName(), location.clone()), definitionId);
    }

    @Override
    public PlacementResult togglePlacement(UUID instanceId, Location location, String definitionId) {
        if (!Bukkit.isPrimaryThread()) return new PlacementResult(instanceId,
            failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread"));
        if (!running) return new PlacementResult(instanceId, failure(false, Failure.STOPPED, "Hologram runtime is stopped"));
        if (location == null || location.getWorld() == null || !Double.isFinite(location.getX()) || !Double.isFinite(location.getY())
            || !Double.isFinite(location.getZ()) || !Float.isFinite(location.getYaw()) || !Float.isFinite(location.getPitch())) {
            return new PlacementResult(instanceId, failure(false, Failure.INVALID_TARGET, "A finite world location is required"));
        }
        if (definitionId == null || definitionId.isBlank()) {
            return new PlacementResult(instanceId, failure(false, Failure.INVALID_REFERENCE, "A hologram definition is required"));
        }
        String reference = definitionId.trim();
        UUID id = instanceId;
        if (id == null) {
            PlacementKey key = PlacementKey.from(reference, location.getWorld().getName(), location);
            Set<UUID> matches = placementIds.getOrDefault(key, Set.of());
            if (matches.size() > 1) return new PlacementResult(null, failure(false, Failure.AMBIGUOUS_TARGET,
                "Several holograms use this definition at this location. Connect a Hologram ID to choose one"));
            id = matches.isEmpty() ? UUID.randomUUID() : matches.iterator().next();
        }
        Binding existing = bindings.get(id);
        Result result = existing != null && existing.target instanceof WorldTarget && existing.definitionId.equals(reference)
            ? detach(id) : place(id, location, reference);
        return new PlacementResult(id, result);
    }

    private void indexPlacement(Binding binding) {
        if (binding.target instanceof WorldTarget target) {
            placementIds.computeIfAbsent(PlacementKey.from(binding.definitionId, target.world, target.fixed), ignored -> new HashSet<>())
                .add(binding.id);
        }
    }

    private void unindexPlacement(Binding binding) {
        if (!(binding.target instanceof WorldTarget target)) return;
        PlacementKey key = PlacementKey.from(binding.definitionId, target.world, target.fixed);
        Set<UUID> ids = placementIds.get(key);
        if (ids == null) return;
        ids.remove(binding.id);
        if (ids.isEmpty()) placementIds.remove(key);
    }

    @Override
    public List<WorldPlacement> placements() {
        requireMainThread();
        Catalog current = currentCatalog();
        Map<UUID, WorldPlacement> result = new LinkedHashMap<>();
        if (current != null) for (Saved saved : current.placements) {
            Location location = saved.target.fixed;
            result.put(saved.target.id(), new WorldPlacement(saved.target.id(), saved.definitionId, saved.placementId, saved.target.world,
                location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch(), true));
        }
        for (Binding binding : bindings.values()) if (binding.target instanceof WorldTarget target && !result.containsKey(binding.id)) {
            Location location = target.fixed;
            String placement = "";
            if (binding.savedPlacement && binding.definition != null) {
                for (Saved saved : binding.definition.placements) if (saved.target.id().equals(binding.id)) { placement = saved.placementId; break; }
            }
            result.put(binding.id, new WorldPlacement(binding.id, binding.definitionId, placement, target.world,
                location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch(), binding.savedPlacement));
        }
        return List.copyOf(result.values());
    }

    private void selectPlacements(Catalog current) {
        if (placedCatalog != current) {
            placedCatalog = current;
            placementCursor = 0;
            for (Binding binding : List.copyOf(bindings.values())) {
                if (binding.savedPlacement && !current.placementIds.contains(binding.id)) release(binding.id);
            }
        }
        int budget = 8;
        while (placementCursor < current.placements.size() && budget-- > 0) {
            Saved saved = current.placements.get(placementCursor);
            WorldTarget target = saved.target;
            Binding existing = bindings.get(target.id());
            if (existing == null && bindings.size() >= MAX_ATTACHMENTS) return;
            placementCursor++;
            if (existing != null && !(existing.target instanceof WorldTarget)) continue;
            if (existing == null || !existing.target.equals(target)) attach(target, saved.definitionId);
            Binding binding = bindings.get(target.id());
            if (binding != null && binding.target instanceof WorldTarget) binding.savedPlacement = true;
        }
    }

    @Override
    public Result detach(UUID targetId) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        }
        Player player = targetId == null ? null : Bukkit.getPlayer(targetId);
        if (player != null) {
            if (!running) {
                return failure(false, Failure.STOPPED, "Hologram runtime is stopped");
            }
            Result saved = saveChoice(player, "");
            if (!saved.successful()) {
                return saved;
            }
            release(targetId);
            return failure(false, Failure.NONE, "");
        }
        Binding binding = bindings.get(targetId);
        if (binding != null && binding.savedPlacement) {
            return failure(false, Failure.PERSISTENCE_FAILED, "Saved placements must be removed through their hologram definition");
        }
        return release(targetId);
    }

    private Result release(UUID targetId) {
        Binding binding = bindings.remove(targetId);
        if (binding == null) {
            return failure(false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        }
        unindexPlacement(binding);
        hide(binding);
        return failure(false, Failure.NONE, "");
    }

    @Override
    public Result automatic(Player player) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        }
        if (!running) {
            return failure(false, Failure.STOPPED, "Hologram runtime is stopped");
        }
        if (player == null || !player.isOnline()) {
            return failure(false, Failure.INVALID_TARGET, "An online player is required");
        }
        Result saved = saveChoice(player, null);
        if (!saved.successful()) {
            return saved;
        }
        Catalog current = currentCatalog();
        if (current == null) {
            release(player.getUniqueId());
            return failure(false, Failure.NONE, "Automatic selection is saved. Hologram definitions are refreshing");
        }
        Result selected = select(players.get(player.getUniqueId()), current);
        return selected.successful() ? selected
            : failure(selected.attached(), Failure.NONE, "Automatic selection is saved. " + selected.detail());
    }

    private Result saveChoice(Player player, String definitionId) {
        try {
            String stored = player.getPersistentDataContainer().get(assignmentKey, PersistentDataType.STRING);
            if (!Objects.equals(stored, definitionId)) {
                playerData.mutatePlayer("nametag-assignment:" + player.getUniqueId(), player, () -> {
                    if (definitionId == null) {
                        player.getPersistentDataContainer().remove(assignmentKey);
                    } else {
                        player.getPersistentDataContainer().set(assignmentKey, PersistentDataType.STRING, definitionId);
                    }
                });
            }
            players.put(player.getUniqueId(), new PlayerChoice(player, definitionId));
            return failure(false, Failure.NONE, "");
        } catch (RuntimeException exception) {
            return failure(false, Failure.PERSISTENCE_FAILED, "The player nametag assignment could not be saved: " + detail(exception));
        }
    }

    private void remember(Player player) {
        try {
            if (player.getPersistentDataContainer().has(assignmentKey)
                && !player.getPersistentDataContainer().has(assignmentKey, PersistentDataType.STRING)) {
                throw new IllegalStateException("The saved player nametag assignment must be text");
            }
            String saved = player.getPersistentDataContainer().get(assignmentKey, PersistentDataType.STRING);
            players.put(player.getUniqueId(), new PlayerChoice(player, saved));
        } catch (RuntimeException exception) {
            players.put(player.getUniqueId(), new PlayerChoice(player, ""));
            report("load player nametag assignment", exception);
        }
    }

    private Result select(PlayerChoice choice, Catalog current) {
        Player player = choice.player;
        if (!player.isOnline() || player.isDead()) {
            release(player.getUniqueId());
            return failure(false, Failure.TARGET_UNAVAILABLE, "The player is not alive and online");
        }
        String selected = choice.definitionId;
        if (selected == null) {
            selected = current.automatic.stream().map(Definition::value)
                .filter(definition -> player.hasPermission(definition.permission())).map(HologramDefinition::id).findFirst().orElse("");
        }
        if (selected.isEmpty()) {
            release(player.getUniqueId());
            return failure(false, Failure.NONE, "");
        }
        Binding existing = bindings.get(player.getUniqueId());
        EntityTarget target = existing != null && existing.target instanceof EntityTarget value && value.entity == player
            ? value : new EntityTarget(player);
        return attach(target, selected);
    }

    @Override
    public Optional<Attachment> query(UUID targetId) {
        requireMainThread();
        Binding binding = bindings.get(targetId);
        if (binding == null) {
            return Optional.empty();
        }
        update(binding, currentCatalog(), false);
        if (bindings.get(targetId) != binding) {
            return Optional.empty();
        }
        boolean visible = binding.display != null && (!(binding.target instanceof WorldTarget) || binding.views.values().stream().anyMatch(view -> view.scene != null));
        return Optional.of(new Attachment(binding.id, binding.definitionId, visible, visible && binding.target.hidesName(), binding.failure, binding.detail));
    }

    @Override
    public Result switchPage(UUID targetId, String pageId) {
        return changePage(targetId, pages -> pages.switchTo(pageId, pageTick(targetId)));
    }

    @Override
    public Result stepPage(UUID targetId, int direction) {
        return changePage(targetId, pages -> {
            if (direction == 1) pages.next(pageTick(targetId));
            else if (direction == -1) pages.previous(pageTick(targetId));
            else throw new IllegalArgumentException("Page direction must be next or previous");
        });
    }

    @Override
    public Result pagePlayback(UUID targetId, boolean automatic) {
        return changePage(targetId, pages -> pages.automatic(automatic, pageTick(targetId)));
    }

    private long pageTick(UUID targetId) {
        return tick - bindings.get(targetId).pageStartedAt;
    }

    private Result changePage(UUID targetId, Consumer<HologramPages> change) {
        if (!Bukkit.isPrimaryThread()) return failure(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        if (!running) return failure(false, Failure.STOPPED, "Hologram runtime is stopped");
        Binding binding = bindings.get(targetId);
        if (binding == null) return failure(false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        Catalog current = currentCatalog();
        if (current == null) return failure(true, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
        update(binding, current, false);
        if (bindings.get(targetId) != binding) return failure(false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        if (binding.pages == null || binding.pageDefinition != current.definitions.get(binding.definitionId)) {
            return failure(true, binding.failure, binding.detail);
        }
        try {
            change.accept(binding.pages);
            update(binding, current, true);
            return failure(true, Failure.NONE, "");
        } catch (IllegalArgumentException exception) {
            return failure(true, Failure.INVALID_REFERENCE, detail(exception));
        }
    }

    @Override
    public Optional<PageState> pageState(UUID targetId) {
        requireMainThread();
        if (!running) return Optional.empty();
        Binding binding = bindings.get(targetId);
        Catalog current = currentCatalog();
        if (binding == null || current == null) return Optional.empty();
        if (binding.pageDefinition != current.definitions.get(binding.definitionId)) update(binding, current, false);
        if (bindings.get(targetId) != binding || binding.pages == null || binding.pageDefinition != current.definitions.get(binding.definitionId)) return Optional.empty();
        HologramPages pages = binding.pages;
        pages.update(tick - binding.pageStartedAt);
        return Optional.of(new PageState(pages.pageId(), pages.targetPageId(), pages.automatic(), pages.transitioning(), pages.progress()));
    }

    @Override
    public ObjectResult object(UUID targetId, String sectionId, String lineId) {
        if (!Bukkit.isPrimaryThread()) return new ObjectResult(Map.of(), false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        if (!running) return new ObjectResult(Map.of(), false, Failure.STOPPED, "Hologram runtime is stopped");
        Binding binding = bindings.get(targetId);
        if (binding == null) return new ObjectResult(Map.of(), false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        Catalog current = currentCatalog();
        if (current == null) return new ObjectResult(Map.of(), false, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
        Definition prepared = effective(binding, current);
        if (prepared == null || prepared.value == null) return new ObjectResult(Map.of(), false,
            prepared == null ? Failure.DEFINITION_MISSING : Failure.DEFINITION_INVALID, prepared == null ? "Hologram definition does not exist" : prepared.error);
        String key = objectKey(sectionId, lineId);
        ObjectResult cached = binding.objects.get(key);
        if (cached != null) return cached;
        try {
            Map<String, Object> value = new LinkedHashMap<>(HologramObjectEdit.object(prepared.value, sectionId, lineId));
            value.put("visible", !binding.hidden.contains(sectionId + '/') && !binding.hidden.contains(key));
            ObjectResult result = new ObjectResult(ResourcePayloadCodecs.json().normalize(value), binding.edited != null || !binding.hidden.isEmpty(), Failure.NONE, "");
            binding.objects.put(key, result);
            return result;
        } catch (IllegalArgumentException exception) {
            return new ObjectResult(Map.of(), false, Failure.INVALID_REFERENCE, detail(exception));
        }
    }

    @Override
    public EditResult editObject(UUID targetId, String sectionId, String lineId, Map<String, Object> changes) {
        if (!Bukkit.isPrimaryThread()) return new EditResult(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        if (!running) return new EditResult(false, Failure.STOPPED, "Hologram runtime is stopped");
        Binding binding = bindings.get(targetId);
        if (binding == null) return new EditResult(false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        Catalog current = currentCatalog();
        if (current == null) return new EditResult(false, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
        Definition previous = effective(binding, current);
        if (previous == null || previous.value == null) return new EditResult(false, previous == null ? Failure.DEFINITION_MISSING : Failure.DEFINITION_INVALID,
            previous == null ? "Hologram definition does not exist" : previous.error);
        long version = binding.editVersion;
        boolean applied = false;
        try {
            HologramObjectEdit.Result result = HologramObjectEdit.apply(previous.value, sectionId, lineId, changes);
            if (itemRevision == null && result.definition().sections().stream().flatMap(section -> section.lines().stream())
                .anyMatch(line -> line.projection().startsWith("item_"))) return new EditResult(false, Failure.RESOURCES_PENDING, "Hologram item definitions are refreshing");
            validateContents(previous.value, result.definition());
            Set<String> hidden = new HashSet<>(binding.hidden);
            if (result.visible() != null) {
                if (result.visible()) hidden.remove(objectKey(sectionId, lineId));
                else hidden.add(objectKey(sectionId, lineId));
            }
            Definition edited = result.definition() == previous.value ? previous : prepareEdit(binding.source, result.definition());
            if (bindings.get(targetId) != binding || current != currentCatalog() || version != binding.editVersion) {
                return new EditResult(false, Failure.RESOURCES_PENDING, "The hologram changed while editing");
            }
            applied = edited != previous || !hidden.equals(binding.hidden);
            if (!applied) return editResult(binding, false);
            binding.edited = edited.value.equals(binding.source.value) ? null : edited;
            binding.hidden = Set.copyOf(hidden);
            binding.advanceEdit();
            update(binding, current, true);
            return editResult(binding, applied);
        } catch (IllegalArgumentException | NullPointerException exception) {
            boolean retained = applied && bindings.get(targetId) == binding;
            return new EditResult(retained, retained ? Failure.RENDER_FAILED : Failure.DEFINITION_INVALID, detail(exception));
        } catch (RuntimeException exception) {
            return new EditResult(applied && bindings.get(targetId) == binding, Failure.RENDER_FAILED, detail(exception));
        }
    }

    @Override
    public EditResult resetEdits(UUID targetId) {
        if (!Bukkit.isPrimaryThread()) return new EditResult(false, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        if (!running) return new EditResult(false, Failure.STOPPED, "Hologram runtime is stopped");
        Binding binding = bindings.get(targetId);
        if (binding == null) return new EditResult(false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        Catalog current = currentCatalog();
        if (current == null) return new EditResult(false, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
        effective(binding, current);
        boolean applied = binding.edited != null || !binding.hidden.isEmpty();
        if (!applied) return editResult(binding, false);
        binding.edited = null;
        binding.hidden = Set.of();
        if (applied) binding.advanceEdit();
        update(binding, current, true);
        return editResult(binding, applied);
    }

    private EditResult editResult(Binding binding, boolean applied) {
        if (bindings.get(binding.id) != binding) return new EditResult(false, Failure.NOT_ATTACHED, "The target has no hologram attachment");
        return new EditResult(applied, binding.failure, binding.failure == Failure.NONE ? "" : (applied ? "Runtime changes are retained. " : "") + binding.detail);
    }

    private static String objectKey(String sectionId, String lineId) {
        return sectionId + '/' + (lineId == null || lineId.isBlank() ? "" : lineId);
    }

    private Definition effective(Binding binding, Catalog current) {
        Definition source = current.definitions.get(binding.definitionId);
        if (binding.source != source) {
            binding.source = source;
            binding.edited = null;
            binding.hidden = Set.of();
            binding.startedAt = tick;
            binding.advanceEdit();
        }
        return binding.edited == null ? source : binding.edited;
    }

    private Definition prepareEdit(Definition source, HologramDefinition value) {
        Map<String, TextAnimation> animations = new HashMap<>();
        for (var section : value.sections()) for (var line : section.lines()) {
            if (line.textAnimation().active() && (line.projection().equals("text_display") || line.projection().equals("entity_name"))) {
                animations.put(section.id() + '/' + line.id(), line.textAnimation());
            }
        }
        return new Definition(source.stamp, value, source.placements, Map.copyOf(animations), "");
    }

    private void validateContents(HologramDefinition previous, HologramDefinition next) {
        for (int section = 0; section < next.sections().size(); section++) {
            List<HologramDefinition.Line> before = previous.sections().get(section).lines();
            List<HologramDefinition.Line> after = next.sections().get(section).lines();
            for (int line = 0; line < after.size(); line++) {
                HologramDefinition.Line old = before.get(line), value = after.get(line);
                if (value.projection().startsWith("item_") && (!old.item().equals(value.item()) || !old.projection().equals(value.projection()))) item(value.item());
                if (value.projection().equals("block_display") && (!old.block().equals(value.block()) || !old.projection().equals(value.projection()))) Bukkit.createBlockData(value.block());
            }
        }
    }

    @Override
    public DefinitionResult definition(String definitionId) {
        if (!Bukkit.isPrimaryThread()) {
            return new DefinitionResult(null, Failure.WRONG_THREAD, "Hologram operations require the Bukkit primary thread");
        }
        if (!running) {
            return new DefinitionResult(null, Failure.STOPPED, "Hologram runtime is stopped");
        }
        if (definitionId == null || definitionId.isBlank()) {
            return new DefinitionResult(null, Failure.INVALID_REFERENCE, "A hologram definition ID is required");
        }
        Catalog current = currentCatalog();
        if (current == null) {
            requestCapture();
            return new DefinitionResult(null, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
        }
        Definition definition = current.definitions.get(definitionId.trim());
        if (definition == null) {
            return new DefinitionResult(null, Failure.DEFINITION_MISSING, "Hologram definition " + definitionId + " does not exist");
        }
        return definition.value == null ? new DefinitionResult(null, Failure.DEFINITION_INVALID, definition.error)
            : new DefinitionResult(definition.value, Failure.NONE, "");
    }

    @Override
    public Integrations integrations() {
        requireMainThread();
        return new Integrations(true, Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI"),
            Bukkit.getPluginManager().isPluginEnabled("LuckPerms"));
    }

    private void tick() {
        if (!running) {
            return;
        }
        tick++;
        Catalog current = currentCatalog();
        if (current == null && tick % 20 == 1) {
            requestCapture();
        }
        if (bindings.isEmpty() && removals.isEmpty() && current != null
            && current.definitions.isEmpty() && current.placements.isEmpty() && current.automatic.isEmpty()) {
            selectedCatalog = current;
            placedCatalog = current;
            return;
        }
        if (!bindings.isEmpty() && (itemRevision == null || tick % 20 == 1)) {
            try {
                CustomContentService.ItemRevision next = items.itemRevision();
                if (!next.equals(itemRevision)) itemStacks.clear();
                itemRevision = next;
            } catch (RuntimeException failure) {
                itemRevision = null;
                itemStacks.clear();
                report("capture hologram item revision", failure);
            }
        }
        if (tick % 20 == 0 && !removals.isEmpty()) {
            removeDisplays();
        }
        if (current != null && (placedCatalog != current || placementCursor < current.placements.size())) {
            selectPlacements(current);
        }
        if (current != null && (selectedCatalog != current || tick % 20 == 1)) {
            selectedCatalog = current;
            if (!players.isEmpty() && (!current.automatic.isEmpty() || !current.definitions.isEmpty())) {
                for (PlayerChoice player : List.copyOf(players.values())) {
                    try {
                        select(player, current);
                    } catch (RuntimeException exception) {
                        report("select player nametag", exception);
                    }
                }
            }
        }
        if (!bindings.isEmpty()) {
            for (Binding binding : List.copyOf(bindings.values())) {
                update(binding, current, false);
            }
        }
    }

    private Catalog currentCatalog() {
        Catalog current = catalog.get();
        try {
            return current != null && current.generation == storage.snapshotGeneration() && current.change == changes.get() ? current : null;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private void requestCapture() {
        if (!running || !captureQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            io.execute(() -> {
                long change = changes.get();
                try {
                    capture(change);
                } catch (RuntimeException exception) {
                    report("capture hologram definitions", exception);
                } finally {
                    captureQueued.set(false);
                    if (running && change != changes.get()) {
                        requestCapture();
                    }
                }
            });
        } catch (RuntimeException exception) {
            captureQueued.set(false);
            report("schedule hologram definitions", exception);
        }
    }

    private void capture(long change) {
        if (!running) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Hologram resource capture requires an IO executor");
        }
        long generation = storage.snapshotGeneration();
        ResourceSnapshot definitions = storage.readSnapshot(HologramDefinition.TYPE);
        ResourceSnapshot texts = storage.readSnapshot(ReSyncResourceCatalog.TEXT_TEMPLATE);
        if (!running || change != changes.get() || generation != storage.snapshotGeneration()) {
            return;
        }
        Catalog previous = catalog.get();
        boolean reuse = previous != null && previous.generation == generation;
        Map<String, Definition> prepared = new HashMap<>();
        for (ResourceSnapshotValue value : definitions.values()) {
            Definition old = reuse ? previous.definitions.get(value.id()) : null;
            prepared.put(value.id(), old != null && old.stamp.equals(value.stamp()) ? old : prepare(value));
        }
        Map<String, Text> preparedTexts = new HashMap<>();
        for (ResourceSnapshotValue value : texts.values()) {
            Text old = reuse ? previous.texts.get(value.id()) : null;
            preparedTexts.put(value.id(), old != null && old.stamp.equals(value.stamp()) ? old : prepareText(value));
        }
        for (ResourceSnapshotValue value : texts.values()) {
            preparedTexts.putIfAbsent(value.id().toLowerCase(Locale.ROOT), preparedTexts.get(value.id()));
        }
        if (!running || change != changes.get() || generation != storage.snapshotGeneration()
            || definitions.rootSequence() != texts.rootSequence() || !definitions.root().equals(texts.root())
            || !storage.isCurrent(definitions) || !storage.isCurrent(texts) || definitions.rootSequence() != storage.committedSequence()) {
            return;
        }
        List<Definition> automatic = prepared.values().stream()
            .filter(definition -> definition.value != null && definition.value.enabled() && !definition.value.permission().isEmpty())
            .sorted(Comparator.comparingInt((Definition definition) -> definition.value.priority()).reversed()
                .thenComparing(definition -> definition.value.id())).toList();
        List<Saved> placements = prepared.values().stream().filter(definition -> definition.value != null && definition.value.enabled())
            .sorted(Comparator.comparing(definition -> definition.value.id())).flatMap(definition -> definition.placements.stream()).toList();
        Set<UUID> placementIds = placements.stream().map(saved -> saved.target.id()).collect(Collectors.toUnmodifiableSet());
        Catalog admitted = new Catalog(generation, change, Map.copyOf(prepared), Map.copyOf(preparedTexts), automatic, placements, placementIds);
        catalog.set(admitted);
        if (!running || change != changes.get() || generation != storage.snapshotGeneration()) {
            catalog.compareAndSet(admitted, null);
        }
    }

    private Definition prepare(ResourceSnapshotValue value) {
        try {
            HologramDefinition definition = HologramDefinition.from(value.value());
            List<Saved> placements = definition.placements().stream().map(place -> {
                UUID id = place.instanceId(definition.id());
                return new Saved(definition.id(), place.id(), new WorldTarget(id, place.world(), new Location(null, place.x(), place.y(), place.z(), place.yaw(), place.pitch())));
            }).toList();
            Map<String, TextAnimation> animations = new HashMap<>();
            for (var section : definition.sections()) for (var line : section.lines()) {
                if (!line.textAnimation().active() || !line.projection().equals("text_display") && !line.projection().equals("entity_name")) continue;
                String key = section.id() + '/' + line.id();
                animations.put(key, line.textAnimation());
            }
            return new Definition(value.stamp(), definition, placements, Map.copyOf(animations), "");
        } catch (RuntimeException exception) {
            return new Definition(value.stamp(), null, List.of(), Map.of(), detail(exception));
        }
    }

    private Text prepareText(ResourceSnapshotValue value) {
        try {
            JsonObject source = value.value();
            ReTextResource resource = ReTextResource.fromJson(value.id(), source);
            if (resource.kind() == ReTextKind.LIST) {
                return new Text(value.stamp(), null, String.join("\n", resource.lines()));
            }
            if (resource.kind() == ReTextKind.MAP) {
                return new Text(value.stamp(), null, String.join("\n", resource.entries().entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue()).toList()));
            }
            return new Text(value.stamp(), ReTextTemplate.fromJson(source), null);
        } catch (RuntimeException exception) {
            return new Text(value.stamp(), null, null);
        }
    }

    private void update(Binding binding, Catalog current, boolean immediate) {
        if (binding.updating) {
            binding.failure = Failure.RESOURCES_PENDING;
            binding.detail = "The hologram is applying a runtime change";
            return;
        }
        binding.updating = true;
        try {
            if (!running || bindings.get(binding.id) != binding) return;
            if (!immediate && tick < binding.retryAt && current == binding.attemptedCatalog && Objects.equals(itemRevision, binding.attemptedItems)) return;
            binding.attemptedCatalog = current;
            binding.attemptedItems = itemRevision;
            if (!(binding.target instanceof WorldTarget) && !mounts.available()) {
                suspend(binding, Failure.TARGET_UNAVAILABLE, "Client entity mounting is unavailable");
                return;
            }
            Position position = binding.target.position();
            if (position == null || position.location() == null || position.location().getWorld() == null) {
                if (!(binding.target instanceof WorldTarget)) bindings.remove(binding.id, binding);
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The target is no longer available");
                return;
            }
            binding.location = position.location();
            if (current == null) {
                suspend(binding, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
                return;
            }
            Definition prepared = effective(binding, current);
            if (prepared == null || prepared.value == null || !prepared.value.enabled()) {
                suspend(binding, prepared == null ? Failure.DEFINITION_MISSING : prepared.value == null ? Failure.DEFINITION_INVALID : Failure.DEFINITION_DISABLED,
                    prepared == null ? "Hologram definition does not exist" : prepared.value == null ? prepared.error : "Hologram definition is disabled");
                return;
            }
            HologramDefinition definition = prepared.value;
            long editVersion = binding.editVersion;
            boolean sourceChanged = binding.pageDefinition != binding.source;
            if (sourceChanged) {
                binding.pages = new HologramPages(definition);
                binding.pageDefinition = binding.source;
                binding.pageStartedAt = tick;
            }
            Location location = position.location();
            World world = location.getWorld();
            if (Bukkit.getWorld(world.getUID()) != world || !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The target world or chunk is unloaded");
                return;
            }
            location.add(0, position.height() + definition.offsetY(), 0);
            if (!Double.isFinite(location.getX()) || !Double.isFinite(location.getY()) || !Double.isFinite(location.getZ())) {
                suspend(binding, Failure.INVALID_TARGET, "The target location must be finite");
                return;
            }
            boolean changed = binding.definition != prepared;
            if (binding.display != null && (!binding.display.isValid() || binding.display.getWorld() != world)
                || sourceChanged && binding.display != null || changed && !compatible(binding, definition)) hide(binding);
            if (binding.scene != null) binding.scene.definition(definition, binding.hidden);
            boolean refresh = immediate || changed || binding.catalog != current || tick >= binding.refreshAt;
            if (refresh) {
                binding.refreshAt = tick + definition.refreshTicks();
                binding.state = binding.target.capture();
                if (binding.state == null) {
                    suspend(binding, Failure.TARGET_UNAVAILABLE, "The target is no longer available");
                    return;
                }
            }
            if (binding.display == null) {
                long needed = definition.sections().stream().mapToLong(section -> section.lines().size() + (section.interaction().active() ? 1 : 0)
                    + section.lines().stream().filter(line -> line.interaction().active()).count()).sum();
                if (projections.size() + removals.size() + needed > 32768) {
                    suspend(binding, Failure.LIMIT_REACHED, "The server hologram entity limit is reached");
                    return;
                }
                if (removals.size() >= MAX_ATTACHMENTS || removalOwners.containsValue(binding.id)) {
                    suspend(binding, Failure.SPAWN_FAILED, "Previous hologram entities are awaiting removal");
                    return;
                }
                binding.texts.clear();
                Location spawnLocation = location.clone();
                spawnLocation.setYaw(0);
                spawnLocation.setPitch(0);
                binding.display = world.spawn(spawnLocation, TextDisplay.class, display -> {
                    binding.display = display;
                    display.setPersistent(false);
                    display.setGravity(false);
                    display.setInvulnerable(true);
                    display.setVisibleByDefault(false);
                    display.text(Component.empty());
                    display.setBackgroundColor(Color.fromARGB(0));
                    display.setDefaultBackground(false);
                    display.setTeleportDuration(0);
                    display.setViewRange((float) (definition.viewRange() / 64));
                });
                if (!(binding.target instanceof WorldTarget)) {
                    binding.scene = createScene(binding, definition);
                    binding.scene.spawn();
                    binding.scene.definition(definition, binding.hidden);
                }
                refresh = true;
            }
            Location anchorLocation = location.clone();
            anchorLocation.setYaw(0);
            anchorLocation.setPitch(0);
            if (!binding.display.getLocation().equals(anchorLocation)
                && !binding.display.teleport(anchorLocation)) {
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The server rejected the hologram location");
                return;
            }
            if (binding.target instanceof WorldTarget) updateWorld(binding, prepared, current, location, refresh, editVersion);
            else binding.scene.update(location, tick - binding.startedAt, tick - binding.pageStartedAt, refresh, itemRevision,
                (key, source) -> renderLine(binding.texts, key, source, prepared, current, binding.state, binding.id));
            if (!running || bindings.get(binding.id) != binding) return;
            if (editVersion != binding.editVersion) {
                binding.retryAt = 0;
                binding.refreshAt = tick;
                binding.failure = Failure.RESOURCES_PENDING;
                binding.detail = "A newer hologram change is awaiting rendering";
                return;
            }
            if (current != currentCatalog()) {
                suspend(binding, Failure.RESOURCES_PENDING, "Hologram definitions are refreshing");
                return;
            }
            if (!(binding.target instanceof WorldTarget)) {
                binding.scene.viewers(binding.target.viewers(), location);
                mounts.sync(binding.id, binding.target.entityId(), binding.target.passengers(), binding.display.getEntityId(),
                    binding.scene.displayIds(), binding.scene.activeViewers());
            }
            binding.definition = prepared;
            binding.catalog = current;
            setVisible(binding, true);
            if (editVersion != binding.editVersion) {
                binding.refreshAt = tick;
                binding.failure = Failure.RESOURCES_PENDING;
                binding.detail = "A newer hologram change is awaiting rendering";
                return;
            }
            binding.retryAt = 0;
            binding.detail = binding.target instanceof WorldTarget ? worldDiagnostic(binding) : binding.scene.diagnostic();
            binding.failure = binding.detail.isEmpty() ? Failure.NONE : Failure.RENDER_FAILED;
        } catch (RuntimeException exception) {
            suspend(binding, Failure.RENDER_FAILED, detail(exception));
        } finally {
            binding.updating = false;
        }
    }

    private ItemStack item(String reference) {
        if (itemRevision == null) throw new IllegalStateException("Hologram item definitions are refreshing");
        ItemStack stack = itemStacks.get(reference);
        if (stack == null) {
            stack = items.createReferencedItem(reference, 1);
            if (stack == null || stack.isEmpty()) throw new IllegalArgumentException("Hologram item is unavailable: " + reference);
            if (itemStacks.size() >= 4096) itemStacks.remove(itemStacks.keySet().iterator().next());
            itemStacks.put(reference, stack.clone());
        }
        return stack.clone();
    }

    private boolean compatible(Binding binding, HologramDefinition definition) {
        if (binding.scene != null && !binding.scene.compatible(definition)) return false;
        for (View view : binding.views.values()) if (view.scene != null && !view.scene.compatible(definition)) return false;
        return true;
    }

    private HologramScene createScene(Binding binding, HologramDefinition definition) {
        return new HologramScene(plugin, this::item, binding.display, definition, binding.pages, !(binding.target instanceof WorldTarget),
            entity -> projections.put(entity.getUniqueId(), binding),
            () -> running && bindings.get(binding.id) == binding && projections.size() + removals.size() < 32768);
    }

    private Component renderLine(Map<String, TextValue> texts, String key, String source, Definition prepared, Catalog current, State state, UUID id) {
        TextValue value = texts.computeIfAbsent(key, ignored -> new TextValue());
        TextAnimation animation = prepared.animations.get(key);
        if (animation == null) return render(value, id, source, current, state);
        long timeMillis = System.currentTimeMillis();
        if (value.inline == null) value.inline = new InlineText();
        String resolved = inlineSource(source, id, current, state, timeMillis, value.inline);
        String frame = value.inline.frame(key, animation, resolved, state, timeMillis);
        return renderValue(value, id, frame, state, true);
    }

    private void updateWorld(Binding binding, Definition prepared, Catalog current, Location location, boolean refresh, long version) {
        Map<UUID, Player> desired = new LinkedHashMap<>();
        binding.viewerLimit = false;
        for (Player player : binding.target.viewers()) {
            if (!player.isOnline() || player.getWorld() != location.getWorld() || player.getLocation().distanceSquared(location) > prepared.value.viewRange() * prepared.value.viewRange()) continue;
            if (desired.size() >= MAX_ATTACHMENTS) { binding.viewerLimit = true; break; }
            desired.put(player.getUniqueId(), player);
        }
        for (var entry : List.copyOf(binding.views.entrySet())) {
            if (desired.get(entry.getKey()) == entry.getValue().player) continue;
            removeView(binding, entry.getValue());
            if (binding.views.remove(entry.getKey(), entry.getValue())) viewerSlots--;
        }
        long needed = prepared.value.sections().stream().mapToLong(section -> section.lines().size() + (section.interaction().active() ? 1 : 0)
            + section.lines().stream().filter(line -> line.interaction().active()).count()).sum();
        for (Player player : desired.values()) {
            if (!running || bindings.get(binding.id) != binding || binding.editVersion != version) return;
            View view = binding.views.get(player.getUniqueId());
            if (view == null) {
                if (viewerSlots >= MAX_ATTACHMENTS) { binding.viewerLimit = true; continue; }
                view = new View(player);
                binding.views.put(player.getUniqueId(), view);
                viewerSlots++;
            }
            if (view.scene == null && tick < view.retryAt && !refresh) continue;
            try {
                boolean fresh = view.scene == null;
                if (fresh) {
                    if (projections.size() + removals.size() + needed > 32768) throw new IllegalStateException("The server hologram entity limit is reached");
                    view.scene = createScene(binding, prepared.value);
                    view.scene.spawn();
                }
                view.scene.definition(prepared.value, binding.hidden);
                if (fresh || refresh || view.state == null) view.state = view.target.capture();
                View active = view;
                view.scene.update(location, tick - binding.startedAt, tick - binding.pageStartedAt, fresh || refresh, itemRevision,
                    (key, source) -> renderLine(active.texts, key, source, prepared, current, active.state, binding.id));
                if (!running || bindings.get(binding.id) != binding || binding.editVersion != version) return;
                view.scene.viewers(Set.of(player), location);
                view.detail = view.scene.diagnostic();
                view.version = version;
                view.retryAt = 0;
            } catch (RuntimeException failure) {
                removeView(binding, view);
                if (!running || bindings.get(binding.id) != binding) return;
                view.detail = detail(failure);
                view.retryAt = tick + 20;
                if (reportedFailures.add("viewer:" + binding.id + ':' + view.detail)) {
                    Log.warn("World hologram could not render for " + player.getName() + ": " + view.detail);
                }
            }
        }
    }

    private String worldDiagnostic(Binding binding) {
        if (binding.viewerLimit) return "The hologram viewer limit is reached";
        for (View view : binding.views.values()) if (!view.detail.isEmpty()) return "Viewer " + view.player.getName() + ": " + view.detail;
        return "";
    }

    private void removeView(Binding binding, View view) {
        HologramScene scene = view.scene;
        view.scene = null;
        view.version = Long.MIN_VALUE;
        if (scene != null) {
            try {
                if (binding.location != null) scene.viewers(Set.of(), binding.location);
            } catch (RuntimeException exception) {
                report("hide hologram viewer", exception);
            }
            for (Entity entity : scene.entities()) {
                projections.remove(entity.getUniqueId(), binding);
                remove(binding, entity);
            }
        }
        view.texts.clear();
    }

    private String resolve(String source, Catalog current, State state) {
        return resolve(source, current, state, System.currentTimeMillis());
    }

    private String resolve(String source, Catalog current, State state, long timeMillis) {
        String expanded = expand(source, ANIMATION, current, state, true, timeMillis);
        expanded = expand(expanded, RESOURCE, current, state, false, timeMillis);
        List<String> protectedReferences = new ArrayList<>();
        Matcher references = TEXT_REFERENCE.matcher(expanded);
        expanded = references.replaceAll(match -> {
            protectedReferences.add(match.group());
            return "\uE000" + (protectedReferences.size() - 1) + "\uE001";
        });
        String resolved = text.renderPlain(expanded, state.subject(), null, timeMillis);
        for (int index = 0; index < protectedReferences.size(); index++) {
            resolved = resolved.replace("\uE000" + index + "\uE001", protectedReferences.get(index));
        }
        boundedText(resolved.length());
        return resolved;
    }

    public String preview(String source, Player player) {
        return preview(source, player, System.currentTimeMillis());
    }

    public String preview(String source, Player player, long timeMillis) {
        return preview(source, player, timeMillis, null);
    }

    public String preview(String source, Player player, long timeMillis, String options) {
        requireMainThread();
        Catalog current = currentCatalog();
        if (!running || current == null) return source;
        State state = player == null ? new State("", "", Double.NaN, Double.NaN, null) : new EntityTarget(player).capture();
        if (state == null) {
            if (options == null || options.isEmpty()) return source;
            state = new State("", "", Double.NaN, Double.NaN, null);
        }
        if (options == null || options.isEmpty()) return previewText(source, current, state, timeMillis);
        PreviewBatch batch = textPreviews.get(options);
        if (batch == null) {
            batch = preparePreview(options);
            if (textPreviews.size() >= 16) textPreviews.remove(textPreviews.keySet().iterator().next());
            textPreviews.put(options, batch);
        }
        if (batch.reference().equals("steve")) state = new State("Steve", "Steve", 20, 20, player);
        else if (batch.reference().equals("world")) state = new State("", "", Double.NaN, Double.NaN, null);
        List<String> values = new ArrayList<>(batch.lines().size());
        int length = 0;
        for (PreviewLine line : batch.lines()) {
            String value;
            if (line.animation() == null) value = previewText(line.text(), current, state, timeMillis);
            else {
                UUID id = state.subject() == null ? null : state.subject().getUniqueId();
                String resolved = inlineSource(line.text(), id, current, state, timeMillis, line.animation());
                value = line.animation().frame("preview", line.settings(), resolved, state, timeMillis);
            }
            length += value.length() + (values.isEmpty() ? 0 : batch.separator().length());
            boundedText(length);
            values.add(value);
        }
        return String.join(batch.separator(), values);
    }

    private PreviewBatch preparePreview(String options) {
        if (options.length() > ReSyncProtocolContract.FLOW_TEXT_PREVIEW_OPTIONS_LIMIT) throw new IllegalArgumentException("Text preview options are too long");
        JsonObject value = JsonParser.parseString(options).getAsJsonObject();
        String reference = value.has("reference") ? value.get("reference").getAsString() : "";
        if (!reference.isEmpty() && !reference.equals("steve") && !reference.equals("world")) throw new IllegalArgumentException("Text preview reference must be steve or world");
        String separator = value.get("separator").getAsString();
        if (separator.isEmpty() || separator.length() > 64) throw new IllegalArgumentException("Text preview separator requires 1 to 64 characters");
        JsonArray lines = value.getAsJsonArray("lines");
        if (lines == null || lines.isEmpty() || lines.size() > 64) throw new IllegalArgumentException("Text preview requires 1 to 64 lines");
        List<PreviewLine> prepared = new ArrayList<>(lines.size());
        int length = 0;
        for (JsonElement element : lines) {
            JsonObject line = element.getAsJsonObject();
            String source = line.get("text").getAsString();
            length += source.length();
            if (source.length() > 4096 || length > 16384) throw new IllegalArgumentException("Text preview content exceeds the hologram text limit");
            JsonObject settings = line.has("textAnimation") ? line.getAsJsonObject("textAnimation") : new JsonObject();
            HologramDefinition.TextAnimation animation = HologramDefinition.textAnimation(settings);
            prepared.add(new PreviewLine(source, animation, animation.active() ? new InlineText() : null));
        }
        return new PreviewBatch(separator, List.copyOf(prepared), reference);
    }

    private String previewText(String source, Catalog current, State state, long timeMillis) {
        String resolved = resolve(source, current, state, timeMillis);
        Map<String, String> values = Map.of("entity_name", state.entityName(), "entity_uuid", state.subject() == null ? "" : state.subject().getUniqueId().toString(),
            "player_name", state.playerName(), "health", number(state.health()), "max_health", number(state.maxHealth()));
        return TARGET_TOKEN.matcher(resolved).replaceAll(match -> Matcher.quoteReplacement(MiniMessage.miniMessage().escapeTags(values.get(match.group(1)))));
    }

    private String inlineSource(String source, UUID id, Catalog current, State state, long timeMillis, InlineText owner) {
        String resolved = owner.format(text, resolve(source, current, state, timeMillis));
        Map<String, String> values = targetValues(id, state);
        String expanded = TARGET_TOKEN.matcher(resolved).replaceAll(match -> Matcher.quoteReplacement(text.escapeMiniMessage(values.get(match.group(1)))));
        boundedText(expanded.length());
        return expanded;
    }

    private Map<String, String> targetValues(UUID id, State state) {
        return Map.of("entity_name", state.entityName(), "entity_uuid", id == null ? "" : id.toString(), "player_name", state.playerName(),
            "health", number(state.health()), "max_health", number(state.maxHealth()));
    }

    private Component render(TextValue binding, UUID id, String source, Catalog current, State state) {
        return renderValue(binding, id, resolve(source, current, state), state, false);
    }

    private Component renderValue(TextValue binding, UUID id, String resolved, State state, boolean formatted) {
        Map<String, String> values = targetValues(id, state);
        Map<String, String> tokens = new HashMap<>();
        if (!formatted) {
            Matcher targetTokens = TARGET_TOKEN.matcher(resolved);
            long length = resolved.length();
            while (targetTokens.find()) {
                String value = values.get(targetTokens.group(1));
                tokens.putIfAbsent(targetTokens.group(1), value);
                length += value.length() - targetTokens.group().length();
                boundedText(length);
            }
        }
        ReTextService.HeadContext heads = text.heads(resolved, state.subject(), values);
        if (binding.formatted == formatted && resolved.equals(binding.resolved) && tokens.equals(binding.tokens)
            && heads.stamp().equals(binding.headStamp) && binding.component != null) return binding.component;
        Component component = formatted ? text.parseMiniMessage(resolved, heads.resolver()) : text.parse(resolved, false, heads.resolver())
            .replaceText(builder -> builder.match(TARGET_TOKEN).replacement((match, ignored) -> Component.text(tokens.get(match.group(1)))));
        binding.formatted = formatted;
        binding.resolved = resolved;
        binding.tokens = Map.copyOf(tokens);
        binding.headStamp = heads.stamp();
        binding.component = component;
        return component;
    }

    private String expand(String source, Pattern pattern, Catalog current, State state, boolean animation, long timeMillis) {
        long[] length = {source.length()};
        return pattern.matcher(source).replaceAll(match -> {
            Text resource = current.texts.get(match.group(1));
            if (resource == null) {
                resource = current.texts.get(match.group(1).toLowerCase(Locale.ROOT));
            }
            String replacement = resource == null ? null : animation && resource.animation != null
                ? resource.animation.frame(state.subject(), null, timeMillis) : !animation ? resource.literal : null;
            if (replacement != null) {
                length[0] += replacement.length() - match.group().length();
                boundedText(length[0]);
            }
            return Matcher.quoteReplacement(replacement == null ? match.group() : replacement);
        });
    }

    private void suspend(Binding binding, Failure failure, String detail) {
        hide(binding);
        binding.retryAt = tick + 20;
        binding.failure = failure;
        binding.detail = detail;
    }

    private void hide(Binding binding) {
        try {
            mounts.remove(binding.id);
        } catch (RuntimeException exception) {
            report("unmount hologram", exception);
        }
        if (binding.scene != null) {
            for (Entity entity : binding.scene.entities()) {
                projections.remove(entity.getUniqueId(), binding);
                remove(binding, entity);
            }
            binding.scene = null;
        }
        for (View view : List.copyOf(binding.views.values())) removeView(binding, view);
        viewerSlots -= binding.views.size();
        binding.views.clear();
        TextDisplay display = binding.display;
        binding.display = null;
        binding.refreshAt = tick;
        if (display != null) {
            remove(binding, display);
        }
        try {
            setVisible(binding, false);
        } catch (RuntimeException exception) {
            report("restore target name visibility", exception);
        }
    }

    private void remove(Binding binding, Entity entity) {
        try {
            entity.remove();
        } catch (RuntimeException exception) {
            removals.put(entity.getUniqueId(), entity);
            removalOwners.put(entity.getUniqueId(), binding.id);
            report("remove hologram entity", exception);
        }
    }

    private void setVisible(Binding binding, boolean visible) {
        if (binding.visible != visible) {
            binding.visible = visible;
            binding.target.visible(visible);
        }
    }

    private void removeDisplays() {
        for (Map.Entry<UUID, Entity> entry : List.copyOf(removals.entrySet())) {
            try {
                entry.getValue().remove();
                removals.remove(entry.getKey(), entry.getValue());
                removalOwners.remove(entry.getKey());
            } catch (RuntimeException exception) {
                report("remove hologram display", exception);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (interact(event.getRightClicked(), event.getPlayer(), false, event)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteractAt(PlayerInteractAtEntityEvent event) {
        onInteract(event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player player && interact(event.getEntity(), player, true, event)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (owned(event.getItem())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMerge(ItemMergeEvent event) {
        if (owned(event.getEntity()) || owned(event.getTarget())) event.setCancelled(true);
    }

    private boolean owned(Entity entity) {
        return projections.containsKey(entity.getUniqueId()) || removals.containsKey(entity.getUniqueId());
    }

    private boolean interact(Entity entity, Player player, boolean left, Event event) {
        Binding binding = projections.get(entity.getUniqueId());
        if (binding == null) return removals.containsKey(entity.getUniqueId());
        HologramScene scene = binding.scene;
        if (binding.target instanceof WorldTarget) {
            View view = binding.views.get(player.getUniqueId());
            scene = view == null || view.player != player || view.version != binding.editVersion || !view.detail.isEmpty() ? null : view.scene;
        }
        boolean available = binding.failure == Failure.NONE || binding.target instanceof WorldTarget && binding.failure == Failure.RENDER_FAILED;
        if (scene == null || binding.catalog != currentCatalog() || !available) return true;
        HologramScene.Click click = scene.click(entity.getUniqueId(), player, left, tick, binding.target.id());
        if (click == null) return true;
        Map<String, Object> variables = new HashMap<>();
        variables.put("hologram", binding.id);
        variables.put("left_click", left);
        variables.put("hologram_id", binding.definitionId);
        variables.put("hologram_instance", binding.id);
        if (!(binding.target instanceof WorldTarget)) variables.put("hologram_owner", binding.target.id());
        variables.put("hologram_section", click.section());
        variables.put("hologram_line", click.line());
        variables.put("hologram_click", left ? "left" : "right");
        variables.put("location", entity.getLocation());
        if (!click.page().isBlank()) {
            Result result = switch (click.page()) {
                case "$next" -> stepPage(binding.id, 1);
                case "$previous" -> stepPage(binding.id, -1);
                default -> switchPage(binding.id, click.page());
            };
            if (!result.successful()) Log.warn("Hologram page interaction failed: " + result.detail());
        }
        if (!click.action().active()) return true;
        dispatcher.dispatch(click.action().binding(), player, event, variables).whenComplete((result, failure) -> {
            if (failure != null) Log.warn("Hologram interaction failed: " + failure.getMessage());
        });
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(EntityDeathEvent event) {
        release(event.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        remember(event.getPlayer());
        selectedCatalog = null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        release(id);
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (running && event.getPlayer().isOnline() && Bukkit.getPlayer(id) == event.getPlayer()) {
                remember(event.getPlayer());
                selectedCatalog = null;
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        try {
            mounts.forget(event.getPlayer());
        } catch (RuntimeException exception) {
            report("release hologram viewer", exception);
        }
        players.remove(event.getPlayer().getUniqueId());
        release(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkUnload(ChunkUnloadEvent event) {
        for (Binding binding : List.copyOf(bindings.values())) {
            Location location = binding.location;
            if (location != null && location.getWorld() == event.getWorld() && location.getBlockX() >> 4 == event.getChunk().getX()
                && location.getBlockZ() >> 4 == event.getChunk().getZ()) {
                if (binding.target instanceof EntityTarget) {
                    bindings.remove(binding.id, binding);
                }
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The target chunk is unloaded");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        for (Binding binding : List.copyOf(bindings.values())) {
            if (binding.location != null && binding.location.getWorld() == event.getWorld()) {
                if (binding.target instanceof EntityTarget) {
                    bindings.remove(binding.id, binding);
                }
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The target world is unloaded");
            }
        }
    }

    private void report(String action, RuntimeException exception) {
        if (reportedFailures.add(action + '|' + detail(exception))) {
            Log.warn("Failed to " + action + ": " + detail(exception), exception);
        }
    }

    private static String number(double value) {
        return Double.isFinite(value) ? Double.toString(value) : "";
    }

    private static void boundedText(long length) {
        if (length > MAX_TEXT) {
            throw new IllegalArgumentException("Resolved hologram text exceeds " + MAX_TEXT + " characters");
        }
    }

    private static String detail(RuntimeException exception) {
        return exception.getMessage() == null || exception.getMessage().isBlank() ? exception.getClass().getSimpleName() : exception.getMessage();
    }

    private static Result failure(boolean attached, Failure failure, String detail) {
        return new Result(attached, failure, detail);
    }

    private static void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Hologram operations require the Bukkit primary thread");
        }
    }

    private record PreviewLine(String text, TextAnimation settings, InlineText animation) {
    }

    private record PreviewBatch(String separator, List<PreviewLine> lines, String reference) {
    }

    private record Definition(AssetStamp stamp, HologramDefinition value, List<Saved> placements, Map<String, TextAnimation> animations, String error) {
    }

    private record Text(AssetStamp stamp, ReTextTemplate animation, String literal) {
    }

    private record Catalog(long generation, long change, Map<String, Definition> definitions, Map<String, Text> texts, List<Definition> automatic,
                           List<Saved> placements, Set<UUID> placementIds) {
    }

    private record Saved(String definitionId, String placementId, WorldTarget target) {
    }

    private record PlacementKey(String definitionId, String world, double x, double y, double z) {
        private static PlacementKey from(String definitionId, String world, Location location) {
            return new PlacementKey(definitionId, world, location.getX() == 0D ? 0D : location.getX(),
                location.getY() == 0D ? 0D : location.getY(), location.getZ() == 0D ? 0D : location.getZ());
        }
    }

    private record PlayerChoice(Player player, String definitionId) {
    }

    private static final class Binding {
        private final UUID id;
        private final Target target;
        private final String definitionId;
        private Location location;
        private TextDisplay display;
        private Definition definition;
        private Definition source;
        private Definition edited;
        private final Map<String, ObjectResult> objects = new HashMap<>();
        private Set<String> hidden = Set.of();
        private long editVersion;
        private boolean updating;
        private Definition pageDefinition;
        private HologramPages pages;
        private long pageStartedAt;
        private Catalog catalog;
        private HologramScene scene;
        private final Map<UUID, View> views = new LinkedHashMap<>();
        private boolean viewerLimit;
        private State state;
        private long startedAt;
        private final Map<String, TextValue> texts = new HashMap<>();
        private long retryAt;
        private Catalog attemptedCatalog;
        private CustomContentService.ItemRevision attemptedItems;
        private long refreshAt;
        private boolean visible;
        private boolean savedPlacement;
        private Failure failure = Failure.RESOURCES_PENDING;
        private String detail = "Hologram definitions are refreshing";

        private Binding(UUID id, Target target, String definitionId) {
            this.id = id;
            this.target = target;
            this.definitionId = definitionId;
        }

        private void advanceEdit() {
            editVersion++;
            objects.clear();
        }
    }

    private static final class View {
        private final Player player;
        private final EntityTarget target;
        private final Map<String, TextValue> texts = new HashMap<>();
        private HologramScene scene;
        private State state;
        private long retryAt;
        private long version = Long.MIN_VALUE;
        private String detail = "";

        private View(Player player) {
            this.player = player;
            target = new EntityTarget(player);
        }
    }

    private static final class InlineText {
        private TextAnimation settings;
        private String input;
        private String formatted;
        private String source;
        private ReTextTemplate template;

        private String format(ReTextService text, String input) {
            if (!input.equals(this.input)) {
                formatted = text.miniMessage(input);
                this.input = input;
            }
            return formatted;
        }

        private String frame(String id, TextAnimation settings, String source, State state, long timeMillis) {
            if (template == null || !settings.equals(this.settings) || !source.equals(this.source)) {
                template = ReTextTemplate.fromJson(settings.template(id, source), true);
                this.settings = settings;
                this.source = source;
            }
            return template.frame(state.subject(), null, timeMillis);
        }
    }

    private static final class TextValue {
        private InlineText inline;
        private boolean formatted;
        private Component component;
        private String resolved;
        private Map<String, String> tokens;
        private Object headStamp;
    }

    private record WorldTarget(UUID id, String world, Location fixed) implements Target {
        @Override
        public Position position() {
            World loaded = Bukkit.getWorld(world);
            return loaded == null ? null : new Position(new Location(loaded, fixed.getX(), fixed.getY(), fixed.getZ(), fixed.getYaw(), fixed.getPitch()), 0);
        }

        @Override
        public State capture() {
            return new State("", "", Double.NaN, Double.NaN, null);
        }

        @Override
        public Set<Player> viewers() {
            World loaded = Bukkit.getWorld(world);
            return loaded == null ? Set.of() : new HashSet<>(loaded.getPlayers());
        }
    }

    private static final class EntityTarget implements Target {
        private final Entity entity;
        private final boolean nameVisible;
        private boolean suppressed;
        private Component nameComponent;
        private String name;

        private EntityTarget(Entity entity) {
            this.entity = entity;
            nameVisible = entity.isCustomNameVisible();
        }

        @Override
        public UUID id() {
            return entity.getUniqueId();
        }

        @Override
        public int entityId() {
            return entity.getEntityId();
        }

        @Override
        public Set<Player> viewers() {
            Set<Player> viewers = new HashSet<>(entity.getTrackedBy());
            if (entity instanceof Player player) {
                viewers.add(player);
            }
            return viewers;
        }

        @Override
        public int[] passengers() {
            return entity.getPassengers().stream().mapToInt(Entity::getEntityId).toArray();
        }

        @Override
        public Position position() {
            if (!entity.isValid() || entity.isDead() || entity instanceof Player player && !player.isOnline()) {
                return null;
            }
            return new Position(entity.getLocation(), entity.getHeight());
        }

        @Override
        public State capture() {
            double health = Double.NaN;
            double maximum = Double.NaN;
            if (entity instanceof LivingEntity living) {
                health = living.getHealth();
                AttributeInstance attribute = living.getAttribute(Attribute.MAX_HEALTH);
                maximum = attribute == null ? Double.NaN : attribute.getValue();
            }
            Component customName = entity.customName();
            if (customName == null) {
                nameComponent = null;
                name = entity.getName();
            } else if (!customName.equals(nameComponent)) {
                nameComponent = customName;
                name = PlainTextComponentSerializer.plainText().serialize(customName);
            }
            Player player = entity instanceof Player value ? value : null;
            return new State(name, player == null ? "" : player.getName(), health, maximum, player);
        }

        @Override
        public boolean hidesName() {
            return suppressed && !entity.isCustomNameVisible();
        }

        @Override
        public void visible(boolean visible) {
            if (entity instanceof Player || !entity.isValid()) {
                return;
            }
            if (visible && nameVisible && entity.isCustomNameVisible()) {
                entity.setCustomNameVisible(false);
                suppressed = true;
            } else if (!visible && suppressed) {
                if (!entity.isCustomNameVisible()) {
                    entity.setCustomNameVisible(nameVisible);
                }
                suppressed = false;
            }
        }
    }
}
