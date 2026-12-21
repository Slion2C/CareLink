package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyRecord;
import com.carelink.inpatient.infrastructure.idempotency.InMemoryIdempotencyStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyResourceTest {

    @Test
    void concurrentSameKeyExecutesActionOnce() throws Exception {
        IdempotencyGuard guard = new IdempotencyGuard(new InMemoryIdempotencyStore(), Clock.systemUTC());
        AtomicInteger runs = new AtomicInteger();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return guard.execute("u1", "A-01", "same-key", "{\"n\":1}", () -> {
                        runs.incrementAndGet();
                        try {
                            Thread.sleep(30);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                        return "once";
                    });
                }));
            }
            ready.await();
            start.countDown();
            for (Future<String> future : futures) {
                assertThat(future.get()).isEqualTo("once");
            }
            assertThat(runs).hasValue(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredTtlRunsActionAgain() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T09:00:00Z"));
        IdempotencyGuard guard = new IdempotencyGuard(new InMemoryIdempotencyStore(), clock);
        AtomicInteger runs = new AtomicInteger();

        String first = guard.execute("u1", "A-01", "ttl-key", "{}", () -> "r" + runs.incrementAndGet());
        String replay = guard.execute("u1", "A-01", "ttl-key", "{}", () -> "r" + runs.incrementAndGet());
        clock.advance(Duration.ofHours(24));
        String again = guard.execute("u1", "A-01", "ttl-key", "{}", () -> "r" + runs.incrementAndGet());

        assertThat(first).isEqualTo("r1");
        assertThat(replay).isEqualTo("r1");
        assertThat(again).isEqualTo("r2");
        assertThat(runs).hasValue(2);
    }

    @Test
    void evictExpiredReclaimsStoredRecords() {
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore();
        Instant createdAt = Instant.parse("2026-12-20T00:00:00Z");
        store.save(record("old", createdAt));

        assertThat(store.evictExpired(createdAt.plus(Duration.ofHours(23)))).isZero();
        assertThat(store.find("u", "op", "old", createdAt.plus(Duration.ofHours(23)))).isPresent();

        assertThat(store.evictExpired(createdAt.plus(Duration.ofHours(24)))).isEqualTo(1);
        assertThat(store.find("u", "op", "old", createdAt.plus(Duration.ofHours(24)))).isEmpty();
        assertThat(store.size()).isZero();
    }

    @Test
    void saveSweepsExpiredAndDropsOldestWhenCapacityIsFull() {
        Instant t0 = Instant.parse("2026-12-20T00:00:00Z");
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(2, new MutableClock(t0));
        store.save(record("expired", t0.minus(Duration.ofHours(25))));
        store.save(record("keep", t0));
        store.save(record("next", t0.plusSeconds(1)));

        assertThat(store.find("u", "op", "expired", t0)).isEmpty();
        assertThat(store.find("u", "op", "keep", t0.plusSeconds(1))).isPresent();
        assertThat(store.find("u", "op", "next", t0.plusSeconds(1))).isPresent();

        store.save(record("newest", t0.plusSeconds(2)));
        assertThat(store.find("u", "op", "keep", t0.plusSeconds(2))).isEmpty();
        assertThat(store.find("u", "op", "newest", t0.plusSeconds(2))).isPresent();
        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    void saveSweepsExpiredRecordsOnThe64thWriteNotBefore() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(10_000, clock);
        Instant expiredAt = clock.instant().minus(Duration.ofHours(25));
        store.save(record("fresh", clock.instant()));
        for (int i = 1; i <= 62; i++) {
            store.save(record("k" + i, expiredAt));
        }

        assertThat(store.size()).isEqualTo(63);

        store.save(record("k63", expiredAt));

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.find("u", "op", "fresh", clock.instant())).isPresent();
        assertThat(store.find("u", "op", "k1", clock.instant())).isEmpty();
        assertThat(store.size()).isEqualTo(2);
    }

    private static IdempotencyRecord record(String key, Instant createdAt) {
        return new IdempotencyRecord("u", "op", key, "hash", "result", createdAt, createdAt.plus(Duration.ofHours(24)));
    }

    static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
