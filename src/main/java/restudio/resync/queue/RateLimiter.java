package restudio.resync.queue;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class RateLimiter {
    private static final Object GLOBAL = new Object();
    private final ConcurrentHashMap<Object, TokenBucket> buckets;
    private final long defaultCapacity;
    private final long defaultRefillRate;
    private final long defaultRefillInterval;

    public RateLimiter(long defaultCapacity, long defaultRefillRate, long refillIntervalMs) {
        this.buckets = new ConcurrentHashMap<>();
        this.defaultCapacity = defaultCapacity;
        this.defaultRefillRate = defaultRefillRate;
        this.defaultRefillInterval = refillIntervalMs;
    }

    public boolean tryConsume(String clientId, int tokens) {
        return tryConsume(clientId, tokens, defaultCapacity, defaultRefillRate, defaultRefillInterval);
    }

    public boolean tryConsume(String clientId, int tokens, long capacity, long refillRate, long refillInterval) {
        return consume(clientId, tokens, capacity, refillRate, refillInterval);
    }

    public boolean tryConsumeGlobal(int tokens, long capacity, long refillRate, long refillInterval) {
        return consume(GLOBAL, tokens, capacity, refillRate, refillInterval);
    }

    private boolean consume(Object key, int tokens, long capacity, long refillRate, long refillInterval) {
        TokenBucket bucket = buckets.computeIfAbsent(key, id ->
            new TokenBucket(capacity, refillRate, refillInterval));
        return bucket.tryConsume(tokens);
    }

    public void reset(String clientId) {
        buckets.remove(clientId);
    }

    public void resetAll() {
        buckets.clear();
    }

    public long getAvailableTokens(String clientId) {
        TokenBucket bucket = buckets.get(clientId);
        return bucket != null ? bucket.getAvailableTokens() : 0;
    }

    private static final class TokenBucket {
        private final long capacity;
        private final long refillRate;
        private final long refillInterval;
        private long tokens;
        private long lastRefill;

        TokenBucket(long capacity, long refillRate, long refillInterval) {
            if (refillInterval <= 0 || capacity < 0 || refillRate < 0) {
                throw new IllegalArgumentException("Invalid token bucket limits");
            }
            this.capacity = capacity;
            this.refillRate = refillRate;
            this.refillInterval = refillInterval;
            tokens = capacity;
            lastRefill = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        }

        synchronized boolean tryConsume(int amount) {
            if (amount < 0) throw new IllegalArgumentException("Negative token cost");
            refill();
            if (tokens < amount) return false;
            tokens -= amount;
            return true;
        }

        synchronized long getAvailableTokens() {
            refill();
            return tokens;
        }

        private void refill() {
            long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            long elapsed = now - lastRefill;
            if (elapsed < refillInterval) return;
            long intervals = elapsed / refillInterval;
            lastRefill += intervals * refillInterval;
            long room = capacity - tokens;
            tokens = refillRate > room / intervals ? capacity : tokens + intervals * refillRate;
        }
    }
}
