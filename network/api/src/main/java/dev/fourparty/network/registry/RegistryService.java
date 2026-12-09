package dev.fourparty.network.registry;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The member registry (C1 design; ADR 0022). Every write sets a stated value, so retries are safe. */
@Service
public class RegistryService {

    private final RegistryRepository registry;
    private final MemberSecrets secrets;
    private final Clock clock;

    public RegistryService(RegistryRepository registry, MemberSecrets secrets, Clock clock) {
        this.registry = registry;
        this.secrets = secrets;
        this.clock = clock;
    }

    /** What a PUT did: the member now, whether it was created, and the acquirer key if one was issued. */
    public record PutResult(Member member, boolean created, String issuedKey) {}

    public record PutMember(String name, String role, String endpoint, String outboundKey) {
        @Override
        public String toString() {
            return "PutMember[" + name + ", " + role + ", " + endpoint + ", outboundKey <hidden>]";
        }
    }

    @Transactional
    public PutResult put(String code, PutMember request) {
        Instant now = clock.instant();
        Optional<Member> existing = registry.lock(code);
        if (existing.isEmpty()) {
            Optional<PutResult> created = create(code, request, now);
            if (created.isPresent()) {
                return created.get();
            }
            // A concurrent PUT created it between our read and insert: carry on as an update.
            existing = registry.lock(code);
        }
        Member member = existing.orElseThrow();
        if (!member.role().equals(request.role())) {
            throw new ApiException(ErrorCode.ROLE_CHANGE, "A member's role can't change; register a new code.");
        }
        if (member.isIssuer()) {
            requireEndpoint(request.endpoint());
            byte[] key = request.outboundKey() == null ? null : secrets.encrypt(request.outboundKey(), member.id());
            registry.updateIssuer(member.id(), request.name(), request.endpoint(), key, now);
        } else {
            registry.updateName(member.id(), request.name(), now);
        }
        return new PutResult(registry.find(code).orElseThrow(), false, null);
    }

    private Optional<PutResult> create(String code, PutMember request, Instant now) {
        UUID id = UUID.randomUUID();
        if (request.role().equals("ISSUER")) {
            requireEndpoint(request.endpoint());
            if (request.outboundKey() == null) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "An issuer needs an outboundKey.");
            }
            boolean inserted = registry.insertIssuer(
                    id, code, request.name(), request.endpoint(), secrets.encrypt(request.outboundKey(), id), now);
            return inserted
                    ? Optional.of(new PutResult(registry.find(code).orElseThrow(), true, null))
                    : Optional.empty();
        }
        if (request.endpoint() != null || request.outboundKey() != null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "endpoint and outboundKey are for issuers only.");
        }
        String key = secrets.newKey();
        boolean inserted = registry.insertAcquirer(id, code, request.name(), MemberSecrets.sha256(key), now);
        return inserted ? Optional.of(new PutResult(registry.find(code).orElseThrow(), true, key)) : Optional.empty();
    }

    private static void requireEndpoint(String endpoint) {
        if (endpoint == null || !(endpoint.startsWith("http://") || endpoint.startsWith("https://"))) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "An issuer needs an http(s) endpoint.");
        }
    }

    @Transactional(readOnly = true)
    public List<Member> list() {
        return registry.findAll();
    }

    @Transactional(readOnly = true)
    public Member get(String code) {
        return registry.find(code).orElseThrow(RegistryService::notFound);
    }

    @Transactional
    public Member setStatus(String code, String status) {
        Member member = registry.lock(code).orElseThrow(RegistryService::notFound);
        registry.setStatus(member.id(), status, clock.instant());
        return registry.find(code).orElseThrow();
    }

    /**
     * Whether an acquirer takes disputes (ADR 0036): until it does, issuers can't dispute its sales, so
     * its settlement reports never carry dispute lines it can't read. Idempotent.
     */
    @Transactional
    public Member setDisputesEnabled(String code, boolean enabled) {
        Member member = registry.lock(code).orElseThrow(RegistryService::notFound);
        if (member.isIssuer()) {
            throw new ApiException(ErrorCode.NOT_AN_ACQUIRER, "Issuers take part in disputes by filing them.");
        }
        registry.setDisputesEnabled(member.id(), enabled, clock.instant());
        return registry.find(code).orElseThrow();
    }

    /**
     * A new key for a member to call the network with: an acquirer's interface, or an issuer's API for
     * disputes (ADR 0036). The old one stops working when this commits.
     */
    @Transactional
    public String rotateKey(String code) {
        Member member = registry.lock(code).orElseThrow(RegistryService::notFound);
        String key = secrets.newKey();
        registry.setInboundKey(member.id(), MemberSecrets.sha256(key), clock.instant());
        return key;
    }

    /** Development bootstrap only: sets a member's key to the network to a configured value. */
    @Transactional
    void setMemberKey(String code, String key) {
        Member member = registry.lock(code).orElseThrow(RegistryService::notFound);
        registry.setInboundKey(member.id(), MemberSecrets.sha256(key), clock.instant());
    }

    public record PutBinResult(BinRange bin, boolean created) {}

    /** Reserved for network tokens (ADR 0042); kept in step with TokenVault.TOKEN_BIN. */
    static final String TOKEN_BIN = "499999";

    @Transactional
    public PutBinResult putBin(String code, String prefix) {
        Member member = registry.lock(code).orElseThrow(RegistryService::notFound);
        if (!member.isIssuer()) {
            throw new ApiException(ErrorCode.NOT_AN_ISSUER, "Only issuers own BINs.");
        }
        // The network's own token range (ADR 0042): a card number in it would be taken for a token.
        if (prefix.startsWith(TOKEN_BIN) || TOKEN_BIN.startsWith(prefix)) {
            throw new ApiException(ErrorCode.BIN_OVERLAPS, prefix + " overlaps the network's token range.");
        }
        if (registry.insertBin(member.id(), prefix, clock.instant())) {
            return new PutBinResult(registry.findBin(prefix).orElseThrow(), true);
        }
        Optional<BinRange> same = registry.findBin(prefix);
        if (same.isPresent()) {
            if (same.get().issuerCode().equals(code)) {
                return new PutBinResult(same.get(), false);
            }
            throw new ApiException(ErrorCode.BIN_TAKEN, "Another issuer owns " + prefix + ".");
        }
        throw new ApiException(ErrorCode.BIN_OVERLAPS, prefix + " overlaps a BIN already registered.");
    }

    @Transactional
    public void deleteBin(String code, String prefix) {
        Member member = registry.lock(code).orElseThrow(RegistryService::notFound);
        registry.deleteBin(member.id(), prefix);
    }

    /** Which issuer owns card numbers starting with these 6-11 digits (C2 routes by it). */
    @Transactional(readOnly = true)
    public BinRange route(String digits) {
        return registry.route(digits)
                .orElseThrow(() -> new ApiException(ErrorCode.NO_ROUTE, "No issuer owns these card numbers."));
    }

    /** The ACTIVE issuer this key belongs to, if any (ADR 0036). */
    @Transactional(readOnly = true)
    public Optional<Member> findActiveIssuer(String key) {
        return registry.findActiveIssuerByKeyHash(MemberSecrets.sha256(key));
    }

    /** The ACTIVE acquirer this key belongs to, if any (C2: who is calling). */
    @Transactional(readOnly = true)
    public Optional<Member> findActiveAcquirer(String key) {
        return registry.findActiveAcquirerByKeyHash(MemberSecrets.sha256(key));
    }

    /** Where and how to reach an issuer: its endpoint and the key to send, decrypted for this call. */
    public record IssuerConnection(UUID issuerId, String code, String status, String endpoint, String key) {
        @Override
        public String toString() {
            return "IssuerConnection[" + code + ", " + endpoint + ", key <hidden>]";
        }
    }

    @Transactional(readOnly = true)
    public IssuerConnection connection(String issuerCode) {
        Member issuer = registry.find(issuerCode).orElseThrow(RegistryService::notFound);
        byte[] key = registry.outboundKeyCiphertext(issuer.id()).orElseThrow();
        return new IssuerConnection(
                issuer.id(), issuer.code(), issuer.status(), issuer.endpoint(), secrets.decrypt(key, issuer.id()));
    }

    /** Route by a card number's first 11 digits; empty if no issuer owns it. */
    @Transactional(readOnly = true)
    public Optional<BinRange> routeCard(String pan) {
        return registry.route(pan.substring(0, 11));
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such member.");
    }
}
