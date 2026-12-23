package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.esl.EslClient;
import et.elisa.esl.FsLinkStatusService;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S1/S6/S10.2 on the FreeSWITCH control routes. */
class FsControlRoutesTest {

    private static final String SECRET = "unit-secret";
    private static final String KEY = "unit-key";

    @TempDir
    Path confRoot;

    private FsControlRoutes routes;

    @BeforeEach
    void setUp() {
        routes = new FsControlRoutes();
        routes.auth = new PortalAuthService(SECRET, "boot", true);
        routes.apiKey = KEY;
        routes.pages = new AdminPageRenderer();
        routes.pages.configuredRoot = Optional.of(htmlRoot().toString());
        routes.nav = new AdminNavRenderer();
        routes.conf = new FsConfService(Optional.of(confRoot.toString()), "");
        routes.esl = new EslClient() {
            @Override
            public String api(String command) {
                return "+OK " + command;
            }
        };
        routes.fs = new FsLinkStatusService() {
            @Override
            public Map<String, Object> status() {
                return Map.of("eslLive", false, "channels", 0L, "sofia", "");
            }
        };
    }

    @Test
    void softReloadOnlySucceedsWhenBothCommandsSucceed() {
        assertTrue((Boolean) FsControlRoutes.softReloadResult("+OK", "+OK").get("ok"));
        assertFalse((Boolean) FsControlRoutes.softReloadResult("-ERR xml", "+OK").get("ok"));
        Map<String, Object> rescanFailed = FsControlRoutes.softReloadResult("+OK", "-ERR no profile");
        assertFalse((Boolean) rescanFailed.get("ok"), "a failed rescan must not read as done");
        assertTrue(String.valueOf(rescanFailed.get("message")).contains("sofia rescan"));
    }

    @Test
    void pagesAreOperatorOnly() {
        assertEquals(303, routes.page(null, null, null).getStatus());
        String gd = cookie(PortalAuthService.ROLE_GD, "t1");
        assertEquals(303, routes.page(gd, null, null).getStatus());
        assertEquals(403, status(() -> routes.detail(gd, null, null)));
        assertEquals(200, routes.page(cookie(PortalAuthService.ROLE_ADMIN, null), null, null).getStatus());
        assertEquals(200, routes.page(null, KEY, null).getStatus());
    }

    @Test
    void writesRequireCsrfForCookieSessions() {
        String token = SignedSessionCookie.issue(SECRET, "admin", PortalAuthService.ROLE_ADMIN,
                null, Instant.now().plusSeconds(600));
        String admin = "sf_session=" + token;
        String csrf = AdminCsrf.token(AdminCsrf.material(token, null));
        assertEquals(403, status(() -> routes.softReload(admin, null, null, null)));
        assertEquals(200, routes.softReload(admin, null, null, csrf).getStatus());
        assertEquals(403, status(() -> routes.hardRestart(admin, null, null, null)));

        // hard restart without a configured command reports the failure, never success
        Response r = routes.hardRestart(admin, null, null, csrf);
        assertEquals(502, r.getStatus());
        assertEquals(false, ((Map<?, ?>) r.getEntity()).get("ok"));
    }

    private static String cookie(String role, String tenant) {
        return "sf_session=" + SignedSessionCookie.issue(SECRET, "u", role, tenant,
                Instant.now().plusSeconds(600));
    }

    private static int status(Runnable r) {
        WebApplicationException e = assertThrows(WebApplicationException.class, r::run);
        return e.getResponse().getStatus();
    }

    private static Path htmlRoot() {
        Path local = Path.of("app/html");
        return java.nio.file.Files.isDirectory(local)
                ? local.toAbsolutePath()
                : Path.of("../app/html").toAbsolutePath();
    }
}
