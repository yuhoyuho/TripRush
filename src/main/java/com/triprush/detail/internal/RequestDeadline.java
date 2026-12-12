package com.triprush.detail.internal;

import java.util.function.LongSupplier;

/**
 * Immutable request deadline (PROJECT_PLAN 6.1), created once from the entry time. Elapsed time uses a monotonic
 * nano clock and remaining = max(0, budget − elapsed). A stage adopts results until the earlier of
 * (stage start + stage budget) and (overall end − response reserve); sequential stages share the overall end.
 */
final class RequestDeadline {
    private final LongSupplier nanoClock;
    private final long startNanos;
    private final long budgetNanos;
    private final long reserveNanos;

    RequestDeadline(LongSupplier nanoClock, long startNanos, long budgetNanos, long reserveNanos) {
        if (budgetNanos <= 0 || reserveNanos < 0 || reserveNanos >= budgetNanos) {
            throw new IllegalArgumentException("budget");
        }
        this.nanoClock = nanoClock;
        this.startNanos = startNanos;
        this.budgetNanos = budgetNanos;
        this.reserveNanos = reserveNanos;
    }

    long remainingNanos() {
        return Math.max(0, budgetNanos - (nanoClock.getAsLong() - startNanos));
    }

    Stage startStage(long stageBudgetNanos) {
        long now = nanoClock.getAsLong();
        return new Stage(nanoClock, Math.min(now + stageBudgetNanos, startNanos + budgetNanos - reserveNanos));
    }

    record Stage(LongSupplier nanoClock, long endNanos) {
        long remainingNanos() {
            return Math.max(0, endNanos - nanoClock.getAsLong());
        }

        /** Checked before a stage starts and again by the supplier adapter right before I/O. */
        boolean canStart(long minimumUnitNanos) {
            long remaining = remainingNanos();
            return remaining > 0 && remaining >= minimumUnitNanos;
        }

        boolean expired() {
            return remainingNanos() == 0;
        }
    }
}
