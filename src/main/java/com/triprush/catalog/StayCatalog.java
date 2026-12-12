package com.triprush.catalog;

import java.util.Optional;

/**
 * Public catalog API. {@link #findForDetail} may serve the detail cache; {@link #currentSaleState} always reads the
 * database projection in a new read transaction and never touches the cache, its loader or its entries.
 * Both return empty for a missing stay; findForDetail is also empty for INACTIVE. Database failures propagate.
 */
public interface StayCatalog {
    Optional<StaySummary> findForDetail(long stayId);

    Optional<SaleState> currentSaleState(long stayId);
}
