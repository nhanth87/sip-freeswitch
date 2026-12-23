package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import et.elisa.persist.SipTrunkEntity;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * S10.4: the trunk form used to accept {@code 99999} as a port and silently map an
 * unknown kind to ISC / transport to UDP. The boundary now rejects with a code.
 */
class ImsAdminRoutesTest {

    private static final String SECRET = "unit-secret";

    @Test
    void validTrunkFormPassesThrough() {
        ImsAdminRoutes.TrunkForm f = ImsAdminRoutes.parseTrunkForm("5062", "10", "MRF", "TCP");
        assertNull(f.error());
        assertEquals(5062, f.port());
        assertEquals(10, f.priority());
        assertEquals(SipTrunkEntity.KIND_MRF, f.kind());
        assertEquals("TCP", f.transport());

        ImsAdminRoutes.TrunkForm defaults = ImsAdminRoutes.parseTrunkForm(null, null, null, null);
        assertNull(defaults.error());
        assertEquals(5060, defaults.port());
        assertEquals(100, defaults.priority());
        assertEquals(SipTrunkEntity.KIND_ISC, defaults.kind());
        assertEquals("UDP", defaults.transport());
    }

    @Test
    void badNumbersAndNamesAreRejectedNotRewritten() {
        assertEquals("port", ImsAdminRoutes.parseTrunkForm("99999", "10", "ISC", "UDP").error());
        assertEquals("port", ImsAdminRoutes.parseTrunkForm("abc", "10", "ISC", "UDP").error());
        assertEquals("port", ImsAdminRoutes.parseTrunkForm("0", "10", "ISC", "UDP").error());
        assertEquals("priority", ImsAdminRoutes.parseTrunkForm("5060", "0", "ISC", "UDP").error());
        assertEquals("priority", ImsAdminRoutes.parseTrunkForm("5060", "5000", "ISC", "UDP").error());
        assertEquals("kind", ImsAdminRoutes.parseTrunkForm("5060", "10", "BOGUS", "UDP").error());
        assertEquals("transport", ImsAdminRoutes.parseTrunkForm("5060", "10", "ISC", "SCTP").error());
    }

    @Test
    void adminPagesRejectTenantSessions() {
        ImsAdminRoutes routes = new ImsAdminRoutes();
        routes.auth = new PortalAuthService(SECRET, "boot", true);
        routes.apiKey = "k";
        routes.pages = new AdminPageRenderer();
        routes.nav = new AdminNavRenderer();

        String gd = "sf_session=" + SignedSessionCookie.issue(SECRET, "gd", PortalAuthService.ROLE_GD,
                "t1", Instant.now().plusSeconds(600));
        jakarta.ws.rs.WebApplicationException e = org.junit.jupiter.api.Assertions.assertThrows(
                jakarta.ws.rs.WebApplicationException.class,
                () -> routes.pages("ims", gd, null, null));
        assertEquals(403, e.getResponse().getStatus());
    }
}
