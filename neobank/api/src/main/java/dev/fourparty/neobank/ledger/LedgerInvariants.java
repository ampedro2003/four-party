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
