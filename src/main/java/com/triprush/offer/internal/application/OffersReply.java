package com.triprush.offer.internal.application;

import com.triprush.offer.OfferItem;
import java.util.List;

/** Validated supplier offers response. Rooms holds only sellable rates, at least one. */
public sealed interface OffersReply {
    record Rooms(List<OfferItem> sellable) implements OffersReply {
        public Rooms {
            sellable = List.copyOf(sellable);
        }
    }

    record NoInventory() implements OffersReply {
    }

    record Failed(FailureKind kind) implements OffersReply {
    }
}
