package com.triprush.detail.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** PROJECT_PLAN 6.1: 단조 시계, 단계 종료 = min(단계 시작 + 예산, 전체 종료 − 여유), 큐·순차 단계가 새 예산을 받지 않음. */
@Tag("critical")
class RequestDeadlineTest {
    final AtomicLong now = new AtomicLong(1_000);

    static long ms(long millis) {
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    RequestDeadline deadline(long overallMs, long reserveMs) {
        return new RequestDeadline(now::get, now.get(), ms(overallMs), ms(reserveMs));
    }

    @Test
    void remainingNeverGoesNegative() {
        RequestDeadline deadline = deadline(1000, 100);
        now.addAndGet(ms(400));
        assertThat(deadline.remainingNanos()).isEqualTo(ms(600));
        now.addAndGet(ms(2000));
        assertThat(deadline.remainingNanos()).isZero();
    }

    @Test
    void stageEndsAtTheEarlierOfStageBudgetAndOverallMinusReserve() {
        RequestDeadline deadline = deadline(1000, 100);
        assertThat(deadline.startStage(ms(200)).remainingNanos()).isEqualTo(ms(200));
        now.addAndGet(ms(500));
        // 550ms supplier budget would end at 1050ms; overall end minus reserve is 900ms.
        RequestDeadline.Stage supplier = deadline.startStage(ms(550));
        assertThat(supplier.remainingNanos()).isEqualTo(ms(400));
    }

    @Test
    void sequentialStagesShareTheOverallDeadline() {
        RequestDeadline deadline = deadline(1000, 100);
        RequestDeadline.Stage stay = deadline.startStage(ms(200));
        now.addAndGet(ms(850));
        assertThat(stay.remainingNanos()).isZero();
        RequestDeadline.Stage review = deadline.startStage(ms(150));
        assertThat(review.remainingNanos()).isEqualTo(ms(50));
        assertThat(review.canStart(ms(50))).isTrue();
        assertThat(review.canStart(ms(51))).isFalse();
        now.addAndGet(ms(50));
        assertThat(review.canStart(0)).isFalse();
    }

    @Test
    void entryTimeBeforeConstructionCounts() {
        long entry = now.get();
        now.addAndGet(ms(300));
        RequestDeadline deadline = new RequestDeadline(now::get, entry, ms(1000), ms(100));
        assertThat(deadline.remainingNanos()).isEqualTo(ms(700));
    }

    @Test
    void rejectsInvalidBudgets() {
        assertThatThrownBy(() -> deadline(0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> deadline(100, 100)).isInstanceOf(IllegalArgumentException.class);
    }
}
