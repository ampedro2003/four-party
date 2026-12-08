package dev.fourparty.processor.settlement;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** A merchant's payouts (payments.yaml 1.3.0; ADR 0031). */
@RestController
public class PayoutController {

    private final SettlementService settlement;

    PayoutController(SettlementService settlement) {
        this.settlement = settlement;
    }

    public record PayoutPaymentResponse(
            String paymentId, Map<String, Object> amount, Map<String, Object> fee, Map<String, Object> net) {}

    /** A refund deducted from the payout (ADR 0033): {@code amount} is what was given back, positive. */
    public record PayoutRefundResponse(String refundId, String paymentId, Map<String, Object> amount) {}

    /**
     * A dispute step in the payout (PR7): {@code amount} is signed as it moved the merchant's money,
     * negative for a chargeback or an arbitration, positive for a representment.
     */
    public record PayoutDisputeResponse(String disputeId, String paymentId, String type, Map<String, Object> amount) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PayoutResponse(
            String id,
            String status,
            Map<String, Object> amount,
            int paymentCount,
            String settlementReportId,
            String businessDate,
            String createdAt,
            String paidAt,
            Map<String, Object> carriedOver,
            List<PayoutPaymentResponse> payments,
            List<PayoutRefundResponse> refunds,
            List<PayoutDisputeResponse> disputes) {

        static PayoutResponse from(SettlementService.Payout p, List<PayoutPaymentResponse> payments) {
            return from(p, payments, null, null);
        }

        static PayoutResponse from(
                SettlementService.Payout p,
                List<PayoutPaymentResponse> payments,
                List<PayoutRefundResponse> refunds,
                List<PayoutDisputeResponse> disputes) {
            return new PayoutResponse(
                    PublicId.encode(PublicId.PAYOUT, p.id()),
                    p.status(),
                    money(p.amountMinor(), p.currency()),
                    p.paymentCount(),
                    p.reportId(),
                    p.businessDate().toString(),
                    ApiTime.format(p.createdAt()),
                    p.paidAt() == null ? null : ApiTime.format(p.paidAt()),
                    p.carriedMinor() == 0 ? null : money(p.carriedMinor(), p.currency()),
                    payments,
                    refunds,
                    disputes);
        }
    }

    @GetMapping("/v1/payouts")
    public Map<String, List<PayoutResponse>> list(HttpServletRequest http) {
        return Map.of(
                "data",
                settlement.payouts(merchant(http).id()).stream()
                        .map(p -> PayoutResponse.from(p, null))
                        .toList());
    }

    @GetMapping("/v1/payouts/{id}")
    public PayoutResponse get(HttpServletRequest http, @PathVariable String id) {
        UUID payoutId = PublicId.decode(PublicId.PAYOUT, id).orElseThrow(PayoutController::notFound);
        SettlementService.Payout payout =
                settlement.payout(merchant(http).id(), payoutId).orElseThrow(PayoutController::notFound);
        List<SettlementService.PayoutPayment> lines = settlement.payoutPayments(payoutId);
        List<PayoutPaymentResponse> payments = lines.stream()
                .filter(l -> l.refundId() == null && l.disputeId() == null)
                .map(l -> new PayoutPaymentResponse(
                        PublicId.encode(PublicId.PAYMENT, l.paymentId()),
                        money(l.amountMinor(), payout.currency()),
                        money(l.feeMinor(), payout.currency()),
                        money(l.amountMinor() - l.feeMinor(), payout.currency())))
                .toList();
        List<PayoutRefundResponse> refunds = lines.stream()
                .filter(l -> l.refundId() != null)
                .map(l -> new PayoutRefundResponse(
                        PublicId.encode(PublicId.REFUND, l.refundId()),
                        PublicId.encode(PublicId.PAYMENT, l.paymentId()),
                        money(-l.amountMinor(), payout.currency())))
                .toList();
        List<PayoutDisputeResponse> disputes = lines.stream()
                .filter(l -> l.disputeId() != null)
                .map(l -> new PayoutDisputeResponse(
                        PublicId.encode(PublicId.DISPUTE, l.disputeId()),
                        PublicId.encode(PublicId.PAYMENT, l.paymentId()),
                        l.type(),
                        money(l.amountMinor(), payout.currency())))
                .toList();
        return PayoutResponse.from(payout, payments, refunds, disputes);
    }

    private static Map<String, Object> money(long amountMinor, String currency) {
        return Map.of("amountMinor", amountMinor, "currency", currency);
    }

    private static Merchant merchant(HttpServletRequest http) {
        return MerchantKeyFilter.merchant(http);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such payout.");
    }
}
