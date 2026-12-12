package com.triprush.spike.offer.internal.adapter.out.http;

/** Supplier wire DTO. Must never appear in a public offer type. */
public record SupplierPriceDto(String amount, String currency, String basis) {}
