package restudio.resync.network.paper;

import restudio.resync.network.NetworkEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

final class NetworkEventReceiver {
    private static final int MAXIMUM_PENDING = 1_024;
    private static final long RETRY_MILLIS = 2_000L;
    private static final long MAXIMUM_RETRY_MILLIS = 30_000L;
    private final Map<EventKey, Delivery> pending = new HashMap<>();
    private final BiFunction<Session, String, CompletableFuture<Void>> acknowledge;
    private final Runnable wake;
    private final BiConsumer<String, Throwable> failed;

    NetworkEventReceiver(BiFunction<Session, String, CompletableFuture<Void>> acknowledge, Runnable wake, BiConsumer<String, Throwable> failed) {
        this.acknowledge = acknowledge;
        this.wake = wake;
        this.failed = failed;
    }

    void receive(Session session, NetworkEvent event, Set<ReSyncNetworkAgent.Listener> listeners, long now) {
        EventKey key = new EventKey(event.eventId(), event.createdAt(), event.expiresAt());
        if (key.expired(now)) {
            return;
        }
        Delivery delivery = pending.get(key);
        if (delivery == null) {
            if (listeners.isEmpty() || pending.size() >= MAXIMUM_PENDING) {
                return;
            }
            delivery = new Delivery();
            pending.put(key, delivery);
        }
        if (delivery.session != session) {
            delivery.session = session;
            delivery.acknowledgeAt = 0;
            delivery.acknowledgeDelay = RETRY_MILLIS;
        }
        if (advance(key, delivery, session, now)) {
            pending.remove(key);
            return;
        }
        if (delivery.processed || delivery.processing != null || listeners.isEmpty()) {
            return;
        }
        List<CompletableFuture<ListenerResult>> attempts = new ArrayList<>();
        for (ReSyncNetworkAgent.Listener listener : listeners) {
            if (delivery.completed.contains(listener)) {
                continue;
            }
            try {
                CompletionStage<Void> attempt = listener.onEventReceived(event);
                if (attempt != null) {
                    attempts.add(attempt.handle((unused, failure) -> new ListenerResult(listener, failure)).toCompletableFuture());
                }
            } catch (RuntimeException failure) {
                attempts.add(CompletableFuture.completedFuture(new ListenerResult(listener, failure)));
            }
        }
        delivery.processing = CompletableFuture.allOf(attempts.toArray(CompletableFuture[]::new))
            .thenApply(unused -> attempts.stream().map(CompletableFuture::join).toList());
        if (delivery.processing.isDone()) {
            advance(key, delivery, session, now);
        } else {
            delivery.processing.whenComplete((unused, failure) -> wake.run());
        }
    }

    void maintain(Session session, long now) {
        pending.entrySet().removeIf(entry -> entry.getKey().expired(now) || advance(entry.getKey(), entry.getValue(), session, now));
    }

    private boolean advance(EventKey key, Delivery delivery, Session session, long now) {
        if (delivery.processing != null && delivery.processing.isDone()) {
            Throwable listenerFailure = null;
            for (ListenerResult result : delivery.processing.join()) {
                if (result.failure() == null) {
                    delivery.completed.add(result.listener());
                } else if (listenerFailure == null) {
                    listenerFailure = result.failure();
                }
            }
            delivery.processing = null;
            if (listenerFailure == null) {
                delivery.processed = !delivery.completed.isEmpty();
            } else {
                failed.accept(key.id(), listenerFailure);
            }
        }
        if (delivery.acknowledgement != null && delivery.acknowledgement.isDone()) {
            try {
                delivery.acknowledgement.join();
                return true;
            } catch (CompletionException | CancellationException failure) {
                if (delivery.session == delivery.acknowledgingSession) {
                    delivery.acknowledgeAt = now + delivery.acknowledgeDelay;
                    delivery.acknowledgeDelay = Math.min(delivery.acknowledgeDelay * 2, MAXIMUM_RETRY_MILLIS);
                    if (session == delivery.session) {
                        failed.accept(key.id(), failure);
                    }
                }
            }
            delivery.acknowledgement = null;
            delivery.acknowledgingSession = null;
        }
        if (delivery.processed && delivery.acknowledgement == null && session != null && delivery.session == session && delivery.acknowledgeAt <= now) {
            delivery.acknowledgingSession = session;
            delivery.acknowledgement = acknowledge.apply(session, key.id());
            delivery.acknowledgement.whenComplete((unused, failure) -> wake.run());
        }
        return false;
    }

    private record EventKey(String id, long createdAt, long expiresAt) {
        private boolean expired(long now) {
            return expiresAt > 0 && expiresAt <= now;
        }
    }

    private record ListenerResult(ReSyncNetworkAgent.Listener listener, Throwable failure) {
    }

    static final class Session {
    }

    private static final class Delivery {
        private final Set<ReSyncNetworkAgent.Listener> completed = new HashSet<>();
        private CompletableFuture<List<ListenerResult>> processing;
        private boolean processed;
        private Session session;
        private Session acknowledgingSession;
        private CompletableFuture<Void> acknowledgement;
        private long acknowledgeAt;
        private long acknowledgeDelay;
    }
}
