package dev.fourparty.neobank.bankaccount;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.UuidGenerator;

/**
 * One of a user's accounts at another bank, to withdraw to (table {@code bank_accounts}). Created and read
 * through JPA, never updated through it: every column is {@code updatable = false}, and removing is a
 * guarded update in {@link BankAccountRepository} (ADR 0008).
 */
@Entity
@Table(name = "bank_accounts")
public class BankAccount {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    @Column(updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(nullable = false, updatable = false)
    private String iban;

    @Column(name = "holder_name", nullable = false, updatable = false)
    private String holderName;

    /** ACTIVE or REMOVED. */
    @Column(nullable = false, updatable = false)
    private String status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "removed_at", updatable = false)
    private Instant removedAt;

    protected BankAccount() {} // for JPA

    public static BankAccount active(UUID userId, String iban, String holderName, Instant now) {
        BankAccount account = new BankAccount();
        account.userId = userId;
        account.iban = iban;
        account.holderName = holderName;
        account.status = "ACTIVE";
        account.createdAt = now;
        return account;
    }

    public UUID id() {
        return id;
    }

    public UUID userId() {
        return userId;
    }

    public String iban() {
        return iban;
    }

    public String holderName() {
        return holderName;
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
