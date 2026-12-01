package com.platform1.discount.web;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** One consistent error shape (RFC 7807 problem details) for every failure. */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed");
        problem.setTitle("Invalid request");
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> Map.of("field", e.getField(), "message", String.valueOf(e.getDefaultMessage())))
                .toList();
        problem.setProperty("errors", errors);
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    /**
     * Spring MVC 6.1+ raises this instead of MethodArgumentNotValidException when a handler has constraints on
     * other parameters (e.g. the Idempotency-Key header), INCLUDING for @Valid body errors. Without this override the
     * {field, message} list promised by ADR 0003 was missing (review wf_7226a8fd-3fc).
     */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = new java.util.ArrayList<>();
        for (ParameterValidationResult r : ex.getParameterValidationResults()) {
            if (r instanceof ParameterErrors pe) {
                pe.getFieldErrors().forEach(fe -> errors.add(Map.of("field", fe.getField(),
                        "message", String.valueOf(fe.getDefaultMessage()))));
            } else {
                RequestHeader header = r.getMethodParameter().getParameterAnnotation(RequestHeader.class);
                String name = header != null && !header.value().isEmpty() ? header.value()
                        : String.valueOf(r.getMethodParameter().getParameterName());
                r.getResolvableErrors().forEach(e -> errors.add(Map.of("field", name,
                        "message", String.valueOf(e.getDefaultMessage()))));
            }
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed");
        problem.setTitle("Invalid request");
        problem.setProperty("errors", errors);
        return handleExceptionInternal(ex, problem, headers, HttpStatus.BAD_REQUEST, request);
    }

    /** Defence in depth: constraint violations raised outside MVC binding are still the caller's fault (400), not ours. */
    @ExceptionHandler(jakarta.validation.ConstraintViolationException.class)
    ProblemDetail handleConstraintViolation(jakarta.validation.ConstraintViolationException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed");
        problem.setTitle("Invalid request");
        problem.setProperty("errors", ex.getConstraintViolations().stream()
                .map(v -> Map.of("field", v.getPropertyPath().toString(), "message", v.getMessage()))
                .toList());
        return problem;
    }

    /** The legacy read path's dependency failed: a temporary condition, so 503 (retryable), not 500. */
    @ExceptionHandler(com.platform1.discount.legacy.LegacyLookupException.class)
    ProblemDetail handleLegacyLookup(com.platform1.discount.legacy.LegacyLookupException ex) {
        log.warn("Legacy read path unavailable: {}", ex.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "A dependency did not answer in time; retry later");
        problem.setTitle("Service unavailable");
        return problem;
    }

    /** NEW_ONLY reads ScyllaDB only, and it did not answer: temporary, so 503 (retryable), like the legacy path. */
    @ExceptionHandler(com.platform1.discount.dualwrite.NewStoreUnavailableException.class)
    ProblemDetail handleNewStoreUnavailable(com.platform1.discount.dualwrite.NewStoreUnavailableException ex) {
        log.warn("Entitlement store unavailable: {}", ex.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "A dependency did not answer in time; retry later");
        problem.setTitle("Service unavailable");
        return problem;
    }

    /** Never leak internals to callers; the correlation ID in the log is the way to find the cause. */
    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
        problem.setTitle("Internal error");
        return problem;
    }
}
