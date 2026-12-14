package com.triprush.offer.internal.adapter.out.http;

import com.triprush.offer.Selection;
import com.triprush.offer.internal.application.FailureKind;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierOfferPort;
import com.triprush.offer.internal.application.SupplierQuery;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.net.URIBuilder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Supplier HTTP adapter (PROJECT_PLAN 5.4, ADR-0002). One physical attempt per call, counted by
 * {@code triprush.supplier.http.attempts{operation,result}}. The budget is checked right before I/O (no attempt when
 * under 1ms), bounds the lease and response timeouts of the exchange, and is checked again after validation (result
 * dropped when the stage deadline passed meanwhile).
 */
public final class HttpSupplierOfferAdapter implements SupplierOfferPort {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final SupplierHttpClient http;
    private final URI baseUrl;
    private final MeterRegistry registry;

    public HttpSupplierOfferAdapter(SupplierHttpClient http, URI baseUrl, MeterRegistry registry) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.registry = registry;
    }

    private interface Reader<T> {
        T read(int status, ResponseBody body);
    }

    /** Reads the entity at most once, bounded by the contract limit. */
    private static final class ResponseBody {
        private final HttpUriRequestBase request;
        private final HttpEntity entity;

        ResponseBody(HttpUriRequestBase request, HttpEntity entity) {
            this.request = request;
            this.entity = entity;
        }

        byte[] bounded() throws IOException {
            if (entity == null) {
                return new byte[0];
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            try (InputStream in = entity.getContent()) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    if (out.size() > SupplierContract.MAX_BODY) {
                        // Closing alone would drain the remaining chunks for reuse; cancel discards the connection.
                        request.cancel();
                        throw new SupplierContract.Violation("body_too_large");
                    }
                }
            }
            return out.toByteArray();
        }
    }

    @Override
    public OffersReply offers(SupplierQuery query, LongSupplier remainingNanos) {
        URI uri;
        try {
            uri = new URIBuilder(baseUrl).appendPathSegments("supplier", "v1", "stays", query.supplierStayId(), "offers")
                    .addParameter("checkIn", query.conditions().checkIn().toString())
                    .addParameter("checkOut", query.conditions().checkOut().toString())
                    .addParameter("guests", Integer.toString(query.conditions().guests()))
                    .build();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        Outcome<OffersReply> outcome = execute("offers", new HttpGet(uri), remainingNanos, (status, body) -> {
            if (status != 200) {
                return null;
            }
            return SupplierContract.offers(bytes(body), query);
        });
        return switch (outcome.kind()) {
            case null -> outcome.value();
            default -> new OffersReply.Failed(outcome.kind());
        };
    }

    @Override
    public RecheckReply recheck(SupplierQuery query, Selection selection, LongSupplier remainingNanos) {
        ObjectNode payload = JSON.createObjectNode()
                .put("roomId", selection.roomId())
                .put("rateId", selection.rateId())
                .put("checkIn", query.conditions().checkIn().toString())
                .put("checkOut", query.conditions().checkOut().toString())
                .put("guests", query.conditions().guests());
        URI uri;
        try {
            uri = new URIBuilder(baseUrl)
                    .appendPathSegments("supplier", "v1", "stays", query.supplierStayId(), "price-check").build();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        HttpPost post = new HttpPost(uri);
        post.setEntity(new StringEntity(JSON.writeValueAsString(payload), ContentType.APPLICATION_JSON));
        Outcome<RecheckReply> outcome = execute("recheck", post, remainingNanos, (status, body) -> switch (status) {
            case 200 -> SupplierContract.recheck(bytes(body), query, selection);
            case 400 -> {
                byte[] raw = bytes(body);
                // A 400 that is not a conforming INVALID_SELECTION (e.g. INVALID_REQUEST) is a supplier failure.
                if (!new String(raw, StandardCharsets.UTF_8).contains("INVALID_SELECTION")) {
                    yield null;
                }
                yield SupplierContract.invalidSelection(raw, query, selection);
            }
            default -> null;
        });
        return switch (outcome.kind()) {
            case null -> outcome.value();
            default -> new RecheckReply.Failed(outcome.kind());
        };
    }

    private static byte[] bytes(ResponseBody body) {
        try {
            return body.bounded();
        } catch (IOException e) {
            throw new BodyReadFailure(e);
        }
    }

    private static final class BodyReadFailure extends RuntimeException {
        BodyReadFailure(IOException cause) {
            super(cause);
        }
    }

    /** kind == null means success with value; a null value from the reader means an unexpected HTTP status. */
    private record Outcome<T>(T value, FailureKind kind) {
    }

    private <T> Outcome<T> execute(String operation, HttpUriRequestBase request, LongSupplier remainingNanos,
            Reader<T> reader) {
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos.getAsLong());
        if (remainingMillis < 1) {
            // Below the smallest positive client limit: a 0ms timeout would mean "infinite", so nothing is sent.
            return new Outcome<>(null, FailureKind.BUDGET_EXHAUSTED);
        }
        // In-flight limit (PROJECT_PLAN 8): the exchange cannot outlive the stage, also when the caller stopped waiting.
        SupplierHttpClient.Budget budget = http.applyBudget(request, remainingMillis);
        ClassicHttpResponse response;
        try {
            response = http.client().executeOpen(null, request, null);
        } catch (IOException e) {
            if (cutByBudget(budget, e)) {
                return record(operation, "deadline_cut", new Outcome<>(null, FailureKind.BUDGET_EXHAUSTED));
            }
            return record(operation, classify(e), new Outcome<>(null, kind(e)));
        }
        // The classification is decided before cleanup; closing a cancelled exchange may throw and is ignored.
        Outcome<T> outcome;
        String result;
        try {
            T value = reader.read(response.getCode(), new ResponseBody(request, response.getEntity()));
            if (value == null) {
                // Status alone decides the failure; discard the connection instead of reading an unbounded body.
                request.cancel();
                outcome = new Outcome<>(null, FailureKind.HTTP_STATUS);
                result = "http_status";
            } else if (remainingNanos.getAsLong() <= 0) {
                // Valid answer, but too late to adopt: the supplier behaved, the request deadline did not.
                outcome = new Outcome<>(null, FailureKind.LATE_RESULT);
                result = "budget_exhausted";
            } else {
                outcome = new Outcome<>(value, null);
                result = value instanceof RecheckReply.InvalidSelection ? "invalid_selection" : "success";
            }
        } catch (SupplierContract.Violation e) {
            request.cancel();
            outcome = new Outcome<>(null, FailureKind.CONTRACT_VIOLATION);
            result = "contract_violation";
        } catch (BodyReadFailure e) {
            request.cancel();
            IOException cause = (IOException) e.getCause();
            if (cutByBudget(budget, cause)) {
                outcome = new Outcome<>(null, FailureKind.BUDGET_EXHAUSTED);
                result = "deadline_cut";
            } else {
                outcome = new Outcome<>(null, kind(cause));
                result = classify(cause);
            }
        } finally {
            try {
                response.close();
            } catch (IOException ignored) {
                // Already cancelled or fully consumed; nothing else to release.
            }
        }
        return record(operation, result, outcome);
    }

    private <T> Outcome<T> record(String operation, String result, Outcome<T> outcome) {
        Counter.builder("triprush.supplier.http.attempts")
                .description("Physical supplier HTTP attempts by operation and classified result")
                .tag("operation", operation)
                .tag("result", result)
                .register(registry)
                .increment();
        return outcome;
    }

    /**
     * The request deadline, not the supplier, ended the exchange: the limit that expired is one the remaining budget
     * had shortened (lease → pool timeout, response → read timeout). Counted as {@code deadline_cut}. The resilience
     * guard still records a slow-call sample when the exchange lasted past the slow-call threshold, so a slow supplier
     * cannot hide behind cut budgets (RESILIENCE_POLICY 허가 후 예산 소진).
     */
    private static boolean cutByBudget(SupplierHttpClient.Budget budget, IOException e) {
        return switch (kind(e)) {
            case POOL_TIMEOUT -> budget.leaseShortened();
            case TIMEOUT -> budget.responseShortened();
            default -> false;
        };
    }

    private static FailureKind kind(IOException e) {
        if (e instanceof ConnectionRequestTimeoutException) {
            return FailureKind.POOL_TIMEOUT;
        }
        if (e instanceof ConnectTimeoutException || e instanceof ConnectException
                || e instanceof org.apache.hc.client5.http.HttpHostConnectException) {
            return FailureKind.CONNECT;
        }
        if (e instanceof SocketTimeoutException) {
            return FailureKind.TIMEOUT;
        }
        return FailureKind.IO;
    }

    private static String classify(IOException e) {
        return switch (kind(e)) {
            case POOL_TIMEOUT -> "pool_timeout";
            case CONNECT -> "connect";
            case TIMEOUT -> "timeout";
            default -> "io";
        };
    }
}
