package dev.fourparty.neobank.fundingcard;

import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.rail.CardProvider;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneOffset;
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

/**
 * The caller's funding cards (ADR 0016). Linking sends the number and CVV straight to the card provider and
 * keeps only what it returns. The number is in memory for this one request: never stored, never logged
 * (see {@link LinkRequest#toString}), never part of the idempotency hash, never returned.
 */
@RestController
public class FundingCardController {

    private final FundingCardService cards;
    private final CardProvider provider;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;
    private final Clock clock;

    public FundingCardController(
            FundingCardService cards,
            CardProvider provider,
            IdempotentExecutor idempotency,
            JsonMapper json,
            Clock clock) {
        this.cards = cards;
        this.provider = provider;
        this.idempotency = idempotency;
        this.json = json;
        this.clock = clock;
    }

    public record LinkRequest(
            @NotNull String number,
            @NotNull Integer expMonth,
            @NotNull Integer expYear,
            @NotNull String cvv) {
        @Override
        public String toString() {
            return "LinkRequest[number=<hidden>, expMonth=" + expMonth + ", expYear=" + expYear + ", cvv=<hidden>]";
        }
    }

    /** What the idempotency hash covers: the provider's fingerprint stands in for the number. */
    private record HashedLink(String fingerprint, int expMonth, int expYear) {}

    public record FundingCardResponse(
            String id, String brand, String last4, int expMonth, int expYear, String status, String createdAt) {
        static FundingCardResponse from(FundingCard card) {
            return new FundingCardResponse(
                    PublicId.encode(PublicId.FUNDING_CARD, card.id()),
                    card.brand(),
                    card.last4(),
                    card.expMonth(),
                    card.expYear(),
                    card.status(),
                    ApiTime.format(card.createdAt()));
        }
    }

    public record FundingCardList(List<FundingCardResponse> data) {}

    /**
     * Order matters: check the key is there and the card is plausible (Luhn, length, expiry) first; then
     * tokenize, <b>outside any transaction</b> (ADR 0011); then store the token inside the idempotency
     * transaction. A replay of the same key tokenizes again but stores nothing new: the provider just
     * holds an unused token, which costs nothing.
     */
    @PostMapping("/v1/funding-cards")
    public ResponseEntity<String> link(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody LinkRequest request) {
        UUID userId = CurrentUser.id(jwt);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header.");
        }
        String number = request.number().replace(" ", "");
        if (!CardNumbers.isValid(number)) {
            throw new ApiException(ErrorCode.CARD_INVALID, "This isn't a valid card number.");
        }
        if (!request.cvv().matches("[0-9]{3,4}")) {
            throw new ApiException(ErrorCode.CARD_INVALID, "The security code is 3 or 4 digits.");
        }
        int month = request.expMonth();
        int year = request.expYear();
        if (month < 1 || month > 12 || year < 2000 || year > 2100) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "expMonth is 1 to 12 and expYear has four digits.");
        }
        if (YearMonth.of(year, month).isBefore(YearMonth.now(clock.withZone(ZoneOffset.UTC)))) {
            throw new ApiException(ErrorCode.CARD_EXPIRED, "This card has expired.");
        }

        CardProvider.TokenizeResult result = provider.tokenize(number, month, year, request.cvv());
        CardProvider.TokenizeResult.Tokenized tokenized = switch (result) {
            case CardProvider.TokenizeResult.Tokenized t -> t;
            case CardProvider.TokenizeResult.Refused refused ->
                throw refused.reason().equals("CARD_NOT_SUPPORTED")
                        ? new ApiException(ErrorCode.CARD_NOT_SUPPORTED, "Only Visa and Mastercard are accepted.")
                        : new ApiException(ErrorCode.CARD_INVALID, "The card's bank didn't accept this card.");
        };

        String hash = RequestFingerprint.of(
                json, "POST", "/v1/funding-cards", new HashedLink(tokenized.fingerprint(), month, year));
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> FundingCardResponse.from(cards.link(userId, tokenized, month, year)))
                .toResponseEntity();
    }

    @GetMapping("/v1/funding-cards")
    public FundingCardList list(@AuthenticationPrincipal Jwt jwt) {
        return new FundingCardList(cards.list(CurrentUser.id(jwt)).stream()
                .map(FundingCardResponse::from)
                .toList());
    }

    /** No Idempotency-Key: removing is naturally idempotent (conventions §6). */
    @DeleteMapping("/v1/funding-cards/{cardId}")
    public ResponseEntity<Void> remove(@AuthenticationPrincipal Jwt jwt, @PathVariable String cardId) {
        UUID id = PublicId.decode(PublicId.FUNDING_CARD, cardId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card."));
        cards.remove(CurrentUser.id(jwt), id);
        return ResponseEntity.noContent().build();
    }
}
