package com.nexusdb.server;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiProblems {
    private static final Logger LOG = LoggerFactory.getLogger(ApiProblems.class);

    @ExceptionHandler(com.nexusdb.exception.StorageBusyException.class)
    ResponseEntity<ProblemDetail> busy(com.nexusdb.exception.StorageBusyException failure, HttpServletRequest request) {
        LOG.atInfo().addKeyValue("reason", failure.getMessage()).log("storage_backpressure");
        return api(new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "Transfer capacity exceeded"), request);
    }

    @ExceptionHandler(com.nexusdb.exception.StorageUnavailableException.class)
    ResponseEntity<ProblemDetail> storage(com.nexusdb.exception.StorageUnavailableException failure,
                                          HttpServletRequest request) {
        LOG.atWarn().addKeyValue("reason", failure.getMessage()).log("storage_unavailable");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, "Authoritative storage is temporarily unavailable", request));
    }

    @ExceptionHandler(ApiFailure.class)
    ResponseEntity<ProblemDetail> api(ApiFailure failure, HttpServletRequest request) {
        if (failure.status == HttpStatus.TOO_MANY_REQUESTS) {
            return ResponseEntity.status(failure.status).header("Retry-After", "1")
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem(failure.status, failure.getMessage(), request));
        }
        return response(failure.status, failure.getMessage(), request);
    }

    @ExceptionHandler({IllegalArgumentException.class, jakarta.validation.ConstraintViolationException.class})
    ResponseEntity<ProblemDetail> invalid(Exception failure, HttpServletRequest request) {
        return response(HttpStatus.BAD_REQUEST, "Invalid request parameters", request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> other(Exception failure, HttpServletRequest request) {
        if (failure instanceof ErrorResponse error) {
            var status = HttpStatus.resolve(error.getStatusCode().value());
            if (status != null && status.is4xxClientError()) {
                return ResponseEntity.status(status).headers(error.getHeaders())
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem(status, status == HttpStatus.NOT_FOUND ? "Resource not found" : "Invalid request", request));
            }
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql && "NX503".equals(sql.getSQLState())) {
                return storage(new com.nexusdb.exception.StorageUnavailableException("Replica publication blocked"), request);
            }
        }
        LOG.error("Request failed ({})", failure.getClass().getSimpleName());
        if (failure instanceof DataAccessResourceFailureException) {
            return response(HttpStatus.SERVICE_UNAVAILABLE, "Metadata storage unavailable", request);
        }
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "The operation could not be completed", request);
    }

    private static ResponseEntity<ProblemDetail> response(HttpStatus status, String detail, HttpServletRequest request) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem(status, detail, request));
    }

    static ProblemDetail problem(HttpStatus status, String detail, HttpServletRequest request) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setInstance(URI.create(request.getRequestURI()));
        return problem;
    }
}
