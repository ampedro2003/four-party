package dev.fourparty.processor.error;

import java.util.List;

/**
 * A business-rule failure the client should see, thrown from services and turned into a Problem Details
 * response by {@link ApiExceptionHandler}. Throwing it inside a transaction rolls the transaction back.
 */
public class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode code;
    private final String detail;
    private final transient List<Problem.FieldError> fieldErrors;

    public ApiException(ErrorCode code, String detail) {
        this(code, detail, List.of());
    }

    public ApiException(ErrorCode code, String detail, List<Problem.FieldError> fieldErrors) {
        super(code + ": " + detail);
        this.code = code;
        this.detail = detail;
        this.fieldErrors = List.copyOf(fieldErrors);
    }

    public ErrorCode code() {
        return code;
    }

    public String detail() {
        return detail;
    }

    public List<Problem.FieldError> fieldErrors() {
        return fieldErrors;
    }
}
