package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.epc.EpcAdminPort;
import et.elisa.epc.EpcJson;
import et.elisa.epc.EpcNode;
import et.elisa.epc.EpcNodeHistory;
import et.elisa.epc.EpcResponse;
import et.elisa.esl.FreeSwitchRaBridge;
import et.elisa.ims.cx.DiameterRaBridge;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Console routes against a fake {@link EpcAdminPort}: every route is called
 * directly, no EPC node and no Quarkus runtime are used.
 */
class EpcAdminRoutesTest {

    private static final String SESSION_SECRET = "test-secret";
    private static final String ELISA_KEY = "elisa-admin-key";
    private static final EpcNode HSS = new EpcNode("hss", "http://epc-hss:8099");
    private static final EpcNode PCRF = new EpcNode("pcrf", "http://epc-pcrf:8099");
    private static final String IMSI = "001010000000001";

    private EpcAdminRoutes routes;
    private FakePort port;
    private String adminCookie;
    private String adminCsrf;

    @BeforeEach
    void setUp() {
        routes = new EpcAdminRoutes();
        routes.pages = new AdminPageRenderer();
        // Without CDI the @ConfigProperty stays empty; point the renderer at the
        // on-disk templates the same way sf.html-dir does in a deployment.
        routes.pages.configuredRoot = java.util.Optional.of(htmlRoot().toString());
        routes.nav = new AdminNavRenderer();
        routes.auth = new PortalAuthService(SESSION_SECRET, "admin", true);
        port = new FakePort(HSS, PCRF);
        routes.epc = port;
        routes.history = new EpcNodeHistory();
        routes.apiKey = ELISA_KEY;
        routes.nodeId = "elisa-1";
        routes.pageMax = 50;

        String token = sessionToken("admin", PortalAuthService.ROLE_ADMIN, null);
        adminCookie = "sf_session=" + token;
        adminCsrf = AdminCsrf.token(AdminCsrf.material(token, null));
    }

    /* ------------------------------------------------------------------ *
     * Roles                                                               *
     * ------------------------------------------------------------------ */

    @Test
    void everyPageIsAdminOnlyOnTheServer() {
        String gd = "sf_session=" + sessionToken("gd1", PortalAuthService.ROLE_GD, "t1");
        String user = "sf_session=" + sessionToken("u1", PortalAuthService.ROLE_USER, null);

        for (Response r : List.of(
                routes.topologyPage(null, null, null),
                routes.subscribersPage(null, null, null),
                routes.subscriberPage(IMSI, null, null, null),
                routes.sessionsPage(null, null, null),
                routes.policyPage(null, null, null),
                routes.configPage(null, null, null),
                routes.auditPage(null, null, null))) {
            assertEquals(303, r.getStatus(), "anonymous goes to login");
            assertEquals(URI.create("/admin/login"), r.getLocation());
        }
        for (Response r : List.of(
                routes.topologyPage(gd, null, null),
                routes.subscribersPage(gd, null, null),
                routes.subscriberPage(IMSI, gd, null, null),
                routes.sessionsPage(gd, null, null),
                routes.policyPage(gd, null, null),
                routes.configPage(gd, null, null),
                routes.auditPage(gd, null, null),
                routes.topologyPage(user, null, null),
                routes.subscribersPage(user, null, null))) {
            assertEquals(403, r.getStatus(), "GD and USER have no EPC console");
        }
        for (Response r : List.of(
                routes.topologyPage(adminCookie, null, null),
                routes.subscribersPage(adminCookie, null, null),
                routes.subscriberPage(IMSI, adminCookie, null, null),
                routes.sessionsPage(adminCookie, null, null),
                routes.policyPage(adminCookie, null, null),
                routes.configPage(adminCookie, null, null),
                routes.auditPage(adminCookie, null, null),
                routes.topologyPage(null, ELISA_KEY, null))) {
            assertEquals(200, r.getStatus());
        }
    }

    @Test
    void fragmentsAreAdminOnlyToo() {
        String gd = "sf_session=" + sessionToken("gd1", PortalAuthService.ROLE_GD, "t1");
        assertThrows(WebApplicationException.class, () -> routes.subscribersPartial(null, null, null,
                gd, null, null));
        assertThrows(WebApplicationException.class, () -> routes.sessionsPartial(gd, null, null));
        assertThrows(WebApplicationException.class, () -> routes.policyPartial(null, gd, null, null));
        assertThrows(WebApplicationException.class, () -> routes.configPartial(gd, null, null));
        assertThrows(WebApplicationException.class, () -> routes.auditPartial(null, null, gd, null, null));
        assertThrows(WebApplicationException.class, () -> routes.topologyPartial(gd, null, null));
    }

    /* ------------------------------------------------------------------ *
     * Topology                                                            *
     * ------------------------------------------------------------------ */

    @Test
    void topologyTellsUpDownAndUnreachableApartByTextNotColour() {
        port.answer = (method, node, path) -> node.name().equals("hss")
                ? ok("hss", path, map("status", "UP", "links", map(
                        "s6a", map("live", true), "gtp", map("live", false))))
                : down("pcrf", path);
        String html = routes.topologyPartial(adminCookie, null, null);
        assertTrue(html.contains("hss") && html.contains("pcrf"));
        assertTrue(html.contains("● UP"), "up has a marker and the word");
        assertTrue(html.contains("○ DOWN"), "down has a marker and the word");
        assertTrue(html.contains("[UNREACHABLE]"), "a node that did not answer says so");
        assertTrue(html.contains("connection refused"));
        assertTrue(html.contains("S6a") && html.contains("GTP-C"));
        assertTrue(html.contains("last answer") || html.contains("no answer yet"));
        assertTrue(html.contains("answered"), "a reachable node shows when it answered");
    }

    @Test
    void topologyShowsNoNodeConfigured() {
        port.nodes = List.of();
        String html = routes.topologyPartial(adminCookie, null, null);
        assertTrue(html.contains("No EPC node configured"));
    }

    @Test
    void topologyShowsConfigurationWarnings() {
        port.configErrors = List.of("node 'x': base URL must start with http:// or https://");
        String html = routes.topologyPartial(adminCookie, null, null);
        assertTrue(html.contains("Configuration warnings"));
        assertTrue(html.contains("base URL must start with"));
    }

    @Test
    void topologyShowsTheImsLinksElisaKnows() {
        routes.cx = new DiameterRaBridge() {
            @Override public boolean peerReady() { return true; }
            @Override public boolean peerConnected() { return true; }
            @Override public boolean bound() { return true; }
        };
        routes.fs = new FreeSwitchRaBridge() {
            @Override public boolean live() { return false; }
        };
        String html = routes.topologyPartial(adminCookie, null, null);
        assertTrue(html.contains("Cx peer"));
        assertTrue(html.contains("peerReady=true"));
        assertTrue(html.contains("ESL"));
        assertTrue(html.contains("eslLive=false"));
        assertTrue(html.contains("elisa-1"));
    }

    @Test
    void topologyStaysStaleAwareAfterAFailure() {
        port.answer = (method, node, path) -> ok(node.name(), path, map("status", "UP", "links", Map.of()));
        routes.topologyPartial(adminCookie, null, null);
        port.answer = (method, node, path) -> down(node.name(), path);
        String html = routes.topologyPartial(adminCookie, null, null);
        assertTrue(html.contains("(STALE)"), "the last answer is shown as stale, not as current");
    }

    /* ------------------------------------------------------------------ *
     * Subscribers                                                         *
     * ------------------------------------------------------------------ */

    @Test
    void subscriberListRendersRowsPagingAndEscapesEveryApiValue() {
        port.answer = (method, node, path) -> ok("hss", path, map(
                "items", List.of(map(
                        "imsi", IMSI,
                        "msisdn", "<script>alert(1)</script>",
                        "enabled", true,
                        "defaultApn", "x\"><img src=x onerror=alert(1)>",
                        "purged", false,
                        "servingMmeHost", "mme1\" onmouseover=\"alert(2)",
                        "impuRegState", "REGISTERED")),
                "limit", 20, "offset", 0, "total", 45));
        String html = routes.subscribersPartial(null, null, null, adminCookie, null, null);
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"), "hostile MSISDN must be escaped");
        assertFalse(html.contains("<img src=x"), "hostile APN must be escaped");
        assertFalse(html.contains("onmouseover=\"alert"), "hostile MME must be escaped");
        assertTrue(html.contains("total 45"));
        assertTrue(html.contains("next →"), "a second page exists");
        assertFalse(html.contains("← prev"), "first page has no previous");
    }

    @Test
    void subscriberListErrorIsNeverAnEmptyTable() {
        List<EpcResponse> errors = List.of(
                status("hss", "/x", 401, map("error", "invalid X-EPC-Admin-Key", "status", 401)),
                status("hss", "/x", 503, map("error", "datastore down", "status", 503)),
                new EpcResponse("hss", "GET", "/x", 0, "", null, "timeout after 4000 ms", 4000, Instant.now()),
                down("hss", "/x"));
        List<String> states = new ArrayList<>();
        for (EpcResponse error : errors) {
            port.calls.clear();
            port.answer = (method, node, path) -> error;
            String html = routes.subscribersPartial(null, null, null, adminCookie, null, null);
            assertFalse(html.contains("No subscriber"), "an error is not an empty list: " + html);
            assertFalse(html.contains("<table"), "no data table on error: " + html);
            states.add(html.contains("UNAUTHORIZED") ? "UNAUTHORIZED"
                    : html.contains("UNAVAILABLE") ? "UNAVAILABLE"
                    : html.contains("TIMEOUT") ? "TIMEOUT" : "UNREACHABLE");
        }
        assertEquals(List.of("UNAUTHORIZED", "UNAVAILABLE", "TIMEOUT", "UNREACHABLE"), states,
                "each failure keeps its own state");
    }

    @Test
    void subscriberListWithoutHssNodeSaysSo() {
        port.nodes = List.of(PCRF);
        String html = routes.subscribersPartial(null, null, null, adminCookie, null, null);
        assertTrue(html.contains("NOT CONFIGURED"));
        assertTrue(html.contains("hss"));
    }

    @Test
    void subscriberDetailShowsRegistrationAndNeverTheKeys() {
        port.answer = (method, node, path) -> path.endsWith("/registration")
                ? ok("hss", path, map("servingMmeHost", "mme1", "impuRegState", "REGISTERED",
                        "purged", false, "enabled", true))
                : ok("hss", path, map("imsi", IMSI, "msisdn", "+251911000001", "enabled", true,
                        "mcc", "001", "mnc", "01", "defaultApn", "internet", "purged", false,
                        "servingMmeHost", "mme1", "impuRegState", "REGISTERED",
                        "impi", IMSI + "@ims.lab", "impus", List.of("sip:" + IMSI + "@ims.lab"),
                        "serviceProfileJson", "{\"ifc\":[]}",
                        "ki", "deadbeefdeadbeefdeadbeefdeadbeef",
                        "apns", List.of(map("apn", "internet", "pdnType", "IPV4V6", "qci", 9,
                                "arpPriority", 8, "preemptionCapability", false,
                                "preemptionVulnerability", true, "apnAmbrUlBps", 1, "apnAmbrDlBps", 1,
                                "ims", true))));
        String html = routes.subscriberDetail(IMSI, adminCookie, null, null);
        assertTrue(html.contains("Registration state"));
        assertTrue(html.contains("mme1"));
        assertTrue(html.contains("Edit subscriber"));
        assertTrue(html.contains("autocomplete=\"off\""), "Ki / OPc fields are not autocompleted");
        assertFalse(html.contains("deadbeefdeadbeef"), "a stored key is never shown");
        assertTrue(html.contains("internet"));
        assertTrue(html.contains("IMS identity"));
        assertTrue(html.contains("name=\"csrf\" value=\"" + adminCsrf + "\""));
    }

    @Test
    void subscriberDetailErrorShowsStateAndNoForms() {
        port.answer = (method, node, path) -> status("hss", path, 404, map("error", "subscriber not found: " + IMSI, "status", 404));
        String html = routes.subscriberDetail(IMSI, adminCookie, null, null);
        assertTrue(html.contains("[NOT FOUND]"));
        assertFalse(html.contains("Edit subscriber"));
        assertFalse(html.contains("Suspend"));
    }

    @Test
    void createValidatesBeforeCallingTheNode() {
        String out = routes.createSubscriber(adminCookie, null, null, adminCsrf, "12", "+251911000001",
                null, null, "true", null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        assertTrue(out.contains("imsi"));
        // W32: the range now follows TS 23.003 §2.2 (max 15 digits, no 14-digit minimum).
        assertTrue(out.contains("6-15 digits"));
        assertTrue(port.calls.isEmpty(), "invalid input must not reach the node");
    }

    @Test
    void createPostsJsonAndReportsEveryDiameterMessage() {
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "created", true,
                "diameter", map("linkUp", true, "messages", List.of(
                        map("command", "CLR", "sent", true),
                        map("command", "RTR", "sent", false, "reason", "no S-CSCF bound")))));
        String out = routes.createSubscriber(adminCookie, null, null, adminCsrf, IMSI, "+251911000001",
                "001", "01", "true", "internet", "9", "8", null, "true", "1000", "2000", "0",
                "465b5ce8b199b49faa5f0a2ee238a6bc", "cd63cb71954a9f4e48a5994e37a02baf", "8000",
                "internet", "9", "8", "100", "200", null, null, null);
        assertEquals(1, port.calls.size());
        Call call = port.calls.get(0);
        assertEquals("POST", call.method());
        assertEquals("/epc/admin/subscribers", call.path());
        assertEquals("admin", call.actor());
        assertTrue(call.body().contains("\"imsi\":\"" + IMSI + "\""));
        assertTrue(call.body().contains("\"ki\":\"465b5ce8b199b49faa5f0a2ee238a6bc\""));
        assertTrue(out.contains("Network effect"));
        assertTrue(out.contains("CLR") && out.contains("[SENT]"));
        assertTrue(out.contains("RTR") && out.contains("[NOT SENT]") && out.contains("no S-CSCF bound"));
    }

    @Test
    void apiErrorIsShownWithItsFieldName() {
        port.answer = (method, node, path) -> status("hss", path, 400,
                map("error", "bad input: msisdn must be E.164", "field", "msisdn", "status", 400));
        String out = routes.createSubscriber(adminCookie, null, null, adminCsrf, IMSI, "+251911000001",
                null, null, "true", null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        assertTrue(out.contains("BAD REQUEST"));
        assertTrue(out.contains("msisdn"));
        assertTrue(out.contains("must be E.164"));
    }

    @Test
    void suspendNeedsTheInPageConfirmationAndReportsTheEffect() {
        String without = routes.suspendSubscriber(IMSI, adminCookie, null, null, adminCsrf, null);
        assertTrue(without.contains("confirm"));
        assertTrue(port.calls.isEmpty());

        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "suspended", true,
                "diameter", map("linkUp", false, "messages", List.of(map("command", "CLR", "sent", false,
                        "reason", "no serving MME")))));
        String out = routes.suspendSubscriber(IMSI, adminCookie, null, null, adminCsrf, "detach");
        assertEquals("POST", port.calls.get(0).method());
        assertEquals("/epc/admin/subscribers/" + IMSI + "/suspend", port.calls.get(0).path());
        assertTrue(out.contains("no serving MME"));
        assertTrue(out.contains("Diameter link:"));
    }

    @Test
    void deleteAndSimNeedConfirmation() {
        assertTrue(routes.deleteSubscriber(IMSI, adminCookie, null, null, adminCsrf, "nope").contains("confirm"));
        assertTrue(routes.changeSim(IMSI, adminCookie, null, null, adminCsrf, null, null, null, null, null, null)
                .contains("confirm"));
        assertTrue(port.calls.isEmpty());
    }

    @Test
    void changeSimValidatesKeys() {
        String out = routes.changeSim(IMSI, adminCookie, null, null, adminCsrf, "detach", null,
                "zz", null, null, null);
        assertTrue(out.contains("ki"));
        assertTrue(out.contains("32 hex"));
        assertTrue(port.calls.isEmpty());
    }

    @Test
    void updateSendsOnlyTheGivenFields() {
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "updated", true));
        routes.updateSubscriber(IMSI, adminCookie, null, null, adminCsrf, "", "", "", "false",
                "", "", "", "", "", "", "", "", "", "", "");
        Call call = port.calls.get(0);
        assertEquals("PUT", call.method());
        assertEquals("/epc/admin/subscribers/" + IMSI, call.path());
        assertTrue(call.body().contains("\"enabled\":false"));
        assertFalse(call.body().contains("\"qci\""), "blank keeps the current value");
        assertFalse(call.body().contains("\"msisdn\""), "blank keeps the current value");
        assertFalse(call.body().contains("\"ki\""), "keys are only sent when entered");
    }

    @Test
    void deleteSendsTheDeleteAndReportsTheDiameterEffect() {
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "deleted", true,
                "diameter", map("linkUp", true, "messages", List.of(map("command", "CLR", "sent", true)))));
        String out = routes.deleteSubscriber(IMSI, adminCookie, null, null, adminCsrf, "delete");
        assertEquals("DELETE", port.calls.get(0).method());
        assertEquals("/epc/admin/subscribers/" + IMSI, port.calls.get(0).path());
        assertTrue(out.contains("CLR"));
    }

    @Test
    void changeSimSendsNewIdentityAndKeys() {
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", "001010000000002", "applied", true));
        routes.changeSim(IMSI, adminCookie, null, null, adminCsrf, "detach", "001010000000002",
                "465b5ce8b199b49faa5f0a2ee238a6bc", "cd63cb71954a9f4e48a5994e37a02baf", "8000", "true");
        Call call = port.calls.get(0);
        assertEquals("/epc/admin/subscribers/" + IMSI + "/sim", call.path());
        assertTrue(call.body().contains("\"newImsi\":\"001010000000002\""));
        assertTrue(call.body().contains("\"resetSqn\":true"));
        assertTrue(call.body().contains("\"ki\":\"465b5ce8b199b49faa5f0a2ee238a6bc\""));
    }

    @Test
    void policyDeleteSendsDelete() {
        port.answer = (method, node, path) -> ok("pcrf", path, map("apn", "internet", "name", "gold",
                "deleted", true));
        String out = routes.deletePolicy(adminCookie, null, null, adminCsrf, "internet", "gold", "delete");
        assertEquals("DELETE", port.calls.get(0).method());
        assertEquals("/epc/pcrf/rules/internet/gold", port.calls.get(0).path());
        assertTrue(out.contains("deleted"));
    }

    @Test
    void apnProfileUpsertAndDeleteTargetTheDocumentedPaths() {
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "applied", true));
        routes.upsertApn(IMSI, adminCookie, null, null, adminCsrf, "internet", "IPV4V6", "9",
                "8", null, "true", "100", "200", "true", "0");
        assertEquals("PUT", port.calls.get(0).method());
        assertEquals("/epc/admin/subscribers/" + IMSI + "/apn/internet", port.calls.get(0).path());
        assertTrue(port.calls.get(0).body().contains("\"defaultApn\":true"));

        routes.deleteApn(IMSI, adminCookie, null, null, adminCsrf, "internet", "delete");
        assertEquals("DELETE", port.calls.get(1).method());
        assertEquals("/epc/admin/subscribers/" + IMSI + "/apn/internet", port.calls.get(1).path());
    }

    @Test
    void imsIdentitySendsImpiImpusAndServiceProfile() {
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "applied", true));
        routes.setImsIdentity(IMSI, adminCookie, null, null, adminCsrf, IMSI + "@ims.lab",
                "sip:" + IMSI + "@ims.lab\nsip:other@ims.lab", "{\"ifc\":[]}");
        Call call = port.calls.get(0);
        assertEquals("PUT", call.method());
        assertEquals("/epc/admin/subscribers/" + IMSI + "/ims", call.path());
        assertTrue(call.body().contains("\"impi\":\"" + IMSI + "@ims.lab\""));
        assertTrue(call.body().contains("sip:other@ims.lab"));
        assertTrue(call.body().contains("serviceProfileJson"));
    }

    /* ------------------------------------------------------------------ *
     * Live sessions                                                       *
     * ------------------------------------------------------------------ */

    @Test
    void sessionsPartialRendersEveryRowOfTheAnswerWithAConfirmedDisconnect() {
        port.answer = (method, node, path) -> node.name().equals("hss")
                ? ok("hss", path, map("items", List.of(map(
                        "sessionId", "pgw|" + IMSI + "/5", "role", "pgw", "imsi", IMSI,
                        "apn", "internet", "ebi", 5, "ueIpv4", "10.64.0.2", "state", "ACTIVE",
                        "ownerNodeId", "epc-pgw-1", "s11cTeid", "", "s5cTeid", "0x7777",
                        "bearers", List.of(map("ebi", 5, "kind", "default"),
                                map("ebi", 6, "kind", "dedicated")))),
                        "total", 1, "limit", 50, "offset", 0))
                : status("pcrf", path, 401, map("error", "missing X-EPC-Admin-Key"));
        String html = routes.sessionsPartial(adminCookie, null, null);

        assertTrue(html.contains(IMSI), "the IMSI is rendered from the answer");
        assertTrue(html.contains("5(default), 6(dedicated)"), "bearers and their kind");
        assertTrue(html.contains("value=\"pgw|" + IMSI + "/5\""), "the session id travels in the form");
        assertTrue(html.contains("name=\"csrf\" value=\"" + adminCsrf + "\""));
        assertTrue(html.contains("hx-post=\"/admin/epc/sessions/hss/disconnect\""));
        assertTrue(html.contains("x-data=\"epcConfirm()\""), "in-page confirmation, no window.confirm");
        assertTrue(html.contains("UNAUTHORIZED"), "a failed node renders its state");
        assertTrue(html.contains("missing X-EPC-Admin-Key"), "and the reason");
    }

    @Test
    void sessionsPartialShowsNoNodeConfigured() {
        port.nodes = List.of();
        assertTrue(routes.sessionsPartial(adminCookie, null, null).contains("No EPC node configured"));
    }

    @Test
    void disconnectPostsTheSessionIdAndRendersTheProcedure() {
        port.answer = (method, node, path) -> ok("hss", path, map(
                "sessionId", "pgw|" + IMSI + "/5", "imsi", IMSI, "ebi", 5,
                "procedure", map("message", "Delete Bearer Request", "sent", true, "sequence", 9)));
        String out = routes.disconnectSession("hss", adminCookie, null, null, adminCsrf,
                "pgw|" + IMSI + "/5", "disconnect");
        Call call = port.calls.get(0);
        assertEquals("POST", call.method());
        assertEquals("/epc/admin/sessions/disconnect", call.path());
        assertTrue(call.body().contains("\"sessionId\":\"pgw|" + IMSI + "/5\""));
        assertTrue(out.contains("Delete Bearer Request"), "the procedure is reported, not just 202");
    }

    @Test
    void disconnectNeedsTheConfirmationAndAWellFormedSessionId() {
        assertTrue(routes.disconnectSession("hss", adminCookie, null, null, adminCsrf,
                "pgw|" + IMSI + "/5", null).contains("confirm"));
        assertTrue(port.calls.isEmpty(), "no EPC call without the acknowledgement");

        String bad = routes.disconnectSession("hss", adminCookie, null, null, adminCsrf,
                "../../etc/passwd", "disconnect");
        assertTrue(bad.contains("sessionId"));
        assertTrue(port.calls.isEmpty(), "no EPC call with a hand-made session id");
    }

    @Test
    void disconnectOnAnUnconfiguredNodeSaysSo() {
        assertTrue(routes.disconnectSession("nope", adminCookie, null, null, adminCsrf,
                "pgw|" + IMSI + "/5", "disconnect").contains("NOT CONFIGURED"));
    }

    /* ------------------------------------------------------------------ *
     * CSRF                                                                *
     * ------------------------------------------------------------------ */
    @Test
    void everyWriteRefusesAMissingOrForeignCsrfToken() {
        for (Runnable write : List.<Runnable>of(
                () -> routes.createSubscriber(adminCookie, null, null, null, IMSI, "+251911000001",
                        null, null, "true", null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null),
                () -> routes.suspendSubscriber(IMSI, adminCookie, null, null, "forged", "detach"),
                () -> routes.deleteApn(IMSI, adminCookie, null, null, null, "internet", "delete"),
                () -> routes.putPolicy(adminCookie, null, null, null, "internet", "gold", null, null,
                        null, null, null, null, null, null, null, null, null, null),
                () -> routes.putConfig("hss", "epc.up.urr.mode", adminCookie, null, null, null, "off"),
                () -> routes.disconnectSession("hss", adminCookie, null, null, null,
                        "pgw|" + IMSI + "/5", "disconnect"))) {
            WebApplicationException e = assertThrows(WebApplicationException.class, write::run);
            assertEquals(403, e.getResponse().getStatus());
        }
        assertTrue(port.calls.isEmpty());
    }

    @Test
    void apiKeyCallersGetTheirOwnCsrfToken() {
        String keyCsrf = AdminCsrf.token(AdminCsrf.material(null, ELISA_KEY));
        port.answer = (method, node, path) -> ok("hss", path, map("imsi", IMSI, "resumed", true));
        routes.resumeSubscriber(IMSI, null, ELISA_KEY, null, keyCsrf);
        assertEquals(1, port.calls.size());
        assertEquals("admin-key", port.calls.get(0).actor());
    }

    /* ------------------------------------------------------------------ *
     * PCC policy                                                          *
     * ------------------------------------------------------------------ */

    @Test
    void policyListEscapesRuleNamesAndShowsTheFilter() {
        port.answer = (method, node, path) -> ok("pcrf", path, map("rules", List.of(map(
                "apn", "internet", "name", "<img src=x onerror=alert(1)>", "qci", 9,
                "arpPriority", 8, "mbrUlBps", 1, "mbrDlBps", 2, "ratingGroup", 10, "gatingOpen", true))));
        String html = routes.policyPartial("internet", adminCookie, null, null);
        assertTrue(html.contains("&lt;img src=x onerror=alert(1)&gt;"));
        assertFalse(html.contains("<img src=x"));
        assertTrue(html.contains("internet"));
        assertTrue(port.calls.get(0).path().contains("apn=internet"));
    }

    @Test
    void policyPutSendsFormEncodedFields() {
        port.answer = (method, node, path) -> ok("pcrf", path, map("apn", "internet", "rule", "gold",
                "rarSessions", 2));
        String out = routes.putPolicy(adminCookie, null, null, adminCsrf, "internet", "gold", "5",
                "7", "true", "false", "1000", "2000", "100", "200", "10", "svc", "[]", "true");
        Call call = port.calls.get(0);
        assertEquals("PUT", call.method());
        assertEquals("/epc/pcrf/rules/internet/gold", call.path());
        assertEquals("application/x-www-form-urlencoded", call.contentType());
        assertTrue(call.body().contains("qci=5"));
        assertTrue(call.body().contains("arp=7"));
        assertTrue(call.body().contains("ratingGroup=10"));
        assertTrue(out.contains("rarSessions"));
    }

    @Test
    void policyDeleteNeedsConfirmation() {
        String out = routes.deletePolicy(adminCookie, null, null, adminCsrf, "internet", "gold", null);
        assertTrue(out.contains("confirm"));
        assertTrue(port.calls.isEmpty());
    }

    /* ------------------------------------------------------------------ *
     * Configuration                                                       *
     * ------------------------------------------------------------------ */

    @Test
    void configShowsRuntimeAndBootKeysAndEditsOnlyRuntimeOnes() {
        port.answer = (method, node, path) -> ok(node.name(), path, map(
                "httpPort", map("value", 8099, "writable", false, "doc", "HTTP port"),
                "epc.up.urr.mode", map("value", "poll", "writable", true, "doc", "runtime mode"),
                "hssSecretKekHex", map("value", "***redacted***", "writable", false, "doc", "secret")));
        String html = routes.configPartial(adminCookie, null, null);
        assertTrue(html.contains("RUNTIME"));
        assertTrue(html.contains("BOOT"));
        assertTrue(html.contains("epc.up.urr.mode"));
        assertTrue(html.contains("hx-post=\"/admin/epc/config/hss/epc.up.urr.mode\""));
        assertFalse(html.contains("hx-post=\"/admin/epc/config/hss/httpPort\""));

        port.answer = (method, node, path) -> ok(node.name(), path, map("key", "epc.up.urr.mode",
                "value", "off", "applied", true));
        String out = routes.putConfig("hss", "epc.up.urr.mode", adminCookie, null, null, adminCsrf, "off");
        assertEquals("/epc/config/epc.up.urr.mode", port.calls.get(port.calls.size() - 1).path());
        assertTrue(out.contains("applied"));
    }

    @Test
    void configUnknownNodeIsReportedNotCalled() {
        String out = routes.putConfig("nope", "epc.up.urr.mode", adminCookie, null, null, adminCsrf, "off");
        assertTrue(out.contains("NOT CONFIGURED"));
        assertTrue(port.calls.isEmpty());
    }

    /* ------------------------------------------------------------------ *
     * Audit                                                               *
     * ------------------------------------------------------------------ */

    @Test
    void auditRendersRowsAndPager() {
        port.answer = (method, node, path) -> ok("hss", path, map(
                "items", List.of(map("id", 7, "time", "2026-12-18T10:00:00Z", "actor", "admin",
                        "action", "subscriber_suspend", "target", IMSI, "result", "applied",
                        "changedFields", "{\"enabled\":false}")),
                "limit", 20, "offset", 40, "total", 61));
        String html = routes.auditPartial(20, 40, adminCookie, null, null);
        assertTrue(html.contains("subscriber_suspend"), html);
        assertTrue(html.contains("← prev"), html);
        assertTrue(html.contains("total 61"), html);
    }

    /* ------------------------------------------------------------------ *
     * Key handling                                                        *
     * ------------------------------------------------------------------ */

    @Test
    void theElisaAdminKeyIsNeverRendered() {
        port.answer = (method, node, path) -> ok(node.name(), path, map("items", List.of(),
                "rules", List.of(), "total", 0));
        List<String> outputs = new ArrayList<>(List.of(
                routes.topologyPartial(adminCookie, null, null),
                routes.subscribersPartial(null, null, null, adminCookie, null, null),
                routes.policyPartial(null, adminCookie, null, null),
                routes.configPartial(adminCookie, null, null),
                routes.auditPartial(null, null, adminCookie, null, null),
                String.valueOf(routes.topologyPage(adminCookie, null, null).getEntity())));
        for (String out : outputs) {
            assertNotNull(out);
            assertFalse(out.contains(ELISA_KEY), "the admin key belongs in the credential, not the page");
        }
    }

    /* ------------------------------------------------------------------ *
     * Helpers                                                             *
     * ------------------------------------------------------------------ */

    private static String sessionToken(String user, String role, String tenant) {
        return SignedSessionCookie.issue(SESSION_SECRET, user, role, tenant, Instant.now().plusSeconds(600));
    }

    /** Templates live at the repository's app/html whether the test runs from the root or the module. */
    private static java.nio.file.Path htmlRoot() {
        java.nio.file.Path local = java.nio.file.Path.of("app/html");
        return java.nio.file.Files.isDirectory(local)
                ? local.toAbsolutePath()
                : java.nio.file.Path.of("../app/html").toAbsolutePath();
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static EpcResponse ok(String node, String path, Map<String, Object> json) {
        return new EpcResponse(node, "GET", path, 200, EpcJson.write(json), json, null, 3, Instant.now());
    }

    private static EpcResponse status(String node, String path, int status, Map<String, Object> json) {
        return new EpcResponse(node, "GET", path, status, EpcJson.write(json), json, null, 3, Instant.now());
    }

    private static EpcResponse down(String node, String path) {
        return new EpcResponse(node, "GET", path, 0, "", null, "connection refused", 3, Instant.now());
    }

    record Call(String method, String node, String path, String body, String contentType, String actor) {}

    @FunctionalInterface
    interface Answer {
        EpcResponse respond(String method, EpcNode node, String path);
    }

    static final class FakePort implements EpcAdminPort {
        List<EpcNode> nodes;
        List<String> configErrors = List.of();
        Answer answer;
        final List<Call> calls = new ArrayList<>();

        FakePort(EpcNode... nodes) {
            this.nodes = List.of(nodes);
        }

        @Override public List<EpcNode> nodes() { return nodes; }

        @Override public EpcNode node(String name) {
            return nodes.stream().filter(n -> n.named(name)).findFirst().orElse(null);
        }

        @Override public List<String> configErrors() { return configErrors; }

        @Override public EpcResponse get(EpcNode node, String path, String actor) {
            return handle("GET", node, path, null, null, actor);
        }

        @Override public EpcResponse getAnonymous(EpcNode node, String path) {
            return handle("GET-ANON", node, path, null, null, null);
        }

        @Override public EpcResponse send(EpcNode node, String method, String path, String body,
                                          String contentType, String actor) {
            return handle(method, node, path, body, contentType, actor);
        }

        private EpcResponse handle(String method, EpcNode node, String path, String body,
                                   String contentType, String actor) {
            calls.add(new Call(method, node.name(), path, body, contentType, actor));
            return answer == null
                    ? ok(node.name(), path, Map.of())
                    : answer.respond(method, node, path);
        }
    }
}
