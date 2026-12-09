package dev.fourparty.neobank.account;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Accounts, through Spring Data JPA: inserts, reads and guarded status updates (ADR 0004, ADR 0008).
 * Balances are never written here; the ledger changes them with explicit SQL (PR 4).
 */
public interface AccountRepository extends JpaRepository<Account, UUID> {

    @Query("select a from Account a where a.userId = :userId and a.kind = CUSTOMER order by a.createdAt")
    List<Account> findCustomerAccounts(@Param("userId") UUID userId);

    /** One of this user's accounts. Someone else's account is "not found", same as a missing one. */
    @Query("select a from Account a where a.id = :id and a.userId = :userId and a.kind = CUSTOMER")
    Optional<Account> findCustomerAccount(@Param("id") UUID id, @Param("userId") UUID userId);

    @Query("select a from Account a where a.iban = :iban and a.kind = CUSTOMER")
    Optional<Account> findCustomerAccountByIban(@Param("iban") String iban);

    /**
     * True while money for one of the user's accounts is still on its way: an external operation the
     * worker is still watching ({@code next_attempt_at} set), or a card payment still held (N4: its
     * release would need an open account). Read after the guarded close, so a withdrawal or payment
     * committed a moment earlier is seen.
     */
    @Query(value = """
                    select exists (select 1 from external_operations where user_id = :userId and next_attempt_at is not null)
                        or exists (select 1 from card_authorizations ca join accounts a on a.id = ca.account_id
                                   where a.user_id = :userId and ca.status = 'APPROVED')
                    """, nativeQuery = true)
    boolean hasOperationsInProgress(@Param("userId") UUID userId);

    /** Whether the user still holds any asset (N8): those must be sold before closing. */
    @Query(
            value = "select exists (select 1 from holdings where user_id = :userId and quantity > 0)",
            nativeQuery = true)
    boolean hasHoldings(@Param("userId") UUID userId);

    /** The next 11-digit account number for an IBAN. A sequence never hands out a number twice. */
    @Query(value = "select nextval('account_number_seq')", nativeQuery = true)
    long nextAccountNumber();

    /**
     * Closes every ACTIVE, empty account of the user, as one guarded update. The balance condition is
     * part of the UPDATE, not a separate check before it: if a top-up is changing a balance at the same
     * moment, Postgres makes this statement wait for that row and then re-checks the condition against
     * the committed balance, so a non-empty account can never be closed. (READ COMMITTED re-evaluates
     * the WHERE clause on rows that changed while the UPDATE waited.)
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Account a set a.status = CLOSED, a.closedAt = :now, a.updatedAt = :now
            where a.userId = :userId and a.kind = CUSTOMER and a.status = ACTIVE and a.balanceMinor = 0""")
    int closeEmptyActiveAccounts(@Param("userId") UUID userId, @Param("now") Instant now);

    /** The user's accounts that are still open: what stopped a close. */
    @Query("select a from Account a where a.userId = :userId and a.kind = CUSTOMER and a.status <> CLOSED")
    List<Account> findOpenCustomerAccounts(@Param("userId") UUID userId);
}
