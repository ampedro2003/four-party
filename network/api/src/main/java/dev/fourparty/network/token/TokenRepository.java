package dev.fourparty.network.token;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class TokenRepository {

    record Stored(
            UUID id,
            UUID acquirerId,
            String requestHash,
            String token,
            byte[] panCiphertext,
            String last4,
            int expMonth,
            int expYear,
            String status,
            Instant createdAt) {}

    private static final RowMapper<Stored> ROW = (rs, n) -> new Stored(
            rs.getObject("id", UUID.class),
            rs.getObject("acquirer_id", UUID.class),
            rs.getString("request_hash"),
            rs.getString("token"),
            rs.getBytes("pan_ciphertext"),
            rs.getString("last4"),
            rs.getInt("exp_month"),
            rs.getInt("exp_year"),
            rs.getString("status"),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    TokenRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes two provisioning requests with one request id (released at commit). */
    void lockRequest(UUID acquirerId, String requestId) {
        jdbc.queryForObject(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 7))", Object.class, acquirerId + "|" + requestId);
    }

    Optional<Stored> findByRequest(UUID acquirerId, String requestId) {
        return jdbc
                .query(
                        "SELECT * FROM network_tokens WHERE acquirer_id = ? AND request_id = ?",
                        ROW,
                        acquirerId,
                        requestId)
                .stream()
                .findFirst();
    }

    Optional<Stored> find(UUID id) {
        return jdbc.query("SELECT * FROM network_tokens WHERE id = ?", ROW, id).stream()
                .findFirst();
    }

    Optional<Stored> findByToken(String token) {
        return jdbc.query("SELECT * FROM network_tokens WHERE token = ?", ROW, token).stream()
                .findFirst();
    }

    boolean tokenTaken(String token) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT exists (SELECT 1 FROM network_tokens WHERE token = ?)", Boolean.class, token));
    }

    UUID insert(
            UUID acquirerId,
            String requestId,
            String requestHash,
            String token,
            byte[] panCiphertext,
            String binPrefix,
            String last4,
            int expMonth,
            int expYear,
            Instant now) {
        return jdbc.queryForObject(
                """
                INSERT INTO network_tokens (acquirer_id, request_id, request_hash, token, pan_ciphertext, bin_prefix,
                    last4, exp_month, exp_year, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                UUID.class,
                acquirerId,
                requestId,
                requestHash,
                token,
                panCiphertext,
                binPrefix,
                last4,
                expMonth,
                expYear,
                Timestamp.from(now));
    }

    /** Deletes it if it is still active; false if it already was deleted. */
    boolean delete(UUID id, Instant now) {
        return jdbc.update(
                        "UPDATE network_tokens SET status = 'DELETED', deleted_at = ? WHERE id = ? AND status = 'ACTIVE'",
                        Timestamp.from(now),
                        id)
                == 1;
    }
}
