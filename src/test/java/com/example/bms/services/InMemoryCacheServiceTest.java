package com.example.bms.services;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryCacheServiceTest {

    private static final class MutableClock extends Clock {
        private long millis = 1_000_000L;

        void advanceMillis(long delta) {
            this.millis += delta;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

    @Test
    void setGetDeleteAndDeleteAllWork() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            cache.set("k1", "v1");
            cache.set("k2", "v2");

            assertEquals("v1", cache.get("k1"));
            assertEquals("v2", cache.get("k2"));
            assertEquals(2, cache.size());

            cache.delete("k1");
            assertNull(cache.get("k1"));
            assertEquals(1, cache.size());

            cache.deleteAll();
            assertNull(cache.get("k2"));
            assertEquals(0, cache.size());
        }
    }

    @Test
    void expiresEntriesDeterministicallyAfterTtl() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            cache.set("seatLock:show:1:seat:10", "42", 2, TimeUnit.MINUTES);
            assertEquals("42", cache.get("seatLock:show:1:seat:10"));

            clock.advanceMillis(TimeUnit.MINUTES.toMillis(2) - 1);
            assertEquals("42", cache.get("seatLock:show:1:seat:10"));

            clock.advanceMillis(1);
            assertNull(cache.get("seatLock:show:1:seat:10"));
            assertEquals(0, cache.size());
        }
    }

    @Test
    void setIfAbsentAllowsOnlyOneWinnerUnderConcurrency() throws Exception {
        MutableClock clock = new MutableClock();
        int threads = 24;
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger winners = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();

            for (int i = 0; i < threads; i++) {
                final String userId = String.valueOf(i + 1);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    if (cache.setIfAbsent("seatLock:show:1:seat:99", userId, 2, TimeUnit.MINUTES)) {
                        winners.incrementAndGet();
                    }
                    return null;
                }));
            }

            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }

            assertEquals(1, winners.get(), "Exactly one thread should acquire the seat lock");
            assertNotNull(cache.get("seatLock:show:1:seat:99"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void setIfAbsentReacquiresAfterExpiry() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            assertTrue(cache.setIfAbsent("seatLock:show:1:seat:5", "user1", 10, TimeUnit.SECONDS));
            assertFalse(cache.setIfAbsent("seatLock:show:1:seat:5", "user2", 10, TimeUnit.SECONDS));

            clock.advanceMillis(TimeUnit.SECONDS.toMillis(10));

            assertTrue(cache.setIfAbsent("seatLock:show:1:seat:5", "user2", 10, TimeUnit.SECONDS));
            assertEquals("user2", cache.get("seatLock:show:1:seat:5"));
        }
    }

    @Test
    void purgeExpiredCleansStaleEntriesWithoutGet() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            cache.set("short", "a", 5, TimeUnit.SECONDS);
            cache.set("long", "b", 60, TimeUnit.SECONDS);

            clock.advanceMillis(TimeUnit.SECONDS.toMillis(10));
            cache.purgeExpired();

            assertEquals(1, cache.size());
            assertNull(cache.get("short"));
            assertEquals("b", cache.get("long"));
        }
    }
}
