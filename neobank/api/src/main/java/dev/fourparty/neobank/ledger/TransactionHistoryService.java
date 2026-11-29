package dev.fourparty.neobank.ledger;

import dev.fourparty.neobank.account.AccountService;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** An account's history, newest first, a page at a time. */
@Service
public class TransactionHistoryService {

    private final AccountService accounts;
    private final LedgerRepository ledger;

    public TransactionHistoryService(AccountService accounts, LedgerRepository ledger) {
        this.accounts = accounts;
        this.ledger = ledger;
    }

    public record Page(List<LedgerRepository.HistoryEntry> entries, HistoryCursor next) {}

    @Transactional(readOnly = true)
    public Page page(UUID userId, UUID accountId, HistoryCursor after, int limit) {
        accounts.get(userId, accountId); // 404 if not the caller's account
        // Ask for one extra row: if it exists there is a next page, and it starts after the last row shown.
        List<LedgerRepository.HistoryEntry> rows = ledger.history(accountId, after, limit + 1);
        if (rows.size() <= limit) {
            return new Page(rows, null);
        }
        List<LedgerRepository.HistoryEntry> shown = rows.subList(0, limit);
        return new Page(List.copyOf(shown), HistoryCursor.after(shown.get(limit - 1)));
    }
}
