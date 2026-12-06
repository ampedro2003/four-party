package dev.fourparty.neobank.operation;

import dev.fourparty.neobank.account.Iban;
import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.rail.SandboxBank;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Demo and test only (N2 design, "Incoming bank transfers"): plays a person at another bank sending money
 * to an IBAN. The neobank then receives it like any incoming transfer, through the worker. Off unless
 * {@code neobank.sandbox.enabled} is true; when off, the endpoint doesn't exist (404).
 */
@RestController
public class SandboxController {

    private final SandboxBank bank;
    private final boolean enabled;

    public SandboxController(SandboxBank bank, @Value("${neobank.sandbox.enabled}") boolean enabled) {
        this.bank = bank;
        this.enabled = enabled;
    }

    public record IncomingRequest(
            @NotNull String iban,
            @NotNull String senderName,
            @NotNull @Valid OperationController.AmountRequest amount) {}

    public record IncomingResponse(String reference) {}

    /**
     * Not through the IdempotentExecutor: nothing changes in the neobank here, only in the "other bank",
     * which is idempotent on the key itself. The key is scoped to the caller so two users can't collide.
     */
    @PostMapping("/v1/sandbox/incoming-transfers")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public IncomingResponse send(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody IncomingRequest request) {
        if (!enabled) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Not found.");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header.");
        }
        String iban = Iban.normalize(request.iban());
        if (!Iban.isValid(iban)) {
            throw new ApiException(ErrorCode.IBAN_INVALID, "This isn't a valid IBAN.");
        }
        String sender = request.senderName().strip();
        if (sender.isEmpty() || sender.length() > 100) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "senderName must be 1 to 100 characters.");
        }
        long amount = request.amount().amountMinor();
        if (amount < 1 || amount > 1_000_000) {
            throw new ApiException(ErrorCode.AMOUNT_OUT_OF_RANGE, "Between 1 and 1000000 minor units.");
        }
        String key = CurrentUser.id(jwt) + ":" + idempotencyKey;
        return new IncomingResponse(bank.simulateIncoming(
                key, iban, sender, amount, request.amount().currency()));
    }
}
