package dev.fourparty.neobank.ledger;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The ledger tables and the balance column, in explicit SQL only (ADR 0004): every statement that moves
 * money is written out here, with its locking behaviour, so it can be reviewed line by line. All methods
 * run inside the caller's transaction.
 */
@Repository
public class LedgerRepository {

    private final JdbcTemplate jdbc;

    public LedgerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What the ledger needs to know about an account before posting to it. */
    public record AccountRef(UUID id, String kind, String currency, String status) {
        boolean isCustomer() {
            return "CUSTOMER".equals(kind);
        }
    }

    /** An entry as an account's history shows it. */
    public record HistoryEntry(
            UUID entryId,
            UUID transactionId,
            String type,
            String description,
            long amountMinor,
            String currency,
            Instant createdAt) {}

    public List<AccountRef> findAccounts(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(ids.size(), "?"));
        return jdbc.query(
                "SELECT id, kind, currency, status FROM accounts WHERE id IN (" + placeholders + ")",
                (rs, rowNum) -> new AccountRef(
                        rs.getObject("id", UUID.class),
                        rs.getString("kind"),
                        rs.getString("currency"),
                        rs.getString("status")),
                ids.toArray());
    }

    public Optional<UUID> findInternalAccount(String internalCode) {
        List<UUID> ids = jdbc.queryForList(
                "SELECT id FROM accounts WHERE kind = 'INTERNAL' AND internal_code = ?", UUID.class, internalCode);
        return ids.stream().findFirst();
    }

    public Optional<String> findStatus(UUID accountId) {
        return jdbc.queryForList("SELECT status FROM accounts WHERE id = ?", String.class, accountId).stream()
                .findFirst();
    }

    // --- Balance updates (customer accounts only). Each is ONE atomic statement: the check and the
    // change can't be separated by another transaction, because Postgres locks the row for the UPDATE
    // and re-checks the WHERE clause against the latest committed row if it had to wait (READ
    // COMMITTED). No read-then-write in Java, so no lost updates (ADR 0011).

    /** Money in. Returns 1, or 0 if the account isn't an ACTIVE customer account. */
    public int credit(UUID accountId, long amountMinor, Instant now) {
        return jdbc.update("""
                UPDATE accounts SET balance_minor = balance_minor + ?, updated_at = ?
                WHERE id = ? AND kind = 'CUSTOMER' AND status = 'ACTIVE'
                """, amountMinor, Timestamp.from(now), accountId);
    }

    /**
     * Voluntary debit (ADR 0010): only if the balance covers it. Returns 0 if the account isn't ACTIVE
     * or holds less than {@code amountMinor}.
     */
    public int debitIfSufficient(UUID accountId, long amountMinor, Instant now) {
        return jdbc.update("""
                UPDATE accounts SET balance_minor = balance_minor - ?, updated_at = ?
                WHERE id = ? AND kind = 'CUSTOMER' AND status = 'ACTIVE' AND balance_minor >= ?
                """, amountMinor, Timestamp.from(now), accountId, amountMinor);
    }

    /**
     * Forced debit (ADR 0010): posts even if the balance goes negative. Refused only on a CLOSED account
     * (which the schema requires to stay at zero). Returns 0 in that case.
     */
    public int forceDebit(UUID accountId, long amountMinor, Instant now) {
        return jdbc.update("""
                UPDATE accounts SET balance_minor = balance_minor - ?, updated_at = ?
                WHERE id = ? AND kind = 'CUSTOMER' AND status <> 'CLOSED'
                """, amountMinor, Timestamp.from(now), accountId);
    }

    // --- Ledger rows (append-only; the database refuses UPDATE and DELETE).

    public UUID insertTransaction(TransactionType type, String description, Instant now) {
        UUID id = jdbc.queryForObject(
                "INSERT INTO ledger_transactions (type, description, created_at) VALUES (?, ?, ?) RETURNING id",
                UUID.class,
                type.name(),
                description,
                Timestamp.from(now));
        if (id == null) {
            throw new IllegalStateException("INSERT ... RETURNING returned no id");
        }
        return id;
    }

    public void insertEntry(UUID transactionId, Posting posting, Instant now) {
        jdbc.update(
                "INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency, created_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                transactionId,
                posting.accountId(),
                posting.amountMinor(),
                posting.currency(),
                Timestamp.from(now));
    }

    // --- History.

    /** One account's entry in one transaction, as its history shows it. */
    public Optional<HistoryEntry> findHistoryEntry(UUID accountId, UUID transactionId) {
        return jdbc
                .query(
                        HISTORY_SELECT + " WHERE e.account_id = ? AND e.transaction_id = ?",
                        this::historyEntry,
                        accountId,
                        transactionId)
                .stream()
                .findFirst();
    }

    /**
     * An account's entries, newest first, with keyset pagination: "entries strictly older than the last
     * one I saw" ({@code (created_at, id) < (cursor)}), served by the (account_id, created_at DESC, id
     * DESC) index. Unlike OFFSET, it doesn't skip or repeat rows when new entries arrive between pages.
     */
    public List<HistoryEntry> history(UUID accountId, HistoryCursor after, int limit) {
        if (after == null) {
            return jdbc.query(
                    HISTORY_SELECT + " WHERE e.account_id = ? ORDER BY e.created_at DESC, e.id DESC LIMIT ?",
                    this::historyEntry,
                    accountId,
                    limit);
        }
        return jdbc.query(
                HISTORY_SELECT
                        + " WHERE e.account_id = ? AND (e.created_at, e.id) < (?, ?)"
                        + " ORDER BY e.created_at DESC, e.id DESC LIMIT ?",
                this::historyEntry,
                accountId,
                after.createdAt(),
                after.entryId(),
                limit);
    }

    private static final String HISTORY_SELECT = """
            SELECT e.id AS entry_id, e.transaction_id, t.type, t.description, e.amount_minor, e.currency, e.created_at
            FROM ledger_entries e JOIN ledger_transactions t ON t.id = e.transaction_id
            """;

    private HistoryEntry historyEntry(ResultSet rs, int rowNum) throws SQLException {
        return new HistoryEntry(
                rs.getObject("entry_id", UUID.class),
                rs.getObject("transaction_id", UUID.class),
                rs.getString("type"),
                rs.getString("description"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
