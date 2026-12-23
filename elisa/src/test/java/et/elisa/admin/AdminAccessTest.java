package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.WebApplicationException;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * S1/S6/S7 access truth: cookie session roles and the API key, with 401 for no
 * credential and 403 for a known principal without the role.
 */
class AdminAccessTest {

    private static final String SECRET = "unit-secret";

    private final PortalAuthService auth = new PortalAuthService(SECRET, "boot", true);

    private static String cookie(String role, String tenant) {
        String token = SignedSessionCookie.issue(SECRET, "u-" + role.toLowerCase(),
                role, tenant, Instant.now().plusSeconds(600));
        return "sf_session=" + token;
    }

    private static int status(Runnable r) {
        WebApplicationException e = assertThrows(WebApplicationException.class, r::run);
        return e.getResponse().getStatus();
    }

    @Test
    void noCredentialIsAnonymous() {
        AdminAccess.Principal p = AdminAccess.resolve(auth, "key", null, null, null);
        assertFalse(p.authenticated());
        assertFalse(p.operator());
        assertFalse(p.admin());
        assertEquals(401, status(() -> AdminAccess.requireOperator(p)));
    }

    @Test
    void tenantScopedSessionsAreAuthenticatedButNotOperators() {
        for (String role : new String[] {PortalAuthService.ROLE_TENANT,
                PortalAuthService.ROLE_GD, PortalAuthService.ROLE_USER}) {
            AdminAccess.Principal p = AdminAccess.resolve(auth, "key", cookie(role, "t1"), null, null);
            assertTrue(p.authenticated(), role);
            assertFalse(p.operator(), role);
            assertFalse(p.admin(), role);
            assertDoesNotThrow(() -> AdminAccess.requireAuthenticated(p));
            assertEquals(403, status(() -> AdminAccess.requireOperator(p)));
        }
    }

    @Test
    void opsIsOperatorButNotAdminAndAdminIsBoth() {
        AdminAccess.Principal ops = AdminAccess.resolve(auth, "key",
                cookie(PortalAuthService.ROLE_OPS, null), null, null);
        assertTrue(ops.operator());
        assertFalse(ops.admin());
        assertEquals(403, status(() -> AdminAccess.requireAdmin(ops)));

        AdminAccess.Principal admin = AdminAccess.resolve(auth, "key",
                cookie(PortalAuthService.ROLE_ADMIN, null), null, null);
        assertTrue(admin.operator());
        assertTrue(admin.admin());
    }

    @Test
    void apiKeyIsAdminOnlyWhenItMatchesAndNeverFromTheQuery() {
        AdminAccess.Principal ok = AdminAccess.resolve(auth, "good-key", null, "good-key", null);
        assertTrue(ok.apiKey());
        assertTrue(ok.admin());

        assertFalse(AdminAccess.resolve(auth, "good-key", null, "bad-key", null).authenticated());
        assertFalse(AdminAccess.resolve(auth, "good-key", null, null, "good-key").authenticated(),
                "S7: query-string keys are not accepted");
        assertFalse(AdminAccess.resolve(auth, "", null, "", null).authenticated(),
                "S3: a blank configured key disables key auth");
        assertFalse(AdminAccess.resolve(auth, "good-key", null, "", null).authenticated());
    }

    @Test
    void apiKeyCallersHaveAnAdminSessionStandIn() {
        AdminAccess.Principal p = AdminAccess.resolve(auth, "good-key", null, "good-key", null);
        assertEquals(PortalAuthService.ROLE_ADMIN, p.adminSession().role());
        assertTrue(p.adminSession().isAdmin());
    }

    @Test
    void csrfIsRequiredOnlyForCookieSessions() {
        AdminAccess.Principal anonymous = AdminAccess.resolve(auth, "key", null, null, null);
        assertDoesNotThrow(() -> AdminAccess.requireCsrf(anonymous, null, null));

        AdminAccess.Principal keyOnly = AdminAccess.resolve(auth, "good-key", null, "good-key", null);
        assertDoesNotThrow(() -> AdminAccess.requireCsrf(keyOnly, null, null),
                "an explicit key header is not ambient");

        String c = cookie(PortalAuthService.ROLE_ADMIN, null);
        AdminAccess.Principal session = AdminAccess.resolve(auth, "good-key", c, null, null);
        assertEquals(403, status(() -> AdminAccess.requireCsrf(session, null, null)));
        assertEquals(403, status(() -> AdminAccess.requireCsrf(session, "forged", null)));
        String token = AdminAccess.csrfToken(session, "good-key");
        assertDoesNotThrow(() -> AdminAccess.requireCsrf(session, token, null));
        assertDoesNotThrow(() -> AdminAccess.requireCsrf(session, null, token));
    }
}
