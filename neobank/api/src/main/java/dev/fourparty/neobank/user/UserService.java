package dev.fourparty.neobank.user;

import dev.fourparty.neobank.account.AccountService;
import dev.fourparty.neobank.account.AccountStatus;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.error.Problem;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Signing up, reading and closing users. Each public method is one use case, one transaction. */
@Service
public class UserService {

    private final ApplicationEventPublisher events;

    /** bcrypt only looks at the first 72 bytes of a password; longer ones are refused, not truncated. */
    private static final int BCRYPT_MAX_BYTES = 72;

    private final UserRepository users;
    private final AccountService accounts;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    public UserService(
            UserRepository users,
            AccountService accounts,
            PasswordEncoder passwordEncoder,
            Clock clock,
            ApplicationEventPublisher events) {
        this.events = events;
        this.users = users;
        this.accounts = accounts;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
    }

    /**
     * Creates a user in PENDING_VERIFICATION. Runs inside the idempotency transaction.
     *
     * <p>Duplicate emails are caught by the database's unique constraint, not by a "does it exist?"
     * query first: two signups with the same email at the same moment would both pass such a check.
     * {@code saveAndFlush} sends the INSERT now, so the violation surfaces here and not at commit.
     */
    @Transactional(propagation = Propagation.MANDATORY) // only inside IdempotentExecutor's transaction
    public User signUp(SignUpRequest request) {
        if (request.password().getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The request has invalid fields.",
                    List.of(new Problem.FieldError("password", "must be at most 72 bytes in UTF-8")));
        }
        User user = User.pendingVerification(
                request.normalizedEmail(),
                passwordEncoder.encode(request.password()),
                request.firstName().trim(),
                request.lastName().trim(),
                request.dateOfBirth(),
                clock.instant());
        try {
            return users.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            if (violates(e, "users_email_unique")) {
                throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED, "This email already has an account.");
            }
            throw e;
        }
    }

    @Transactional(readOnly = true)
    public User get(UUID userId) {
        return users.findById(userId)
                .orElseThrow(() -> new IllegalStateException("Authenticated user " + userId + " not found"));
    }

    /**
     * Someone who can receive a transfer, by email: an ACTIVE user with at least one ACTIVE account.
     * Anyone else (unknown, pending, rejected, blocked, closed, or with no usable account) is "not
     * found", so the lookup reveals no more than whether a payable user has this email.
     */
    @Transactional(readOnly = true)
    public User findPayableByEmail(String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        return users.findByEmail(normalized)
                .filter(user -> user.status() == UserStatus.ACTIVE)
                .filter(user ->
                        accounts.list(user.id()).stream().anyMatch(account -> account.status() == AccountStatus.ACTIVE))
                .orElseThrow(() -> new ApiException(ErrorCode.USER_NOT_FOUND, "No user can be paid at this email."));
    }

    /**
     * True if every one of these users exists and is ACTIVE, and keeps their status from changing until
     * the caller's transaction ends (row locks FOR SHARE, see {@link UserRepository#lockStatuses}). For
     * operations that must not race a block or a close, such as a transfer.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockWhileActive(java.util.Collection<UUID> userIds) {
        List<String> statuses = users.lockStatuses(userIds);
        return statuses.size() == new java.util.HashSet<>(userIds).size()
                && statuses.stream().allMatch(UserStatus.ACTIVE.name()::equals);
    }

    /** For the per-request check that refuses BLOCKED and CLOSED users (ADR 0007). */
    @Transactional(readOnly = true)
    public Optional<UserStatus> statusOf(UUID userId) {
        return users.findStatusById(userId);
    }

    /**
     * Closes the user and all their accounts, in one transaction.
     *
     * <ol>
     *   <li>Guarded update of the user from ACTIVE, PENDING_VERIFICATION or REJECTED. If it updates
     *       nothing, the status changed after the request was authenticated (for example the bank blocked
     *       the user a moment ago): 409, nothing overwritten.
     *   <li>Close the accounts ({@link AccountService#closeAllForUser}): any non-empty or frozen account
     *       fails the whole close, and the rollback reopens the user too.
     * </ol>
     *
     * The user row is updated first, as the identity check's approval does (user, then account), so the
     * two never wait on each other in opposite orders (no deadlock).
     */
    @Transactional(propagation = Propagation.MANDATORY) // only inside IdempotentExecutor's transaction
    public User close(UUID userId) {
        Instant now = clock.instant();
        int updated = users.close(userId, now);
        if (updated == 0) {
            throw new ApiException(ErrorCode.USER_NOT_ACTIVE, "The user's status no longer allows closing.");
        }
        accounts.closeAllForUser(userId, now);
        // Synchronous, in this transaction: listeners (cards) act before the commit or roll it all back.
        events.publishEvent(new UserClosed(userId, now));
        return get(userId);
    }

    private static boolean violates(DataIntegrityViolationException e, String constraint) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && constraint.equals(violation.getConstraintName())) {
                return true;
            }
        }
        return false;
    }
}
