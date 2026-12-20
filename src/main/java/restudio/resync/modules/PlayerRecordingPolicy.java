package restudio.resync.modules;

import org.bukkit.entity.Player;
import restudio.resync.modules.RecordingIncidents.Incident;
import restudio.resync.protocol.Retrace.Marker;
import restudio.resync.protocol.Retrace.Policy;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

final class PlayerRecordingPolicy {
    private final PlayerRecordingStore store;
    private final BiConsumer<UUID, UUID> start, stop;
    private final Map<UUID, UUID> active = new HashMap<>();
    private final HashSet<UUID> starting = new HashSet<>();
    private final Map<UUID, Long> until = new HashMap<>();
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private int clock;
    private volatile boolean closed, maintaining;
    private final Map<UUID, Long> retries = new HashMap<>();
    private final Map<UUID, String> waiting = new LinkedHashMap<>();
    private final Map<UUID, String> skipped = new HashMap<>();

    int reserved() { return starting.size(); }
    boolean starting(UUID player) { return starting.contains(active.get(player)); }

    String reason(UUID id) {
        if (starting(id)) return "Starting";
        if (store.policy().excluded().contains(id)) return "Excluded";
        if (!store.policy().enabled()) return "Automatic Capture Off";
        if (!store.allows(id)) return "Outside Selection";
        return skipped.getOrDefault(id, "Waiting For Incident");
    }

    PlayerRecordingPolicy(PlayerRecordingStore store, BiConsumer<UUID, UUID> start, BiConsumer<UUID, UUID> stop) {
        this.store = store;
        this.start = start;
        this.stop = stop;
    }

    void death(UUID player) {
        Policy p = store.policy();
        if (p.deaths() && store.allows(player)) store.trigger(new Marker(player, "Death"));
    }

    void tick(Collection<? extends Player> online) { tick(online, () -> store.slots() - active.size() + starting.size(), id -> true); }

    void tick(Collection<? extends Player> online, IntSupplier capacity, Predicate<UUID> eligible) {
        if (closed) return;
        for (Runnable done; (done = completions.poll()) != null;) done.run();
        if (clock++ % 20 == 0 && !maintaining && store.needsMaintenance()) {
            maintaining = true;
            store.submit(false, store::maintain, (v, failure) -> {
                if (failure != null) store.gap(failure);
                maintaining = false;
            });
        }
        Policy policy = store.policy();
        if (!policy.enabled() && active.isEmpty() && store.markers.isEmpty()) {
            until.clear();
            retries.clear();
            waiting.clear();
            skipped.clear();
            return;
        }
        var present = new HashSet<UUID>();
        long now = System.currentTimeMillis();
        for (Player player : online) if (store.includes(player.getWorld().getName())) present.add(player.getUniqueId());
        for (Incident event; (event = store.markers.poll()) != null;) {
            UUID id = event.player();
            if (!store.allows(id) || !present.contains(id)) {
                store.reason(id, !store.allows(id) ? "Capture Disabled Or Excluded" : "Player Offline Or Outside Selected Worlds");
                continue;
            }
            until.merge(id, event.last(), Math::max);
        }
        active.entrySet().removeIf(item -> {
            UUID id = item.getKey();
            if (store.allows(id) && present.contains(id) && now < until.getOrDefault(id, 0L)
                    && (starting.contains(item.getValue()) || store.capturing(item.getValue(), policy))) return false;
            if (!present.contains(id)) store.reason(id, "Player Left");
            stop.accept(item.getValue(), id);
            return true;
        });
        until.entrySet().removeIf(item -> !store.allows(item.getKey()) || item.getValue() <= now);
        retries.keySet().retainAll(present);
        skipped.keySet().retainAll(present);
        waiting.keySet().removeIf(id -> !present.contains(id) || !store.allows(id) || !policy.rolling() && !until.containsKey(id));
        if (!policy.enabled()) return;
        for (Player player : online) {
            UUID id = player.getUniqueId();
            if (!present.contains(id) || !store.allows(id) || active.containsKey(id)) continue;
            if (policy.rolling() || until.containsKey(id)) waiting.putIfAbsent(id, player.getName());
        }
        int freeSlots = capacity.getAsInt();
        for (var iterator = waiting.entrySet().iterator(); iterator.hasNext();) {
            var next = iterator.next();
            UUID id = next.getKey();
            if (now < retries.getOrDefault(id, 0L)) continue;
            if (freeSlots <= starting.size() || !eligible.test(id)) {
                String reason = freeSlots <= starting.size() ? "All Recording Slots Full" : "Already Recording";
                if (!reason.equals(skipped.put(id, reason)) || clock % 20 == 1) store.reason(id, reason);
                continue;
            }
            iterator.remove();
            skipped.remove(id);
            if (policy.rolling()) until.merge(id, now + 1000L * policy.seconds(), Math::max);
            String name = next.getValue();
            UUID recording = UUID.randomUUID();
            active.put(id, recording);
            starting.add(recording);
            store.submit(true, () -> store.automatic(recording, id, name, policy), (value, failure) -> {
                if (closed) return;
                completions.add(() -> {
                    starting.remove(recording);
                    if (failure != null) {
                        active.remove(id, recording);
                        store.gap(failure);
                        skipped.put(id, failure);
                        store.reason(id, failure);
                        retries.put(id, now + 5000);
                    } else if (recording.equals(active.get(id)) && store.capturing(recording, store.policy())) {
                        retries.put(id, now + 1000);
                        start.accept(recording, id);
                    } else {
                        store.submit(true, () -> store.append(recording, 0, true, "", 0, 0, List.of()), (v, e) -> {});
                    }
                });
            });
        }
    }

    void close() {
        closed = true;
        active.forEach((player, recording) -> stop.accept(recording, player));
        active.clear();
        completions.clear();
    }
}
