package dev.fourparty.processor.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Refunds on the merchant API (payments.yaml 1.4.0; ADR 0033). */
@RestController
public class RefundController {

    private final RefundService refunds;

    public RefundController(RefundService refunds) {
        this.refunds = refunds;
    }

    /** Optional: without {@code amount}, all that is left to refund. */
    public record CreateRefundRequest(
            @Valid PaymentController.AmountBody amount,
            @Size(min = 1, max = 140) String reason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RefundResponse(
            String id,
            String paymentId,
            Map<String, Object> amount,
            String status,
            String reason,
            String failureReason,
            String createdAt,
            String updatedAt,
            String settledAt) {

        public static RefundResponse from(Refund r) {
            return new RefundResponse(
                    PublicId.encode(PublicId.REFUND, r.id()),
                    PublicId.encode(PublicId.PAYMENT, r.paymentId()),
                    Map.of("amountMinor", r.amountMinor(), "currency", r.currency()),
                    r.status(),
                    r.reason(),
                    r.failureReason(),
                    ApiTime.format(r.createdAt()),
                    ApiTime.format(r.updatedAt()),
                    r.settledAt() == null ? null : ApiTime.format(r.settledAt()));
        }
    }

    @PostMapping("/v1/payments/{id}/refunds")
    public ResponseEntity<RefundResponse> create(
            HttpServletRequest http,
            @PathVariable String id,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CreateRefundRequest body) {
        PaymentController.AmountBody amount = body == null ? null : body.amount();
        RefundService.Result result = refunds.create(
                MerchantKeyFilter.merchant(http),
                paymentId(id),
                PaymentController.requireKey(idempotencyKey),
                amount == null ? null : amount.amountMinor(),
                amount == null ? null : amount.currency(),
                body == null ? null : body.reason());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (result.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(RefundResponse.from(result.refund()));
    }

    @GetMapping("/v1/payments/{id}/refunds")
    public Map<String, List<RefundResponse>> ofPayment(HttpServletRequest http, @PathVariable String id) {
        return Map.of(
                "data",
                refunds.ofPayment(MerchantKeyFilter.merchant(http), paymentId(id)).stream()
                        .map(RefundResponse::from)
                        .toList());
    }

    @GetMapping("/v1/refunds")
    public Map<String, List<RefundResponse>> list(HttpServletRequest http) {
        return Map.of(
                "data",
                refunds.latest(MerchantKeyFilter.merchant(http)).stream()
                        .map(RefundResponse::from)
                        .toList());
    }

    @GetMapping("/v1/refunds/{id}")
    public RefundResponse get(HttpServletRequest http, @PathVariable String id) {
        UUID refund = PublicId.decode(PublicId.REFUND, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such refund."));
        return RefundResponse.from(refunds.get(MerchantKeyFilter.merchant(http), refund));
    }

    private static UUID paymentId(String id) {
        return PublicId.decode(PublicId.PAYMENT, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such payment."));
    }
}
