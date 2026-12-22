package dev.fourparty.processor.webhook;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Webhook endpoints, events and deliveries (V5; ADR 0034), in explicit SQL. */
@Repository
class WebhookRepository {

    private final JdbcTemplate jdbc;

    WebhookRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // --- Endpoints.

    record Endpoint(UUID id, String idempotencyKey, String url, String secret, String status, Instant createdAt) {}

    private static final String ENDPOINT_COLUMNS = "id, idempotency_key, url, secret, status, created_at";

    private static Endpoint endpoint(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Endpoint(
                rs.getObject("id", UUID.class),
                rs.getString("idempotency_key"),
                rs.getString("url"),
                rs.getString("secret"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant());
    }

    void lockKey(UUID merchantId, String key) {
        jdbc.query(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> {},
                "webhook-endpoint:" + merchantId + ":" + key);
    }

    Optional<Endpoint> endpointByKey(UUID merchantId, String key) {
        return jdbc
                .query(
                        "SELECT " + ENDPOINT_COLUMNS
                                + " FROM webhook_endpoints WHERE merchant_id = ? AND idempotency_key = ?",
                        WebhookRepository::endpoint,
                        merchantId,
                        key)
                .stream()
                .findFirst();
    }

    Optional<Endpoint> endpoint(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT " + ENDPOINT_COLUMNS + " FROM webhook_endpoints WHERE merchant_id = ? AND id = ?",
                        WebhookRepository::endpoint,
                        merchantId,
                        id)
                .stream()
                .findFirst();
    }

    List<Endpoint> endpoints(UUID merchantId) {
        return jdbc.query(
                "SELECT " + ENDPOINT_COLUMNS
                        + " FROM webhook_endpoints WHERE merchant_id = ? AND status = 'ENABLED' ORDER BY id",
                WebhookRepository::endpoint,
                merchantId);
    }

    int enabledCount(UUID merchantId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM webhook_endpoints WHERE merchant_id = ? AND status = 'ENABLED'",
                Integer.class,
                merchantId);
        return count == null ? 0 : count;
    }

    UUID insertEndpoint(UUID merchantId, String key, String url, String secret, Instant now) {
        return jdbc.queryForObject("""
                INSERT INTO webhook_endpoints (merchant_id, idempotency_key, url, secret, created_at)
                VALUES (?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, merchantId, key, url, secret, Timestamp.from(now));
    }

    /** Disables it; pending deliveries to it then fail at their next attempt. */
    /** Disables the merchant's endpoint; true also if it was disabled before (a repeated DELETE). */
    boolean disable(UUID merchantId, UUID id, Instant now) {
        jdbc.update("""
                UPDATE webhook_endpoints SET status = 'DISABLED', disabled_at = ?
                WHERE merchant_id = ? AND id = ? AND status = 'ENABLED'
                """, Timestamp.from(now), merchantId, id);
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM webhook_endpoints WHERE merchant_id = ? AND id = ?)",
                Boolean.class,
                merchantId,
                id));
    }

    // --- Events.

    /** An event and its deliveries to the merchant's enabled endpoints, in one statement (PL6b). */
    UUID insertEventWithDeliveries(UUID merchantId, String type, String object, Instant now) {
        return jdbc.queryForObject(
                """
                WITH event AS (
                    INSERT INTO webhook_events (merchant_id, type, payload, created_at)
                    VALUES (?, ?, ?::jsonb, ?) RETURNING id
                ), queued AS (
                    INSERT INTO webhook_deliveries (event_id, endpoint_id, next_attempt_at, created_at)
                    SELECT event.id, endpoint.id, ?, ?
                    FROM event, webhook_endpoints endpoint
                    WHERE endpoint.merchant_id = ? AND endpoint.status = 'ENABLED'
                )
                SELECT id FROM event
                """,
                UUID.class,
                merchantId,
                type,
                object,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now),
                merchantId);
    }

    record Event(UUID id, String type, String object, Instant createdAt) {}

    private static Event event(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Event(
                rs.getObject("id", UUID.class),
                rs.getString("type"),
                rs.getString("payload"),
                rs.getTimestamp("created_at").toInstant());
    }

    /** Newest first, older than {@code before} if given. */
    List<Event> events(UUID merchantId, UUID before, int limit) {
        return before == null
                ? jdbc.query(
                        "SELECT id, type, payload::text, created_at FROM webhook_events WHERE merchant_id = ?"
                                + " ORDER BY id DESC LIMIT ?",
                        WebhookRepository::event,
                        merchantId,
                        limit)
                : jdbc.query(
                        "SELECT id, type, payload::text, created_at FROM webhook_events WHERE merchant_id = ?"
                                + " AND id < ? ORDER BY id DESC LIMIT ?",
                        WebhookRepository::event,
                        merchantId,
                        before,
                        limit);
    }

    Optional<Event> event(UUID merchantId, UUID id) {
        return jdbc
                .query(
                        "SELECT id, type, payload::text, created_at FROM webhook_events WHERE merchant_id = ? AND id = ?",
                        WebhookRepository::event,
                        merchantId,
                        id)
                .stream()
                .findFirst();
    }

    // --- Deliveries.

    record Due(
            UUID id,
            int attempts,
            String url,
            String secret,
            boolean endpointEnabled,
            UUID eventId,
            String type,
            String object,
            Instant createdAt) {}

    /** Claims due deliveries with a lease, so two workers never send the same one at once. */
    List<Due> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.query(
                """
                UPDATE webhook_deliveries d SET next_attempt_at = ?, attempts = d.attempts + 1
                FROM webhook_endpoints w, webhook_events e
                WHERE w.id = d.endpoint_id AND e.id = d.event_id AND d.id IN (
                    SELECT id FROM webhook_deliveries
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING d.id, d.attempts, w.url, w.secret, w.status = 'ENABLED' AS enabled, e.id AS event_id,
                    e.type, e.payload::text AS payload, e.created_at
                """,
                (rs, n) -> new Due(
                        rs.getObject("id", UUID.class),
                        rs.getInt("attempts"),
                        rs.getString("url"),
                        rs.getString("secret"),
                        rs.getBoolean("enabled"),
                        rs.getObject("event_id", UUID.class),
                        rs.getString("type"),
                        rs.getString("payload"),
                        rs.getTimestamp("created_at").toInstant()),
                Timestamp.from(leaseUntil),
                Timestamp.from(now),
                limit);
    }

    /** Fenced by the claim's attempt number: a worker whose lease lapsed changes nothing. */
    void finish(Due claim, String status, Integer httpStatus, String error, Instant now) {
        jdbc.update("""
                UPDATE webhook_deliveries SET status = ?, last_status = ?, last_error = ?, finished_at = ?
                WHERE id = ? AND status = 'PENDING' AND attempts = ?
                """, status, httpStatus, error, Timestamp.from(now), claim.id(), claim.attempts());
    }

    void retryAt(Due claim, Integer httpStatus, String error, Instant at) {
        jdbc.update("""
                UPDATE webhook_deliveries SET next_attempt_at = ?, last_status = ?, last_error = ?
                WHERE id = ? AND status = 'PENDING' AND attempts = ?
                """, Timestamp.from(at), httpStatus, error, claim.id(), claim.attempts());
    }
}
