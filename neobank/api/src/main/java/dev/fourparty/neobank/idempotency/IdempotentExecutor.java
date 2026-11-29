package dev.fourparty.neobank.idempotency;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs a state-changing operation at most once per (caller, Idempotency-Key) (ADR 0011, conventions §6).
 *
 * <p>Everything happens in <b>one database transaction</b>, which this class opens:
 *
 * <ol>
 *   <li>claim the key ({@link IdempotencyKeyStore#tryClaim}); a concurrent duplicate waits here;
 *   <li>run the operation (its {@code @Transactional} methods join this transaction);
 *   <li>store its response next to the key;
 *   <li>commit: the effect and the key become visible together, or neither does.
 * </ol>
 *
 * <p>If the operation throws (a business error such as {@code EMAIL_ALREADY_REGISTERED}, or a bug), the
 * whole transaction rolls back, including the key. Only successful responses are stored; a retry of a
 * failed request runs again, which is safe because nothing of the failed attempt was committed.
 *
 * <p>If the key was already used: same request → the stored response is replayed and the operation does
 * not run; different request → {@code 422 IDEMPOTENCY_KEY_REUSED}.
 */
@Component
public class IdempotentExecutor {

    private static final int MAX_KEY_LENGTH = 255;

    private final IdempotencyKeyStore store;
    private final TransactionTemplate transaction;
    private final JsonMapper json;
    private final Clock clock;

    public IdempotentExecutor(
            IdempotencyKeyStore store, PlatformTransactionManager transactionManager, JsonMapper json, Clock clock) {
        this.store = store;
        this.transaction = new TransactionTemplate(transactionManager);
        // Pinned, not inherited: the replay relies on READ COMMITTED (the SELECT after a conflict must see
        // the row the other transaction just committed). Under REPEATABLE READ or SERIALIZABLE the
        // duplicate would get a serialization failure instead of a replay.
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
        this.clock = clock;
    }

    /**
     * Runs {@code operation} once for this caller and key, or replays its stored response.
     *
     * @param userId the caller, or null for anonymous operations (signup)
     * @param key the Idempotency-Key header (may be null: then 400)
     * @param requestHash from {@link RequestFingerprint}
     * @param successStatus the status to return (and store) when the operation succeeds
     * @param operation the work; its return value is serialized as the response body
     */
    public IdempotentResponse execute(
            UUID userId, String key, String requestHash, int successStatus, Supplier<Object> operation) {
        validate(key);
        // This class must OPEN the transaction. Joining a caller's transaction would silently change its
        // isolation and boundaries (and a caller's retry loop would run inside an aborted transaction).
        // Never REQUIRES_NEW either: that would commit the key separately from the effect.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("IdempotentExecutor must not be called inside a transaction");
        }
        IdempotentResponse response = transaction.execute(status -> {
            if (!store.tryClaim(userId, key, requestHash, clock.instant())) {
                return replay(userId, key, requestHash);
            }
            String body = json.writeValueAsString(operation.get());
            store.saveResponse(userId, key, successStatus, body);
            return new IdempotentResponse(successStatus, body, false);
        });
        if (response == null) {
            throw new IllegalStateException("Transaction returned no response");
        }
        return response;
    }

    private IdempotentResponse replay(UUID userId, String key, String requestHash) {
        IdempotencyKeyStore.StoredKey stored = store.find(userId, key)
                .orElseThrow(() -> new IllegalStateException("Key conflicted but no committed row was found"));
        if (!stored.requestHash().equals(requestHash)) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was already used for a different request. Use a new key.");
        }
        if (stored.responseStatus() == null || stored.responseBody() == null) {
            // Can't happen in N1: a committed row always has its response (see V2 migration). It becomes
            // possible only when an operation spans several transactions (409 IDEMPOTENCY_KEY_IN_PROGRESS).
            throw new IllegalStateException("Committed idempotency key without a response");
        }
        return new IdempotentResponse(stored.responseStatus(), stored.responseBody(), true);
    }

    private static void validate(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key header (a UUID is recommended).");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Idempotency-Key must be 1 to 255 characters.");
        }
    }
}
