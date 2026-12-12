package com.triprush.offer;

import java.util.List;

/** Offer lookup outcome for the detail API (DOMAIN_RULES 상세 조회 상태). Unknown never carries a price. */
public sealed interface OfferResult {
    enum Reason { MAPPING_MISSING, BUDGET_EXHAUSTED, SUPPLIER_FAILURE }

    record Available(List<OfferItem> items) implements OfferResult {
        public Available {
            items = List.copyOf(items);
            if (items.isEmpty()) {
                throw new IllegalArgumentException("available_without_items");
            }
        }
    }

    record SoldOut() implements OfferResult {
    }

    record Unknown(Reason reason) implements OfferResult {
    }
}
