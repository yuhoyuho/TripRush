package com.triprush.catalog.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

/**
 * Starts N calls at the same instant behind a gate and returns each outcome with its latency from the gate opening,
 * one start time for all callers: the time a thread needs to be scheduled is part of its latency.
 */
final class ConcurrentCalls implements AutoCloseable {
    record Outcome<T>(T value, Throwable error, long nanos) {
    }

    private final ExecutorService pool;
    private final int callers;

    ConcurrentCalls(int callers) {
        this.callers = callers;
        this.pool = Executors.newFixedThreadPool(callers);
    }

    <T> List<Outcome<T>> run(IntFunction<T> call) throws Exception {
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicLong opened = new AtomicLong();
        List<Future<Outcome<T>>> futures = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                gate.await();
                long start = opened.get();
                try {
                    T value = call.apply(index);
                    return new Outcome<T>(value, null, System.nanoTime() - start);
                } catch (RuntimeException e) {
                    return new Outcome<T>(null, e, System.nanoTime() - start);
                }
            }));
        }
        if (!ready.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("callers not ready");
        }
        opened.set(System.nanoTime());
        gate.countDown();
        List<Outcome<T>> outcomes = new ArrayList<>();
        for (Future<Outcome<T>> future : futures) {
            outcomes.add(future.get(30, TimeUnit.SECONDS));
        }
        return outcomes;
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
