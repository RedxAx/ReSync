package restudio.resync.customcontent;

import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.Block;
import org.bukkit.entity.Animals;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import restudio.flow.data.CustomAbilityBinding;
import restudio.flow.data.CustomContentGraphAdapter;
import restudio.flow.data.CustomContentDefinition;
import restudio.flow.data.CustomTriggerRule;
import restudio.flow.data.FlowConnection;
import restudio.flow.data.FlowGraph;
import restudio.flow.data.FlowNode;
import restudio.resync.Log;
import restudio.resync.api.OptionCatalogItem;
import restudio.resync.api.OptionCatalogCapture;
import restudio.resync.diagnostics.BoundedDiagnosticDeduplicator;
import restudio.resync.flow.FlowExecutor;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.CompiledRuntimeValueCodec;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;
import restudio.resync.flow.type.TypedValue;
import restudio.resync.modules.flow.FlowResourceMutationStamp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public class CustomContentService implements Listener {
    private static final TypeExpr ITEMSTACK = TypeExpr.named(TypeReference.of("builtin", "itemstack"));
    private static final int MAX_CATALOG_ITEMS = 32768;
    private static final long MAX_CATALOG_BYTES = 67_108_864L;
    private final CustomContentStorage contentStorage;
    private final FlowStorage flowStorage;
    private final FlowExecutor executor;
    private volatile CustomContentExecution compiledExecution;
    private final Map<String, CustomContentProvider> providers = new ConcurrentHashMap<>();
    private volatile List<CustomContentProvider> historyCandidates = List.of();
    private final Set<Listener> providerListeners = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, Long> cooldowns = new ConcurrentHashMap<>();
    private final Map<String, Integer> tickActivations = new ConcurrentHashMap<>();
    private final Map<String, CompiledContentDefinition> compiledDefinitions = new ConcurrentHashMap<>();
    private final BoundedDiagnosticDeduplicator reportedDispatchFailures = new BoundedDiagnosticDeduplicator(1024);
    private final VanillaContentProvider vanillaProvider;
    private final CustomContentItemReconciler itemReconciler;
    private final ServerId serverId;
    private ItemCatalog itemCatalog;
    private long providerGeneration;
    private boolean catalogClosed;
    private long currentTick;

    public CustomContentService(CustomContentStorage contentStorage, FlowStorage flowStorage, FlowExecutor executor) {
        this(contentStorage, flowStorage, executor, new ItemAttributeSchemaService());
    }

    public CustomContentService(CustomContentStorage contentStorage, FlowStorage flowStorage, FlowExecutor executor, ItemAttributeSchemaService attributeSchemaService) {
        this(contentStorage, flowStorage, executor, attributeSchemaService, null);
    }

    public CustomContentService(CustomContentStorage contentStorage, FlowStorage flowStorage, FlowExecutor executor,
                                ItemAttributeSchemaService attributeSchemaService, ServerId serverId) {
        this.contentStorage = contentStorage;
        this.flowStorage = flowStorage;
        this.executor = executor;
        this.serverId = serverId;
        Path activeRoot = contentStorage.getAssetsPath().getParent();
        this.vanillaProvider = new VanillaContentProvider(contentStorage.getPlugin(), attributeSchemaService, activeRoot, this::blockMaterial);
        this.itemReconciler = new CustomContentItemReconciler(contentStorage, this);
        registerProvider(vanillaProvider);
        if (Bukkit.getPluginManager().getPlugin("Nexo") != null) {
            registerProvider(new NexoContentProvider(contentStorage, vanillaProvider));
        }
    }

    public synchronized void registerProvider(CustomContentProvider provider) {
        if (catalogClosed) throw new IllegalStateException("Item catalog has stopped");
        if (provider != null && provider.getId() != null) {
            String id = provider.getId().toLowerCase(Locale.ROOT);
            CustomContentProvider previous = providers.get(id);
            if (previous != provider) {
                bindProviderListener(provider);
                providers.put(id, provider);
                refreshHistoryProviders();
                unbindProviderListener(previous);
            }
            invalidateItemCatalog();
        }
    }

    private void bindProviderListener(CustomContentProvider provider) {
        if (!(provider instanceof Listener listener) || providerListeners.contains(listener)) return;
        try {
            Bukkit.getPluginManager().registerEvents(listener, contentStorage.getPlugin());
            providerListeners.add(listener);
        } catch (RuntimeException | Error failure) {
            HandlerList.unregisterAll(listener);
            throw failure;
        }
    }

    private void unbindProviderListener(CustomContentProvider provider) {
        if (provider instanceof Listener listener && providerListeners.contains(listener)
            && providers.values().stream().noneMatch(current -> current == provider)) {
            HandlerList.unregisterAll(listener);
            providerListeners.remove(listener);
        }
    }

    public boolean hasProvider(String providerId) {
        return providerId != null && providers.containsKey(providerId.toLowerCase(Locale.ROOT));
    }

    public boolean hasExternalProviders() {
        return providers.size() > 1;
    }

    public synchronized void unregisterProvider(String providerId) {
        if (providerId != null) {
            CustomContentProvider removed = providers.remove(providerId.toLowerCase(Locale.ROOT));
            if (removed != null) refreshHistoryProviders();
            unbindProviderListener(removed);
            invalidateItemCatalog();
        }
    }

    public Map<String, String> placedBlocks() { return vanillaProvider.getPlacedBlocks(); }

    private void refreshHistoryProviders() {
        historyCandidates = providers.values().stream().filter(provider -> provider != vanillaProvider && !(provider instanceof ExternalContentProvider))
            .sorted(Comparator.comparing(CustomContentProvider::getId)).toList();
    }

    public List<CustomContentProvider> historyProviders() {
        var candidates = historyCandidates;
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i).isAvailable()) continue;
            var active = new ArrayList<>(candidates.subList(0, i));
            for (int j = i + 1; j < candidates.size(); j++) {
                var provider = candidates.get(j);
                if (provider.isAvailable()) active.add(provider);
            }
            return List.copyOf(active);
        }
        return candidates;
    }

    public record Placement(String provider, String id) {}

    public Placement placement(Location location, String id) {
        if (!vanillaProvider.matchesPlacement(location, id)) return null;
        var definition = contentStorage.get(id);
        if (definition == null) return new Placement("vanilla", id);
        String provider = definition.getProvider();
        String external = definition.getExternalId();
        return new Placement(provider == null || provider.isBlank() ? "vanilla" : provider,
            external == null || external.isBlank() ? id : external);
    }

    public List<String> getAvailableProviderIds() {
        return providers.values().stream()
            .filter(CustomContentProvider::isAvailable)
            .map(CustomContentProvider::getId)
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
    }

    public boolean isProviderAvailable(String providerId) {
        if (providerId == null) {
            return false;
        }
        CustomContentProvider provider = providers.get(providerId.toLowerCase(Locale.ROOT));
        return provider != null && provider.isAvailable();
    }

    public synchronized List<String> getProviderOptionIds(String providerId, String catalog) {
        ProviderCatalog options = providerCatalog(providerId, catalog);
        return options == null ? List.of() : options.ids();
    }

    public synchronized List<OptionCatalogItem> getProviderOptionCatalog(String providerId, String catalog) {
        ProviderCatalog options = providerCatalog(providerId, catalog);
        return options == null ? List.of() : options.items();
    }

    public synchronized OptionCatalogCapture providerOptionCatalogCapture(String providerId, String catalog) {
        ProviderCatalog options = providerCatalog(providerId, catalog);
        return options == null ? new OptionCatalogCapture("server:custom_content:asset:empty", List.of(), "available", "") : options.capture();
    }

    private ProviderCatalog providerCatalog(String providerId, String catalog) {
        if (providerId == null || catalog == null) {
            return null;
        }
        CustomContentProvider provider = providers.get(providerId.toLowerCase(Locale.ROOT));
        if (provider == null || !provider.isAvailable()) {
            return null;
        }
        return residentItemCatalog().providers().get(providerId.toLowerCase(Locale.ROOT) + ":" + catalog.toLowerCase(Locale.ROOT));
    }

    public List<OptionCatalogItem> recipeItemCatalog() {
        return recipeItemCatalogCapture().items();
    }

    public List<OptionCatalogItem> recipeItemCatalogForProjection() {
        return recipeItemCatalogCapture().items();
    }

    public synchronized List<OptionCatalogItem> providerRecipeItemCatalog() {
        return residentItemCatalog().providerItems();
    }

    public synchronized List<String> recipeItemCatalogValues() {
        return residentItemCatalog().values();
    }

    public synchronized OptionCatalogCapture itemCatalogCapture() {
        return residentItemCatalog().typed();
    }

    public synchronized OptionCatalogCapture recipeItemCatalogCapture() {
        return residentItemCatalog().recipe();
    }

    public synchronized ItemRevision itemRevision() {
        ItemCatalogIdentity identity = itemCatalogIdentity();
        Map<String, ProviderRevision> revisions = new LinkedHashMap<>();
        identity.providers().forEach(state -> revisions.put(state.provider().getId(), new ProviderRevision(state.available(), state.revision())));
        return new ItemRevision(identity.storage(), identity.generation(), Map.copyOf(revisions));
    }

    public record ProviderRevision(boolean available, long revision) {
    }

    public record ItemRevision(CustomContentStorage.ItemCatalogStamp storage, long generation, Map<String, ProviderRevision> providers) {
    }

    public synchronized void invalidateItemCatalog() {
        providerGeneration++;
        itemCatalog = null;
    }

    public synchronized void closeItemCatalog() {
        catalogClosed = true;
        providerListeners.forEach(HandlerList::unregisterAll);
        providerListeners.clear();
        invalidateItemCatalog();
    }

    @EventHandler
    public void onItemResourcesReloaded(ServerResourcesReloadedEvent event) {
        invalidateItemCatalog();
    }

    @EventHandler
    public void onItemProviderEnabled(PluginEnableEvent event) {
        invalidateItemCatalog();
    }

    @EventHandler
    public void onItemProviderDisabled(PluginDisableEvent event) {
        invalidateItemCatalog();
    }

    private ItemCatalog residentItemCatalog() {
        if (catalogClosed) throw new IllegalStateException("Item catalog has stopped");
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Item catalog capture requires the server thread");
        ensureNexoProvider();
        for (int attempt = 0; attempt < 3; attempt++) {
            ItemCatalogIdentity identity = itemCatalogIdentity();
            if (itemCatalog != null && itemCatalog.identity().equals(identity)) return itemCatalog;
            List<CustomContentDefinition> definitions = contentStorage.readRuntimeDataCategoryProjection().definitions();
            ItemCatalog candidate = buildItemCatalog(identity, definitions);
            if (identity.equals(itemCatalogIdentity())) {
                itemCatalog = candidate;
                return candidate;
            }
        }
        throw new IllegalStateException("Item catalog changed during capture");
    }

    private ItemCatalogIdentity itemCatalogIdentity() {
        List<ProviderState> states = providers.values().stream()
            .sorted(Comparator.comparing(CustomContentProvider::getId, String.CASE_INSENSITIVE_ORDER))
            .map(provider -> {
                boolean available = provider.isAvailable();
                return new ProviderState(provider, available, available ? provider.itemCatalogRevision() : 0L);
            }).toList();
        return new ItemCatalogIdentity(contentStorage.readItemCatalogStamp(), providerGeneration, states);
    }

    private ItemCatalog buildItemCatalog(ItemCatalogIdentity identity, List<CustomContentDefinition> definitions) {
        List<OptionCatalogItem> recipe = new ArrayList<>();
        List<OptionCatalogItem> typed = new ArrayList<>();
        Set<String> values = new LinkedHashSet<>();
        Map<String, ProviderCatalog> providerCatalogs = new LinkedHashMap<>();
        long bytes = 0L;
        String revision = identity.storage().root() + ":" + identity.storage().bindingGeneration() + ":" + identity.storage().sequence()
            + ":" + identity.generation() + ":" + identity.providers().stream()
                .map(state -> state.provider().getId() + "=" + state.available() + ":" + state.revision()).toList();
        for (CustomContentDefinition definition : definitions) {
            if (definition == null || definition.getId() == null || definition.getId().isBlank() || !definition.isEnabled()) continue;
            String type = definition.getType() != null ? definition.getType().toLowerCase(Locale.ROOT) : "";
            if (!Set.of("item", "armor", "block", "projectile").contains(type)) continue;
            String label = definition.getDisplayName() != null && !definition.getDisplayName().isBlank()
                ? definition.getDisplayName() : definition.getId();
            bytes += addCatalogItem(recipe, typed, values, "content:" + definition.getId(), label, type, "ReSync",
                definition.getProvider(), createItemFromDefinition(definition, 1));
            requireCatalogBounds(typed.size(), bytes);
        }
        for (ProviderState state : identity.providers()) {
            if (!state.available()) continue;
            CustomContentProvider provider = state.provider();
            List<String> itemIds = List.copyOf(provider.itemIds());
            List<String> armorIds = List.copyOf(provider.armorIds());
            List<String> blockIds = List.copyOf(provider.blockIds());
            List<String> furnitureIds = List.copyOf(provider.furnitureIds());
            Set<String> ids = new LinkedHashSet<>(itemIds);
            ids.addAll(armorIds);
            ids.addAll(blockIds);
            ids.addAll(furnitureIds);
            Map<String, Map<String, Object>> previews = new LinkedHashMap<>();
            for (String id : ids) {
                if (id == null || id.isBlank()) continue;
                int before = recipe.size();
                bytes += addCatalogItem(recipe, typed, values, "provider:" + provider.getId().toLowerCase(Locale.ROOT) + ":" + id,
                    id, "Item From " + formatMaterialLabel(provider.getId()), "Providers", provider.getId(), provider.createExternalItem(id, 1));
                if (recipe.size() != before) {
                    previews.put(id, recipe.getLast().metadata());
                }
                requireCatalogBounds(typed.size(), bytes);
            }
            Set<String> blocks = new LinkedHashSet<>(blockIds);
            blocks.addAll(furnitureIds);
            Map<String, List<String>> catalogs = Map.of("item", itemIds, "items", itemIds, "projectile", itemIds, "projectiles", itemIds,
                "armor", armorIds, "block", List.copyOf(blocks), "blocks", List.copyOf(blocks), "furniture", furnitureIds);
            catalogs.forEach((catalog, selectedIds) -> {
                List<OptionCatalogItem> selected = selectedIds.stream().filter(previews::containsKey).map(id -> {
                    Map<String, Object> metadata = new LinkedHashMap<>(previews.get(id));
                    metadata.remove("reference");
                    metadata.remove("group");
                    metadata.put("aliases", List.of(id, id.replace('_', ' ')));
                    metadata.put("owner", provider.getId());
                    metadata.put("contentType", catalog);
                    return new OptionCatalogItem(id, id, formatMaterialLabel(catalog) + " provided by " + provider.getId() + ".", "",
                        formatMaterialLabel(provider.getId()), metadata);
                }).toList();
                List<OptionCatalogItem> projected = selected.stream().map(item -> {
                    Map<String, Object> metadata = new LinkedHashMap<>(item.metadata());
                    metadata.put("source", "server:custom_content:asset");
                    metadata.put("catalog", "custom_content_asset");
                    return new OptionCatalogItem(item.value(), item.label(), item.description(), item.icon(), item.group(), metadata);
                }).toList();
                providerCatalogs.put(provider.getId().toLowerCase(Locale.ROOT) + ":" + catalog,
                    new ProviderCatalog(selected, selected.stream().map(OptionCatalogItem::value).toList(),
                        new OptionCatalogCapture("server:custom_content:asset:" + provider.getId().toLowerCase(Locale.ROOT) + ":" + catalog + ":" + revision,
                            projected, "available", "")));
            });
        }
        for (Material material : Material.values()) {
            if (!material.isItem() || material.isAir() || material.isLegacy()) continue;
            String value = material.name().toLowerCase(Locale.ROOT);
            bytes += addCatalogItem(recipe, typed, values, value, formatMaterialLabel(value), "Vanilla Item", "Vanilla", "vanilla", new ItemStack(material));
            requireCatalogBounds(typed.size(), bytes);
        }
        Comparator<OptionCatalogItem> order = Comparator.comparingInt((OptionCatalogItem item) -> recipeItemGroupRank(item.group()))
            .thenComparing(OptionCatalogItem::label, String.CASE_INSENSITIVE_ORDER);
        recipe.sort(order);
        typed.sort(order);
        Map<TypedValue, OptionCatalogItem> choices = new LinkedHashMap<>();
        typed.forEach(item -> choices.putIfAbsent(item.typedValue(), item));
        return new ItemCatalog(identity,
            new OptionCatalogCapture("server:custom_content:recipe_item:" + revision, recipe, "available", ""),
            new OptionCatalogCapture("server:custom_content:itemstack:" + revision, List.copyOf(choices.values()), "available", ""), Map.copyOf(providerCatalogs),
            recipe.stream().map(OptionCatalogItem::value).toList(), recipe.stream().filter(item -> "Providers".equals(item.group())).toList());
    }

    private long addCatalogItem(List<OptionCatalogItem> recipe, List<OptionCatalogItem> typed, Set<String> values,
                                String value, String label, String description, String group, String provider, ItemStack supplied) {
        if (supplied == null || supplied.getType().isAir() || supplied.getAmount() < 1 || !values.add(value)) return 0L;
        ItemStack stack = supplied.clone();
        stack.setAmount(1);
        Map<String, Object> metadata = new LinkedHashMap<>(ItemStackPreviewMetadata.fromStack(stack));
        metadata.put("provider", provider != null && !provider.isBlank() ? provider.toLowerCase(Locale.ROOT) : "vanilla");
        metadata.put("available", true);
        metadata.put("reference", value);
        metadata.put("group", group);
        recipe.add(new OptionCatalogItem(value, label, description, "", group, metadata));
        TypedValue literal = CompiledRuntimeValueCodec.encode(serverId, ITEMSTACK, stack);
        typed.add(new OptionCatalogItem(value, label, description, "", group, metadata, literal));
        Map<?, ?> snapshot = (Map<?, ?>) literal.value();
        return ((String) snapshot.get("data")).length();
    }

    private void requireCatalogBounds(int items, long bytes) {
        if (items > MAX_CATALOG_ITEMS || bytes > MAX_CATALOG_BYTES) throw new IllegalStateException("Item catalog exceeds its supported size");
    }

    private record ProviderState(CustomContentProvider provider, boolean available, long revision) {
    }

    private record ItemCatalogIdentity(CustomContentStorage.ItemCatalogStamp storage, long generation, List<ProviderState> providers) {
    }

    private record ProviderCatalog(List<OptionCatalogItem> items, List<String> ids, OptionCatalogCapture capture) {
    }

    private record ItemCatalog(ItemCatalogIdentity identity, OptionCatalogCapture recipe, OptionCatalogCapture typed,
                               Map<String, ProviderCatalog> providers, List<String> values, List<OptionCatalogItem> providerItems) {
    }

    private void ensureNexoProvider() {
        if (providers.containsKey("nexo")) {
            return;
        }
        if (Bukkit.getPluginManager().getPlugin("Nexo") != null) {
            registerProvider(new NexoContentProvider(contentStorage, vanillaProvider));
        }
    }

    private static int recipeItemGroupRank(String group) {
        if (group == null) {
            return 2;
        }
        return switch (group.toLowerCase(Locale.ROOT)) {
            case "resync" -> 0;
            case "providers", "nexo" -> 1;
            default -> 2;
        };
    }

    private static String formatMaterialLabel(String material) {
        String cleaned = material.replace('_', ' ').toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder();
        for (String part : cleaned.split("\\s+")) {
            if (part.isBlank()) {
                continue;
            }
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            builder.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) {
                builder.append(part.substring(1));
            }
        }
        return builder.isEmpty() ? material : builder.toString();
    }

    public CustomContentProvider providerFor(CustomContentDefinition definition) {
        CustomContentProvider provider = availableProviderFor(definition);
        return provider != null ? provider : vanillaProvider;
    }

    public CustomContentProvider availableProviderFor(CustomContentDefinition definition) {
        String providerId = definition != null && definition.getProvider() != null ? definition.getProvider() : "vanilla";
        CustomContentProvider provider = providers.get(providerId.toLowerCase(Locale.ROOT));
        if (provider == null || !provider.isAvailable()) {
            return null;
        }
        return provider;
    }

    public boolean canCreateAuthoritativeItem(CustomContentDefinition definition) {
        return availableProviderFor(definition) != null;
    }

    public ItemStack createItem(String contentId, int amount) {
        CustomContentDefinition definition = contentStorage.get(contentId);
        return createItemFromDefinition(definition, amount);
    }

    ItemStack createItemFromDefinition(CustomContentDefinition definition, int amount) {
        if (definition == null || !definition.isEnabled()) {
            return null;
        }
        CustomContentProvider provider = availableProviderFor(definition);
        return provider == null ? null : provider.createItem(definition, amount);
    }

    public void reconcileContentItems(String contentId) {
        itemReconciler.reconcileContent(contentId);
    }

    public void reconcileAllItems() {
        itemReconciler.reconcileAll();
    }

    public void clearContentItems(String contentId) {
        itemReconciler.clearContent(contentId);
    }

    public void reconcilePlayerItems(Player player) {
        itemReconciler.reconcilePlayer(player);
    }

    public void reconcileInventoryItems(Inventory inventory) {
        itemReconciler.reconcileInventory(inventory);
    }

    public void reconcileChunkItems(Chunk chunk) {
        itemReconciler.reconcileChunk(chunk);
    }

    public ItemStack createReferencedItem(String reference, int amount) {
        if (reference == null || reference.isBlank()) {
            return null;
        }
        if (reference.startsWith("content:")) {
            return createItem(reference.substring("content:".length()), amount);
        }
        ProviderReference providerReference = parseProviderReference(reference);
        if (providerReference != null) {
            return createProviderReferencedItem(providerReference, amount);
        }
        Material material = Material.matchMaterial(reference);
        return material != null && material.isItem() && !material.isAir() ? new ItemStack(material, Math.max(1, amount)) : null;
    }

    public boolean matchesItemReference(ItemStack item, String reference) {
        if (item == null || reference == null || reference.isBlank()) {
            return false;
        }
        if (reference.startsWith("content:")) {
            return reference.substring("content:".length()).equalsIgnoreCase(identifyItem(item));
        }
        ProviderReference providerReference = parseProviderReference(reference);
        if (providerReference != null) {
            return matchesProviderItemReference(item, providerReference);
        }
        Material material = Material.matchMaterial(reference);
        return material != null && item.getType() == material;
    }

    public boolean matchesBlockReference(Location location, String reference) {
        if (location == null || reference == null || reference.isBlank()) {
            return false;
        }
        if (reference.startsWith("content:")) {
            return reference.substring("content:".length()).equalsIgnoreCase(identifyBlock(location));
        }
        ProviderReference providerReference = parseProviderReference(reference);
        if (providerReference != null) {
            return matchesProviderBlockReference(location, providerReference);
        }
        Material material = Material.matchMaterial(reference);
        return material != null && location.getBlock().getType() == material;
    }

    private ItemStack createProviderReferencedItem(ProviderReference reference, int amount) {
        if (reference == null) {
            return null;
        }
        ensureProvider(reference.providerId());
        CustomContentProvider provider = providers.get(reference.providerId().toLowerCase(Locale.ROOT));
        return provider != null && provider.isAvailable() ? provider.createExternalItem(reference.externalId(), amount) : null;
    }

    private boolean matchesProviderItemReference(ItemStack item, ProviderReference reference) {
        if (reference == null) {
            return false;
        }
        ensureProvider(reference.providerId());
        CustomContentProvider provider = providers.get(reference.providerId().toLowerCase(Locale.ROOT));
        return provider != null && provider.isAvailable() && provider.matchesExternalItem(item, reference.externalId());
    }

    private boolean matchesProviderBlockReference(Location location, ProviderReference reference) {
        if (reference == null) {
            return false;
        }
        ensureProvider(reference.providerId());
        CustomContentProvider provider = providers.get(reference.providerId().toLowerCase(Locale.ROOT));
        return provider != null && provider.isAvailable() && provider.matchesExternalBlock(location, reference.externalId());
    }

    private ProviderReference parseProviderReference(String reference) {
        if (reference == null || !reference.startsWith("provider:")) {
            return null;
        }
        String remainder = reference.substring("provider:".length());
        int split = remainder.indexOf(':');
        if (split <= 0 || split >= remainder.length() - 1) {
            return null;
        }
        String providerId = remainder.substring(0, split);
        String externalId = remainder.substring(split + 1);
        if (providerId.isBlank() || externalId.isBlank()) {
            return null;
        }
        return new ProviderReference(providerId, externalId);
    }

    private void ensureProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return;
        }
        if ("nexo".equalsIgnoreCase(providerId)) {
            ensureNexoProvider();
        }
    }

    private record ProviderReference(String providerId, String externalId) {
    }

    public CustomContentProvider.FurnitureHit traceFurniture(Player viewer, Location eye, Vector direction, double blockRange, double entityRange) {
        CustomContentProvider.FurnitureHit nearest = null;
        for (CustomContentProvider provider : providers.values()) {
            if (!provider.isAvailable()) continue;
            var target = provider.traceFurniture(viewer, eye, direction, blockRange, entityRange);
            if (target == null) continue;
            nearest = target;
            double distance = eye.toVector().distance(target.hit().getHitPosition());
            blockRange = Math.min(blockRange, distance);
            entityRange = Math.min(entityRange, distance);
        }
        return nearest;
    }

    public CustomContentProvider.Furniture furniture(ItemDisplay display, Player viewer) {
        for (CustomContentProvider provider : providers.values()) {
            if (!provider.isAvailable()) continue;
            CustomContentProvider.Furniture furniture = provider.furniture(display, viewer);
            if (furniture != null) return furniture;
        }
        return null;
    }

    public String identifyItem(ItemStack item) {
        for (CustomContentProvider provider : providers.values()) {
            if (provider.isAvailable()) {
                String id = provider.identifyItem(item);
                if (id != null && contentStorage.get(id) != null) {
                    return id;
                }
            }
        }
        return null;
    }

    public String itemContentType(ItemStack item) {
        String id = identifyItem(item);
        CustomContentDefinition definition = id != null ? contentStorage.get(id) : null;
        return definition != null && definition.getType() != null
            ? definition.getType().toLowerCase(Locale.ROOT) : "";
    }

    public void setTemporaryBlockCheck(Predicate<Location> check) {
        vanillaProvider.setTemporaryBlockCheck(Objects.requireNonNull(check));
    }

    private Material blockMaterial(String id) {
        CompiledContentDefinition compiled = resident(id);
        return compiled == null ? null : compiled.blockMaterial;
    }

    public String identifyBlock(Location location) {
        if (location == null || !Bukkit.isPrimaryThread() || !location.isWorldLoaded()
            || !location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) return null;
        for (CustomContentProvider provider : providers.values()) {
            if (provider.isAvailable()) {
                String id = provider.identifyBlock(location);
                CompiledContentDefinition compiled = id != null ? resident(id) : null;
                if (compiled != null && "block".equalsIgnoreCase(compiled.definition.getType())) return id;
            }
        }
        return null;
    }

    public String historyBlock(Block block) {
        if (vanillaProvider.getPlacedBlocks().isEmpty() && historyCandidates.isEmpty()) return "";
        Location location = block.getLocation();
        String id = vanillaProvider.identifyBlock(location);
        if (id != null) {
            var placement = placement(location, id);
            if (placement != null) return placement.provider() + ":" + placement.id();
        }
        for (var provider : historyProviders()) {
            if (!provider.carrier(block.getType())) continue;
            var mapping = provider.historicalBlock(location);
            if (mapping != null) return mapping.kind().equals("block") ? provider.getId() + ":" + mapping.id() : "unsupported";
        }
        return "";
    }

    public boolean canRestoreBlock(String reference, BlockData data) {
        int split = reference.indexOf(':');
        if (split < 1) return false;
        String id = reference.substring(split + 1);
        var provider = providers.get(reference.substring(0, split));
        if (provider == null || !provider.isAvailable()) return false;
        if (provider == vanillaProvider) {
            Material expected = blockMaterial(id);
            return expected != null && (data.getMaterial() == expected || data.getPlacementMaterial() == expected);
        }
        return provider.canRestoreBlock(id, data);
    }

    public void restoreHistoryBlock(Location location, String reference, BlockData data) {
        if (!canRestoreBlock(reference, data)) throw new IllegalStateException("Block Provider Changed");
        int split = reference.indexOf(':');
        var provider = providers.get(reference.substring(0, split));
        String id = reference.substring(split + 1);
        if (provider == vanillaProvider) {
            location.getBlock().setBlockData(data, false);
            vanillaProvider.markPlacedBlock(location, contentStorage.get(id));
        } else provider.restoreBlock(location, id, data);
        if (!reference.equals(historyBlock(location.getBlock()))) throw new IllegalStateException("Custom Block Did Not Settle");
    }

    public void removeHistoryBlock(Location location, String reference) {
        if (!reference.equals(historyBlock(location.getBlock()))) throw new IllegalStateException("Block Provider Changed");
        int split = reference.indexOf(':');
        var provider = providers.get(reference.substring(0, split));
        if (provider != vanillaProvider) provider.removeBlock(location, reference.substring(split + 1));
        vanillaProvider.clearPlacedBlock(location);
    }

    public void markPlacedBlock(Location location, CustomContentDefinition definition) {
        providerFor(definition).markPlacedBlock(location, definition);
    }

    public void clearPlacedBlock(Location location) {
        for (CustomContentProvider provider : providers.values()) {
            if (provider.isAvailable()) {
                provider.clearPlacedBlock(location);
            }
        }
    }

    public void clearPlacedBlocks(Collection<Block> blocks) {
        vanillaProvider.clearPlacedBlocks(blocks);
    }

    public void tick() {
        currentTick++;
        tickActivations.clear();
    }

    public void setCompiledExecution(CustomContentExecution execution) {
        compiledExecution = execution;
    }

    public boolean hasBoundTrigger(String contentId, String trigger) {
        if (contentId == null || contentId.isBlank() || trigger == null || trigger.isBlank()) {
            return false;
        }
        CompiledContentDefinition compiled = resident(contentId);
        return compiled != null && compiled.definition.isEnabled()
            && compiled.bindingsByTrigger.containsKey(trigger.toLowerCase(Locale.ROOT));
    }

    public ActivationNeeds activationNeeds(String contentId) {
        CompiledContentDefinition compiled = resident(contentId);
        if (compiled == null || compiled.flows != null) {
            return ActivationNeeds.ALL;
        }
        return ActivationNeeds.fromPins(compiled.consumedStartPins);
    }

    public void dispatch(String contentId, String trigger, Player player, Event event, Map<String, Object> eventVars) {
        dispatchComplete(contentId, trigger, player, event, eventVars);
    }

    public CompletableFuture<Void> dispatchComplete(String contentId, String trigger, Player player, Event event, Map<String, Object> eventVars) {
        if (trigger == null) {
            return CompletableFuture.completedFuture(null);
        }
        CompiledContentDefinition compiled = resident(contentId);
        if (compiled == null || !compiled.definition.isEnabled()) {
            return CompletableFuture.completedFuture(null);
        }
        CustomContentDefinition definition = compiled.definition;
        List<CustomAbilityBinding> bindings = compiled.bindingsByTrigger.getOrDefault(trigger.toLowerCase(Locale.ROOT), List.of());
        List<CompletableFuture<Void>> pending = new ArrayList<>();
        for (CustomAbilityBinding binding : bindings) {
            if (!passes(definition, binding, player, event, eventVars)) {
                continue;
            }
            FlowGraph graph = graphFor(compiled, binding.getFlowId());
            if (graph == null) {
                String message = embeddedTarget(definition, binding.getFlowId())
                    ? "CONTENT_EXECUTION_UNAVAILABLE: Custom content " + contentId + " has no admitted Core execution for ability " + binding.getId()
                    : "FLOW_TARGET_UNRESOLVED: Ability " + binding.getId() + " targets missing flow: " + binding.getFlowId();
                reportDispatchFailure(contentId, trigger, message, null);
                continue;
            }
            Map<String, Object> vars = new HashMap<>();
            if (eventVars != null) {
                vars.putAll(eventVars);
            }
            vars.put("event.content_id", definition.getId());
            vars.put("event.content_type", definition.getType());
            vars.put("event.trigger", trigger);
            vars.put("event.player", player);
            vars.put("event.cancelled", event instanceof Cancellable cancellable && cancellable.isCancelled());
            if (binding.getRule() != null && (binding.getRule().isCancelEvent() || binding.getRule().isConsumeEvent()) && event instanceof Cancellable cancellable) {
                cancellable.setCancelled(true);
                vars.put("event.cancelled", true);
            }
            String customContentStart = findCustomContentStartNode(graph);
            CustomContentExecution runtime = compiledExecution;
            CompletableFuture<Void> execution = runtime == null
                ? CompletableFuture.failedFuture(new IllegalStateException("Custom content compiled execution is unavailable"))
                : runtime.execute(graph, customContentStart != null ? customContentStart : executor.findStartNode(graph), player, event, vars);
            pending.add(execution);
            execution.whenComplete((ignored, failure) -> {
                if (failure == null) {
                    return;
                }
                reportDispatchFailure(contentId, trigger, null, failure);
            });
        }
        return CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new));
    }

    private void reportDispatchFailure(String contentId, String trigger, String message, Throwable failure) {
        String resolvedMessage = dispatchFailureMessage(message, failure);
        String failureKey = contentId + '\u0000' + trigger + '\u0000' + resolvedMessage;
        if (!reportedDispatchFailures.add(failureKey)) {
            return;
        }
        Throwable cause = rootCause(failure);
        if (cause != null) {
            Log.warn("Custom content flow failed for " + contentId + " (" + trigger + "): " + resolvedMessage, cause);
        } else {
            Log.warn("Custom content flow failed for " + contentId + " (" + trigger + "): " + resolvedMessage);
        }
    }

    static String dispatchFailureMessage(String message, Throwable failure) {
        String resolvedMessage = message;
        if (resolvedMessage == null || resolvedMessage.isBlank()) {
            Throwable cause = rootCause(failure);
            resolvedMessage = cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()
                ? cause.getMessage()
                : cause != null ? cause.getClass().getSimpleName() : "Unknown custom content dispatch failure";
        }
        String reason = diagnosticReason(failure);
        if (reason != null && !reason.isBlank() && !reason.equals(resolvedMessage)) {
            return resolvedMessage + ": " + reason;
        }
        return resolvedMessage;
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause != null && cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static String diagnosticReason(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof FlowExecutor.FlowExecutionException execution) {
                Object diagnostics = execution.getDetails().get("diagnostics");
                if (diagnostics instanceof List<?> entries) {
                    for (Object entry : entries) {
                        String reason = diagnosticReason(entry);
                        if (reason != null && !reason.isBlank()) {
                            return reason;
                        }
                    }
                }
            }
            current = current.getCause();
        }
        return "";
    }

    private static String diagnosticReason(Object diagnostic) {
        if (!(diagnostic instanceof Map<?, ?> values)) {
            return "";
        }
        Object evidence = values.get("evidence");
        if (evidence instanceof Map<?, ?> details) {
            Object reason = details.get("reason");
            if (reason != null && !reason.toString().isBlank()) {
                return reason.toString();
            }
        }
        return "";
    }

    private synchronized CompiledContentDefinition resident(String contentId) {
        if (contentId == null || contentId.isBlank()) {
            return null;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            CustomContentExecution runtime = compiledExecution;
            CustomContentExecution.Projection projection = runtime != null ? runtime.projection(contentId) : null;
            FlowResourceMutationStamp stamp = projection != null ? projection.stamp() : null;
            String projectionHash = projectionHash(projection);
            if (stamp == null) {
                stamp = contentStorage.readMutationStamp(contentId);
            }
            if (stamp == null || stamp.deleted()) {
                compiledDefinitions.remove(contentId);
                return null;
            }
            CompiledContentDefinition cached = compiledDefinitions.get(contentId);
            if (cached != null && stamp.equals(cached.stamp) && Objects.equals(projectionHash, cached.projectionHash) && current(cached.flows)) {
                return cached;
            }
            CustomContentDefinition stored = contentStorage.get(contentId);
            if (stored == null) {
                compiledDefinitions.remove(contentId);
                return null;
            }
            FlowStorage.RuntimeObservation flows = flowStorage != null ? flowStorage.observeRuntime().orElse(null) : null;
            CompiledContentDefinition prepared = compiledDefinition(contentId, stored, stamp, flows, projection);
            if (!stamp.equals(contentStorage.readMutationStamp(contentId)) || !current(prepared.flows)
                || runtime != compiledExecution || !Objects.equals(projectionHash, projectionHash(runtime != null ? runtime.projection(contentId) : null))) {
                continue;
            }
            compiledDefinitions.put(contentId, prepared);
            return prepared;
        }
        compiledDefinitions.remove(contentId);
        throw new IllegalStateException("Custom content changed while preparing its trigger bindings: " + contentId);
    }

    private boolean current(FlowStorage.RuntimeObservation observation) {
        return observation == null || flowStorage != null && flowStorage.isRuntimeObservationCurrent(observation);
    }

    private static String projectionHash(CustomContentExecution.Projection projection) {
        return projection != null ? projection.state().envelope().envelope().assetHash().canonicalText() : null;
    }

    private CompiledContentDefinition compiledDefinition(String contentId, CustomContentDefinition storedDefinition,
                                                         FlowResourceMutationStamp stamp, FlowStorage.RuntimeObservation flows,
                                                         CustomContentExecution.Projection projection) {
        String flowId = storedDefinition.getFlowId();
        FlowGraph sourceGraph = storedDefinition.getGraph();
        boolean external = sourceGraph == null && flowId != null && !flowId.isBlank();
        if (external && flowStorage != null) {
            if (flows == null) {
                throw new IllegalStateException("Flow persistence is unavailable");
            }
            sourceGraph = flowStorage.getGraph("flow", flowId);
        }
        CustomContentDefinition definition = sourceGraph != null ? CustomContentGraphAdapter.toDefinition(sourceGraph) : null;
        if (definition == null || !contentId.equals(definition.getId())) {
            definition = storedDefinition;
        }
        Map<String, FlowGraph> targets = new HashMap<>();
        for (CustomAbilityBinding binding : definition.getAbilities()) {
            if (binding == null || !binding.isEnabled() || embeddedTarget(definition, binding.getFlowId())) {
                continue;
            }
            String targetId = binding.getFlowId();
            if (targetId == null || targetId.isBlank() || flowStorage == null) {
                continue;
            }
            external = true;
            if (flows == null) {
                throw new IllegalStateException("Flow persistence is unavailable");
            }
            if (targets.containsKey(targetId)) {
                continue;
            }
            FlowGraph target = flowStorage.getGraph("flow", targetId);
            if (target != null) {
                targets.put(targetId, target);
            }
        }
        return indexDefinition(definition, stamp, external ? flows : null, targets,
            projection != null ? projection.graph() : definition.getGraph(), projectionHash(projection));
    }

    private static CompiledContentDefinition indexDefinition(CustomContentDefinition definition, FlowResourceMutationStamp stamp,
                                                             FlowStorage.RuntimeObservation flows, Map<String, FlowGraph> targets,
                                                             FlowGraph graph, String projectionHash) {
        Map<String, List<CustomAbilityBinding>> grouped = new HashMap<>();
        for (CustomAbilityBinding binding : definition.getAbilities()) {
            if (binding == null || !binding.isEnabled() || binding.getTrigger() == null || binding.getTrigger().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(binding.getTrigger().toLowerCase(Locale.ROOT), key -> new ArrayList<>()).add(binding);
        }
        Map<String, List<CustomAbilityBinding>> bindingsByTrigger = new HashMap<>();
        for (Map.Entry<String, List<CustomAbilityBinding>> entry : grouped.entrySet()) {
            List<CustomAbilityBinding> bindings = entry.getValue();
            if (bindings.size() > 1) {
                bindings.sort(Comparator.comparingInt((CustomAbilityBinding binding) -> binding.getRule() != null ? binding.getRule().getPriority() : 0).reversed());
            }
            bindingsByTrigger.put(entry.getKey(), List.copyOf(bindings));
        }
        String startNodeId = findCustomContentStartNode(graph);
        Set<String> needs = new LinkedHashSet<>(consumedStartPins(graph, startNodeId));
        grouped.values().stream().flatMap(List::stream).map(CustomAbilityBinding::getRule).filter(rule -> rule != null).forEach(rule -> {
            String scope = rule.getCooldownScope() != null ? rule.getCooldownScope().toLowerCase(Locale.ROOT) : "player";
            if (rule.getCooldownTicks() > 0 && Set.of("item", "instance", "item instance").contains(scope)) {
                needs.add("item");
                needs.add("instance_id");
            }
            if (rule.getTargetFilter() != null && !"any".equalsIgnoreCase(rule.getTargetFilter())) {
                needs.add("target");
            }
        });
        Material blockMaterial = "block".equalsIgnoreCase(definition.getType()) && "vanilla".equalsIgnoreCase(definition.getProvider())
            ? Material.matchMaterial(definition.getMaterial()) : null;
        return new CompiledContentDefinition(definition, stamp, projectionHash, flows, Map.copyOf(targets), Map.copyOf(bindingsByTrigger),
            startNodeId, Set.copyOf(needs), blockMaterial);
    }

    private FlowGraph graphFor(CompiledContentDefinition compiled, String flowId) {
        CustomContentDefinition definition = compiled.definition;
        if (embeddedTarget(definition, flowId)) {
            CustomContentExecution runtime = compiledExecution;
            return runtime == null ? null : runtime.graph(definition.getId());
        }
        return compiled.targets.get(flowId);
    }

    private static boolean embeddedTarget(CustomContentDefinition definition, String flowId) {
        return definition != null && definition.getGraph() != null
            && (flowId == null || flowId.isBlank() || flowId.equals(definition.getGraph().getId()));
    }

    private boolean passes(CustomContentDefinition definition, CustomAbilityBinding binding, Player player, Event event, Map<String, Object> vars) {
        CustomTriggerRule rule = binding.getRule();
        if (rule == null) {
            return true;
        }
        if (!rule.isEnabled()) {
            return false;
        }
        if (player != null) {
            if (rule.getPermission() != null && !rule.getPermission().isBlank() && !player.hasPermission(rule.getPermission())) {
                return false;
            }
            if (rule.isRequireSneaking() && !player.isSneaking()) {
                return false;
            }
            if (rule.isRequireOnGround() && !isOnGround(player)) {
                return false;
            }
            String world = player.getWorld().getName();
            if (rule.getAllowedWorlds() != null && !rule.getAllowedWorlds().isEmpty() && !rule.getAllowedWorlds().contains(world)) {
                return false;
            }
            if (rule.getDeniedWorlds() != null && rule.getDeniedWorlds().contains(world)) {
                return false;
            }
        }
        String handFilter = rule.getHandFilter() != null ? rule.getHandFilter().toLowerCase(Locale.ROOT) : "any";
        if (!"any".equals(handFilter) && vars != null) {
            String hand = String.valueOf(vars.getOrDefault("event.hand", "any")).toLowerCase(Locale.ROOT);
            if ("main hand".equals(handFilter)) {
                handFilter = "hand";
            } else if ("offhand".equals(handFilter)) {
                handFilter = "off_hand";
            }
            if (!handFilter.equals(hand)) {
                return false;
            }
        }
        String targetFilter = rule.getTargetFilter() != null ? rule.getTargetFilter().toLowerCase(Locale.ROOT) : "any";
        if (!"any".equals(targetFilter) && vars != null) {
            Object target = vars.get("event.target");
            if ("player".equals(targetFilter) && !(target instanceof Player)) {
                return false;
            }
            if ("living entity".equals(targetFilter) && !(target instanceof LivingEntity)) {
                return false;
            }
            if ("hostile".equals(targetFilter) && !(target instanceof Monster)) {
                return false;
            }
            if ("passive".equals(targetFilter) && !(target instanceof Animals)) {
                return false;
            }
        }
        if (rule.getChancePercent() < 100.0 && Math.random() * 100.0 > Math.max(0.0, rule.getChancePercent())) {
            return false;
        }
        if (rule.getMaxActivationsPerTick() > 0) {
            String tickKey = abilityKey(definition, binding);
            int count = tickActivations.getOrDefault(tickKey, 0);
            if (count >= rule.getMaxActivationsPerTick()) {
                return false;
            }
            tickActivations.put(tickKey, count + 1);
        }
        if (rule.getCooldownTicks() > 0) {
            String key = cooldownKey(definition, binding, player, vars);
            long readyTick = cooldowns.getOrDefault(key, 0L);
            if (readyTick > currentTick) {
                return false;
            }
            cooldowns.put(key, currentTick + rule.getCooldownTicks());
        }
        return true;
    }

    public CooldownState cooldownState(String contentId, String trigger, Player player, String instanceId) {
        if (contentId == null || contentId.isBlank() || trigger == null || trigger.isBlank()) {
            return new CooldownState(false, "", "", 0, 0, 0, true, 1.0, "");
        }
        CompiledContentDefinition compiled = resident(contentId);
        if (compiled == null) {
            return new CooldownState(false, "", "", 0, 0, 0, true, 1.0, "");
        }
        CustomContentDefinition definition = compiled.definition;
        CustomAbilityBinding binding = compiled.bindingsByTrigger.getOrDefault(trigger.toLowerCase(Locale.ROOT), List.of()).stream().findFirst().orElse(null);
        if (binding == null || binding.getRule() == null || binding.getRule().getCooldownTicks() <= 0) {
            return new CooldownState(false, "", "", 0, currentTick, currentTick, true, 1.0, trigger);
        }
        Map<String, Object> vars = new HashMap<>();
        if (instanceId != null && !instanceId.isBlank()) {
            vars.put("event.instance_id", instanceId);
        }
        String key = cooldownKey(definition, binding, player, vars);
        long readyTick = cooldowns.getOrDefault(key, 0L);
        int cooldownTicks = Math.max(0, binding.getRule().getCooldownTicks());
        long remainingTicks = Math.max(0L, readyTick - currentTick);
        double progress = cooldownTicks <= 0 ? 1.0 : 1.0 - Math.min(1.0, remainingTicks / (double) cooldownTicks);
        return new CooldownState(
            true,
            key,
            binding.getRule().getCooldownScope() != null ? binding.getRule().getCooldownScope() : "player",
            cooldownTicks,
            currentTick,
            readyTick,
            remainingTicks <= 0,
            Math.clamp(progress, 0.0, 1.0),
            binding.getTrigger()
        );
    }

    @SuppressWarnings("deprecation")
    private boolean isOnGround(Player player) {
        return player.isOnGround();
    }

    private static String abilityKey(CustomContentDefinition definition, CustomAbilityBinding binding) {
        return definition.getId() + '\u0000' + (binding.getId() != null ? binding.getId() : binding.getTrigger());
    }

    private String cooldownKey(CustomContentDefinition definition, CustomAbilityBinding binding, Player player, Map<String, Object> vars) {
        String scope = binding.getRule().getCooldownScope() != null ? binding.getRule().getCooldownScope().toLowerCase(Locale.ROOT) : "player";
        String base = abilityKey(definition, binding);
        return switch (scope) {
            case "global" -> base + ":global";
            case "content", "definition" -> base + ':' + definition.getId();
            case "item", "instance", "item instance" -> base + ':' + String.valueOf(vars != null ? vars.getOrDefault("event.instance_id", "") : "");
            default -> base + ':' + (player != null ? player.getUniqueId() : "server");
        };
    }

    private static String findCustomContentStartNode(FlowGraph graph) {
        if (graph == null || graph.getNodes() == null || graph.getNodes().isEmpty()) {
            return null;
        }
        for (Map.Entry<String, FlowNode> entry : graph.getNodes().entrySet()) {
            String type = entry.getValue() != null ? entry.getValue().getType() : null;
            if (type != null && type.startsWith("restudio.resync/")) {
                type = type.substring("restudio.resync/".length());
            }
            if (CustomContentGraphAdapter.typeFromNode(type) != null) {
                return entry.getKey();
            }
            if (type != null && (type.startsWith("event.custom_content") || type.startsWith("event:custom_content"))) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static Set<String> consumedStartPins(FlowGraph graph, String startNodeId) {
        if (graph == null || startNodeId == null || startNodeId.isBlank() || graph.getConnections() == null) {
            return Set.of();
        }
        LinkedHashSet<String> pins = new LinkedHashSet<>();
        for (FlowConnection connection : graph.getConnections()) {
            if (connection == null || !startNodeId.equals(connection.getSourceNodeId())) {
                continue;
            }
            String pin = connection.getSourcePin();
            if (pin != null && !pin.isBlank()) {
                pins.add(pin);
            }
        }
        return Set.copyOf(pins);
    }

    public VanillaContentProvider getVanillaProvider() {
        return vanillaProvider;
    }

    public record ActivationNeeds(boolean item, boolean block, boolean location, boolean instanceId, boolean target) {
        static final ActivationNeeds ALL = new ActivationNeeds(true, true, true, true, true);

        static ActivationNeeds fromPins(Set<String> pins) {
            return new ActivationNeeds(
                pinNamed(pins, "item"),
                pinNamed(pins, "block"),
                pinNamed(pins, "location"),
                pinNamed(pins, "instance_id", "instanceid"),
                pinNamed(pins, "target"));
        }

        private static boolean pinNamed(Set<String> pins, String... names) {
            for (String pin : pins) {
                if (pin == null || pin.isBlank()) {
                    continue;
                }
                String normalized = pin.toLowerCase(Locale.ROOT);
                int separator = Math.max(normalized.lastIndexOf('.'), normalized.lastIndexOf('/'));
                String local = separator >= 0 ? normalized.substring(separator + 1) : normalized;
                for (String name : names) {
                    if (local.equals(name) || normalized.equals(name) || normalized.equals("event." + name)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public record CooldownState(
        boolean supported,
        String key,
        String scope,
        int cooldownTicks,
        long currentTick,
        long readyTick,
        boolean ready,
        double progress,
        String trigger
    ) {
    }

    private record CompiledContentDefinition(
        CustomContentDefinition definition,
        FlowResourceMutationStamp stamp,
        String projectionHash,
        FlowStorage.RuntimeObservation flows,
        Map<String, FlowGraph> targets,
        Map<String, List<CustomAbilityBinding>> bindingsByTrigger,
        String startNodeId,
        Set<String> consumedStartPins,
        Material blockMaterial
    ) {
    }
}
