package dev.fourparty.neobank.idempotency;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * The response of an idempotent operation: either just produced, or replayed from the stored copy.
 * The body is the stored JSON. A replay has the same content as the original, but not necessarily the
 * same bytes: Postgres's {@code jsonb} normalises key order and whitespace. Clients compare JSON values,
 * never bytes.
 */
public record IdempotentResponse(int status, String jsonBody, boolean replayed) {

    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    public ResponseEntity<String> toResponseEntity() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (replayed) {
            headers.set(REPLAYED_HEADER, "true");
        }
        return ResponseEntity.status(status).headers(headers).body(jsonBody);
    }
}
