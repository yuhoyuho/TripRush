package com.triprush.offer.internal.adapter.out.resilience;

import com.triprush.offer.Selection;
import com.triprush.offer.internal.application.FailureKind;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierOfferPort;
import com.triprush.offer.internal.application.SupplierQuery;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Resilience guard around the supplier HTTP adapter (ADR-0004, PROJECT_PLAN 6.2–6.3):
 * {@code SemaphoreBulkhead(wait 0, shared) → CircuitBreaker(per operation) → adapter (budget re-check, HTTP,
 * contract validation)}.
 * <ol>
 * <li>A bulkhead rejection never enters the breaker, so HALF_OPEN trial permits and samples stay untouched.</li>
 * <li>An OPEN breaker never reaches the adapter; the bulkhead permit is released in {@code finally}.</li>
 * <li>The physical result is recorded exactly once: supplier failures as errors; normal, sold-out, rate-removed and
 * late-but-valid answers as successes (slow by duration); budget exhaustion (no I/O, or a deadline-shortened client
 * limit that expired before the slow-call threshold; past it, a slow success sample) and the contractual
 * INVALID_SELECTION as ignored outcomes, which return the breaker permit without a sample.</li>
 * <li>The bulkhead permit is returned exactly once at the call boundary.</li>
 * </ol>
 * Rejections ({@code circuit_open}, {@code bulkhead_full}) are counted apart from physical attempts. Retry is off.
 */
public final class ResilientSupplierOfferPort implements SupplierOfferPort {
    static final String OFFERS = "offers";
    static final String RECHECK = "recheck";

    private final SupplierOfferPort delegate;
    private final Bulkhead bulkhead;
    private final CircuitBreaker offersBreaker;
    private final CircuitBreaker recheckBreaker;
    private final LongSupplier nanoTime;
    private final MeterRegistry registry;

    private enum Verdict { SUCCESS, FAILURE, IGNORED }

    /** Carries a classified supplier failure into the breaker; no stack trace, it is a sample marker. */
    static final class SupplierFailure extends RuntimeException {
        SupplierFailure(FailureKind kind) {
            super(kind.name(), null, false, false);
        }
    }

    /** Outcome excluded from breaker samples (ignoreExceptions): the permit is released, nothing is recorded. */
    static final class ExcludedOutcome extends RuntimeException {
        ExcludedOutcome(String reason) {
            super(reason, null, false, false);
        }
    }

    ResilientSupplierOfferPort(SupplierOfferPort delegate, Bulkhead bulkhead, CircuitBreaker offersBreaker,
            CircuitBreaker recheckBreaker, LongSupplier nanoTime, MeterRegistry registry) {
        this.delegate = delegate;
        this.bulkhead = bulkhead;
        this.offersBreaker = offersBreaker;
        this.recheckBreaker = recheckBreaker;
        this.nanoTime = nanoTime;
        this.registry = registry;
    }

    /**
     * Wraps {@code delegate} according to the profile. With both guards off the delegate is returned unchanged
     * (comparison groups 1 and 2).
     */
    public static SupplierOfferPort wrap(SupplierOfferPort delegate, SupplierResilienceProfile profile, Clock clock,
            MeterRegistry registry) {
        if (!profile.circuitBreakerEnabled() && !profile.bulkheadEnabled()) {
            return delegate;
        }
        Bulkhead bulkhead = profile.bulkheadEnabled() ? Bulkhead.of("supplier", BulkheadConfig.custom()
                .maxConcurrentCalls(profile.bulkheadMaxConcurrentCalls())
                .maxWaitDuration(Duration.ZERO)
                .fairCallHandlingStrategyEnabled(false)
                .build()) : null;
        CircuitBreakerConfig config = profile.circuitBreakerEnabled() ? breakerConfig(profile, clock) : null;
        CircuitBreaker offers = config == null ? null : CircuitBreaker.of("supplier-offers", config);
        CircuitBreaker recheck = config == null ? null : CircuitBreaker.of("supplier-recheck", config);
        ResilientSupplierOfferPort port = new ResilientSupplierOfferPort(delegate, bulkhead, offers, recheck,
                System::nanoTime, registry);
        port.bindMetrics();
        return port;
    }

    static CircuitBreakerConfig breakerConfig(SupplierResilienceProfile profile, Clock clock) {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(profile.slidingWindowSize())
                .minimumNumberOfCalls(profile.minimumNumberOfCalls())
                .failureRateThreshold(profile.failureRateThreshold())
                .slowCallDurationThreshold(profile.slowCallDurationThreshold())
                .slowCallRateThreshold(profile.slowCallRateThreshold())
                .waitDurationInOpenState(profile.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(profile.permittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .ignoreExceptions(ExcludedOutcome.class)
                .clock(clock)
                .build();
    }

    @Override
    public OffersReply offers(SupplierQuery query, LongSupplier remainingNanos) {
        return guard(OFFERS, offersBreaker, () -> delegate.offers(query, remainingNanos), OffersReply.Failed::new,
                reply -> switch (reply) {
                    case OffersReply.Rooms rooms -> Verdict.SUCCESS;
                    case OffersReply.NoInventory none -> Verdict.SUCCESS;
                    case OffersReply.Failed failed -> verdict(failed.kind());
                });
    }

    @Override
    public RecheckReply recheck(SupplierQuery query, Selection selection, LongSupplier remainingNanos) {
        return guard(RECHECK, recheckBreaker, () -> delegate.recheck(query, selection, remainingNanos),
                RecheckReply.Failed::new, reply -> switch (reply) {
                    case RecheckReply.Available available -> Verdict.SUCCESS;
                    case RecheckReply.NoInventory none -> Verdict.SUCCESS;
                    case RecheckReply.RateRemoved removed -> Verdict.SUCCESS;
                    case RecheckReply.InvalidSelection invalid -> Verdict.IGNORED;
                    case RecheckReply.Failed failed -> verdict(failed.kind());
                });
    }

    private static Verdict verdict(FailureKind kind) {
        return switch (kind) {
            // Nothing was sent, or our deadline cut the exchange: the breaker permit goes back without a sample
            // (a cut that outlasted the slow-call threshold is turned into a slow sample in guard()).
            case BUDGET_EXHAUSTED, DEADLINE_CUT -> Verdict.IGNORED;
            // The supplier answered validly; only the request deadline dropped it.
            case LATE_RESULT -> Verdict.SUCCESS;
            // Rejections from an inner guard cannot happen here, but must never count against the supplier.
            case CIRCUIT_OPEN, BULKHEAD_FULL -> Verdict.IGNORED;
            case POOL_TIMEOUT, CONNECT, TIMEOUT, IO, HTTP_STATUS, CONTRACT_VIOLATION -> Verdict.FAILURE;
        };
    }

    private <R> R guard(String operation, CircuitBreaker breaker, Supplier<R> call, Function<FailureKind, R> rejected,
            Function<R, Verdict> verdict) {
        if (bulkhead != null && !bulkhead.tryAcquirePermission()) {
            reject(operation, "bulkhead_full");
            return rejected.apply(FailureKind.BULKHEAD_FULL);
        }
        try {
            if (breaker == null) {
                return call.get();
            }
            if (!breaker.tryAcquirePermission()) {
                reject(operation, "circuit_open");
                return rejected.apply(FailureKind.CIRCUIT_OPEN);
            }
            long start = nanoTime.getAsLong();
            R reply;
            try {
                reply = call.get();
            } catch (RuntimeException | Error e) {
                // An unexpected adapter fault is still a failed physical exchange; record it once and propagate.
                breaker.onError(nanoTime.getAsLong() - start, TimeUnit.NANOSECONDS, e);
                throw e;
            }
            long elapsed = nanoTime.getAsLong() - start;
            Verdict decided = verdict.apply(reply);
            if (decided == Verdict.IGNORED && isDeadlineCut(reply)
                    && elapsed > breaker.getCircuitBreakerConfig().getSlowCallDurationThreshold().toNanos()) {
                // A sent exchange that the deadline cut after it outlasted the slow-call threshold proves the supplier
                // is at least slow: record a slow sample (never a failure), so cut budgets cannot keep the circuit
                // closed. "Outlasted" is strict, matching Resilience4j's own slow test (duration > threshold); an
                // unsent BUDGET_EXHAUSTED is never a sample, however long the caller was delayed.
                decided = Verdict.SUCCESS;
            }
            switch (decided) {
                case SUCCESS -> breaker.onSuccess(elapsed, TimeUnit.NANOSECONDS);
                case FAILURE -> breaker.onError(elapsed, TimeUnit.NANOSECONDS, new SupplierFailure(failureKind(reply)));
                case IGNORED -> breaker.onError(elapsed, TimeUnit.NANOSECONDS, new ExcludedOutcome(operation));
            }
            return reply;
        } finally {
            if (bulkhead != null) {
                bulkhead.onComplete();
            }
        }
    }

    private static boolean isDeadlineCut(Object reply) {
        return switch (reply) {
            case OffersReply.Failed failed -> failed.kind() == FailureKind.DEADLINE_CUT;
            case RecheckReply.Failed failed -> failed.kind() == FailureKind.DEADLINE_CUT;
            default -> false;
        };
    }

    private static FailureKind failureKind(Object reply) {
        return switch (reply) {
            case OffersReply.Failed failed -> failed.kind();
            case RecheckReply.Failed failed -> failed.kind();
            default -> throw new IllegalStateException("not a failure: " + reply.getClass().getSimpleName());
        };
    }

    private void reject(String operation, String reason) {
        Counter.builder("triprush.supplier.resilience.rejections")
                .description("Supplier calls rejected before the HTTP client (no physical attempt, no circuit sample)")
                .tag("operation", operation)
                .tag("reason", reason)
                .register(registry)
                .increment();
    }

    void bindMetrics() {
        if (bulkhead != null) {
            Gauge.builder("triprush.supplier.bulkhead.available", bulkhead,
                            b -> b.getMetrics().getAvailableConcurrentCalls())
                    .description("Free permits of the shared supplier bulkhead")
                    .register(registry);
            Gauge.builder("triprush.supplier.bulkhead.max", bulkhead, b -> b.getMetrics().getMaxAllowedConcurrentCalls())
                    .register(registry);
        }
        bindBreaker(OFFERS, offersBreaker);
        bindBreaker(RECHECK, recheckBreaker);
    }

    private void bindBreaker(String operation, CircuitBreaker breaker) {
        if (breaker == null) {
            return;
        }
        Gauge.builder("triprush.supplier.circuit.state", breaker, b -> b.getState().getOrder())
                .description("Circuit state order: 0 CLOSED, 1 OPEN, 2 HALF_OPEN (Resilience4j State#getOrder)")
                .tag("operation", operation)
                .register(registry);
        Gauge.builder("triprush.supplier.circuit.buffered", breaker, b -> b.getMetrics().getNumberOfBufferedCalls())
                .tag("operation", operation)
                .register(registry);
        breaker.getEventPublisher().onStateTransition(event -> Counter.builder("triprush.supplier.circuit.transitions")
                .tag("operation", operation)
                .tag("from", event.getStateTransition().getFromState().name())
                .tag("to", event.getStateTransition().getToState().name())
                .register(registry)
                .increment());
    }

    CircuitBreaker breaker(String operation) {
        return OFFERS.equals(operation) ? offersBreaker : recheckBreaker;
    }

    Bulkhead bulkhead() {
        return bulkhead;
    }
}
