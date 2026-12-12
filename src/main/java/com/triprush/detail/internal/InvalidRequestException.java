package com.triprush.detail.internal;

import java.util.List;

/** 400 INVALID_REQUEST with ordered violations. No stack trace: it is a normal control-flow outcome. */
final class InvalidRequestException extends RuntimeException {
    private final List<Violation> violations;

    InvalidRequestException(List<Violation> violations) {
        super("invalid request", null, false, false);
        this.violations = List.copyOf(violations);
    }

    List<Violation> violations() {
        return violations;
    }
}
