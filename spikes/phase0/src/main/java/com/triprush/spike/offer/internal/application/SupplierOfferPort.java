package com.triprush.spike.offer.internal.application;

import com.triprush.spike.offer.PriceCheck.Selection;
import com.triprush.spike.offer.internal.domain.TotalPrice;
import java.util.Optional;

public interface SupplierOfferPort {
    Optional<TotalPrice> recheck(String supplierStayId, Selection selection);
}
