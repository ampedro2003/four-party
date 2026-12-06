package dev.fourparty.neobank.card;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * The only place a card number is encrypted, decrypted or hashed, and where the security code is derived
 * (ADR 0018). In production these keys would sit in an HSM or KMS and this class would call it.
 */
@Component
public class CardSecrets {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec panKey;
    private final SecretKeySpec panHashKey;
    private final SecretKeySpec cvvKey;
    private final SecureRandom random = new SecureRandom();

    public CardSecrets(CardProperties properties) {
        this.panKey = key(properties.panKey(), "AES");
        this.panHashKey = key(properties.panHashKey(), "HmacSHA256");
        this.cvvKey = key(properties.cvvKey(), "HmacSHA256");
    }

    /** AES-256-GCM, a fresh nonce first; the card id is bound in as associated data. */
    byte[] encrypt(String pan, UUID cardId) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, panKey, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(associatedData(cardId));
            byte[] sealed = cipher.doFinal(pan.getBytes(StandardCharsets.US_ASCII));
            return ByteBuffer.allocate(nonce.length + sealed.length)
                    .put(nonce)
                    .put(sealed)
                    .array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Couldn't encrypt a card number", e);
        }
    }

    String decrypt(byte[] stored, UUID cardId) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, panKey, new GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES));
            cipher.updateAAD(associatedData(cardId));
            byte[] pan = cipher.doFinal(stored, NONCE_BYTES, stored.length - NONCE_BYTES);
            return new String(pan, StandardCharsets.US_ASCII);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Couldn't decrypt card " + cardId, e);
        }
    }

    /** The lookup hash: the same PAN always gives the same value; without the key it reveals nothing. */
    public String hash(String pan) {
        return HexFormat.of().formatHex(hmac(panHashKey, pan));
    }

    /** The three-digit security code for this number and expiry: derived, so never stored. */
    public String cvv(String pan, int expMonth, int expYear) {
        byte[] mac = hmac(cvvKey, pan + String.format("%02d%02d", expMonth, expYear % 100));
        int value = ByteBuffer.wrap(mac, 0, 4).getInt() & 0x7fffffff;
        return String.format("%03d", value % 1000);
    }

    private static byte[] hmac(SecretKeySpec key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(data.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] associatedData(UUID cardId) {
        return cardId.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static SecretKeySpec key(String base64, String algorithm) {
        byte[] bytes = Base64.getDecoder().decode(base64);
        if (bytes.length != 32) {
            throw new IllegalStateException("Card keys must be 32 bytes (base64); got " + bytes.length);
        }
        return new SecretKeySpec(bytes, algorithm);
    }
}
