package dev.fourparty.neobank.ledger;

import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Sending money to another user. */
@RestController
public class TransferController {

    private final TransferService transfers;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;

    public TransferController(TransferService transfers, IdempotentExecutor idempotency, JsonMapper json) {
        this.transfers = transfers;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record TransferRequest(
            @NotNull String fromAccountId,
            @NotNull String toUserId,
            @NotNull @Valid AccountTransactionsController.AmountRequest amount,
            String note) {}

    @PostMapping("/v1/transfers")
    public ResponseEntity<String> transfer(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TransferRequest request) {
        UUID senderId = CurrentUser.id(jwt);
        UUID fromAccount = PublicId.decode(PublicId.ACCOUNT, request.fromAccountId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
        UUID recipient = PublicId.decode(PublicId.USER, request.toUserId())
                .orElseThrow(() -> new ApiException(ErrorCode.USER_NOT_FOUND, "No such recipient."));
        String hash = RequestFingerprint.of(json, "POST", "/v1/transfers", request);
        return idempotency
                .execute(
                        senderId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> AccountTransactionsController.TransactionResponse.from(transfers.transfer(
                                senderId,
                                fromAccount,
                                recipient,
                                request.amount().amountMinor(),
                                request.amount().currency(),
                                request.note())))
                .toResponseEntity();
    }
}
