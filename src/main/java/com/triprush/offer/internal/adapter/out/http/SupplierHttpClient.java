package com.triprush.offer.internal.adapter.out.http;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.Closeable;
import java.io.IOException;
import java.util.function.ToDoubleFunction;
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

    private SupplierHttpClient(PoolingHttpClientConnectionManager pool, CloseableHttpClient client) {
        this.pool = pool;
        this.client = client;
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
        SupplierHttpClient http = new SupplierHttpClient(pool, client);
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
