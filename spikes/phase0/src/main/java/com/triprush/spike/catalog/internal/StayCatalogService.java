package com.triprush.spike.catalog.internal;

import com.triprush.spike.catalog.StayCatalog;
import java.time.ZoneId;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class StayCatalogService implements StayCatalog {
    private final StayRepository stays;

    StayCatalogService(StayRepository stays) {
        this.stays = stays;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<StaySummary> findForDetail(long stayId) {
        return stays.findById(stayId)
                .filter(s -> "ACTIVE".equals(s.saleStatus))
                .map(s -> new StaySummary(s.id, s.name, s.description, ZoneId.of(s.timeZone)));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<SaleState> currentSaleState(long stayId) {
        return stays.findSaleState(stayId)
                .map(r -> new SaleState(r.getId(), "ACTIVE".equals(r.getSaleStatus()), ZoneId.of(r.getTimeZone())));
    }
}
