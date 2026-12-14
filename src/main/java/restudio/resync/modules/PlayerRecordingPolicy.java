package restudio.resync.modules;

import org.bukkit.entity.Player;
import restudio.resync.protocol.Retrace.Marker;
import restudio.resync.protocol.Retrace.Policy;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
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

    PlayerRecordingPolicy(PlayerRecordingStore store, BiConsumer<UUID, UUID> start, BiConsumer<UUID, UUID> stop) {
        this.store = store;
        this.start = start;
        this.stop = stop;
    }

    static boolean allowed(Policy policy, UUID id) {
        return policy.enabled() && policy.players().contains(id) && !policy.excluded().contains(id);
    }

    void death(UUID player) {
        Policy p = store.policy;
        if (p.deaths() && allowed(p, player)) store.trigger(new Marker(player, "Death"));
    }

    void tick(Collection<? extends Player> online) { tick(online, 5, id -> true); }

    void tick(Collection<? extends Player> online, int freeSlots, Predicate<UUID> eligible) {
        if (closed) return;
        for (Runnable done; (done = completions.poll()) != null;) done.run();
        if (clock++ % 20 == 0 && !maintaining && store.needsMaintenance()) {
            maintaining = true;
            store.submit(false, store::maintain, (v, failure) -> {
                if (failure != null) store.gap(failure);
                maintaining = false;
            });
        }
        Policy policy = store.policy;
        if (!policy.enabled() && active.isEmpty()) { until.clear(); retries.clear(); return; }
        var present = new HashSet<UUID>();
        long now = System.currentTimeMillis();
        for (Player player : online) present.add(player.getUniqueId());
        for (Marker event; (event = store.markers.poll()) != null;) {
            UUID id = event.player();
            if (!allowed(policy, id) || !present.contains(id)) {
                store.gap("Player Unavailable");
                continue;
            }
            until.put(id, now + 1000L * policy.seconds());
            Marker marker = event;
            store.submit(true, () -> store.protect(marker, now, policy), (v, failure) -> {
                if (failure != null) store.gap(failure);
            });
        }
        active.entrySet().removeIf(item -> {
            UUID id = item.getKey();
            if (allowed(policy, id) && present.contains(id) && now < until.getOrDefault(id, 0L)
                    && (starting.contains(item.getValue()) || store.capturing(item.getValue(), policy))) return false;
            stop.accept(item.getValue(), id);
            return true;
        });
        until.entrySet().removeIf(item -> !allowed(policy, item.getKey()) || item.getValue() <= now);
        retries.keySet().retainAll(present);
        if (!policy.enabled()) return;
        for (Player player : online) {
            UUID id = player.getUniqueId();
            if (!allowed(policy, id) || active.containsKey(id)) continue;
            if (!until.containsKey(id)) {
                if (!policy.rolling()) continue;
                until.put(id, now + 1000L * policy.seconds());
            }
            if (now < retries.getOrDefault(id, 0L)) continue;
            if (freeSlots <= starting.size() || !eligible.test(id)) {
                if (clock % 20 == 1) store.gap("Player Unavailable Or Busy");
                continue;
            }
            String name = player.getName();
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
                        retries.put(id, now + 5000);
                    } else if (recording.equals(active.get(id)) && store.capturing(recording, store.policy)) {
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
