package dev.fourparty.neobank.bankaccount;

import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** The caller's accounts at other banks. */
@RestController
public class BankAccountController {

    private final BankAccountService bankAccounts;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;

    public BankAccountController(BankAccountService bankAccounts, IdempotentExecutor idempotency, JsonMapper json) {
        this.bankAccounts = bankAccounts;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record LinkRequest(@NotNull String iban, @NotNull String holderName) {}

    public record BankAccountResponse(String id, String iban, String holderName, String status, String createdAt) {
        static BankAccountResponse from(BankAccount account) {
            return new BankAccountResponse(
                    PublicId.encode(PublicId.BANK_ACCOUNT, account.id()),
                    account.iban(),
                    account.holderName(),
                    account.status(),
                    ApiTime.format(account.createdAt()));
        }
    }

    public record BankAccountList(List<BankAccountResponse> data) {}

    @PostMapping("/v1/bank-accounts")
    public ResponseEntity<String> link(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody LinkRequest request) {
        UUID userId = CurrentUser.id(jwt);
        String hash = RequestFingerprint.of(json, "POST", "/v1/bank-accounts", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> BankAccountResponse.from(bankAccounts.link(userId, request.iban(), request.holderName())))
                .toResponseEntity();
    }

    @GetMapping("/v1/bank-accounts")
    public BankAccountList list(@AuthenticationPrincipal Jwt jwt) {
        return new BankAccountList(bankAccounts.list(CurrentUser.id(jwt)).stream()
                .map(BankAccountResponse::from)
                .toList());
    }

    /** No Idempotency-Key: removing is naturally idempotent (a second remove succeeds and changes nothing). */
    @DeleteMapping("/v1/bank-accounts/{bankAccountId}")
    public ResponseEntity<Void> remove(@AuthenticationPrincipal Jwt jwt, @PathVariable String bankAccountId) {
        UUID id = PublicId.decode(PublicId.BANK_ACCOUNT, bankAccountId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such bank account."));
        bankAccounts.remove(CurrentUser.id(jwt), id);
        return ResponseEntity.noContent().build();
    }
}
