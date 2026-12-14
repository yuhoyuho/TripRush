package com.triprush.detail.internal;

import com.triprush.catalog.StayCatalog;
import com.triprush.offer.OfferQuery;
import com.triprush.offer.PriceCheck;
import com.triprush.review.ReviewSummaryQuery;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration(proxyBeanMethods = false)
class DetailConfiguration {

    /** Monotonic clock for elapsed time; never the wall clock (PROJECT_PLAN 6.1). */
    @Bean
    LongSupplier detailNanoClock() {
        return System::nanoTime;
    }

    @Bean
    DeadlineProfile deadlineProfile(@Value("${triprush.deadline.detail.overall}") Duration detailOverall,
            @Value("${triprush.deadline.price-check.overall}") Duration priceCheckOverall,
            @Value("${triprush.deadline.stay}") Duration stay, @Value("${triprush.deadline.review}") Duration review,
            @Value("${triprush.deadline.supplier}") Duration supplier, @Value("${triprush.deadline.reserve}") Duration reserve) {
        return new DeadlineProfile(detailOverall, priceCheckOverall, stay, review, supplier, reserve);
    }

    /**
     * Comparison group 5 (PROJECT_PLAN 8, 9.3): bounded executors per optional area. Present only when
     * {@code triprush.detail.execution=parallel}; otherwise the optional areas run sequentially (groups 1-4).
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "triprush.detail.execution", havingValue = "parallel")
    ParallelLookups parallelLookups(LongSupplier detailNanoClock, MeterRegistry registry,
            @Value("${triprush.detail.executor.review.threads}") int reviewThreads,
            @Value("${triprush.detail.executor.review.queue}") int reviewQueue,
            @Value("${triprush.detail.executor.supplier.threads}") int supplierThreads,
            @Value("${triprush.detail.executor.supplier.queue}") int supplierQueue) {
        return new ParallelLookups(new ParallelLookups.Limits(reviewThreads, reviewQueue, supplierThreads, supplierQueue),
                detailNanoClock, registry);
    }

    @Bean
    StayDetailService stayDetailService(StayCatalog catalog, ReviewSummaryQuery reviews, OfferQuery offers,
            PriceCheck priceCheck, Clock clock, LongSupplier detailNanoClock, DeadlineProfile profile,
            ObjectProvider<ParallelLookups> parallel,
            @Value("${triprush.experiment.review-delay:0ms}") Duration reviewDelay) {
        return new StayDetailService(catalog, ExperimentReviewDelay.wrap(reviews, reviewDelay), offers, priceCheck,
                clock, detailNanoClock, profile, parallel.getIfAvailable());
    }

    @Bean
    FilterRegistrationBean<RequestEntryFilter> requestEntryFilter(LongSupplier detailNanoClock) {
        FilterRegistrationBean<RequestEntryFilter> registration = new FilterRegistrationBean<>(new RequestEntryFilter(detailNanoClock));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/stays/*");
        return registration;
    }
}
