package dev.fourparty.network.registry;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Member keys at rest (ADR 0022): acquirers' inbound keys as a SHA-256 (random 256-bit tokens need no
 * slow hash), issuers' outbound keys encrypted with AES-256-GCM, the member's id as associated data so
 * a ciphertext can't be moved to another member.
 */
@Component
public class MemberSecrets {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    @ConfigurationProperties("network.secrets")
    public record Properties(String memberKeyEncryptionKey) {}

    private final SecretKeySpec key;
    private final SecretKeySpec fingerprintKey;
    private final SecureRandom random = new SecureRandom();

    public MemberSecrets(Properties properties) {
        byte[] bytes = Base64.getDecoder().decode(properties.memberKeyEncryptionKey());
        if (bytes.length != 32) {
            throw new IllegalArgumentException("network.secrets.member-key-encryption-key must be 32 bytes");
        }
        this.key = new SecretKeySpec(bytes, "AES");
        this.fingerprintKey =
                new SecretKeySpec(hmac(new SecretKeySpec(bytes, "HmacSHA256"), "request-fingerprint"), "HmacSHA256");
    }

    /** A new acquirer key: 32 random bytes, base64url, prefixed so it is recognisable in a config file. */
    public String newKey() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return "nwk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * A keyed fingerprint (HMAC-SHA256 with a subkey derived from the secrets key) of text that contains
     * a card number: comparable, but useless to anyone with only the database (C2 review).
     */
    public String fingerprint(String text) {
        return HexFormat.of().formatHex(hmac(fingerprintKey, text));
    }

    private static byte[] hmac(SecretKeySpec hmacKey, String text) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(hmacKey);
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(String key) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    byte[] encrypt(String plaintext, UUID memberId) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(associatedData(memberId));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(NONCE_BYTES + sealed.length)
                    .put(nonce)
                    .put(sealed)
                    .array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt a member key", e);
        }
    }

    String decrypt(byte[] stored, UUID memberId) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES));
            cipher.updateAAD(associatedData(memberId));
            return new String(cipher.doFinal(stored, NONCE_BYTES, stored.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not decrypt a member key", e);
        }
    }

    private static byte[] associatedData(UUID memberId) {
        return memberId.toString().getBytes(StandardCharsets.US_ASCII);
    }
}
