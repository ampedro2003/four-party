package dev.fourparty.neobank.fundingcard;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.UuidGenerator;

/**
 * A debit card at another bank that a user tops up from (table {@code funding_cards}). Holds the card
 * provider's token and display data, never the number or CVV (ADR 0016). Created and read through JPA;
 * removing is a guarded update in {@link FundingCardRepository} (ADR 0008).
 */
@Entity
@Table(name = "funding_cards")
public class FundingCard {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    @Column(updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    /** Only meaningful to the card provider; charges send this, never a number. */
    @Column(nullable = false, updatable = false)
    private String token;

    /** The provider's fingerprint: the same card always has the same one. Spots a card linked twice. */
    @Column(nullable = false, updatable = false)
    private String fingerprint;

    @Column(nullable = false, updatable = false)
    private String brand;

    @Column(nullable = false, updatable = false)
    private String last4;

    @Column(name = "exp_month", nullable = false, updatable = false)
    private short expMonth;

    @Column(name = "exp_year", nullable = false, updatable = false)
    private short expYear;

    /** ACTIVE or REMOVED. */
    @Column(nullable = false, updatable = false)
    private String status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "removed_at", updatable = false)
    private Instant removedAt;

    protected FundingCard() {} // for JPA

    public static FundingCard active(
            UUID userId,
            String token,
            String fingerprint,
            String brand,
            String last4,
            int expMonth,
            int expYear,
            Instant now) {
        FundingCard card = new FundingCard();
        card.userId = userId;
        card.token = token;
        card.fingerprint = fingerprint;
        card.brand = brand;
        card.last4 = last4;
        card.expMonth = (short) expMonth;
        card.expYear = (short) expYear;
        card.status = "ACTIVE";
        card.createdAt = now;
        return card;
    }

    public UUID id() {
        return id;
    }

    public UUID userId() {
        return userId;
    }

    public String token() {
        return token;
    }

    public String brand() {
        return brand;
    }

    public String last4() {
        return last4;
    }

    public int expMonth() {
        return expMonth;
    }

    public int expYear() {
        return expYear;
    }

    public String status() {
        return status;
    }

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }

    public Instant createdAt() {
        return createdAt;
    }
}
