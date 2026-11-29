package dev.fourparty.neobank.user;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Users, through Spring Data JPA (ADR 0004). Inserts and reads use the entity; every status change is a
 * guarded bulk update (ADR 0008):
 *
 * <pre>UPDATE users SET status = 'ACTIVE', ... WHERE id = ? AND status = 'PENDING_VERIFICATION'</pre>
 *
 * Each returns the number of rows updated. 0 means the user was no longer in the expected status
 * (someone else changed it first): the caller returns 409 or skips, and never overwrites.
 *
 * <p>{@code clearAutomatically} empties the persistence context after the update, so a later
 * {@code findById} in the same transaction reads the new row instead of a stale cached object. The cost:
 * any entity loaded earlier in the transaction becomes detached, so changes to it are no longer saved.
 * Harmless here (entities are never updated through JPA), but reload after a guarded update.
 */
public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmail(String email);

    @Query("select u.status from User u where u.id = :id")
    Optional<UserStatus> findStatusById(@Param("id") UUID id);

    /** Users still waiting for the identity check, created before {@code cutoff}, oldest first. */
    @Query(
            "select u.id from User u where u.status = PENDING_VERIFICATION and u.createdAt <= :cutoff order by u.createdAt")
    List<UUID> findPendingCreatedBefore(@Param("cutoff") Instant cutoff, Limit limit);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update User u set u.status = ACTIVE, u.verifiedAt = :now, u.updatedAt = :now
            where u.id = :id and u.status = PENDING_VERIFICATION""")
    int approve(@Param("id") UUID id, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update User u set u.status = REJECTED, u.updatedAt = :now
            where u.id = :id and u.status = PENDING_VERIFICATION""")
    int reject(@Param("id") UUID id, @Param("now") Instant now);

    /** BLOCKED users can't close themselves (a bank-side hold); CLOSED is final. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update User u set u.status = CLOSED, u.closedAt = :now, u.updatedAt = :now
            where u.id = :id and u.status in (ACTIVE, PENDING_VERIFICATION, REJECTED)""")
    int close(@Param("id") UUID id, @Param("now") Instant now);
}
