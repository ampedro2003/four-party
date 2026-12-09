package dev.fourparty.neobank.fx;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.ledger.AccountTransactionsController;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.Money;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Rates, quotes and exchanges between the caller's own accounts (N7, ADR 0040). */
@RestController
public class FxController {

    private final FxService fx;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;
    private final java.time.Clock clock;

    public FxController(FxService fx, IdempotentExecutor idempotency, JsonMapper json, java.time.Clock clock) {
        this.clock = clock;
        this.fx = fx;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record RateResponse(String currency, String perEuro) {}

    public record RateList(List<RateResponse> data, String asOf) {}

    @GetMapping("/v1/fx-rates")
    public RateList rates() {
        return new RateList(
                fx.rates().stream()
                        .map(r -> new RateResponse(
                                r.currency(), r.perEuro().stripTrailingZeros().toPlainString()))
                        .toList(),
                ApiTime.format(clock.instant()));
    }

    public record QuoteRequest(
            @NotNull String fromAccountId,
            @NotNull String toAccountId,
            @jakarta.validation.constraints.Positive Long sellAmountMinor,
            @jakarta.validation.constraints.Positive Long buyAmountMinor) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QuoteResponse(
            String id,
            String fromAccountId,
            String toAccountId,
            Money sell,
            Money buy,
            String rate,
            String midRate,
            String expiresAt,
            String createdAt) {

        static QuoteResponse from(FxRepository.Quote q) {
            return new QuoteResponse(
                    PublicId.encode(PublicId.FX_QUOTE, q.id()),
                    PublicId.encode(PublicId.ACCOUNT, q.fromAccountId()),
                    PublicId.encode(PublicId.ACCOUNT, q.toAccountId()),
                    new Money(q.sellAmountMinor(), q.sellCurrency()),
                    new Money(q.buyAmountMinor(), q.buyCurrency()),
                    q.rate().stripTrailingZeros().toPlainString(),
                    q.midRate().stripTrailingZeros().toPlainString(),
                    ApiTime.format(q.expiresAt()),
                    ApiTime.format(q.createdAt()));
        }
    }

    /**
     * A quote moves nothing, so asking twice only makes two quotes: the Idempotency-Key is required on
     * every POST (conventions §6) but not stored for this one (documented exception).
     */
    @PostMapping("/v1/fx-quotes")
    @ResponseStatus(HttpStatus.CREATED)
    public QuoteResponse quote(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody QuoteRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 255) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key of 1-255 characters.");
        }
        UUID from = account(request.fromAccountId());
        UUID to = account(request.toAccountId());
        return QuoteResponse.from(
                fx.quote(CurrentUser.id(jwt), from, to, request.sellAmountMinor(), request.buyAmountMinor()));
    }

    public record ExchangeRequest(
            @NotNull @jakarta.validation.constraints.Pattern(regexp = "fxq_.+") String quoteId) {}

    @PostMapping("/v1/fx-exchanges")
    public ResponseEntity<String> exchange(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ExchangeRequest request) {
        UUID userId = CurrentUser.id(jwt);
        UUID quoteId = PublicId.decode(PublicId.FX_QUOTE, request.quoteId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such quote."));
        String hash = RequestFingerprint.of(json, "POST", "/v1/fx-exchanges", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> AccountTransactionsController.TransactionResponse.from(fx.exchange(userId, quoteId)))
                .toResponseEntity();
    }

    private static UUID account(String id) {
        return PublicId.decode(PublicId.ACCOUNT, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
    }
}
