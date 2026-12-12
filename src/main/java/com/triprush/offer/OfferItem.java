package com.triprush.offer;

/** A room rate confirmed sellable by a valid supplier response. */
public record OfferItem(String roomId, String rateId, Money price) {
}
