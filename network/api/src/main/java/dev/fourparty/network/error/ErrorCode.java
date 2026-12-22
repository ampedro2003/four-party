package dev.fourparty.network.error;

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
    NO_ROUTE(HttpStatus.NOT_FOUND, "No issuer for this card number"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),
    ROLE_CHANGE(HttpStatus.CONFLICT, "A member's role can't change"),
    NOT_AN_ISSUER(HttpStatus.CONFLICT, "Member is not an issuer"),
    NOT_AN_ACQUIRER(HttpStatus.CONFLICT, "Member is not an acquirer"),
    BIN_TAKEN(HttpStatus.CONFLICT, "BIN belongs to another issuer"),
    BIN_OVERLAPS(HttpStatus.CONFLICT, "BIN overlaps another"),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST, "Idempotency-Key required"),
    BATCH_ID_REUSED(HttpStatus.UNPROCESSABLE_ENTITY, "Batch id reused with different records"),
    DISPUTE_ID_REUSED(HttpStatus.UNPROCESSABLE_ENTITY, "Dispute id reused with a different request"),
    NOT_CLEARED(HttpStatus.UNPROCESSABLE_ENTITY, "No cleared sale to dispute"),
    DISPUTE_EXCEEDS_CLEARED(HttpStatus.UNPROCESSABLE_ENTITY, "More than is left to dispute"),
    DISPUTES_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_ENTITY, "The acquirer doesn't take disputes yet"),
    INVALID_TRANSITION(HttpStatus.CONFLICT, "Not possible in the dispute's state"),
    TOKEN_REQUEST_REUSED(HttpStatus.UNPROCESSABLE_ENTITY, "Token request id reused with another card"),
    CARD_EXPIRED(HttpStatus.UNPROCESSABLE_ENTITY, "Card expired"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type"),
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
