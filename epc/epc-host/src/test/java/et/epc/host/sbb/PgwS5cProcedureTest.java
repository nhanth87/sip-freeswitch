package et.epc.host.sbb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.pcef.PcefService;
import et.epc.pgwc.GxWireConfig;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import et.epc.pgwc.WirePcrfClient;
import et.epc.sgwc.GtpcShapes;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W-1 seen on the wire: the PGW-C waited 2 s on the CCA on its own SBB thread, the CCA (405 ms)
 * could not be delivered, and the PCRF's answer was ignored. Now: CCR-I and return; the S5-C
 * response is sent on the CCA (or timeout) event with the PCRF's QoS.
 */
class PgwS5cProcedureTest {

    private static final Imsi IMSI = new Imsi("001010000000009");
    private static final InetSocketAddress SGWC = new InetSocketAddress("192.0.2.14", 2123);

    private static final class Port implements RaCommandPort {
        final List<OutboundCommand> cmds = new ArrayList<>();

        @Override
        public void sendCommand(OutboundCommand command) {
            cmds.add(command);
        }

        <T> List<T> of(Class<T> type) {
            return cmds.stream().filter(type::isInstance).map(type::cast).toList();
        }
    }

    private final Port gtp = new Port();
    private final Port pfcp = new Port();
    private final Port diameter = new Port();
    private Ipam ipam;
    private PgwControl pgw;
    private PgwS5cProcedure proc;
    private Fteid sgwS5c;
    private Fteid sgwS5u;

    @BeforeEach
    void setUp() throws Exception {
        ipam = new Ipam();
        pgw = new PgwControl(EpcClusterConfig.local("epc-pgwc-1"), ipam, new PcefService(),
                new HeapSessionStore(), pfcp, InetAddress.getByName("192.0.2.13"),
                new InetSocketAddress("192.0.2.16", 8805));
        WirePcrfClient gx = new WirePcrfClient(diameter, () -> true,
                new GxWireConfig(true, "pcrf.epc.lab", 3868, 2_000L, "epc.lab"), "pgwc.epc.lab");
        proc = new PgwS5cProcedure(pgw, gx, gtp);
        sgwS5c = new Fteid(0x0101_0010, InetAddress.getByName("192.0.2.14"), GtpcShapes.IF_S5C_SGW);
        sgwS5u = new Fteid(0x0101_0011, InetAddress.getByName("192.0.2.14"), GtpcShapes.IF_S5U_SGW);
    }

    /** Answer the (single) pending Sxb establishment with Cause 1. */
    private void acceptEstablishment() throws Exception {
        PfcpSessionEstablishment est = pfcp.of(PfcpSessionEstablishment.class)
                .stream().reduce((a, b) -> b).orElseThrow();
        PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE,
                est.seid(), 21, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1),
                        PfcpIes.fSeid(9_000L + est.seid(), InetAddress.getByName("192.0.2.16")))));
        assertTrue(pgw.onPfcpEstablishmentResponse(rsp).orElseThrow().accepted());
    }

    private Gtpv2Message csr() {
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 7, (byte) 1, List.of(
                new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd(IMSI.digits()))));
    }

    private static DiameterAnswerEvent cca(String sid, long rc, List<DiameterAvp> avps) {
        return new DiameterAnswerEvent(sid, 16_777_238L, 272, rc, 1L, 1L, "pcrf.epc.lab", "epc.lab",
                Map.of(), avps);
    }

    @Test
    void ccaCompletesTheSessionWithThePcrfQos() throws Exception {
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        assertEquals(1, diameter.of(SendDiameterRequest.class).size(), "CCR-I sent");
        assertTrue(gtp.cmds.isEmpty(), "no S5-C answer before the CCA");
        assertTrue(pfcp.of(PfcpSessionEstablishment.class).isEmpty(), "no Sxb before the policy");
        assertEquals(1, proc.pendingCount());

        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        DiameterAvp dq = DiameterAvp.grouped3gpp(1049, List.of(DiameterAvp.v3gpp(1028, 6L),
                DiameterAvp.grouped3gpp(1034, List.of(DiameterAvp.u32(1046, 10415L, 3L, true),
                        DiameterAvp.v3gpp(1047, 1L), DiameterAvp.v3gpp(1048, 0L)))));
        DiameterAvp ambr = DiameterAvp.grouped3gpp(1016, List.of(
                DiameterAvp.u32(1041, 10415L, 20_000_000L, true), DiameterAvp.u32(1040, 10415L, 40_000_000L, true)));
        assertTrue(proc.onCca(cca(sid, 2001L, List.of(dq, ambr))));

        assertEquals(1, pfcp.of(PfcpSessionEstablishment.class).size(), "Sxb after the CCA");
        assertEquals(1, proc.pendingCount(), "S5-C answer waits for the Sxb establishment cause");
        assertTrue(gtp.cmds.isEmpty(), "no S5-C answer before the PFCP response");
        acceptEstablishment();

        assertEquals(0, proc.pendingCount());
        Gtpv2Message rsp = gtp.of(SendGtpv2Message.class).get(0).message();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(sgwS5c.teid(), rsp.teid(), "§5.5.2 header TEID = SGW S5-C TEID");
        assertEquals(16, GtpcShapes.cause(rsp));
        byte[] qos = GtpcShapes.bearerIe(GtpcShapes.firstBearer(rsp), GtpcShapes.BEARER_QOS);
        assertNotNull(qos);
        assertEquals(6, qos[1], "QCI from Default-EPS-Bearer-QoS");
        assertEquals(3, (qos[0] >> 2) & 0x0f, "ARP priority");
        Gtpv2Ie apnAmbr = rsp.first(GtpcShapes.AMBR);
        assertNotNull(apnAmbr);
        assertEquals(20_000, java.nio.ByteBuffer.wrap(apnAmbr.value()).getInt(), "APN-AMBR UL kbps");
        assertEquals(40_000, java.nio.ByteBuffer.wrap(apnAmbr.value()).getInt(4), "APN-AMBR DL kbps");
    }

    /** TS 29.274 Table 7.2.2-1: the PGW S5/S8 control-plane F-TEID goes in instance 1, not 0. */
    @Test
    void s5cResponsePutsThePgwControlFteidAtInstance1() throws Exception {
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(proc.onCca(cca(sid, 2001L, List.of())));
        acceptEstablishment();

        Gtpv2Message rsp = gtp.of(SendGtpv2Message.class).get(0).message();
        Fteid pgwC = GtpcShapes.fteidAt(rsp, 1);
        assertNotNull(pgwC, "PGW S5/S8 control-plane F-TEID at instance 1");
        assertEquals(GtpcShapes.IF_S5C_PGW, pgwC.interfaceType());
        assertEquals(null, GtpcShapes.fteidAt(rsp, 0), "no instance-0 Sender F-TEID on S5/S8");
    }

    @Test
    void silentPcrfRejectsTheSessionAndReleasesIt() throws Exception {
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(proc.onTimeout(new DiameterTimeoutEvent(sid, 16_777_238L, 272)));
        assertTrue(pfcp.of(PfcpSessionEstablishment.class).isEmpty(), "no user plane without a policy");
        assertEquals(73, GtpcShapes.cause(gtp.of(SendGtpv2Message.class).get(0).message()));
        assertEquals(0, proc.pendingCount());
    }

    @Test
    void disconnectedPcrfRejectsTheSession() throws Exception {
        PgwS5cProcedure p = new PgwS5cProcedure(pgw, new WirePcrfClient(diameter, () -> false,
                new GxWireConfig(true, "pcrf.epc.lab", 3868, 2_000L, "epc.lab"), "pgwc.epc.lab"), gtp);
        p.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        assertTrue(diameter.cmds.isEmpty() && pfcp.of(PfcpSessionEstablishment.class).isEmpty());
        assertEquals(73, GtpcShapes.cause(gtp.of(SendGtpv2Message.class).get(0).message()));
        assertEquals(0, p.pendingCount());
    }

    @Test
    void silentPcrfWithLocalPolicyConfiguredCompletes() throws Exception {
        PgwS5cProcedure proc = new PgwS5cProcedure(pgw, new WirePcrfClient(diameter, () -> true,
                new GxWireConfig(true, "pcrf.epc.lab", 3868, 2_000L, "epc.lab", true), "pgwc.epc.lab"), gtp);
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(proc.onTimeout(new DiameterTimeoutEvent(sid, 16_777_238L, 272)));
        assertTrue(gtp.cmds.isEmpty(), "S5-C answer waits for Sxb even on the policy fallback");
        acceptEstablishment();
        Gtpv2Message rsp = gtp.of(SendGtpv2Message.class).get(0).message();
        assertEquals(16, GtpcShapes.cause(rsp));
        assertEquals(9, GtpcShapes.bearerIe(GtpcShapes.firstBearer(rsp), GtpcShapes.BEARER_QOS)[1],
                "static default QCI 9");
        assertEquals(0, proc.pendingCount());
    }

    @Test
    void sxbRejectionAnswersCause73AndReleases() throws Exception {
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(proc.onCca(cca(sid, 2001L, List.of())));
        PfcpSessionEstablishment est = pfcp.of(PfcpSessionEstablishment.class).get(0);
        assertTrue(pgw.onPfcpEstablishmentResponse(new PfcpMessage(
                PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, est.seid(), 22,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(73))))).orElseThrow().accepted() == false);
        Gtpv2Message rsp = gtp.of(SendGtpv2Message.class).get(0).message();
        assertEquals(PgwS5cProcedure.CAUSE_PCRF_REJECTED, GtpcShapes.cause(rsp));
        assertEquals(0, ipam.size(), "UE address released");
        assertEquals(0, proc.pendingCount());
    }

    @Test
    void pcrfRefusalRejectsAndReleasesTheAddress() {
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        assertEquals(1, ipam.size());
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(proc.onCca(cca(sid, 5030L, List.of())));
        Gtpv2Message rsp = gtp.of(SendGtpv2Message.class).get(0).message();
        assertEquals(PgwS5cProcedure.CAUSE_PCRF_REJECTED, GtpcShapes.cause(rsp));
        assertEquals(0, ipam.size(), "UE address released");
        assertTrue(pfcp.of(PfcpSessionEstablishment.class).isEmpty());
    }

    @Test
    void foreignAnswersAreNotConsumed() {
        assertEquals(false, proc.onCca(cca("unknown;gx;1", 2001L, List.of())));
        assertEquals(false, proc.onTimeout(new DiameterTimeoutEvent("x", 16_777_251L, 316)));
    }

    /**
     * TS 29.212 §4.5.3: Event-Trigger AVPs in the CCA-I are the PCRF subscription set the later
     * bearer-loss CCR-U filters its ULI / UE time zone / RAN-NAS cause on.
     */
    @Test
    void ccaInitialKeepsThePcrfEventTriggerSubscription() throws Exception {
        proc.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(proc.onCca(cca(sid, 2001L, List.of(
                DiameterAvp.enum32(1006, 10415L, 13L, true),
                DiameterAvp.enum32(1006, 10415L, 25L, true)))));
        acceptEstablishment();

        long chargingId = pgw.chargingId(IMSI, 5);
        assertTrue(chargingId > 0);
        assertEquals(List.of(13L, 25L),
                pgw.gxSessionByChargingId(chargingId).orElseThrow().eventTriggers());
    }

    /** A CCA-U without an outstanding CCR-U is not silently applied: the procedure says so. */
    @Test
    void ccaUpdateWithoutPendingCcrUIsNotConsumed() {
        assertFalse(proc.onCca(new DiameterAnswerEvent("unknown;gx;1", 16_777_238L, 272,
                2001L, 1L, 2L, "pcrf.epc.lab", "epc.lab", Map.of(415, "1"), List.of())));
        assertFalse(proc.onTimeout(new DiameterTimeoutEvent("unknown;gx;1", 16_777_238L, 272)));
    }

    /**
     * The CCA-U of a bearer-loss CCR-U reaches {@link PgwControl#onGxAnswer} through
     * {@link PgwS5cProcedure#onCca}: its decision is applied to the Gx session, not dropped as a
     * foreign answer.
     */
    @Test
    void ccaUpdateOfABearerLossIsRoutedToPgwControl() throws Exception {
        Port gtpPort = new Port();
        PcefService pcef = new PcefService();
        HeapSessionStore store = new HeapSessionStore();
        PgwControl control = new PgwControl(EpcClusterConfig.local("epc-pgwc-1"), ipam, pcef,
                store, pfcp, InetAddress.getByName("192.0.2.13"),
                new InetSocketAddress("192.0.2.16", 8805), InetAddress.getByName("192.0.2.13"),
                2_000_000L, 30, 5_000L, gtpPort);
        WirePcrfClient gx = new WirePcrfClient(diameter, () -> true,
                new GxWireConfig(true, "pcrf.epc.lab", 3868, 2_000L, "epc.lab"), "pgwc.epc.lab");
        PgwS5cProcedure p = new PgwS5cProcedure(control, gx, gtpPort);

        p.begin(csr(), SGWC, IMSI, ApnConfig.internet(), sgwS5c, sgwS5u, 5);
        String sid = diameter.of(SendDiameterRequest.class).get(0).sessionId();
        assertTrue(p.onCca(cca(sid, 2001L, List.of())));
        PfcpSessionEstablishment est = pfcp.of(PfcpSessionEstablishment.class).get(0);
        assertTrue(control.onPfcpEstablishmentResponse(new PfcpMessage(
                PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, est.seid(), 21,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1), PfcpIes.fSeid(9_000L + est.seid(),
                        InetAddress.getByName("192.0.2.16")))))).orElseThrow().accepted());
        long chargingId = control.chargingId(IMSI, 5);
        assertTrue(chargingId > 0);
        int pgwS5cTeid = store.get(et.epc.api.cluster.SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(IMSI, new et.epc.api.BearerId(5)))).orElseThrow().s5cTeid();

        // A Delete Bearer Command for dedicated EBI 6: it sends a CCR-U (CC-Request-Number 1)
        // and the S5 Delete Bearer Request, without waiting for the CCA.
        assertTrue(control.onDeleteBearerCommand(new Gtpv2Message(
                Gtpv2MessageType.DELETE_BEARER_COMMAND, pgwS5cTeid, 0x80_2001, (byte) 1, List.of(
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new com.microjainslee.ra.gtpv2c.GtpFteid(sgwS5c.teid(),
                                        sgwS5c.address(), sgwS5c.interfaceType()))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0,
                                com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                                        List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}))))))));

        assertTrue(p.onCca(new DiameterAnswerEvent(sid, 16_777_238L, 272, 2001L, 1L, 2L,
                "pcrf.epc.lab", "epc.lab", Map.of(415, "1"),
                List.of(DiameterAvp.enum32(1006, 10415L, 25L, true)))));
        assertEquals(List.of(25L),
                control.gxSessionByChargingId(chargingId).orElseThrow().eventTriggers());
    }
}
