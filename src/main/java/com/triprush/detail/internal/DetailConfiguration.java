package com.triprush.detail.internal;

import com.triprush.catalog.StayCatalog;
import com.triprush.offer.OfferQuery;
import com.triprush.offer.PriceCheck;
import com.triprush.review.ReviewSummaryQuery;
import java.time.Clock;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Value;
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

    @Bean
    StayDetailService stayDetailService(StayCatalog catalog, ReviewSummaryQuery reviews, OfferQuery offers,
            PriceCheck priceCheck, Clock clock, LongSupplier detailNanoClock, DeadlineProfile profile) {
        return new StayDetailService(catalog, reviews, offers, priceCheck, clock, detailNanoClock, profile);
    }

    @Bean
    FilterRegistrationBean<RequestEntryFilter> requestEntryFilter(LongSupplier detailNanoClock) {
        FilterRegistrationBean<RequestEntryFilter> registration = new FilterRegistrationBean<>(new RequestEntryFilter(detailNanoClock));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/stays/*");
        return registration;
    }
}
