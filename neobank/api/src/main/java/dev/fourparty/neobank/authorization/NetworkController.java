package dev.fourparty.neobank.authorization;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The issuer interface of the card network's spec ({@code contracts/network/v1/issuer.yaml}, ADR 0020),
 * mounted under {@code /network}. Called only by the network ({@link NetworkKeyFilter}).
 */
@RestController
public class NetworkController {

    private static final String MESSAGE_ID = "^[A-Za-z0-9_-]{1,64}$";

    /** Sandbox magic amount (ADR 0015 style): cents ending in 13 are approved but answered late. */
    static final long LATE_ANSWER_CENTS = 13;

    private final AuthorizationService authorizations;
    private final boolean sandbox;
    private final Duration lateAnswer;

    public NetworkController(
            AuthorizationService authorizations,
            @Value("${neobank.sandbox.enabled}") boolean sandbox,
            @Value("${neobank.sandbox.late-answer}") Duration lateAnswer) {
        this.authorizations = authorizations;
        this.sandbox = sandbox;
        this.lateAnswer = lateAnswer;
    }

    public record Amount(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record Merchant(
            @NotBlank @Size(max = 40) String name,
            @NotNull @Pattern(regexp = "^[0-9]{4}$") String mcc,
            @NotBlank @Size(max = 40) String city,
            @NotNull @Pattern(regexp = "^[A-Z]{2}$") String country) {}

    public record AuthorizationRequest(
            @NotNull @Pattern(regexp = MESSAGE_ID) String messageId,
            @NotNull @Pattern(regexp = "^[0-9]{6}$") String stan,
            @NotNull @Pattern(regexp = "^[0-9A-Z]{12}$") String rrn,
            @NotBlank @Size(max = 32) String acquirerId,
            @NotNull @Pattern(regexp = "^[0-9]{12,19}$") String pan,
            @NotNull @Min(1) @Max(12) Integer expMonth,
            @NotNull @Min(2000) @Max(2099) Integer expYear,
            @Pattern(regexp = "^[0-9]{3,4}$") String cvv,
            @NotNull @Valid Amount amount,

            @NotNull @Pattern(regexp = "^(CHIP|CONTACTLESS|ECOMMERCE)$")
            String entryMode,

            @NotNull @Valid Merchant merchant,
            @NotNull Instant transmittedAt,
            Boolean tokenized) {

        @Override
        public String toString() {
            return "AuthorizationRequest[" + messageId + ", card <hidden>]";
        }

        AuthorizationMessage toMessage() {
            return new AuthorizationMessage(
                    messageId,
                    stan,
                    rrn,
                    acquirerId,
                    pan,
                    expMonth,
                    expYear,
                    cvv,
                    amount.amountMinor(),
                    amount.currency(),
                    entryMode,
                    merchant.name(),
                    merchant.mcc(),
                    merchant.city(),
                    merchant.country(),
                    transmittedAt,
                    Boolean.TRUE.equals(tokenized));
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthorizationResponse(String messageId, String responseCode, String authorizationCode) {}

    public record ReversalRequest(
            @NotNull @Pattern(regexp = MESSAGE_ID) String messageId,
            @NotNull @Pattern(regexp = MESSAGE_ID) String originalMessageId,

            @NotBlank @Size(max = 32) String reason,

            @NotNull Instant transmittedAt) {}

    public record ReversalResponse(String messageId, String responseCode) {}

    /** A payment the network approved on Cais's behalf (issuer.yaml; ADR 0045). */
    public record AdviceRequest(
            @NotNull @Pattern(regexp = MESSAGE_ID) String messageId,
            @NotNull @Pattern(regexp = MESSAGE_ID) String originalMessageId,
            @NotNull @Pattern(regexp = "^[0-9]{6}$") String stan,
            @NotNull @Pattern(regexp = "^[0-9A-Z]{12}$") String rrn,
            @NotBlank @Size(max = 32) String acquirerId,
            @NotNull @Pattern(regexp = "^[0-9]{12,19}$") String pan,
            @NotNull @Min(1) @Max(12) Integer expMonth,
            @NotNull @Min(2000) @Max(2099) Integer expYear,
            @NotNull @Valid Amount amount,

            @NotNull @Pattern(regexp = "^(CHIP|CONTACTLESS|ECOMMERCE)$")
            String entryMode,

            @NotNull @Valid Merchant merchant,
            @NotNull @Pattern(regexp = "^[0-9A-Z]{6}$") String authorizationCode,
            @NotNull Instant approvedAt,
            @NotBlank @Size(max = 32) String reason,
            @NotNull Instant transmittedAt,
            Boolean tokenized) {

        @Override
        public String toString() {
            return "AdviceRequest[" + messageId + ", " + originalMessageId + ", card <hidden>]";
        }

        /** The authorization the network approved, under the message id Cais didn't answer. */
        AuthorizationMessage toMessage() {
            return new AuthorizationMessage(
                    originalMessageId,
                    stan,
                    rrn,
                    acquirerId,
                    pan,
                    expMonth,
                    expYear,
                    null,
                    amount.amountMinor(),
                    amount.currency(),
                    entryMode,
                    merchant.name(),
                    merchant.mcc(),
                    merchant.city(),
                    merchant.country(),
                    approvedAt,
                    Boolean.TRUE.equals(tokenized));
        }
    }

    public record AdviceResponse(String messageId, String outcome) {}

    @PostMapping("/network/v1/authorization-advices")
    public AdviceResponse advise(@Valid @RequestBody AdviceRequest request) {
        return new AdviceResponse(
                request.messageId(),
                authorizations.applyAdvice(request.messageId(), request.toMessage(), request.authorizationCode()));
    }

    @PostMapping("/network/v1/authorizations")
    public AuthorizationResponse authorize(@Valid @RequestBody AuthorizationRequest request) {
        AuthorizationService.Answer answer = authorizations.authorize(request.toMessage());
        if (sandbox
                && request.amount().amountMinor() % 100 == LATE_ANSWER_CENTS
                && "00".equals(answer.responseCode())) {
            // The hold is committed; the answer is lost on the way (the network times out and reverses).
            answerLate();
        }
        return new AuthorizationResponse(answer.messageId(), answer.responseCode(), answer.authorizationCode());
    }

    private void answerLate() {
        try {
            Thread.sleep(lateAnswer);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PostMapping("/network/v1/reversals")
    public ReversalResponse reverse(@Valid @RequestBody ReversalRequest request) {
        AuthorizationService.Answer answer =
                authorizations.reverse(request.messageId(), request.originalMessageId(), request.reason());
        return new ReversalResponse(answer.messageId(), answer.responseCode());
    }
}
