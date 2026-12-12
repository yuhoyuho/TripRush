package com.triprush.offer.internal.application;

/**
 * Why a supplier call produced no usable answer.
 * <ul>
 * <li>BUDGET_EXHAUSTED: the deadline passed before any I/O; nothing was sent.</li>
 * <li>LATE_RESULT: a physical attempt returned a valid answer after the deadline; the answer is dropped, but the
 * supplier itself behaved (the circuit records it as a success, possibly slow).</li>
 * <li>CIRCUIT_OPEN, BULKHEAD_FULL: rejected by the resilience guard; nothing was sent and no circuit sample exists.</li>
 * </ul>
 */
public enum FailureKind {
    POOL_TIMEOUT, CONNECT, TIMEOUT, IO, HTTP_STATUS, CONTRACT_VIOLATION, BUDGET_EXHAUSTED, LATE_RESULT,
    CIRCUIT_OPEN, BULKHEAD_FULL;

    /** True when the deadline, not the supplier, is why the answer is missing. */
    public boolean deadline() {
        return this == BUDGET_EXHAUSTED || this == LATE_RESULT;
    }
}
