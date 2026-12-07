package dev.fourparty.processor.terminal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Session tokens (ADR 0026): HMAC-SHA256 of the session id with a key, base64url. Derived, so nothing
 * secret is stored, and compared in constant time.
 */
@Component
public class TerminalTokens {

    @ConfigurationProperties("processor.terminal")
    public record Properties(String baseUrl, String tokenKey) {
        @Override
        public String toString() {
            return "Properties[" + baseUrl + ", key <hidden>]";
        }
    }

    private final SecretKeySpec key;
    private final String baseUrl;

    public TerminalTokens(Properties properties) {
        byte[] bytes = Base64.getDecoder().decode(properties.tokenKey());
        if (bytes.length != 32) {
            throw new IllegalArgumentException("processor.terminal.token-key must be 32 bytes");
        }
        this.key = new SecretKeySpec(bytes, "HmacSHA256");
        this.baseUrl = properties.baseUrl();
    }

    String token(UUID sessionId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(mac.doFinal(sessionId.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean matches(UUID sessionId, String given) {
        return given != null
                && MessageDigest.isEqual(
                        token(sessionId).getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    /** The page URL; the token is in the fragment, which browsers never send to servers. */
    String url(String publicId, UUID sessionId) {
        return baseUrl + "/t/" + publicId + "#" + token(sessionId);
    }
}
