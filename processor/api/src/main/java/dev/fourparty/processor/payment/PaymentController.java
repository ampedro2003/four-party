package dev.fourparty.processor.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.Problem;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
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

/** The payments part of the merchant API (contracts/processor/v1/payments.yaml; PR2 design). */
@RestController
public class PaymentController {

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    public record AmountBody(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record CardBody(
            @NotNull @Pattern(regexp = "^[0-9]{12,19}$") String number,
            @NotNull @Min(1) @Max(12) Integer expMonth,
            @NotNull @Min(2000) @Max(2099) Integer expYear,
            @Pattern(regexp = "^[0-9]{3,4}$") String cvv) {

        @Override
        public String toString() {
            return "CardBody[<hidden>]";
        }
    }

    public record CreatePaymentRequest(
            @NotNull @Valid AmountBody amount,
            @NotNull @Valid CardBody card,

            @NotNull @Pattern(regexp = "^(CHIP|CONTACTLESS|ECOMMERCE)$")
            String entryMode,

            @Size(min = 1, max = 64) String reference) {}

    public record CardResponse(String bin, String last4, int expMonth, int expYear) {}

    /** Where the payment is in clearing (ADR 0031): absent until it is sent. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClearingResponse(String status, String clearingId, String rejectionReason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PaymentResponse(
            String id,
            String status,
            Map<String, Object> amount,
            CardResponse card,
            String entryMode,
            String reference,
            String responseCode,
            String authorizationCode,
            String declineReason,
            String createdAt,
            String updatedAt,
            Map<String, Object> capturedAmount,
            ClearingResponse clearing,
            String settledAt,
            Map<String, Object> refundedAmount,
            /** What disputes the merchant hasn't won hold of it (since 1.5.0); absent when none. */
            Map<String, Object> disputedAmount,
            /** How an online payment's cardholder was authenticated (since 1.6.0); absent otherwise. */
            String authentication) {

        public static PaymentResponse from(Payment p) {
            return new PaymentResponse(
                    PublicId.encode(PublicId.PAYMENT, p.id()),
                    p.status(),
                    Map.of("amountMinor", p.amountMinor(), "currency", p.currency()),
                    new CardResponse(p.cardBin(), p.cardLast4(), p.expMonth(), p.expYear()),
                    p.entryMode(),
                    p.reference(),
                    p.responseCode(),
                    p.authorizationCode(),
                    p.declineReason(),
                    ApiTime.format(p.createdAt()),
                    ApiTime.format(p.updatedAt()),
                    p.capturedAmountMinor() == null
                            ? null
                            : Map.of("amountMinor", p.capturedAmountMinor(), "currency", p.currency()),
                    p.clearingStatus() == null
                            ? null
                            : new ClearingResponse(p.clearingStatus(), p.clearingId(), p.clearingRejection()),
                    p.settledAt() == null ? null : ApiTime.format(p.settledAt()),
                    p.capturedAmountMinor() == null
                            ? null
                            : Map.of("amountMinor", p.refundedAmountMinor(), "currency", p.currency()),
                    p.disputedAmountMinor() == 0
                            ? null
                            : Map.of("amountMinor", p.disputedAmountMinor(), "currency", p.currency()),
                    p.authentication());
        }
    }

    @PostMapping("/v1/payments")
    public ResponseEntity<PaymentResponse> create(
            HttpServletRequest http,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest body) {
        String key = requireKey(idempotencyKey);
        CardBody card = body.card();
        if (!luhn(card.number()) || isNetworkToken(card.number())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The card number is not valid.",
                    List.of(new Problem.FieldError("card.number", "is not a valid card number")));
        }
        if (body.entryMode().equals("ECOMMERCE") && card.cvv() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Online payments need the card's security code.",
                    List.of(new Problem.FieldError("card.cvv", "is required for ECOMMERCE")));
        }
        PaymentRequest request = new PaymentRequest(
                body.amount().amountMinor(),
                body.amount().currency(),
                card.number(),
                card.expMonth(),
                card.expYear(),
                card.cvv(),
                body.entryMode(),
                body.reference(),
                null,
                false);
        PaymentService.Result created = payments.authorize(merchant(http), key, request);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (created.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(PaymentResponse.from(created.payment()));
    }

    @GetMapping("/v1/payments")
    public Map<String, List<PaymentResponse>> list(HttpServletRequest http) {
        return Map.of(
                "data",
                payments.latest(merchant(http)).stream()
                        .map(PaymentResponse::from)
                        .toList());
    }

    @GetMapping("/v1/payments/{id}")
    public PaymentResponse get(HttpServletRequest http, @PathVariable String id) {
        return PaymentResponse.from(payments.get(merchant(http), paymentId(id)));
    }

    /** Optional: without it (or without {@code amount}) the whole authorized amount is captured. */
    public record CaptureRequest(@Valid AmountBody amount) {}

    @PostMapping("/v1/payments/{id}/capture")
    public ResponseEntity<PaymentResponse> capture(
            HttpServletRequest http,
            @PathVariable String id,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CaptureRequest body) {
        AmountBody amount = body == null ? null : body.amount();
        return respond(payments.capture(
                merchant(http),
                paymentId(id),
                requireKey(idempotencyKey),
                amount == null ? null : amount.amountMinor(),
                amount == null ? null : amount.currency()));
    }

    @PostMapping("/v1/payments/{id}/cancel")
    public ResponseEntity<PaymentResponse> cancel(
            HttpServletRequest http,
            @PathVariable String id,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return respond(payments.cancel(merchant(http), paymentId(id), requireKey(idempotencyKey)));
    }

    private static ResponseEntity<PaymentResponse> respond(PaymentService.Result result) {
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        if (result.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(PaymentResponse.from(result.payment()));
    }

    private static Merchant merchant(HttpServletRequest http) {
        return MerchantKeyFilter.merchant(http);
    }

    private static UUID paymentId(String id) {
        return PublicId.decode(PublicId.PAYMENT, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such payment."));
    }

    public static String requireKey(String key) {
        if (key == null || key.isEmpty() || key.length() > 255) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header of 1 to 255 characters.");
        }
        if (key.startsWith(PaymentService.RESERVED_KEY_PREFIX)) {
            // The hosted terminal's attempts use these keys (ADR 0026).
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED,
                    "Idempotency-Key can't start with \"" + PaymentService.RESERVED_KEY_PREFIX + "\" (reserved).");
        }
        return key;
    }

    /** The network's token range (ADR 0042): what we pay saved cards with, never a number to accept. */
    public static final String NETWORK_TOKEN_BIN = "499999";

    /**
     * A network token is bound to this processor, not to a merchant: one typed in would pay with
     * whichever merchant's saved card it is. Tokens are only ever used from the merchant's own saved
     * cards (ADR 0042), so a number in their range is refused like an invalid one.
     */
    public static boolean isNetworkToken(String number) {
        // The network's own test (acquirer.yaml): 16 digits in its range.
        return number.length() == 16 && number.startsWith(NETWORK_TOKEN_BIN);
    }

    /** The Luhn check digit every card number carries. */
    public static boolean luhn(String number) {
        int sum = 0;
        boolean twice = false;
        for (int i = number.length() - 1; i >= 0; i--) {
            int digit = number.charAt(i) - '0';
            if (twice) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
