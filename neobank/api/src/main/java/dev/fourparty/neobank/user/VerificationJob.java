package dev.fourparty.neobank.user;

import dev.fourparty.neobank.account.AccountService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The mocked identity check (KYC), deliberately minimal (design doc, "Mocked identity check"). Users who
 * have waited in PENDING_VERIFICATION for {@code delay} are decided:
 *
 * <ul>
 *   <li>rejected if they are under 18 on the decision date (UTC), or their last name is "Reject" (for
 *       demos);
 *   <li>approved otherwise.
 * </ul>
 *
 * <p>Each user is decided in <b>its own transaction</b>, so one failure doesn't undo the others, and so
 * approval opens the user's EUR account (with its IBAN) in the same transaction as the status change.
 * The decision is a guarded update: if the user is no longer pending (for example they closed their profile a moment ago), it
 * updates nothing and the job moves on. Two job instances deciding the same user is therefore harmless.
 */
@Component
public class VerificationJob {

    private static final Logger log = LoggerFactory.getLogger(VerificationJob.class);
    static final String REJECT_LAST_NAME = "Reject";
    static final int MINIMUM_AGE = 18;

    private final UserRepository users;
    private final AccountService accounts;
    private final TransactionTemplate transaction;
    private final VerificationProperties properties;
    private final Clock clock;

    public VerificationJob(
            UserRepository users,
            AccountService accounts,
            PlatformTransactionManager transactionManager,
            VerificationProperties properties,
            Clock clock) {
        this.users = users;
        this.accounts = accounts;
        this.transaction = new TransactionTemplate(transactionManager);
        this.properties = properties;
        this.clock = clock;
    }

    public enum Outcome {
        APPROVED,
        REJECTED,
        /** No longer pending when we tried: someone else changed the status first. */
        SKIPPED
    }

    /** One run: decide every user that has waited at least {@code delay}. */
    public void runOnce() {
        decidePendingCreatedBefore(clock.instant().minus(properties.delay()));
    }

    /** Decides users still pending that were created at or before {@code cutoff}. */
    public void decidePendingCreatedBefore(Instant cutoff) {
        List<UUID> pending = users.findPendingCreatedBefore(cutoff, Limit.of(properties.batchSize()));
        for (UUID userId : pending) {
            try {
                Outcome outcome = decide(userId);
                log.info("Identity check for user {}: {}", userId, outcome);
            } catch (RuntimeException e) {
                // One user who can't be decided must not hold up everyone created after them.
                log.error("ALERT identity check for user {} failed; trying the others", userId, e);
            }
        }
    }

    /** Decides one user, in its own transaction. */
    public Outcome decide(UUID userId) {
        Outcome outcome = transaction.execute(status -> {
            User user = users.findById(userId).orElse(null);
            if (user == null || user.status() != UserStatus.PENDING_VERIFICATION) {
                return Outcome.SKIPPED;
            }
            Instant now = clock.instant();
            if (shouldReject(user, LocalDate.ofInstant(now, ZoneOffset.UTC))) {
                return users.reject(userId, now) == 1 ? Outcome.REJECTED : Outcome.SKIPPED;
            }
            if (users.approve(userId, now) == 0) {
                return Outcome.SKIPPED;
            }
            // Same transaction as the approval: ACTIVE with an account, or neither.
            accounts.openMainAccount(userId, now);
            return Outcome.APPROVED;
        });
        return outcome == null ? Outcome.SKIPPED : outcome;
    }

    static boolean shouldReject(User user, LocalDate decisionDate) {
        boolean underage = Period.between(user.dateOfBirth(), decisionDate).getYears() < MINIMUM_AGE;
        boolean demoReject = REJECT_LAST_NAME.equalsIgnoreCase(user.lastName());
        return underage || demoReject;
    }
}
