package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService.IssuerConnection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Talks to issuers through the issuer interface (contracts/network/v1/issuer.yaml). Empty or false
 * means "no usable answer" (timeout, error, unreadable): the caller treats it as a timeout (ADR 0023).
 */
public interface IssuerClient {

    record IssuerAnswer(String responseCode, String authorizationCode) {}

    Optional<IssuerAnswer> authorize(
            IssuerConnection issuer, String messageId, String acquirerCode, AuthorizationRequest request);

    boolean reverse(IssuerConnection issuer, String messageId, String originalMessageId, String reason);

    /**
     * An authorization the network approved on the issuer's behalf (ADR 0045): {@code originalMessageId}
     * is the message the issuer didn't answer, and {@code request} the payment, with the real card number.
     */
    record Advice(
            String messageId,
            String originalMessageId,
            String acquirerCode,
            AuthorizationRequest request,
            String authorizationCode,
            Instant approvedAt) {}

    /** True only when the issuer answered 200 naming this advice: it applied it (ADR 0045). */
    boolean advise(IssuerConnection issuer, Advice advice);

    /** One record of an issuer clearing batch (contracts/network/v1/issuer.yaml, C3). */
    record ClearingRecord(
            String clearingId,
            String originalMessageId,
            String authorizationCode,
            long amountMinor,
            String currency,
            String acquirerCode,
            String merchantName,
            String mcc,
            Instant clearedAt,
            String type) {}

    /** True only when the issuer answered 200 for this batch: every record applied (ADR 0028). */
    boolean applyClearing(IssuerConnection issuer, String batchId, List<ClearingRecord> records);

    /** True only when the issuer answered 200 naming this report (ADR 0029). */
    boolean deliverSettlementReport(IssuerConnection issuer, String reportId, Object report);

    /** True only when the issuer answered 200 naming this update (ADR 0036). */
    boolean deliverDisputeUpdate(IssuerConnection issuer, String updateId, Object update);
}
