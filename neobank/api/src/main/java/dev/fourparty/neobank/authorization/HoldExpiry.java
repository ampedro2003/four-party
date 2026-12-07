package dev.fourparty.neobank.authorization;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Releases card holds nobody cleared within {@code neobank.clearing.hold-expiry} (N5; ADR 0030). */
@Component
@ConditionalOnProperty(name = "neobank.clearing.expiry-scheduler-enabled", havingValue = "true")
public class HoldExpiry {

    private final AuthorizationService authorizations;
    private final ClearingProperties properties;

    public HoldExpiry(AuthorizationService authorizations, ClearingProperties properties) {
        this.authorizations = authorizations;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${neobank.clearing.expiry-interval}")
    void run() {
        authorizations.expireHolds(properties.holdExpiry(), 100);
    }
}
