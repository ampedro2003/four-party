package dev.fourparty.processor.merchant;

import dev.fourparty.processor.error.ApiException;
import dev.fourparty.processor.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Onboarding merchants and managing their API keys (PR1 design; ADR 0024). */
@Service
public class MerchantService {

    static final int MAX_ACTIVE_KEYS = 5;

    private final MerchantRepository repository;
    private final Clock clock;

    MerchantService(MerchantRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    public record PutMerchant(String name, String mcc, String city, String country) {}

    public record PutResult(Merchant merchant, boolean created) {}

    /** A merchant with its active keys, for the admin API. */
    public record Details(Merchant merchant, List<ApiKey> keys) {}

    /** The key is set only when it was just created: it is never available again. */
    public record PutKeyResult(ApiKey apiKey, String key) {

        @Override
        public String toString() {
            return "PutKeyResult[" + apiKey + ", key <hidden>]";
        }
    }

    @Transactional
    public PutResult put(String code, PutMerchant request) {
        Instant now = clock.instant();
        boolean created =
                repository.insert(code, request.name(), request.mcc(), request.city(), request.country(), now);
        if (!created) {
            repository.update(code, request.name(), request.mcc(), request.city(), request.country(), now);
        }
        return new PutResult(require(code), created);
    }

    @Transactional(readOnly = true)
    public List<Merchant> list() {
        return repository.list();
    }

    @Transactional(readOnly = true)
    public Details get(String code) {
        Merchant merchant = require(code);
        return new Details(merchant, repository.activeKeys(merchant.id()));
    }

    @Transactional
    public Details setStatus(String code, String status) {
        require(code);
        repository.setStatus(code, status, clock.instant());
        return get(code);
    }

    /**
     * Creates the named key if there is no active key by that name (the merchant row is locked first,
     * so concurrent calls can't pass the limit together); otherwise returns the existing one, without
     * its key.
     */
    @Transactional
    public PutKeyResult putKey(String code, String name) {
        Merchant merchant = repository.lock(code).orElseThrow(MerchantService::notFound);
        Optional<ApiKey> existing = repository.findActiveKey(merchant.id(), name);
        if (existing.isPresent()) {
            return new PutKeyResult(existing.get(), null);
        }
        if (repository.activeKeys(merchant.id()).size() >= MAX_ACTIVE_KEYS) {
            throw new ApiException(
                    ErrorCode.TOO_MANY_KEYS, "A merchant can have at most " + MAX_ACTIVE_KEYS + " active keys.");
        }
        String key = ApiKeys.generate();
        ApiKey apiKey =
                repository.insertKey(merchant.id(), name, ApiKeys.sha256(key), ApiKeys.prefix(key), clock.instant());
        return new PutKeyResult(apiKey, key);
    }

    @Transactional
    public void revokeKey(String code, String name) {
        Merchant merchant = require(code);
        repository.revokeKey(merchant.id(), name, clock.instant());
    }

    /**
     * The active merchant this key belongs to, if the key is active (ADR 0024). "Last used" is kept to the
     * minute, so it is written only when the key's is older than that: one read per request, not a
     * transaction with a write (PL6b). The guarded update keeps two requests from moving it back.
     */
    public Optional<Merchant> authenticate(String key) {
        Optional<MerchantRepository.KeyOwner> owner = repository.findByKey(ApiKeys.sha256(key));
        Instant now = clock.instant();
        owner.filter(o -> o.lastUsedAt() == null || o.lastUsedAt().isBefore(now.minus(MerchantRepository.TOUCH_EVERY)))
                .ifPresent(o -> repository.touch(o.keyId(), now));
        return owner.map(MerchantRepository.KeyOwner::merchant);
    }

    /** Development only: makes the named key equal to a known key (ADR 0024, Consequences). */
    @Transactional
    public void setKey(String code, String name, String key) {
        Merchant merchant = require(code);
        if (repository.findActiveKey(merchant.id(), name).isEmpty()) {
            repository.insertKey(merchant.id(), name, ApiKeys.sha256(key), ApiKeys.prefix(key), clock.instant());
        } else {
            repository.replaceKeyHash(merchant.id(), name, ApiKeys.sha256(key), ApiKeys.prefix(key));
        }
    }

    /** A merchant by id, whatever its status (callers check). */
    @Transactional(readOnly = true)
    public Optional<Merchant> findById(java.util.UUID id) {
        return repository.findById(id);
    }

    private Merchant require(String code) {
        return repository.find(code).orElseThrow(MerchantService::notFound);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "No such merchant.");
    }
}
