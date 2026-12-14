package com.triprush.offer.internal.adapter.out.http;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.Closeable;
import java.io.IOException;
import java.util.function.ToDoubleFunction;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.pool.PoolStats;
import org.apache.hc.core5.util.Timeout;

/**
 * Shared pooled HttpClient 5 Classic for the supplier (ADR-0002): no automatic retry, no redirects, no compression
 * request. Pool state is bound directly because Actuator does not expose it (ADR-0005).
 */
public final class SupplierHttpClient implements Closeable {
    private final PoolingHttpClientConnectionManager pool;
    private final CloseableHttpClient client;
    private final RequestConfig defaults;

    private SupplierHttpClient(PoolingHttpClientConnectionManager pool, CloseableHttpClient client,
            RequestConfig defaults) {
        this.pool = pool;
        this.client = client;
        this.defaults = defaults;
    }

    public static SupplierHttpClient create(SupplierHttpProfile profile, MeterRegistry registry) {
        PoolingHttpClientConnectionManager pool = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(profile.maxTotal())
                .setMaxConnPerRoute(profile.maxPerRoute())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(profile.connectMillis()))
                        .setSocketTimeout(Timeout.ofMilliseconds(profile.responseMillis()))
                        .build())
                .build();
        RequestConfig defaults = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(profile.leaseMillis()))
                .setResponseTimeout(Timeout.ofMilliseconds(profile.responseMillis()))
                .build();
        CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(pool)
                .setDefaultRequestConfig(defaults)
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableContentCompression()
                .build();
        SupplierHttpClient http = new SupplierHttpClient(pool, client, defaults);
        gauge(registry, http, "leased", PoolStats::getLeased);
        gauge(registry, http, "available", PoolStats::getAvailable);
        gauge(registry, http, "pending", PoolStats::getPending);
        gauge(registry, http, "max", PoolStats::getMax);
        return http;
    }

    private static void gauge(MeterRegistry registry, SupplierHttpClient http, String state, ToDoubleFunction<PoolStats> value) {
        Gauge.builder("triprush.supplier.http.pool", http, h -> value.applyAsDouble(h.poolStats()))
                .tag("state", state)
                .description("Supplier HttpClient connection pool state")
                .register(registry);
    }

    /** Which configured limits the remaining budget shortened for one exchange. */
    record Budget(boolean leaseShortened, boolean responseShortened) {
        static final Budget NONE = new Budget(false, false);
    }

    /**
     * Per-request limits (RESILIENCE_POLICY 요청별 제한, PROJECT_PLAN 6.1): lease and response timeouts become
     * min(configured, remaining budget). The config is copied from the defaults, so a limit that is not shortened keeps
     * its configured value; the shared pool settings are never changed. The connect timeout is pool-level and stays as
     * configured. {@code remainingMillis} must be ≥ 1, because a zero timeout means "infinite" to HttpClient.
     */
    Budget applyBudget(HttpUriRequestBase request, long remainingMillis) {
        if (remainingMillis < 1) {
            throw new IllegalArgumentException("remainingMillis must be positive");
        }
        long lease = defaults.getConnectionRequestTimeout().toMilliseconds();
        long response = defaults.getResponseTimeout().toMilliseconds();
        Budget budget = new Budget(remainingMillis < lease, remainingMillis < response);
        if (budget.equals(Budget.NONE)) {
            return budget;
        }
        request.setConfig(RequestConfig.copy(defaults)
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(Math.min(lease, remainingMillis)))
                .setResponseTimeout(Timeout.ofMilliseconds(Math.min(response, remainingMillis)))
                .build());
        return budget;
    }

    CloseableHttpClient client() {
        return client;
    }

    public PoolStats poolStats() {
        return pool.getTotalStats();
    }

    @Override
    public void close() throws IOException {
        client.close();
        pool.close();
    }
}
