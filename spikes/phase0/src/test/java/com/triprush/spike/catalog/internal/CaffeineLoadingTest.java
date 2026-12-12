package com.triprush.spike.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** §14.2 cache: Caffeine Cache.get(key, loader) atomicity, failure reload and the non-atomic comparison group. */
class CaffeineLoadingTest {
    final AtomicInteger loads = new AtomicInteger();
    final AtomicInteger concurrentLoads = new AtomicInteger();
    final AtomicInteger maxConcurrentLoads = new AtomicInteger();

    Cache<Long, String> cache() {
        return Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(5)).maximumSize(10_000).recordStats().build();
    }

    String slowDb(long id) {
        loads.incrementAndGet();
        maxConcurrentLoads.accumulateAndGet(concurrentLoads.incrementAndGet(), Math::max);
        try {
            Thread.sleep(100);
            return "stay-" + id;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            concurrentLoads.decrementAndGet();
        }
    }

    List<String> concurrently(int callers, Function<Integer, String> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    gate.await();
                    return call.apply(index);
                }));
            }
            gate.countDown();
            List<String> values = new ArrayList<>();
            for (Future<String> f : futures) {
                values.add(f.get(5, TimeUnit.SECONDS));
            }
            return values;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sameKeyConcurrentMissLoadsOnce() throws Exception {
        Cache<Long, String> cache = cache();
        List<String> values = concurrently(30, i -> cache.get(42L, this::slowDb));
        assertThat(values).containsOnly("stay-42");
        assertThat(loads).hasValue(1);
        System.out.println("atomic_loads=" + loads.get() + " misses=" + cache.stats().missCount());
    }

    @Test
    void nonAtomicComparisonGroupLoadsRepeatedly() throws Exception {
        Cache<Long, String> cache = cache();
        concurrently(30, i -> {
            String hit = cache.getIfPresent(42L);
            if (hit != null) {
                return hit;
            }
            String loaded = slowDb(42L);
            cache.put(42L, loaded);
            return loaded;
        });
        System.out.println("non_atomic_loads=" + loads.get());
        assertThat(loads.get()).isGreaterThan(1);
    }

    @Test
    void failedOrMissingLoadIsNotCachedAndReloads() {
        Cache<Long, String> cache = cache();
        assertThatThrownBy(() -> cache.get(7L, id -> {
            loads.incrementAndGet();
            throw new IllegalStateException("db down");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(cache.getIfPresent(7L)).isNull();
        assertThat(cache.get(7L, id -> {
            loads.incrementAndGet();
            return null;
        })).isNull();
        assertThat(cache.getIfPresent(7L)).isNull();
        assertThat(cache.get(7L, this::slowDb)).isEqualTo("stay-7");
        assertThat(loads).hasValue(3);
    }

    @Test
    void differentKeysLoadIndependently() throws Exception {
        Cache<Long, String> cache = cache();
        concurrently(4, i -> cache.get((long) i, this::slowDb));
        assertThat(loads).hasValue(4);
        assertThat(maxConcurrentLoads.get()).isGreaterThan(1);
    }

    @Test
    void controlledExpiryReloadsOnceForConcurrentCallers() throws Exception {
        java.util.concurrent.atomic.AtomicLong ticker = new java.util.concurrent.atomic.AtomicLong();
        Cache<Long, String> cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(5))
                .ticker(ticker::get).recordStats().build();
        cache.get(42L, this::slowDb);
        ticker.addAndGet(Duration.ofMinutes(5).plusNanos(1).toNanos());
        concurrently(30, i -> cache.get(42L, this::slowDb));
        assertThat(loads).hasValue(2);
        assertThat(cache.stats().evictionCount()).isGreaterThanOrEqualTo(0);
    }
}
