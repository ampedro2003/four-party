package dev.fourparty.processor.settlement;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The merchant ledger (V4; ADR 0031): double-entry, append-only, zero-sum per transaction (the
 * database enforces all three). Amounts are signed: positive credits, negative debits.
 */
@Repository
class Ledger {

    private final JdbcTemplate jdbc;

    Ledger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Entry(UUID accountId, long amountMinor, String currency) {}

    /** Whether we settle in this currency at all (its settlement bank account exists). */
    boolean settlesIn(String currency) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ledger_accounts WHERE internal_code = ?)",
                Boolean.class,
                "SETTLEMENT_BANK_" + currency));
    }

    UUID internal(String code) {
        return jdbc.queryForList("SELECT id FROM ledger_accounts WHERE internal_code = ?", UUID.class, code).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No ledger account " + code));
    }

    /** The merchant's account in this currency, opened the first time it is needed. */
    UUID merchant(UUID merchantId, String currency) {
        jdbc.update("""
                INSERT INTO ledger_accounts (kind, merchant_id, currency) VALUES ('MERCHANT', ?, ?)
                ON CONFLICT (merchant_id, currency) DO NOTHING
                """, merchantId, currency);
        return jdbc.queryForObject(
                "SELECT id FROM ledger_accounts WHERE merchant_id = ? AND currency = ?",
                UUID.class,
                merchantId,
                currency);
    }

    /** Posts one transaction; zero entries are left out. */
    UUID post(String type, String description, List<Entry> entries, Instant now) {
        UUID id = jdbc.queryForObject(
                "INSERT INTO ledger_transactions (type, description, created_at) VALUES (?, ?, ?) RETURNING id",
                UUID.class,
                type,
                description,
                Timestamp.from(now));
        for (Entry e : entries) {
            if (e.amountMinor() != 0) {
                jdbc.update(
                        "INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency, created_at)"
                                + " VALUES (?, ?, ?, ?, ?)",
                        id,
                        e.accountId(),
                        e.amountMinor(),
                        e.currency(),
                        Timestamp.from(now));
            }
        }
        return id;
    }

    long balance(UUID accountId) {
        Long balance = jdbc.queryForObject(
                "SELECT coalesce(sum(amount_minor), 0) FROM ledger_entries WHERE account_id = ?",
                Long.class,
                accountId);
        return balance == null ? 0 : balance;
    }
}
