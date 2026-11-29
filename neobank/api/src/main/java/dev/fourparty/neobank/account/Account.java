package dev.fourparty.neobank.account;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.type.SqlTypes;

/**
 * An account (table {@code accounts}). Created and read through JPA, never updated through it: every
 * column is {@code updatable = false}. Status changes are guarded updates in {@link AccountRepository}.
 *
 * <p>{@code balanceMinor} is also {@code insertable = false}: the database default (0) sets it, and only
 * the ledger's explicit SQL changes it (ADR 0004). Because of that default, this entity can only create
 * CUSTOMER accounts; INTERNAL accounts (balance NULL) are created by migrations. The ArchUnit rule on {@code *Minor} fields enforces
 * this mapping.
 */
@Entity
@Table(name = "accounts")
public class Account {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    @Column(updatable = false)
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private AccountKind kind;

    @Column(name = "user_id", updatable = false)
    private UUID userId;

    @Column(name = "internal_code", updatable = false)
    private String internalCode;

    // char(3) in the database (ISO 4217 code); tell Hibernate so its schema validation agrees.
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(updatable = false)
    private String iban;

    @Column(name = "balance_minor", insertable = false, updatable = false)
    private Long balanceMinor;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private AccountStatus status;

    @Column(name = "closed_at", updatable = false)
    private Instant closedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, updatable = false)
    private Instant updatedAt;

    protected Account() {} // for JPA

    /** A new, empty customer account. */
    public static Account customer(UUID userId, String currency, String iban, Instant now) {
        Account account = new Account();
        account.kind = AccountKind.CUSTOMER;
        account.userId = userId;
        account.currency = currency;
        account.iban = iban;
        account.status = AccountStatus.ACTIVE;
        account.createdAt = now;
        account.updatedAt = now;
        return account;
    }

    public UUID id() {
        return id;
    }

    public AccountKind kind() {
        return kind;
    }

    public UUID userId() {
        return userId;
    }

    public String currency() {
        return currency;
    }

    public String iban() {
        return iban;
    }

    /** Null for internal accounts (no cached balance) and for an entity not yet re-read after insert. */
    public Long balanceMinor() {
        return balanceMinor;
    }

    public AccountStatus status() {
        return status;
    }

    public Instant closedAt() {
        return closedAt;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
