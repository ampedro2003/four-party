package dev.fourparty.neobank.operation;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.Money;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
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

/** Withdrawals, and reading an operation's progress. */
@RestController
public class OperationController {

    private final WithdrawalService withdrawals;
    private final CardTopUpService topUps;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;

    public OperationController(
            WithdrawalService withdrawals, CardTopUpService topUps, IdempotentExecutor idempotency, JsonMapper json) {
        this.withdrawals = withdrawals;
        this.topUps = topUps;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record AmountRequest(
            @NotNull Long amountMinor,
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {}

    public record WithdrawalRequest(
            @NotNull String bankAccountId, @NotNull @Valid AmountRequest amount) {}

    public record CardTopUpRequest(
            @NotNull String fundingCardId, @NotNull @Valid AmountRequest amount) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OperationResponse(
            String id,
            String kind,
            String status,
            String accountId,
            String bankAccountId,
            String fundingCardId,
            Money amount,
            String failureCode,
            String createdAt,
            String updatedAt) {

        static OperationResponse from(OperationRepository.Operation op) {
            return new OperationResponse(
                    PublicId.encode(PublicId.OPERATION, op.id()),
                    op.kind(),
                    op.status(),
                    PublicId.encode(PublicId.ACCOUNT, op.accountId()),
                    op.bankAccountId() == null ? null : PublicId.encode(PublicId.BANK_ACCOUNT, op.bankAccountId()),
                    op.fundingCardId() == null ? null : PublicId.encode(PublicId.FUNDING_CARD, op.fundingCardId()),
                    new Money(op.amountMinor(), op.currency()),
                    op.failureCode(),
                    ApiTime.format(op.createdAt()),
                    ApiTime.format(op.updatedAt()));
        }
    }

    @PostMapping("/v1/accounts/{accountId}/withdrawals")
    public ResponseEntity<String> withdraw(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String accountId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody WithdrawalRequest request) {
        UUID userId = CurrentUser.id(jwt);
        UUID account = PublicId.decode(PublicId.ACCOUNT, accountId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
        UUID bankAccount = PublicId.decode(PublicId.BANK_ACCOUNT, request.bankAccountId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such bank account."));
        String hash = RequestFingerprint.of(json, "POST", "/v1/accounts/" + accountId + "/withdrawals", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.ACCEPTED.value(),
                        () -> OperationResponse.from(withdrawals.withdraw(
                                userId,
                                account,
                                bankAccount,
                                request.amount().amountMinor(),
                                request.amount().currency())))
                .toResponseEntity();
    }

    @PostMapping("/v1/accounts/{accountId}/card-top-ups")
    public ResponseEntity<String> topUpFromCard(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String accountId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CardTopUpRequest request) {
        UUID userId = CurrentUser.id(jwt);
        UUID account = PublicId.decode(PublicId.ACCOUNT, accountId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
        UUID card = PublicId.decode(PublicId.FUNDING_CARD, request.fundingCardId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card."));
        String hash = RequestFingerprint.of(json, "POST", "/v1/accounts/" + accountId + "/card-top-ups", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.ACCEPTED.value(),
                        () -> OperationResponse.from(topUps.topUp(
                                userId,
                                account,
                                card,
                                request.amount().amountMinor(),
                                request.amount().currency())))
                .toResponseEntity();
    }

    @GetMapping("/v1/operations/{operationId}")
    public OperationResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable String operationId) {
        UUID id = PublicId.decode(PublicId.OPERATION, operationId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such operation."));
        return OperationResponse.from(withdrawals.get(CurrentUser.id(jwt), id));
    }
}
