package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.persist.SfPortalUser;
import et.elisa.security.PasswordHasher;
import et.elisa.tenant.PortalUserService;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * W15 admin console: no admin/admin. The bootstrap credential must be supplied, and a
 * session still on it ("first login") may do nothing but change the password — no
 * console operation, no tenant rail, until it is replaced.
 */
class PortalAuthServiceTest {

    private static final String PUBLIC_LAB_BOOTSTRAP = "admin";

    @Test
    void blankBootstrapPasswordStopsTheNodeNamingTheSetting() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PortalAuthService.requireBootstrapPassword(null, false));
        assertTrue(e.getMessage().contains("sf.admin.bootstrap-password"), e.getMessage());
        assertTrue(e.getMessage().contains("SF_ADMIN_BOOTSTRAP_PASSWORD"), e.getMessage());

        e = assertThrows(IllegalStateException.class,
                () -> PortalAuthService.requireBootstrapPassword("   ", false));
        assertTrue(e.getMessage().contains("sf.admin.bootstrap-password"), e.getMessage());
    }

    @Test
    void publicLabBootstrapPasswordIsRefusedOutsideTheLabSwitch() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PortalAuthService.requireBootstrapPassword(PUBLIC_LAB_BOOTSTRAP, false));
        assertTrue(e.getMessage().contains("sf.admin.bootstrap-password"), e.getMessage());
        assertTrue(e.getMessage().contains("no admin/admin"), e.getMessage());
        // the lab switch accepts the same value with a WARN (never a stop)
        assertEquals(PUBLIC_LAB_BOOTSTRAP,
                PortalAuthService.requireBootstrapPassword(PUBLIC_LAB_BOOTSTRAP, true));
    }

    @Test
    void operatorSuppliedBootstrapPasswordIsAcceptedAndTrimmed() {
        assertEquals("first-credential-0f", assertDoesNotThrow(
                () -> PortalAuthService.requireBootstrapPassword("  first-credential-0f  ", false)));
    }

    private static PortalAuthService.Session session(String role, boolean mustChange) {
        return new PortalAuthService.Session("token", "admin", role, null,
                Instant.now().plusSeconds(60), mustChange);
    }

    @Test
    void firstLoginSessionMayDoNothingButChangeItsPassword() {
        PortalAuthService.Session mustChange = session(PortalAuthService.ROLE_ADMIN, true);
        assertFalse(mustChange.isAdmin(), "a session on the bootstrap password is not an operator");
        assertFalse(mustChange.isOps());
        assertFalse(mustChange.isGd());
        assertFalse(mustChange.isUser());
        assertFalse(PortalAuthService.mayOperate(mustChange, false),
                "the first login may only set a new password");
        assertFalse(mustChange.isTenantScoped());
    }

    @Test
    void normalSessionsOperateAndTheApiKeyStillBypasses() {
        PortalAuthService.Session admin = session(PortalAuthService.ROLE_ADMIN, false);
        assertTrue(admin.isAdmin());
        assertTrue(PortalAuthService.mayOperate(admin, false));

        PortalAuthService.Session ops = session(PortalAuthService.ROLE_OPS, false);
        assertTrue(ops.isOps());
        assertTrue(PortalAuthService.mayOperate(ops, false));

        PortalAuthService.Session gd = session(PortalAuthService.ROLE_GD, false);
        assertTrue(gd.isGd());
        assertTrue(gd.isTenantScoped());
        assertFalse(PortalAuthService.mayOperate(gd, false), "GD is not a console operator");

        assertTrue(PortalAuthService.mayOperate(null, true), "the api key is an operator path");
        assertTrue(PortalAuthService.mayOperate(session(PortalAuthService.ROLE_ADMIN, true), true),
                "api key works even while the console session waits for a new password");
    }

    @Test
    void bootstrapCredentialIsRecognisedAcrossRestarts() {
        // A restart hashes the same password with a new salt: only verify() can tell that
        // the stored hash is still the bootstrap credential (an equals() on hashes cannot).
        PasswordHasher hasher = new PasswordHasher();
        String stored = hasher.hash("first-credential-0f");
        assertTrue(PortalAuthService.onBootstrapCredential(hasher, "first-credential-0f", stored));
        assertFalse(PortalAuthService.onBootstrapCredential(hasher, "other-credential", stored));
        assertFalse(PortalAuthService.onBootstrapCredential(hasher, "first-credential-0f",
                hasher.hash("operator-changed-it")), "a changed password is not the bootstrap one");
        assertFalse(PortalAuthService.onBootstrapCredential(hasher, "first-credential-0f", null));
        assertFalse(PortalAuthService.onBootstrapCredential(hasher, "", stored));
    }

    @Test
    void recordDefaultsSurviveNullExpiry() {
        PortalAuthService.Session s = new PortalAuthService.Session("t", "u",
                PortalAuthService.ROLE_ADMIN, null, null, false);
        assertNotNull(s.expiresAt());
    }

    @Test
    void blankHmacSecretNeverVerifiesACookie() {
        String token = SignedSessionCookie.issue("secret", "u", PortalAuthService.ROLE_ADMIN,
                null, Instant.now().plusSeconds(60));
        assertTrue(SignedSessionCookie.verify("", token).isEmpty());
        assertTrue(SignedSessionCookie.verify(null, token).isEmpty());
        assertEquals("u", SignedSessionCookie.verify("secret", token).orElseThrow().username());
    }

    @Test
    void cookieIsHttpOnlyLaxAndOnlySecureOverHttps() {
        String http = PortalAuthService.setCookieHeader("tok");
        assertTrue(http.contains("HttpOnly"));
        assertTrue(http.contains("SameSite=Lax"));
        assertFalse(http.contains("Secure"));
        assertTrue(PortalAuthService.setCookieHeader("tok", true).contains("Secure"));

        assertTrue(PortalAuthService.cookieSecure("https", null));
        assertTrue(PortalAuthService.cookieSecure(" HTTPS ", null));
        assertTrue(PortalAuthService.cookieSecure(null, "https"), "direct TLS scheme also counts");
        assertTrue(PortalAuthService.cookieSecure("http", "https"),
                "a client-supplied forwarded header must not remove Secure from a direct TLS request");
        assertTrue(PortalAuthService.cookieSecure("https", "http"), "TLS-terminating proxy");
        assertFalse(PortalAuthService.cookieSecure("http", "http"));
        assertFalse(PortalAuthService.cookieSecure(null, null));
        assertTrue(PortalAuthService.clearCookieHeader().contains("Max-Age=0"));
    }

    @Test
    void aVerifiedCookieIsRevalidatedAgainstTheCurrentUserRow() {
        SignedSessionCookie.Claims claims = new SignedSessionCookie.Claims(
                "alice", PortalAuthService.ROLE_ADMIN, null, Instant.now().plusSeconds(60));
        SfPortalUser u = new SfPortalUser();
        u.username = "alice";
        u.role = PortalAuthService.ROLE_USER;
        u.tenantId = "t1";
        u.enabled = true;

        var current = PortalAuthService.revalidate(claims, "tok", u, false).orElseThrow();
        assertEquals(PortalAuthService.ROLE_USER, current.role(),
                "role comes from the row, not from the old token");
        assertEquals("t1", current.tenantId());

        u.enabled = false;
        assertTrue(PortalAuthService.revalidate(claims, "tok", u, false).isEmpty(),
                "a disabled login loses access");
        assertTrue(PortalAuthService.revalidate(claims, "tok", null, false).isEmpty(),
                "a deleted login loses access");
    }

    @Test
    void aTaggedCookieDiesWithItsPassword() {
        SfPortalUser u = new SfPortalUser();
        u.username = "alice";
        u.role = PortalAuthService.ROLE_ADMIN;
        u.enabled = true;
        u.passwordHash = "$2a$12$abcdefghijklmnopqrstuv";
        String tag = PortalAuthService.credentialTag(u.passwordHash);
        Instant exp = Instant.now().plusSeconds(60);

        var tagged = new SignedSessionCookie.Claims("alice", PortalAuthService.ROLE_ADMIN, null, exp, tag);
        assertTrue(PortalAuthService.revalidate(tagged, "tok", u, false).isPresent());

        var legacy = new SignedSessionCookie.Claims("alice", PortalAuthService.ROLE_ADMIN, null, exp);
        assertTrue(PortalAuthService.revalidate(legacy, "tok", u, false).isPresent(),
                "untagged cookies keep their expiry (documented migration)");

        var stale = new SignedSessionCookie.Claims("alice", PortalAuthService.ROLE_ADMIN, null, exp,
                PortalAuthService.credentialTag("another-hash"));
        assertTrue(PortalAuthService.revalidate(stale, "tok", u, false).isEmpty(),
                "a rotated password ends the old cookie");

        u.passwordHash = "$2a$12$rotatedrotatedrotatedr";
        assertTrue(PortalAuthService.revalidate(tagged, "tok", u, false).isEmpty());
        assertNull(PortalAuthService.credentialTag(" "));
    }

    @Test
    void repeatedLoginFailuresBackOffAndSuccessClearsThem() {
        PortalAuthService svc = new PortalAuthService("secret", "boot", true);
        svc.hasher = new PasswordHasher();
        SfPortalUser u = new SfPortalUser();
        u.username = "alice";
        u.passwordHash = svc.hasher.hash("correct-horse");
        u.role = PortalAuthService.ROLE_ADMIN;
        u.enabled = true;
        svc.users = new PortalUserService() {
            @Override
            public SfPortalUser find(String username) {
                return "alice".equals(username) ? u : null;
            }
        };

        for (int i = 0; i < LoginThrottle.MAX_FAILURES; i++) {
            assertTrue(svc.login("alice", "wrong").isEmpty());
        }
        assertTrue(svc.retryAfterSeconds("alice") > 0, "failures lock the username");

        // the lock is time-based; a different (unknown) user is not locked yet
        assertEquals(0, svc.retryAfterSeconds("bob"));
        assertTrue(svc.login("alice", "correct-horse").isEmpty(), "still locked");

        u.enabled = false;
        assertTrue(svc.login("bob", "whatever").isEmpty());
    }

    @Test
    void successfulLoginClearsTheFailureCount() {
        PortalAuthService svc = new PortalAuthService("secret", "boot", true);
        svc.hasher = new PasswordHasher();
        SfPortalUser u = new SfPortalUser();
        u.username = "alice";
        u.passwordHash = svc.hasher.hash("correct-horse");
        u.role = PortalAuthService.ROLE_ADMIN;
        u.enabled = true;
        svc.users = new PortalUserService() {
            @Override
            public SfPortalUser find(String username) {
                return "alice".equals(username) ? u : null;
            }
        };
        assertTrue(svc.login("alice", "wrong").isEmpty());
        var session = svc.login("alice", "correct-horse").orElseThrow();
        assertEquals(0, svc.retryAfterSeconds("alice"));
        assertTrue(svc.resolve("sf_session=" + session.token()).isPresent());

        u.passwordHash = svc.hasher.hash("new-password");
        assertTrue(svc.resolve("sf_session=" + session.token()).isEmpty(),
                "a rotated password ends the old session (S8)");

        u.enabled = false;
        assertTrue(svc.login("alice", "new-password").isEmpty(), "disabled users cannot log in");
    }
}
