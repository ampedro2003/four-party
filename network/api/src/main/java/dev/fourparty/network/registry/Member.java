package dev.fourparty.network.registry;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A registered member, without its secrets. */
public record Member(
        UUID id,
        String code,
        String name,
        String role,
        String status,
        String endpoint,
        List<String> bins,
        boolean disputesEnabled,
        Instant createdAt) {

    public boolean isIssuer() {
        return role.equals("ISSUER");
    }
}
