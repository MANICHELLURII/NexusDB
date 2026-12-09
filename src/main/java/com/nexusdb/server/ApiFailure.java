package com.nexusdb.server;

import org.springframework.http.HttpStatus;

final class ApiFailure extends RuntimeException {
    final HttpStatus status;

    ApiFailure(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    static ApiFailure missing() {
        return new ApiFailure(HttpStatus.NOT_FOUND, "Resource not found");
    }

    static ApiFailure stale() {
        return new ApiFailure(HttpStatus.PRECONDITION_FAILED, "The object head has changed");
    }
}
