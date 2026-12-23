package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.persist.ImsSubscriber;
import et.elisa.tenant.TenantService;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * S4a/S5: tenant scoping of the profile pages. OPS only writes its own tenants,
 * GD sees its tenant, USER only its MSISDN, and never another tenant's rows.
 */
class ProfileAdminRoutesTest {

    private static final String SECRET = "unit-secret";

    private static PortalAuthService.Session session(String role, String tenant, String user) {
        return new PortalAuthService.Session("tok", user, role, tenant,
                Instant.now().plusSeconds(600), false);
    }

    private static ImsSubscriber sub(String impi, String tenant, String msisdn) {
        ImsSubscriber s = new ImsSubscriber();
        s.impi = impi;
        s.impu = "sip:" + impi;
        s.tenantId = tenant;
        s.msisdn = msisdn;
        return s;
    }

    @Test
    void profileScopeFollowsTheRole() {
        List<ImsSubscriber> all = List.of(
                sub("a@x", "t1", "111"), sub("b@x", "t2", "222"), sub("c@x", "t1", "333"));

        assertEquals(3, ProfileAdminRoutes.scopeProfiles(all,
                session(PortalAuthService.ROLE_ADMIN, null, "admin"), Set.of(), null).size());
        assertEquals(3, ProfileAdminRoutes.scopeProfiles(all, null, Set.of(), null).size(),
                "api-key callers resolve to no session and keep the ADMIN view");

        assertEquals(List.of("a@x", "c@x"), ProfileAdminRoutes.scopeProfiles(all,
                session(PortalAuthService.ROLE_OPS, null, "ops1"), Set.of("t1"), null)
                .stream().map(s -> s.impi).toList());
        assertEquals(List.of("b@x"), ProfileAdminRoutes.scopeProfiles(all,
                session(PortalAuthService.ROLE_GD, "t2", "gd1"), Set.of(), null)
                .stream().map(s -> s.impi).toList());
        assertEquals(List.of("c@x"), ProfileAdminRoutes.scopeProfiles(all,
                session(PortalAuthService.ROLE_USER, "t1", "u1"), Set.of(), "333")
                .stream().map(s -> s.impi).toList());
        assertTrue(ProfileAdminRoutes.scopeProfiles(all,
                session(PortalAuthService.ROLE_USER, "t1", "u1"), Set.of(), null).isEmpty());
    }

    @Test
    void sessionScopeHidesOtherTenantsAndOtherLines() {
        ProfileAdminRoutes.SessionScope admin = ProfileAdminRoutes.sessionScope(
                session(PortalAuthService.ROLE_ADMIN, null, "admin"), Set.of(), null);
        assertTrue(ProfileAdminRoutes.visible("t1", "111", admin));
        assertTrue(ProfileAdminRoutes.visible("t2", "222", admin));

        ProfileAdminRoutes.SessionScope gd = ProfileAdminRoutes.sessionScope(
                session(PortalAuthService.ROLE_GD, "t1", "gd1"), Set.of(), null);
        assertTrue(ProfileAdminRoutes.visible("t1", "111", gd));
        assertFalse(ProfileAdminRoutes.visible("t2", "222", gd));

        ProfileAdminRoutes.SessionScope user = ProfileAdminRoutes.sessionScope(
                session(PortalAuthService.ROLE_USER, "t1", "u1"), Set.of(), "111");
        assertTrue(ProfileAdminRoutes.visible("t1", "111", user));
        assertFalse(ProfileAdminRoutes.visible("t1", "333", user), "USER is MSISDN-scoped");

        ProfileAdminRoutes.SessionScope ops = ProfileAdminRoutes.sessionScope(
                session(PortalAuthService.ROLE_OPS, null, "ops1"), Set.of("t1"), null);
        assertTrue(ProfileAdminRoutes.visible("t1", "111", ops));
        assertFalse(ProfileAdminRoutes.visible("t2", "222", ops));

        ProfileAdminRoutes.SessionScope opsNoTenant = ProfileAdminRoutes.sessionScope(
                session(PortalAuthService.ROLE_OPS, null, "ops1"), Set.of(), null);
        assertFalse(ProfileAdminRoutes.visible("t1", "111", opsNoTenant));
    }

    @Test
    void onlyOperatorsAndOwnersMayWriteATenant() {
        TenantService ownersT1 = new TenantService() {
            @Override
            public boolean canAccess(PortalAuthService.Session s, String tenantId) {
                return "t1".equals(tenantId) && s != null && (s.isGd() || "ops1".equals(s.username()));
            }
        };
        assertTrue(ProfileAdminRoutes.canWriteTenant(
                session(PortalAuthService.ROLE_ADMIN, null, "admin"), false, ownersT1, "t2"));
        assertTrue(ProfileAdminRoutes.canWriteTenant(null, true, ownersT1, "t2"));
        assertTrue(ProfileAdminRoutes.canWriteTenant(
                session(PortalAuthService.ROLE_OPS, null, "ops1"), false, ownersT1, "t1"));
        assertFalse(ProfileAdminRoutes.canWriteTenant(
                session(PortalAuthService.ROLE_OPS, null, "ops1"), false, ownersT1, "t2"),
                "OPS must not write another reseller's tenant");
        assertTrue(ProfileAdminRoutes.canWriteTenant(
                session(PortalAuthService.ROLE_GD, "t1", "gd1"), false, ownersT1, "t1"));
        assertFalse(ProfileAdminRoutes.canWriteTenant(
                session(PortalAuthService.ROLE_USER, "t1", "u1"), false, ownersT1, "t1"),
                "USER never writes profiles");
        assertFalse(ProfileAdminRoutes.canWriteTenant(
                session(PortalAuthService.ROLE_OPS, null, "ops1"), false, ownersT1, null));
    }

    @Test
    void takeoverOfAnotherTenantsSubscriberIsRefused() {
        TenantService ownersT1 = new TenantService() {
            @Override
            public boolean canAccess(PortalAuthService.Session s, String tenantId) {
                return "t1".equals(tenantId);
            }
        };
        PortalAuthService.Session ops = session(PortalAuthService.ROLE_OPS, null, "ops1");
        assertFalse(ProfileAdminRoutes.mayOverwriteTenant(ops, false, ownersT1, "t2"));
        assertTrue(ProfileAdminRoutes.mayOverwriteTenant(ops, false, ownersT1, "t1"));
        assertFalse(ProfileAdminRoutes.mayOverwriteTenant(ops, false, ownersT1, null),
                "an unowned subscriber is ADMIN/key only");
        assertTrue(ProfileAdminRoutes.mayOverwriteTenant(
                session(PortalAuthService.ROLE_ADMIN, null, "admin"), false, ownersT1, null));
    }

    @Test
    void pagesAdmitTenantRolesButNotAnonymous() {
        ProfileAdminRoutes routes = new ProfileAdminRoutes();
        routes.auth = new PortalAuthService(SECRET, "boot", true);
        routes.pages = new AdminPageRenderer();
        routes.nav = new AdminNavRenderer();
        routes.apiKey = "k";

        WebApplicationException anonymous = assertThrows(WebApplicationException.class,
                () -> routes.pages("profiles", null, null, null, null));
        assertEquals(401, anonymous.getResponse().getStatus());

        for (String role : new String[] {PortalAuthService.ROLE_GD,
                PortalAuthService.ROLE_USER, PortalAuthService.ROLE_TENANT}) {
            String token = SignedSessionCookie.issue(SECRET, "u", role, "t1", Instant.now().plusSeconds(60));
            assertEquals(200, routes.pages("sessions", "sf_session=" + token, null, null, null).getStatus(),
                    role + " was promised this page by the nav");
        }
        String mustChange = SignedSessionCookie.issue(SECRET, "admin", PortalAuthService.ROLE_ADMIN,
                null, Instant.now().plusSeconds(60));
        // A bootstrap-credential session is redirected to the password page by resolve()'s
        // must-change lookup only when a user store is present; here the role check stands.
        Response r = routes.pages("profiles", "sf_session=" + mustChange, null, null, null);
        assertEquals(200, r.getStatus());
    }
}
