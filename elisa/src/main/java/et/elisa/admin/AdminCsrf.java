package et.elisa.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Stateless CSRF token for the admin forms.
 *
 * <p>The existing admin POST routes rely on the {@code SameSite=Lax} session
 * cookie only (reported as a gap). These tokens are better: the material is the
 * session cookie token (already HMAC-signed and HttpOnly) or, for API-key
 * callers, the key itself; the token is {@code HMAC-SHA256(material)} so a
 * cross-site page can neither read nor forge it. Validation recomputes the
 * token from the request's own credentials and compares in constant time.</p>
 */
public final class AdminCsrf {

    private static final String PURPOSE = "elisa-admin-csrf-v1";

    private AdminCsrf() {
    }

    /** Token material for a request: the session token, else the API key. */
    public static String material(String sessionToken, String apiKey) {
        if (sessionToken != null && !sessionToken.isBlank()) {
            return "session:" + sessionToken;
        }
        if (apiKey != null && !apiKey.isBlank()) {
            return "key:" + apiKey;
        }
        return "";
    }

    /** Empty when there is no authenticated material. */
    public static String token(String material) {
        if (material == null || material.isBlank()) {
            return "";
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(material.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(PURPOSE.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("CSRF HMAC unavailable", e);
        }
    }

    public static boolean valid(String material, String presented) {
        String expected = token(material);
        if (expected.isEmpty() || presented == null || presented.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.trim().getBytes(StandardCharsets.UTF_8));
    }
}
