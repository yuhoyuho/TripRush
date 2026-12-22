package com.triprush.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class ConcurrentCallsTest {

    /** A caller scheduled late waited since the gate opened, so that wait belongs to its latency. */
    @Test
    void latencyCountsFromTheSharedGateNotFromEachThreadsWakeUp() throws Exception {
        int callers = 30;
        long[] startedAt = new long[callers];
        try (ConcurrentCalls calls = new ConcurrentCalls(callers)) {
            var outcomes = calls.run(i -> {
                startedAt[i] = System.nanoTime();
                return i;
            });
            long first = Arrays.stream(startedAt).min().orElseThrow();
            for (int i = 0; i < callers; i++) {
                assertThat(outcomes.get(i).nanos()).as("caller %d", i).isGreaterThanOrEqualTo(startedAt[i] - first);
            }
        }
    }
}
