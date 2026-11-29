package dev.fourparty.neobank.account;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.Money;
import dev.fourparty.neobank.web.PublicId;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** The caller's own accounts. Never anyone else's: other people's accounts are simply "not found". */
@RestController
public class AccountController {

    private final AccountService accounts;

    public AccountController(AccountService accounts) {
        this.accounts = accounts;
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
