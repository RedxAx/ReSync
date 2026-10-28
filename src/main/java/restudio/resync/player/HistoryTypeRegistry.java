package restudio.resync.player;

import com.google.gson.JsonObject;
import restudio.resync.api.OptionCatalogCapture;
import restudio.resync.api.OptionCatalogItem;
import restudio.resync.customization.ReSyncJsonResourceStorage;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceListener;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceSnapshot;
import restudio.resync.customization.ReSyncJsonResourceStorage.ResourceSnapshotValue;
import restudio.resync.resources.JsonAssetStore.AssetStamp;
import restudio.resync.storage.AssetTransactionCoordinator.AssetKey;
import restudio.resync.storage.StorageSafety;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class HistoryTypeRegistry implements AutoCloseable {
    private static final OptionCatalogCapture UNAVAILABLE = new OptionCatalogCapture("history_type_definition:unavailable", List.of(), "unavailable", "History Types are unavailable. Refresh the list");
    private final ReSyncJsonResourceStorage storage;
    private final Map<AssetKey, Resident> definitions = new ConcurrentHashMap<>();
    private final AtomicReference<Catalog> catalog = new AtomicReference<>();
    private final AtomicLong changes = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ResourceListener listener;

    public HistoryTypeRegistry(ReSyncJsonResourceStorage storage) {
        this.storage = Objects.requireNonNull(storage, "History Type storage is required");
        listener = (type, id, value, deleted) -> {
            if (!HistoryTypeDefinition.TYPE.equals(type)) return;
            changes.incrementAndGet();
            definitions.remove(new AssetKey(type, id));
            catalog.set(null);
        };
        storage.addListener(listener);
    }

    public HistoryTypeDefinition resolve(String id) {
        if (id == null || id.isBlank()) throw selectionRequired(id);
        try {
            if (!StorageSafety.validateId(id).equals(id)) throw selectionRequired(id);
        } catch (IllegalArgumentException failure) {
            throw selectionRequired(id);
        }
        AssetKey key = new AssetKey(HistoryTypeDefinition.TYPE, id);
        for (int attempt = 0; attempt < 3; attempt++) {
            requireOpen();
            long change = changes.get();
            long generation = storage.snapshotGeneration();
            AssetStamp stamp = storage.readAssetStamp(key.type(), key.id());
            if (stamp == null || stamp.deleted()) {
                definitions.remove(key);
                throw selectionRequired(id);
            }
            Resident resident = definitions.get(key);
            if (resident != null && resident.generation() == generation && resident.stamp().equals(stamp) && current(generation, change)) {
                return resident.definition();
            }
            JsonObject value = storage.get(key.type(), key.id());
            if (value == null) throw selectionRequired(id);
            HistoryTypeDefinition definition = HistoryTypeDefinition.from(value);
            if (!id.equals(definition.id())) throw new IllegalStateException("History Type identity changed during admission");
            if (!current(generation, change) || !stamp.equals(storage.readAssetStamp(key.type(), key.id()))) continue;
            Resident admitted = new Resident(generation, stamp, definition);
            definitions.put(key, admitted);
            if (current(generation, change)) return definition;
            definitions.remove(key, admitted);
        }
        throw new IllegalStateException("History Type changed while loading. Select it again");
    }

    public OptionCatalogCapture capture() {
        for (int attempt = 0; attempt < 3; attempt++) {
            requireOpen();
            long change = changes.get();
            long generation = storage.snapshotGeneration();
            Catalog resident = catalog.get();
            if (resident != null && resident.generation() == generation && resident.change() == change
                && current(generation, change) && storage.isCurrent(resident.snapshot()) && current(generation, change)) {
                return resident.capture();
            }
            ResourceSnapshot snapshot = storage.readSnapshot(HistoryTypeDefinition.TYPE);
            Map<AssetKey, Resident> admitted = new LinkedHashMap<>();
            List<HistoryTypeDefinition> values = new ArrayList<>();
            for (ResourceSnapshotValue item : snapshot.values()) {
                AssetKey key = new AssetKey(HistoryTypeDefinition.TYPE, item.id());
                Resident previous = definitions.get(key);
                HistoryTypeDefinition definition = previous != null && previous.generation() == generation && previous.stamp().equals(item.stamp())
                    ? previous.definition() : HistoryTypeDefinition.from(item.value());
                if (!item.id().equals(definition.id())) throw new IllegalStateException("History Type catalog identity is invalid");
                admitted.put(key, new Resident(generation, item.stamp(), definition));
                values.add(definition);
            }
            OptionCatalogCapture capture = resident != null && resident.capture().revision().equals(snapshot.revision()) ? resident.capture()
                : new OptionCatalogCapture(snapshot.revision(), values.stream()
                    .sorted(Comparator.comparing(HistoryTypeDefinition::displayName, String.CASE_INSENSITIVE_ORDER).thenComparing(HistoryTypeDefinition::id))
                    .map(value -> new OptionCatalogItem(value.id(), value.displayName(), value.description(), "history.png", "History Types",
                        Map.of("resourceType", HistoryTypeDefinition.TYPE, "owner", "restudio.resync", "available", true))).toList(), "available", "");
            if (!current(generation, change) || !storage.isCurrent(snapshot)) continue;
            definitions.putAll(admitted);
            Catalog next = new Catalog(generation, change, snapshot, capture);
            catalog.set(next);
            if (current(generation, change) && storage.isCurrent(snapshot) && current(generation, change)) return capture;
            catalog.compareAndSet(next, null);
            admitted.forEach((key, value) -> definitions.remove(key, value));
        }
        throw new IllegalStateException("History Types changed while loading. Refresh the list");
    }

    public OptionCatalogCapture preparedCapture() {
        Catalog resident = catalog.get();
        if (resident == null || closed.get()) return UNAVAILABLE;
        try {
            if (current(resident.generation(), resident.change()) && storage.isCurrent(resident.snapshot())
                && current(resident.generation(), resident.change())) {
                return resident.capture();
            }
        } catch (IllegalStateException failure) {
            return UNAVAILABLE;
        }
        return UNAVAILABLE;
    }

    private boolean current(long generation, long change) {
        return !closed.get() && changes.get() == change && storage.snapshotGeneration() == generation;
    }

    private void requireOpen() {
        if (closed.get()) throw new IllegalStateException("History Types are unavailable");
    }

    private IllegalArgumentException selectionRequired(String id) {
        return new IllegalArgumentException("Select an existing History Type" + (id == null || id.isBlank() ? "" : ": " + id));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        changes.incrementAndGet();
        storage.removeListener(listener);
        definitions.clear();
        catalog.set(null);
    }

    private record Resident(long generation, AssetStamp stamp, HistoryTypeDefinition definition) {}
    private record Catalog(long generation, long change, ResourceSnapshot snapshot, OptionCatalogCapture capture) {}
}
