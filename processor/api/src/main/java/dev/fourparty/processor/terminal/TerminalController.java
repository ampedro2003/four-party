package dev.fourparty.processor.terminal;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.error.Problem;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.merchant.MerchantKeyFilter;
import dev.fourparty.processor.payment.Payment;
import dev.fourparty.processor.payment.PaymentController;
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

/**
 * Terminal sessions (ADR 0026): the merchant API's {@code /v1/terminal-sessions} (payments.yaml) and
 * the terminal page's {@code /terminal/v1} (terminal.yaml), which takes the session token.
 */
@RestController
public class TerminalController {

    private final TerminalService terminal;

    public TerminalController(TerminalService terminal) {
        this.terminal = terminal;
    }

    // --- Merchant API.

    public record AmountBody(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record CreateSessionRequest(
            @NotNull @Valid AmountBody amount,
            @Size(min = 1, max = 64) String reference,

            @Size(max = 2000) @Pattern(regexp = "^https?://.+") String returnUrl) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PaymentSummary(
            String id, String status, String last4, String authorizationCode, String declineReason) {
        static PaymentSummary from(Payment p) {
            return p == null
                    ? null
                    : new PaymentSummary(
                            PublicId.encode(PublicId.PAYMENT, p.id()),
                            p.status(),
                            p.cardLast4(),
                            p.authorizationCode(),
                            p.declineReason());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionResponse(
            String id,
            String status,
            Map<String, Object> amount,
            String reference,
            String returnUrl,
            String url,
            int attemptsLeft,
            PaymentSummary payment,
            String createdAt,
            String expiresAt) {}

    @PostMapping("/v1/terminal-sessions")
    public ResponseEntity<SessionResponse> create(
            HttpServletRequest http,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateSessionRequest body) {
        if (idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header of 1 to 255 characters.");
        }
        Merchant merchant = MerchantKeyFilter.merchant(http);
        TerminalService.Created created = terminal.create(
                merchant,
                idempotencyKey,
                body.amount().amountMinor(),
                body.amount().currency(),
                body.reference(),
                body.returnUrl());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (created.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(
                forMerchant(terminal.forMerchant(merchant, created.session().id())));
    }

    @GetMapping("/v1/terminal-sessions/{id}")
    public SessionResponse get(HttpServletRequest http, @PathVariable String id) {
        return forMerchant(terminal.forMerchant(MerchantKeyFilter.merchant(http), sessionId(id)));
    }

    private SessionResponse forMerchant(TerminalService.View view) {
        TerminalSession s = view.session();
        String publicId = PublicId.encode(PublicId.TERMINAL_SESSION, s.id());
        return new SessionResponse(
                publicId,
                s.status(),
                Map.of("amountMinor", s.amountMinor(), "currency", s.currency()),
                s.reference(),
                s.returnUrl(),
                terminal.url(publicId, s.id()),
                5 - s.attempts(),
                PaymentSummary.from(view.payment()),
                ApiTime.format(s.createdAt()),
                ApiTime.format(s.expiresAt()));
    }

    // --- Terminal API (the hosted page).

    public record MerchantView(String name, String city) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TerminalResponse(
            String id,
            String status,
            MerchantView merchant,
            Map<String, Object> amount,
            String reference,
            String returnUrl,
            int attemptsLeft,
            PaymentSummary payment,
            String expiresAt) {

        static TerminalResponse from(TerminalService.View view) {
            TerminalSession s = view.session();
            return new TerminalResponse(
                    PublicId.encode(PublicId.TERMINAL_SESSION, s.id()),
                    s.status(),
                    new MerchantView(view.merchant().name(), view.merchant().city()),
                    Map.of("amountMinor", s.amountMinor(), "currency", s.currency()),
                    s.reference(),
                    s.returnUrl(),
                    5 - s.attempts(),
                    PaymentSummary.from(view.payment()),
                    ApiTime.format(s.expiresAt()));
        }
    }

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

    public record TerminalPaymentRequest(
            @NotNull @Valid CardBody card,

            @NotNull @Pattern(regexp = "^(CHIP|CONTACTLESS)$")
            String entryMode) {}

    @GetMapping("/terminal/v1/sessions/{id}")
    public TerminalResponse session(
            @PathVariable String id, @RequestHeader(name = "Authorization", required = false) String authorization) {
        return TerminalResponse.from(terminal.forTerminal(terminalSessionId(id), token(authorization)));
    }

    @PostMapping("/terminal/v1/sessions/{id}/payments")
    public ResponseEntity<TerminalResponse> pay(
            @PathVariable String id,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TerminalPaymentRequest body) {
        UUID sessionId = terminalSessionId(id);
        String token = token(authorization);
        if (idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header of 1 to 255 characters.");
        }
        if (!PaymentController.luhn(body.card().number())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The card number is not valid.",
                    List.of(new Problem.FieldError("card.number", "is not a valid card number")));
        }
        CardBody card = body.card();
        TerminalService.Paid paid = terminal.pay(
                sessionId,
                token,
                idempotencyKey,
                new TerminalService.Card(card.number(), card.expMonth(), card.expYear(), card.cvv(), body.entryMode()));
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (paid.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(TerminalResponse.from(paid.view()));
    }

    private static UUID sessionId(String id) {
        return PublicId.decode(PublicId.TERMINAL_SESSION, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such terminal session."));
    }

    /** On the terminal API an unknown id is a 401, like a wrong token: nothing to learn by guessing. */
    private static UUID terminalSessionId(String id) {
        return PublicId.decode(PublicId.TERMINAL_SESSION, id)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHORIZED, "A valid session token is required."));
    }

    private static String token(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length())
                : null;
    }
}
