package dev.fourparty.network.token;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Encrypts the card number behind each token (AES-256-GCM, a fresh nonce each time, the acquirer's id
 * as associated data, so a ciphertext moved to another acquirer's row doesn't decrypt), and draws new
 * token numbers.
 */
@Component
public class TokenVault {

    /** Token numbers start with the network's own BIN, which no issuer can register (RegistryService). */
    public static final String TOKEN_BIN = "499999";

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    @ConfigurationProperties("network.tokens")
    public record Properties(String vaultKey) {}

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public TokenVault(Properties properties) {
        byte[] bytes = Base64.getDecoder().decode(properties.vaultKey());
        if (bytes.length != 32) {
            throw new IllegalArgumentException("network.tokens.vault-key must be 32 bytes");
        }
        this.key = new SecretKeySpec(bytes, "AES");
    }

    public static boolean isToken(String pan) {
        return pan.length() == 16 && pan.startsWith(TOKEN_BIN);
    }

    /**
     * A new token: the token BIN, five random digits, one digit chosen so the whole passes the Luhn
     * check, and the card's own last four, so receipts and statements still show the digits the
     * customer knows.
     */
    public String newToken(String last4) {
        StringBuilder digits = new StringBuilder(TOKEN_BIN);
        for (int i = 0; i < 5; i++) {
            digits.append(random.nextInt(10));
        }
        for (int d = 0; d < 10; d++) {
            String candidate = digits + String.valueOf(d) + last4;
            if (luhn(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("No Luhn digit"); // impossible: one digit covers every residue
    }

    public byte[] encrypt(String pan, UUID acquirerId) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(acquirerId.toString().getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(pan.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(NONCE_BYTES + sealed.length)
                    .put(nonce)
                    .put(sealed)
                    .array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Can't encrypt a card number", e);
        }
    }

    public String decrypt(byte[] ciphertext, UUID acquirerId) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, ciphertext, 0, NONCE_BYTES));
            cipher.updateAAD(acquirerId.toString().getBytes(StandardCharsets.UTF_8));
            return new String(
                    cipher.doFinal(ciphertext, NONCE_BYTES, ciphertext.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Can't decrypt a token's card number", e);
        }
    }

    static boolean luhn(String number) {
        int sum = 0;
        boolean twice = false;
        for (int i = number.length() - 1; i >= 0; i--) {
            int digit = number.charAt(i) - '0';
            if (twice) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
