package com.triprush.catalog.internal;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.triprush.catalog.SaleState;
import com.triprush.catalog.StayCatalog;
import com.triprush.catalog.StaySummary;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.time.Duration;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * CACHE_POLICY: one Caffeine instance keyed by stayId, atomic {@code Cache.get(key, loader)}. Missing or inactive
 * stays and loader failures are not stored. The cache can be switched off for the comparison groups of 9.3.
 */
@Service
class StayCatalogService implements StayCatalog {
    static final String CACHE_NAME = "stayDetail";
    private final StayReader reader;
    private final Cache<Long, StaySummary> cache;
    private final Counter loads;

    StayCatalogService(StayReader reader, MeterRegistry registry,
            @Value("${triprush.catalog.cache.enabled:true}") boolean enabled,
            @Value("${triprush.catalog.cache.expire-after-write:5m}") Duration expireAfterWrite,
            @Value("${triprush.catalog.cache.maximum-size:10000}") long maximumSize) {
        this.reader = reader;
        this.cache = enabled
                ? Caffeine.newBuilder().expireAfterWrite(expireAfterWrite).maximumSize(maximumSize).recordStats().build()
                : null;
        if (cache != null) {
            CaffeineCacheMetrics.monitor(registry, cache, CACHE_NAME);
        }
        this.loads = Counter.builder("triprush.catalog.stay.loads")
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

    private Optional<StaySummary> load(long stayId) {
        loads.increment();
        return reader.activeSummary(stayId);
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
}
