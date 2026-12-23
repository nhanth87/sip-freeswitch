package et.epc.sgwc.sbbs;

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
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.pcef.PcefService;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import et.epc.sgwc.GtpcShapes;
import et.epc.sgwc.S5cSessionResult;
import et.epc.sgwc.SgwControl;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** SGW-C SBB procedures driven directly, without a SLEE container. */
class SgwcSbbTest {

    private static final InetSocketAddress MME = new InetSocketAddress("192.0.2.10", 2123);
    private static final InetSocketAddress PGWC = new InetSocketAddress("192.0.2.70", 2123);
    private static final InetSocketAddress SGWU = new InetSocketAddress("192.0.2.40", 8805);

    private final List<OutboundCommand> sent = new ArrayList<>();
    private final RaCommandPort gtpPort = sent::add;
    private final List<OutboundCommand> pfcpSent = new ArrayList<>();

    private SgwcSbb.$Concrete sbb;

    @BeforeEach
    void setUp() {
        sbb = new SgwcSbb.$Concrete((SgwControl) null);
        inject(sbb, "gtpRa", gtpPort);
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field f = SgwcSbb.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Wire S5-C SGW-C: its GTPS-C leg is a real request/response so the test can drive
     * both PFCP phases through the SBB's own event entry points.
     */
    private SgwcSbb.$Concrete wiredSbb() throws Exception {
        return wiredSbb(pfcpPort());
    }

    private SgwcSbb.$Concrete wiredSbb(RaCommandPort pfcp) throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-sgwc-1");
        HeapSessionStore store = new HeapSessionStore();
        InetAddress local = InetAddress.getByName("192.0.2.30");
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store,
                pfcp, local, SGWU);
        SgwControl sgw = new SgwControl(cfg, store, pgw, pfcp, local, local, SGWU,
                gtpPort, true, PGWC);
        SgwcSbb.$Concrete s = new SgwcSbb.$Concrete(sgw);
        inject(s, "gtpRa", gtpPort);
        return s;
    }

    private RaCommandPort pfcpPort() {
        return pfcpSent::add;
    }

    private Gtpv2Message last() {
        assertTrue(!sent.isEmpty(), "expected an outbound GTP message");
        return ((SendGtpv2Message) sent.get(sent.size() - 1)).message();
    }

    private int lastCause() {
        return last().first(Gtpv2Ie.CAUSE).value()[0] & 0xff;
    }

    /** Feed a PFCP establishment response for the last establishment sent. */
    private void acceptLastEstablishment() throws Exception {
        PfcpSessionEstablishment est = pfcpSent.stream()
                .filter(PfcpSessionEstablishment.class::isInstance)
                .map(PfcpSessionEstablishment.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE,
                est.seid(), 51, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1),
                        PfcpIes.fSeid(8_000L + est.seid(), InetAddress.getByName("192.0.2.40")))));
        sbb.onEvent(new PfcpMessageEvent(rsp, SGWU), null);
    }

    /**
     * Full S11 create over a wire S5-C: request out, S5-C response in, Sxa request out,
     * Sxa response in → Create Session Response.
     *
     * @return the SGW S11-C TEID the SBB stored in CMP
     */
    private int establish() throws Exception {
        return establish(null);
    }

    /**
     * As {@link #establish()}, with an optional Bearer Level QoS in the PGW's S5-C response
     * (TS 29.274 Table 7.2.2-2: relayed on S11 only when the PGW modified it).
     */
    private int establish(byte[] s5cBearerQos) throws Exception {
        return establish(s5cBearerQos, pfcpPort());
    }

    private int establish(byte[] s5cBearerQos, RaCommandPort pfcp) throws Exception {
        sbb = wiredSbb(pfcp);
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        Gtpv2Message s5cReq = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_REQUEST, s5cReq.type());
        int sgwS5cTeid = GtpcShapes.fteidAt(s5cReq, 0).teid();
        List<Gtpv2Ie> bearer = new ArrayList<>();
        bearer.add(GtpcShapes.fteid(2, new FteidHelper().pgwS5u()));
        if (s5cBearerQos != null) {
            bearer.add(new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, s5cBearerQos));
        }
        Gtpv2Message s5cRsp = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                sgwS5cTeid, s5cReq.sequence(), s5cReq.recovery(),
                List.of(Gtpv2Ies.causeAccepted(),
                        GtpcShapes.fteid(1, new FteidHelper().pgwS5c()),
                        new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(ip("10.64.0.10"))),
                        GtpcShapes.bearerContext(5, 16, bearer)));
        sbb.onEvent(new Gtpv2MessageEvent(s5cRsp, PGWC), null);
        acceptLastEstablishment();
        return sbb.getS11cTeid();
    }

    private static Gtpv2Message csr(int seq) throws Exception {
        byte[] qos = new byte[22];
        qos[0] = 0x64;
        qos[1] = 9;
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(
                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, qos)));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, seq, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new GtpFteid(0x1111, ip("192.0.2.50"), 10))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer)));
    }

    private static Gtpv2Message mbr(int s11cTeid, int seq, int enbTeid) throws Exception {
        byte[] bc = Gtpv2Ies.encodeBearerContext((byte) 5,
                new GtpFteid(enbTeid, ip("192.0.2.51"), 0),
                Gtpv2Ies.causeAccepted());
        return new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST, s11cTeid, seq, (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bc)));
    }

    private static InetAddress ip(String host) throws Exception {
        return InetAddress.getByName(host);
    }

    /** F-TEIDs of a peer PGW-C for the S5-C response. */
    private static final class FteidHelper {
        et.epc.api.Fteid pgwS5c() throws Exception {
            return new et.epc.api.Fteid(0x7777, ip("192.0.2.60"), GtpcShapes.IF_S5C_PGW);
        }

        et.epc.api.Fteid pgwS5u() throws Exception {
            return new et.epc.api.Fteid(0x8888, ip("192.0.2.61"), GtpcShapes.IF_S5U_PGW);
        }
    }

    @Test
    void createSessionDelegatesToSgwAndAnswers() throws Exception {
        int s11c = establish();
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(7, rsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
        // Accepted-path regression (TS 29.274 §5.5.2 :410): the header is the MME's S11 TEID,
        // never the request header TEID (our own, zero on a first create).
        assertEquals(0x1111, rsp.teid(), "accepted answer keeps the MME S11 TEID");
        assertNotEquals(0, rsp.teid(), "never the request header TEID");
        assertNotNull(rsp.first(Gtpv2Ie.FTEID));
        assertNotNull(rsp.first(Gtpv2Ie.PDN_ADDRESS));
        assertNotNull(rsp.first(Gtpv2Ie.BEARER_CONTEXT));
        assertEquals("001010000000001", sbb.getImsi());
        assertEquals("internet", sbb.getApn());
        assertEquals(s11c, sbb.getS11cTeid().intValue());
        assertTrue(s11c != 0);
    }

    @Test
    void createSessionWithoutSgwAnswersCause68() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(3), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(68, lastCause(), "§8.4: Service not supported");
        // §5.5.2 (:410): no session exists; the requester's Sender F-TEID is the peer TEID,
        // and the request header TEID (zero) must not be echoed back.
        assertEquals(0x1111, rsp.teid(), "Sender F-TEID, not the zero request header");
    }

    /** §5.5.2 (:410): an S5-C rejection answers the MME S11 TEID, not the S5-C request header. */
    @Test
    void createSessionS5cRejectionAnswersTheMmeTeid() throws Exception {
        sbb = wiredSbb();
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        Gtpv2Message s5cReq = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_REQUEST, s5cReq.type());
        int sgwS5cTeid = GtpcShapes.fteidAt(s5cReq, 0).teid();
        Gtpv2Message s5cRsp = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                sgwS5cTeid, s5cReq.sequence(), s5cReq.recovery(),
                List.of(Gtpv2Ies.cause(73)));
        sbb.onEvent(new Gtpv2MessageEvent(s5cRsp, PGWC), null);
        Gtpv2Message gtpRsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, gtpRsp.type());
        assertEquals(73, lastCause());
        assertEquals(0x1111, gtpRsp.teid(), "response header = MME S11 TEID from the session");
        assertNotEquals(sgwS5cTeid, gtpRsp.teid(), "never the request leg's header TEID (our own)");
    }

    @Test
    void modifyBearerDelegatesAndAnswers() throws Exception {
        int s11c = establish();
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
        // Accepted-path regression (§5.5.2 :410): MME S11 TEID, not the request header TEID.
        assertEquals(0x1111, rsp.teid());
        assertNotEquals(s11c, rsp.teid(), "never the request header TEID (our own)");
        assertNotNull(rsp.first(Gtpv2Ie.BEARER_CONTEXT));
    }

    @Test
    void modifyBearerWithoutSgwAnswersCause64() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(mbr(0x1111, 5, 0x2222), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(64, lastCause());
        // §5.5.2 (:409): unknown TEID-C -> "Context not found" with header TEID zero.
        assertEquals(0, rsp.teid(), "unknown TEID-C answers zero, never the request header TEID");
    }

    /** Table 7.2.7-1: the Bearer Context to be modified needs its EBI (M), no default. */
    @Test
    void modifyBearerWithoutEbiAnswersCause70() throws Exception {
        Gtpv2Message noEbi = new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST,
                0x1111, 9, (byte) 1, List.of());
        sbb.onEvent(new Gtpv2MessageEvent(noEbi, MME), null);
        Gtpv2Ie cause = last().first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.EBI, cause.value()[2] & 0xff, "offending IE named");
    }

    @Test
    void deleteSessionWithoutContextAnswersContextNotFound() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(
                new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST, 0, 9, (byte) 1, List.of()),
                MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.DELETE_SESSION_RESPONSE, rsp.type());
        assertEquals(9, rsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause());
    }

    @Test
    void releaseAccessBearersWithKnownTeidAnswersAcceptedAfterThePfcpModification() throws Exception {
        int s11c = establish();
        sent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.RELEASE_ACCESS_BEARERS_REQUEST, s11c, 10, (byte) 1, List.of()),
                MME), null);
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
    void releaseAccessBearersUnknownTeidAnswersContextNotFound() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.RELEASE_ACCESS_BEARERS_REQUEST, 0xdead, 6, (byte) 1, List.of()),
                MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE, rsp.type());
        assertEquals(0, rsp.teid(),
                "TS 29.274 §5.5.2: unknown TEID-C -> Context not found, response header TEID zero");
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause());
    }

    @Test
    void pfcpAssociationIsStatusOnly() throws Exception {
        sbb.onEvent(new PfcpMessageEvent(PfcpMessage.associationSetupRequest(1), MME), null);
        assertTrue(sent.isEmpty());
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

    /** §5.5.2 (:410): a Create Session Request has no session yet; its Sender F-TEID is the peer TEID. */
    @Test
    void createSessionRejectionUsesTheSenderFteidNotTheRequestHeader() throws Exception {
        Gtpv2Message withSender = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST,
                0, 4, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                        new GtpFteid(0x1111, ip("192.0.2.50"), 10)))));
        sbb.onEvent(new Gtpv2MessageEvent(withSender, MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        Gtpv2Ie cause = rsp.first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.IMSI, cause.value()[2] & 0xff, "§8.4: offending IMSI named");
        assertEquals(0x1111, rsp.teid(), "Sender F-TEID, not the zero request header");
    }

    /** §5.5.2 (:410): a protocol-error rejection carries the looked-up MME TEID, not ours. */
    @Test
    void modifyBearerProtocolRejectionUsesTheMmeTeidNotTheRequestHeader() throws Exception {
        int s11c = establish();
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

    /** Dedicated Delete branch with no SgwControl: unknown TEID-C, header zero, cause 64. */
    @Test
    void deleteSessionWithoutContextAnswersContextNotFoundWithZeroHeader() {
        sbb.onEvent(new Gtpv2MessageEvent(new Gtpv2Message(
                Gtpv2MessageType.DELETE_SESSION_REQUEST, 0xdead, 11, (byte) 1, List.of()), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.DELETE_SESSION_RESPONSE, rsp.type());
        assertEquals(0, rsp.teid(), "§5.5.2: unknown TEID-C -> header zero");
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, lastCause());
    }

    /**
     * TS 29.274 Table 7.2.2-2 (:973): the dedicated SGW-C builder carries the S5/S8-U PGW
     * F-TEID at instance 2 (interface type 5, §8.22) with the exact PGW-U TEID/address of the
     * S5-C result, and keeps the S1-U SGW F-TEID at instance 0.
     */
    @Test
    void createSessionResponseCarriesTheS5S8uPgwFteidAtInstance2() throws Exception {
        establish();
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        List<Gtpv2Ie> bearer = GtpcShapes.firstBearer(rsp);
        Gtpv2Ie s1u = fteidIe(bearer, 0);
        assertNotNull(s1u, "S1-U SGW F-TEID stays at instance 0");
        // §8.22 (TS_29.274.txt:4879): interface type 1 = S1-U SGW GTP-U.
        assertEquals(1, Gtpv2Ies.decodeFteid(s1u.value()).interfaceType());
        Gtpv2Ie pgwU = fteidIe(bearer, 2);
        assertNotNull(pgwU, "Table 7.2.2-2: S5/S8-U PGW F-TEID at instance 2");
        GtpFteid f = Gtpv2Ies.decodeFteid(pgwU.value());
        // §8.22 (TS_29.274.txt:4883): interface type 5 = S5/S8 PGW GTP-U.
        assertEquals(5, f.interfaceType(), "§8.22: S5/S8 PGW GTP-U");
        assertEquals(0x8888, f.teid(), "exact PGW-U TEID from the S5-C result");
        assertEquals(ip("192.0.2.61"), f.address(), "exact PGW-U address from the S5-C result");
        assertNull(GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_QOS),
                "Table 7.2.2-2: no Bearer QoS when the PGW did not modify it");
    }

    /** Table 7.2.2-2: the PGW-modified Bearer QoS is still relayed next to the instance-2 IE. */
    @Test
    void modifiedBearerQosIsRelayedNextToTheInstance2Fteid() throws Exception {
        byte[] qos = new byte[22];
        qos[0] = 0x60;
        qos[1] = 8;
        establish(qos);
        List<Gtpv2Ie> bearer = GtpcShapes.firstBearer(last());
        assertNotNull(fteidIe(bearer, 2), "S5/S8-U PGW F-TEID at instance 2");
        byte[] relayed = GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_QOS);
        assertNotNull(relayed, "Bearer Level QoS relayed when the PGW modified it");
        assertEquals(8, relayed[1] & 0xff);
    }

    /**
     * TS 29.274 Table 7.2.2-1/7.2.2-2: the dedicated SGW-C decoder accepts the dedicated PGW-C's
     * own response shape — control F-TEID at instance 1, S5/S8-U PGW F-TEID at instance 2 inside
     * the Bearer Context — so both ends conform to the same table.
     */
    @Test
    void s5cDecoderAcceptsTheDedicatedPgwCResponseShape() throws Exception {
        FteidHelper h = new FteidHelper();
        List<Gtpv2Ie> bearer = new ArrayList<>();
        bearer.add(GtpcShapes.fteid(2, h.pgwS5u()));
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                0x7777, 7, (byte) 1,
                List.of(Gtpv2Ies.causeAccepted(),
                        GtpcShapes.fteid(1, h.pgwS5c()),
                        new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(ip("10.64.0.10"))),
                        GtpcShapes.bearerContext(5, 16, bearer)));
        S5cSessionResult s5 = SgwControl.decodeS5cResponse(rsp);
        assertEquals(h.pgwS5c().teid(), s5.pgwS5c().teid(), "control F-TEID decoded from instance 1");
        assertEquals(h.pgwS5c().address(), s5.pgwS5c().address());
        assertEquals(h.pgwS5u().teid(), s5.pgwS5u().teid(), "S5/S8-U PGW F-TEID from instance 2");
    }

    /**
     * TS 29.274 §7.7.6 (:3685) + Table 7.2.7-2 (:1466): the S1 eNodeB F-TEID is a conditional IE
     * (instance 0); its absence is "Conditional IE missing" naming the offending F-TEID — the
     * dedicated SBB rejects instead of falling back to the sender F-TEID.
     */
    @Test
    void modifyBearerWithoutS1uEnbFteidAnswersCause103AndNamesTheIe() throws Exception {
        int s11c = establish();
        sent.clear();
        pfcpSent.clear();
        byte[] bc = Gtpv2Codec.encodeIes(List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5})));
        Gtpv2Message noEnb = new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST,
                s11c, 12, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bc)));
        sbb.onEvent(new Gtpv2MessageEvent(noEnb, MME), null);
        Gtpv2Ie cause = last().first(Gtpv2Ie.CAUSE);
        assertEquals(103, cause.value()[0] & 0xff, "§7.7.6: Conditional IE missing");
        assertEquals(Gtpv2Ie.FTEID, cause.value()[2] & 0xff, "offending F-TEID named");
        assertEquals(0, cause.value()[5] & 0xff, "instance 0 of the missing S1 eNodeB F-TEID");
        assertTrue(pfcpSent.isEmpty(), "no Sxa modification: the sender F-TEID fallback is never used");
    }

    /**
     * TS 29.274 §8.4 (:4216): a generic error condition is "System failure" (72), not "No
     * resources available" (73). A failed Sxa modification send drives the request catch-all.
     */
    @Test
    void modifyBearerFailureAnswersSystemFailureNotNoResources() throws Exception {
        final boolean[] fail = {false};
        RaCommandPort switchablePfcp = cmd -> {
            if (fail[0]) {
                throw new RuntimeException("sxa boom");
            }
            pfcpSent.add(cmd);
        };
        int s11c = establish(null, switchablePfcp);
        sent.clear();
        fail[0] = true;
        sbb.onEvent(new Gtpv2MessageEvent(mbr(s11c, 8, 0x3333), MME), null);
        Gtpv2Message rsp = last();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(72, lastCause(), "§8.4: System failure for a generic error");
        assertNotEquals(73, lastCause(), "never 'No resources available' for a generic error");
    }

    /**
     * TS 29.274 §7.7.5 (:3678): an unexpected triggered message that is not a request is
     * discarded. A RuntimeException while handling an inbound S5-C Create Session Response sends
     * nothing (the host already guards; the dedicated SBB now does too).
     */
    @Test
    void exceptionHandlingAnInboundResponseSendsNothing() throws Exception {
        RaCommandPort throwingPfcp = cmd -> { throw new RuntimeException("sxa boom"); };
        sbb = wiredSbb(throwingPfcp);
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        Gtpv2Message s5cReq = last();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_REQUEST, s5cReq.type());
        int sgwS5cTeid = GtpcShapes.fteidAt(s5cReq, 0).teid();
        sent.clear();
        List<Gtpv2Ie> bearer = new ArrayList<>();
        bearer.add(GtpcShapes.fteid(2, new FteidHelper().pgwS5u()));
        Gtpv2Message s5cRsp = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                sgwS5cTeid, s5cReq.sequence(), s5cReq.recovery(),
                List.of(Gtpv2Ies.causeAccepted(),
                        GtpcShapes.fteid(1, new FteidHelper().pgwS5c()),
                        new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(ip("10.64.0.10"))),
                        GtpcShapes.bearerContext(5, 16, bearer)));
        sbb.onEvent(new Gtpv2MessageEvent(s5cRsp, PGWC), null);
        assertTrue(sent.isEmpty(), "§7.7.5: an inbound response that fails is discarded, not answered");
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
}
