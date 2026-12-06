package dev.fourparty.neobank.rail.fake;

import dev.fourparty.neobank.rail.ExternalBank;
import dev.fourparty.neobank.rail.RailTimeoutException;
import dev.fourparty.neobank.rail.SandboxBank;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The fake external bank (ADR 0015). It keeps its own state in {@code fake_bank_transfers}, which nothing
 * else touches, and decides outcomes from magic values (N2 design, "Rails and their fakes"):
 *
 * <ul>
 *   <li>IBAN ending {@code 0002}: rejected at once, {@code ACCOUNT_INVALID};
 *   <li>IBAN ending {@code 0001}: settles, then comes back after {@code returnDelay}, {@code ACCOUNT_CLOSED};
 *   <li>amount ending in 13 cents: the transfer is taken, but the answer is "lost" once (a timeout), so
 *       the caller must retry with the same key and gets the original result;
 *   <li>anything else: settles after {@code settleDelay}.
 * </ul>
 *
 * Every statement here runs on its own (no surrounding transaction, like a remote system): callers must
 * not call it inside a database transaction (ADR 0011). Status moves forward lazily, when asked.
 */
@Component
public class FakeExternalBank implements ExternalBank, SandboxBank {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final FakeBankProperties properties;

    public FakeExternalBank(JdbcTemplate jdbc, Clock clock, FakeBankProperties properties) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.properties = properties;
    }

    @Override
    public SendResult send(String idempotencyKey, String iban, String name, long amountMinor, String currency) {
        Instant now = clock.instant();
        boolean rejected = iban.endsWith("0002");
        Instant settleAt = now.plus(properties.settleDelay());
        Instant returnAt = iban.endsWith("0001") ? settleAt.plus(properties.returnDelay()) : null;

        // ON CONFLICT DO NOTHING: a repeated key changes nothing and the first transfer is returned below.
        int inserted = jdbc.update(
                """
                INSERT INTO fake_bank_transfers
                    (direction, idempotency_key, iban, name, amount_minor, currency, status, failure_code,
                     settle_at, return_at, created_at)
                VALUES ('OUT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (direction, idempotency_key) DO NOTHING
                """,
                idempotencyKey,
                iban,
                name,
                amountMinor,
                currency,
                rejected ? "REJECTED" : "PENDING",
                rejected ? "ACCOUNT_INVALID" : null,
                rejected ? null : Timestamp.from(settleAt),
                returnAt == null ? null : Timestamp.from(returnAt),
                Timestamp.from(now));

        if (inserted == 1 && amountMinor % 100 == 13) {
            // The bank did the work, then the answer got lost on the way back.
            throw new RailTimeoutException("Fake bank: no answer (magic amount ending in .13)");
        }
        OutgoingTransfer transfer = outgoing(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("Transfer just recorded is missing"));
        return transfer.state() == OutgoingState.REJECTED
                ? new SendResult.Rejected(transfer.failureCode())
                : new SendResult.Accepted(transfer.reference());
    }

    @Override
    public Optional<OutgoingTransfer> outgoing(String idempotencyKey) {
        Timestamp now = Timestamp.from(clock.instant());
        // Move time forward for this transfer: PENDING → SETTLED → RETURNED when their times have come.
        jdbc.update("""
                UPDATE fake_bank_transfers SET status = 'SETTLED'
                WHERE direction = 'OUT' AND idempotency_key = ? AND status = 'PENDING' AND settle_at <= ?
                """, idempotencyKey, now);
        jdbc.update("""
                UPDATE fake_bank_transfers SET status = 'RETURNED', failure_code = 'ACCOUNT_CLOSED'
                WHERE direction = 'OUT' AND idempotency_key = ? AND status = 'SETTLED' AND return_at <= ?
                """, idempotencyKey, now);
        return jdbc
                .query(
                        "SELECT id, status, failure_code FROM fake_bank_transfers"
                                + " WHERE direction = 'OUT' AND idempotency_key = ?",
                        (rs, rowNum) -> new OutgoingTransfer(
                                rs.getObject("id", UUID.class).toString(),
                                OutgoingState.valueOf(rs.getString("status")),
                                rs.getString("failure_code")),
                        idempotencyKey)
                .stream()
                .findFirst();
    }

    @Override
    public boolean cancel(String idempotencyKey) {
        // A REJECTED placeholder holds the key: a late send then finds it (ON CONFLICT) and is refused.
        jdbc.update("""
                INSERT INTO fake_bank_transfers
                    (direction, idempotency_key, iban, name, amount_minor, currency, status, failure_code, created_at)
                VALUES ('OUT', ?, '', '', 0, 'EUR', 'REJECTED', 'CANCELLED', ?)
                ON CONFLICT (direction, idempotency_key) DO NOTHING
                """, idempotencyKey, Timestamp.from(clock.instant()));
        return outgoing(idempotencyKey)
                .map(transfer -> transfer.state() == OutgoingState.REJECTED)
                .orElseThrow(() -> new IllegalStateException("Cancelled transfer is missing"));
    }

    @Override
    public List<IncomingTransfer> incoming(int limit) {
        return jdbc.query("""
                SELECT id, iban, name, amount_minor, currency FROM fake_bank_transfers
                WHERE direction = 'IN' AND status = 'SENT'
                ORDER BY created_at, id
                LIMIT ?
                """, FakeExternalBank::incomingTransfer, limit);
    }

    @Override
    public void acknowledgeIncoming(String reference, boolean credited) {
        jdbc.update(
                "UPDATE fake_bank_transfers SET status = ? WHERE direction = 'IN' AND id = ?::uuid AND status = 'SENT'",
                credited ? "DELIVERED" : "RETURNED_TO_SENDER",
                reference);
    }

    @Override
    public String simulateIncoming(
            String idempotencyKey, String iban, String senderName, long amountMinor, String currency) {
        jdbc.update("""
                INSERT INTO fake_bank_transfers
                    (direction, idempotency_key, iban, name, amount_minor, currency, status, created_at)
                VALUES ('IN', ?, ?, ?, ?, ?, 'SENT', ?)
                ON CONFLICT (direction, idempotency_key) DO NOTHING
                """, idempotencyKey, iban, senderName, amountMinor, currency, Timestamp.from(clock.instant()));
        UUID id = jdbc.queryForObject(
                "SELECT id FROM fake_bank_transfers WHERE direction = 'IN' AND idempotency_key = ?",
                UUID.class,
                idempotencyKey);
        return String.valueOf(id);
    }

    private static IncomingTransfer incomingTransfer(ResultSet rs, int rowNum) throws SQLException {
        return new IncomingTransfer(
                rs.getObject("id", UUID.class).toString(),
                rs.getString("iban"),
                rs.getString("name"),
                rs.getLong("amount_minor"),
                rs.getString("currency"));
    }
}
