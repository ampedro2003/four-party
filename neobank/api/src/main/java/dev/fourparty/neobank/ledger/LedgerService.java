package dev.fourparty.neobank.ledger;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts ledger transactions: the only way money moves (CLAUDE.md rule 5; ADRs 0009, 0010, 0011).
 *
 * <p>One call = one movement of money, all or nothing, inside the caller's transaction (MANDATORY; in
 * practice the IdempotentExecutor's, so the idempotency key commits with it):
 *
 * <ol>
 *   <li>Check the postings balance per currency (the database checks again at commit, whatever happens
 *       here).
 *   <li>Update the cached balances of the customer accounts, one atomic conditional UPDATE each, in
 *       <b>ascending account id order</b>: two transactions touching the same accounts then always lock
 *       them in the same order, so they can wait for each other but never deadlock.
 *   <li>Insert the header and the entries.
 * </ol>
 *
 * Any failure throws, and the whole transaction rolls back: no balance changes without its entries, no
 * entries without their balance change.
 */
@Service
public class LedgerService {

    private final LedgerRepository ledger;
    private final Clock clock;

    public LedgerService(LedgerRepository ledger, Clock clock) {
        this.ledger = ledger;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(TransactionType type, String description, List<Posting> postings) {
        return post(type, description, null, postings);
    }

    /** As above, for a transaction that corrects another one ({@code reverses_id}, ADR 0009). */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(TransactionType type, String description, UUID reversesId, List<Posting> postings) {
        requireBalanced(postings);
        Map<UUID, LedgerRepository.AccountRef> accounts = loadAndCheckAccounts(postings);
        Instant now = clock.instant();

        postings.stream()
                .filter(posting -> accounts.get(posting.accountId()).isCustomer())
                .sorted(Comparator.comparing(Posting::accountId))
                .forEach(posting -> applyToBalance(posting, now));

        UUID transactionId = ledger.insertTransaction(type, description, reversesId, now);
        for (Posting posting : postings) {
            ledger.insertEntry(transactionId, posting, now);
        }
        return transactionId;
    }

    /** At least two postings, each account once, summing to zero in every currency. */
    static void requireBalanced(List<Posting> postings) {
        if (postings.size() < 2) {
            throw new IllegalArgumentException("A ledger transaction needs at least two postings");
        }
        Set<UUID> distinctAccounts = postings.stream().map(Posting::accountId).collect(Collectors.toSet());
        if (distinctAccounts.size() != postings.size()) {
            throw new IllegalArgumentException("Each account appears at most once per transaction");
        }
        Map<String, Long> sums = new HashMap<>();
        for (Posting posting : postings) {
            sums.merge(posting.currency(), posting.amountMinor(), Math::addExact);
        }
        sums.forEach((currency, sum) -> {
            if (sum != 0) {
                throw new IllegalArgumentException("Postings don't sum to zero in " + currency + ": " + sum);
            }
        });
    }

    private Map<UUID, LedgerRepository.AccountRef> loadAndCheckAccounts(List<Posting> postings) {
        Map<UUID, LedgerRepository.AccountRef> accounts =
                ledger.findAccounts(postings.stream().map(Posting::accountId).toList()).stream()
                        .collect(Collectors.toMap(LedgerRepository.AccountRef::id, Function.identity()));
        for (Posting posting : postings) {
            LedgerRepository.AccountRef account = accounts.get(posting.accountId());
            if (account == null) {
                throw new IllegalArgumentException("No account " + posting.accountId());
            }
            if (!account.currency().equals(posting.currency())) {
                throw new IllegalArgumentException("Posting in " + posting.currency() + " to a " + account.currency()
                        + " account (no silent currency mixing; FX is an explicit step)");
            }
            if (!account.isCustomer() && !"ACTIVE".equals(account.status())) {
                throw new IllegalStateException("Internal account " + account.id() + " is " + account.status());
            }
        }
        return accounts;
    }

    private void applyToBalance(Posting posting, Instant now) {
        long amount = Math.abs(posting.amountMinor());
        int updated = switch (posting.rule()) {
            case CREDIT -> ledger.credit(posting.accountId(), amount, now);
            case FORCED_CREDIT -> ledger.forceCredit(posting.accountId(), amount, now);
            case VOLUNTARY_DEBIT -> ledger.debitIfSufficient(posting.accountId(), amount, now);
            case FORCED_DEBIT -> ledger.forceDebit(posting.accountId(), amount, now);
        };
        if (updated == 1) {
            return;
        }
        // Zero rows: the condition in the UPDATE failed. Find out which, only to choose the error; the
        // transaction is rolled back either way.
        boolean active =
                ledger.findStatus(posting.accountId()).map("ACTIVE"::equals).orElse(false);
        if (posting.rule() == PostingRule.VOLUNTARY_DEBIT && active) {
            throw new ApiException(ErrorCode.INSUFFICIENT_FUNDS, "The balance doesn't cover this amount.");
        }
        throw new ApiException(ErrorCode.ACCOUNT_NOT_ACTIVE, "The account doesn't accept this movement now.");
    }
}
