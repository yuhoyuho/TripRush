package com.triprush.spike.catalog.internal;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

interface StayRepository extends JpaRepository<StayEntity, Long> {
    /** Projection read: no entity is returned outside the module. */
    @Query("select s.id as id, s.saleStatus as saleStatus, s.timeZone as timeZone from StayEntity s where s.id = :id")
    Optional<SaleStateRow> findSaleState(long id);

    interface SaleStateRow {
        Long getId();

        String getSaleStatus();

        String getTimeZone();
    }
}
