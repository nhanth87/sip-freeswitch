package et.epc.sgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import com.microjainslee.ra.pfcp.command.PfcpSessionModification;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.pcef.PcefService;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The SGW-C dedicated-bearer relay on both hops: S5 Create Bearer Request → S11 (with the S1-U SGW
 * F-TEID), S11 Create Bearer Response → Sxa modification → S5 response; the delete path removes the
 * Sxa PDR/FAR by modification. Unknown S5-C TEID is answered "Context not found" by the caller.
 */
class SgwBearerRelayTest {

    private static final InetSocketAddress PGWC_PEER = new InetSocketAddress("192.0.2.70", 2123);
    private static final InetSocketAddress MME = new InetSocketAddress("192.0.2.9", 2123);

    private final List<SendGtpv2Message> sent = new ArrayList<>();
    private HeapSessionStore store;
    private SgwControlTest.RecordingPort pfcp;
    private PgwControl pgw;
    private SgwControl sgw;

    private void wired() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-sgwc-1");
        store = new HeapSessionStore();
        pfcp = new SgwControlTest.RecordingPort();
        InetAddress local = InetAddress.getByName("192.0.2.30");
        InetSocketAddress sgwu = new InetSocketAddress("192.0.2.40", 8805);
        pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store, pfcp, local, sgwu);
        RaCommandPort gtp = cmd -> sent.add((SendGtpv2Message) cmd);
        sgw = new SgwControl(cfg, store, pgw, pfcp, local, local, sgwu, gtp, true, PGWC_PEER);
    }

    private static SgwControl.S11Context s11(int seq) {
        return new SgwControl.S11Context(MME, seq, (byte) 1,
                new Fteid(0xA001, ip("192.0.2.9"), GtpcShapes.IF_S11_MME), 5, qos(), List.of());
    }

    private static byte[] qos() {
        byte[] v = new byte[22];
        v[0] = 0x64;
        v[1] = 9;
        return v;
    }

    /** Bearer QoS with MBR 64/128 kbps and GBR 32/64 kbps (TS 29.274 §8.15). */
    private static byte[] gbrQos() {
        byte[] v = new byte[22];
        v[0] = 0x64;
        v[1] = 1;
        v[6] = 64;   // UL MBR, octets 7-11
        v[11] = (byte) 128; // DL MBR, octets 12-16
        v[16] = 32;  // UL GBR, octets 17-21
        v[21] = 64;  // DL GBR, octets 22-26
        return v;
    }

    private static InetAddress ip(String host) {
        try {
            return InetAddress.getByName(host);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Establish a PDN connection in wire mode, returning its SGW checkpoint. */
    private SessionCheckpoint establish() throws Exception {
        wired();
        sgw.beginCreateSession(new Imsi("001010000000001"), ApnConfig.internet(), s11(4), null, 0);
        Gtpv2Message s5cReq = sent.get(0).message();
        int sgwS5cTeid = GtpcShapes.fteidAt(s5cReq, 0).teid();
        sgw.onS5cCreateResponse(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, sgwS5cTeid,
                s5cReq.sequence(), (byte) 1, List.of(
                Gtpv2Ies.causeAccepted(),
                GtpcShapes.fteid(1, new Fteid(0x7777, ip("192.0.2.60"), GtpcShapes.IF_S5C_PGW)),
                new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(ip("10.64.0.10"))),
                GtpcShapes.bearerContext(5, 16, List.of(
                        GtpcShapes.fteid(2, new Fteid(0x8888, ip("192.0.2.61"), GtpcShapes.IF_S5U_PGW)))))));
        SgwControl.CreateOutcome outcome = null;
        for (int i = 0; i < pfcp.cmds.size(); i++) {
            if (pfcp.cmds.get(i) instanceof PfcpSessionEstablishment est) {
                outcome = sgw.onPfcpEstablishmentResponse(new PfcpMessage(
                        PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, est.seid(), 51,
                        PfcpCodec.encodeIes(List.of(PfcpIes.cause(1),
                                PfcpIes.fSeid(8_000L + est.seid(), ip("192.0.2.40")))))).orElse(null);
            }
        }
        int s11cTeid = outcome.result().sgwS11c().teid();
        return store.findByS11cTeid(s11cTeid).orElseThrow();
    }

    /** An S5 Create Bearer Request from the PGW-C (built from the tables, not PgwBearerShapes). */
    private static Gtpv2Message s5CreateBearer(int sgwS5cTeid, int seq) {
        List<Gtpv2Ie> bc = List.of(
                new Gtpv2Ie(Gtpv2Ie.FTEID, 1, Gtpv2Ies.encodeFteid(
                        new com.microjainslee.ra.gtpv2c.GtpFteid(0x9001, ip("192.0.2.61"), 5))),
                new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, qos()));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_REQUEST, sgwS5cTeid, seq, (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                        GtpcShapes.bearerContext(0, null, bc)));
    }

    @Test
    void createBearerRequestRelaysOnS11WithTheS1uSgwFteid() throws Exception {
        SessionCheckpoint cp = establish();
        int sgwS5cTeid = cp.sgwS5c().teid();
        int before = sent.size();

        assertTrue(sgw.onS5cCreateBearerRequest(s5CreateBearer(sgwS5cTeid, 20)),
                "known S5-C TEID starts the relay");
        assertEquals(before + 1, sent.size(), "one S11 Create Bearer Request relayed");
        Gtpv2Message s11 = sent.get(sent.size() - 1).message();
        assertEquals(Gtpv2MessageType.CREATE_BEARER_REQUEST, s11.type());
        assertEquals(MME, sent.get(sent.size() - 1).peer());
        assertEquals(0xA001, s11.teid(), "header TEID = MME S11 TEID");
        List<Gtpv2Ie> bearer = Gtpv2Ies.decodeGrouped(s11.first(Gtpv2Ie.BEARER_CONTEXT).value());
        Fteid s1uSgw = GtpcShapes.bearerFteid(bearer, GtpcShapes.IF_S1U_SGW);
        assertNotNull(s1uSgw, "S1-U SGW F-TEID added on S11 (Table 7.2.3-2)");
        assertEquals(GtpcShapes.IF_S1U_SGW, s1uSgw.interfaceType());
    }

    @Test
    void dedicatedBearerSxaQerCarriesTheBearerQosRates() throws Exception {
        SessionCheckpoint cp = establish();
        int sgwS5cTeid = cp.sgwS5c().teid();
        List<Gtpv2Ie> bc = List.of(
                new Gtpv2Ie(Gtpv2Ie.FTEID, 1, Gtpv2Ies.encodeFteid(
                        new com.microjainslee.ra.gtpv2c.GtpFteid(0x9001, ip("192.0.2.61"), 5))),
                new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, gbrQos()));
        sgw.onS5cCreateBearerRequest(new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_REQUEST,
                sgwS5cTeid, 40, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                GtpcShapes.bearerContext(0, null, bc))));
        int s11Seq = sent.get(sent.size() - 1).message().sequence();

        sgw.onS11CreateBearerResponse(new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE,
                sgwS5cTeid, s11Seq, (byte) 1, List.of(Gtpv2Ies.causeAccepted(),
                GtpcShapes.bearerContext(6, 16, List.of(
                        GtpcShapes.fteid(0, new Fteid(0x4001, ip("192.0.2.50"), GtpcShapes.IF_S1U_ENB)),
                        GtpcShapes.fteid(1, new Fteid(0x5001, ip("192.0.2.40"), GtpcShapes.IF_S1U_SGW)))))));

        PfcpSessionModification mod = pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((first, second) -> second).orElseThrow();
        com.microjainslee.ra.pfcp.PfcpQer qer = mod.ies().stream()
                .filter(ie -> ie.type() == PfcpIe.CREATE_QER)
                .map(PfcpIes::parseQer).findFirst().orElseThrow();
        assertEquals(SxaRules.dedicatedQerId(6), qer.qerId(), "own QER, not the default bearer's");
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(64, 128), qer.mbr(),
                "TS 29.244 §8.2.8: the bearer QoS MBR reaches the SGW-U");
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(32, 64), qer.gbr(),
                "TS 29.244 §8.2.9: the bearer QoS GBR reaches the SGW-U");
    }

    @Test
    void unknownS5cTeidIsNotRelayed() throws Exception {
        establish();
        assertFalse(sgw.onS5cCreateBearerRequest(s5CreateBearer(0xdead, 21)),
                "unknown S5-C TEID -> caller answers Context not found");
    }

    @Test
    void createBearerResponseProgramsSxaThenRelaysS5Response() throws Exception {
        SessionCheckpoint cp = establish();
        int sgwS5cTeid = cp.sgwS5c().teid();
        sgw.onS5cCreateBearerRequest(s5CreateBearer(sgwS5cTeid, 22));
        int s11Seq = sent.get(sent.size() - 1).message().sequence();

        // MME answers Create Bearer Response (S11) with the assigned EBI 6 and the S1-U eNB F-TEID.
        Gtpv2Message s11Rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, sgwS5cTeid,
                s11Seq, (byte) 1, List.of(
                Gtpv2Ies.causeAccepted(),
                GtpcShapes.bearerContext(6, 16, List.of(
                        GtpcShapes.fteid(0, new Fteid(0x4001, ip("192.0.2.50"), GtpcShapes.IF_S1U_ENB)),
                        GtpcShapes.fteid(1, new Fteid(0x5001, ip("192.0.2.40"), GtpcShapes.IF_S1U_SGW))))));
        assertTrue(sgw.onS11CreateBearerResponse(s11Rsp), "S11 response completes our relay");

        // The Sxa modification (create the dedicated PDR/FAR pair) was sent; the S5 response waits
        // for its outcome (TS 23.401 §5.4.1 steps 10-11).
        long seid = cp.pfcpSeid();
        List<PfcpSessionModification> mods = pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(1, mods.size(), "one Sxa Session Modification for the dedicated bearer");
        assertEquals(seid, mods.get(0).seid());

        int before = sent.size();
        sgw.onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                seid, 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertEquals(before + 1, sent.size(), "S5 Create Bearer Response follows the Sxa outcome");
        Gtpv2Message s5 = sent.get(sent.size() - 1).message();
        assertEquals(Gtpv2MessageType.CREATE_BEARER_RESPONSE, s5.type());
        assertEquals(22, s5.sequence(),
                "TS 29.274 §7.6: S5 response copies the S5 request sequence (22), not 0/S11");
        assertEquals(0x7777, s5.teid(), "header TEID = PGW S5-C TEID");
        assertEquals(new InetSocketAddress("192.0.2.60", 2123), sent.get(sent.size() - 1).peer(),
                "S5 response goes to the PGW-C's S5-C address (from its F-TEID)");
        assertNotNull(sgw.dedicated(seid, 6), "dedicated bearer recorded");
    }

    @Test
    void deleteBearerRequestRelaysAndResponseRemovesSxaRules() throws Exception {
        SessionCheckpoint cp = establish();
        int sgwS5cTeid = cp.sgwS5c().teid();
        sgw.onS5cCreateBearerRequest(s5CreateBearer(sgwS5cTeid, 30));
        int createSeq = sent.get(sent.size() - 1).message().sequence();
        sgw.onS11CreateBearerResponse(new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, sgwS5cTeid,
                createSeq, (byte) 1, List.of(
                Gtpv2Ies.causeAccepted(),
                GtpcShapes.bearerContext(6, 16, List.of(
                        GtpcShapes.fteid(0, new Fteid(0x4001, ip("192.0.2.50"), GtpcShapes.IF_S1U_ENB)),
                        GtpcShapes.fteid(1, new Fteid(0x5001, ip("192.0.2.40"), GtpcShapes.IF_S1U_SGW)))))));
        sgw.onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                cp.pfcpSeid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));

        // PGW-C deletes the dedicated bearer (EBI 6).
        Gtpv2Message delReq = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST, sgwS5cTeid, 31,
                (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 1, new byte[] {6})));
        int before = sent.size();
        assertTrue(sgw.onS5cDeleteBearerRequest(delReq));
        assertEquals(before + 1, sent.size(), "S11 Delete Bearer Request relayed");
        int delSeq = sent.get(sent.size() - 1).message().sequence();

        Gtpv2Message delRsp = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, sgwS5cTeid,
                delSeq, (byte) 1, List.of(Gtpv2Ies.causeAccepted(),
                GtpcShapes.bearerContext(6, 16, List.of())));
        long modsBefore = pfcp.cmds.stream().filter(PfcpSessionModification.class::isInstance).count();
        assertTrue(sgw.onS11DeleteBearerResponse(delRsp));
        List<PfcpSessionModification> mods = pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(modsBefore + 1, mods.size(), "Sxa removal modification sent");

        int s5Before = sent.size();
        sgw.onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                cp.pfcpSeid(), 62, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertEquals(s5Before + 1, sent.size(), "S5 Delete Bearer Response follows the Sxa outcome");
        assertEquals(Gtpv2MessageType.DELETE_BEARER_RESPONSE, sent.get(sent.size() - 1).message().type());
        assertEquals(31, sent.get(sent.size() - 1).message().sequence(),
                "TS 29.274 §7.6: S5 delete response copies the S5 request sequence (31), not 0");
        assertEquals(null, sgw.dedicated(cp.pfcpSeid(), 6), "dedicated bearer removed");
    }

    @Test
    void rejectedCreateBearerRelaysS5ResponseWithTheS5RequestSequence() throws Exception {
        SessionCheckpoint cp = establish();
        int sgwS5cTeid = cp.sgwS5c().teid();
        sgw.onS5cCreateBearerRequest(s5CreateBearer(sgwS5cTeid, 23));
        int s11Seq = sent.get(sent.size() - 1).message().sequence();

        // MME rejects (cause 73): the S5 relay is sent at once, without Sxa programming.
        assertTrue(sgw.onS11CreateBearerResponse(new Gtpv2Message(
                Gtpv2MessageType.CREATE_BEARER_RESPONSE, sgwS5cTeid, s11Seq, (byte) 1, List.of(
                GtpcShapes.bearerContext(0, 73, List.of())))), "S11 rejection completes our relay");
        Gtpv2Message s5 = sent.get(sent.size() - 1).message();
        assertEquals(Gtpv2MessageType.CREATE_BEARER_RESPONSE, s5.type());
        assertEquals(23, s5.sequence(),
                "TS 29.274 §7.6: even the rejection copies the S5 request sequence (23), not S11's");
    }

    /* ------------------------------------------------------------------ *
     * Delete Bearer Command (66) / Failure Indication (67)                 *
     * ------------------------------------------------------------------ */

    /** Delete Bearer Command from the MME (Table 7.2.17.1-1/-2), sequence MSB set (§7.6 :3641). */
    private static Gtpv2Message deleteBearerCommand(int s11cTeid, int seq, int... ebis) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        for (int ebi : ebis) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                    List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi})))));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, s11cTeid, seq, (byte) 1, ies);
    }

    @Test
    void deleteBearerCommandIsForwardedOnS5AndTheFailureIndicationGoesBackToTheMme() throws Exception {
        SessionCheckpoint cp = establish();
        sent.clear();
        int seq = 0x80_0100;
        assertTrue(sgw.onS11DeleteBearerCommand(deleteBearerCommand(cp.s11cTeid(), seq, 6), MME));

        assertEquals(1, sent.size(), "one Delete Bearer Command forwarded on S5");
        SendGtpv2Message fwd = sent.get(0);
        assertEquals(new InetSocketAddress("192.0.2.60", 2123), fwd.peer(),
                "to the PGW-C's S5-C address (its F-TEID from the Create Session Response)");
        assertEquals(Gtpv2MessageType.DELETE_BEARER_COMMAND, fwd.message().type());
        assertEquals(cp.pgwS5c().teid(), fwd.message().teid(), "header TEID = PGW S5-C TEID (§5.5.2)");
        assertEquals(seq, fwd.message().sequence(), "the Command keeps the MME's sequence");
        assertEquals(List.of(6), GtpcShapes.bearerContextEbis(fwd.message()));
        Fteid sender = null;
        for (Gtpv2Ie ie : fwd.message().ies()) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == 0) {
                sender = GtpcShapes.api(Gtpv2Ies.decodeFteid(ie.value()));
            }
        }
        assertEquals(cp.sgwS5c(), sender, "Table 7.2.17.1-1 :2389: the last Sender F-TEID sent to the PGW");

        // The PGW lost the PDN connection: Failure Indication with TEID 0 + Context not found.
        sent.clear();
        Gtpv2Message fi = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, 0, seq,
                (byte) 1, List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND),
                        GtpcShapes.bearerContext(6, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND, List.of())));
        assertTrue(sgw.onS5cDeleteBearerFailureIndication(fi));
        assertEquals(1, sent.size());
        assertEquals(MME, sent.get(0).peer(), "relayed to the MME");
        Gtpv2Message s11 = sent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, s11.type());
        assertEquals(0xA001, s11.teid(), "header TEID = MME S11 TEID (§5.5.2)");
        assertEquals(seq, s11.sequence(), "§7.6 :3641: the Failure Indication keeps the Command's sequence");
        assertEquals(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND, GtpcShapes.cause(s11));
        assertEquals(List.of(new GtpcShapes.BearerCause(6, 64)), GtpcShapes.bearerCauses(s11));
    }

    @Test
    void deleteBearerCommandForAnUnknownTunnelIsAnsweredByTheSgwItself() throws Exception {
        wired();
        sent.clear();
        int seq = 0x80_0101;
        assertTrue(sgw.onS11DeleteBearerCommand(deleteBearerCommand(0xdead, seq, 6), MME));
        assertEquals(1, sent.size());
        assertEquals(MME, sent.get(0).peer());
        Gtpv2Message s11 = sent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, s11.type());
        assertEquals(0, s11.teid(), "§5.5.2: unknown TEID-C -> TEID 0");
        assertEquals(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND, GtpcShapes.cause(s11));
        assertEquals(List.of(new GtpcShapes.BearerCause(6, 64)), GtpcShapes.bearerCauses(s11));
    }

    /**
     * Whole-PDN Delete Bearer Request (Table 7.2.9.2-1 :1733) from the PGW-C: the SGW relays the
     * LBI on S11 and, on the MME's response, releases the Sxa session and the checkpoint before
     * answering the PGW (TS 23.401 §5.4.4.1 steps 8a-9).
     */
    @Test
    void pdnDeleteBearerRequestRelaysTheLbiAndReleasesTheSession() throws Exception {
        SessionCheckpoint cp = establish();
        sent.clear();
        int s5Seq = 77;
        Gtpv2Message s5Req = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST,
                cp.sgwS5c().teid(), s5Seq, (byte) 1, List.of(
                        new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                        Gtpv2Ies.cause(18)));
        assertTrue(sgw.onS5cDeleteBearerRequest(s5Req), "LBI-only request is relayed");

        assertEquals(1, sent.size());
        Gtpv2Message s11 = sent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, s11.type());
        assertEquals(0xA001, s11.teid(), "header TEID = MME S11 TEID (§5.5.2)");
        assertEquals(5, GtpcShapes.topEbi(s11));
        assertEquals(18, GtpcShapes.cause(s11), "Cause relayed (:1746)");

        int modsBefore = pfcp.cmds.size();
        assertTrue(sgw.onS11DeleteBearerResponse(new Gtpv2Message(
                Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0xA001, s11.sequence(), (byte) 1,
                List.of(Gtpv2Ies.causeAccepted()))));
        assertTrue(store.get(cp.sessionId()).isEmpty(), "checkpoint removed after the MME answered");
        assertTrue(pfcp.cmds.subList(modsBefore, pfcp.cmds.size()).stream()
                        .anyMatch(com.microjainslee.ra.pfcp.command.PfcpSessionDeletion.class::isInstance),
                "Sxa session deleted");

        Gtpv2Message s5Rsp = sent.get(sent.size() - 1).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_RESPONSE, s5Rsp.type());
        assertEquals(77, s5Rsp.sequence(), "§7.6: the S5 response copies the S5 request sequence");
        assertEquals(cp.pgwS5c().teid(), s5Rsp.teid());
    }
}
