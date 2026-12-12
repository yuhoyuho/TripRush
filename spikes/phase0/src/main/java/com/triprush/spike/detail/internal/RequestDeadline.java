package com.triprush.spike.detail.internal;

import java.util.function.LongSupplier;

/**
 * Immutable request deadline (PROJECT_PLAN 6.1). Elapsed time uses a monotonic nano clock;
 * remaining = max(0, budget - elapsed). A stage may adopt results until the earlier of
 * (stage start + stage budget) and (overall deadline - response reserve).
 */
final class RequestDeadline {
    private final LongSupplier nanoClock;
    private final long startNanos;
    private final long budgetNanos;
    private final long reserveNanos;

    RequestDeadline(LongSupplier nanoClock, long budgetNanos, long reserveNanos) {
        if (budgetNanos <= 0 || reserveNanos < 0 || reserveNanos >= budgetNanos) {
            throw new IllegalArgumentException("budget");
        }
        this.nanoClock = nanoClock;
        this.startNanos = nanoClock.getAsLong();
        this.budgetNanos = budgetNanos;
        this.reserveNanos = reserveNanos;
    }

    long remainingNanos() {
        return Math.max(0, budgetNanos - (nanoClock.getAsLong() - startNanos));
    }

    /** Remaining nanos for a stage that started now, with the given stage budget. */
    Stage startStage(long stageBudgetNanos) {
        long now = nanoClock.getAsLong();
        long stageEnd = now + stageBudgetNanos;
        long overallEnd = startNanos + budgetNanos - reserveNanos;
        return new Stage(nanoClock, Math.min(stageEnd, overallEnd));
    }

    record Stage(LongSupplier nanoClock, long endNanos) {
        long remainingNanos() {
            return Math.max(0, endNanos - nanoClock.getAsLong());
        }

        /** Check before submit, after dequeue and right before I/O. */
        boolean canStart(long minimumUnitNanos) {
            long remaining = remainingNanos();
            return remaining > 0 && remaining >= minimumUnitNanos;
        }
    }
}
