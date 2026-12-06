package dev.fourparty.neobank.operation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code external_operations} in explicit SQL (ADR 0014): every status change is a guarded update, and
 * claiming work is one statement that skips rows another worker holds.
 */
@Repository
public class OperationRepository {

    private final JdbcTemplate jdbc;

    public OperationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** An operation as the worker and the API see it. */
    public record Operation(
            UUID id,
            String kind,
            String status,
            UUID userId,
            UUID accountId,
            long amountMinor,
            String currency,
            UUID bankAccountId,
            UUID fundingCardId,
            String railReference,
            String failureCode,
            UUID transactionId,
            int attempts,
            Instant lockedUntil,
            Instant createdAt,
            Instant updatedAt) {}

    /** A new withdrawal, due for the worker at once. Inside the request's transaction. */
    public UUID insertWithdrawal(
            UUID userId,
            UUID accountId,
            long amountMinor,
            String currency,
            UUID bankAccountId,
            UUID transactionId,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO external_operations
                    (kind, status, user_id, account_id, amount_minor, currency, bank_account_id, transaction_id,
                     next_attempt_at, created_at, updated_at)
                VALUES ('WITHDRAWAL', 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                userId,
                accountId,
                amountMinor,
                currency,
                bankAccountId,
                transactionId,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    /** A new card top-up, due for the worker at once. No posting yet: money moves only when approved. */
    public UUID insertCardTopUp(
            UUID userId, UUID accountId, long amountMinor, String currency, UUID fundingCardId, Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO external_operations
                    (kind, status, user_id, account_id, amount_minor, currency, funding_card_id,
                     next_attempt_at, created_at, updated_at)
                VALUES ('CARD_TOP_UP', 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """,
                UUID.class,
                userId,
                accountId,
                amountMinor,
                currency,
                fundingCardId,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    /** The card a top-up charges: its provider token and display data (also after the card was removed). */
    public record Card(String token, String brand, String last4) {
        public String label() {
            return (brand.equals("VISA") ? "Visa" : "Mastercard") + " ••" + last4;
        }
    }

    public Card card(UUID fundingCardId) {
        return jdbc.queryForObject(
                "SELECT token, brand, last4 FROM funding_cards WHERE id = ?",
                (rs, rowNum) -> new Card(rs.getString("token"), rs.getString("brand"), rs.getString("last4")),
                fundingCardId);
    }

    /**
     * Records a credited incoming transfer. Returns empty if this bank reference was already recorded:
     * the partial unique index makes a second credit of the same transfer impossible, so the caller rolls
     * back its posting.
     */
    public Optional<UUID> insertIncoming(
            UUID userId,
            UUID accountId,
            long amountMinor,
            String currency,
            String railReference,
            UUID transactionId,
            Instant now) {
        return jdbc
                .queryForList(
                        """
                INSERT INTO external_operations
                    (kind, status, user_id, account_id, amount_minor, currency, rail_reference, transaction_id,
                     created_at, updated_at)
                VALUES ('INCOMING_TRANSFER', 'COMPLETED', ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (rail_reference) WHERE kind = 'INCOMING_TRANSFER' DO NOTHING
                RETURNING id
                """,
                        UUID.class,
                        userId,
                        accountId,
                        amountMinor,
                        currency,
                        railReference,
                        transactionId,
                        Timestamp.from(now),
                        Timestamp.from(now))
                .stream()
                .findFirst();
    }

    /**
     * Claims up to {@code limit} due operations for this worker, in one statement that commits on its own.
     * {@code FOR UPDATE SKIP LOCKED} in the subquery passes over rows another worker is claiming right now
     * instead of waiting for them, and the lease ({@code locked_until}) keeps them reserved after this
     * statement commits. If the worker dies, the lease expires and the operation is due again.
     */
    public List<Operation> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE external_operations SET locked_until = ?, attempts = attempts + 1
                WHERE id IN (
                    SELECT id FROM external_operations
                    WHERE next_attempt_at <= ? AND (locked_until IS NULL OR locked_until <= ?)
                    ORDER BY next_attempt_at
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED)
                RETURNING *
                """,
                OperationRepository::operation,
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                Timestamp.from(now),
                limit);
    }

    /**
     * Moves an operation from {@code from} to {@code to}, only if it is still in {@code from}. Returns 0 if
     * it isn't (another worker got there first): the caller must then change nothing else, money included.
     * Releases the lease and sets when it is next due ({@code null}: never).
     */
    public int transition(
            UUID id,
            String from,
            String to,
            String railReference,
            String failureCode,
            Instant nextAttemptAt,
            Instant now) {
        return transition(id, from, to, railReference, failureCode, null, nextAttemptAt, now);
    }

    /** As above, also recording the posting that moved the money ({@code transactionId}, when not null). */
    public int transition(
            UUID id,
            String from,
            String to,
            String railReference,
            String failureCode,
            UUID transactionId,
            Instant nextAttemptAt,
            Instant now) {
        return jdbc.update(
                """
                UPDATE external_operations
                SET status = ?, rail_reference = coalesce(?, rail_reference), failure_code = ?,
                    transaction_id = coalesce(?, transaction_id),
                    next_attempt_at = ?, locked_until = NULL, updated_at = ?
                WHERE id = ? AND status = ?
                """,
                to,
                railReference,
                failureCode,
                transactionId,
                nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt),
                Timestamp.from(now),
                id,
                from);
    }

    /**
     * Nothing changed: try again at {@code nextAttemptAt} ({@code null}: stop watching) and release the
     * lease. Guarded by status <b>and by the lease this worker took</b>: a worker whose lease ran out and
     * was re-claimed by another must not release the other's lease (a third could then claim it too).
     */
    public int reschedule(Operation claimed, Instant nextAttemptAt) {
        return jdbc.update(
                """
                UPDATE external_operations SET next_attempt_at = ?, locked_until = NULL
                WHERE id = ? AND status = ? AND locked_until = ?
                """,
                nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt),
                claimed.id(),
                claimed.status(),
                Timestamp.from(claimed.lockedUntil()));
    }

    /** Whether an incoming transfer with this bank reference was already credited. */
    public boolean incomingExists(String railReference) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM external_operations
                               WHERE kind = 'INCOMING_TRANSFER' AND rail_reference = ?)
                """, Boolean.class, railReference));
    }

    public Optional<Operation> findOwned(UUID userId, UUID id) {
        return jdbc
                .query(
                        "SELECT * FROM external_operations WHERE id = ? AND user_id = ?",
                        OperationRepository::operation,
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    /** The IBAN and name a withdrawal goes to (also after the bank account was removed). */
    public record Destination(String iban, String holderName) {}

    public Destination destination(UUID bankAccountId) {
        return jdbc.queryForObject(
                "SELECT iban, holder_name FROM bank_accounts WHERE id = ?",
                (rs, rowNum) -> new Destination(rs.getString("iban"), rs.getString("holder_name")),
                bankAccountId);
    }

    private static Operation operation(ResultSet rs, int rowNum) throws SQLException {
        return new Operation(
                rs.getObject("id", UUID.class),
                rs.getString("kind"),
                rs.getString("status"),
                rs.getObject("user_id", UUID.class),
                rs.getObject("account_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getObject("bank_account_id", UUID.class),
                rs.getObject("funding_card_id", UUID.class),
                rs.getString("rail_reference"),
                rs.getString("failure_code"),
                rs.getObject("transaction_id", UUID.class),
                rs.getInt("attempts"),
                rs.getTimestamp("locked_until") == null
                        ? null
                        : rs.getTimestamp("locked_until").toInstant(),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
