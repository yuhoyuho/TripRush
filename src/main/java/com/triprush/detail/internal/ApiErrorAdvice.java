package com.triprush.detail.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Stable error codes only; exception messages, supplier text and stack traces never reach the body (API_SPEC). */
@RestControllerAdvice(assignableTypes = StayController.class)
class ApiErrorAdvice {
    private static final Logger log = LoggerFactory.getLogger(ApiErrorAdvice.class);

    @ExceptionHandler(InvalidRequestException.class)
    ResponseEntity<ApiBodies.InvalidRequest> invalid(InvalidRequestException e) {
        return ResponseEntity.badRequest().body(new ApiBodies.InvalidRequest("INVALID_REQUEST", e.violations()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiBodies.Error> unexpected(Exception e) {
        log.error("unexpected_api_error type={}", e.getClass().getName(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(new ApiBodies.Error("INTERNAL_ERROR"));
    }
}
