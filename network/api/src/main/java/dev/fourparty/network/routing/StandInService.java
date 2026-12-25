package dev.fourparty.network.routing;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.registry.RegistryService;
import dev.fourparty.network.token.TokenVault;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stand-in processing (ADR 0045): when an issuer doesn't answer, the network approves on its behalf if
 * the issuer asked it to and the payment is within the issuer's limits, then owes the issuer an advice.
 * Anything outside them is declined {@code 91} and reversed, as without stand-in (ADR 0023).
 */
@Service
public class StandInService {

    private static final Logger log = LoggerFactory.getLogger(StandInService.class);

    /** The network stands in only for a card its issuer approved this recently: it knows the card is real. */
    static final Duration KNOWN_CARD = Duration.ofDays(30);

    /** Card present unless the issuer allows more: a card read at a till is much harder to fake. */
    static final Set<String> CARD_PRESENT = Set.of("CHIP", "CONTACTLESS");

    private static final String CODE_ALPHABET = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    private final StandInRepository standIn;
    private final RegistryService registry;
    private final TokenVault vault;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Counter approved;
    private final Counter declined;

    public StandInService(
            StandInRepository standIn, RegistryService registry, TokenVault vault, Clock clock, MeterRegistry meters) {
        this.standIn = standIn;
        this.registry = registry;
        this.vault = vault;
        this.clock = clock;
        this.approved = Counter.builder("network.stand_in")
                .tag("outcome", "approved")
                .description("Authorizations the network answered on an issuer's behalf")
                .register(meters);
        this.declined = Counter.builder("network.stand_in")
                .tag("outcome", "declined")
                .description("Authorizations outside an issuer's stand-in limits, declined 91")
                .register(meters);
    }

    /** What the operator sets for an issuer, on the issuer's instruction. */
    public record Put(String currency, long maxAmountMinor, long dailyAmountMinor, boolean cardNotPresent) {}

    @Transactional
    public StandInRepository.Parameters put(String issuerCode, Put request) {
        Member issuer = issuer(issuerCode);
        if (request.maxAmountMinor() > request.dailyAmountMinor()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "maxAmountMinor can't be more than dailyAmountMinor.");
        }
        standIn.put(
                issuer.id(),
                new StandInRepository.Parameters(
                        request.currency(),
                        request.maxAmountMinor(),
                        request.dailyAmountMinor(),
                        request.cardNotPresent(),
                        clock.instant()));
        log.info("Stand-in for {} set: {}", issuerCode, request);
        return standIn.find(issuer.id()).orElseThrow();
    }

    @Transactional(readOnly = true)
    public StandInRepository.Parameters get(String issuerCode) {
        return standIn.find(issuer(issuerCode).id())
                .orElseThrow(
                        () -> new ApiException(ErrorCode.NOT_FOUND, "The network doesn't stand in for this issuer."));
    }

    /** Stops standing in for the issuer. Idempotent. */
    @Transactional
    public void delete(String issuerCode) {
        standIn.delete(issuer(issuerCode).id());
        log.info("Stand-in for {} turned off", issuerCode);
    }

    private Member issuer(String code) {
        Member member = registry.get(code);
        if (!member.isIssuer()) {
            throw new ApiException(ErrorCode.NOT_AN_ISSUER, "The network stands in only for issuers.");
        }
        return member;
    }

    /**
     * Approves an authorization the issuer didn't answer, if every rule passes, and queues its advice;
     * runs in the transaction that concludes it. Empty: decline {@code 91} and reverse, as before.
     */
    Optional<String> approve(UUID issuerId, UUID authorizationId, String cardKey, AuthorizationRequest r) {
        Optional<StandInRepository.Parameters> found = standIn.find(issuerId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        Optional<String> refused = refusal(found.get(), issuerId, cardKey, r, now);
        if (refused.isPresent()) {
            declined.increment();
            log.info("Authorization {} not stood in for: {}", authorizationId, refused.get());
            return Optional.empty();
        }
        String code = authorizationCode();
        if (standIn.approve(authorizationId, code, now) != 1) {
            return Optional.empty(); // concluded meanwhile by a duplicate: its answer stands
        }
        standIn.enqueueAdvice(authorizationId, vault.encrypt(r.pan(), authorizationId), r, now);
        approved.increment();
        log.warn("Authorization {} approved by stand-in for {} {}", authorizationId, r.amountMinor(), r.currency());
        return Optional.of(code);
    }

    /** Why the network won't stand in for this payment, or empty if it will. Checked in this order. */
    private Optional<String> refusal(
            StandInRepository.Parameters p, UUID issuerId, String cardKey, AuthorizationRequest r, Instant now) {
        if (!p.currency().equals(r.currency())) {
            return Optional.of("currency");
        }
        if (r.amountMinor() > p.maxAmountMinor()) {
            return Optional.of("over the per-payment limit");
        }
        if (!p.cardNotPresent() && !CARD_PRESENT.contains(r.entryMode())) {
            return Optional.of("card not present");
        }
        if (YearMonth.now(clock.withZone(ZoneOffset.UTC)).isAfter(YearMonth.of(r.expYear(), r.expMonth()))) {
            return Optional.of("expired card");
        }
        if (!standIn.issuerApproved(issuerId, cardKey, now.minus(KNOWN_CARD))) {
            return Optional.of("a card the issuer hasn't approved lately");
        }
        // Under the card's lock: two payments at once can't both fit in what is left of the daily limit.
        standIn.lockCard(cardKey);
        Instant startOfDay =
                LocalDate.ofInstant(now, ZoneOffset.UTC).atStartOfDay().toInstant(ZoneOffset.UTC);
        if (standIn.standInSince(cardKey, startOfDay) + r.amountMinor() > p.dailyAmountMinor()) {
            return Optional.of("over the daily limit");
        }
        return Optional.empty();
    }

    private String authorizationCode() {
        StringBuilder code = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            code.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return code.toString();
    }
}
