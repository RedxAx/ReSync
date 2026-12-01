package restudio.resync.velocity;

import restudio.resync.network.FileNetworkHubStore;
import restudio.resync.network.NetworkEvent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

final class NetworkEventDeliveryService {
    private static final long RETRY_MILLIS = 2_000L;
    private static final long MAXIMUM_RETRY_MILLIS = 30_000L;
    private final FileNetworkHubStore store;
    private final String networkId;
    private final int deliveryBatch;
    private final DeliveryTarget target;
    private final Object monitor = new Object();
    private final Map<DeliverySession, DeliveryState> states = new HashMap<>();
    private final Map<String, DeliveryState> queries = new HashMap<>();

    NetworkEventDeliveryService(FileNetworkHubStore store, String networkId, int deliveryBatch, DeliveryTarget target) {
        this.store = store;
        this.networkId = networkId;
        this.deliveryBatch = Math.clamp(deliveryBatch, 1, 1000);
        this.target = target;
    }

    CompletableFuture<NetworkEvent> publish(NetworkEvent event, long now) {
        return store.publishAuditedEvent(event, now);
    }

    CompletableFuture<NetworkEvent> publishWithoutAudit(NetworkEvent event) {
        return store.publishEvent(event).thenApply(stored -> {
            deliverAll();
            return stored;
        });
    }

    CompletableFuture<Void> acknowledge(String eventId, DeliverySession session, long now) {
        if (!target.matches(session)) {
            throw new SecurityException("Network Event Session Is No Longer Active");
        }
        synchronized (monitor) {
            DeliveryState state = states.get(session);
            if (state == null || !state.inFlight.containsKey(eventId)) {
                return store.eventAcknowledged(networkId, eventId, session.nodeId()).thenAccept(acknowledged -> {
                    if (!acknowledged) {
                        throw new SecurityException("Network Event Was Not Delivered To This Session");
                    }
                });
            }
            CompletableFuture<Void> pending = state.acknowledgements.get(eventId);
            if (pending != null) {
                return pending;
            }
            CompletableFuture<Void> result = new CompletableFuture<>();
            state.acknowledgements.put(eventId, result);
            store.acknowledgeEvent(eventId, session.nodeId(), now).whenComplete((unused, failure) -> {
                synchronized (monitor) {
                    state.acknowledgements.remove(eventId, result);
                    if (failure == null) {
                        state.inFlight.remove(eventId);
                    }
                }
                if (failure == null) {
                    result.complete(null);
                } else {
                    result.completeExceptionally(failure);
                }
            });
            return result;
        }
    }

    void deliver(String nodeId) {
        DeliverySession session = target.capture(nodeId);
        if (session == null) {
            return;
        }
        long now = Instant.now().toEpochMilli();
        DeliveryState state;
        boolean query = false;
        synchronized (monitor) {
            state = states.computeIfAbsent(session, DeliveryState::new);
            if (state.inFlight.size() < deliveryBatch && state.queryRetryAt <= now) {
                DeliveryState pending = queries.get(nodeId);
                if (pending != null) {
                    pending.requested = session;
                } else {
                    state.requested = null;
                    state.queryRetryAt = 0;
                    queries.put(nodeId, state);
                    query = true;
                }
            }
        }
        if (!target.matches(session)) {
            remove(session);
            if (query) {
                completeQuery(state, List.of(), null);
            }
            return;
        }
        if (query) {
            DeliveryState pending = state;
            store.pendingEvents(networkId, nodeId, deliveryBatch, now).whenComplete((events, failure) -> completeQuery(pending, events, failure));
        }
    }

    private void completeQuery(DeliveryState state, List<NetworkEvent> events, Throwable failure) {
        String nodeId = state.session.nodeId();
        try {
            if (failure != null) {
                if (target.matches(state.session)) {
                    target.failed(nodeId, failure);
                }
            } else {
                events.forEach(event -> send(state, event, null));
            }
        } finally {
            boolean active = target.matches(state.session);
            boolean retry;
            synchronized (monitor) {
                queries.remove(nodeId, state);
                if (!active) {
                    states.remove(state.session, state);
                } else if (failure != null) {
                    state.queryRetryAt = Instant.now().toEpochMilli() + RETRY_MILLIS;
                }
                retry = !active || state.requested != null && (failure == null || !state.session.equals(state.requested));
                state.requested = null;
            }
            if (retry) {
                deliver(nodeId);
            }
        }
    }

    private void send(DeliveryState state, NetworkEvent event, Attempt previous) {
        Attempt[] admitted = {null};
        try {
            if (target.send(state.session, event, () -> (admitted[0] = admit(state, event, previous)) != null)) {
                return;
            }
        } catch (RuntimeException exception) {
            target.failed(state.session.nodeId(), exception);
        }
        if (previous == null && admitted[0] != null) {
            synchronized (monitor) {
                if (state.inFlight.remove(event.eventId(), admitted[0])) {
                    state.queryRetryAt = Instant.now().toEpochMilli() + RETRY_MILLIS;
                }
            }
        }
    }

    private Attempt admit(DeliveryState state, NetworkEvent event, Attempt previous) {
        synchronized (monitor) {
            long now = Instant.now().toEpochMilli();
            if (states.get(state.session) != state || state.inFlight.get(event.eventId()) != previous || state.acknowledgements.containsKey(event.eventId()) || expired(event, now)) {
                return null;
            }
            if (previous == null && state.inFlight.size() >= deliveryBatch) {
                return null;
            }
            long delay = previous == null ? RETRY_MILLIS : Math.min(previous.delay() * 2, MAXIMUM_RETRY_MILLIS);
            Attempt attempt = new Attempt(event, now + delay, delay);
            state.inFlight.put(event.eventId(), attempt);
            return attempt;
        }
    }

    void maintain(long now) {
        List<DeliveryState> active;
        synchronized (monitor) {
            active = List.copyOf(states.values());
        }
        for (DeliveryState state : active) {
            List<Attempt> due = new ArrayList<>();
            boolean poll;
            synchronized (monitor) {
                boolean expired = state.inFlight.values().removeIf(attempt -> expired(attempt.event(), now));
                poll = expired || state.queryRetryAt > 0 && state.queryRetryAt <= now;
                for (Attempt attempt : state.inFlight.values()) {
                    if (attempt.retryAt() <= now && !state.acknowledgements.containsKey(attempt.event().eventId())) {
                        due.add(attempt);
                    }
                }
            }
            due.forEach(attempt -> send(state, attempt.event(), attempt));
            if (poll) {
                deliver(state.session.nodeId());
            }
        }
    }

    private static boolean expired(NetworkEvent event, long now) {
        return event.expiresAt() > 0 && event.expiresAt() <= now;
    }

    void deliverAll() {
        target.nodes().forEach(this::deliver);
    }

    void remove(DeliverySession session) {
        synchronized (monitor) {
            states.remove(session);
        }
    }

    void remove(String nodeId) {
        synchronized (monitor) {
            states.keySet().removeIf(session -> session.nodeId().equals(nodeId));
        }
    }

    record DeliverySession(String nodeId, UUID token) {
        DeliverySession {
            Objects.requireNonNull(nodeId, "Node ID");
            Objects.requireNonNull(token, "Session Token");
        }
    }

    private record Attempt(NetworkEvent event, long retryAt, long delay) {
    }

    private static final class DeliveryState {
        private final DeliverySession session;
        private final Map<String, Attempt> inFlight = new HashMap<>();
        private final Map<String, CompletableFuture<Void>> acknowledgements = new HashMap<>();
        private DeliverySession requested;
        private long queryRetryAt;

        private DeliveryState(DeliverySession session) {
            this.session = session;
        }
    }

    interface DeliveryTarget {
        Set<String> nodes();

        DeliverySession capture(String nodeId);

        boolean matches(DeliverySession session);

        boolean send(DeliverySession session, NetworkEvent event, BooleanSupplier admit);

        void failed(String nodeId, Throwable throwable);
    }
}
