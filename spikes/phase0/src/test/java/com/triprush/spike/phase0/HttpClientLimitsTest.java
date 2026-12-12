package com.triprush.spike.phase0;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.InputStream;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** §14.2 http-client: target HTTP profile (pool 25ms, connect 50ms, response 425ms) on HttpClient 5 Classic. */
class HttpClientLimitsTest {
    static final RequestConfig TARGET = RequestConfig.custom()
            .setConnectionRequestTimeout(Timeout.ofMilliseconds(25))
            .setResponseTimeout(Timeout.ofMilliseconds(425))
            .setRedirectsEnabled(false)
            .build();
    static final int CAP = 256 * 1024;

    WireMockServer wiremock;
    PoolingHttpClientConnectionManager pool;
    CloseableHttpClient client;
    HttpComponentsClientHttpRequestFactory factory;
    RestClient rest;

    @BeforeEach
    void start() {
        wiremock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wiremock.start();
        wiremock.stubFor(get("/fast").willReturn(aResponse().withStatus(200).withBody("ok")));
        wiremock.stubFor(get("/delay1000").willReturn(aResponse().withStatus(200).withBody("late").withFixedDelay(1000)));
        wiremock.stubFor(get("/delay600").willReturn(aResponse().withStatus(200).withBody("late").withFixedDelay(600)));
        wiremock.stubFor(get("/delay300").willReturn(aResponse().withStatus(200).withBody("late").withFixedDelay(300)));
        wiremock.stubFor(get("/dribble-slow").willReturn(aResponse().withStatus(200).withBody("x".repeat(500))
                .withChunkedDribbleDelay(5, 3000)));
        wiremock.stubFor(get("/dribble-steady").willReturn(aResponse().withStatus(200).withBody("x".repeat(1000))
                .withChunkedDribbleDelay(10, 2000)));
        wiremock.stubFor(get("/huge").willReturn(aResponse().withStatus(200).withBody("x".repeat(600 * 1024))
                .withChunkedDribbleDelay(30, 3000)));
        wiremock.stubFor(get("/huge-plain").willReturn(aResponse().withStatus(200).withBody("x".repeat(600 * 1024))));
        wiremock.stubFor(get("/fail").willReturn(aResponse().withStatus(503).withBody("{\"code\":\"SUPPLIER_ERROR\"}")));
        wiremock.stubFor(get("/redirect").willReturn(aResponse().withStatus(302).withHeader("Location", "/fast")));
        pool = PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(1).setMaxConnPerRoute(1)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofMilliseconds(50))
                        .setSocketTimeout(Timeout.ofMilliseconds(425)).build())
                .build();
        // Compression off: WireMock (and any gzip server) would buffer a dribbled body, hiding read inactivity.
        client = HttpClients.custom().setConnectionManager(pool).setDefaultRequestConfig(TARGET)
                .disableAutomaticRetries().disableRedirectHandling().disableContentCompression().build();
        factory = new HttpComponentsClientHttpRequestFactory(client);
        rest = RestClient.builder().requestFactory(factory).baseUrl(wiremock.baseUrl()).build();
    }

    @AfterEach
    void stop() throws Exception {
        client.close();
        wiremock.stop();
    }

    private static long ms(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static String rootCause(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName();
    }

    @Test
    void poolLeaseTimesOutWhenSaturated() throws Exception {
        CompletableFuture<String> holder = CompletableFuture.supplyAsync(() -> {
            HttpClientContext context = HttpClientContext.create();
            context.setRequestConfig(RequestConfig.copy(TARGET).setResponseTimeout(Timeout.ofSeconds(3)).build());
            factory.setHttpContextFactory((m, u) -> context);
            return rest.get().uri("/delay1000").retrieve().body(String.class);
        });
        Thread.sleep(200);
        factory.setHttpContextFactory(null);
        long start = System.nanoTime();
        assertThatThrownBy(() -> rest.get().uri("/fast").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class)
                .satisfies(e -> assertThat(rootCause(e)).contains("ConnectionRequestTimeout"));
        long elapsed = ms(start);
        System.out.println("pool_lease_timeout_ms=" + elapsed);
        assertThat(elapsed).isBetween(20L, 300L);
        assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo("late");
        assertThat(pool.getTotalStats().getLeased()).isZero();
    }

    @Test
    void connectTimeoutIsBounded() {
        long start = System.nanoTime();
        assertThatThrownBy(() -> rest.get().uri("http://10.255.255.1:81/x").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class);
        long elapsed = ms(start);
        System.out.println("connect_failure_ms=" + elapsed);
        assertThat(elapsed).isLessThan(1_000L);
    }

    @Test
    void headerDelayHitsResponseTimeout() {
        long start = System.nanoTime();
        assertThatThrownBy(() -> rest.get().uri("/delay1000").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class)
                .satisfies(e -> assertThat(rootCause(e)).isEqualTo("SocketTimeoutException"));
        long elapsed = ms(start);
        System.out.println("header_delay_timeout_ms=" + elapsed);
        assertThat(elapsed).isBetween(400L, 900L);
    }

    @Test
    void responseTimeoutIsInactivityNotTotalBodyTime() {
        assertThatThrownBy(() -> rest.get().uri("/dribble-slow").retrieve().body(String.class))
                .satisfies(e -> assertThat(rootCause(e)).isEqualTo("SocketTimeoutException"));
        long start = System.nanoTime();
        assertThat(rest.get().uri("/dribble-steady").retrieve().body(String.class)).hasSize(1000);
        long elapsed = ms(start);
        System.out.println("steady_dribble_total_ms=" + elapsed);
        // Total body time exceeds the 425ms read timeout: adoption deadlines must be checked separately.
        assertThat(elapsed).isGreaterThan(1_500L);
    }

    @Test
    void connectionsAreReused() {
        PoolingHttpClientConnectionManager wide = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(5).setMaxConnPerRoute(5).build();
        try (CloseableHttpClient c = HttpClients.custom().setConnectionManager(wide).setDefaultRequestConfig(TARGET)
                .build()) {
            RestClient r = RestClient.builder().requestFactory(new HttpComponentsClientHttpRequestFactory(c))
                    .baseUrl(wiremock.baseUrl()).build();
            for (int i = 0; i < 3; i++) {
                assertThat(r.get().uri("/fast").retrieve().body(String.class)).isEqualTo("ok");
            }
            assertThat(wide.getTotalStats().getAvailable()).isEqualTo(1);
            assertThat(wide.getTotalStats().getLeased()).isZero();
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void bodyCapAbortsWithoutReadingRemainder() throws Exception {
        long start = System.nanoTime();
        long read = 0;
        boolean exceeded = false;
        HttpGet request = new HttpGet(URI.create(wiremock.baseUrl() + "/huge"));
        try (CloseableHttpResponse response = (CloseableHttpResponse) client.executeOpen(null, request, null)) {
            assertThat(response.getFirstHeader("Content-Length")).isNull();
            InputStream in = response.getEntity().getContent();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                read += n;
                if (read > CAP) {
                    exceeded = true;
                    // Closing the stream alone drains the remaining chunks to keep the connection reusable.
                    request.cancel();
                    break;
                }
            }
        } catch (java.io.IOException closedAfterCancel) {
            System.out.println("close_after_cancel=" + closedAfterCancel.getClass().getSimpleName());
        }
        long elapsed = ms(start);
        System.out.println("body_cap_read_bytes=" + read + " body_cap_elapsed_ms=" + elapsed);
        assertThat(exceeded).isTrue();
        assertThat(read).isLessThan(CAP + 64 * 1024);
        assertThat(elapsed).isLessThan(2_000L);
        assertThat(pool.getTotalStats().getLeased()).isZero();
        assertThat(pool.getTotalStats().getAvailable()).isZero();
    }

    @Test
    void decompressedBodyIsCappedWhenCompressionIsAccepted() throws Exception {
        PoolingHttpClientConnectionManager gzipPool = PoolingHttpClientConnectionManagerBuilder.create().build();
        long read = 0;
        try (CloseableHttpClient gzip = HttpClients.custom().setConnectionManager(gzipPool)
                .setDefaultRequestConfig(TARGET).build();
             CloseableHttpResponse response = (CloseableHttpResponse) gzip.executeOpen(null,
                     new HttpGet(URI.create(wiremock.baseUrl() + "/huge-plain")), null)) {
            InputStream in = response.getEntity().getContent();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                read += n;
                if (read > CAP) {
                    break;
                }
            }
        }
        System.out.println("gzip_decompressed_read_bytes=" + read);
        assertThat(read).isGreaterThan(CAP).isLessThan(CAP + 64 * 1024);
        assertThat(gzipPool.getTotalStats().getLeased()).isZero();
        gzipPool.close();
    }

    @Test
    void noAutomaticRetryOrRedirect() {
        assertThatThrownBy(() -> rest.get().uri("/fail").retrieve().body(String.class))
                .isInstanceOf(HttpServerErrorException.class);
        wiremock.verify(1, getRequestedFor(urlEqualTo("/fail")));
        assertThat(rest.get().uri("/redirect").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(302);
        wiremock.verify(0, getRequestedFor(urlEqualTo("/fast")));
    }

    @Test
    void perRequestConfigWinsOverClientDefault() {
        HttpClientContext longer = HttpClientContext.create();
        longer.setRequestConfig(RequestConfig.copy(TARGET).setResponseTimeout(Timeout.ofMilliseconds(1500)).build());
        factory.setHttpContextFactory((m, u) -> longer);
        assertThat(rest.get().uri("/delay1000").retrieve().body(String.class)).isEqualTo("late");

        HttpClientContext shorter = HttpClientContext.create();
        shorter.setRequestConfig(RequestConfig.copy(TARGET).setResponseTimeout(Timeout.ofMilliseconds(100)).build());
        factory.setHttpContextFactory((m, u) -> shorter);
        long start = System.nanoTime();
        assertThatThrownBy(() -> rest.get().uri("/delay300").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class);
        long elapsed = ms(start);
        System.out.println("per_request_short_timeout_ms=" + elapsed);
        assertThat(elapsed).isBetween(80L, 280L);
    }

    @Test
    void perRequestConfigReplacesDefaultsUnlessCopied() throws Exception {
        // A context RequestConfig built from scratch drops the 25ms lease timeout of the client default.
        CompletableFuture<String> holder = CompletableFuture.supplyAsync(() -> {
            HttpClientContext context = HttpClientContext.create();
            context.setRequestConfig(RequestConfig.copy(TARGET).setResponseTimeout(Timeout.ofSeconds(3)).build());
            factory.setHttpContextFactory((m, u) -> context);
            return rest.get().uri("/delay600").retrieve().body(String.class);
        });
        Thread.sleep(150);
        HttpClientContext partial = HttpClientContext.create();
        partial.setRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofSeconds(2)).build());
        factory.setHttpContextFactory((m, u) -> partial);
        long start = System.nanoTime();
        assertThat(rest.get().uri("/fast").retrieve().body(String.class)).isEqualTo("ok");
        long waited = ms(start);
        System.out.println("partial_config_lease_wait_ms=" + waited);
        assertThat(waited).isGreaterThan(200L);
        assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo("late");
    }
}
