package dev.fourparty.neobank.user;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The mocked identity check: who is approved, who is rejected, and that decisions never overwrite. */
@IntegrationTest
class VerificationJobTest {

    @LocalServerPort
    int port;

    @Autowired
    TestUsers users;

    @Autowired
    VerificationJob job;

    @Autowired
    UserRepository userRepository;

    @Autowired
    JdbcTemplate jdbc;

    ApiClient api;

    /** Guarded updates are repository writes: like in production, they need a transaction. */
    TransactionTemplate inTransaction;

    @Autowired
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        inTransaction = new TransactionTemplate(transactionManager);
    }

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
    }

    @Test
    void approvesAnAdultAndRecordsWhen() {
        TestUsers.CreatedUser user = users.pending(api);

        assertThat(job.decide(user.id())).isEqualTo(VerificationJob.Outcome.APPROVED);

        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.ACTIVE);
        assertThat(userRepository.findById(user.id()).orElseThrow().verifiedAt())
                .isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE user_id = ?", Integer.class, user.id()))
                .as("approval opens the EUR account in the same transaction")
                .isEqualTo(1);
    }

    @Test
    void approvesSomeoneWhoTurns18Today() {
        LocalDate eighteenToday = today().minusYears(18);
        TestUsers.CreatedUser user = users.signUpAndLogIn(api, "Silva", eighteenToday);

        assertThat(job.decide(user.id())).isEqualTo(VerificationJob.Outcome.APPROVED);
    }

    @Test
    void rejectsSomeoneWhoTurns18Tomorrow() {
        LocalDate eighteenTomorrow = today().minusYears(18).plusDays(1);
        TestUsers.CreatedUser user = users.signUpAndLogIn(api, "Silva", eighteenTomorrow);

        assertThat(job.decide(user.id())).isEqualTo(VerificationJob.Outcome.REJECTED);
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.REJECTED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE user_id = ?", Integer.class, user.id()))
                .isZero();
    }

    @Test
    void rejectsTheDemoLastName() {
        TestUsers.CreatedUser user = users.signUpAndLogIn(api, "Reject", LocalDate.of(1980, 1, 1));

        assertThat(job.decide(user.id())).isEqualTo(VerificationJob.Outcome.REJECTED);
    }

    @Test
    void decidesEachUserOnlyOnce() {
        TestUsers.CreatedUser user = users.pending(api);
        job.decide(user.id());

        assertThat(job.decide(user.id())).isEqualTo(VerificationJob.Outcome.SKIPPED);
    }

    @Test
    void waitsForTheConfiguredDelayBeforeDeciding() {
        TestUsers.CreatedUser user = users.pending(api);
        Instant createdAt = userRepository.findById(user.id()).orElseThrow().createdAt();

        job.decidePendingCreatedBefore(createdAt.minusMillis(1));
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.PENDING_VERIFICATION);

        job.decidePendingCreatedBefore(createdAt);
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.ACTIVE);
    }

    @Test
    void theApprovalIsGuardedSoItCannotOverwriteAConcurrentChange() {
        // Simulates the race the guard exists for: the status changes between the job reading the user
        // and its UPDATE. The guarded UPDATE must update nothing.
        TestUsers.CreatedUser user = users.pending(api);
        jdbc.update("UPDATE users SET status = 'CLOSED', closed_at = now() WHERE id = ?", user.id());

        Integer updated = inTransaction.execute(status -> userRepository.approve(user.id(), Instant.now()));

        assertThat(updated).isZero();
        assertThat(userRepository.findStatusById(user.id())).hasValue(UserStatus.CLOSED);
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }
}
