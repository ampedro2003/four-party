package dev.fourparty.neobank.ledger;

import dev.fourparty.neobank.user.User;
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

    /**
     * An entry as an account's history shows it. For a transfer, also the other user (the recipient
     * if this account sent it, the sender if it received it) and the note; otherwise those are null.
     */
    public record HistoryEntry(
            UUID entryId,
            UUID transactionId,
            String type,
            String description,
            long amountMinor,
            String currency,
            Instant createdAt,
            UUID counterpartyUserId,
            String counterpartyName,
            String note,
            UUID operationId,
            String operationStatus,
            UUID cardId,
            String cardLast4,
            String cardMcc,
            String cardPaymentStatus,
            UUID disputeId,
            String disputeStatus) {}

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

    /** Forced credit (refunds, returns): any customer account that isn't CLOSED. Returns 0 if it is. */
    public int forceCredit(UUID accountId, long amountMinor, Instant now) {
        return jdbc.update("""
                UPDATE accounts SET balance_minor = balance_minor + ?, updated_at = ?
                WHERE id = ? AND kind = 'CUSTOMER' AND status <> 'CLOSED'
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

    public UUID insertTransaction(TransactionType type, String description, UUID reversesId, Instant now) {
        UUID id = jdbc.queryForObject(
                "INSERT INTO ledger_transactions (type, description, reverses_id, created_at)"
                        + " VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class,
                type.name(),
                description,
                reversesId,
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

    /** What only a transfer has: which account sent, which received, and the note. Same transaction. */
    public void insertTransfer(UUID transactionId, UUID fromAccountId, UUID toAccountId, String note, Instant now) {
        jdbc.update(
                "INSERT INTO transfers (transaction_id, from_account_id, to_account_id, note, created_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                transactionId,
                fromAccountId,
                toAccountId,
                note,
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

    /**
     * For a transfer, the counterparty is the owner of the transfer's <i>other</i> account: the to
     * account when this entry is on the from account, and the other way round. Other transactions have
     * no transfers row, so those columns are NULL. Both joins are on primary keys.
     */
    private static final String HISTORY_SELECT = """
            SELECT e.id AS entry_id, e.transaction_id, t.type, t.description, e.amount_minor, e.currency, e.created_at,
                   tr.note, cu.id AS counterparty_user_id,
                   cu.first_name AS counterparty_first_name, cu.last_name AS counterparty_last_name,
                   op.id AS operation_id, op.status AS operation_status,
                   coalesce(ah.card_id, ar.card_id, ac.card_id, af.card_id, ad.card_id) AS card_id, crd.last4 AS card_last4,
                   coalesce(ah.mcc, ar.mcc, ac.mcc, af.mcc, ad.mcc) AS card_mcc,
                   coalesce(ah.status, ar.status, ac.status, af.status, ad.status) AS card_payment_status,
                   pd.id AS dispute_id, pd.status AS dispute_status
            FROM ledger_entries e
            JOIN ledger_transactions t ON t.id = e.transaction_id
            LEFT JOIN transfers tr ON tr.transaction_id = e.transaction_id
            LEFT JOIN accounts ca ON ca.id = CASE WHEN e.account_id = tr.from_account_id
                                                  THEN tr.to_account_id ELSE tr.from_account_id END
            LEFT JOIN users cu ON cu.id = ca.user_id
            LEFT JOIN external_operations op ON op.transaction_id = e.transaction_id
            LEFT JOIN card_authorizations ah ON ah.hold_transaction_id = e.transaction_id
            LEFT JOIN card_authorizations ar ON ar.release_transaction_id = e.transaction_id
            LEFT JOIN card_authorizations ac ON ac.clearing_transaction_id = e.transaction_id
            LEFT JOIN card_clearings rc ON rc.transaction_id = e.transaction_id
            LEFT JOIN card_authorizations af ON af.id = rc.authorization_id
            LEFT JOIN card_dispute_postings dp ON dp.transaction_id = e.transaction_id
            LEFT JOIN card_disputes dd ON dd.id = dp.dispute_id
            LEFT JOIN card_authorizations ad ON ad.id = dd.authorization_id
            LEFT JOIN cards crd ON crd.id = coalesce(ah.card_id, ar.card_id, ac.card_id, af.card_id, ad.card_id)
            LEFT JOIN card_disputes pd ON pd.authorization_id = coalesce(ah.id, ac.id, ad.id) AND pd.status <> 'REJECTED'
            """;

    private HistoryEntry historyEntry(ResultSet rs, int rowNum) throws SQLException {
        return new HistoryEntry(
                rs.getObject("entry_id", UUID.class),
                rs.getObject("transaction_id", UUID.class),
                rs.getString("type"),
                rs.getString("description"),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("counterparty_user_id", UUID.class),
                counterpartyName(rs),
                rs.getString("note"),
                rs.getObject("operation_id", UUID.class),
                rs.getString("operation_status"),
                rs.getObject("card_id", UUID.class),
                rs.getString("card_last4"),
                rs.getString("card_mcc"),
                rs.getString("card_payment_status"),
                rs.getObject("dispute_id", UUID.class),
                rs.getString("dispute_status"));
    }

    private static String counterpartyName(ResultSet rs) throws SQLException {
        String first = rs.getString("counterparty_first_name");
        return first == null ? null : User.displayName(first, rs.getString("counterparty_last_name"));
    }
}
