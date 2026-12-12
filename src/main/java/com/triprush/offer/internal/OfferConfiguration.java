package com.triprush.offer.internal;

import com.triprush.offer.internal.adapter.out.http.HttpSupplierOfferAdapter;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpClient;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpProfile;
import com.triprush.offer.internal.adapter.out.mapping.ResourceSupplierStayMappings;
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
    SupplierOfferPort supplierOfferPort(SupplierHttpClient http, MeterRegistry registry,
            @Value("${triprush.supplier.base-url}") URI baseUrl) {
        return new HttpSupplierOfferAdapter(http, baseUrl, registry);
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
