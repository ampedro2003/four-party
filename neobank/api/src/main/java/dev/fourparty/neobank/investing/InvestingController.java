package dev.fourparty.neobank.investing;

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
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Clock;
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

/** Assets, holdings, quotes and orders (N8, ADR 0041). */
@RestController
public class InvestingController {

    private final InvestingService investing;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;
    private final Clock clock;

    public InvestingController(
            InvestingService investing, IdempotentExecutor idempotency, JsonMapper json, Clock clock) {
        this.investing = investing;
        this.idempotency = idempotency;
        this.json = json;
        this.clock = clock;
    }

    public record AssetResponse(String code, String name, String kind, String price, int quantityDecimals) {}

    public record AssetList(List<AssetResponse> data, String asOf) {}

    @GetMapping("/v1/assets")
    public AssetList assets() {
        return new AssetList(
                investing.assets().stream()
                        .map(a -> new AssetResponse(
                                a.code(),
                                a.asset().name(),
                                a.asset().kind(),
                                plain(a.price()),
                                a.asset().quantityDecimals()))
                        .toList(),
                ApiTime.format(clock.instant()));
    }

    public record HoldingResponse(String asset, String quantity, Money value) {}

    public record HoldingList(List<HoldingResponse> data, String asOf) {}

    @GetMapping("/v1/holdings")
    public HoldingList holdings(@AuthenticationPrincipal Jwt jwt) {
        return new HoldingList(
                investing.holdings(CurrentUser.id(jwt)).stream()
                        .map(h -> new HoldingResponse(
                                h.asset(), plain(h.quantity()), new Money(h.valueMinor(), h.currency())))
                        .toList(),
                ApiTime.format(clock.instant()));
    }

    public record QuoteRequest(
            @NotNull @Pattern(regexp = "[A-Z]{2,5}") String asset,
            @NotNull @Pattern(regexp = "BUY|SELL") String side,
            @Positive Long amountMinor,

            @Pattern(regexp = "[0-9]{1,10}(\\.[0-9]{1,10})?")
            String quantity) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QuoteResponse(
            String id,
            String asset,
            String side,
            String quantity,
            String price,
            String midPrice,
            Money amount,
            String expiresAt,
            String createdAt) {

        static QuoteResponse from(InvestingRepository.Quote q) {
            return new QuoteResponse(
                    PublicId.encode(PublicId.INVESTMENT_QUOTE, q.id()),
                    q.asset(),
                    q.side(),
                    plain(q.quantity()),
                    plain(q.price()),
                    plain(q.midPrice()),
                    new Money(q.amountMinor(), q.currency()),
                    ApiTime.format(q.expiresAt()),
                    ApiTime.format(q.createdAt()));
        }
    }

    /**
     * A quote moves nothing, so asking twice only makes two quotes: the Idempotency-Key is required on
     * every POST (conventions §6) but not stored for this one (documented exception, as FX quotes).
     */
    @PostMapping("/v1/investment-quotes")
    @ResponseStatus(HttpStatus.CREATED)
    public QuoteResponse quote(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody QuoteRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 255) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key of 1-255 characters.");
        }
        return QuoteResponse.from(investing.quote(
                CurrentUser.id(jwt),
                request.asset(),
                request.side(),
                request.amountMinor(),
                request.quantity() == null ? null : new BigDecimal(request.quantity())));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderResponse(
            String id,
            String asset,
            String side,
            String quantity,
            String price,
            Money amount,
            String transactionId,
            String executedAt) {

        static OrderResponse from(InvestingRepository.Quote q) {
            return new OrderResponse(
                    PublicId.encode(PublicId.INVESTMENT_QUOTE, q.id()),
                    q.asset(),
                    q.side(),
                    plain(q.quantity()),
                    plain(q.price()),
                    new Money(q.amountMinor(), q.currency()),
                    q.transactionId() == null ? null : PublicId.encode(PublicId.TRANSACTION, q.transactionId()),
                    ApiTime.format(q.executedAt()));
        }
    }

    public record OrderList(List<OrderResponse> data) {}

    @GetMapping("/v1/investment-orders")
    public OrderList orders(@AuthenticationPrincipal Jwt jwt) {
        return new OrderList(investing.orders(CurrentUser.id(jwt)).stream()
                .map(OrderResponse::from)
                .toList());
    }

    public record OrderRequest(
            @NotNull @Pattern(regexp = "ivq_.+") String quoteId) {}

    @PostMapping("/v1/investment-orders")
    public ResponseEntity<String> execute(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderRequest request) {
        UUID userId = CurrentUser.id(jwt);
        UUID quoteId = PublicId.decode(PublicId.INVESTMENT_QUOTE, request.quoteId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such quote."));
        String hash = RequestFingerprint.of(json, "POST", "/v1/investment-orders", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> OrderResponse.from(investing.execute(userId, quoteId)))
                .toResponseEntity();
    }

    static String plain(BigDecimal value) {
        return value.signum() == 0 ? "0" : value.stripTrailingZeros().toPlainString();
    }
}
