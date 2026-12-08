package dev.fourparty.neobank.dispute;

import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** The customer's disputes (openapi.yaml, Disputes; N6). */
@RestController
public class DisputeController {

    private final DisputeService disputes;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;

    public DisputeController(DisputeService disputes, IdempotentExecutor idempotency, JsonMapper json) {
        this.disputes = disputes;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record DisputeRequest(
            @NotNull String transactionId,

            @NotNull @Pattern(regexp = "^(FRAUD|NOT_RECEIVED|NOT_AS_DESCRIBED|DUPLICATE|CANCELLED)$")
            String reasonCode,

            @Positive Long amountMinor,
            @Size(max = 500) String note) {}

    public record DisputeList(List<DisputeView> data) {}

    @PostMapping("/v1/disputes")
    public ResponseEntity<String> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody DisputeRequest request) {
        UUID userId = CurrentUser.id(jwt);
        UUID transaction = PublicId.decode(PublicId.TRANSACTION, request.transactionId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card payment."));
        String hash = RequestFingerprint.of(json, "POST", "/v1/disputes", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.ACCEPTED.value(),
                        () -> DisputeView.from(disputes.create(
                                userId, transaction, request.amountMinor(), request.reasonCode(), request.note())))
                .toResponseEntity();
    }

    @GetMapping("/v1/disputes")
    public DisputeList list(@AuthenticationPrincipal Jwt jwt) {
        return new DisputeList(disputes.list(CurrentUser.id(jwt)).stream()
                .map(DisputeView::from)
                .toList());
    }

    @GetMapping("/v1/disputes/{disputeId}")
    public DisputeView get(@AuthenticationPrincipal Jwt jwt, @PathVariable String disputeId) {
        return DisputeView.from(disputes.get(CurrentUser.id(jwt), id(disputeId)));
    }

    @PostMapping("/v1/disputes/{disputeId}/acceptance")
    public DisputeView accept(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String disputeId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        requireKey(idempotencyKey);
        return DisputeView.from(disputes.accept(CurrentUser.id(jwt), id(disputeId)));
    }

    @PostMapping("/v1/disputes/{disputeId}/escalation")
    public DisputeView escalate(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String disputeId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        requireKey(idempotencyKey);
        return DisputeView.from(disputes.escalate(CurrentUser.id(jwt), id(disputeId)));
    }

    /**
     * Required on every POST (conventions §6), but these steps are idempotent by nature: the network
     * applies each once, so a retry returns the dispute as it is (documented exception).
     */
    private static void requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key of 1-255 characters.");
        }
    }

    private static UUID id(String disputeId) {
        return PublicId.decode(PublicId.DISPUTE, disputeId).orElseThrow(DisputeService::notFound);
    }
}
