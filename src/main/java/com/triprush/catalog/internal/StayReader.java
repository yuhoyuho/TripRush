package com.triprush.catalog.internal;

import com.triprush.catalog.SaleState;
import com.triprush.catalog.StaySummary;
import java.time.ZoneId;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Read transactions owned by catalog: the DTO is built inside and the transaction ends on return. */
@Component
class StayReader {
    private static final String ACTIVE = "ACTIVE";
    private final StayRepository stays;

    StayReader(StayRepository stays) {
        this.stays = stays;
    }

    @Transactional(readOnly = true)
    public Optional<StaySummary> activeSummary(long stayId) {
        return stays.findById(stayId)
                .filter(stay -> ACTIVE.equals(stay.saleStatus))
                .map(stay -> new StaySummary(stay.id, stay.name, stay.description, ZoneId.of(stay.timeZone)));
    }

    @Transactional(readOnly = true)
    public Optional<SaleState> saleState(long stayId) {
        return stays.findSaleState(stayId)
                .map(row -> new SaleState(row.getId(), ACTIVE.equals(row.getSaleStatus()), ZoneId.of(row.getTimeZone())));
    }
}
