package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.esl.EslClient;
import et.elisa.esl.FsLinkStatusService;
import et.elisa.media.MediaIceTurnPolicy;
import et.elisa.metrics.SipCpsMetrics;
import et.elisa.persist.SfDialplanRule;
import et.elisa.tenant.TenantService;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * S1/S5/S6/S7/S9/S10 on {@link AdminRoutes}, called directly (no Quarkus, no DB):
 * every operational fragment needs a principal, roles are checked per route, POSTs
 * need the session CSRF token, and the gateway write no longer pretends.
 */
class AdminRoutesAccessTest {

    private static final String SECRET = "unit-secret";
    private static final String KEY = "unit-key";

    private AdminRoutes routes;

    @BeforeEach
    void setUp() {
        routes = new AdminRoutes();
        routes.auth = new PortalAuthService(SECRET, "boot", true);
        routes.apiKey = KEY;
        routes.nav = new AdminNavRenderer();
        routes.pages = new AdminPageRenderer();
        routes.pages.configuredRoot = java.util.Optional.of(htmlRoot().toString());
        routes.metrics = new SipCpsMetrics();
        routes.fs = new FsLinkStatusService() {
            @Override
            public Map<String, Object> status() {
                return Map.of("eslLive", true, "channels", 2L, "sofia", "profile external RUNNING");
            }
        };
        routes.esl = new EslClient() {
            @Override
            public String api(String command) {
                return "+OK " + command;
            }

            @Override
            public boolean live() {
                return true;
            }
        };
        routes.mediaPolicy = new MediaIceTurnPolicy();
    }

    /* ------------------------------------------------------------------ *
     * S1: every operational read needs a credential                      *
     * ------------------------------------------------------------------ */

    @Test
    void anonymousReadEndpointsAre401() {
        for (Runnable read : List.<Runnable>of(
                () -> routes.rates(null, null, null),
                () -> routes.linksFsHtml(null, null, null),
                () -> routes.partial("fs-status", null, null, null),
                () -> routes.mediaPolicyPartial(null, null, null),
                () -> routes.status(null, null, null),
                () -> routes.partial("gateway-rows", null, null, null),
                () -> routes.partial("calls-rows", null, null, null),
                () -> routes.partial("cdr-rows", null, null, null),
                () -> routes.partial("extension-rows", null, null, null),
                () -> routes.partial("recording-rows", null, null, null),
                () -> routes.partial("acl-rows", null, null, null))) {
            assertEquals(401, status(read), "anonymous must not read console data");
        }
    }

    @Test
    void tenantRolesReadRatesAndIceButNoOperatorFragment() {
        String gd = cookie(PortalAuthService.ROLE_GD, "lab-1");
        assertTrue(routes.rates(gd, null, null).contains("LIVE"));
        assertTrue(routes.mediaPolicyPartial(gd, null, null).contains("rtp_redirect"));

        for (Runnable read : List.<Runnable>of(
                () -> routes.linksFsHtml(gd, null, null),
                () -> routes.partial("fs-status", gd, null, null),
                () -> routes.partial("gateway-rows", gd, null, null),
                () -> routes.partial("calls-rows", gd, null, null),
                () -> routes.partial("recording-rows", gd, null, null),
                () -> routes.status(gd, null, null))) {
            assertEquals(403, status(read), "tenant role is not an operator");
        }
        String user = cookie(PortalAuthService.ROLE_USER, "lab-1");
        assertEquals(403, status(() -> routes.partial("extension-rows", user, null, null)));
    }

    @Test
    void adminAndApiKeyReadOperatorEndpoints() {
        String admin = cookie(PortalAuthService.ROLE_ADMIN, null);
        assertEquals(200, routes.rates(admin, null, null) != null ? 200 : 500);
        assertNotNull(routes.linksFsHtml(admin, null, null));
        assertNotNull(routes.partial("fs-status", admin, null, null));
        assertNotNull(routes.mediaPolicyPartial(admin, null, null));
        assertEquals(2L, routes.status(admin, null, null).get("channels"));

        // header key = ADMIN without a cookie session
        assertNotNull(routes.rates(null, KEY, null));
        assertNotNull(routes.linksFsHtml(null, KEY, null));
        assertNotNull(routes.status(null, KEY, null));
        // a query key is not a credential (S7)
        assertEquals(401, status(() -> routes.linksFsHtml(null, null, KEY)));
    }

    /* ------------------------------------------------------------------ *
     * S5: nav and pages agree                                            *
     * ------------------------------------------------------------------ */

    @Test
    void iceIsReadableByTenantsWhileOperatorPagesStayClosed() {
        Response anonymous = routes.namedPage("ice", null, null, null, null, null, null, null);
        assertEquals(303, anonymous.getStatus());

        String tenant = cookie(PortalAuthService.ROLE_TENANT, "lab-1");
        assertEquals(200, routes.namedPage("ice", tenant, null, null, null, null, null, null).getStatus());
        assertEquals(403, routes.namedPage("tenants", tenant, null, null, null, null, null, null).getStatus());

        String ops = cookie(PortalAuthService.ROLE_OPS, null);
        assertEquals(403, routes.namedPage("users", ops, null, null, null, null, null, null).getStatus(),
                "Users stays ADMIN only");
        assertEquals(200, routes.namedPage("tenants", ops, null, null, null, null, null, null).getStatus());
    }

    /* ------------------------------------------------------------------ *
     * S6: POSTs need the session CSRF token                              *
     * ------------------------------------------------------------------ */

    @Test
    void logoutIsPostOnlyAndNeedsTheCsrfTokenOfTheSession() {
        Response anonymous = routes.logout(null, null, null);
        assertEquals(303, anonymous.getStatus());
        assertTrue(anonymous.getHeaderString("Set-Cookie").contains("Max-Age=0"));

        String token = token(PortalAuthService.ROLE_ADMIN, null);
        String admin = "sf_session=" + token;
        assertEquals(403, status(() -> routes.logout(admin, null, null)));
        Response ok = routes.logout(admin, AdminCsrf.token(AdminCsrf.material(token, null)), null);
        assertEquals(303, ok.getStatus());
        assertTrue(ok.getHeaderString("Set-Cookie").contains("Max-Age=0"));
    }

    @Test
    void hangupAndApplyRequireCsrfForCookieSessions() {
        String token = token(PortalAuthService.ROLE_ADMIN, null);
        String admin = "sf_session=" + token;
        String csrf = AdminCsrf.token(AdminCsrf.material(token, null));

        assertEquals(403, status(() -> routes.hangup(Map.of("uuid", "8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d"),
                admin, null, null, null)));
        Response ok = routes.hangup(Map.of("uuid", "8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d"),
                admin, null, null, csrf);
        assertEquals(200, ok.getStatus());

        assertEquals(403, status(() -> routes.action("apply", admin, null, null, null)));
        assertEquals(200, routes.action("apply", admin, null, null, csrf).getStatus());

        // API-key callers are not ambient: no CSRF token needed
        assertEquals(200, routes.action("apply", null, KEY, null, null).getStatus());
    }

    /* ------------------------------------------------------------------ *
     * S9/S10: controls must be truthful                                 *
     * ------------------------------------------------------------------ */

    @Test
    void gatewayWriteIsRefusedInsteadOfPretending() {
        assertEquals(401, status(() -> routes.createGateway(null, null, null, null, null)));
        String token = token(PortalAuthService.ROLE_ADMIN, null);
        String admin = "sf_session=" + token;
        String csrf = AdminCsrf.token(AdminCsrf.material(token, null));
        assertEquals(403, status(() -> routes.createGateway(admin, null, null, null, null)));
        Response r = routes.createGateway(admin, null, null, csrf, null);
        assertEquals(501, r.getStatus());
        assertTrue(String.valueOf(r.getEntity()).contains("not wired to FreeSWITCH"));
    }

    @Test
    void invalidAclCidrAndBlankExtensionPasswordAreRejectedBeforeWriting() {
        assertTrue(AdminRoutes.validCidr("allow", "10.0.0.0/8"));
        assertTrue(AdminRoutes.validCidr("deny", "2001:db8::/32"));
        assertFalse(AdminRoutes.validCidr("allow", "not-a-cidr"));
        assertFalse(AdminRoutes.validCidr("allow", "example.com/24"), "no DNS resolution for ACL entries");
        assertFalse(AdminRoutes.validCidr("allow", "10.0.0.0/99"));
        assertFalse(AdminRoutes.validCidr("maybe", "10.0.0.0/8"));

        String token = token(PortalAuthService.ROLE_ADMIN, null);
        String admin = "sf_session=" + token;
        String csrf = AdminCsrf.token(AdminCsrf.material(token, null));

        Response badCidr = routes.createAcl("10.0.0.0/99", "allow", admin, null, null, csrf, null);
        assertEquals(303, badCidr.getStatus());
        assertEquals(URI.create("/admin/acl?error=cidr-invalid"), badCidr.getLocation());

        Response badAction = routes.createAcl("10.0.0.0/8", "maybe", admin, null, null, csrf, null);
        assertEquals(URI.create("/admin/acl?error=action"), badAction.getLocation());

        Response weak = routes.createExtension("lab-1", "1001", "", admin, null, null, csrf, null);
        assertEquals(303, weak.getStatus());
        assertEquals(URI.create("/admin/directory?error=password"), weak.getLocation());

        Response sameAsExtension = routes.createExtension("lab-1", "1001", "1001", admin, null, null, csrf, null);
        assertEquals(URI.create("/admin/directory?error=password"), sameAsExtension.getLocation());

        assertEquals(403, status(() -> routes.createAcl("10.0.0.0/8", "allow", admin, null, null, null, null)));
    }

    /* ------------------------------------------------------------------ *
     * S4b: CDR scope                                                     *
     * ------------------------------------------------------------------ */

    @Test
    void cdrScopeIsPerRoleAndNeverWholeTenantForAUser() {
        assertEquals(AdminRoutes.CdrScope.ALL, AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_ADMIN, null, false), false, null).scope());
        assertEquals(AdminRoutes.CdrScope.DENY, AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_ADMIN, null, true), false, null).scope(),
                "a first-login session is not an admin");
        assertEquals(AdminRoutes.CdrScope.ALL, AdminRoutes.cdrFilter(null, true, null).scope());

        AdminRoutes.CdrFilter ops = AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_OPS, null, false), false, null);
        assertEquals(AdminRoutes.CdrScope.RESELLER, ops.scope());
        assertEquals("ops1", ops.value());

        AdminRoutes.CdrFilter gd = AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_GD, "t1", false), false, null);
        assertEquals(AdminRoutes.CdrScope.TENANT, gd.scope());
        assertEquals("t1", gd.value());

        AdminRoutes.CdrFilter user = AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_USER, "t1", false), false, "2519111");
        assertEquals(AdminRoutes.CdrScope.MSISDN, user.scope(), "USER reads its own MSISDN, not the tenant");
        assertEquals("2519111", user.value());
        assertEquals("t1", user.tenantId(), "and only inside its own tenant");

        assertEquals(AdminRoutes.CdrScope.DENY, AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_USER, "t1", false), false, null).scope());
        assertEquals(AdminRoutes.CdrScope.DENY, AdminRoutes.cdrFilter(null, false, null).scope());
        assertEquals(AdminRoutes.CdrScope.DENY, AdminRoutes.cdrFilter(session(PortalAuthService.ROLE_ADMIN, null, true), false, null).scope(),
                "a first-login session is not an admin");
    }

    /* ------------------------------------------------------------------ *
     * S11/S12: the console shows what the node really says               *
     * ------------------------------------------------------------------ */

    @Test
    void sofiaStatusIsRenderedRawAndLabelledWithThisNode() {
        routes.nodeId = "elisa-7";
        String admin = cookie(PortalAuthService.ROLE_ADMIN, null);
        String html = routes.partial("fs-status", admin, null, null);
        assertTrue(html.contains("profile external RUNNING"), "the fetched sofia status must be shown");
        assertTrue(html.contains("node=elisa-7"), "single-node scope must be visible");
    }

    @Test
    void aRecordingRowNeverPrintsTheFilesystemPath() {
        et.elisa.persist.SfRecording r = new et.elisa.persist.SfRecording();
        r.callUuid = "8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d";
        r.path = "/var/lib/freeswitch/recordings/secret.wav";
        String row = AdminRoutes.recordingRow(r);
        assertTrue(row.contains("8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d"));
        assertFalse(row.contains("secret.wav"));
        assertFalse(row.contains("/var/lib"));
    }

    @Test
    void dialplanRulesAreRangeCheckedBeforeWriting() {
        assertNull(AdminRoutes.dialplanError("rule", "^1000$", "sofia/external/1000", "100"));
        assertEquals("name", AdminRoutes.dialplanError(" ", "^1$", "a", "1"));
        assertEquals("name", AdminRoutes.dialplanError("x".repeat(65), "^1$", "a", "1"));
        assertEquals("destination", AdminRoutes.dialplanError("r", "(", "a", "1"),
                "a broken regex would never match");
        assertEquals("destination", AdminRoutes.dialplanError("r", "", "a", "1"));
        assertEquals("rule-action", AdminRoutes.dialplanError("r", "^1$", "a\r\nuuid_kill 1", "1"),
                "the action reaches an ESL command; no line breaks");
        assertEquals("rule-action", AdminRoutes.dialplanError("r", "^1$", " ", "1"));
        assertEquals("priority", AdminRoutes.dialplanError("r", "^1$", "a", "0"));
        assertEquals("priority", AdminRoutes.dialplanError("r", "^1$", "a", "10000"));
        assertEquals("priority", AdminRoutes.dialplanError("r", "^1$", "a", "abc"));
    }

    /**
     * Review 20261222-0511 finding 3: list, create and delete share one rule. A
     * global rule (tenant null) applies to every call, so only an ADMIN (or the
     * API-key caller, which keeps ADMIN reach) may manage it; a tenant rule needs
     * access to that tenant.
     */
    @Test
    void dialplanRulesAreTenantScopedForNonAdmins() {
        TenantService tenants = new TenantService() {
            @Override
            public boolean canAccess(PortalAuthService.Session session, String tenantId) {
                return session != null && tenantId != null && tenantId.equals(session.tenantId());
            }
        };
        AdminAccess.Principal admin = new AdminAccess.Principal(session(PortalAuthService.ROLE_ADMIN, null, false), false);
        AdminAccess.Principal ops = new AdminAccess.Principal(session(PortalAuthService.ROLE_OPS, null, false), false);
        AdminAccess.Principal gd = new AdminAccess.Principal(session(PortalAuthService.ROLE_GD, "t1", false), false);
        AdminAccess.Principal key = new AdminAccess.Principal(null, true);

        assertTrue(AdminRoutes.mayManageDialplanRule(admin, null, tenants), "ADMIN manages global rules");
        assertTrue(AdminRoutes.mayManageDialplanRule(admin, "t1", tenants));
        assertTrue(AdminRoutes.mayManageDialplanRule(key, null, tenants), "API key = ADMIN reach");

        assertFalse(AdminRoutes.mayManageDialplanRule(ops, null, tenants),
                "a global rule routes every tenant's calls: admin-only");
        assertFalse(AdminRoutes.mayManageDialplanRule(gd, null, tenants));
        assertFalse(AdminRoutes.mayManageDialplanRule(gd, "t2", tenants), "foreign tenant refused");
        assertTrue(AdminRoutes.mayManageDialplanRule(gd, "t1", tenants), "own tenant allowed");
        assertFalse(AdminRoutes.mayManageDialplanRule(null, "t1", tenants));
    }

    /**
     * Review 20261222-0705 finding 3: the dialplan tenant scoping is driven at the
     * list filter and the create/delete check, not only through
     * {@code mayManageDialplanRule}.
     */
    @Test
    void dialplanListFiltersByTenantAccess() {
        TenantService tenants = new TenantService() {
            @Override
            public boolean canAccess(PortalAuthService.Session session, String tenantId) {
                return session != null && tenantId != null && tenantId.equals(session.tenantId());
            }
        };
        AdminAccess.Principal gd = new AdminAccess.Principal(session(PortalAuthService.ROLE_GD, "t1", false), false);
        AdminAccess.Principal admin = new AdminAccess.Principal(session(PortalAuthService.ROLE_ADMIN, null, false), false);

        SfDialplanRule global = dialplanRule(null);
        SfDialplanRule own = dialplanRule("t1");
        SfDialplanRule foreign = dialplanRule("t2");
        List<SfDialplanRule> rules = List.of(global, own, foreign);

        // A GD session sees only its own tenant's rules; a global rule (no
        // tenant) applies to every call, so it is hidden.
        assertEquals(List.of(own), AdminRoutes.dialplanVisibleRules(rules, gd, tenants));
        // An ADMIN sees every rule.
        assertEquals(3, AdminRoutes.dialplanVisibleRules(rules, admin, tenants).size());
    }

    @Test
    void requireDialplanRuleManagedByMatchesTheListRule() {
        TenantService tenants = new TenantService() {
            @Override
            public boolean canAccess(PortalAuthService.Session session, String tenantId) {
                return session != null && tenantId != null && tenantId.equals(session.tenantId());
            }
        };
        AdminAccess.Principal ops = new AdminAccess.Principal(session(PortalAuthService.ROLE_OPS, null, false), false);
        AdminAccess.Principal gd = new AdminAccess.Principal(session(PortalAuthService.ROLE_GD, "t1", false), false);
        AdminAccess.Principal admin = new AdminAccess.Principal(session(PortalAuthService.ROLE_ADMIN, null, false), false);

        assertThrows(WebApplicationException.class,
                () -> AdminRoutes.requireDialplanRuleManagedBy(ops, (String) null, tenants),
                "a global rule is admin-only");
        assertThrows(WebApplicationException.class,
                () -> AdminRoutes.requireDialplanRuleManagedBy(ops, "t1", tenants),
                "an OPS session without access to t1 may not manage t1's rule");
        assertDoesNotThrow(() -> AdminRoutes.requireDialplanRuleManagedBy(gd, "t1", tenants));
        assertDoesNotThrow(() -> AdminRoutes.requireDialplanRuleManagedBy(admin, (String) null, tenants));
    }

    @Test
    void requireDialplanRuleManagedByForADeleteRule() {
        TenantService tenants = new TenantService() {
            @Override
            public boolean canAccess(PortalAuthService.Session session, String tenantId) {
                return session != null && tenantId != null && tenantId.equals(session.tenantId());
            }
        };
        AdminAccess.Principal ops = new AdminAccess.Principal(session(PortalAuthService.ROLE_OPS, null, false), false);
        AdminAccess.Principal gd = new AdminAccess.Principal(session(PortalAuthService.ROLE_GD, "t1", false), false);
        AdminAccess.Principal admin = new AdminAccess.Principal(session(PortalAuthService.ROLE_ADMIN, null, false), false);

        SfDialplanRule global = dialplanRule(null);
        assertThrows(WebApplicationException.class,
                () -> AdminRoutes.requireDialplanRuleManagedBy(ops, global, tenants),
                "the delete path must refuse a global rule for a non-admin");
        assertThrows(WebApplicationException.class,
                () -> AdminRoutes.requireDialplanRuleManagedBy(gd, dialplanRule("t2"), tenants),
                "the delete path must refuse a foreign tenant's rule");
        assertDoesNotThrow(() -> AdminRoutes.requireDialplanRuleManagedBy(admin, global, tenants));
    }

    @Test
    void createDialplanRuleRefusesGlobalRuleForNonAdmin() {
        String t = token(PortalAuthService.ROLE_OPS, null);
        String cookie = "sf_session=" + t;
        String csrf = AdminCsrf.token(AdminCsrf.material(t, null));
        // A global rule (no tenant) applies to every call: only an ADMIN may create it.
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> routes.createDialplanRule("n", "^1000$", "sofia/external/1000", "100", null,
                        cookie, null, null, csrf, null));
        assertEquals(403, e.getResponse().getStatus());
    }

    @Test
    void createDialplanRuleRefusesForeignTenantForAnOperator() {
        String t = token(PortalAuthService.ROLE_OPS, null);
        String cookie = "sf_session=" + t;
        String csrf = AdminCsrf.token(AdminCsrf.material(t, null));
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> routes.createDialplanRule("n", "^1000$", "sofia/external/1000", "100", "t2",
                        cookie, null, null, csrf, null));
        assertEquals(403, e.getResponse().getStatus());
    }

    /* ------------------------------------------------------------------ *
     * helpers                                                            *
     * ------------------------------------------------------------------ */

    private static String token(String role, String tenant) {
        return SignedSessionCookie.issue(SECRET, "u-" + role.toLowerCase(), role, tenant,
                Instant.now().plusSeconds(600));
    }

    private static String cookie(String role, String tenant) {
        return "sf_session=" + token(role, tenant);
    }

    private static SfDialplanRule dialplanRule(String tenantId) {
        SfDialplanRule r = new SfDialplanRule();
        r.tenantId = tenantId;
        return r;
    }

    private static PortalAuthService.Session session(String role, String tenant, boolean mustChange) {
        return new PortalAuthService.Session("tok", "ops1", role, tenant,
                Instant.now().plusSeconds(600), mustChange);
    }

    private static int status(Runnable r) {
        WebApplicationException e = assertThrows(WebApplicationException.class, r::run);
        return e.getResponse().getStatus();
    }

    private static java.nio.file.Path htmlRoot() {
        java.nio.file.Path local = java.nio.file.Path.of("app/html");
        return java.nio.file.Files.isDirectory(local)
                ? local.toAbsolutePath()
                : java.nio.file.Path.of("../app/html").toAbsolutePath();
    }
}
