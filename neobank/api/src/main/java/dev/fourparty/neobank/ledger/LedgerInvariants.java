package dev.fourparty.neobank.ledger;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The ledger's invariants as plain SQL (design doc, "Invariants", carried over from ledger-core). Each
 * query returns the rows that break the rule, so "empty" means it holds. Used by tests now and by the
 * system simulator (PL3) later. Read-only.
 */
@Component
public class LedgerInvariants {

    private final JdbcTemplate jdbc;

    public LedgerInvariants(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 1. Customer accounts whose cached balance differs from the sum of their entries. */
    public List<UUID> balancesNotMatchingEntries() {
        return jdbc.queryForList("""
                SELECT a.id
                FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
                WHERE a.kind = 'CUSTOMER'
                GROUP BY a.id, a.balance_minor
                HAVING a.balance_minor <> coalesce(sum(e.amount_minor), 0)
                """, UUID.class);
    }

    /** 2. Ledger transactions whose entries don't sum to zero in some currency, or that have < 2 entries. */
    public List<UUID> unbalancedTransactions() {
        return jdbc.queryForList("""
                SELECT transaction_id FROM ledger_entries
                GROUP BY transaction_id, currency
                HAVING sum(amount_minor) <> 0
                UNION
                SELECT t.id FROM ledger_transactions t LEFT JOIN ledger_entries e ON e.transaction_id = t.id
                GROUP BY t.id
                HAVING count(e.id) < 2
                """, UUID.class);
    }

    /** 3. Entries in a different currency from their account. */
    public List<UUID> entriesInTheWrongCurrency() {
        return jdbc.queryForList("""
                SELECT e.id FROM ledger_entries e JOIN accounts a ON a.id = e.account_id
                WHERE e.currency <> a.currency
                """, UUID.class);
    }

    /** 4. Customer accounts with a negative balance: allowed (forced debits, ADR 0010), but always visible. */
    public List<UUID> negativeCustomerBalances() {
        return jdbc.queryForList("SELECT id FROM accounts WHERE kind = 'CUSTOMER' AND balance_minor < 0", UUID.class);
    }

    /**
     * 5. Transfers whose record and money disagree: a TRANSFER ledger transaction without its transfers
     * row, or whose entries aren't exactly "from account out, to account in" (two entries; zero-sum then
     * makes the amounts equal); or a transfers row on a transaction that isn't a TRANSFER.
     */
    public List<UUID> transfersNotMatchingEntries() {
        return jdbc.queryForList("""
                SELECT t.id
                FROM ledger_transactions t LEFT JOIN transfers tr ON tr.transaction_id = t.id
                WHERE t.type = 'TRANSFER' AND (
                    tr.transaction_id IS NULL
                    OR (SELECT count(*) FROM ledger_entries e WHERE e.transaction_id = t.id) <> 2
                    OR NOT EXISTS (SELECT 1 FROM ledger_entries e WHERE e.transaction_id = t.id
                                   AND e.account_id = tr.from_account_id AND e.amount_minor < 0)
                    OR NOT EXISTS (SELECT 1 FROM ledger_entries e WHERE e.transaction_id = t.id
                                   AND e.account_id = tr.to_account_id AND e.amount_minor > 0))
                UNION
                SELECT tr.transaction_id
                FROM transfers tr JOIN ledger_transactions t ON t.id = tr.transaction_id
                WHERE t.type <> 'TRANSFER'
                """, UUID.class);
    }

    /**
     * 6. Withdrawals whose refund doesn't match their status: a FAILED one must have exactly one REVERSAL
     * of its debit, and any other status none.
     */
    public List<UUID> withdrawalRefundsNotMatchingStatus() {
        return jdbc.queryForList("""
                SELECT op.id
                FROM external_operations op
                WHERE op.kind = 'WITHDRAWAL'
                  AND (SELECT count(*) FROM ledger_transactions r
                       WHERE r.reverses_id = op.transaction_id AND r.type = 'REVERSAL')
                      <> CASE WHEN op.status = 'FAILED' THEN 1 ELSE 0 END
                """, UUID.class);
    }

    /**
     * 7. Money "in transit" must be exactly the withdrawals still on their way (PENDING or SUBMITTED), per
     * currency: each request moved +x in, and settling or refunding moved it out again. Returns how far
     * off it is (0 when it holds).
     */
    public long inTransitDifference(String currency) {
        Long open = jdbc.queryForObject("""
                SELECT coalesce(sum(amount_minor), 0) FROM external_operations
                WHERE kind = 'WITHDRAWAL' AND status IN ('PENDING', 'SUBMITTED') AND currency = ?
                """, Long.class, currency);
        return internalBalance("BANK_OUT_IN_TRANSIT_" + currency) - (open == null ? 0 : open);
    }

    /**
     * 8. Our money at the external bank must match what the operations say happened there: +x for every
     * withdrawal that settled and stayed (COMPLETED; a RETURNED one came back, net zero), −x for every
     * incoming transfer. Returns how far off it is (0 when it holds).
     */
    public long externalBankDifference(String currency) {
        Long expected = jdbc.queryForObject("""
                SELECT coalesce(sum(CASE WHEN kind = 'WITHDRAWAL' THEN amount_minor ELSE -amount_minor END), 0)
                FROM external_operations
                WHERE kind IN ('WITHDRAWAL', 'INCOMING_TRANSFER') AND status = 'COMPLETED' AND currency = ?
                """, Long.class, currency);
        return internalBalance("EXTERNAL_BANK_" + currency) - (expected == null ? 0 : expected);
    }

    /**
     * 10. What the card provider owes us must match the approved card top-ups: the internal account is
     * debited x for each COMPLETED one, so its balance plus their sum is 0. Returns how far off it is.
     */
    public long cardProviderDifference(String currency) {
        Long approved = jdbc.queryForObject("""
                SELECT coalesce(sum(amount_minor), 0) FROM external_operations
                WHERE kind = 'CARD_TOP_UP' AND status = 'COMPLETED' AND currency = ?
                """, Long.class, currency);
        return internalBalance("CARD_PROVIDER_" + currency) + (approved == null ? 0 : approved);
    }

    /**
     * 11. The card holds account holds exactly the APPROVED (not yet cleared or released) authorizations
     * (ADR 0019). Returns how far off it is.
     */
    public long cardHoldsDifference(String currency) {
        Long held = jdbc.queryForObject("""
                SELECT coalesce(sum(amount_minor), 0) FROM card_authorizations
                WHERE status = 'APPROVED' AND currency = ?
                """, Long.class, currency);
        return internalBalance("CARD_HOLDS_" + currency) - (held == null ? 0 : held);
    }

    /**
     * 12. Every approved or reversed authorization's hold is a CARD_PAYMENT taking exactly its amount
     * from its account; every reversed one's release is a CARD_PAYMENT_REVERSAL of that hold giving it
     * back. Returns the authorizations that don't match.
     */
    public List<UUID> authorizationsNotMatchingLedger() {
        return jdbc.queryForList("""
                SELECT a.id FROM card_authorizations a
                WHERE a.status <> 'DECLINED' AND NOT EXISTS (
                    SELECT 1 FROM ledger_transactions t JOIN ledger_entries e ON e.transaction_id = t.id
                    WHERE t.id = a.hold_transaction_id AND t.type = 'CARD_PAYMENT'
                      AND e.account_id = a.account_id AND e.amount_minor = -a.amount_minor)
                UNION
                SELECT a.id FROM card_authorizations a
                WHERE a.status IN ('REVERSED', 'EXPIRED') AND NOT EXISTS (
                    SELECT 1 FROM ledger_transactions t JOIN ledger_entries e ON e.transaction_id = t.id
                    WHERE t.id = a.release_transaction_id AND t.type = 'CARD_PAYMENT_REVERSAL'
                      AND t.reverses_id = a.hold_transaction_id
                      AND e.account_id = a.account_id AND e.amount_minor = a.amount_minor)
                """, UUID.class);
    }

    /**
     * 13. What we owe the network (N5): NETWORK_SETTLEMENT is credited with every matched sale, debited
     * with every matched refund (ADR 0033) and with every settlement report's gross (signed), and by
     * nothing else. Returns how far off it is.
     * (Whether a report's lines match our clearing is reconciliation's job, not this invariant's.)
     */
    public long networkSettlementDifference(String currency) {
        Long open = jdbc.queryForObject("""
                SELECT (SELECT coalesce(sum(CASE WHEN type = 'REFUND' THEN -amount_minor ELSE amount_minor END), 0)
                        FROM card_clearings WHERE outcome <> 'UNMATCHED' AND currency = ?)
                     + (SELECT coalesce(sum(CASE WHEN type = 'REPRESENTMENT' THEN amount_minor ELSE -amount_minor END), 0)
                        FROM card_dispute_postings WHERE currency = ?)
                     - (SELECT coalesce(sum(gross_minor), 0) FROM settlement_reports WHERE currency = ?)
                """, Long.class, currency, currency, currency);
        return internalBalance("NETWORK_SETTLEMENT_" + currency) - (open == null ? 0 : open);
    }

    /**
     * 14. Every cleared authorization's clearing posting credits the network with exactly the cleared
     * amount, and takes it from where its outcome says: the hold (FROM_HOLD), the customer (LATE) or
     * card losses (LATE_CLOSED). Returns the authorizations that don't match.
     */
    public List<UUID> clearingsNotMatchingLedger() {
        return jdbc.queryForList("""
                SELECT a.id FROM card_authorizations a
                JOIN card_clearings c ON c.authorization_id = a.id AND c.type = 'SALE'
                WHERE NOT EXISTS (
                    SELECT 1 FROM ledger_entries e JOIN accounts acc ON acc.id = e.account_id
                    WHERE e.transaction_id = a.clearing_transaction_id
                      AND acc.internal_code = 'NETWORK_SETTLEMENT_' || a.currency
                      AND e.amount_minor = a.cleared_amount_minor)
                   OR NOT EXISTS (
                    SELECT 1 FROM ledger_entries e JOIN accounts acc ON acc.id = e.account_id
                    WHERE e.transaction_id = a.clearing_transaction_id
                      AND e.amount_minor = -a.cleared_amount_minor
                      AND CASE c.outcome
                          WHEN 'FROM_HOLD' THEN acc.internal_code = 'CARD_HOLDS_' || a.currency
                          WHEN 'LATE' THEN acc.id = a.account_id
                          WHEN 'LATE_CLOSED' THEN acc.internal_code = 'CARD_LOSSES_' || a.currency
                          ELSE false END)
                   OR NOT EXISTS (SELECT 1 FROM ledger_transactions t
                                  WHERE t.id = a.clearing_transaction_id AND t.type = 'CARD_CLEARING')
                """, UUID.class);
    }

    /**
     * 15. Every applied refund (ADR 0033) is one CARD_REFUND posting that takes its amount from what we
     * owe the network and gives it to the customer (REFUND) or to unapplied refunds (REFUND_CLOSED), and
     * an authorization's refunds never total more than its sale. Returns the clearing ids that don't.
     */
    public List<String> refundsNotMatchingLedger() {
        return jdbc.queryForList("""
                SELECT c.clearing_id FROM card_clearings c JOIN card_authorizations a ON a.id = c.authorization_id
                WHERE c.type = 'REFUND' AND c.outcome <> 'UNMATCHED' AND (
                    NOT EXISTS (SELECT 1 FROM ledger_transactions t
                                WHERE t.id = c.transaction_id AND t.type = 'CARD_REFUND')
                    OR NOT EXISTS (
                        SELECT 1 FROM ledger_entries e JOIN accounts acc ON acc.id = e.account_id
                        WHERE e.transaction_id = c.transaction_id AND e.amount_minor = -c.amount_minor
                          AND acc.internal_code = 'NETWORK_SETTLEMENT_' || c.currency)
                    OR NOT EXISTS (
                        SELECT 1 FROM ledger_entries e JOIN accounts acc ON acc.id = e.account_id
                        WHERE e.transaction_id = c.transaction_id AND e.amount_minor = c.amount_minor
                          AND CASE c.outcome
                              WHEN 'REFUND' THEN acc.id = a.account_id
                              ELSE acc.internal_code = 'UNAPPLIED_REFUNDS_' || c.currency END)
                    OR a.cleared_amount_minor IS NULL
                    OR (SELECT sum(r.amount_minor) FROM card_clearings r
                        WHERE r.authorization_id = a.id AND r.type = 'REFUND' AND r.outcome <> 'UNMATCHED')
                       > a.cleared_amount_minor)
                """, String.class);
    }

    /**
     * 16. Every dispute posting (N6) moves exactly its amount between the network and the customer (or,
     * for a closed account, UNAPPLIED_REFUNDS / CARD_LOSSES), in the right direction, and a dispute never
     * credits more than it debits back plus its amount once per credit step. Returns the dispute ids.
     */
    public List<UUID> disputesNotMatchingLedger() {
        return jdbc.queryForList("""
                SELECT p.dispute_id FROM card_dispute_postings p
                JOIN card_disputes d ON d.id = p.dispute_id
                JOIN card_authorizations a ON a.id = d.authorization_id
                WHERE NOT EXISTS (
                    SELECT 1 FROM ledger_entries e JOIN accounts acc ON acc.id = e.account_id
                    WHERE e.transaction_id = p.transaction_id
                      AND acc.internal_code = 'NETWORK_SETTLEMENT_' || p.currency
                      AND e.amount_minor = CASE WHEN p.type = 'REPRESENTMENT' THEN p.amount_minor ELSE -p.amount_minor END)
                   OR NOT EXISTS (
                    SELECT 1 FROM ledger_entries e JOIN accounts acc ON acc.id = e.account_id
                    WHERE e.transaction_id = p.transaction_id
                      AND e.amount_minor = CASE WHEN p.type = 'REPRESENTMENT' THEN -p.amount_minor ELSE p.amount_minor END
                      AND CASE WHEN NOT p.closed_account THEN acc.id = a.account_id
                               WHEN p.type = 'REPRESENTMENT' THEN acc.internal_code = 'CARD_LOSSES_' || p.currency
                               ELSE acc.internal_code = 'UNAPPLIED_REFUNDS_' || p.currency END)
                   OR p.amount_minor <> d.amount_minor
                """, UUID.class);
    }

    /** 9. Operations with the external bank for longer than {@code olderThan}: reported for a human (ADR 0014). */
    public List<UUID> stuckSubmittedOperations(java.time.Duration olderThan) {
        return jdbc.queryForList(
                "SELECT id FROM external_operations WHERE status = 'SUBMITTED' AND updated_at < now() - ?::interval",
                UUID.class,
                olderThan.toSeconds() + " seconds");
    }

    /** An internal account's balance: never cached, always the sum of its entries (ADR 0009). */
    public long internalBalance(String internalCode) {
        Long balance = jdbc.queryForObject("""
                SELECT coalesce(sum(e.amount_minor), 0)
                FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
                WHERE a.kind = 'INTERNAL' AND a.internal_code = ?
                """, Long.class, internalCode);
        return balance == null ? 0 : balance;
    }
}
