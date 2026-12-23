package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.host.FakeJdbc;
import et.epc.pcef.PcefService;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import jakarta.ws.rs.WebApplicationException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Session admin service: the list is the store's real content, and disconnect is the PGW-initiated
 * Delete Bearer procedure (TS 23.401 §5.4.4.1, TS 29.274 §7.2.9.2), never a map delete.
 */
class EpcSessionAdminServiceTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    private HeapSessionStore store;
    private List<OutboundCommand> gtpSent;
    private PgwControl pgw;
    private EpcSessionAdminService svc;
    private FakeJdbc db;
    private long seid;
    private int pgwS5cTeid;

    @BeforeEach
    void setUp() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-pgw-1");
        store = new HeapSessionStore();
        gtpSent = new ArrayList<>();
        RaCommandPort gtp = gtpSent::add;
        RaCommandPort pfcp = cmd -> { };
        InetAddress local = InetAddress.getByName("192.0.2.30");
        pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store, pfcp, local,
                new InetSocketAddress("192.0.2.40", 8805), local, 1_048_576L, 60, 5_000L, gtp);
        PgwControl.Allocation alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5,
                new Fteid(0x2222, InetAddress.getByName("192.0.2.50"), 4));
        seid = alloc.seid();
        PgwControl.EstablishOutcome o = pgw.onPfcpEstablishmentResponse(new PfcpMessage(
                PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, seid, 51,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1))))).orElseThrow();
        pgwS5cTeid = o.result().pgwS5c().teid();
        pgw.registerS5c(pgwS5cTeid, new PgwControl.S5cPeer(IMSI,
                ApnConfig.internet().apn(), 5, new Fteid(0x7777, InetAddress.getByName("192.0.2.50"), 6)));

        db = new FakeJdbc();
        svc = new EpcSessionAdminService();
        svc.sessionsOverride = store;
        svc.pgwOverride = pgw;
        svc.audit = new EpcAdminAuditService(db.dataSource());
        svc.actor = new EpcAdminActor();
        svc.actor.actor("ops1");
    }

    @AfterEach
    void stop() {
        if (pgw != null) {
            pgw.close();
        }
    }

    private void putSgwRow() {
        store.put(new SessionCheckpoint("sgw|001010000000001/5", "sgw", IMSI.digits(), "internet", 5,
                "epc-sgw-1", 1L, "10.64.0.10", null, null, null, 42L, "7", 0xA001, 7L,
                null, null, null, null, 0));
    }

    /* ------------------------------ list ------------------------------ */

    @Test
    void listShowsEveryRoleWithItsPdnAndBearerData() {
        putSgwRow();
        Map<String, Object> all = svc.list(10, 0, null, null);
        assertEquals(2L, all.get("total"), "one SGW-C and one PGW-C row");

        List<Map<String, Object>> items = items(all);
        Map<String, Object> pgwRow = items.stream()
                .filter(r -> "pgw".equals(r.get("role"))).findFirst().orElseThrow();
        assertEquals(IMSI.digits(), pgwRow.get("imsi"));
        assertEquals("internet", pgwRow.get("apn"));
        assertEquals(5, pgwRow.get("ebi"));
        assertEquals("ACTIVE", pgwRow.get("state"));
        assertEquals(store.get("pgw|001010000000001/5").orElseThrow().ueIpv4(), pgwRow.get("ueIpv4"));
        assertEquals("0x" + Integer.toHexString(pgwS5cTeid), pgwRow.get("s5cTeid"),
                "the PGW's own S5-C TEID");
        assertEquals("30583@192.0.2.50", pgwRow.get("sgwS5c"), "the SGW-C's S5-C F-TEID (0x7777)");        List<Map<String, Object>> bearers = castList(pgwRow.get("bearers"));
        assertEquals(5, bearers.get(0).get("ebi"), "the default bearer is always listed");
        assertEquals("default", bearers.get(0).get("kind"));

        assertEquals(1L, svc.list(10, 0, null, "sgw").get("total"), "role filter");
        assertEquals(0L, svc.list(10, 0, "0000999", null).get("total"), "search by IMSI");
        assertEquals(2L, svc.list(10, 0, "internet", null).get("total"), "search by APN");
    }

    @Test
    void listPagesAndRefusesAnUnknownRoleFilter() {
        putSgwRow();
        Map<String, Object> page = svc.list(1, 1, null, null);
        assertEquals(1, ((List<?>) page.get("items")).size());
        assertEquals(2L, page.get("total"));
        assertEquals(1, page.get("offset"));
        assertStatus(400, () -> svc.list(10, 0, null, "mme"));
    }

    /* --------------------------- disconnect --------------------------- */

    @Test
    void disconnectSendsTheDeleteBearerRequestAndAudits() {
        gtpSent.clear();
        Map<String, Object> out = svc.disconnect("pgw|001010000000001/5");
        Map<String, Object> procedure = cast(out.get("procedure"));
        assertEquals("Delete Bearer Request", procedure.get("message"));
        assertEquals(Boolean.TRUE, procedure.get("sent"));
        assertEquals(1, gtpSent.size(), "exactly one GTP message: the Delete Bearer Request");
        SendGtpv2Message sent = (SendGtpv2Message) gtpSent.get(0);
        assertEquals(com.microjainslee.ra.gtpv2c.Gtpv2MessageType.DELETE_BEARER_REQUEST,
                sent.message().type());

        FakeJdbc.Call audit = db.calls("epc_admin_audit").get(0);
        assertEquals("session_disconnect", audit.params().get(1));
        assertEquals("pgw|001010000000001/5", audit.params().get(2));
        assertEquals("requested", audit.params().get(3));
        assertTrue(store.get("pgw|001010000000001/5").isPresent(),
                "nothing is deleted before the SGW-C answers");
        assertEquals("DISCONNECTING", items(svc.list(10, 0, null, "pgw")).get(0).get("state"));
    }

    @Test
    void disconnectOfAnSgwRowUsesThePdnConnectionsPgwContext() {
        putSgwRow();
        gtpSent.clear();
        Map<String, Object> out = svc.disconnect("sgw|001010000000001/5");
        assertEquals(IMSI.digits(), out.get("imsi"));
        assertEquals(5, out.get("ebi"));
        assertEquals(1, gtpSent.size());
    }

    @Test
    void disconnectUnknownSessionIs404() {
        assertStatus(404, () -> svc.disconnect("pgw|001010000000001/9"));
        assertStatus(404, () -> svc.disconnect("nonsense"));
    }

    @Test
    void disconnectWithoutPgwContextIs409() {
        store.put(new SessionCheckpoint("sgw|001010000000002/5", "sgw", "001010000000002",
                "internet", 5, "epc-sgw-1", 1L, "10.64.0.11", null, null, null, 43L, "8", 0xA002,
                8L, null, null, null, null, 0));
        assertStatus(409, () -> svc.disconnect("sgw|001010000000002/5"));
    }

    @Test
    void disconnectWithoutPgwRoleOnThisNodeIs409() {
        svc.pgwOverride = null; // no PGW-C control and no runtime → the node cannot run the procedure
        assertStatus(409, () -> svc.disconnect("pgw|001010000000001/5"));
    }

    @Test
    void disconnectTwiceIsRefusedWhileTheFirstIsInFlight() {
        assertTrue(svc.disconnect("pgw|001010000000001/5").containsKey("procedure"));
        assertStatus(409, () -> svc.disconnect("pgw|001010000000001/5"));
    }

    @Test
    void blankSessionIdIs400() {
        assertStatus(400, () -> svc.disconnect(" "));
    }

    @Test
    void releasingStateFollowsTheSxbDeletion() {
        svc.disconnect("pgw|001010000000001/5");
        assertFalse(pgw.isReleasing(seid), "the Sxb deletion starts only with the response");
        assertTrue(pgw.isDisconnecting(IMSI, 5));
    }

    /* ----------------------------- helpers ---------------------------- */

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object v) {
        return (List<Map<String, Object>>) v;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object v) {
        return (Map<String, Object>) v;
    }

    private static void assertStatus(int expected, org.junit.jupiter.api.function.Executable call) {
        WebApplicationException e = assertThrows(WebApplicationException.class, call);
        assertEquals(expected, e.getResponse().getStatus());
    }
}
