package dev.fourparty.neobank.fundingcard;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.rail.CardProvider;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Linking, listing and removing a user's funding cards. */
@Service
public class FundingCardService {

    static final int MAX_ACTIVE = 5;

    private final FundingCardRepository cards;
    private final Clock clock;

    public FundingCardService(FundingCardRepository cards, Clock clock) {
        this.cards = cards;
        this.clock = clock;
    }

    /**
     * Stores a card the provider already tokenized, inside the idempotency transaction (MANDATORY). The
     * provider call happened before, outside any transaction (ADR 0011); only its token and display data
     * reach this method. The user row is locked first so the limit holds; a card already linked is caught
     * by the unique index on the fingerprint.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public FundingCard link(UUID userId, CardProvider.TokenizeResult.Tokenized tokenized, int expMonth, int expYear) {
        cards.lockUser(userId);
        if (cards.countActive(userId) >= MAX_ACTIVE) {
            throw new ApiException(ErrorCode.TOO_MANY_FUNDING_CARDS, "At most " + MAX_ACTIVE + " cards can be linked.");
        }
        try {
            return cards.saveAndFlush(FundingCard.active(
                    userId,
                    tokenized.token(),
                    tokenized.fingerprint(),
                    tokenized.brand(),
                    tokenized.last4(),
                    expMonth,
                    expYear,
                    clock.instant()));
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(ErrorCode.CARD_ALREADY_LINKED, "This card is already linked.");
        }
    }

    @Transactional(readOnly = true)
    public List<FundingCard> list(UUID userId) {
        return cards.findActive(userId);
    }

    /** A card of this user that can be charged now; 404 otherwise. */
    @Transactional(readOnly = true)
    public FundingCard getActive(UUID userId, UUID cardId) {
        return cards.findOwned(cardId, userId)
                .filter(FundingCard::isActive)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card."));
    }

    /** Status REMOVED; the row stays for history and for top-ups already being charged. Repeating is harmless. */
    @Transactional
    public void remove(UUID userId, UUID cardId) {
        if (cards.findOwned(cardId, userId).isEmpty()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "No such card.");
        }
        cards.remove(cardId, userId, clock.instant());
    }
}
