package dev.fourparty.processor.error;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds Problem Details responses. Used by {@link ApiExceptionHandler} (errors inside controllers) and
 * by the security filters, which run before Spring MVC and must write the response themselves. One
 * place, so every error the API returns has the same shape and media type.
 */
@Component
public class ProblemWriter {

    private final JsonMapper json;

    public ProblemWriter(JsonMapper json) {
        this.json = json;
    }

    public ResponseEntity<Problem> entity(
            ErrorCode code, String detail, HttpServletRequest request, List<Problem.FieldError> errors) {
        return ResponseEntity.status(code.status())
                .header("Content-Type", Problem.MEDIA_TYPE)
                .body(Problem.of(code, detail, request.getRequestURI(), errors));
    }

    /** Writes a problem straight to the servlet response (for filters, which have no controller). */
    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String detail)
            throws IOException {
        response.setStatus(code.status().value());
        response.setContentType(Problem.MEDIA_TYPE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter()
                .write(json.writeValueAsString(Problem.of(code, detail, request.getRequestURI(), List.of())));
    }
}
