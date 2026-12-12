package com.triprush.offer.internal.application;

import com.triprush.offer.Selection;
import java.util.function.LongSupplier;

/** Outbound port to the supplier. Implementations re-check the budget right before I/O and after the response. */
public interface SupplierOfferPort {
    OffersReply offers(SupplierQuery query, LongSupplier remainingNanos);

    RecheckReply recheck(SupplierQuery query, Selection selection, LongSupplier remainingNanos);
}
