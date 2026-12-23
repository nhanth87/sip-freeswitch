package et.elisa.media;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Short-lived TURN credentials (S17), the scheme coturn validates with
 * {@code use-auth-secret}: the username is {@code <expiry>:<client>} and the
 * credential is {@code base64(HMAC-SHA1(secret, username))}. A credential
 * therefore cannot be replayed after the expiry and is tied to one client id.
 */
public final class TurnCredentials {

    private TurnCredentials() {
    }

    public record Issued(String username, String credential, long expiresAtEpochSeconds) {
    }

    /**
     * @param secret      shared secret with coturn ({@code static-auth-secret})
     * @param client      client id (an address or a random label); sanitized
     * @param ttlSeconds  lifetime; at least one second
     * @param nowEpochSeconds current time
     */
    public static Issued issue(String secret, String client, long ttlSeconds,
                               long nowEpochSeconds) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("TURN shared secret is not configured");
        }
        long ttl = Math.max(1L, ttlSeconds);
        long expiry = nowEpochSeconds + ttl;
        String id = sanitize(client);
        String username = expiry + ":" + id;
        return new Issued(username, hmacSha1Base64(secret, username), expiry);
    }

    /** Keep the username token-safe: coturn splits on ':' only. */
    static String sanitize(String client) {
        if (client == null) {
            return "client";
        }
        String s = client.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        return s.isEmpty() ? "client" : (s.length() > 64 ? s.substring(0, 64) : s);
    }

    static String hmacSha1Base64(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            return Base64.getEncoder().encodeToString(
                    mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA1 unavailable", e);
        }
    }
}
