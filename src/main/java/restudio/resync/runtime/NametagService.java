package restudio.resync.runtime;

import com.github.retrooper.packetevents.PacketEventsAPI;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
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
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import restudio.resync.Log;
import restudio.resync.api.Nametag;
import restudio.resync.customization.ReSyncJsonResourceStorage;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceListener;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceSnapshot;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceSnapshotValue;
import restudio.resync.diagnostics.BoundedDiagnosticDeduplicator;
import restudio.resync.nametag.NametagDefinition;
import restudio.resync.network.paper.PaperPlayerDataMutationAdmission;
import restudio.resync.resources.JsonAssetStore.AssetStamp;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.text.ReTextService;
import restudio.resync.text.ReTextService.ReTextKind;
import restudio.resync.text.ReTextService.ReTextResource;
import restudio.resync.text.ReTextService.ReTextTemplate;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class NametagService implements Nametag, Listener {
    private static final int MAX_ATTACHMENTS = 4096;
    private static final int MAX_TEXT = 65536;
    private static final Pattern ANIMATION = Pattern.compile("%resync_animation[:_]([^%]+)%", Pattern.CASE_INSENSITIVE);
    private static final Pattern RESOURCE = Pattern.compile("%resync_text[:_]([^%]+)%", Pattern.CASE_INSENSITIVE);
    private static final Pattern TEXT_REFERENCE = Pattern.compile("%resync_(?:animation|text)[:_][^%]+%", Pattern.CASE_INSENSITIVE);
    private static final Pattern TARGET_TOKEN = Pattern.compile("\\{(entity_name|entity_uuid|player_name|health|max_health)\\}");
    private final JavaPlugin plugin;
    private final ReSyncJsonResourceStorage storage;
    private final ReTextService text;
    private final Executor io;
    private final NametagMounts mounts;
    private final NamespacedKey assignmentKey;
    private final PaperPlayerDataMutationAdmission playerData = PaperPlayerDataMutationAdmission.shared();
    private final Map<UUID, PlayerChoice> players = new LinkedHashMap<>();
    private final Map<UUID, Binding> bindings = new LinkedHashMap<>();
    private final Map<UUID, TextDisplay> removals = new HashMap<>();
    private final AtomicReference<Catalog> catalog = new AtomicReference<>();
    private final AtomicLong changes = new AtomicLong();
    private final AtomicBoolean captureQueued = new AtomicBoolean();
    private final BoundedDiagnosticDeduplicator reportedFailures = new BoundedDiagnosticDeduplicator(64);
    private final ResourceListener listener;
    private volatile boolean running;
    private long tick;
    private BukkitTask task;
    private Catalog selectedCatalog;

    public NametagService(JavaPlugin plugin, ReSyncJsonResourceStorage storage, ReTextService text, Executor io, PacketEventsAPI<?> packets) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.text = Objects.requireNonNull(text, "text");
        this.io = Objects.requireNonNull(io, "io");
        this.mounts = new NametagMounts(plugin, packets);
        this.assignmentKey = new NamespacedKey(plugin, "nametag_assignment");
        listener = (type, id, value, deleted) -> {
            if (NametagDefinition.TYPE.equals(type) || ReSyncResourceCatalog.TEXT_TEMPLATE.equals(type)) {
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
        bindings.clear();
        players.clear();
        selectedCatalog = null;
        removeDisplays();
        mounts.shutdown();
        HandlerList.unregisterAll(this);
        if (!removals.isEmpty()) {
            throw new IllegalStateException("The server rejected removal of " + removals.size() + " nametag displays");
        }
    }

    @Override
    public Result attach(Entity entity, String definitionId) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Nametag operations require the Bukkit primary thread");
        }
        if (entity == null || entity instanceof Display || !entity.isValid() || entity.isDead()) {
            return failure(false, Failure.INVALID_TARGET, "A live non-display entity is required");
        }
        if (!running) {
            return failure(false, Failure.STOPPED, "Nametag runtime is stopped");
        }
        if (!mounts.available()) {
            return failure(false, Failure.TARGET_UNAVAILABLE, "Client nametag attachments require the packet runtime");
        }
        if (definitionId == null || definitionId.isBlank()) {
            return failure(false, Failure.INVALID_REFERENCE, "A nametag definition ID is required");
        }
        if (!bindings.containsKey(entity.getUniqueId()) && bindings.size() >= MAX_ATTACHMENTS) {
            return failure(false, Failure.LIMIT_REACHED, "The server nametag attachment limit is reached");
        }
        if (entity instanceof Player player) {
            Catalog current = currentCatalog();
            if (current != null) {
                Definition definition = current.definitions.get(definitionId.trim());
                if (definition == null || definition.value == null) {
                    return failure(false, definition == null ? Failure.DEFINITION_MISSING : Failure.DEFINITION_INVALID,
                        definition == null ? "Nametag definition " + definitionId + " does not exist" : definition.error);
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
            return failure(false, Failure.WRONG_THREAD, "Nametag operations require the Bukkit primary thread");
        }
        if (!running) {
            return failure(false, Failure.STOPPED, "Nametag runtime is stopped");
        }
        if (!mounts.available()) {
            return failure(false, Failure.TARGET_UNAVAILABLE, "Client nametag attachments require the packet runtime");
        }
        if (definitionId == null || definitionId.isBlank()) {
            return failure(false, Failure.INVALID_REFERENCE, "A nametag definition ID is required");
        }
        if (target == null || target.id() == null || target.entityId() < 0) {
            return failure(false, Failure.INVALID_TARGET, "A stable target UUID and client entity ID are required");
        }
        UUID id = target.id();
        String reference = definitionId.trim();
        Binding existing = bindings.get(id);
        if (existing != null && existing.target == target && existing.definitionId.equals(reference)) {
            update(existing, currentCatalog(), false);
            return failure(bindings.get(id) == existing, existing.failure, existing.detail);
        }
        if (!bindings.containsKey(id) && bindings.size() >= MAX_ATTACHMENTS) {
            return failure(false, Failure.LIMIT_REACHED, "The server nametag attachment limit is reached");
        }
        Binding previous = bindings.remove(id);
        if (previous != null) {
            hide(previous);
        }
        Binding binding = new Binding(id, target, reference);
        bindings.put(id, binding);
        update(binding, currentCatalog(), true);
        return failure(bindings.get(id) == binding, binding.failure, binding.detail);
    }

    @Override
    public Result detach(UUID targetId) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Nametag operations require the Bukkit primary thread");
        }
        Player player = targetId == null ? null : Bukkit.getPlayer(targetId);
        if (player != null) {
            if (!running) {
                return failure(false, Failure.STOPPED, "Nametag runtime is stopped");
            }
            Result saved = saveChoice(player, "");
            if (!saved.successful()) {
                return saved;
            }
            release(targetId);
            return failure(false, Failure.NONE, "");
        }
        return release(targetId);
    }

    private Result release(UUID targetId) {
        Binding binding = bindings.remove(targetId);
        if (binding == null) {
            return failure(false, Failure.NOT_ATTACHED, "The target has no nametag attachment");
        }
        hide(binding);
        return failure(false, Failure.NONE, "");
    }

    @Override
    public Result automatic(Player player) {
        if (!Bukkit.isPrimaryThread()) {
            return failure(false, Failure.WRONG_THREAD, "Nametag operations require the Bukkit primary thread");
        }
        if (!running) {
            return failure(false, Failure.STOPPED, "Nametag runtime is stopped");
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
            return failure(false, Failure.NONE, "Automatic selection is saved. Nametag definitions are refreshing");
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
                .filter(definition -> player.hasPermission(definition.permission())).map(NametagDefinition::id).findFirst().orElse("");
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
        boolean visible = binding.display != null;
        return Optional.of(new Attachment(binding.id, binding.definitionId, visible, visible && binding.target.hidesName(), binding.failure, binding.detail));
    }

    @Override
    public DefinitionResult definition(String definitionId) {
        if (!Bukkit.isPrimaryThread()) {
            return new DefinitionResult(null, Failure.WRONG_THREAD, "Nametag operations require the Bukkit primary thread");
        }
        if (!running) {
            return new DefinitionResult(null, Failure.STOPPED, "Nametag runtime is stopped");
        }
        if (definitionId == null || definitionId.isBlank()) {
            return new DefinitionResult(null, Failure.INVALID_REFERENCE, "A nametag definition ID is required");
        }
        Catalog current = currentCatalog();
        if (current == null) {
            requestCapture();
            return new DefinitionResult(null, Failure.RESOURCES_PENDING, "Nametag definitions are refreshing");
        }
        Definition definition = current.definitions.get(definitionId.trim());
        if (definition == null) {
            return new DefinitionResult(null, Failure.DEFINITION_MISSING, "Nametag definition " + definitionId + " does not exist");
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
        if (tick % 20 == 0) {
            removeDisplays();
        }
        Catalog current = currentCatalog();
        if (current == null && tick % 20 == 1) {
            requestCapture();
        }
        if (current != null && (selectedCatalog != current || tick % 20 == 1)) {
            selectedCatalog = current;
            for (PlayerChoice player : List.copyOf(players.values())) {
                try {
                    select(player, current);
                } catch (RuntimeException exception) {
                    report("select player nametag", exception);
                }
            }
        }
        for (Binding binding : List.copyOf(bindings.values())) {
            update(binding, current, false);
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
                    report("capture nametag definitions", exception);
                } finally {
                    captureQueued.set(false);
                    if (running && change != changes.get()) {
                        requestCapture();
                    }
                }
            });
        } catch (RuntimeException exception) {
            captureQueued.set(false);
            report("schedule nametag definitions", exception);
        }
    }

    private void capture(long change) {
        if (!running) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Nametag resource capture requires an IO executor");
        }
        long generation = storage.snapshotGeneration();
        ResourceSnapshot definitions = storage.readSnapshot(NametagDefinition.TYPE);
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
        Catalog admitted = new Catalog(generation, change, Map.copyOf(prepared), Map.copyOf(preparedTexts), automatic);
        catalog.set(admitted);
        if (!running || change != changes.get() || generation != storage.snapshotGeneration()) {
            catalog.compareAndSet(admitted, null);
        }
    }

    private Definition prepare(ResourceSnapshotValue value) {
        try {
            NametagDefinition definition = NametagDefinition.from(value.value());
            return new Definition(value.stamp(), definition, String.join("\n", definition.lines()), "");
        } catch (RuntimeException exception) {
            return new Definition(value.stamp(), null, "", detail(exception));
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
        try {
            Position position = binding.target.position();
            if (!running || bindings.get(binding.id) != binding) {
                return;
            }
            if (position == null || position.location() == null || position.location().getWorld() == null) {
                bindings.remove(binding.id, binding);
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The target is no longer available");
                return;
            }
            binding.location = position.location();
            if (current == null) {
                suspend(binding, Failure.RESOURCES_PENDING, "Nametag definitions are refreshing");
                return;
            }
            Definition prepared = current.definitions.get(binding.definitionId);
            if (prepared == null) {
                suspend(binding, Failure.DEFINITION_MISSING, "Nametag definition " + binding.definitionId + " does not exist");
                return;
            }
            if (prepared.value == null) {
                suspend(binding, Failure.DEFINITION_INVALID, prepared.error);
                return;
            }
            NametagDefinition definition = prepared.value;
            if (!definition.enabled()) {
                suspend(binding, Failure.DEFINITION_DISABLED, "Nametag definition " + binding.definitionId + " is disabled");
                return;
            }
            Location location = position.location();
            World world = location.getWorld();
            if (Bukkit.getWorld(world.getUID()) != world || !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
                suspend(binding, Failure.TARGET_UNAVAILABLE, "The target world or chunk is unloaded");
                return;
            }
            location.add(0, position.height(), 0);
            if (!Double.isFinite(location.getX()) || !Double.isFinite(location.getY()) || !Double.isFinite(location.getZ()) || !Double.isFinite(position.height())) {
                suspend(binding, Failure.INVALID_TARGET, "The target location and height must be finite");
                return;
            }
            if (binding.display != null && (!binding.display.isValid() || binding.display.getWorld() != world)) {
                hide(binding);
            }
            boolean definitionChanged = binding.definition != prepared;
            boolean changed = definitionChanged || binding.catalog != current;
            if (immediate || changed || tick >= binding.refreshAt) {
                binding.refreshAt = tick + definition.refreshTicks();
                binding.definition = prepared;
                binding.catalog = current;
                Component component;
                try {
                    State state = binding.target.capture();
                    if (state == null) {
                        suspend(binding, Failure.TARGET_UNAVAILABLE, "The target is no longer available");
                        return;
                    }
                    component = render(binding, prepared, current, state);
                } catch (RuntimeException exception) {
                    suspend(binding, Failure.RENDER_FAILED, detail(exception));
                    return;
                }
                if (!running || bindings.get(binding.id) != binding) {
                    return;
                }
                if (current != currentCatalog()) {
                    suspend(binding, Failure.RESOURCES_PENDING, "Nametag definitions are refreshing");
                    return;
                }
                if (binding.display == null) {
                    if (removals.containsKey(binding.id) || removals.size() >= MAX_ATTACHMENTS) {
                        suspend(binding, Failure.SPAWN_FAILED, "Previous nametag displays are awaiting removal");
                        return;
                    }
                    try {
                        binding.display = world.spawn(location, TextDisplay.class, display -> {
                            binding.display = display;
                            display.setPersistent(false);
                            display.setInvulnerable(true);
                            display.setGravity(false);
                            display.setVisibleByDefault(false);
                            configure(display, definition);
                            display.text(component);
                        });
                    } catch (RuntimeException exception) {
                        suspend(binding, Failure.SPAWN_FAILED, detail(exception));
                        return;
                    }
                    if (binding.display == null || !binding.display.isValid()) {
                        suspend(binding, Failure.SPAWN_FAILED, "The server rejected the nametag display");
                        return;
                    }
                } else {
                    if (definitionChanged) {
                        configure(binding.display, definition);
                    }
                    if (!component.equals(binding.shown)) {
                        binding.display.text(component);
                    }
                }
                binding.shown = component;
                setVisible(binding, true);
                binding.failure = Failure.NONE;
                binding.detail = "";
            }
            if (binding.display != null) {
                Location previous = binding.display.getLocation();
                if ((previous.getBlockX() >> 4 != location.getBlockX() >> 4 || previous.getBlockZ() >> 4 != location.getBlockZ() >> 4
                    || previous.distanceSquared(location) >= 64) && !binding.display.teleport(location)) {
                    suspend(binding, Failure.TARGET_UNAVAILABLE, "The server rejected the nametag tracking location");
                    return;
                }
                mounts.sync(binding.target, binding.display);
            }
            if (current != currentCatalog()) {
                suspend(binding, Failure.RESOURCES_PENDING, "Nametag definitions are refreshing");
            }
        } catch (RuntimeException exception) {
            suspend(binding, Failure.TARGET_UNAVAILABLE, detail(exception));
        }
    }

    private Component render(Binding binding, Definition definition, Catalog current, State state) {
        String expanded = expand(definition.source, ANIMATION, current, state, true);
        expanded = expand(expanded, RESOURCE, current, state, false);
        List<String> protectedReferences = new ArrayList<>();
        Matcher references = TEXT_REFERENCE.matcher(expanded);
        expanded = references.replaceAll(match -> {
            protectedReferences.add(match.group());
            return "\uE000" + (protectedReferences.size() - 1) + "\uE001";
        });
        String resolved = text.renderPlain(expanded, state.subject(), null, System.currentTimeMillis());
        for (int index = 0; index < protectedReferences.size(); index++) {
            resolved = resolved.replace("\uE000" + index + "\uE001", protectedReferences.get(index));
        }
        boundedText(resolved.length());
        Map<String, String> values = Map.of(
            "entity_name", state.entityName(), "entity_uuid", binding.id.toString(), "player_name", state.playerName(),
            "health", number(state.health()), "max_health", number(state.maxHealth()));
        Map<String, String> tokens = new HashMap<>();
        Matcher targetTokens = TARGET_TOKEN.matcher(resolved);
        long length = resolved.length();
        while (targetTokens.find()) {
            String value = values.get(targetTokens.group(1));
            tokens.putIfAbsent(targetTokens.group(1), value);
            length += value.length() - targetTokens.group().length();
            boundedText(length);
        }
        ReTextService.HeadContext heads = text.heads(resolved, state.subject(), values);
        if (resolved.equals(binding.resolved) && tokens.equals(binding.tokens) && heads.stamp().equals(binding.headStamp) && binding.component != null) {
            return binding.component;
        }
        Component component = text.parse(resolved, false, heads.resolver()).replaceText(builder -> builder.match(TARGET_TOKEN)
            .replacement((match, ignored) -> Component.text(tokens.get(match.group(1)))));
        binding.resolved = resolved;
        binding.tokens = Map.copyOf(tokens);
        binding.headStamp = heads.stamp();
        binding.component = component;
        return component;
    }

    private String expand(String source, Pattern pattern, Catalog current, State state, boolean animation) {
        long[] length = {source.length()};
        return pattern.matcher(source).replaceAll(match -> {
            Text resource = current.texts.get(match.group(1));
            if (resource == null) {
                resource = current.texts.get(match.group(1).toLowerCase(Locale.ROOT));
            }
            String replacement = resource == null ? null : animation && resource.animation != null
                ? resource.animation.frame(state.subject(), null, System.currentTimeMillis()) : !animation ? resource.literal : null;
            if (replacement != null) {
                length[0] += replacement.length() - match.group().length();
                boundedText(length[0]);
            }
            return Matcher.quoteReplacement(replacement == null ? match.group() : replacement);
        });
    }

    private void configure(TextDisplay display, NametagDefinition definition) {
        display.setBillboard(Display.Billboard.valueOf(definition.billboard().toUpperCase(Locale.ROOT)));
        display.setAlignment(TextDisplay.TextAlignment.valueOf(definition.alignment().toUpperCase(Locale.ROOT)));
        display.setLineWidth(definition.lineWidth());
        display.setBackgroundColor(Color.fromARGB((int) Long.parseLong(definition.backgroundColor().substring(1), 16)));
        display.setDefaultBackground(false);
        display.setShadowed(definition.textShadow());
        display.setSeeThrough(definition.seeThrough());
        display.setViewRange((float) (definition.viewRange() / 64.0));
        display.setTransformation(new Transformation(new Vector3f(0, (float) definition.offsetY(), 0), new Quaternionf(),
            new Vector3f((float) definition.scale()), new Quaternionf()));
        display.setTeleportDuration(0);
    }

    private void suspend(Binding binding, Failure failure, String detail) {
        hide(binding);
        binding.failure = failure;
        binding.detail = detail;
    }

    private void hide(Binding binding) {
        TextDisplay display = binding.display;
        binding.display = null;
        binding.shown = null;
        binding.refreshAt = tick;
        if (display != null) {
            mounts.remove(display);
            try {
                display.remove();
            } catch (RuntimeException exception) {
                removals.put(binding.id, display);
                report("remove nametag display", exception);
            }
        }
        try {
            setVisible(binding, false);
        } catch (RuntimeException exception) {
            report("restore target name visibility", exception);
        }
    }

    private void setVisible(Binding binding, boolean visible) {
        if (binding.visible != visible) {
            binding.visible = visible;
            binding.target.visible(visible);
        }
    }

    private void removeDisplays() {
        for (Map.Entry<UUID, TextDisplay> entry : List.copyOf(removals.entrySet())) {
            try {
                entry.getValue().remove();
                removals.remove(entry.getKey(), entry.getValue());
            } catch (RuntimeException exception) {
                report("remove nametag display", exception);
            }
        }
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
        mounts.forget(event.getPlayer().getUniqueId());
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
            throw new IllegalArgumentException("Resolved nametag text exceeds " + MAX_TEXT + " characters");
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
            throw new IllegalStateException("Nametag operations require the Bukkit primary thread");
        }
    }

    private record Definition(AssetStamp stamp, NametagDefinition value, String source, String error) {
    }

    private record Text(AssetStamp stamp, ReTextTemplate animation, String literal) {
    }

    private record Catalog(long generation, long change, Map<String, Definition> definitions, Map<String, Text> texts, List<Definition> automatic) {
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
        private Catalog catalog;
        private Component component;
        private Component shown;
        private String resolved;
        private Map<String, String> tokens;
        private Object headStamp;
        private long refreshAt;
        private boolean visible;
        private Failure failure = Failure.RESOURCES_PENDING;
        private String detail = "Nametag definitions are refreshing";

        private Binding(UUID id, Target target, String definitionId) {
            this.id = id;
            this.target = target;
            this.definitionId = definitionId;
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
