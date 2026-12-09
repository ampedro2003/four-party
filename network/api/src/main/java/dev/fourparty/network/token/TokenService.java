package dev.fourparty.network.token;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.registry.Member;
import dev.fourparty.network.registry.MemberSecrets;
import dev.fourparty.network.registry.RegistryService;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Network tokens (PR8, ADR 0042): an acquirer exchanges a card number for a token it can keep and pay
 * with later, without the card number or its security code. The token works only for that acquirer,
 * only card-not-present, and only until it is deleted; the issuer sees the real card number and that
 * it came through a token.
 */
@Service
public class TokenService {

    public record Token(
            UUID id, String token, String last4, int expMonth, int expYear, String status, Instant createdAt) {}

    public record Provisioned(Token token, boolean replayed) {}

    private final TokenRepository tokens;
    private final TokenVault vault;
    private final RegistryService registry;
    private final MemberSecrets secrets;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public TokenService(
            TokenRepository tokens,
            TokenVault vault,
            RegistryService registry,
            MemberSecrets secrets,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.tokens = tokens;
        this.vault = vault;
        this.registry = registry;
        this.secrets = secrets;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * A token for this card, once per request id: the same request again returns the same token
     * (replayed), another card under the same request id is refused. The card must route to an issuer
     * and not have expired; a token can't be tokenized again.
     */
    public Provisioned provision(Member acquirer, String requestId, String pan, int expMonth, int expYear) {
        String hash = secrets.fingerprint(String.join("|", "token", requestId, pan, expMonth + "/" + expYear));
        return transactions.execute(status -> {
            tokens.lockRequest(acquirer.id(), requestId);
            Optional<TokenRepository.Stored> earlier = tokens.findByRequest(acquirer.id(), requestId);
            if (earlier.isPresent()) {
                if (!earlier.get().requestHash().equals(hash)) {
                    throw new ApiException(
                            ErrorCode.TOKEN_REQUEST_REUSED, "This request id was used for another card.");
                }
                return new Provisioned(view(earlier.get()), true);
            }
            if (TokenVault.isToken(pan) || registry.routeCard(pan).isEmpty()) {
                throw new ApiException(ErrorCode.NO_ROUTE, "No issuer takes this card number.");
            }
            Instant now = clock.instant();
            if (YearMonth.from(now.atZone(ZoneOffset.UTC)).isAfter(YearMonth.of(expYear, expMonth))) {
                throw new ApiException(ErrorCode.CARD_EXPIRED, "This card has expired.");
            }
            String last4 = pan.substring(pan.length() - 4);
            String token;
            do {
                token = vault.newToken(last4);
            } while (tokens.tokenTaken(token));
            UUID id = tokens.insert(
                    acquirer.id(),
                    requestId,
                    hash,
                    token,
                    vault.encrypt(pan, acquirer.id()),
                    pan.substring(0, 6),
                    last4,
                    expMonth,
                    expYear,
                    now);
            return new Provisioned(view(tokens.find(id).orElseThrow()), false);
        });
    }

    public Token get(Member acquirer, UUID id) {
        return view(owned(acquirer, id));
    }

    /** Deletes the token: it pays for nothing from now on. Deleting it again changes nothing. */
    public Token delete(Member acquirer, UUID id) {
        owned(acquirer, id);
        tokens.delete(id, clock.instant());
        return view(tokens.find(id).orElseThrow());
    }

    /** The card behind a token, as the issuer should see it. */
    public record Card(String pan, int expMonth, int expYear) {
        @Override
        public String toString() {
            return "Card[<hidden>]";
        }
    }

    public static boolean isToken(String pan) {
        return TokenVault.isToken(pan);
    }

    /**
     * The card behind {@code token} when this acquirer may pay with it now: active, its own, its expiry
     * as issued, and card-not-present (a token has no business in a terminal). Empty otherwise. A
     * {@code resend} of a message already received resolves it even if deleted since, so the
     * in-flight authorization goes on for the card it was first sent for (never as a token number).
     */
    public Optional<Card> resolve(
            Member acquirer, String token, int expMonth, int expYear, String entryMode, boolean resend) {
        return tokens.findByToken(token)
                .filter(t -> resend || t.status().equals("ACTIVE"))
                .filter(t -> t.acquirerId().equals(acquirer.id()))
                .filter(t -> entryMode.equals("ECOMMERCE"))
                .filter(t -> t.expMonth() == expMonth && t.expYear() == expYear)
                .map(t -> new Card(vault.decrypt(t.panCiphertext(), acquirer.id()), t.expMonth(), t.expYear()));
    }

    private TokenRepository.Stored owned(Member acquirer, UUID id) {
        return tokens.find(id)
                .filter(t -> t.acquirerId().equals(acquirer.id()))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such token."));
    }

    private static Token view(TokenRepository.Stored t) {
        return new Token(t.id(), t.token(), t.last4(), t.expMonth(), t.expYear(), t.status(), t.createdAt());
    }
}
