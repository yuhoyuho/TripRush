package com.triprush.detail.internal;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Records the application entry time before body parsing and validation (PROJECT_PLAN 6.1 RequestDeadline 기준점) and
 * a generated request ID in the MDC for log correlation (never a metric tag). Parallel lookups copy the MDC into their
 * tasks explicitly (PROJECT_PLAN 8); the entry is removed when the request leaves the filter.
 */
final class RequestEntryFilter extends OncePerRequestFilter {
    static final String REQUEST_ID = "requestId";
    static final String ATTRIBUTE = RequestEntryFilter.class.getName() + ".entryNanos";
    private final LongSupplier nanoClock;

    RequestEntryFilter(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        request.setAttribute(ATTRIBUTE, nanoClock.getAsLong());
        MDC.put(REQUEST_ID, UUID.randomUUID().toString());
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(REQUEST_ID);
        }
    }

    static long entryNanos(HttpServletRequest request, LongSupplier fallback) {
        Object value = request.getAttribute(ATTRIBUTE);
        return value instanceof Long nanos ? nanos : fallback.getAsLong();
    }
}
