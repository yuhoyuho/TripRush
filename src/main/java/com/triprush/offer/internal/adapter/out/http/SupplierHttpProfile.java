package com.triprush.offer.internal.adapter.out.http;

/**
 * Finite supplier HTTP limits (RESILIENCE_POLICY 시간 제한 책임, ADR-0002). Phase 1 baseline uses the safe profile
 * (lease 100ms, connect 200ms, response 3s); the target profile (25/50/425ms) is compared in Phase 2.
 */
public record SupplierHttpProfile(long leaseMillis, long connectMillis, long responseMillis, int maxTotal, int maxPerRoute) {
    public SupplierHttpProfile {
        if (leaseMillis <= 0 || connectMillis <= 0 || responseMillis <= 0 || maxTotal <= 0 || maxPerRoute <= 0) {
            throw new IllegalArgumentException("supplier http limits must be finite and positive");
        }
    }
}
