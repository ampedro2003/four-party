package dev.fourparty.neobank.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import tools.jackson.databind.json.JsonMapper;

/**
 * "Same request" for idempotency (conventions §6): SHA-256 of method, path and body. The body is the
 * parsed request object serialized again, so whitespace or key order in the client's JSON don't matter.
 *
 * <p>Callers leave secrets out of {@code body} (signup leaves out the password): this hash is stored, and
 * an unsalted SHA-256 of a short password can be brute-forced by anyone who can read the table.
 */
public final class RequestFingerprint {

    private RequestFingerprint() {}

    public static String of(JsonMapper json, String method, String path, Object body) {
        String canonicalBody = body == null ? "" : json.writeValueAsString(body);
        String input = method + "\n" + path + "\n" + canonicalBody;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM has SHA-256", e);
        }
    }
}
