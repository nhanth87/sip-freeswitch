package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class EpcAdminNavTest {

    private final AdminNavRenderer nav = new AdminNavRenderer();

    private String rail(String role, String path) {
        var session = new PortalAuthService.Session("t", "u", role, "t1", Instant.now().plusSeconds(60));
        return nav.vars(session, path).get("{{NAV_RAIL}}");
    }

    @Test
    void adminSeesTheEpcConsole() {
        String rail = rail(PortalAuthService.ROLE_ADMIN, "/admin/epc/subscribers");
        assertTrue(rail.contains(">EPC</span>"));
        assertTrue(rail.contains("href=\"/admin/epc\""));
        assertTrue(rail.contains("href=\"/admin/epc/subscribers\""));
        assertTrue(rail.contains("href=\"/admin/epc/policy\""));
        assertTrue(rail.contains("href=\"/admin/epc/config\""));
        assertTrue(rail.contains("href=\"/admin/epc/audit\""));
    }

    @Test
    void gdAndUserDoNotSeeEpcLinks() {
        for (String role : new String[] {PortalAuthService.ROLE_GD, PortalAuthService.ROLE_USER,
                PortalAuthService.ROLE_TENANT}) {
            assertFalse(rail(role, "/admin/portal").contains("/admin/epc"), role + " has no EPC console");
        }
    }

    @Test
    void topologyLinkIsOnlyActiveOnItsOwnPage() {
        String onTopology = rail(PortalAuthService.ROLE_ADMIN, "/admin/epc");
        assertTrue(onTopology.contains("sf-rail-link active\" href=\"/admin/epc\""));

        String onSubscribers = rail(PortalAuthService.ROLE_ADMIN, "/admin/epc/subscribers");
        assertFalse(onSubscribers.contains("sf-rail-link active\" href=\"/admin/epc\""));
        assertTrue(onSubscribers.contains("sf-rail-link active\" href=\"/admin/epc/subscribers\""));
    }
}
