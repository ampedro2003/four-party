package dev.fourparty.neobank.operation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fourparty.neobank.ApiClient;
import dev.fourparty.neobank.IntegrationTest;
import dev.fourparty.neobank.TestUsers;
import dev.fourparty.neobank.ledger.LedgerInvariants;
import dev.fourparty.neobank.rail.ExternalBank;
import dev.fourparty.neobank.web.PublicId;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Withdrawals end to end (N2 design; ADR 0014): the request, then each step of the worker against the
 * fake bank, called directly so nothing depends on timing. Every response is checked against the spec.
 */
@IntegrationTest
class WithdrawalTest {

    @LocalServerPort
    int port;

    @Autowired
    private ExternalBank bank;

    @Autowired
    TestUsers users;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    OperationWorker worker;

    @Autowired
    OperationRepository operations;

    ApiClient api;
    TestUsers.CreatedUser user;
    String accountId;

    @BeforeEach
    void setUp() {
        api = new ApiClient(port);
        user = users.active(api);
        accountId = TestUsers.mainAccountId(api, user);
        assertThat(TestUsers.topUp(
                                api, user, accountId, 10_000, UUID.randomUUID().toString())
                        .statusCode())
                .isEqualTo(201);
    }

    @AfterEach
    void moneyStillAddsUp() {
        assertThat(invariants.balancesNotMatchingEntries()).isEmpty();
        assertThat(invariants.unbalancedTransactions()).isEmpty();
        assertThat(invariants.withdrawalRefundsNotMatchingStatus()).isEmpty();
        assertThat(invariants.inTransitDifference("EUR")).isZero();
        assertThat(invariants.externalBankDifference("EUR")).isZero();
    }

    // --- The happy path, and each way it can end

    @Test
    void takesTheMoneyAtOnceThenCompletes() {
        String bank = link(Ibans.settles());

        HttpResponse<String> response = withdraw(bank, 2_500, UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(202);
        JsonNode op = ApiClient.json(response);
        assertThat(op.get("id").asString()).startsWith("op_");
        assertThat(op.get("kind").asString()).isEqualTo("WITHDRAWAL");
        assertThat(op.get("status").asString()).isEqualTo("PENDING");
        assertThat(op.get("bankAccountId").asString()).isEqualTo(bank);
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(7_500); // gone at once, not on completion

        JsonNode latest = history().get(0);
        assertThat(latest.get("type").asString()).isEqualTo("WITHDRAWAL");
        assertThat(latest.get("direction").asString()).isEqualTo("DEBIT");
        assertThat(latest.get("operation").get("status").asString()).isEqualTo("PENDING");

        String id = op.get("id").asString();
        step(id);
        assertThat(status(id)).isEqualTo("SUBMITTED");
        step(id);
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(history().get(0).get("operation").get("status").asString()).isEqualTo("COMPLETED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(7_500);
    }

    @Test
    void aRejectedWithdrawalGivesTheMoneyBack() {
        String id = idOf(withdraw(
                link(Ibans.endingWith("0002")), 3_000, UUID.randomUUID().toString()));
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(7_000);

        step(id);

        JsonNode op = operation(id);
        assertThat(op.get("status").asString()).isEqualTo("FAILED");
        assertThat(op.get("failureCode").asString()).isEqualTo("ACCOUNT_INVALID");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000);
        JsonNode refund = history().get(0);
        assertThat(refund.get("type").asString()).isEqualTo("REVERSAL");
        assertThat(refund.get("direction").asString()).isEqualTo("CREDIT");
    }

    @Test
    void aReturnedWithdrawalGivesTheMoneyBackAfterCompleting() {
        String id = idOf(withdraw(
                link(Ibans.endingWith("0001")), 1_200, UUID.randomUUID().toString()));

        step(id); // submitted
        step(id); // the bank settled and returned it before we looked: both steps are recorded

        JsonNode op = operation(id);
        assertThat(op.get("status").asString()).isEqualTo("RETURNED");
        assertThat(op.get("failureCode").asString()).isEqualTo("ACCOUNT_CLOSED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000);
        assertThat(history().get(0).get("type").asString()).isEqualTo("WITHDRAWAL_RETURN");
    }

    @Test
    void aReturnLongAfterCompletingIsStillNoticed() {
        String id = idOf(withdraw(link(Ibans.settles()), 800, UUID.randomUUID().toString()));
        step(id);
        step(id);
        assertThat(status(id)).isEqualTo("COMPLETED");

        // Later, the receiving bank sends it back (the fake bank's own state, as it would change remotely).
        jdbc.update(
                "UPDATE fake_bank_transfers SET return_at = now() WHERE direction = 'OUT' AND idempotency_key = ?",
                uuid(id).toString());
        step(id);

        assertThat(status(id)).isEqualTo("RETURNED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000);
    }

    @Test
    void stopsWatchingForAReturnAfterTheWindow() {
        String id = idOf(withdraw(link(Ibans.settles()), 800, UUID.randomUUID().toString()));
        step(id);
        step(id);
        jdbc.update("UPDATE external_operations SET updated_at = now() - interval '2 hours' WHERE id = ?", uuid(id));

        step(id);

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject(
                        "SELECT next_attempt_at IS NULL FROM external_operations WHERE id = ?",
                        Boolean.class,
                        uuid(id)))
                .isTrue();
    }

    @Test
    void aFrozenAccountStillGetsItsRefund() {
        String id = idOf(withdraw(
                link(Ibans.endingWith("0002")), 3_000, UUID.randomUUID().toString()));
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", uuid(accountId, PublicId.ACCOUNT));

        step(id);

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(
                        "SELECT balance_minor FROM accounts WHERE id = ?",
                        Long.class,
                        uuid(accountId, PublicId.ACCOUNT)))
                .isEqualTo(10_000);
        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", uuid(accountId, PublicId.ACCOUNT));
    }

    // --- Lost answers, crashed and racing workers

    @Test
    void aLostAnswerFromTheBankIsRetriedWithTheSameKeyAndSentOnce() {
        String id =
                idOf(withdraw(link(Ibans.settles()), 2_013, UUID.randomUUID().toString())); // .13: timeout once

        step(id); // the bank takes it, the answer is lost
        assertThat(status(id)).isEqualTo("PENDING");
        step(id); // asks again with the same key: the bank answers with the first result

        assertThat(status(id)).isEqualTo("SUBMITTED");
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM fake_bank_transfers WHERE direction = 'OUT' AND idempotency_key = ?",
                        Integer.class,
                        uuid(id).toString()))
                .isEqualTo(1);
    }

    @Test
    void aClaimedOperationIsLeftAloneUntilTheLeaseExpires() {
        String id = idOf(withdraw(link(Ibans.settles()), 500, UUID.randomUUID().toString()));
        Instant now = Instant.now();
        // A worker claims it and dies before doing anything.
        List<OperationRepository.Operation> claimed = operations.claimDue(now, now.plus(Duration.ofMinutes(5)), 1000);
        assertThat(claimed).extracting(OperationRepository.Operation::id).contains(uuid(id));

        worker.runOnce();
        assertThat(status(id)).isEqualTo("PENDING"); // still leased: nobody else touches it

        jdbc.update("UPDATE external_operations SET locked_until = now() - interval '1 second' WHERE id = ?", uuid(id));
        worker.runOnce();
        assertThat(status(id)).isEqualTo("SUBMITTED");
    }

    @Test
    void workersRacingOverTheSameOperationsSendEachOnceAndMoveMoneyOnce() throws Exception {
        String bank = link(Ibans.endingWith("0002")); // rejected: each one's refund must happen exactly once
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ids.add(uuid(idOf(withdraw(bank, 100, UUID.randomUUID().toString()))));
        }

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<Integer>> runs = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                runs.add(pool.submit(() -> {
                    start.await();
                    return worker.runOnce();
                }));
            }
            start.countDown();
            for (Future<Integer> run : runs) {
                run.get();
            }
        }

        for (UUID id : ids) {
            assertThat(jdbc.queryForObject("SELECT status FROM external_operations WHERE id = ?", String.class, id))
                    .isEqualTo("FAILED");
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM fake_bank_transfers WHERE direction = 'OUT' AND idempotency_key = ?",
                            Integer.class,
                            id.toString()))
                    .isEqualTo(1);
        }
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000);
    }

    @Test
    void givesUpOnlyWhenTheBankHasNoRecordOfIt() {
        String id = idOf(withdraw(link(Ibans.settles()), 700, UUID.randomUUID().toString()));
        // Never reached the bank, and older than the give-up limit.
        jdbc.update("UPDATE external_operations SET created_at = now() - interval '1 hour' WHERE id = ?", uuid(id));

        step(id);

        JsonNode op = operation(id);
        assertThat(op.get("status").asString()).isEqualTo("FAILED");
        assertThat(op.get("failureCode").asString()).isEqualTo("RAIL_UNAVAILABLE");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000);
    }

    @Test
    void aSendThatLandsAfterGivingUpIsRefusedByTheBank() {
        String id = idOf(withdraw(link(Ibans.settles()), 800, UUID.randomUUID().toString()));
        jdbc.update("UPDATE external_operations SET created_at = now() - interval '1 hour' WHERE id = ?", uuid(id));
        step(id); // gave up and refunded

        // A worker whose lease ran out was still sending: its send arrives now, with the same key.
        ExternalBank.SendResult late = bank.send(uuid(id).toString(), Ibans.settles(), "Late", 800, "EUR");

        assertThat(late).isInstanceOf(ExternalBank.SendResult.Rejected.class);
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000); // refunded once, sent never
    }

    @Test
    void anOldOperationTheBankDoesKnowIsNotGivenUp() {
        String id =
                idOf(withdraw(link(Ibans.settles()), 2_013, UUID.randomUUID().toString()));
        step(id); // the bank has it; our answer was lost
        jdbc.update("UPDATE external_operations SET created_at = now() - interval '1 hour' WHERE id = ?", uuid(id));

        step(id);

        assertThat(status(id)).isEqualTo("SUBMITTED"); // carried on, not failed: the money may have left
    }

    // --- The request's rules

    @Test
    void refusesMoreThanTheBalanceAndOutOfRangeAmounts() {
        String bank = link(Ibans.settles());
        HttpResponse<String> tooMuch = withdraw(bank, 10_001, UUID.randomUUID().toString());
        assertThat(code(tooMuch)).isEqualTo("INSUFFICIENT_FUNDS");
        for (long amount : new long[] {0, -1, 1_000_001}) {
            assertThat(code(withdraw(bank, amount, UUID.randomUUID().toString())))
                    .isEqualTo("AMOUNT_OUT_OF_RANGE");
        }
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(10_000);
    }

    @Test
    void refusesARemovedOrSomeoneElsesBankAccount() {
        String bank = link(Ibans.settles());
        assertThat(api.delete("/v1/bank-accounts/" + bank)
                        .bearer(user.token())
                        .send()
                        .statusCode())
                .isEqualTo(204);
        HttpResponse<String> removed = withdraw(bank, 100, UUID.randomUUID().toString());
        assertThat(removed.statusCode()).isEqualTo(404);

        TestUsers.CreatedUser stranger = users.active(api);
        String theirs = link(stranger, Ibans.settles());
        assertThat(withdraw(theirs, 100, UUID.randomUUID().toString()).statusCode())
                .isEqualTo(404);
    }

    @Test
    void aFrozenAccountCannotWithdraw() {
        String bank = link(Ibans.settles());
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", uuid(accountId, PublicId.ACCOUNT));

        assertThat(code(withdraw(bank, 100, UUID.randomUUID().toString()))).isEqualTo("ACCOUNT_NOT_ACTIVE");
        jdbc.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", uuid(accountId, PublicId.ACCOUNT));
    }

    @Test
    void replaysARetryWithoutWithdrawingTwice() {
        String bank = link(Ibans.settles());
        String key = UUID.randomUUID().toString();

        HttpResponse<String> first = withdraw(bank, 600, key);
        HttpResponse<String> retry = withdraw(bank, 600, key);

        assertThat(retry.statusCode()).isEqualTo(202);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(ApiClient.json(retry).get("id"))
                .isEqualTo(ApiClient.json(first).get("id"));
        assertThat(TestUsers.balance(api, user, accountId)).isEqualTo(9_400);
    }

    @Test
    void cannotCloseWhileMoneyIsOnItsWay() {
        String id =
                idOf(withdraw(link(Ibans.settles()), 10_000, UUID.randomUUID().toString())); // balance now 0

        HttpResponse<String> close = closeMe();
        assertThat(close.statusCode()).isEqualTo(409);
        assertThat(code(close)).isEqualTo("OPERATIONS_IN_PROGRESS");

        step(id);
        step(id);
        jdbc.update("UPDATE external_operations SET updated_at = now() - interval '2 hours' WHERE id = ?", uuid(id));
        step(id); // past the return window: no longer watched
        assertThat(closeMe().statusCode()).isEqualTo(200);
    }

    @Test
    void anotherUsersOperationIsNotFound() {
        String id = idOf(withdraw(link(Ibans.settles()), 100, UUID.randomUUID().toString()));
        TestUsers.CreatedUser stranger = users.active(api);

        assertThat(api.get("/v1/operations/" + id)
                        .bearer(stranger.token())
                        .send()
                        .statusCode())
                .isEqualTo(404);
    }

    // --- Helpers

    private String link(String iban) {
        return link(user, iban);
    }

    private String link(TestUsers.CreatedUser owner, String iban) {
        HttpResponse<String> response = api.post("/v1/bank-accounts")
                .bearer(owner.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .body("{\"iban\": \"%s\", \"holderName\": \"Ana Silva\"}".formatted(iban))
                .send();
        assertThat(response.statusCode()).isEqualTo(201);
        return ApiClient.json(response).get("id").asString();
    }

    private HttpResponse<String> withdraw(String bankAccountId, long amountMinor, String key) {
        return api.post("/v1/accounts/" + accountId + "/withdrawals")
                .bearer(user.token())
                .idempotencyKey(key)
                .body("""
                        {"bankAccountId": "%s", "amount": {"amountMinor": %d, "currency": "EUR"}}
                        """.formatted(bankAccountId, amountMinor))
                .send();
    }

    private HttpResponse<String> closeMe() {
        return api.post("/v1/users/me/close")
                .bearer(user.token())
                .idempotencyKey(UUID.randomUUID().toString())
                .send();
    }

    /**
     * Makes this operation due now (skipping the poll interval or backoff) and runs the worker until it
     * has been looked at. Other tests' operations share the database and may come first in a run.
     */
    private void step(String operationId) {
        UUID id = uuid(operationId);
        jdbc.update(
                "UPDATE external_operations SET next_attempt_at = now() WHERE id = ? AND next_attempt_at IS NOT NULL",
                id);
        for (int run = 0; run < 50; run++) {
            worker.runOnce();
            Boolean stillDue = jdbc.queryForObject(
                    "SELECT next_attempt_at IS NOT NULL AND next_attempt_at <= now() AND locked_until IS NULL"
                            + " FROM external_operations WHERE id = ?",
                    Boolean.class,
                    id);
            if (!Boolean.TRUE.equals(stillDue)) {
                return;
            }
        }
        throw new AssertionError("The worker never got to operation " + operationId);
    }

    private JsonNode operation(String id) {
        HttpResponse<String> response =
                api.get("/v1/operations/" + id).bearer(user.token()).send();
        assertThat(response.statusCode()).isEqualTo(200);
        return ApiClient.json(response);
    }

    private String status(String id) {
        return operation(id).get("status").asString();
    }

    private JsonNode history() {
        return ApiClient.json(api.get("/v1/accounts/" + accountId + "/transactions")
                        .bearer(user.token())
                        .send())
                .get("data");
    }

    private static String idOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(202);
        return ApiClient.json(response).get("id").asString();
    }

    private static String code(HttpResponse<String> response) {
        return ApiClient.json(response).get("code").asString();
    }

    private static UUID uuid(String operationId) {
        return uuid(operationId, PublicId.OPERATION);
    }

    private static UUID uuid(String publicId, String prefix) {
        return PublicId.decode(prefix, publicId).orElseThrow();
    }
}
