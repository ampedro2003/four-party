package dev.fourparty.processor.terminal;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import dev.fourparty.processor.merchant.Merchant;
import dev.fourparty.processor.payment.NetworkClient;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Saved cards (ADR 0042). Saving asks the network for a token, outside any transaction, and keeps
 * only the token: if the network doesn't answer, the payment stands and the card just isn't saved.
 */
@Service
public class SavedCardService {

    private static final Logger log = LoggerFactory.getLogger(SavedCardService.class);

    private final SavedCardRepository cards;
    private final NetworkClient network;
    private final Clock clock;

    SavedCardService(SavedCardRepository cards, NetworkClient network, Clock clock) {
        this.cards = cards;
        this.network = network;
        this.clock = clock;
    }

    /**
     * Saves the card that paid {@code paymentId} for this customer. The payment id is the token
     * request's id, so a retry gets the same token and the same row.
     */
    Optional<SavedCard> save(
            Merchant merchant, String customerRef, UUID paymentId, String pan, int expMonth, int expYear) {
        Optional<SavedCard> saved = cards.findByPayment(paymentId);
        if (saved.isPresent()) {
            return saved;
        }
        Optional<NetworkClient.NetworkToken> token = network.provisionToken("pay-" + paymentId, pan, expMonth, expYear);
        if (token.isEmpty()) {
            log.warn("Payment {} was approved, but its card wasn't saved: no token from the network", paymentId);
            return Optional.empty();
        }
        NetworkClient.NetworkToken t = token.get();
        return Optional.of(cards.insert(
                merchant.id(),
                customerRef,
                t.id(),
                t.token(),
                t.last4(),
                t.expMonth(),
                t.expYear(),
                paymentId,
                clock.instant()));
    }

    public List<SavedCard> list(Merchant merchant, String customerRef) {
        return cards.active(merchant.id(), customerRef);
    }

    /**
     * A customer's active card, for paying in their checkout session; for {@code replay} of an attempt
     * that already paid with it, the card even if deleted since (the answer must be the one given).
     */
    Optional<SavedCard> usable(UUID merchantId, String customerRef, UUID id, boolean replay) {
        return cards.find(id)
                .filter(c -> c.merchantId().equals(merchantId))
                .filter(c -> c.customerRef().equals(customerRef))
                .filter(c -> replay || c.status().equals("ACTIVE"));
    }

    /**
     * Deletes the card: the network first (so the token can't pay), then here. If the network doesn't
     * answer, nothing changes and the merchant tries again. Deleting a deleted card answers the same.
     */
    public SavedCard delete(Merchant merchant, UUID id) {
        SavedCard card = cards.find(id)
                .filter(c -> c.merchantId().equals(merchant.id()))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such saved card."));
        if (card.status().equals("DELETED")) {
            return card;
        }
        if (!network.deleteToken(card.networkTokenId())) {
            throw new ApiException(ErrorCode.NETWORK_UNAVAILABLE, "The card network did not answer; try again.");
        }
        cards.delete(id, clock.instant());
        return cards.find(id).orElseThrow();
    }
}
