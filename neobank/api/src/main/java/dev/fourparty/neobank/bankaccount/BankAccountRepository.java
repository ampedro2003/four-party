package dev.fourparty.neobank.bankaccount;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Linked bank accounts through Spring Data JPA (ADR 0004); removal is a guarded update (ADR 0008). */
public interface BankAccountRepository extends JpaRepository<BankAccount, UUID> {

    @Query("select b from BankAccount b where b.userId = :userId and b.status = 'ACTIVE' order by b.createdAt")
    List<BankAccount> findActive(@Param("userId") UUID userId);

    /** One of this user's bank accounts, in any status. Someone else's is "not found". */
    @Query("select b from BankAccount b where b.id = :id and b.userId = :userId")
    Optional<BankAccount> findOwned(@Param("id") UUID id, @Param("userId") UUID userId);

    @Query("select count(b) from BankAccount b where b.userId = :userId and b.status = 'ACTIVE'")
    long countActive(@Param("userId") UUID userId);

    /**
     * Locks the user's row until the transaction ends, so two "link a bank account" requests for the same
     * user run one after the other and the limit can't be passed by racing. FOR NO KEY UPDATE doesn't
     * block other transactions' foreign keys to the user (inserts that reference it), only each other.
     */
    @Query(value = "select id from users where id = :userId for no key update", nativeQuery = true)
    Optional<UUID> lockUser(@Param("userId") UUID userId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BankAccount b set b.status = 'REMOVED', b.removedAt = :now
            where b.id = :id and b.userId = :userId and b.status = 'ACTIVE'""")
    int remove(@Param("id") UUID id, @Param("userId") UUID userId, @Param("now") Instant now);
}
