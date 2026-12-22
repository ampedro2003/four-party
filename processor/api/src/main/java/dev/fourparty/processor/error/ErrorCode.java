package dev.fourparty.processor.error;

import org.springframework.http.HttpStatus;

/**
 * Every error the API returns: the stable machine-readable {@code code} (clients branch on it), its HTTP
 * status and a short human title (conventions §5). Documented per operation in the spec.
 */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Validation failed"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request"),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "Authentication required"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),
    TOO_MANY_KEYS(HttpStatus.CONFLICT, "Too many active API keys"),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST, "Idempotency-Key header required"),
    IDEMPOTENCY_KEY_IN_PROGRESS(HttpStatus.CONFLICT, "A request with this Idempotency-Key is still running"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "Idempotency-Key reused for a different request"),
    SESSION_BUSY(HttpStatus.CONFLICT, "A payment for this session is already being authorized"),
    SESSION_COMPLETED(HttpStatus.CONFLICT, "This session has been paid"),
    SESSION_CLOSED(HttpStatus.CONFLICT, "This session takes no more attempts"),
    SESSION_EXPIRED(HttpStatus.CONFLICT, "This session has expired"),
    AUTHENTICATION_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "The cardholder must enter a code"),
    AUTHENTICATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "The cardholder's code was wrong"),
    INVALID_TRANSITION(HttpStatus.CONFLICT, "Not allowed in the current status"),
    CAPTURE_EXCEEDS_AUTHORIZATION(HttpStatus.UNPROCESSABLE_CONTENT, "More than the authorized amount"),
    REFUND_EXCEEDS_CAPTURE(HttpStatus.UNPROCESSABLE_CONTENT, "More than is left to refund"),
    PAYMENT_NOT_REFUNDABLE(HttpStatus.CONFLICT, "The payment can't be refunded"),
    TOO_MANY_WEBHOOK_ENDPOINTS(HttpStatus.CONFLICT, "Too many webhook endpoints"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type"),
    NETWORK_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The card network did not answer"),
    OVERLOADED(HttpStatus.SERVICE_UNAVAILABLE, "Too busy to take this request now"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    /** The RFC 9457 {@code type} URI, for example {@code https://problems.four-party.example/user-closed}. */
    public String typeUri() {
        return "https://problems.four-party.example/"
                + name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }
}
