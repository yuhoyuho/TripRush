package com.triprush.detail.internal;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.MDC;

/**
 * Bounded executors for the optional detail areas (PROJECT_PLAN 8, comparison group 5). Reviews and the supplier run
 * on separate fixed-size pools with finite queues, so a slow supplier cannot hold the review threads. Every lookup
 * shares the request's {@link RequestDeadline}: the stage starts at submission, queue wait counts against it, a task
 * taken from the queue after its stage ended never starts its I/O, and the caller waits at most until the stage end.
 * A waiting caller never extends the other area's stage. A result that arrives after the stage end is dropped; the
 * running task is not interrupted (blocking I/O ignores interrupts) and finishes within its own client limits.
 * <p>
 * The caller's MDC context is copied into the task explicitly and cleared afterwards; no thread-bound transaction or
 * entity crosses threads, because each module call opens and closes its own read boundary.
 */
final class ParallelLookups implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ParallelLookups.class);

    enum Area {
        REVIEW("review"), SUPPLIER("supplier");

        final String tag;

        Area(String tag) {
            this.tag = tag;
        }
    }

    /** Why a lookup produced no adopted result. */
    enum Miss {
        /** The bounded queue was full at submission: the area fails without waiting. */
        REJECTED,
        /** Taken from the queue after the stage ended: the work was skipped, no I/O started. */
        EXPIRED_BEFORE_START,
        /** The stage ended while the work was queued or running: the caller stopped waiting. */
        TIMEOUT,
        /** The work threw. */
        FAILED,
        /** The waiting request thread was interrupted. */
        INTERRUPTED
    }

    record Limits(int reviewThreads, int reviewQueue, int supplierThreads, int supplierQueue) {
        Limits {
            if (reviewThreads < 1 || reviewQueue < 1 || supplierThreads < 1 || supplierQueue < 1) {
                throw new IllegalArgumentException("executor limits must be positive");
            }
        }
    }

    private final ThreadPoolExecutor reviewExecutor;
    private final ThreadPoolExecutor supplierExecutor;
    private final LongSupplier nanoClock;
    private final MeterRegistry registry;

    ParallelLookups(Limits limits, LongSupplier nanoClock, MeterRegistry registry) {
        this.reviewExecutor = executor(Area.REVIEW, limits.reviewThreads(), limits.reviewQueue());
        this.supplierExecutor = executor(Area.SUPPLIER, limits.supplierThreads(), limits.supplierQueue());
        this.nanoClock = nanoClock;
        this.registry = registry;
        bind(reviewExecutor, Area.REVIEW);
        bind(supplierExecutor, Area.SUPPLIER);
    }

    private static ThreadPoolExecutor executor(Area area, int threads, int queue) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), threadFactory("detail-" + area.tag + "-"),
                new ThreadPoolExecutor.AbortPolicy());
        executor.prestartAllCoreThreads();
        return executor;
    }

    private static ThreadFactory threadFactory(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private void bind(ThreadPoolExecutor executor, Area area) {
        // Gauges only (executor.active, executor.queued, executor.pool.size, ...): the raw executor stays unwrapped
        // so a timed-out queued task can be removed.
        new ExecutorServiceMetrics(executor, "detail." + area.tag, List.of()).bindTo(registry);
    }

    /**
     * Submits {@code work} for {@code area}. The stage must have been started at this call (submission time).
     *
     * @param onMiss value used when the area produces no adopted result
     */
    <T> Lookup<T> submit(Area area, RequestDeadline.Stage stage, Supplier<T> work, Function<Miss, T> onMiss) {
        ThreadPoolExecutor executor = executor(area);
        Map<String, String> context = MDC.getCopyOfContextMap();
        long submitted = nanoClock.getAsLong();
        FutureTask<Result<T>> task = new FutureTask<>(() -> {
            if (context != null) {
                MDC.setContextMap(context);
            }
            try {
                Timer.builder("triprush.detail.lookup.queue.wait")
                        .description("Time from submission to the start of a detail lookup task")
                        .tag("area", area.tag)
                        .register(registry)
                        .record(nanoClock.getAsLong() - submitted, TimeUnit.NANOSECONDS);
                // Re-checked after dequeue: queue wait never earns a new budget, and expired work starts no I/O.
                if (!stage.canStart(0)) {
                    return new Result<>(null, Miss.EXPIRED_BEFORE_START);
                }
                return new Result<>(work.get(), null);
            } finally {
                MDC.clear();
            }
        });
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            return new Lookup<>(area, null, stage, onMiss);
        }
        return new Lookup<>(area, task, stage, onMiss);
    }

    private ThreadPoolExecutor executor(Area area) {
        return area == Area.REVIEW ? reviewExecutor : supplierExecutor;
    }

    private record Result<T>(T value, Miss miss) {
    }

    /** A submitted lookup. {@link #await()} is called once, by the request thread. */
    final class Lookup<T> {
        private final Area area;
        private final FutureTask<Result<T>> task;
        private final RequestDeadline.Stage stage;
        private final Function<Miss, T> onMiss;

        private Lookup(Area area, FutureTask<Result<T>> task, RequestDeadline.Stage stage, Function<Miss, T> onMiss) {
            this.area = area;
            this.task = task;
            this.stage = stage;
            this.onMiss = onMiss;
        }

        /** Waits at most until this lookup's stage end; never longer, whatever the other area does. */
        T await() {
            if (task == null) {
                return miss(Miss.REJECTED);
            }
            try {
                Result<T> result = task.get(stage.remainingNanos(), TimeUnit.NANOSECONDS);
                if (result.miss() != null) {
                    return miss(result.miss());
                }
                count("adopted");
                return result.value();
            } catch (TimeoutException e) {
                abandon();
                return miss(Miss.TIMEOUT);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                LOG.warn("detail {} lookup failed: {}", area.tag, cause.toString());
                return miss(Miss.FAILED);
            } catch (CancellationException e) {
                return miss(Miss.FAILED);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                abandon();
                return miss(Miss.INTERRUPTED);
            }
        }

        /** A queued task is removed; a running one completes on its own and its result is discarded. */
        private void abandon() {
            task.cancel(false);
            executor(area).remove(task);
        }

        private T miss(Miss miss) {
            count(miss.name().toLowerCase(java.util.Locale.ROOT));
            return onMiss.apply(miss);
        }

        private void count(String result) {
            Counter.builder("triprush.detail.lookups")
                    .description("Detail optional-area lookups by area and outcome (parallel execution)")
                    .tag("area", area.tag)
                    .tag("result", result)
                    .register(registry)
                    .increment();
        }
    }

    int activeCount(Area area) {
        return executor(area).getActiveCount();
    }

    int queuedCount(Area area) {
        return executor(area).getQueue().size();
    }

    @Override
    public void close() {
        reviewExecutor.shutdownNow();
        supplierExecutor.shutdownNow();
    }
}
