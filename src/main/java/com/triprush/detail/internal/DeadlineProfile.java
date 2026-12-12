package com.triprush.detail.internal;

import java.time.Duration;

/** Budgets of RESILIENCE_POLICY 예산. The overall deadline differs per API; stage budgets are shared. */
record DeadlineProfile(Duration detailOverall, Duration priceCheckOverall, Duration stay, Duration review,
        Duration supplier, Duration reserve) {
}
