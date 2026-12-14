package com.triprush.catalog.internal;

import com.triprush.catalog.SaleState;
import com.triprush.catalog.StaySummary;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The real transactional {@link StayReader} behind an injected load delay (PROJECT_PLAN 7: "DB 조회를 지연시켜 중복
 * 조회를 드러낸다") and an optional failure switch. The delay runs before the read transaction, so it widens the
 * loading window without holding a pool connection; the failure is thrown before any SQL (database unreachable).
 */
final class ControlledReader extends StayReader {
    private final StayReader delegate;
    private final long delayMillis;
    final AtomicBoolean failing = new AtomicBoolean();

    ControlledReader(StayReader delegate, long delayMillis) {
        super(null);
        this.delegate = delegate;
        this.delayMillis = delayMillis;
    }

    @Override
    public Optional<StaySummary> activeSummary(long stayId) {
        pause();
        if (failing.get()) {
            throw new IllegalStateException("injected stay load failure");
        }
        return delegate.activeSummary(stayId);
    }

    @Override
    public Optional<SaleState> saleState(long stayId) {
        return delegate.saleState(stayId);
    }

    private void pause() {
        try {
            TimeUnit.MILLISECONDS.sleep(delayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted load", e);
        }
    }
}
