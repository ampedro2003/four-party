package dev.fourparty.neobank.fundingcard;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Funding cards through Spring Data JPA (ADR 0004); removal is a guarded update (ADR 0008). */
public interface FundingCardRepository extends JpaRepository<FundingCard, UUID> {

    @Query("select c from FundingCard c where c.userId = :userId and c.status = 'ACTIVE' order by c.createdAt")
    List<FundingCard> findActive(@Param("userId") UUID userId);

    /** One of this user's cards, in any status. Someone else's is "not found". */
    @Query("select c from FundingCard c where c.id = :id and c.userId = :userId")
    Optional<FundingCard> findOwned(@Param("id") UUID id, @Param("userId") UUID userId);

    @Query("select count(c) from FundingCard c where c.userId = :userId and c.status = 'ACTIVE'")
    long countActive(@Param("userId") UUID userId);

    /** Serializes "link a card" per user, so the limit holds under parallel requests (as for bank accounts). */
    @Query(value = "select id from users where id = :userId for no key update", nativeQuery = true)
    Optional<UUID> lockUser(@Param("userId") UUID userId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update FundingCard c set c.status = 'REMOVED', c.removedAt = :now
            where c.id = :id and c.userId = :userId and c.status = 'ACTIVE'""")
    int remove(@Param("id") UUID id, @Param("userId") UUID userId, @Param("now") Instant now);
}
