package dev.fourparty.neobank.account;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.fx.FxRates;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.user.UserService;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.Money;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Clock;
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

/** The caller's own accounts. Never anyone else's: other people's accounts are simply "not found". */
@RestController
public class AccountController {

    private final AccountService accounts;
    private final UserService users;
    private final FxRates rates;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;
    private final Clock clock;

    public AccountController(
            AccountService accounts,
            UserService users,
            FxRates rates,
            IdempotentExecutor idempotency,
            JsonMapper json,
            Clock clock) {
        this.accounts = accounts;
        this.users = users;
        this.rates = rates;
        this.idempotency = idempotency;
        this.json = json;
        this.clock = clock;
    }

    public record OpenAccountRequest(
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {}

    /** Opens an account in another currency (N7). */
    @PostMapping("/v1/accounts")
    public ResponseEntity<String> open(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OpenAccountRequest request) {
        UUID userId = CurrentUser.id(jwt);
        String hash = RequestFingerprint.of(json, "POST", "/v1/accounts", request);
        return idempotency
                .execute(userId, idempotencyKey, hash, HttpStatus.CREATED.value(), () -> {
                    if (!users.lockWhileActive(java.util.List.of(userId))) {
                        throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "Only a verified user can open an account.");
                    }
                    return AccountResponse.from(accounts.openCurrencyAccount(
                            userId, request.currency(), rates.currencies(), clock.instant()));
                })
                .toResponseEntity();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AccountResponse(
            String id, String currency, Money balance, String iban, String status, String createdAt, String closedAt) {

        static AccountResponse from(Account account) {
            long balance = account.balanceMinor() == null ? 0 : account.balanceMinor();
            return new AccountResponse(
                    PublicId.encode(PublicId.ACCOUNT, account.id()),
                    account.currency(),
                    new Money(balance, account.currency()),
                    account.iban(),
                    account.status().name(),
                    ApiTime.format(account.createdAt()),
                    ApiTime.format(account.closedAt()));
        }
    }

    /** A user has one account per currency, so the list is short: one page, no cursor. */
    public record AccountList(List<AccountResponse> data) {}

    @GetMapping("/v1/accounts")
    public AccountList list(@AuthenticationPrincipal Jwt jwt) {
        return new AccountList(accounts.list(CurrentUser.id(jwt)).stream()
                .map(AccountResponse::from)
                .toList());
    }

    @GetMapping("/v1/accounts/{accountId}")
    public AccountResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable String accountId) {
        // An ID that can't even be decoded can't exist: same 404 as a missing or foreign account.
        UUID id = PublicId.decode(PublicId.ACCOUNT, accountId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
        return AccountResponse.from(accounts.get(CurrentUser.id(jwt), id));
    }
}
