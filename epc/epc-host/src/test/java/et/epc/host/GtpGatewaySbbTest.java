package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.gtpv2c.event.Gtpv2MessageEvent;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import com.microjainslee.ra.pfcp.command.PfcpSessionModification;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.host.sbb.GtpGatewaySbb;
import et.epc.pcef.PcefService;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import et.epc.sgwc.SgwControl;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** GTP-C SBB procedures driven directly, without a SLEE container. */
class GtpGatewaySbbTest {

    private static final InetSocketAddress MME = new InetSocketAddress("192.0.2.10", 2123);
    private static final InetSocketAddress SGWU = new InetSocketAddress("192.0.2.40", 8805);

    private final List<OutboundCommand> sent = new ArrayList<>();
    private final RaCommandPort gtpPort = sent::add;
    private final List<OutboundCommand> pfcpSent = new ArrayList<>();
    private final RaCommandPort pfcpPort = pfcpSent::add;

    private GtpGatewaySbb.$Concrete sbb;
    /** The SGW-C control of the last {@link #combinedSbb()} (for peer/result assertions). */
    private SgwControl sgw;
    /** The PGW-C control of the last {@link #combinedSbb()} (for S5-C peer assertions). */
    private PgwControl pgw;

    @BeforeEach
    void setUp() {
        sbb = new GtpGatewaySbb.$Concrete(null, null, null);
        inject(sbb, "gtpRa", gtpPort);
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field f = GtpGatewaySbb.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Combined SGW-C + PGW-C with a recording PFCP port, so both PFCP phases can be driven. */
    private GtpGatewaySbb.$Concrete combinedSbb() throws Exception {
        return combinedSbb(null);
    }

    /** As {@link #combinedSbb()}, with the GTP-C command port wired into both controls. */
    private GtpGatewaySbb.$Concrete combinedSbb(RaCommandPort commandGtp) throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-sgwc-1");
        HeapSessionStore store = new HeapSessionStore();
        InetAddress local = InetAddress.getByName("192.0.2.30");
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store, pfcpPort, local, SGWU,
                local, 1_048_576L, 60, 5_000L, commandGtp);
        SgwControl sgw = new SgwControl(cfg, store, pgw, pfcpPort, local, local, SGWU,
                commandGtp, false, null);
        this.sgw = sgw;
        this.pgw = pgw;
        GtpGatewaySbb.$Concrete s = new GtpGatewaySbb.$Concrete(sgw, pgw, null);
        inject(s, "gtpRa", gtpPort);
        inject(s, "pfcpRa", pfcpPort);
        return s;
    }

    /**
     * Answer every PFCP establishment recorded so far with Cause 1, through the SBB's
     * PFCP entry point (Sxb at the PGW-C, then Sxa at the SGW-C).
     */
    private void acceptAllEstablishments() throws Exception {
        for (int i = 0; i < pfcpSent.size(); i++) {
            if (pfcpSent.get(i) instanceof PfcpSessionEstablishment est) {
                PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE,
                        est.seid(), 51, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1),
                                PfcpIes.fSeid(8_000L + est.seid(), InetAddress.getByName("192.0.2.40")))));
                sbb.onEvent(new PfcpMessageEvent(rsp, SGWU), null);
            }
        }
    }

    /** Create a session and return its SGW S11-C TEID (after both PFCP causes). */
    private int establish(int seq) throws Exception {
        sbb = combinedSbb();
        sbb.onEvent(new Gtpv2MessageEvent(csr(seq), MME), null);
        acceptAllEstablishments();
        return sbb.getS11cTeid();
    }

    private static Gtpv2Message csr(int seq) throws Exception {
        InetAddress enb = InetAddress.getByName("192.0.2.50");
        byte[] qos = new byte[22];
        qos[0] = 0x64;
        qos[1] = 9;
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(
                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                new Gtpv2Ie(et.epc.sgwc.GtpcShapes.BEARER_QOS, 0, qos)));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, seq, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new GtpFteid(0x1111, enb, 10))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer)));
    }

    private static Gtpv2Message mbr(int s11cTeid, int seq, int enbTeid) throws Exception {
        byte[] bc = Gtpv2Ies.encodeBearerContext((byte) 5,
                new GtpFteid(enbTeid, InetAddress.getByName("192.0.2.51"), 0),
                Gtpv2Ies.causeAccepted());
        return new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST, s11cTeid, seq, (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bc)));
    }

    private Gtpv2Message last() {
        assertTrue(!sent.isEmpty(), "expected an outbound GTP message");
        return ((SendGtpv2Message) sent.get(sent.size() - 1)).message();
    }

    private int lastCause() {
        return last().first(Gtpv2Ie.CAUSE).value()[0] & 0xff;
    }

    @Test
    void errorIndicationReportOfTheSgwSessionBecomesADdnWithCauseSix() throws Exception {
        establish(4);
        com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment sxa = pfcpSent.stream()
                .filter(com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment.class::isInstance)
                .map(com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment.class::cast)
                .reduce((first, second) -> second).orElseThrow();
        com.microjainslee.ra.pfcp.PfcpFar ulFar = sxa.ies().stream()
                .filter(ie -> ie.type() == com.microjainslee.ra.pfcp.PfcpIe.CREATE_FAR)
                .map(com.microjainslee.ra.pfcp.PfcpIes::parseFar)
                .filter(far -> far.remote() != null).findFirst().orElseThrow();
        sent.clear();
        pfcpSent.clear();

        PfcpMessage erir = PfcpMessage.sessionReportRequest(sxa.seid(), 71, List.of(
                PfcpIes.reportType(com.microjainslee.ra.pfcp.PfcpIe.REPORT_TYPE_ERIR),
                PfcpIes.errorIndicationReport(List.of(ulFar.remote()))));
        sbb.onEvent(new PfcpMessageEvent(erir, SGWU), null);

        SendGtpv2Message ddn = sent.stream().filter(SendGtpv2Message.class::isInstance)
                .map(SendGtpv2Message.class::cast).findFirst().orElseThrow();
        assertEquals(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION, ddn.message().type());
        assertEquals(et.epc.sgwc.GtpcShapes.CAUSE_ERROR_INDICATION,
                ddn.message().first(Gtpv2Ie.CAUSE).value()[0] & 0xff,
                "TS 29.274 Table 7.2.11.1-1: Error Indication DDN carries Cause 6");
        assertEquals(new InetSocketAddress("192.0.2.50", 2123), ddn.peer(),
                "DDN goes to the MME S11 F-TEID the Create Session Request carried");
        assertTrue(pfcpSent.stream().anyMatch(
                        com.microjainslee.ra.pfcp.command.SendPfcpMessage.class::isInstance),
                "PFCP Session Report Response sent");
    }

    @Test
    void createSessionWithSgwAnswersWithBearerAndStoresCmp() throws Exception {
        sbb = combinedSbb();
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        assertTrue(sent.isEmpty(), "no S11 answer before both PFCP causes");
        acceptAllEstablishments();
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(7, rsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
        assertNotNull(rsp.first(Gtpv2Ie.FTEID));
        assertNotNull(rsp.first(Gtpv2Ie.PDN_ADDRESS));
        assertNotNull(rsp.first(Gtpv2Ie.BEARER_CONTEXT));
        assertEquals("001010000000001", sbb.getImsi());
        assertEquals("internet", sbb.getApn());
        // W3-b: internet APN carries no PCO.
        assertNull(rsp.first(Gtpv2Ie.PCO));
        assertNotNull(sbb.getS11cTeid());
        assertNotNull(sbb.getPfcpSeid());
    }

    /** TS 29.274 Table 7.2.2-2: the PGW-authorised bearer QoS is relayed when it differs from the request. */
    @Test
    void pgwModifiedQosIsCarriedInTheS11BearerContext() throws Exception {
        sbb = combinedSbb();
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        acceptAllEstablishments();
        Gtpv2Message rsp = last();
        byte[] qos = et.epc.sgwc.GtpcShapes.bearerIe(
                et.epc.sgwc.GtpcShapes.firstBearer(rsp), et.epc.sgwc.GtpcShapes.BEARER_QOS);
        assertNotNull(qos, "modified bearer QoS carried in the S11 bearer context");
        assertEquals(9, qos[1], "QCI 9 kept");
        assertEquals(0x60, qos[0] & 0xff, "authorised ARP PL=8 PCI=1 replaces the requested PL=9");
    }

    @Test
    void imsApnCreateSessionResponseCarriesPcscfPco() throws Exception {
        et.epc.api.PcoDefaults.configure("172.31.255.10", "10.10.0.53");
        try {
            sbb = combinedSbb();
            Gtpv2Message req = new Gtpv2Message(
                    Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 11, (byte) 1,
                    List.of(
                            new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                            new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("ims")),
                            new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                    new GtpFteid(0x1111, InetAddress.getByName("192.0.2.50"), 10))),
                            new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                    new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                                    new Gtpv2Ie(et.epc.sgwc.GtpcShapes.BEARER_QOS, 0,
                                            new byte[22]))))));
            sbb.onEvent(new Gtpv2MessageEvent(req, MME), null);
            acceptAllEstablishments();
            Gtpv2Message rsp = last();
            Gtpv2Ie pcoIe = rsp.first(Gtpv2Ie.PCO);
            assertNotNull(pcoIe, "IMS APN CSR must carry message-level PCO (IE 78)");
            List<Gtpv2Ies.PcoContainer> pco = Gtpv2Ies.decodePcoValue(pcoIe.value());
            assertEquals(InetAddress.getByName("172.31.255.10"),
                    Gtpv2Ies.pcoIpv4(pco, Gtpv2Ies.PCO_P_CSCF_IPV4));
            assertEquals(InetAddress.getByName("10.10.0.53"),
                    Gtpv2Ies.pcoIpv4(pco, Gtpv2Ies.PCO_DNS_SERVER_IPV4));
        } finally {
            et.epc.api.PcoDefaults.configure(null, null);
        }
    }

    @Test
    void createSessionWithNeitherRoleAnswersCause68() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(3), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(68, lastCause(), "§8.4: Service not supported");
        // §5.5.2 (:410): no session; the Sender F-TEID (0x1111) is the peer TEID, not the
        // zero request header TEID.
        assertEquals(0x1111, rsp.teid(), "Sender F-TEID, not the request header TEID");
    }

    @Test
    void modifyBearerWithSgwReprogramsAndAnswers() throws Exception {
        int s11c = establish(7);
        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(mbr(s11c, 8, 0x3333), MME), null);
        assertTrue(sent.isEmpty(), "Modify Bearer Response waits for the Sxa modification cause");
        PfcpSessionModification mod = pfcpSent.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        sbb.onEvent(new PfcpMessageEvent(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                mod.seid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))), SGWU), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(8, rsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
        assertNotNull(rsp.first(Gtpv2Ie.BEARER_CONTEXT));
    }

    @Test
    void modifyBearerWithoutSgwAnswersCause64() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(mbr(0x1111, 5, 0x2222), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(64, lastCause());
        // §5.5.2 (:409): unknown TEID-C -> "Context not found" with header TEID zero.
        assertEquals(0, rsp.teid(), "unknown TEID-C answers zero, never the request header TEID");
    }

    /** No session behind the TEID: TS 29.274 cause 64, not a blind accept. */
    @Test
    void deleteSessionWithoutContextAnswersCause64() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(
                new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST, 0, 9, (byte) 1, List.of()), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.DELETE_SESSION_RESPONSE, rsp.type());
        assertEquals(9, rsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause());
    }

    /** S11 answers carry the MME's S11 TEID in the header (§5.5.2), Delete included. */
    @Test
    void createThenDeleteAnswersOnTheMmeTeid() throws Exception {
        int s11c = establish(7);
        Gtpv2Message cs = sent.stream()
                .filter(SendGtpv2Message.class::isInstance)
                .map(c -> ((SendGtpv2Message) c).message())
                .filter(m -> m.type() == Gtpv2MessageType.CREATE_SESSION_RESPONSE)
                .findFirst().orElseThrow();
        assertEquals(0x1111, cs.teid(), "Create Session Response header TEID = MME S11 TEID");
        int sgwS11 = et.epc.sgwc.GtpcShapes.fteidAt(cs, 0).teid();
        assertEquals(et.epc.sgwc.GtpcShapes.IF_S11_SGW, et.epc.sgwc.GtpcShapes.fteidAt(cs, 0).interfaceType());
        assertEquals(s11c, sgwS11);
        assertNotNull(et.epc.sgwc.GtpcShapes.fteidAt(cs, 1), "PGW S5/S8 C-plane F-TEID (instance 1)");

        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(
                new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST, sgwS11, 9, (byte) 1, List.of()), MME), null);
        Gtpv2Message ds = last();
        assertEquals(Gtpv2MessageType.DELETE_SESSION_RESPONSE, ds.type());
        assertEquals(0x1111, ds.teid());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
    }

    @Test
    void releaseAccessBearersWithSgwAnswersAcceptedAfterThePfcpModification() throws Exception {
        int s11c = establish(7);
        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.RELEASE_ACCESS_BEARERS_REQUEST, s11c, 10, (byte) 1, List.of()), MME), null);
        assertTrue(sent.isEmpty(), "Release Access Bearers Response waits for the Sxa modification");
        PfcpSessionModification mod = pfcpSent.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        sbb.onEvent(new PfcpMessageEvent(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                mod.seid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))), SGWU), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE, rsp.type());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
    }

    @Test
    void releaseAccessBearersWithoutSgwAnswersContextNotFound() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.RELEASE_ACCESS_BEARERS_REQUEST, 0xdead, 6, (byte) 1, List.of()), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE, rsp.type());
        assertEquals(0, rsp.teid(),
                "TS 29.274 §5.5.2: unknown TEID-C -> Context not found, response header TEID zero");
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause());
    }

    @Test
    void inboundDdnIsAcknowledged() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION, 0, 4, (byte) 1, List.of()), MME), null);
        Gtpv2Message ack = last();
        assertEquals(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE, ack.type());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
    }

    @Test
    void ddnAckProducesNoResponse() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE, 0, 4, (byte) 1, List.of()), MME), null);
        assertTrue(sent.isEmpty());
    }

    @Test
    void pfcpEventStoresSeid() throws Exception {
        sbb.onEvent(new PfcpMessageEvent(PfcpMessage.heartbeatRequest(1), MME), null);
        assertEquals(0L, sbb.getPfcpSeid());
    }

    @Test
    void unknownEventIsIgnored() throws Exception {
        sbb.onEvent(new SleeEvent() {}, null);
        assertTrue(sent.isEmpty());
    }

    @Test
    void malformedCreateSessionAnswersCause70() throws Exception {
        Gtpv2Message bare = new Gtpv2Message(
                Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 2, (byte) 1, List.of());
        sbb.onEvent(new Gtpv2MessageEvent(bare, MME), null);
        Gtpv2Ie cause = last().first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff, "TS 29.274 §7.7.6: mandatory IE missing");
        assertEquals(Gtpv2Ie.FTEID, cause.value()[2] & 0xff, "§8.4: offending F-TEID named");
        assertEquals(0, cause.value()[5] & 0xff, "instance 0 of the missing Sender F-TEID");
    }

    /**
     * TS 29.274 §5.5.2 (:410): a protocol-error rejection may carry the looked-up remote peer TEID;
     * here the MME S11 TEID, which is not the request header TEID (our own).
     */
    @Test
    void modifyBearerProtocolRejectionUsesTheMmeTeidNotTheRequestHeader() throws Exception {
        int s11c = establish(7);
        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(mbrNoEbi(s11c, 8), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(70, lastCause());
        assertEquals(0x1111, rsp.teid(), "response header = MME S11 TEID from the session");
        assertNotEquals(s11c, rsp.teid(), "never the request header TEID (our own)");
    }

    /** §5.5.2 (:410) implementation option: zero header only with a cause that is not 64. */
    @Test
    void protocolRejectionWithUnknownTeidUsesZeroHeaderAndNonContextNotFoundCause() {
        sbb.onEvent(new Gtpv2MessageEvent(mbrNoEbi(0xdead, 9), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(0, rsp.teid(), "§5.5.2: no peer TEID known -> header zero");
        assertEquals(70, lastCause());
        assertNotEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause(),
                "§5.5.2: header zero forbids the Context not found cause");
    }

    /** §5.5.2 (:409): an unknown TEID-C is answered "Context not found" with header TEID zero. */
    @Test
    void unknownTeidAnswersContextNotFoundWithZeroHeader() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(mbr(0xdead, 10, 0x2222), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(0, rsp.teid());
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause());
    }

    /** §5.5.2 (:410) + §8.4 (:4209): the S5-C context names the SGW's TEID; the EBI matches, so
     *  the PGW-role Modify Bearer is acknowledged (16) rather than "Context not found" (64). */
    @Test
    void modifyBearerOnThePgwRoleWithKnownS5cContextAnswersAccepted() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-pgw-1");
        InetAddress local = InetAddress.getByName("192.0.2.13");
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(),
                new HeapSessionStore(), pfcpPort, local, SGWU);
        pgw.registerS5c(0x4444, new PgwControl.S5cPeer(new Imsi("001010000000001"),
                "internet", 5, new Fteid(0x1111, InetAddress.getByName("192.0.2.50"),
                        et.epc.sgwc.GtpcShapes.IF_S5C_SGW)));
        GtpGatewaySbb.$Concrete pgwOnly = new GtpGatewaySbb.$Concrete(null, pgw, null);
        inject(pgwOnly, "gtpRa", gtpPort);
        pgwOnly.onEvent(new Gtpv2MessageEvent(mbr(0x4444, 12, 0x2222), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(0x1111, rsp.teid(), "the SGW S5-C TEID, not the request header TEID");
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause(),
                "§8.4: 64 is only for a message whose context is unknown");
    }

    /** §5.5.2 (:410): the S5-C builder answers the SGW S5-C TEID, not the request header (zero). */
    @Test
    void s5cCreateSessionWithoutSgwS5uFteidAnswersCause103AndNamesTheIe() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-pgw-1");
        InetAddress local = InetAddress.getByName("192.0.2.13");
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(),
                new HeapSessionStore(), pfcpPort, local, SGWU);
        GtpGatewaySbb.$Concrete pgwOnly = new GtpGatewaySbb.$Concrete(null, pgw, null);
        inject(pgwOnly, "gtpRa", gtpPort);
        byte[] bc = Gtpv2Codec.encodeIes(List.of(
                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                new Gtpv2Ie(et.epc.sgwc.GtpcShapes.BEARER_QOS, 0, new byte[22])));
        Gtpv2Message req = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST,
                0, 14, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new GtpFteid(0x1111, InetAddress.getByName("192.0.2.50"), 6))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bc)));
        pgwOnly.onEvent(new Gtpv2MessageEvent(req, MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        Gtpv2Ie cause = rsp.first(Gtpv2Ie.CAUSE);
        assertEquals(103, cause.value()[0] & 0xff, "§7.7.6: Conditional IE missing");
        assertEquals(Gtpv2Ie.FTEID, cause.value()[2] & 0xff, "offending F-TEID named");
        assertEquals(2, cause.value()[5] & 0xff, "instance 2 of the missing S5/S8-U SGW F-TEID");
        assertEquals(0x1111, rsp.teid(), "Sender F-TEID, not the zero request header");
    }

    /** §5.5.2 (:410): a Create Session Request has no session yet; its Sender F-TEID is the peer TEID. */
    @Test
    void createSessionRejectionUsesTheSenderFteidNotTheRequestHeader() throws Exception {
        Gtpv2Message withSender = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST,
                0, 4, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                        new GtpFteid(0x1111, InetAddress.getByName("192.0.2.50"), 10)))));
        sbb.onEvent(new Gtpv2MessageEvent(withSender, MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        Gtpv2Ie cause = rsp.first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.IMSI, cause.value()[2] & 0xff, "§8.4: offending IMSI named");
        assertEquals(0x1111, rsp.teid(), "Sender F-TEID, not the zero request header");
    }

    /** Accepted-path regression: a Modify Bearer accepted answer keeps the MME TEID. */
    @Test
    void acceptedModifyBearerAnswersOnTheMmeTeid() throws Exception {
        int s11c = establish(7);
        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(mbr(s11c, 8, 0x3333), MME), null);
        PfcpSessionModification mod = pfcpSent.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        sbb.onEvent(new PfcpMessageEvent(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                mod.seid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))), SGWU), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(0x1111, rsp.teid());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
    }

    /**
     * TS 29.274 §7.2.17.1/§7.2.17.2 with §4.2.5 :309 and §7.6 :3641: the SGW-C forwards a Delete
     * Bearer Command on S5; when the PGW-C cannot delete the named bearer it answers the Delete
     * Bearer Failure Indication with the Command's sequence, and the SGW-C relays it to the MME.
     */
    @Test
    void deleteBearerCommandAndItsFailureIndicationStayCorrelated() throws Exception {
        sbb = combinedSbb(gtpPort);
        sbb.onEvent(new Gtpv2MessageEvent(csr(31), MME), null);
        acceptAllEstablishments();
        int s11c = sbb.getS11cTeid();
        // The in-process S5 has no S5-C request on the wire, so the PGW-C's peer record is
        // registered here from the SGW-C's live control peers (the wire path does this itself).
        SgwControl.ControlPeers peers = sgw.controlPeers(s11c, 5);
        pgw.registerS5c(peers.pgwS5c().teid(),
                new PgwControl.S5cPeer(new Imsi("001010000000001"), "internet", 5, peers.sgwS5c()));
        assertTrue(sgw.ownsS11Teid(s11c), "the S11 tunnel is in the store");
        sent.clear();

        int commandSeq = 0x80_0031;
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5})));
        Gtpv2Message cmd = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, s11c,
                commandSeq, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer)));
        sbb.onEvent(new Gtpv2MessageEvent(cmd, MME), null);

        Gtpv2Message fi = last();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, fi.type(),
                "none of the named bearers could be deleted -> Failure Indication (§7.2.17.2 :2420)");
        assertEquals(commandSeq, fi.sequence(), "§7.6 :3641: same sequence as the Command");
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, fi.first(Gtpv2Ie.CAUSE).value()[0] & 0xff);

        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(fi, new InetSocketAddress("192.0.2.30", 2123)), null);
        Gtpv2Message relayed = last();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, relayed.type());
        assertEquals(0x1111, relayed.teid(), "relayed to the MME's S11 TEID (§5.5.2)");
        assertEquals(commandSeq, relayed.sequence());
    }

    /**
     * TS 29.274 §4.2.5 :309 + Table 7.2.17.2-1/-2: a Delete Bearer Command whose handling throws
     * is answered by its Failure Indication (Cause and the failed Bearer Contexts), never by
     * silence. The truncated Sender F-TEID makes the PGW-C handler throw while reading it.
     */
    @Test
    void failedDeleteBearerCommandIsAnsweredWithItsFailureIndication() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-pgw-1");
        InetAddress local = InetAddress.getByName("192.0.2.13");
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(),
                new HeapSessionStore(), pfcpPort, local, SGWU);
        pgw.registerS5c(0x4444, new PgwControl.S5cPeer(new Imsi("001010000000001"),
                "internet", 5, new Fteid(0x1111, InetAddress.getByName("192.0.2.50"),
                        et.epc.sgwc.GtpcShapes.IF_S5C_SGW)));
        GtpGatewaySbb.$Concrete pgwOnly = new GtpGatewaySbb.$Concrete(null, pgw, null);
        inject(pgwOnly, "gtpRa", gtpPort);
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6})));
        Gtpv2Message cmd = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, 0x4444,
                0x80_0042, (byte) 1, List.of(
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, new byte[] {(byte) 0x8d})));
        pgwOnly.onEvent(new Gtpv2MessageEvent(cmd, MME), null);

        Gtpv2Message fi = last();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, fi.type(),
                "§4.2.5 :309: a failed Command is answered by its Failure Indication");
        assertEquals(0x1111, fi.teid(), "§5.5.2: header TEID = the SGW S5-C TEID");
        assertEquals(0x80_0042, fi.sequence(), "§7.6 :3641: same sequence as the Command");
        assertEquals(72, lastCause(), "§8.4: System failure for a generic error");
        assertNotNull(fi.first(Gtpv2Ie.BEARER_CONTEXT), "Table 7.2.17.2-1: Bearer Context is mandatory");
        List<Gtpv2Ie> failed = Gtpv2Ies.decodeGrouped(fi.first(Gtpv2Ie.BEARER_CONTEXT).value());
        assertEquals(6, failed.stream().filter(ie -> ie.type() == Gtpv2Ie.EBI)
                .findFirst().orElseThrow().value()[0] & 0x0f, "the failed bearer is named");
    }

    /**
     * TS 29.274 Table 7.2.2-2 (:973): Bearer Context Created carries the S5/S8-U PGW F-TEID at
     * instance 2 (interface type 5, §8.22) with the PGW-U TEID/address of the S5-C result.
     */
    @Test
    void createSessionResponseCarriesTheS5S8uPgwFteidAtInstance2() throws Exception {
        int s11c = establish(7);
        Gtpv2Message rsp = sent.stream()
                .filter(SendGtpv2Message.class::isInstance)
                .map(c -> ((SendGtpv2Message) c).message())
                .filter(m -> m.type() == Gtpv2MessageType.CREATE_SESSION_RESPONSE)
                .findFirst().orElseThrow();
        List<Gtpv2Ie> bearer = et.epc.sgwc.GtpcShapes.firstBearer(rsp);
        Gtpv2Ie s1u = fteidIe(bearer, 0);
        assertNotNull(s1u, "S1-U SGW F-TEID stays at instance 0");
        // §8.22 (TS_29.274.txt:4879): interface type 1 = S1-U SGW GTP-U.
        assertEquals(1, Gtpv2Ies.decodeFteid(s1u.value()).interfaceType());
        Gtpv2Ie pgwU = fteidIe(bearer, 2);
        assertNotNull(pgwU, "Table 7.2.2-2: S5/S8-U PGW F-TEID at instance 2");
        GtpFteid f = Gtpv2Ies.decodeFteid(pgwU.value());
        // §8.22 (TS_29.274.txt:4883): interface type 5 = S5/S8 PGW GTP-U.
        assertEquals(5, f.interfaceType(), "§8.22: S5/S8 PGW GTP-U");
        SgwControl.ControlPeers peers = sgw.controlPeers(s11c, 5);
        assertNotNull(peers);
        assertEquals(peers.pgwS5u().teid(), f.teid());
        assertEquals(peers.pgwS5u().address(), f.address());
        assertNotEquals(peers.pgwS5c().teid(), f.teid(), "not the S5/S8-C control F-TEID");
    }

    /**
     * TS 29.274 §7.7.6 (:3685) + Table 7.2.7-2 (:1466): the S1 eNodeB F-TEID is a conditional IE
     * (instance 0); its absence is "Conditional IE missing" naming the offending F-TEID.
     */
    @Test
    void modifyBearerWithoutS1uEnbFteidAnswersCause103AndNamesTheIe() throws Exception {
        int s11c = establish(7);
        sent.clear();
        byte[] bc = Gtpv2Codec.encodeIes(List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5})));
        Gtpv2Message noEnb = new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST,
                s11c, 15, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bc)));
        sbb.onEvent(new Gtpv2MessageEvent(noEnb, MME), null);
        Gtpv2Ie cause = last().first(Gtpv2Ie.CAUSE);
        assertEquals(103, cause.value()[0] & 0xff, "§7.7.6: Conditional IE missing");
        assertEquals(Gtpv2Ie.FTEID, cause.value()[2] & 0xff, "offending F-TEID named");
        assertEquals(0, cause.value()[5] & 0xff, "instance 0 of the missing S1 eNodeB F-TEID");
    }

    /**
     * TS 29.274 §8.4 (:4216): a generic error condition is "System failure" (72), not "No
     * resources available" (73). A failed Sxa modification send drives the request catch-all.
     */
    @Test
    void modifyBearerFailureAnswersSystemFailureNotNoResources() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-sgwc-1");
        HeapSessionStore store = new HeapSessionStore();
        InetAddress local = InetAddress.getByName("192.0.2.30");
        List<OutboundCommand> pfcpRecorded = new ArrayList<>();
        final boolean[] fail = {false};
        RaCommandPort switchablePfcp = cmd -> {
            if (fail[0]) {
                throw new RuntimeException("sxa boom");
            }
            pfcpRecorded.add(cmd);
        };
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store, switchablePfcp, local, SGWU);
        SgwControl sgw = new SgwControl(cfg, store, pgw, switchablePfcp, local, local, SGWU);
        GtpGatewaySbb.$Concrete s = new GtpGatewaySbb.$Concrete(sgw, pgw, null);
        inject(s, "gtpRa", gtpPort);
        inject(s, "pfcpRa", switchablePfcp);
        s.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        // Answer both PFCP establishments (Sxb at the PGW-C, then Sxa at the SGW-C).
        for (int i = 0; i < pfcpRecorded.size(); i++) {
            if (pfcpRecorded.get(i) instanceof PfcpSessionEstablishment est) {
                PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE,
                        est.seid(), 51, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1),
                                PfcpIes.fSeid(8_000L + est.seid(), InetAddress.getByName("192.0.2.40")))));
                s.onEvent(new PfcpMessageEvent(rsp, SGWU), null);
            }
        }
        int s11c = s.getS11cTeid();
        sent.clear();
        fail[0] = true;
        s.onEvent(new Gtpv2MessageEvent(mbr(s11c, 8, 0x3333), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(72, lastCause(), "§8.4: System failure for a generic error");
        assertNotEquals(73, lastCause(), "never 'No resources available' for a generic error");
    }

    private static Gtpv2Message mbrNoEbi(int teid, int seq) {
        return new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST, teid, seq, (byte) 1, List.of());
    }

    private static Gtpv2Ie fteidIe(List<Gtpv2Ie> bearer, int instance) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == instance) {
                return ie;
            }
        }
        return null;
    }

    /** Table 7.2.1-2: the EBI of the Bearer Context to be created is mandatory, never defaulted. */
    @Test
    void createSessionWithoutEbiAnswersCause70AndNamesTheIe() throws Exception {
        sbb = combinedSbb();
        Gtpv2Message noEbi = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 3, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new GtpFteid(0x1111, InetAddress.getByName("192.0.2.50"), 10))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(et.epc.sgwc.GtpcShapes.BEARER_QOS, 0, new byte[22]))))));
        sbb.onEvent(new Gtpv2MessageEvent(noEbi, MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        Gtpv2Ie cause = rsp.first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.EBI, cause.value()[2] & 0xff, "offending IE named in the Cause");
        assertEquals(2, cause.value()[1] & 0xff, "BCE: the error is in the Bearer Context");
        assertTrue(sent.size() == 1, "nothing else was ordered");
    }
}
