package com.triprush.catalog.internal;

import com.github.benmanes.caffeine.cache.Cache;
import com.triprush.catalog.StaySummary;
import java.util.Optional;

/**
 * Comparison group of PROJECT_PLAN 7 / 9.3 "중복 로딩 ↔ 원자적 로딩": {@code getIfPresent → DB 조회 → put} on the same
 * cache instance and the same instrumented loader as {@link StayCatalogService}. Only the loading method differs.
 * Test code only; production uses {@code Cache.get(key, loader)}.
 */
final class GetIfPresentPutLoading {
    private final StayCatalogService service;
    private final Cache<Long, StaySummary> cache;

    GetIfPresentPutLoading(StayCatalogService service) {
        this.service = service;
        this.cache = service.cache();
    }

    Optional<StaySummary> findForDetail(long stayId) {
        StaySummary cached = cache.getIfPresent(stayId);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<StaySummary> loaded = service.load(stayId);
        loaded.ifPresent(value -> cache.put(stayId, value));
        return loaded;
    }
}
