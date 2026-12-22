package dev.fourparty.processor.merchant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Merchants and API keys, in explicit SQL (PR1 design). */
@Repository
class MerchantRepository {

    private static final String MERCHANT_COLUMNS = "id, code, name, mcc, city, country, status, created_at";

    private final JdbcTemplate jdbc;

    MerchantRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts the merchant, or does nothing if the code exists. True if it was inserted. */
    boolean insert(String code, String name, String mcc, String city, String country, Instant now) {
        return jdbc.update("""
                        INSERT INTO merchants (code, name, mcc, city, country, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (code) DO NOTHING
                        """, code, name, mcc, city, country, Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    void update(String code, String name, String mcc, String city, String country, Instant now) {
        jdbc.update("""
                UPDATE merchants SET name = ?, mcc = ?, city = ?, country = ?, updated_at = ?
                WHERE code = ? AND (name, mcc, city, country) IS DISTINCT FROM (?, ?, ?, ?)
                """, name, mcc, city, country, Timestamp.from(now), code, name, mcc, city, country);
    }

    void setStatus(String code, String status, Instant now) {
        jdbc.update(
                "UPDATE merchants SET status = ?, updated_at = ? WHERE code = ? AND status <> ?",
                status,
                Timestamp.from(now),
                code,
                status);
    }

    Optional<Merchant> find(String code) {
        return jdbc
                .query(
                        "SELECT " + MERCHANT_COLUMNS + " FROM merchants WHERE code = ?",
                        MerchantRepository::merchant,
                        code)
                .stream()
                .findFirst();
    }

    Optional<Merchant> findById(UUID id) {
        return jdbc
                .query("SELECT " + MERCHANT_COLUMNS + " FROM merchants WHERE id = ?", MerchantRepository::merchant, id)
                .stream()
                .findFirst();
    }

    /** Locks the merchant row so key creation can count active keys safely. */
    Optional<Merchant> lock(String code) {
        return jdbc
                .query(
                        "SELECT " + MERCHANT_COLUMNS + " FROM merchants WHERE code = ? FOR NO KEY UPDATE",
                        MerchantRepository::merchant,
                        code)
                .stream()
                .findFirst();
    }

    List<Merchant> list() {
        return jdbc.query("SELECT " + MERCHANT_COLUMNS + " FROM merchants ORDER BY code", MerchantRepository::merchant);
    }

    // --- API keys.

    List<ApiKey> activeKeys(UUID merchantId) {
        return jdbc.query("""
                SELECT id, name, key_prefix, created_at, last_used_at FROM api_keys
                WHERE merchant_id = ? AND revoked_at IS NULL ORDER BY name
                """, MerchantRepository::key, merchantId);
    }

    Optional<ApiKey> findActiveKey(UUID merchantId, String name) {
        return jdbc.query("""
                        SELECT id, name, key_prefix, created_at, last_used_at FROM api_keys
                        WHERE merchant_id = ? AND name = ? AND revoked_at IS NULL
                        """, MerchantRepository::key, merchantId, name).stream()
                .findFirst();
    }

    ApiKey insertKey(UUID merchantId, String name, String sha256, String prefix, Instant now) {
        return jdbc.queryForObject("""
                INSERT INTO api_keys (merchant_id, name, key_sha256, key_prefix, created_at)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, name, key_prefix, created_at, last_used_at
                """, MerchantRepository::key, merchantId, name, sha256, prefix, Timestamp.from(now));
    }

    /** Development only: replaces a named key's hash with a known key's (ADR 0024, Consequences). */
    void replaceKeyHash(UUID merchantId, String name, String sha256, String prefix) {
        jdbc.update("""
                UPDATE api_keys SET key_sha256 = ?, key_prefix = ?
                WHERE merchant_id = ? AND name = ? AND revoked_at IS NULL AND key_sha256 <> ?
                """, sha256, prefix, merchantId, name, sha256);
    }

    void revokeKey(UUID merchantId, String name, Instant now) {
        jdbc.update(
                "UPDATE api_keys SET revoked_at = ? WHERE merchant_id = ? AND name = ? AND revoked_at IS NULL",
                Timestamp.from(now),
                merchantId,
                name);
    }

    /** The active merchant owning this active key, if any. */
    Optional<KeyOwner> findByKey(String sha256) {
        return jdbc
                .query(
                        """
                        SELECT k.id AS key_id, k.last_used_at, m.id, m.code, m.name, m.mcc, m.city, m.country,
                               m.status, m.created_at
                        FROM api_keys k JOIN merchants m ON m.id = k.merchant_id
                        WHERE k.key_sha256 = ? AND k.revoked_at IS NULL AND m.status = 'ACTIVE'
                        """,
                        (rs, n) -> new KeyOwner(
                                rs.getObject("key_id", UUID.class), instant(rs, "last_used_at"), merchant(rs, n)),
                        sha256)
                .stream()
                .findFirst();
    }

    /** How stale a key's "last used" may get before it is written again. */
    static final Duration TOUCH_EVERY = Duration.ofSeconds(60);

    /** At most once a minute per key, so authenticating doesn't write on every request. */
    void touch(UUID keyId, Instant now) {
        jdbc.update("""
                UPDATE api_keys SET last_used_at = ?
                WHERE id = ? AND (last_used_at IS NULL OR last_used_at < ?)
                """, Timestamp.from(now), keyId, Timestamp.from(now.minus(TOUCH_EVERY)));
    }

    record KeyOwner(UUID keyId, Instant lastUsedAt, Merchant merchant) {}

    private static Merchant merchant(ResultSet rs, int rowNum) throws SQLException {
        return new Merchant(
                rs.getObject("id", UUID.class),
                rs.getString("code"),
                rs.getString("name"),
                rs.getString("mcc"),
                rs.getString("city"),
                rs.getString("country"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static ApiKey key(ResultSet rs, int rowNum) throws SQLException {
        return new ApiKey(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("key_prefix"),
                rs.getTimestamp("created_at").toInstant(),
                instant(rs, "last_used_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
