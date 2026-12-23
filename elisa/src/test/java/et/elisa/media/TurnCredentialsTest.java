package et.elisa.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** S17: short-lived, per-client TURN credentials instead of the shared password. */
class TurnCredentialsTest {

    @Test
    void theCredentialIsTheHmacOfTheExpiringUsername() {
        // Expected value computed independently (python hmac/hashlib), not by this code:
        // hmac.new(b"unit-turn-secret", b"1700000000:192.0.2.10", sha1) → base64
        TurnCredentials.Issued i = TurnCredentials.issue(
                "unit-turn-secret", "192.0.2.10", 300, 1_699_999_700L);
        assertEquals("1700000000:192.0.2.10", i.username());
        assertEquals("WA5MGcbyxVwG+I04zUXfQUDGxw4=", i.credential());
        assertEquals(1_700_000_000L, i.expiresAtEpochSeconds());
    }

    @Test
    void aLaterRequestGetsADifferentCredential() {
        TurnCredentials.Issued first = TurnCredentials.issue("s", "10.0.0.1", 60, 1_000);
        TurnCredentials.Issued second = TurnCredentials.issue("s", "10.0.0.1", 60, 2_000);
        assertFalse(first.credential().equals(second.credential()));
        assertEquals(1_060, first.expiresAtEpochSeconds());
        assertEquals(2_060, second.expiresAtEpochSeconds());
    }

    @Test
    void theClientIdCannotInjectUsernameSeparators() {
        assertEquals("10_0_0_1", TurnCredentials.sanitize("10:0:0:1"));
        assertEquals("client", TurnCredentials.sanitize("  "));
        assertEquals("client", TurnCredentials.sanitize(null));
        assertTrue(TurnCredentials.issue("s", "a:b", 60, 0).username().matches("[0-9]+:[A-Za-z0-9._-]+"));
    }

    @Test
    void aMinimumTtlIsEnforcedAndABlankSecretIsRefused() {
        assertEquals(1, TurnCredentials.issue("s", "c", 0, 100).expiresAtEpochSeconds() - 100);
        assertEquals(1, TurnCredentials.issue("s", "c", -5, 100).expiresAtEpochSeconds() - 100);
        assertThrows(IllegalArgumentException.class, () -> TurnCredentials.issue("", "c", 60, 0));
        assertThrows(IllegalArgumentException.class, () -> TurnCredentials.issue(null, "c", 60, 0));
    }

    @Test
    void theEndpointReturnsAnExpiringCredentialAndNeverTheStaticOne() {
        MediaIceTurnPolicy policy = new MediaIceTurnPolicy();
        policy.turnUri = "turn:coturn:3478";
        policy.stunUri = "stun:coturn:3478";
        policy.turnUsername = "elisa";
        policy.turnCredential = "static-shared-password";
        policy.turnAuthSecret = "dedicated-secret";
        policy.turnTtlSeconds = 300;
        MediaIceConfigResource res = new MediaIceConfigResource();
        res.policy = policy;

        @SuppressWarnings("unchecked")
        Map<String, Object> body = res.iceConfig("192.0.2.10", null);
        @SuppressWarnings("unchecked")
        Map<String, Object> turn = (Map<String, Object>) ((java.util.List<?>) body.get("iceServers")).get(1);
        String username = String.valueOf(turn.get("username"));
        assertTrue(username.matches("[0-9]+:192\\.0\\.2\\.10"), username);
        assertFalse("static-shared-password".equals(turn.get("credential")),
                "the long-lived credential must not be handed out");
        assertTrue(turn.containsKey("expiresAt"));
    }

    @Test
    void withoutASecretNoCredentialIsServed() {
        MediaIceTurnPolicy policy = new MediaIceTurnPolicy();
        policy.turnUri = "turn:coturn:3478";
        policy.stunUri = "stun:coturn:3478";
        policy.turnUsername = "elisa";
        policy.turnCredential = "";
        policy.turnAuthSecret = "";
        MediaIceConfigResource res = new MediaIceConfigResource();
        res.policy = policy;

        @SuppressWarnings("unchecked")
        Map<String, Object> body = res.iceConfig(null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> turn = (Map<String, Object>) ((java.util.List<?>) body.get("iceServers")).get(1);
        assertFalse(turn.containsKey("credential"));
        assertTrue(String.valueOf(body.get("turnError")).contains("not configured"));
    }
}
