package dev.fourparty.neobank.auth;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.auth.*} in application.yml (ADR 0007).
 *
 * @param jwtSecret HMAC-SHA256 signing secret. At least 32 bytes (256 bits): HS256 with a shorter key is
 *     weaker than the algorithm, and Nimbus refuses it. Development default in application.yml; set
 *     {@code NEOBANK_AUTH_JWT_SECRET} everywhere else.
 * @param tokenTtl how long a token is valid (24 hours)
 */
@ConfigurationProperties("neobank.auth")
public record AuthProperties(String jwtSecret, Duration tokenTtl) {

    public AuthProperties {
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("neobank.auth.jwt-secret must be at least 32 bytes");
        }
        if (tokenTtl == null || tokenTtl.isNegative() || tokenTtl.isZero()) {
            throw new IllegalArgumentException("neobank.auth.token-ttl must be positive");
        }
    }

    public byte[] jwtSecretBytes() {
        return jwtSecret.getBytes(StandardCharsets.UTF_8);
    }
}
