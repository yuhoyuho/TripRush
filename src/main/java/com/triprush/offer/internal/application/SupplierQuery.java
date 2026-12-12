package com.triprush.offer.internal.application;

import com.triprush.offer.StayConditions;

/** Supplier-side request key: mapped supplierStayId (never derived from stayId) and the same stay conditions. */
public record SupplierQuery(String supplierStayId, StayConditions conditions) {
}
