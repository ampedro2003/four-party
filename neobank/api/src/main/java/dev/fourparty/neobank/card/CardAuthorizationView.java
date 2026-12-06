package dev.fourparty.neobank.card;

import java.util.UUID;

/**
 * What the authorizer needs to know about a card, read with the card row locked (N4 design, "Checks").
 * Carries no number and no security code.
 */
public record CardAuthorizationView(Card card, String userStatus, String accountStatus, String accountCurrency) {

    public UUID id() {
        return card.id();
    }
}
