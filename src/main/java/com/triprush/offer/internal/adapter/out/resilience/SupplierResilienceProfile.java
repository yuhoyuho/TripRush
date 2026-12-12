package com.triprush.offer.internal.adapter.out.resilience;

import java.time.Duration;

/**
 * Circuit breaker and bulkhead settings (RESILIENCE_POLICY Circuit Breaker, PROJECT_PLAN 6.2–6.3, 9.3 비교군). The
 * switches select comparison groups 2–4; groups 1 and 2 run with both off.
 */
public record SupplierResilienceProfile(
        boolean circuitBreakerEnabled,
        int slidingWindowSize,
        int minimumNumberOfCalls,
        float failureRateThreshold,
        Duration slowCallDurationThreshold,
        float slowCallRateThreshold,
        Duration waitDurationInOpenState,
        int permittedNumberOfCallsInHalfOpenState,
        boolean bulkheadEnabled,
        int bulkheadMaxConcurrentCalls) {

    public SupplierResilienceProfile {
        if (slidingWindowSize <= 0 || minimumNumberOfCalls <= 0 || minimumNumberOfCalls > slidingWindowSize
                || failureRateThreshold <= 0 || failureRateThreshold > 100
                || slowCallRateThreshold <= 0 || slowCallRateThreshold > 100
                || slowCallDurationThreshold.isNegative() || slowCallDurationThreshold.isZero()
                || waitDurationInOpenState.isNegative() || waitDurationInOpenState.isZero()
                || permittedNumberOfCallsInHalfOpenState <= 0 || bulkheadMaxConcurrentCalls <= 0) {
            throw new IllegalArgumentException("supplier resilience settings must be finite and positive");
        }
    }

    /** PROJECT_PLAN 6.2 initial values with both guards on (comparison group 4). */
    public static SupplierResilienceProfile planDefaults(int bulkheadMaxConcurrentCalls) {
        return new SupplierResilienceProfile(true, 20, 10, 50f, Duration.ofMillis(400), 50f, Duration.ofSeconds(10), 3,
                true, bulkheadMaxConcurrentCalls);
    }
}
