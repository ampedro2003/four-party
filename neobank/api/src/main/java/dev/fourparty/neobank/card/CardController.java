package dev.fourparty.neobank.card;

import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** The caller's issued cards (N3 design; ADR 0018). */
@RestController
public class CardController {

    private final CardService cards;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;

    public CardController(CardService cards, IdempotentExecutor idempotency, JsonMapper json) {
        this.cards = cards;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record IssueRequest(String name) {}

    public record LimitsRequest(Long perPaymentMinor, Long dailyMinor) {}

    /** {@code status}: ACTIVE or FROZEN (freeze and unfreeze); CANCELLED goes through DELETE. */
    public record UpdateRequest(
            String status, String name, @Valid LimitsRequest limits, List<MerchantCategory> blockedCategories) {}

    public record Limits(long perPaymentMinor, long dailyMinor, String currency) {}

    public record CardResponse(
            String id,
            String name,
            String last4,
            int expMonth,
            int expYear,
            String status,
            Limits limits,
            List<MerchantCategory> blockedCategories,
            String accountId,
            String createdAt) {
        static CardResponse from(Card card) {
            return new CardResponse(
                    PublicId.encode(PublicId.ISSUED_CARD, card.id()),
                    card.name(),
                    card.last4(),
                    card.expMonth(),
                    card.expYear(),
                    card.status(),
                    new Limits(card.perPaymentLimitMinor(), card.dailyLimitMinor(), card.currency()),
                    card.blockedCategories(),
                    PublicId.encode(PublicId.ACCOUNT, card.accountId()),
                    ApiTime.format(card.createdAt()));
        }
    }

    public record CardList(List<CardResponse> data) {}

    public record RevealResponse(String number, int expMonth, int expYear, String cvv) {
        @Override
        public String toString() {
            return "RevealResponse[<hidden>]";
        }
    }

    @PostMapping("/v1/cards")
    public ResponseEntity<String> issue(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody IssueRequest request) {
        UUID userId = CurrentUser.id(jwt);
        String hash = RequestFingerprint.of(json, "POST", "/v1/cards", request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> CardResponse.from(cards.issue(userId, request.name())))
                .toResponseEntity();
    }

    @GetMapping("/v1/cards")
    public CardList list(@AuthenticationPrincipal Jwt jwt) {
        return new CardList(
                cards.list(CurrentUser.id(jwt)).stream().map(CardResponse::from).toList());
    }

    @GetMapping("/v1/cards/{cardId}")
    public CardResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable String cardId) {
        return CardResponse.from(cards.get(CurrentUser.id(jwt), id(cardId)));
    }

    /** Cancels for good. No Idempotency-Key: repeating it changes nothing (conventions §6). */
    @DeleteMapping("/v1/cards/{cardId}")
    public ResponseEntity<Void> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable String cardId) {
        cards.cancel(CurrentUser.id(jwt), id(cardId));
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/v1/cards/{cardId}")
    public CardResponse update(
            @AuthenticationPrincipal Jwt jwt, @PathVariable String cardId, @Valid @RequestBody UpdateRequest request) {
        LimitsRequest limits = request.limits();
        UUID userId = CurrentUser.id(jwt);
        if (request.status() != null) {
            if (!request.status().equals("ACTIVE") && !request.status().equals("FROZEN")) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "status is ACTIVE or FROZEN.");
            }
        }
        return CardResponse.from(cards.update(
                userId,
                id(cardId),
                request.status(),
                request.name(),
                limits == null ? null : limits.perPaymentMinor(),
                limits == null ? null : limits.dailyMinor(),
                request.blockedCategories()));
    }

    /** The full number and security code: never cached anywhere on the way (ADR 0018). */
    @GetMapping("/v1/cards/{cardId}/details")
    public ResponseEntity<RevealResponse> reveal(@AuthenticationPrincipal Jwt jwt, @PathVariable String cardId) {
        CardService.Revealed revealed = cards.reveal(CurrentUser.id(jwt), id(cardId));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new RevealResponse(revealed.number(), revealed.expMonth(), revealed.expYear(), revealed.cvv()));
    }

    private static UUID id(String cardId) {
        return PublicId.decode(PublicId.ISSUED_CARD, cardId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card."));
    }
}
