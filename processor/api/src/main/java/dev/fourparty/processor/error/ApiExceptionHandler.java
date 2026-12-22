package dev.fourparty.processor.error;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Turns exceptions from controllers into Problem Details (conventions §5). Each handler is explicit, so
 * the mapping from "what went wrong" to "status and code" is visible in one file.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** What an overloaded answer tells the client. */
    public static final String OVERLOADED_DETAIL =
            "The processor is too busy. Try again shortly with the same Idempotency-Key.";

    private final ProblemWriter problems;

    public ApiExceptionHandler(ProblemWriter problems) {
        this.problems = problems;
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Problem> apiException(ApiException e, HttpServletRequest request) {
        ResponseEntity<Problem> entity = problems.entity(e.code(), e.detail(), request, e.fieldErrors());
        if (e.code() == ErrorCode.IDEMPOTENCY_KEY_IN_PROGRESS) {
            // Conventions §6: tell the client when to try again.
            return ResponseEntity.status(entity.getStatusCode())
                    .headers(entity.getHeaders())
                    .header("Retry-After", "1")
                    .body(entity.getBody());
        }
        return entity;
    }

    /** Bean Validation failures on a request body (@Valid): one entry per invalid field. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Problem> invalidBody(MethodArgumentNotValidException e, HttpServletRequest request) {
        List<Problem.FieldError> errors = e.getBindingResult().getFieldErrors().stream()
                .map(error -> new Problem.FieldError(error.getField(), String.valueOf(error.getDefaultMessage())))
                .sorted((a, b) -> a.field().compareTo(b.field()))
                .toList();
        return problems.entity(ErrorCode.VALIDATION_FAILED, "The request has invalid fields.", request, errors);
    }

    /** Bean Validation on path or query parameters (@Pattern on a @PathVariable, for example). */
    @ExceptionHandler(org.springframework.web.method.annotation.HandlerMethodValidationException.class)
    ResponseEntity<Problem> invalidParameter(
            org.springframework.web.method.annotation.HandlerMethodValidationException e, HttpServletRequest request) {
        List<Problem.FieldError> errors = e.getParameterValidationResults().stream()
                .map(result -> new Problem.FieldError(
                        String.valueOf(result.getMethodParameter().getParameterName()), "is not valid"))
                .toList();
        return problems.entity(ErrorCode.VALIDATION_FAILED, "The request has invalid fields.", request, errors);
    }

    /** Not JSON, wrong JSON types, or an unparseable date. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Problem> unreadableBody(HttpMessageNotReadableException e, HttpServletRequest request) {
        return problems.entity(
                ErrorCode.MALFORMED_REQUEST,
                "The request body is missing or is not valid JSON for this operation.",
                request,
                List.of());
    }

    /** A query or path parameter of the wrong type, for example {@code ?limit=abc}. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Problem> wrongParameterType(MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        return problems.entity(
                ErrorCode.VALIDATION_FAILED,
                "The request has invalid fields.",
                request,
                List.of(new Problem.FieldError(e.getName(), "has the wrong type")));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Problem> noSuchPath(NoResourceFoundException e, HttpServletRequest request) {
        return problems.entity(ErrorCode.NOT_FOUND, "No such resource.", request, List.of());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Problem> wrongMethod(HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        return problems.entity(ErrorCode.METHOD_NOT_ALLOWED, e.getMessage(), request, List.of());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Problem> wrongMediaType(HttpMediaTypeNotSupportedException e, HttpServletRequest request) {
        return problems.entity(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "Send application/json.", request, List.of());
    }

    /**
     * No database connection within the pool's timeout (1 s): the processor is overloaded (ADR 0044).
     * Answering at once lets the client back off, instead of every request waiting its turn in a queue
     * that only grows. Nothing is logged per request: under overload that would be thousands of lines;
     * the 503s show in the request metrics.
     */
    @ExceptionHandler({CannotGetJdbcConnectionException.class, CannotCreateTransactionException.class})
    ResponseEntity<Problem> overloaded(RuntimeException e, HttpServletRequest request) {
        ResponseEntity<Problem> entity = problems.entity(ErrorCode.OVERLOADED, OVERLOADED_DETAIL, request, List.of());
        return ResponseEntity.status(entity.getStatusCode())
                .headers(entity.getHeaders())
                .header("Retry-After", "1")
                .body(entity.getBody());
    }

    /** Anything unexpected is our fault: log it with the request id, tell the client nothing internal. */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Problem> unexpected(Exception e, HttpServletRequest request) {
        log.error("Unhandled error on {} {}", request.getMethod(), request.getRequestURI(), e);
        return problems.entity(ErrorCode.INTERNAL_ERROR, "Something went wrong on our side.", request, List.of());
    }
}
