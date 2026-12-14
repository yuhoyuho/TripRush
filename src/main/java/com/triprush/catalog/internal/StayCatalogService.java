package com.triprush.catalog.internal;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.triprush.catalog.SaleState;
import com.triprush.catalog.StayCatalog;
import com.triprush.catalog.StaySummary;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * CACHE_POLICY: one Caffeine instance keyed by stayId, atomic {@code Cache.get(key, loader)}. Missing or inactive
 * stays and loader failures are not stored. The cache can be switched off for the comparison groups of 9.3.
 *
 * <p>Loader instrumentation is separate from the Caffeine statistics (a miss is not a database load): loads by
 * result, loads in flight, the highest number of loads seen in flight at once, and the loader duration.
 */
@Service
class StayCatalogService implements StayCatalog {
    static final String CACHE_NAME = "stayDetail";
    static final String LOADS = "triprush.catalog.stay.loads";
    private final StayReader reader;
    private final Cache<Long, StaySummary> cache;
    private final Counter found;
    private final Counter absent;
    private final Counter failed;
    private final Timer loadTimer;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();

    @Autowired
    StayCatalogService(StayReader reader, MeterRegistry registry,
            @Value("${triprush.catalog.cache.enabled:true}") boolean enabled,
            @Value("${triprush.catalog.cache.expire-after-write:5m}") Duration expireAfterWrite,
            @Value("${triprush.catalog.cache.maximum-size:10000}") long maximumSize) {
        this(reader, registry, enabled ? newCache(expireAfterWrite, maximumSize, Ticker.systemTicker()) : null);
    }

    /** Experiments and tests pass a cache built by {@link #newCache} with a controlled ticker, or null for OFF. */
    StayCatalogService(StayReader reader, MeterRegistry registry, Cache<Long, StaySummary> cache) {
        this.reader = reader;
        this.cache = cache;
        if (cache != null) {
            CaffeineCacheMetrics.monitor(registry, cache, CACHE_NAME);
        }
        this.found = loads(registry, "found");
        this.absent = loads(registry, "absent");
        this.failed = loads(registry, "failure");
        this.loadTimer = Timer.builder("triprush.catalog.stay.load.duration")
                .description("Time spent in the detail stay database load, including loads whose caller gave up")
                .register(registry);
        Gauge.builder("triprush.catalog.stay.loads.inflight", inFlight, AtomicInteger::get)
                .description("Detail stay database loads currently running").register(registry);
        Gauge.builder("triprush.catalog.stay.loads.inflight.max", maxInFlight, AtomicInteger::get)
                .description("Highest number of detail stay loads running at the same time since start")
                .register(registry);
    }

    /** The single cache configuration of CACHE_POLICY; the loading-method comparison reuses it unchanged. */
    static Cache<Long, StaySummary> newCache(Duration expireAfterWrite, long maximumSize, Ticker ticker) {
        return Caffeine.newBuilder().expireAfterWrite(expireAfterWrite).maximumSize(maximumSize).ticker(ticker)
                .recordStats().build();
    }

    private static Counter loads(MeterRegistry registry, String result) {
        return Counter.builder(LOADS).tag("result", result)
                .description("Database loads for the detail stay lookup (cache misses that reached the loader)")
                .register(registry);
    }

    @Override
    public Optional<StaySummary> findForDetail(long stayId) {
        if (cache == null) {
            return load(stayId);
        }
        // A null loader result is not stored, so missing and inactive stays are re-read next time.
        return Optional.ofNullable(cache.get(stayId, id -> load(id).orElse(null)));
    }

    /** One database load: counted by result, timed, and tracked while in flight. Failures propagate unchanged. */
    Optional<StaySummary> load(long stayId) {
        int running = inFlight.incrementAndGet();
        maxInFlight.accumulateAndGet(running, Math::max);
        long start = System.nanoTime();
        try {
            Optional<StaySummary> result = reader.activeSummary(stayId);
            (result.isPresent() ? found : absent).increment();
            return result;
        } catch (RuntimeException e) {
            failed.increment();
            throw e;
        } finally {
            loadTimer.record(Duration.ofNanos(System.nanoTime() - start));
            inFlight.decrementAndGet();
        }
    }

    @Override
    public Optional<SaleState> currentSaleState(long stayId) {
        return reader.saleState(stayId);
    }

    /** Seed changes clear the whole cache before a run (CACHE_POLICY 무효화). */
    void invalidateAll() {
        if (cache != null) {
            cache.invalidateAll();
        }
    }

    /** Statistics of the single cache instance for tests and experiments (null when the cache is OFF). */
    Cache<Long, StaySummary> cache() {
        return cache;
    }

    int maxLoadsInFlight() {
        return maxInFlight.get();
    }

    void resetMaxLoadsInFlight() {
        maxInFlight.set(inFlight.get());
    }
}
