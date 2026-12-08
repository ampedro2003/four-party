package dev.fourparty.network.dispute;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.web.PublicId;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The dispute lifecycle (ADR 0036). The issuer files (OPEN, a CHARGEBACK record); the acquirer accepts
 * (CLOSED, issuer won) or represents (REPRESENTED, a REPRESENTMENT record); the issuer accepts (CLOSED,
 * acquirer won) or escalates (ARBITRATION); the operator rules (CLOSED; for the issuer, an ARBITRATION
 * record). A side that lets its deadline pass loses. Each step runs in one transaction with the
 * dispute locked; repeating a step on a dispute already past it returns the dispute as it is.
 */
@Service
public class DisputeService {

    private static final Logger log = LoggerFactory.getLogger(DisputeService.class);

    public static final List<String> REASONS =
            List.of("FRAUD", "NOT_RECEIVED", "NOT_AS_DESCRIBED", "DUPLICATE", "CANCELLED");

    private final DisputeRepository disputes;
    private final DisputeProperties properties;
    private final TransactionTemplate transactions;
    private final Clock clock;

    DisputeService(
            DisputeRepository disputes,
            DisputeProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.disputes = disputes;
        this.properties = properties;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record Filing(
            String disputeId,
            String originalMessageId,
            long amountMinor,
            String currency,
            String reasonCode,
            String note) {}

    public record Filed(Dispute dispute, boolean replayed) {}

    /** The issuer files a chargeback on one of its cleared sales. */
    public Filed file(Member issuer, Filing f) {
        String hash = hash(f);
        return transactions.execute(status -> {
            disputes.lockIssuerDisputeId(issuer.id(), f.disputeId());
            Optional<Dispute> earlier = disputes.findByIssuerDisputeId(issuer.id(), f.disputeId());
            if (earlier.isPresent()) {
                if (!earlier.get().requestHash().equals(hash)) {
                    throw new ApiException(
                            ErrorCode.DISPUTE_ID_REUSED, "This disputeId was already used for another dispute.");
                }
                return new Filed(earlier.get(), true);
            }
            UUID authorizationId = authorizationId(f.originalMessageId())
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_CLEARED, "No cleared sale has this message id."));
            DisputeRepository.Disputable sale = disputes.lockDisputable(issuer.id(), authorizationId)
                    .filter(d -> d.acquirerId() != null)
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_CLEARED, "No cleared sale has this message id."));
            if (!sale.acquirerTakesDisputes()) {
                throw new ApiException(
                        ErrorCode.DISPUTES_NOT_SUPPORTED, "The acquirer of this sale doesn't take disputes yet.");
            }
            if (!sale.currency().equals(f.currency())) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "A dispute is in the sale's currency.");
            }
            long left = sale.clearedMinor() - sale.takenMinor();
            if (f.amountMinor() > left) {
                throw new ApiException(
                        ErrorCode.DISPUTE_EXCEEDS_CLEARED,
                        "Only " + Math.max(0, left)
                                + " of this sale is left to dispute (cleared, less refunds and disputes).");
            }
            Instant now = clock.instant();
            UUID id = disputes.insert(
                    authorizationId,
                    issuer.id(),
                    sale.acquirerId(),
                    f.disputeId(),
                    hash,
                    f.amountMinor(),
                    f.currency(),
                    f.reasonCode(),
                    f.note(),
                    now.plus(Duration.ofDays(properties.acquirerDays())),
                    now);
            Dispute dispute = disputes.find(id).orElseThrow();
            disputes.insertRecord(dispute, "CHARGEBACK", recordId(dispute, "CHARGEBACK"), now);
            log.info("Dispute {} filed by {} for {} {}", id, issuer.code(), f.amountMinor(), f.currency());
            return new Filed(dispute, false);
        });
    }

    public Dispute issuerAccepts(Member issuer, UUID id) {
        return step(
                id,
                d -> d.issuerId().equals(issuer.id()),
                "REPRESENTED",
                d -> d.closedReason() != null && d.closedReason().equals("ISSUER_ACCEPTED"),
                (d, now) -> {
                    disputes.update(d.id(), d.status(), "CLOSED", null, "ACQUIRER_WON", "ISSUER_ACCEPTED", null, now);
                });
    }

    public Dispute escalate(Member issuer, UUID id) {
        return step(
                id,
                d -> d.issuerId().equals(issuer.id()),
                "REPRESENTED",
                d -> d.status().equals("ARBITRATION") || "ARBITRATION".equals(d.closedReason()),
                (d, now) -> {
                    disputes.update(d.id(), d.status(), "ARBITRATION", null, null, null, null, now);
                });
    }

    public Dispute acquirerAccepts(Member acquirer, UUID id) {
        return step(
                id,
                d -> d.acquirerId().equals(acquirer.id()),
                "OPEN",
                d -> "ACQUIRER_ACCEPTED".equals(d.closedReason()),
                (d, now) -> {
                    disputes.update(d.id(), d.status(), "CLOSED", null, "ISSUER_WON", "ACQUIRER_ACCEPTED", null, now);
                    disputes.notifyIssuer(d, "CLOSED", now);
                });
    }

    public Dispute represent(Member acquirer, UUID id, String evidence) {
        return step(
                id,
                d -> d.acquirerId().equals(acquirer.id()),
                "OPEN",
                d -> d.representedAt() != null && evidence.equals(d.evidence()),
                (d, now) -> {
                    disputes.update(
                            d.id(),
                            d.status(),
                            "REPRESENTED",
                            evidence,
                            null,
                            null,
                            now.plus(Duration.ofDays(properties.issuerDays())),
                            now);
                    disputes.insertRecord(d, "REPRESENTMENT", recordId(d, "REPRESENTMENT"), now);
                    disputes.notifyIssuer(d, "REPRESENTED", now);
                });
    }

    /** The operator rules on a dispute in arbitration. */
    public Dispute rule(UUID id, String winner) {
        return step(
                id,
                d -> true,
                "ARBITRATION",
                d -> "ARBITRATION".equals(d.closedReason()) && winner.equals(d.outcome()),
                (d, now) -> {
                    disputes.update(d.id(), d.status(), "CLOSED", null, winner, "ARBITRATION", null, now);
                    if (winner.equals("ISSUER_WON")) {
                        disputes.insertRecord(d, "ARBITRATION", recordId(d, "ARBITRATION"), now);
                    }
                    disputes.notifyIssuer(d, "CLOSED", now);
                });
    }

    /** Closes every dispute whose deadline passed against the side that didn't answer. Returns how many. */
    public int closeLapsed() {
        int closed = 0;
        for (UUID id : disputes.lapsed(clock.instant(), 100)) {
            Boolean done = transactions.execute(status -> {
                Dispute d = disputes.lock(id).orElseThrow();
                Instant now = clock.instant();
                if (d.deadline() == null || !d.deadline().isBefore(now)) {
                    return false;
                }
                if (d.status().equals("OPEN")) {
                    disputes.update(d.id(), d.status(), "CLOSED", null, "ISSUER_WON", "ACQUIRER_LATE", null, now);
                } else {
                    disputes.update(d.id(), d.status(), "CLOSED", null, "ACQUIRER_WON", "ISSUER_LATE", null, now);
                }
                disputes.notifyIssuer(d, "CLOSED", now);
                log.info(
                        "Dispute {} closed: {} did not answer in time",
                        d.id(),
                        d.status().equals("OPEN") ? "acquirer" : "issuer");
                return true;
            });
            closed += Boolean.TRUE.equals(done) ? 1 : 0;
        }
        return closed;
    }

    public Optional<Dispute> forIssuer(Member issuer, UUID id) {
        return disputes.find(id).filter(d -> d.issuerId().equals(issuer.id()));
    }

    public Optional<Dispute> forAcquirer(Member acquirer, UUID id) {
        return disputes.find(id).filter(d -> d.acquirerId().equals(acquirer.id()));
    }

    public Optional<Dispute> find(UUID id) {
        return disputes.find(id);
    }

    public List<Dispute> changes(Member acquirer, long after, int limit) {
        return disputes.changes(acquirer.id(), after, limit);
    }

    public List<Dispute> latest(String status, int limit) {
        return disputes.latest(status, limit);
    }

    /** The acquirer record id of a dispute's money record: unique per acquirer, readable in reports. */
    static String recordId(Dispute d, String type) {
        return PublicId.encode(PublicId.DISPUTE, d.id()) + "-" + type.toLowerCase(java.util.Locale.ROOT);
    }

    private interface Step {
        void apply(Dispute d, Instant now);
    }

    /**
     * Runs one transition: the dispute must be the caller's ({@code mine}, else 404) and in state
     * {@code from}; if it is already where this step leads ({@code done}), it is returned unchanged;
     * otherwise {@code 409 INVALID_TRANSITION}, as is an answer after the deadline.
     */
    private Dispute step(
            UUID id,
            java.util.function.Predicate<Dispute> mine,
            String from,
            java.util.function.Predicate<Dispute> done,
            Step apply) {
        return transactions.execute(status -> {
            Dispute d = disputes.lock(id).filter(mine).orElseThrow(DisputeService::notFound);
            if (!d.status().equals(from)) {
                if (done.test(d)) {
                    return d;
                }
                throw new ApiException(ErrorCode.INVALID_TRANSITION, "The dispute is " + d.status() + ".");
            }
            Instant now = clock.instant();
            // Late answers lose, even before the sweeper gets to them (C5 money review).
            if (d.deadline() != null && !d.deadline().isAfter(now)) {
                throw new ApiException(ErrorCode.INVALID_TRANSITION, "The deadline to answer has passed.");
            }
            apply.apply(d, now);
            return disputes.find(id).orElseThrow();
        });
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such dispute.");
    }

    /** {@code nw-<authorization id>}, the message id the network gave the issuer (C2). */
    private static Optional<UUID> authorizationId(String messageId) {
        if (messageId == null || !messageId.startsWith("nw-")) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(messageId.substring(3)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static String hash(Filing f) {
        String canonical = String.join(
                "|",
                f.originalMessageId(),
                Long.toString(f.amountMinor()),
                f.currency(),
                f.reasonCode(),
                f.note() == null ? "" : f.note());
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
