package dev.fourparty.neobank.user;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The rules the database enforces on its own, whatever the Java code does (new-migration skill). Each
 * test writes bad data with plain SQL and expects Postgres to refuse it.
 */
@IntegrationTest
class UsersSchemaTest {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void refusesAnEmailThatIsNotLowercase() {
        assertThatThrownBy(() -> insertUser("Ana@Example.com", "PENDING_VERIFICATION", "NULL", "NULL"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_email_lowercase");
    }

    @Test
    void refusesAnUnknownStatus() {
        assertThatThrownBy(() -> insertUser(TestUsers.uniqueEmail(), "SUSPENDED", "NULL", "NULL"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_status_valid");
    }

    @Test
    void refusesAnActiveUserWhoWasNeverVerified() {
        assertThatThrownBy(() -> insertUser(TestUsers.uniqueEmail(), "ACTIVE", "NULL", "NULL"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_verified_when_active");
    }

    @Test
    void refusesClosedWithoutClosedAtAndClosedAtWithoutClosed() {
        assertThatThrownBy(() -> insertUser(TestUsers.uniqueEmail(), "CLOSED", "NULL", "NULL"))
                .hasMessageContaining("users_closed_at_iff_closed");
        assertThatThrownBy(() -> insertUser(TestUsers.uniqueEmail(), "PENDING_VERIFICATION", "NULL", "now()"))
                .hasMessageContaining("users_closed_at_iff_closed");
    }

    @Test
    void acceptsAConsistentRow() {
        assertThatCode(() -> insertUser(TestUsers.uniqueEmail(), "ACTIVE", "now()", "NULL"))
                .doesNotThrowAnyException();
    }

    @Test
    void refusesAnIdempotencyRowWithHalfAResponse() {
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, response_status)"
                                + " VALUES (NULL, ?, 'h', 201)",
                        UUID.randomUUID().toString()))
                .hasMessageContaining("idempotency_keys_response_complete");
    }

    @Test
    void anonymousIdempotencyKeysCollideToo() {
        // NULLS NOT DISTINCT: without it, two NULL user_ids would never be "equal" and signup keys
        // would never conflict.
        String key = UUID.randomUUID().toString();
        String insert = "INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash) VALUES (NULL, ?, 'h')";
        jdbc.update(insert, key);

        assertThatThrownBy(() -> jdbc.update(insert, key))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("idempotency_keys_unique");
    }

    private void insertUser(String email, String status, String verifiedAt, String closedAt) {
        jdbc.update(
                "INSERT INTO users (email, password_hash, first_name, last_name, date_of_birth, status,"
                        + " verified_at, closed_at) VALUES (?, 'x', 'Ana', 'Silva', '1990-01-01', ?, "
                        + verifiedAt + ", " + closedAt + ")",
                email,
                status);
    }
}
