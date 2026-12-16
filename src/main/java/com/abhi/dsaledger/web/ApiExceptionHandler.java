package com.abhi.dsaledger.web;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import com.abhi.dsaledger.auth.LoginLockedException;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * The one place errors from controllers become HTTP responses: every one is an RFC 9457 problem detail with
 * the request ID, and nothing internal (stack traces, SQL, class names) reaches the client.
 *
 * <p>{@link ResponseEntityExceptionHandler} already maps Spring MVC's own exceptions (malformed JSON, wrong
 * method, unsupported media type, missing or mistyped parameters, unknown paths) to the right status; this
 * class adds the request ID to all of them and handles the application's and Spring Security's exceptions,
 * with a catch-all that logs the cause and answers a bare 500. Errors raised in the security filter chain,
 * before a controller runs, are written by {@link ProblemSecurityHandlers} in the same format.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ProblemDetail handle(ApiException e) {
        return problem(e.status(), e.getMessage());
    }

    /** Unknown user and wrong password get the same answer, so usernames cannot be probed through login. */
    @ExceptionHandler(AuthenticationException.class)
    ProblemDetail handle(AuthenticationException e) {
        String detail = e instanceof BadCredentialsException ? "invalid username or password" : "authentication failed";
        return problem(HttpStatus.UNAUTHORIZED, detail);
    }

    /** Same answer whether or not the account exists; the password was not checked. */
    @ExceptionHandler(LoginLockedException.class)
    ResponseEntity<ProblemDetail> handle(LoginLockedException e) {
        ProblemDetail pd = problem(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
        pd.setTitle("Too Many Requests");
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds())).body(pd);
    }

    @ExceptionHandler(FieldErrorsException.class)
    ProblemDetail handle(FieldErrorsException e) {
        ProblemDetail pd = problem(HttpStatus.BAD_REQUEST, e.getMessage());
        pd.setTitle("Validation failed");
        pd.setProperty("errors", e.errors());
        return pd;
    }

    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail handle(AccessDeniedException e) {
        return problem(HttpStatus.FORBIDDEN, "not allowed");
    }

    /** A unique or foreign-key constraint fired: usually a race between two requests creating the same thing. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail handle(DataIntegrityViolationException e) {
        log.info("Constraint violation: {}", e.getMostSpecificCause().getMessage());
        return problem(HttpStatus.CONFLICT, "the request conflicts with existing data");
    }

    /**
     * The database is saturated or down: no pooled connection came free within {@code DB_CONNECTION_TIMEOUT}, or a
     * statement ran past {@code DB_STATEMENT_TIMEOUT}. 503 with Retry-After tells the client to try again, where a
     * 500 would read as a bug.
     */
    @ExceptionHandler({CannotCreateTransactionException.class, CannotGetJdbcConnectionException.class,
        QueryTimeoutException.class})
    ResponseEntity<ProblemDetail> handleDatabaseBusy(Exception e) {
        log.warn("Database unavailable: {}", e.getMessage());
        ProblemDetail pd = problem(HttpStatus.SERVICE_UNAVAILABLE, "the database is busy; try again shortly");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "5").body(pd);
    }

    /** Violations on path variables and query parameters (method validation). */
    @ExceptionHandler(ConstraintViolationException.class)
    ProblemDetail handle(ConstraintViolationException e) {
        List<Map<String, String>> errors = e.getConstraintViolations().stream()
            .map(v -> Map.of("field", v.getPropertyPath().toString(), "message", v.getMessage()))
            .sorted(Comparator.comparing((Map<String, String> m) -> m.get("field")))
            .toList();
        ProblemDetail pd = problem(HttpStatus.BAD_REQUEST, "request parameters are invalid");
        pd.setProperty("errors", errors);
        return pd;
    }

    /** Anything unexpected: logged with its stack trace and request ID, answered without details. */
    @ExceptionHandler(Exception.class)
    ProblemDetail handle(Exception e) {
        log.error("Unhandled error", e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal error; quote the requestId when reporting it");
    }

    /** Body validation: one entry per broken rule, so a client can show each next to its field. */
    @Override
    protected @Nullable ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        List<Map<String, String>> errors = e.getBindingResult().getFieldErrors().stream()
            .map(ApiExceptionHandler::error)
            .sorted(Comparator.comparing((Map<String, String> m) -> m.get("field")).thenComparing(m -> m.get("message")))
            .toList();
        ProblemDetail pd = problem(HttpStatus.BAD_REQUEST, String.join("; ",
            errors.stream().map(m -> m.get("field") + " " + m.get("message")).toList()));
        pd.setTitle("Validation failed");
        pd.setProperty("errors", errors);
        return handleExceptionInternal(e, pd, headers, HttpStatus.BAD_REQUEST, request);
    }

    /**
     * Validation of a list body or a parameter (the problem import), which Spring reports apart from a single
     * body object: the same format, with the field prefixed by its list index, such as {@code [0].url}.
     */
    @Override
    protected @Nullable ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException e,
                                                                            HttpHeaders headers,
                                                                            HttpStatusCode status,
                                                                            WebRequest request) {
        List<Map<String, String>> errors = new ArrayList<>();
        for (ParameterValidationResult r : e.getParameterValidationResults()) {
            String prefix = r.getContainerIndex() != null ? "[" + r.getContainerIndex() + "]"
                : r.getMethodParameter().getParameterName() == null ? "" : r.getMethodParameter().getParameterName();
            for (MessageSourceResolvable err : r.getResolvableErrors()) {
                String field = err instanceof FieldError f
                    ? (prefix.isEmpty() ? f.getField() : prefix + "." + f.getField()) : prefix;
                errors.add(Map.of("field", field, "message", String.valueOf(err.getDefaultMessage())));
            }
        }
        if (errors.isEmpty()) {
            return super.handleHandlerMethodValidationException(e, headers, status, request);
        }
        errors.sort(Comparator.comparing((Map<String, String> m) -> m.get("field")).thenComparing(m -> m.get("message")));
        ProblemDetail pd = problem(HttpStatus.BAD_REQUEST, String.join("; ",
            errors.stream().map(m -> m.get("field") + " " + m.get("message")).toList()));
        pd.setTitle("Validation failed");
        pd.setProperty("errors", errors);
        return handleExceptionInternal(e, pd, headers, HttpStatus.BAD_REQUEST, request);
    }

    /** A chunked body that ran past {@link RequestSizeFilter}'s limit while Jackson was reading it: 413, not 400. */
    @Override
    protected @Nullable ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException e,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RequestSizeFilter.TooLargeException tooLarge) {
                ProblemDetail pd = problem(HttpStatus.PAYLOAD_TOO_LARGE, tooLarge.getMessage());
                return handleExceptionInternal(e, pd, headers, HttpStatus.PAYLOAD_TOO_LARGE, request);
            }
        }
        return super.handleHttpMessageNotReadable(e, headers, status, request);
    }

    /** Every response this class builds, including Spring MVC's defaults, gets the request ID. */
    @Override
    protected @Nullable ResponseEntity<Object> handleExceptionInternal(Exception e, @Nullable Object body,
                                                             HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(e, body, headers, status, request);
        if (response != null && response.getBody() instanceof ProblemDetail pd
            && (pd.getProperties() == null || !pd.getProperties().containsKey("requestId"))) {
            pd.setProperty("requestId", MDC.get("requestId"));
        }
        return response;
    }

    private static Map<String, String> error(FieldError f) {
        return Map.of("field", f.getField(), "message", String.valueOf(f.getDefaultMessage()));
    }

    static ProblemDetail problem(HttpStatus status, @Nullable String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setProperty("requestId", MDC.get("requestId"));
        return pd;
    }
}
