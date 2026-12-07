package dev.fourparty.processor.error;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * An RFC 9457 Problem Details body plus our stable {@code code} (conventions §5), matching
 * {@code Problem} in contracts/common/v1/common.yaml. Absent fields are omitted, not sent as null.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record Problem(
        String type, String title, int status, String detail, String instance, String code, List<FieldError> errors) {

    public static final String MEDIA_TYPE = "application/problem+json";

    public static Problem of(ErrorCode code, String detail, String instance, List<FieldError> errors) {
        return new Problem(code.typeUri(), code.title(), code.status().value(), detail, instance, code.name(), errors);
    }

    /** One invalid field, for example {@code {"field": "email", "message": "must be a well-formed email"}}. */
    public record FieldError(String field, String message) {}
}
