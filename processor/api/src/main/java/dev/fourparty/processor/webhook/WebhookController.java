package dev.fourparty.processor.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Webhook endpoints and the event log, on the merchant API (payments.yaml 1.4.0; ADR 0034). */
@RestController
public class WebhookController {

    private final WebhookService webhooks;

    public WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    public record CreateEndpointRequest(
            @NotBlank @Size(max = 2048) String url) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EndpointResponse(String id, String url, String status, String createdAt, String secret) {
        static EndpointResponse from(WebhookService.Endpoint e) {
            return new EndpointResponse(
                    PublicId.encode(PublicId.WEBHOOK_ENDPOINT, e.id()),
                    e.url(),
                    e.status(),
                    ApiTime.format(e.createdAt()),
                    e.secret());
        }
    }

    @PostMapping("/v1/webhook-endpoints")
    public ResponseEntity<EndpointResponse> create(
            HttpServletRequest http,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateEndpointRequest body) {
        if (idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header of 1 to 255 characters.");
        }
        WebhookService.Created created =
                webhooks.create(MerchantKeyFilter.merchant(http).id(), idempotencyKey, body.url());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (created.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(EndpointResponse.from(created.endpoint()));
    }

    @GetMapping("/v1/webhook-endpoints")
    public Map<String, List<EndpointResponse>> list(HttpServletRequest http) {
        return Map.of(
                "data",
                webhooks.endpoints(MerchantKeyFilter.merchant(http).id()).stream()
                        .map(EndpointResponse::from)
                        .toList());
    }

    @DeleteMapping("/v1/webhook-endpoints/{id}")
    public ResponseEntity<Void> delete(HttpServletRequest http, @PathVariable String id) {
        UUID endpoint = PublicId.decode(PublicId.WEBHOOK_ENDPOINT, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such webhook endpoint."));
        webhooks.delete(MerchantKeyFilter.merchant(http).id(), endpoint);
        return ResponseEntity.noContent().build();
    }

    /** Events newest first: exactly what their deliveries send (conventions §8 pagination). */
    @GetMapping(value = "/v1/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public String events(
            HttpServletRequest http,
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "cursor", required = false) String cursor) {
        if (limit < 1 || limit > 200) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "limit is 1 to 200.");
        }
        UUID before = cursor == null
                ? null
                : PublicId.decode(PublicId.EVENT, cursor)
                        .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED, "The cursor is not valid."));
        WebhookService.Page page =
                webhooks.events(MerchantKeyFilter.merchant(http).id(), before, limit);
        StringBuilder out = new StringBuilder("{\"data\":[");
        for (int i = 0; i < page.data().size(); i++) {
            out.append(i == 0 ? "" : ",").append(page.data().get(i).body());
        }
        out.append(']');
        if (page.nextBefore() != null) {
            out.append(",\"nextCursor\":\"")
                    .append(PublicId.encode(PublicId.EVENT, page.nextBefore()))
                    .append('"');
        }
        return out.append('}').toString();
    }

    @GetMapping(value = "/v1/events/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public String event(HttpServletRequest http, @PathVariable String id) {
        UUID event = PublicId.decode(PublicId.EVENT, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such event."));
        return webhooks.event(MerchantKeyFilter.merchant(http).id(), event)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such event."))
                .body();
    }
}
