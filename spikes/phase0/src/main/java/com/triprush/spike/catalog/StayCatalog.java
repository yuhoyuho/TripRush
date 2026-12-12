package com.triprush.spike.catalog;

import java.time.ZoneId;
import java.util.Optional;

/** Public catalog API. {@link #currentSaleState} must bypass the detail cache. */
public interface StayCatalog {
    Optional<StaySummary> findForDetail(long stayId);

    Optional<SaleState> currentSaleState(long stayId);

    record StaySummary(long id, String name, String description, ZoneId timeZone) {}

    record SaleState(long id, boolean active, ZoneId timeZone) {}
}
