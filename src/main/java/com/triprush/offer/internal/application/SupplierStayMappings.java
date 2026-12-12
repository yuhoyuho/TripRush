package com.triprush.offer.internal.application;

import java.util.Optional;

/** Fixed stayId → supplierStayId mapping owned by offer. A missing mapping means no supplier call. */
@FunctionalInterface
public interface SupplierStayMappings {
    Optional<String> supplierStayId(long stayId);
}
