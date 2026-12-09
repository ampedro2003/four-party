package dev.fourparty.neobank.error;

import org.springframework.http.HttpStatus;

/**
 * Every error the API returns: the stable machine-readable {@code code} (clients branch on it), its HTTP
 * status and a short human title (conventions §5). Documented per operation in the spec.
 */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Validation failed"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request"),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST, "Idempotency-Key header required"),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "Authentication required"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid email or password"),
    USER_BLOCKED(HttpStatus.UNAUTHORIZED, "User is blocked"),
    USER_CLOSED(HttpStatus.UNAUTHORIZED, "User is closed"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Forbidden"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
    USER_NOT_FOUND(HttpStatus.NOT_FOUND, "User not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),
    EMAIL_ALREADY_REGISTERED(HttpStatus.CONFLICT, "Email already registered"),
    USER_NOT_ACTIVE(HttpStatus.CONFLICT, "User status does not allow this"),
    ACCOUNT_NOT_ACTIVE(HttpStatus.CONFLICT, "Account status does not allow this"),
    BANK_ACCOUNT_ALREADY_LINKED(HttpStatus.CONFLICT, "Bank account already linked"),
    CARD_ALREADY_LINKED(HttpStatus.CONFLICT, "Card already linked"),
    CARD_CANCELLED(HttpStatus.CONFLICT, "Card cancelled"),
    OPERATIONS_IN_PROGRESS(HttpStatus.CONFLICT, "Money is still on its way"),
    ACCOUNT_ALREADY_OPEN(HttpStatus.CONFLICT, "Account already open"),
    QUOTE_EXPIRED(HttpStatus.CONFLICT, "Quote expired"),
    QUOTE_ALREADY_USED(HttpStatus.CONFLICT, "Quote already used"),
    INVALID_TRANSITION(HttpStatus.CONFLICT, "Not possible in the dispute's state"),
    NETWORK_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The card network did not answer"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type"),
    BALANCE_NOT_ZERO(HttpStatus.UNPROCESSABLE_CONTENT, "Balance is not zero"),
    AMOUNT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_CONTENT, "Amount out of range"),
    CURRENCY_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT, "Currency does not match the account"),
    CURRENCY_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT, "Currency not supported"),
    INSUFFICIENT_FUNDS(HttpStatus.UNPROCESSABLE_CONTENT, "Insufficient funds"),
    INSUFFICIENT_HOLDINGS(HttpStatus.UNPROCESSABLE_CONTENT, "Insufficient holdings"),
    HOLDINGS_NOT_EMPTY(HttpStatus.UNPROCESSABLE_CONTENT, "Holdings are not empty"),
    ASSET_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT, "Asset not supported"),
    IBAN_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid IBAN"),
    IBAN_IS_CAIS(HttpStatus.UNPROCESSABLE_CONTENT, "IBAN belongs to Cais"),
    TOO_MANY_BANK_ACCOUNTS(HttpStatus.UNPROCESSABLE_CONTENT, "Too many bank accounts"),
    TOO_MANY_FUNDING_CARDS(HttpStatus.UNPROCESSABLE_CONTENT, "Too many cards"),
    TOO_MANY_CARDS(HttpStatus.UNPROCESSABLE_CONTENT, "Too many cards issued"),
    LIMIT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_CONTENT, "Limit out of range"),
    CARD_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "Card not valid"),
    CARD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "Card expired"),
    CARD_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT, "Card not supported"),
    CANNOT_TRANSFER_TO_SELF(HttpStatus.UNPROCESSABLE_CONTENT, "Cannot transfer to yourself"),
    NOT_DISPUTABLE(HttpStatus.UNPROCESSABLE_CONTENT, "This payment can't be disputed"),
    DISPUTE_EXCEEDS_PAYMENT(HttpStatus.UNPROCESSABLE_CONTENT, "More than is left of the payment"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "Idempotency-Key reused for a different request"),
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
