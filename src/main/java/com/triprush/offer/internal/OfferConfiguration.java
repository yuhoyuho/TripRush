package com.triprush.offer.internal;

import com.triprush.offer.internal.adapter.out.http.HttpSupplierOfferAdapter;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpClient;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpProfile;
import com.triprush.offer.internal.adapter.out.mapping.ResourceSupplierStayMappings;
import com.triprush.offer.internal.adapter.out.resilience.ResilientSupplierOfferPort;
import com.triprush.offer.internal.adapter.out.resilience.SupplierResilienceProfile;
import com.triprush.offer.internal.application.OfferService;
import com.triprush.offer.internal.application.SupplierOfferPort;
import com.triprush.offer.internal.application.SupplierStayMappings;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;

/** Wires the offer hexagon: mapping and HTTP adapters behind the application service. */
@Configuration(proxyBeanMethods = false)
class OfferConfiguration {

    @Bean(destroyMethod = "close")
    SupplierHttpClient supplierHttpClient(MeterRegistry registry,
            @Value("${triprush.supplier.http.lease-timeout}") Duration lease,
            @Value("${triprush.supplier.http.connect-timeout}") Duration connect,
            @Value("${triprush.supplier.http.response-timeout}") Duration response,
            @Value("${triprush.supplier.http.max-total}") int maxTotal,
            @Value("${triprush.supplier.http.max-per-route}") int maxPerRoute) {
        return SupplierHttpClient.create(new SupplierHttpProfile(lease.toMillis(), connect.toMillis(), response.toMillis(),
                maxTotal, maxPerRoute), registry);
    }

    @Bean
    SupplierResilienceProfile supplierResilienceProfile(
            @Value("${triprush.supplier.circuit-breaker.enabled:false}") boolean breakerEnabled,
            @Value("${triprush.supplier.circuit-breaker.sliding-window-size:20}") int window,
            @Value("${triprush.supplier.circuit-breaker.minimum-number-of-calls:10}") int minimumCalls,
            @Value("${triprush.supplier.circuit-breaker.failure-rate-threshold:50}") float failureRate,
            @Value("${triprush.supplier.circuit-breaker.slow-call-duration-threshold:400ms}") Duration slowCall,
            @Value("${triprush.supplier.circuit-breaker.slow-call-rate-threshold:50}") float slowRate,
            @Value("${triprush.supplier.circuit-breaker.wait-duration-in-open-state:10s}") Duration waitOpen,
            @Value("${triprush.supplier.circuit-breaker.permitted-calls-in-half-open-state:3}") int halfOpenCalls,
            @Value("${triprush.supplier.bulkhead.enabled:false}") boolean bulkheadEnabled,
            @Value("${triprush.supplier.bulkhead.max-concurrent-calls:12}") int maxConcurrent) {
        return new SupplierResilienceProfile(breakerEnabled, window, minimumCalls, failureRate, slowCall, slowRate,
                waitOpen, halfOpenCalls, bulkheadEnabled, maxConcurrent);
    }

    /** HTTP adapter, wrapped by the bulkhead/circuit guard when the profile enables either (ADR-0004). */
    @Bean
    SupplierOfferPort supplierOfferPort(SupplierHttpClient http, MeterRegistry registry, Clock clock,
            SupplierResilienceProfile resilience, @Value("${triprush.supplier.base-url}") URI baseUrl) {
        return ResilientSupplierOfferPort.wrap(new HttpSupplierOfferAdapter(http, baseUrl, registry), resilience, clock,
                registry);
    }

    @Bean
    SupplierStayMappings supplierStayMappings(@Value("${triprush.supplier.mapping-location}") Resource location)
            throws IOException {
        return ResourceSupplierStayMappings.load(location);
    }

    @Bean
    OfferService offerService(SupplierStayMappings mappings, SupplierOfferPort port, Clock clock,
            @Value("${triprush.supplier.minimum-start:1ms}") Duration minimumStart) {
        return new OfferService(mappings, port, clock, minimumStart.toNanos());
    }
}
