package dev.fourparty.processor.payment;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Keyed fingerprints (HMAC-SHA256) of requests that contain a card number, for idempotency: exact,
 * but useless to anyone with only the database (PR2 design).
 */
@Component
class Fingerprints {

    @ConfigurationProperties("processor.secrets")
    record Properties(String fingerprintKey) {
        @Override
        public String toString() {
            return "Properties[key <hidden>]";
        }
    }

    private final SecretKeySpec key;

    Fingerprints(Properties properties) {
        byte[] bytes = Base64.getDecoder().decode(properties.fingerprintKey());
        if (bytes.length != 32) {
            throw new IllegalArgumentException("processor.secrets.fingerprint-key must be 32 bytes");
        }
        this.key = new SecretKeySpec(bytes, "HmacSHA256");
    }

    String of(String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
