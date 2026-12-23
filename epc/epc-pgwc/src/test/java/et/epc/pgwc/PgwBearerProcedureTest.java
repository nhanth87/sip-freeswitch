package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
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
import et.epc.api.QosProfile;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.pcef.PcefService;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The PGW-C's dedicated-bearer procedures: {@code beginCreateBearer} sends the S5 Create Bearer
 * Request, the SGW-C's Create Bearer Response programs the Sxb PDR/FAR pair, and
 * {@code beginDeleteBearer} / {@code onDeleteBearerResponse} remove it.
 */
class PgwBearerProcedureTest {

    private final List<SendGtpv2Message> gtpSent = new ArrayList<>();
    private final List<OutboundCommand> pfcpSent = new ArrayList<>();

    private static InetAddress ip(String host) {
        try {
            return InetAddress.getByName(host);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class RecordingPfcp implements RaCommandPort {
        final List<OutboundCommand> cmds = new ArrayList<>();

        @Override
        public void sendCommand(OutboundCommand command) {
            cmds.add(command);
        }
    }

    private record Fixture(PgwControl pgw, RecordingPfcp pfcp, HeapSessionStore store, Imsi imsi,
                           int pgwS5cTeid, long seid) {}

    private Fixture fixture() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-pgwc-1");
        HeapSessionStore store = new HeapSessionStore();
        RecordingPfcp pfcp = new RecordingPfcp();
        RaCommandPort gtp = cmd -> gtpSent.add((SendGtpv2Message) cmd);
        InetAddress local = ip("192.0.2.30");
        InetSocketAddress up = new InetSocketAddress("192.0.2.40", 8805);
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store, pfcp, local, up,
                ip("192.0.2.61"), 1_048_576L, 60, 5_000L, gtp);
        Imsi imsi = new Imsi("001010000000001");
        Fteid sgwS5u = new Fteid(0x2222, ip("192.0.2.50"), 4);
        PgwControl.Allocation alloc = pgw.beginCreate(imsi, ApnConfig.internet(), 5, sgwS5u);
        PgwControl.EstablishOutcome o = pgw.onPfcpEstablishmentResponse(new PfcpMessage(
                PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, alloc.seid(), 51,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1),
                        PfcpIes.fSeid(9_000L + alloc.seid(), ip("192.0.2.40")))))).orElseThrow();
        int pgwS5cTeid = o.result().pgwS5c().teid();
        Fteid sgwS5c = new Fteid(0x7777, ip("192.0.2.50"), 6);
        pgw.registerS5c(pgwS5cTeid, new PgwControl.S5cPeer(imsi, ApnConfig.internet().apn(), 5, sgwS5c));
        return new Fixture(pgw, pfcp, store, imsi, pgwS5cTeid, alloc.seid());
    }

    private static QosProfile qci1() {
        return new QosProfile(1, 5, true, false, 100_000_000L, 100_000_000L, 100_000_000L, 100_000_000L);
    }

    @Test
    void beginCreateBearerSendsTheS5CreateBearerRequest() throws Exception {
        Fixture f = fixture();
        int before = gtpSent.size();
        assertTrue(f.pgw().beginCreateBearer(f.imsi(), 5, qci1(), null));
        assertEquals(before + 1, gtpSent.size());
        SendGtpv2Message sent = gtpSent.get(gtpSent.size() - 1);
        assertEquals(Gtpv2MessageType.CREATE_BEARER_REQUEST, sent.message().type());
        assertEquals(0x7777, sent.message().teid(), "header TEID = SGW-C S5-C TEID (§5.5.2)");
    }

    @Test
    void beginCreateBearerOnUnknownPdnConnectionIsFalse() throws Exception {
        Fixture f = fixture();
        assertFalse(f.pgw().beginCreateBearer(new Imsi("001010000000999"), 5, qci1(), null));
    }

    @Test
    void createBearerWithAPccRuleCarriesItsRatesGateAndSdfToTheUp() throws Exception {
        Fixture f = fixture();
        String flow = "permit out 17 from 198.51.100.0/24 5004 to assigned 5000";
        et.epc.pcef.PccRule voice = new et.epc.pcef.PccRule("voice", 1, 5, true, false,
                64_000, 128_000, 32_000, 64_000, null, null, flow, false);
        assertTrue(f.pgw().beginCreateBearer(f.imsi(), 5, qci1(), null, voice));

        SendGtpv2Message s5 = gtpSent.get(gtpSent.size() - 1);
        Gtpv2Ie bearerQos = Gtpv2Ies.decodeGrouped(s5.message().first(Gtpv2Ie.BEARER_CONTEXT).value())
                .stream().filter(ie -> ie.type() == PgwBearerShapes.BEARER_QOS)
                .findFirst().orElseThrow();
        // TS 29.274 Figure 8.15-1: octets 7-11 UL MBR, 12-16 DL MBR, 17-21 UL GBR, 22-26 DL GBR.
        assertEquals(64, fiveOctets(bearerQos.value(), 2), "UL MBR in kbps");
        assertEquals(128, fiveOctets(bearerQos.value(), 7), "DL MBR in kbps");
        assertEquals(32, fiveOctets(bearerQos.value(), 12), "UL GBR in kbps");
        assertEquals(64, fiveOctets(bearerQos.value(), 17), "DL GBR in kbps");

        int seq = s5.message().sequence();
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, 0x9001, seq, (byte) 1,
                List.of(Gtpv2Ies.causeAccepted(),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0,
                                com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(List.of(
                                        new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                        Gtpv2Ies.causeAccepted(),
                                        new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(
                                                new com.microjainslee.ra.gtpv2c.GtpFteid(0x8801,
                                                        ip("192.0.2.50"), 4))))))));
        assertTrue(f.pgw().onCreateBearerResponse(rsp));

        PfcpSessionModification mod = f.pfcp().cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((first, second) -> second).orElseThrow();
        com.microjainslee.ra.pfcp.PfcpQer qer = mod.ies().stream()
                .filter(ie -> ie.type() == PfcpIe.CREATE_QER)
                .map(PfcpIes::parseQer).findFirst().orElseThrow();
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(64, 128), qer.mbr());
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(32, 64), qer.gbr());
        assertEquals(SxbRules.GATE_CLOSED, qer.gateStatus());
        PfcpIe dlPdr = mod.ies().stream().filter(ie -> ie.type() == PfcpIe.CREATE_PDR)
                .filter(ie -> PfcpIes.parsePdr(ie).pdrId() == (short) 13)
                .findFirst().orElseThrow();
        PfcpIe pdi = PfcpIes.find(PfcpIes.children(dlPdr), PfcpIe.PDI);
        assertEquals(flow, new String(PfcpIes.parseSdfFilter(
                PfcpIes.find(PfcpIes.children(pdi), PfcpIe.SDF_FILTER)).flowDescription(),
                java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static long fiveOctets(byte[] v, int offset) {
        long out = 0;
        for (int i = 0; i < 5; i++) {
            out = (out << 8) | (v[offset + i] & 0xffL);
        }
        return out;
    }

    @Test
    void createBearerResponseProgramsSxbPdrFar() throws Exception {
        Fixture f = fixture();
        assertTrue(f.pgw().beginCreateBearer(f.imsi(), 5, qci1(), null));
        int seq = gtpSent.get(gtpSent.size() - 1).message().sequence();

        // Build the S5 Create Bearer Response directly from Table 7.2.4-2.
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, 0x9001, seq, (byte) 1,
                List.of(
                        Gtpv2Ies.causeAccepted(),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                                List.of(
                                        new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                        Gtpv2Ies.causeAccepted(),
                                        new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(
                                                new com.microjainslee.ra.gtpv2c.GtpFteid(0x8801,
                                                        ip("192.0.2.50"), 4))))))));

        long beforeMods = f.pfcp().cmds.stream().filter(PfcpSessionModification.class::isInstance).count();
        assertTrue(f.pgw().onCreateBearerResponse(rsp));
        List<PfcpSessionModification> mods = f.pfcp().cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(beforeMods + 1, mods.size(), "Sxb Session Modification for the dedicated bearer");
        assertEquals(f.seid(), mods.get(mods.size() - 1).seid());

        // Accept the Sxb modification → the dedicated bearer is provisioned.
        f.pgw().onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                f.seid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertNotNull(f.pgw().dedicated(f.imsi(), 6), "dedicated bearer recorded");
        assertEquals(List.of(6), f.pgw().dedicatedBearers(f.imsi()).stream()
                .map(PgwControl.DedicatedBearer::ebi).toList(), "listed for the admin session view");
    }

    @Test
    void deleteBearerRemovesTheSxbPdrFar() throws Exception {
        Fixture f = fixture();
        assertTrue(f.pgw().beginCreateBearer(f.imsi(), 5, qci1(), null));
        int createSeq = gtpSent.get(gtpSent.size() - 1).message().sequence();
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, 0x9001, createSeq, (byte) 1,
                List.of(
                        Gtpv2Ies.causeAccepted(),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                                List.of(
                                        new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                        Gtpv2Ies.causeAccepted(),
                                        new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(
                                                new com.microjainslee.ra.gtpv2c.GtpFteid(0x8801,
                                                        ip("192.0.2.50"), 4))))))));
        f.pgw().onCreateBearerResponse(rsp);
        f.pgw().onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                f.seid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertNotNull(f.pgw().dedicated(f.imsi(), 6));

        int before = gtpSent.size();
        assertTrue(f.pgw().beginDeleteBearer(f.imsi(), 5, List.of(6)));
        assertEquals(before + 1, gtpSent.size());
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, gtpSent.get(gtpSent.size() - 1).message().type());
        int delSeq = gtpSent.get(gtpSent.size() - 1).message().sequence();

        long modsBefore = f.pfcp().cmds.stream().filter(PfcpSessionModification.class::isInstance).count();
        assertTrue(f.pgw().onDeleteBearerResponse(new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE,
                f.pgwS5cTeid(), delSeq, (byte) 1, List.of(Gtpv2Ies.causeAccepted()))));
        List<PfcpSessionModification> mods = f.pfcp().cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(modsBefore + 1, mods.size(), "Sxb removal modification sent");
        f.pgw().onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                f.seid(), 62, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertEquals(null, f.pgw().dedicated(f.imsi(), 6), "dedicated bearer removed");
    }

    /* ------------------------------------------------------------------ *
     * Delete Bearer Command (TS 29.274 §7.2.17.1) and Failure Indication  *
     * ------------------------------------------------------------------ */

    /** A Delete Bearer Command from the SGW-C: Bearer Contexts at instance 0, Sender F-TEID instance 0. */
    private static Gtpv2Message deleteBearerCommand(int teid, int seq, List<Integer> ebis) throws Exception {
        return deleteBearerCommand(teid, seq, ebis, new Fteid(0x7777, ip("192.0.2.50"), 6));
    }

    /** As above with an explicit Sender F-TEID, for a Command from a second SGW-C peer. */
    private static Gtpv2Message deleteBearerCommand(int teid, int seq, List<Integer> ebis,
                                                    Fteid sender) throws Exception {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                new com.microjainslee.ra.gtpv2c.GtpFteid(sender.teid(), sender.address(),
                        sender.interfaceType()))));
        for (int ebi : ebis) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                    List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi})))));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, teid, seq, (byte) 1, ies);
    }

    @Test
    void deleteBearerCommandForUnknownPdnAnswersFailureIndicationWithTeidZero() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(0xdead, 0x80_0001, List.of(6))));
        assertEquals(1, gtpSent.size());
        Gtpv2Message fi = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, fi.type());
        assertEquals(0, fi.teid(), "§5.5.2: unknown TEID-C -> TEID 0 in the Failure Indication (§7.2.17.2)");
        assertEquals(0x80_0001, fi.sequence(), "§7.6: the Failure Indication copies the Command's sequence");
        assertEquals(64, PgwBearerShapes.topCause(fi), "Cause: Context not found");
        assertEquals(List.of(new PgwBearerShapes.BearerCause(6, 64)), PgwBearerShapes.bearerCauses(fi),
                "Bearer Contexts list the failed bearers");
    }

    @Test
    void deleteBearerCommandWhereNoneCanBeDeletedAnswersFailureIndication() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        // EBI 5 is the default bearer (LBI) of this PDN connection: not a dedicated bearer.
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_0002, List.of(5))));
        assertEquals(1, gtpSent.size());
        Gtpv2Message fi = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, fi.type());
        assertEquals(0x7777, fi.teid(), "known PDN connection: the SGW's S5-C TEID");
        assertEquals(64, PgwBearerShapes.topCause(fi));
    }

    @Test
    void partialDeleteBearerCommandSendsTheRequestWithFailedContexts() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_0003, List.of(6, 5))));
        assertEquals(1, gtpSent.size());
        Gtpv2Message req = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, req.type(),
                "§4.2.5 :309: a successful Command is answered by a Request");
        assertEquals(0x80_0003, req.sequence(), "§7.6 :3641: the Request copies the Command's sequence");
        assertEquals(0x7777, req.teid(), "header TEID = SGW-C S5-C TEID (§5.5.2)");
        assertEquals(List.of(new PgwBearerShapes.BearerCause(5, 64)), PgwBearerShapes.bearerCauses(req),
                "Table 7.2.9.2-1 :1736: the bearers that could not be deleted");

        // The SGW-C's Delete Bearer Response completes the GTP phase → Sxb removal of the deleted bearer.
        long modsBefore = f.pfcp().cmds.stream().filter(PfcpSessionModification.class::isInstance).count();
        assertTrue(f.pgw().onDeleteBearerResponse(new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE,
                f.pgwS5cTeid(), 0x80_0003, (byte) 1, List.of(Gtpv2Ies.causeAccepted()))));
        assertEquals(modsBefore + 1, f.pfcp().cmds.stream()
                .filter(PfcpSessionModification.class::isInstance).count());
    }

    @Test
    void deleteBearerCommandWithoutBearerContextsAnswersFailureIndication() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        Gtpv2Message empty = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND,
                f.pgwS5cTeid(), 0x80_0006, (byte) 1, List.of());
        assertTrue(f.pgw().onDeleteBearerCommand(empty));
        assertEquals(1, gtpSent.size());
        Gtpv2Message fi = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, fi.type());
        assertEquals(70, PgwBearerShapes.topCause(fi),
                "§7.7.6: a mandatory IE is missing (Bearer Contexts, Table 7.2.17.1-1)");
    }

    @Test
    void deleteBearerCommandFromAStaleSenderFteidIsNotHandled() throws Exception {        Fixture f = fixture();
        gtpSent.clear();
        Gtpv2Message stale = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, f.pgwS5cTeid(),
                0x80_0004, (byte) 1, List.of(
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new com.microjainslee.ra.gtpv2c.GtpFteid(0x9999, ip("192.0.2.51"), 6))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}))))));
        assertTrue(f.pgw().onDeleteBearerCommand(stale));
        assertTrue(gtpSent.isEmpty(),
                "Table 7.2.17.1-1 :2389: only the last Sender F-TEID received is handled");
    }

    /* ------------------------------------------------------------------ *
     * Operator disconnect: PGW-initiated Delete Bearer (TS 23.401 §5.4.4.1) *
     * ------------------------------------------------------------------ */

    @Test
    void operatorDisconnectSendsTheLbiRequestAndRemovesTheSessionOnAcceptedResponse() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        PgwControl.DisconnectOutcome o = f.pgw().beginPdnDisconnect(f.imsi(), 5);
        assertTrue(o.sent(), "the Delete Bearer Request left this node");
        assertEquals(1, gtpSent.size());
        Gtpv2Message req = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, req.type());
        assertEquals(5, PgwBearerShapes.topEbiOf(req), "Table 7.2.9.2-1 :1733: LBI of the PDN connection");
        assertTrue(f.pgw().isDisconnecting(f.imsi(), 5));

        assertTrue(f.pgw().onPdnDeleteBearerResponse(new Gtpv2Message(
                Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0x9001, o.sequence(), (byte) 1,
                List.of(Gtpv2Ies.causeAccepted()))));
        assertEquals(0, f.pgw().pendingPdnDisconnectCount());
        assertTrue(f.store().get(et.epc.api.cluster.SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(f.imsi(), new et.epc.api.BearerId(5)))).isEmpty(),
                "the checkpoint is removed only now, after the response");
        assertTrue(f.pgw().isReleasing(f.seid()), "the Sxb Session Deletion is in flight (final usage awaited)");
        assertTrue(f.pfcp().cmds.stream().anyMatch(
                com.microjainslee.ra.pfcp.command.PfcpSessionDeletion.class::isInstance),
                "Sxb Session Deletion sent (TS 23.401 §5.4.4.1 step 10)");
    }

    @Test
    void operatorDisconnectKeepsTheSessionWhenTheResponseRejects() throws Exception {
        Fixture f = fixture();
        PgwControl.DisconnectOutcome o = f.pgw().beginPdnDisconnect(f.imsi(), 5);
        assertTrue(o.sent());
        assertTrue(f.pgw().onPdnDeleteBearerResponse(new Gtpv2Message(
                Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0x9001, o.sequence(), (byte) 1,
                List.of(Gtpv2Ies.cause(73)))));
        assertEquals(0, f.pgw().pendingPdnDisconnectCount());
        assertTrue(f.store().get(et.epc.api.cluster.SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(f.imsi(), new et.epc.api.BearerId(5)))).isPresent(),
                "a rejected procedure never leaves a half-deleted record");
    }

    @Test
    void operatorDisconnectIsRefusedForAnUnknownSessionAndWhileOneIsInFlight() throws Exception {
        Fixture f = fixture();
        assertFalse(f.pgw().beginPdnDisconnect(new Imsi("001010000000999"), 5).sent());
        assertTrue(f.pgw().beginPdnDisconnect(f.imsi(), 5).sent());
        PgwControl.DisconnectOutcome second = f.pgw().beginPdnDisconnect(f.imsi(), 5);
        assertFalse(second.sent(), "one procedure at a time");
        assertNotNull(second.reason());
    }

    @Test
    void operatorDisconnectTimeoutKeepsTheSession() throws Exception {
        Fixture f = fixture();
        PgwControl.DisconnectOutcome o = f.pgw().beginPdnDisconnect(f.imsi(), 5);
        f.pgw().onPdnDisconnectTimeout(o.sequence());
        assertEquals(0, f.pgw().pendingPdnDisconnectCount());
        assertTrue(f.store().get(et.epc.api.cluster.SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(f.imsi(), new et.epc.api.BearerId(5)))).isPresent(),
                "no answer from the SGW-C: the session is kept, not half-deleted");
    }

    @Test
    void deleteBearerCommandResponseRejectingTheBearerKeepsTheSxbRules() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_0005, List.of(6, 5))));
        long modsBefore = f.pfcp().cmds.stream().filter(PfcpSessionModification.class::isInstance).count();
        // Table 7.2.10.2-2: the MME answers a Bearer Context for EBI 6 with a rejection Cause.
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, f.pgwS5cTeid(), 0x80_0005,
                (byte) 1, List.of(Gtpv2Ies.cause(73),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(
                                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                        Gtpv2Ies.cause(73))))));
        assertTrue(f.pgw().onDeleteBearerResponse(rsp));
        assertEquals(modsBefore, f.pfcp().cmds.stream()
                .filter(PfcpSessionModification.class::isInstance).count(),
                "a bearer the MME rejected keeps its Sxb PDR/FAR");
    }

    @Test
    void retransmittedDeleteBearerCommandKeepsOnePendingProcedure() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_0006, List.of(6))));
        assertEquals(1, gtpSent.size(), "one Delete Bearer Request for the first Command");
        // TS 29.274 §7.6 :3641-3645: a retransmission repeats the Command unchanged, same sequence.
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_0006, List.of(6))));
        assertEquals(1, gtpSent.size(), "the retransmission sends no second Delete Bearer Request");
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, f.pgwS5cTeid(), 0x80_0006,
                (byte) 1, List.of(Gtpv2Ies.causeAccepted(),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0,
                                com.microjainslee.ra.gtpv2c.Gtpv2Codec.encodeIes(List.of(
                                        new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                        Gtpv2Ies.causeAccepted())))));
        assertTrue(f.pgw().onDeleteBearerResponse(rsp),
                "the response still matches the one kept pending procedure");
    }

    /**
     * TS 29.274 §7.6 :3638: a Sequence Number is unique per peer endpoint only, so the same number
     * from a second SGW-C is a different procedure. It runs beside the first one (its own Delete
     * Bearer Request), and each Response is matched by (our S5-C TEID, sequence) - never dropped as
     * a retransmission and never refused.
     */
    @Test
    void sameSequenceFromAnotherPeerIsItsOwnProcedure() throws Exception {
        Fixture f = fixture();
        gtpSent.clear();
        int secondTeid = 0x9002;
        Fteid secondSgw = new Fteid(0x8888, ip("192.0.2.51"), 6);
        f.pgw().registerS5c(secondTeid, new PgwControl.S5cPeer(f.imsi(),
                ApnConfig.internet().apn(), 5, secondSgw));
        int seq = 0x80_0010;
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), seq, List.of(6))));
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, gtpSent.get(0).message().type());

        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(secondTeid, seq, List.of(6), secondSgw)));
        assertEquals(2, gtpSent.size(), "the second peer's Command is its own procedure, not a retransmission");
        Gtpv2Message second = gtpSent.get(1).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, second.type(),
                "§7.2.17.1 :2376-2389: the Command asks for a Delete Bearer Request, not a refusal");
        assertEquals(seq, second.sequence(), "§7.6 :3641: same sequence as the Command");
        assertEquals(secondSgw.teid(), second.teid(), "§5.5.2: header TEID = the second SGW-C's TEID");

        // Each Response is matched on (our S5-C TEID, sequence): both procedures complete.
        assertTrue(f.pgw().onDeleteBearerResponse(new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE,
                f.pgwS5cTeid(), seq, (byte) 1, List.of(Gtpv2Ies.causeAccepted()))),
                "the first procedure matches its response");
        assertTrue(f.pgw().onDeleteBearerResponse(new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE,
                secondTeid, seq, (byte) 1, List.of(Gtpv2Ies.causeAccepted()))),
                "the second procedure matches its own response");
    }

    @Test
    void operatorDisconnectDropsTheS5cPeerSoALaterCommandAnswersContextNotFound() throws Exception {
        Fixture f = fixture();
        PgwControl.DisconnectOutcome o = f.pgw().beginPdnDisconnect(f.imsi(), 5);
        assertTrue(o.sent());
        assertTrue(f.pgw().onPdnDeleteBearerResponse(new Gtpv2Message(
                Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0x9001, o.sequence(), (byte) 1,
                List.of(Gtpv2Ies.causeAccepted()))));
        assertNull(f.pgw().s5cPeer(f.pgwS5cTeid()), "the peer cache follows the deleted checkpoint");
        gtpSent.clear();
        // A Command for the dead S5-C TEID: §5.5.2 unknown TEID-C -> TEID 0 + Context not found.
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_0007, List.of(6))));
        assertEquals(1, gtpSent.size());
        Gtpv2Message fi = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, fi.type());
        assertEquals(0, fi.teid(), "unknown TEID-C -> TEID 0 (§5.5.2)");
        assertEquals(64, PgwBearerShapes.topCause(fi), "Cause: Context not found");
    }
}
