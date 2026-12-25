package dev.fourparty.network.routing;

import dev.fourparty.network.registry.BinRange;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.registry.MemberSecrets;
import dev.fourparty.network.registry.RegistryService;
import dev.fourparty.network.token.TokenService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Routes acquirers' authorizations to issuers (C2 design; ADR 0023). No transaction spans the call to
 * the issuer: one records the request, the call happens, another records the answer (the first final
 * answer wins). The issuer message id is derived from the row, so duplicates reach the issuer as the
 * same message and never hold twice.
 */
@Service
public class RoutingService {

    private static final Logger log = LoggerFactory.getLogger(RoutingService.class);

    public static final String NO_ROUTE = "14";
    public static final String ISSUER_UNAVAILABLE = "91";
    public static final String DO_NOT_HONOUR = "05";
    public static final String DUPLICATE = "94";

    private final RegistryService registry;
    private final MemberSecrets secrets;
    private final RoutingRepository routing;
    private final IssuerClient issuers;
    private final TransactionTemplate transactions;
    private final TokenService tokens;
    private final StandInService standIn;
    private final Clock clock;

    public RoutingService(
            RegistryService registry,
            MemberSecrets secrets,
            RoutingRepository routing,
            IssuerClient issuers,
            PlatformTransactionManager transactionManager,
            TokenService tokens,
            StandInService standIn,
            Clock clock) {
        this.tokens = tokens;
        this.standIn = standIn;
        this.registry = registry;
        this.secrets = secrets;
        this.routing = routing;
        this.issuers = issuers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public record Answer(String messageId, String responseCode, String authorizationCode) {}

    /** The issuer's message id for a stored authorization (ADR 0023). */
    public static String issuerMessageId(UUID authorizationId) {
        return "nw-" + authorizationId;
    }

    /** What to do after the first transaction: answer now, or forward this row. */
    private sealed interface Step permits Done, Forward {}

    private record Done(Answer answer) implements Step {}

    private record Forward(UUID authorizationId, String issuerCode) implements Step {}

    public Answer authorize(Member acquirer, AuthorizationRequest sent) {
        // The acquirer's own message decides "the same request" (a token, if it sent one); everything
        // after works on the card the issuer sees: the real number, marked tokenized (ADR 0042).
        String hash = requestHash(sent);
        Optional<AuthorizationRequest> resolved = TokenService.isToken(sent.pan())
                ? tokens.resolve(
                                acquirer,
                                sent.pan(),
                                sent.expMonth(),
                                sent.expYear(),
                                sent.entryMode(),
                                routing.find(acquirer.id(), sent.messageId()).isPresent())
                        .map(card -> sent.detokenized(card.pan(), card.expMonth(), card.expYear()))
                : Optional.of(sent);
        AuthorizationRequest request = resolved.orElse(sent);
        Step step = transactions.execute(status -> record(acquirer, request, hash, resolved.isPresent()));
        if (step instanceof Done done) {
            return done.answer();
        }
        Forward forward = (Forward) step;
        Optional<IssuerClient.IssuerAnswer> answer = call(acquirer, request, forward);
        return transactions.execute(status -> conclude(acquirer, request, forward.authorizationId(), answer));
    }

    private Step record(Member acquirer, AuthorizationRequest request, String hash, boolean payable) {
        routing.lockMessage(acquirer.id(), request.messageId());
        Optional<RoutingRepository.Stored> stored = routing.find(acquirer.id(), request.messageId());
        if (stored.isPresent()) {
            RoutingRepository.Stored s = stored.get();
            if (!s.requestHash().equals(hash)) {
                return new Done(new Answer(request.messageId(), DUPLICATE, null));
            }
            if (!s.status().equals("PENDING")) {
                return new Done(new Answer(request.messageId(), s.responseCode(), s.authorizationCode()));
            }
            return new Forward(s.id(), s.issuerCode()); // still in flight: forward again, same message id
        }
        Instant now = clock.instant();
        String card = cardKey(request);
        if (routing.reversalExists(acquirer.id(), request.messageId())) {
            routing.insert(acquirer.id(), request, hash, card, null, DO_NOT_HONOUR, now);
            return new Done(new Answer(request.messageId(), DO_NOT_HONOUR, null));
        }
        // A token that can't pay here (unknown, deleted, another acquirer's) routes nowhere: 14.
        Optional<BinRange> route = payable ? registry.routeCard(request.pan()) : Optional.empty();
        if (route.isEmpty()) {
            routing.insert(acquirer.id(), request, hash, card, null, NO_ROUTE, now);
            return new Done(new Answer(request.messageId(), NO_ROUTE, null));
        }
        RegistryService.IssuerConnection issuer =
                registry.connection(route.get().issuerCode());
        if (!issuer.status().equals("ACTIVE")) {
            routing.insert(acquirer.id(), request, hash, card, issuer.issuerId(), ISSUER_UNAVAILABLE, now);
            return new Done(new Answer(request.messageId(), ISSUER_UNAVAILABLE, null));
        }
        UUID id = routing.insert(acquirer.id(), request, hash, card, issuer.issuerId(), null, now);
        return new Forward(id, issuer.code());
    }

    /**
     * The issuer's usable answer, or empty: no answer, a failure on our side, or a {@code 94}. The
     * network makes each issuer message id unique, so a 94 means the issuer saw something else under it;
     * the outcome is unknown and is treated like a timeout (reverse).
     */
    private Optional<IssuerClient.IssuerAnswer> call(Member acquirer, AuthorizationRequest request, Forward forward) {
        try {
            RegistryService.IssuerConnection issuer = registry.connection(forward.issuerCode());
            return issuers.authorize(issuer, issuerMessageId(forward.authorizationId()), acquirer.code(), request)
                    .filter(a -> !DUPLICATE.equals(a.responseCode()));
        } catch (RuntimeException e) {
            log.error("Authorization {} could not be forwarded", forward.authorizationId(), e);
            return Optional.empty();
        }
    }

    /**
     * Times out PENDING authorizations nobody concluded (the network stopped or failed between its two
     * transactions) and queues their reversals, so no hold stays at an issuer (ADR 0023). Returns how
     * many it found.
     */
    public int sweepStalePending(Duration olderThan, int limit) {
        return transactions.execute(status -> {
            Instant now = clock.instant();
            List<UUID> stale = routing.lockStalePending(now.minus(olderThan), limit);
            for (UUID id : stale) {
                if (routing.timeOut(id, now) == 1) {
                    routing.enqueueReversal(id, "TIMEOUT", now);
                    log.warn("Authorization {} was never concluded; timed out and reversal queued", id);
                }
            }
            return stale.size();
        });
    }

    private Answer conclude(
            Member acquirer,
            AuthorizationRequest request,
            UUID authorizationId,
            Optional<IssuerClient.IssuerAnswer> answer) {
        routing.lockMessage(acquirer.id(), request.messageId());
        Instant now = clock.instant();
        if (answer.isPresent()) {
            routing.answer(
                    authorizationId, answer.get().responseCode(), answer.get().authorizationCode(), now);
        } else if (standInFor(acquirer, authorizationId, request)) {
            // Approved on the issuer's behalf (ADR 0045): an advice tells it, instead of a reversal.
        } else if (routing.timeOut(authorizationId, now) == 1) {
            // We can't know what the issuer did: reverse, so nothing stays held (ADR 0023).
            routing.enqueueReversal(authorizationId, "TIMEOUT", now);
            log.warn("Authorization {} timed out at the issuer; reversal queued", authorizationId);
        }
        RoutingRepository.Stored stored =
                routing.find(acquirer.id(), request.messageId()).orElseThrow();
        return new Answer(request.messageId(), stored.responseCode(), stored.authorizationCode());
    }

    /** Whether the network approved this unanswered authorization on its issuer's behalf (ADR 0045). */
    private boolean standInFor(Member acquirer, UUID authorizationId, AuthorizationRequest request) {
        RoutingRepository.Stored stored =
                routing.find(acquirer.id(), request.messageId()).orElseThrow();
        return stored.status().equals("PENDING")
                // The acquirer gave up and reversed already: nothing to approve, the reversal stands.
                && !routing.reversalExists(acquirer.id(), request.messageId())
                && standIn.approve(stored.issuerId(), authorizationId, cardKey(request), request)
                        .isPresent();
    }

    /**
     * Which card an authorization is for, as a keyed fingerprint of its number and expiry: stand-in needs
     * to recognise a card without the network keeping its number (ADR 0045).
     */
    private String cardKey(AuthorizationRequest r) {
        return secrets.fingerprint("card|" + r.pan() + "|" + r.expMonth() + "|" + r.expYear());
    }

    /** Records an acquirer's reversal and queues its delivery to the issuer. Always {@code 00}. */
    public Answer reverse(Member acquirer, String messageId, String originalMessageId, String reason) {
        return transactions.execute(status -> {
            routing.lockMessage(acquirer.id(), originalMessageId);
            Instant now = clock.instant();
            routing.insertAcquirerReversal(acquirer.id(), originalMessageId, messageId, reason, now);
            routing.find(acquirer.id(), originalMessageId)
                    .filter(s -> s.issuerId() != null)
                    // Anything the issuer may have approved: in flight, approved, or timed out (already queued).
                    .filter(s -> s.status().equals("PENDING") || "00".equals(s.responseCode()))
                    // After clearing, the hold is already a debit: giving money back is a refund (ADR 0028).
                    // The row lock waits for a clearing batch that is checking this authorization.
                    .filter(s -> {
                        routing.lockRow(s.id());
                        return !routing.isCleared(s.id());
                    })
                    .ifPresent(s -> routing.enqueueReversal(s.id(), reason, now));
            return new Answer(messageId, "00", null);
        });
    }

    /**
     * What makes two acquirer messages "the same": everything but the transmission time, as a keyed
     * fingerprint (so the card number in it can't be brute-forced from the database);
     * the CVV counts by presence, as at the issuer, so adding or dropping it is a different message.
     */
    private String requestHash(AuthorizationRequest r) {
        String canonical = String.join(
                "|",
                r.messageId(),
                r.stan(),
                r.rrn(),
                r.pan(),
                r.cvv() == null ? "no-cvv" : "cvv",
                String.valueOf(r.expMonth()),
                String.valueOf(r.expYear()),
                String.valueOf(r.amountMinor()),
                r.currency(),
                r.entryMode(),
                r.merchantName(),
                r.mcc(),
                r.merchantCity(),
                r.merchantCountry());
        return secrets.fingerprint(canonical);
    }
}
