package com.example.bms.services;

import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pure-JDK thread-safe in-memory cache with TTL expiration (no external libraries).
 *
 * Design highlights:
 * - ConcurrentHashMap for lock-free reads and per-bucket atomic writes
 * - Atomic setIfAbsent via ConcurrentHashMap.compute (equivalent to Redis SET NX EX)
 * - Lazy TTL eviction on get() + periodic daemon sweep via ScheduledExecutorService
 * - Injectable Clock for deterministic unit testing
 */
@Service
@Primary
public class InMemoryCacheService implements CacheService, AutoCloseable {

    private static final long DEFAULT_TTL_MILLIS = TimeUnit.MINUTES.toMillis(2);
    private static final long DEFAULT_CLEANUP_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(30);

    private record CacheEntry(Object value, long expiresAtMillis) {
        boolean isExpired(long nowMillis) {
            return nowMillis >= expiresAtMillis;
        }
    }

    private final ConcurrentHashMap<String, CacheEntry> store = new ConcurrentHashMap<>();
    private final Clock clock;
    private final long defaultTtlMillis;
    private final ScheduledExecutorService cleanupExecutor;

    public InMemoryCacheService() {
        this(Clock.systemUTC(), DEFAULT_TTL_MILLIS, DEFAULT_CLEANUP_INTERVAL_MILLIS);
    }

    public InMemoryCacheService(Clock clock, long defaultTtlMillis, long cleanupIntervalMillis) {
        if (defaultTtlMillis <= 0) {
            throw new IllegalArgumentException("defaultTtlMillis must be positive");
        }
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.defaultTtlMillis = defaultTtlMillis;

        if (cleanupIntervalMillis > 0) {
            this.cleanupExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "in-memory-cache-cleaner");
                t.setDaemon(true);
                return t;
            });
            this.cleanupExecutor.scheduleWithFixedDelay(
                    this::purgeExpired,
                    cleanupIntervalMillis,
                    cleanupIntervalMillis,
                    TimeUnit.MILLISECONDS
            );
        } else {
            this.cleanupExecutor = null;
        }
    }

    @Override
    public void set(String key, Object value) {
        set(key, value, defaultTtlMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void set(String key, Object value, long ttl, TimeUnit unit) {
        validateInputs(key, value, ttl, unit);
        long expiresAt = clock.millis() + unit.toMillis(ttl);
        store.put(key, new CacheEntry(value, expiresAt));
    }

    @Override
    public boolean setIfAbsent(String key, Object value, long ttl, TimeUnit unit) {
        validateInputs(key, value, ttl, unit);
        long now = clock.millis();
        long expiresAt = now + unit.toMillis(ttl);
        boolean[] acquired = new boolean[1];

        store.compute(key, (k, existing) -> {
            if (existing == null || existing.isExpired(now)) {
                acquired[0] = true;
                return new CacheEntry(value, expiresAt);
            }
            acquired[0] = false;
            return existing;
        });

        return acquired[0];
    }

    @Override
    public Object get(String key) {
        if (key == null) {
            return null;
        }
        CacheEntry entry = store.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.isExpired(clock.millis())) {
            // Conditional remove ensures we never delete a newer value written concurrently
            store.remove(key, entry);
            return null;
        }
        return entry.value();
    }

    @Override
    public void delete(String key) {
        if (key != null) {
            store.remove(key);
        }
    }

    @Override
    public void getAllKeysAndValues() {
        long now = clock.millis();
        store.forEach((key, entry) -> {
            if (!entry.isExpired(now)) {
                System.out.println("Key: " + key + " Value: " + entry.value());
            } else {
                store.remove(key, entry);
            }
        });
    }

    @Override
    public void deleteAll() {
        store.clear();
    }

    @Override
    public long size() {
        purgeExpired();
        return store.size();
    }

    /** Actively removes all expired entries from the backing map. */
    public void purgeExpired() {
        long now = clock.millis();
        store.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
    }

    @PreDestroy
    @Override
    public void close() {
        if (cleanupExecutor != null) {
            cleanupExecutor.shutdownNow();
        }
    }

    private static void validateInputs(String key, Object value, long ttl, TimeUnit unit) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(value, "value must not be null");
        Objects.requireNonNull(unit, "unit must not be null");
        if (ttl <= 0) {
            throw new IllegalArgumentException("ttl must be positive");
        }
    }
}
