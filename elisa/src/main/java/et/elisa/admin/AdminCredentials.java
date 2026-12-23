package et.elisa.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * S3/S7 admin credential matching: a configured API key must be present and
 * non-blank (an empty configured key means "API key auth disabled"), the
 * presented key must be non-blank, and the key is compared in constant time.
 * The API key is never accepted from the query string: {@code keyQ != null}
 * is always rejected (S7 — {@code AdminSecurityFilter} also aborts such requests).
 */
public final class AdminCredentials {

    private AdminCredentials() {
    }

    static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * True when {@code key} authenticates against the configured key and
     * {@code keyQ} (query-string key) is absent. An absent or blank configured
     * key disables API key auth entirely.
     */
    public static boolean keyOk(String configuredKey, String key, String keyQ) {
        if (isBlank(configuredKey)) {
            return false;
        }
        if (keyQ != null) {
            return false;
        }
        if (isBlank(key)) {
            return false;
        }
        return constantTimeEquals(configuredKey, key);
    }

    static boolean constantTimeEquals(String expected, String presented) {
        if (expected == null || presented == null || expected.length() != presented.length()) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }
}
