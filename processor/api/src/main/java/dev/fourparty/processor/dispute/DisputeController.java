package dev.fourparty.processor.dispute;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.payment.PaymentController;
import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Disputes on the merchant API (payments.yaml 1.5.0; PR7 design). Answers are passed to the card
 * network as they come: both are naturally idempotent (the network returns a dispute already answered
 * as it is), so the Idempotency-Key every POST carries is required but not stored.
 */
@RestController
public class DisputeController {

    private final DisputeService disputes;

    DisputeController(DisputeService disputes) {
        this.disputes = disputes;
    }

    public record RepresentRequest(
            @NotNull @Size(min = 1, max = 4000) String evidence) {}

    /** A dispute from the merchant's side: {@code outcome} WON or LOST; {@code respondBy} while it must answer. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DisputeResponse(
            String id,
            String paymentId,
            Map<String, Object> amount,
            String reasonCode,
            String note,
            String status,
            String evidence,
            String outcome,
            String closedReason,
            String respondBy,
            String createdAt,
            String updatedAt) {

        public static DisputeResponse from(Dispute d) {
            return new DisputeResponse(
                    PublicId.encode(PublicId.DISPUTE, d.id()),
                    PublicId.encode(PublicId.PAYMENT, d.paymentId()),
                    Map.of("amountMinor", d.amountMinor(), "currency", d.currency()),
                    d.reasonCode(),
                    d.note(),
                    d.status(),
                    d.evidence(),
                    d.outcome() == null ? null : "ACQUIRER_WON".equals(d.outcome()) ? "WON" : "LOST",
                    d.closedReason(),
                    "OPEN".equals(d.status()) && d.respondBy() != null ? ApiTime.format(d.respondBy()) : null,
                    ApiTime.format(d.openedAt()),
                    ApiTime.format(d.updatedAt()));
        }
    }

    @GetMapping("/v1/disputes")
    public Map<String, List<DisputeResponse>> list(HttpServletRequest http) {
        return Map.of(
                "data",
                disputes.latest(MerchantKeyFilter.merchant(http)).stream()
                        .map(DisputeResponse::from)
                        .toList());
    }

    @GetMapping("/v1/disputes/{id}")
    public DisputeResponse get(HttpServletRequest http, @PathVariable String id) {
        return DisputeResponse.from(disputes.get(MerchantKeyFilter.merchant(http), disputeId(id)));
    }

    @PostMapping("/v1/disputes/{id}/acceptance")
    public DisputeResponse accept(
            HttpServletRequest http,
            @PathVariable String id,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        PaymentController.requireKey(idempotencyKey);
        return DisputeResponse.from(disputes.accept(MerchantKeyFilter.merchant(http), disputeId(id)));
    }

    @PostMapping("/v1/disputes/{id}/representment")
    public DisputeResponse represent(
            HttpServletRequest http,
            @PathVariable String id,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody RepresentRequest body) {
        PaymentController.requireKey(idempotencyKey);
        return DisputeResponse.from(
                disputes.represent(MerchantKeyFilter.merchant(http), disputeId(id), body.evidence()));
    }

    private static UUID disputeId(String id) {
        return PublicId.decode(PublicId.DISPUTE, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such dispute."));
    }
}
