package dev.fourparty.network.clearing;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.routing.RoutingRepository;
import dev.fourparty.network.web.PublicId;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Accepts acquirers' clearing batches (C3 design; ADR 0028). One transaction per batch: every record is
 * checked against the authorization it names, with that row locked (so a reversal, which locks it too,
 * can't slip in between the check and the insert), and the accepted ones are queued per issuer. The
 * stored answer is the batch's idempotency record.
 */
@Service
public class ClearingService {

    public enum Reason {
        UNKNOWN_AUTHORIZATION,
        NOT_APPROVED,
        REVERSED,
        ALREADY_CLEARED,
        DUPLICATE_RECORD,
        CURRENCY_MISMATCH,
        AMOUNT_EXCEEDS_AUTHORIZATION,
        NOT_CLEARED,
        REFUND_EXCEEDS_CLEARED
    }

    /** A sale presents an authorization; a refund gives part or all of a cleared sale back (ADR 0033). */
    public enum Type {
        SALE,
        REFUND
    }

    public record Line(String recordId, String originalMessageId, long amountMinor, String currency, Type type) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecordResult(String recordId, String status, String clearingId, Reason reason) {
        static RecordResult accepted(String recordId, String clearingId) {
            return new RecordResult(recordId, "ACCEPTED", clearingId, null);
        }

        /** Already accepted: the original clearing id, so a resend under a new batch id can still reconcile. */
        static RecordResult duplicate(String recordId, String clearingId) {
            return new RecordResult(recordId, "REJECTED", clearingId, Reason.DUPLICATE_RECORD);
        }

        static RecordResult rejected(String recordId, Reason reason) {
            return new RecordResult(recordId, "REJECTED", null, reason);
        }
    }

    public record BatchResult(String batchId, List<RecordResult> records) {}

    private final ClearingRepository clearing;
    private final RoutingRepository routing;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final Clock clock;

    public ClearingService(
            ClearingRepository clearing,
            RoutingRepository routing,
            PlatformTransactionManager transactionManager,
            JsonMapper json,
            Clock clock) {
        this.clearing = clearing;
        this.routing = routing;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
        this.clock = clock;
    }

    public BatchResult submit(Member acquirer, String batchId, List<Line> lines) {
        String hash = hash(lines);
        return transactions.execute(status -> {
            clearing.lockAcquirer(acquirer.id());
            Optional<ClearingRepository.StoredBatch> stored = clearing.findBatch(acquirer.id(), batchId);
            if (stored.isPresent()) {
                if (!stored.get().requestHash().equals(hash)) {
                    throw new ApiException(
                            ErrorCode.BATCH_ID_REUSED, "Batch " + batchId + " was already sent with other records.");
                }
                return json.readValue(stored.get().response(), BatchResult.class);
            }
            Instant now = clock.instant();
            UUID batch = clearing.insertBatch(acquirer.id(), batchId, hash, now);
            Map<UUID, UUID> issuerBatches = new HashMap<>();
            Map<String, String> acceptedHere = new HashMap<>();
            List<RecordResult> results = new ArrayList<>(lines.size());
            for (Line line : lines) {
                RecordResult result = clear(acquirer, batch, line, acceptedHere, issuerBatches, now);
                if (result.status().equals("ACCEPTED")) {
                    acceptedHere.put(line.recordId(), result.clearingId());
                }
                results.add(result);
            }
            BatchResult result = new BatchResult(batchId, results);
            clearing.storeResponse(batch, json.writeValueAsString(result));
            return result;
        });
    }

    private RecordResult clear(
            Member acquirer,
            UUID batch,
            Line line,
            Map<String, String> acceptedHere,
            Map<UUID, UUID> issuerBatches,
            Instant now) {
        String earlier = acceptedHere.get(line.recordId());
        if (earlier == null) {
            earlier = clearing.acceptedRecord(acquirer.id(), line.recordId())
                    .map(id -> PublicId.encode(PublicId.CLEARING, id))
                    .orElse(null);
        }
        if (earlier != null) {
            return RecordResult.duplicate(line.recordId(), earlier);
        }
        Optional<ClearingRepository.Authorization> found =
                clearing.findAuthorization(acquirer.id(), line.originalMessageId());
        if (found.isEmpty()) {
            return RecordResult.rejected(line.recordId(), Reason.UNKNOWN_AUTHORIZATION);
        }
        ClearingRepository.Authorization authorization = found.get();
        Optional<Reason> refusal =
                line.type() == Type.REFUND ? refundRefusal(authorization, line) : refusal(authorization, line);
        if (refusal.isPresent()) {
            return RecordResult.rejected(line.recordId(), refusal.get());
        }
        UUID issuerBatch = issuerBatches.computeIfAbsent(
                authorization.issuerId(), issuer -> clearing.insertIssuerBatch(issuer, batch, now));
        UUID id = clearing.insertRecord(
                batch,
                issuerBatch,
                authorization,
                acquirer.id(),
                line.recordId(),
                line.amountMinor(),
                line.type().name(),
                now);
        return RecordResult.accepted(line.recordId(), PublicId.encode(PublicId.CLEARING, id));
    }

    /** Why this authorization can't be cleared by this line, if it can't (ADR 0028). */
    private static Optional<Reason> refusal(ClearingRepository.Authorization authorization, Line line) {
        if (!"00".equals(authorization.responseCode())) {
            return Optional.of(Reason.NOT_APPROVED);
        }
        if (authorization.reversed()) {
            return Optional.of(Reason.REVERSED);
        }
        if (authorization.cleared()) {
            return Optional.of(Reason.ALREADY_CLEARED);
        }
        if (!authorization.currency().equals(line.currency())) {
            return Optional.of(Reason.CURRENCY_MISMATCH);
        }
        if (line.amountMinor() > authorization.amountMinor()) {
            return Optional.of(Reason.AMOUNT_EXCEEDS_AUTHORIZATION);
        }
        return Optional.empty();
    }

    /**
     * Why this cleared authorization can't be refunded by this line, if it can't (ADR 0033): it needs an
     * accepted sale, in its currency, and the refunds may not add up to more than the sale. A reversal
     * doesn't matter: once cleared, giving money back is a refund.
     */
    private static Optional<Reason> refundRefusal(ClearingRepository.Authorization authorization, Line line) {
        if (!authorization.cleared()) {
            return Optional.of(Reason.NOT_CLEARED);
        }
        if (!authorization.currency().equals(line.currency())) {
            return Optional.of(Reason.CURRENCY_MISMATCH);
        }
        if (line.amountMinor() > authorization.clearedMinor() - authorization.refundedMinor()) {
            return Optional.of(Reason.REFUND_EXCEEDS_CLEARED);
        }
        return Optional.empty();
    }

    /**
     * "Same records": every field of every line, in order. A refund adds its type; a sale adds nothing,
     * so batches stored before refunds existed still hash the same (ADR 0033).
     */
    private static String hash(List<Line> lines) {
        StringBuilder canonical = new StringBuilder();
        for (Line line : lines) {
            canonical
                    .append(line.recordId())
                    .append('|')
                    .append(line.originalMessageId())
                    .append('|')
                    .append(line.amountMinor())
                    .append('|')
                    .append(line.currency())
                    .append(line.type() == Type.REFUND ? "|REFUND" : "")
                    .append('\n');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
