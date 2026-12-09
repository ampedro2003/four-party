package dev.fourparty.neobank.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.ApiTime;
import dev.fourparty.neobank.web.Money;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Top-ups and history of one of the caller's accounts. */
@RestController
public class AccountTransactionsController {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final TopUpService topUps;
    private final TransactionHistoryService history;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;
    private final boolean sandboxEnabled;

    public AccountTransactionsController(
            TopUpService topUps,
            TransactionHistoryService history,
            IdempotentExecutor idempotency,
            JsonMapper json,
            @Value("${neobank.sandbox.enabled}") boolean sandboxEnabled) {
        this.topUps = topUps;
        this.history = history;
        this.idempotency = idempotency;
        this.json = json;
        this.sandboxEnabled = sandboxEnabled;
    }

    /** Request money: the shared Money shape. Range and currency are business rules, checked in the service. */
    public record AmountRequest(
            @NotNull Long amountMinor,
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {}

    public record TopUpRequest(@NotNull @Valid AmountRequest amount) {}

    /**
     * One ledger transaction as an account sees it. The amount is always positive; {@code direction}
     * says which way it went (conventions §1: negative numbers never mean direction). A transfer also
     * names the other user and carries the note; for anything else those fields are left out.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TransactionResponse(
            String id,
            String type,
            String description,
            Money amount,
            String direction,
            Counterparty counterparty,
            String note,
            OperationRef operation,
            CardPayment cardPayment,
            String createdAt) {

        /**
         * On a CARD_PAYMENT, its CARD_PAYMENT_REVERSAL, its CARD_CLEARING or a CARD_REFUND: the card, the merchant's
         * category group and the payment's state (see {@link #cardPaymentStatus}).
         */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public record CardPayment(
                String cardId, String last4, String merchantCategory, String status, DisputeRef dispute) {}

        /** The payment's dispute (N6), if the customer disputed it. */
        public record DisputeRef(String id, String status) {}

        public record Counterparty(String userId, String name) {}

        /** The external operation this transaction started (a withdrawal) or completed (incoming). */
        public record OperationRef(String id, String status) {}

        public static TransactionResponse from(LedgerRepository.HistoryEntry entry) {
            boolean credit = entry.amountMinor() > 0;
            Counterparty counterparty = entry.counterpartyUserId() == null
                    ? null
                    : new Counterparty(
                            PublicId.encode(PublicId.USER, entry.counterpartyUserId()), entry.counterpartyName());
            // A transfer's description depends on the side: "To Ana S." for the sender, "From João M."
            // for the recipient. The ledger stores one neutral description for both.
            String description =
                    counterparty == null ? entry.description() : (credit ? "From " : "To ") + counterparty.name();
            return new TransactionResponse(
                    PublicId.encode(PublicId.TRANSACTION, entry.transactionId()),
                    entry.type(),
                    description,
                    new Money(Math.abs(entry.amountMinor()), entry.currency()),
                    credit ? "CREDIT" : "DEBIT",
                    counterparty,
                    entry.note(),
                    entry.operationId() == null
                            ? null
                            : new OperationRef(
                                    PublicId.encode(PublicId.OPERATION, entry.operationId()), entry.operationStatus()),
                    cardPayment(entry),
                    ApiTime.format(entry.createdAt()));
        }

        private static CardPayment cardPayment(LedgerRepository.HistoryEntry entry) {
            if (entry.cardId() == null) {
                return null;
            }
            var group = dev.fourparty.neobank.card.MerchantCategory.ofMcc(Integer.parseInt(entry.cardMcc()));
            return new CardPayment(
                    PublicId.encode(PublicId.ISSUED_CARD, entry.cardId()),
                    entry.cardLast4(),
                    group == null ? null : group.name(),
                    cardPaymentStatus(entry.type(), entry.cardPaymentStatus()),
                    entry.disputeId() == null
                            ? null
                            : new DisputeRef(
                                    PublicId.encode(PublicId.DISPUTE, entry.disputeId()), entry.disputeStatus()));
        }

        /**
         * What the app shows on a card payment's row (N5): the hold row is PENDING until clearing, then
         * COMPLETED, or RELEASED if the hold was given back; a release row is RELEASED; a clearing row (a
         * late presentment's debit) is COMPLETED; a refund row is REFUNDED (ADR 0033).
         */
        static String cardPaymentStatus(String type, String authorizationStatus) {
            return switch (type) {
                case "CARD_PAYMENT_REVERSAL" -> "RELEASED";
                case "CARD_CLEARING" -> "COMPLETED";
                case "CARD_REFUND" -> "REFUNDED";
                // A dispute's money moves on a payment that was completed (N6).
                case "CARD_CHARGEBACK", "CARD_REPRESENTMENT", "CARD_ARBITRATION" -> "COMPLETED";
                default ->
                    switch (authorizationStatus) {
                        case "APPROVED" -> "PENDING";
                        case "CLEARED" -> "COMPLETED";
                        default -> "RELEASED";
                    };
            };
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TransactionList(List<TransactionResponse> data, String nextCursor) {}

    @PostMapping("/v1/accounts/{accountId}/top-ups")
    public ResponseEntity<String> topUp(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String accountId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TopUpRequest request) {
        // Since N2 this is a sandbox tool (money from nowhere); real money comes in by card or bank transfer.
        if (!sandboxEnabled) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Not found.");
        }
        UUID userId = CurrentUser.id(jwt);
        UUID account = decodeAccountId(accountId);
        String path = "/v1/accounts/" + accountId + "/top-ups";
        String hash = RequestFingerprint.of(json, "POST", path, request);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> TransactionResponse.from(topUps.topUp(
                                userId,
                                account,
                                request.amount().amountMinor(),
                                request.amount().currency())))
                .toResponseEntity();
    }

    @GetMapping("/v1/accounts/{accountId}/transactions")
    public TransactionList transactions(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String accountId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        int pageSize = limit == null ? DEFAULT_LIMIT : limit;
        if (pageSize < 1 || pageSize > MAX_LIMIT) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and 200.");
        }
        HistoryCursor after = cursor == null
                ? null
                : HistoryCursor.decode(cursor)
                        .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED, "Invalid cursor."));
        TransactionHistoryService.Page page =
                history.page(CurrentUser.id(jwt), decodeAccountId(accountId), after, pageSize);
        return new TransactionList(
                page.entries().stream().map(TransactionResponse::from).toList(),
                page.next() == null ? null : page.next().encode());
    }

    private static UUID decodeAccountId(String accountId) {
        return PublicId.decode(PublicId.ACCOUNT, accountId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such account."));
    }
}
