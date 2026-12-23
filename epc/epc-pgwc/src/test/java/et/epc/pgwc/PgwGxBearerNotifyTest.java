package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpQer;
import com.microjainslee.ra.pfcp.command.PfcpSessionModification;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.QosProfile;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.pcef.GxPolicy;
import et.epc.pcef.GxSession;
import et.epc.pcef.GxSessionId;
import et.epc.pcef.GxUpdate;
import et.epc.pcef.PccRule;
import et.epc.pcef.PcefService;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Gx side of a Delete Bearer Command (TS 23.401 §5.4.4.2 step 4, TS 29.212 §4.5.6): the CCR-U
 * with the subscribed access-network information, the CCA-U re-authorisation, the RAR decision
 * applied to the remaining bearers, and the visible failure paths that never cost the S5 answer.
 */
class PgwGxBearerNotifyTest {

    private final List<SendGtpv2Message> gtpSent = new ArrayList<>();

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

    /** Records the CCR-U and returns a scripted CCA/U policy. */
    private static final class RecordingGx implements PgwControl.GxPort {
        final List<GxUpdate> updates = new ArrayList<>();
        final List<Long> terminations = new ArrayList<>();
        GxPolicy answer;
        boolean canSend = true;

        @Override public boolean canSend() {
            return canSend;
        }

        @Override public Optional<String> sendCcrUpdate(GxUpdate update) {
            if (!canSend) {
                return Optional.empty();
            }
            updates.add(update);
            return Optional.of("sid");
        }

        @Override public Optional<String> sendCcrTermination(Imsi imsi, String apn,
                                                             long chargingId, long requestNumber) {
            terminations.add(chargingId);
            return Optional.of("sid");
        }

        @Override public GxPolicy policy(String apn, DiameterAnswerEvent answer) {
            return this.answer;
        }
    }

    private record Fixture(PgwControl pgw, PcefService pcef, RecordingPfcp pfcp, HeapSessionStore store,
                           Imsi imsi, int pgwS5cTeid, long seid, long chargingId, Fteid sgwS5c) {}

    private Fixture fixture() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-pgwc-1");
        HeapSessionStore store = new HeapSessionStore();
        RecordingPfcp pfcp = new RecordingPfcp();
        RaCommandPort gtp = cmd -> gtpSent.add((SendGtpv2Message) cmd);
        InetAddress local = ip("192.0.2.30");
        InetSocketAddress up = new InetSocketAddress("192.0.2.40", 8805);
        PcefService pcef = new PcefService();
        PgwControl pgw = new PgwControl(cfg, new Ipam(), pcef, store, pfcp, local, up,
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
        return new Fixture(pgw, pcef, pfcp, store, imsi, pgwS5cTeid, alloc.seid(),
                o.result().chargingId().value(), sgwS5c);
    }

    private static QosProfile qci1() {
        return new QosProfile(1, 5, true, false, 100_000_000L, 100_000_000L,
                100_000_000L, 100_000_000L);
    }

    private static PccRule rule(String name) {
        return new PccRule(name, 1, 5, true, false, 64_000, 128_000, 32_000, 64_000,
                null, null, "permit out 17 from 198.51.100.0/24 5004 to assigned 5000", true);
    }

    private GxSession registerGx(Fixture f, List<Long> triggers) {
        String sid = GxSessionId.of("epc-pgwc-1.epc.lab", f.chargingId());
        GxSession session = f.pgw().registerGxSession(sid, f.imsi(), "internet", "10.64.0.2",
                f.chargingId(), 5);
        session.subscribe(triggers);
        return session;
    }

    /** Create dedicated bearer {@code ebi} bound to {@code ruleName} through the S5/Sxb phases. */
    private void createDedicated(Fixture f, int ebi, String ruleName) {
        assertTrue(f.pgw().beginCreateBearer(f.imsi(), 5, qci1(), null, rule(ruleName)));
        int seq = gtpSent.get(gtpSent.size() - 1).message().sequence();
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, 0x9001, seq, (byte) 1,
                List.of(Gtpv2Ies.causeAccepted(),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi}),
                                Gtpv2Ies.causeAccepted(),
                                new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(new GtpFteid(
                                        0x8801, ip("192.0.2.50"), 4))))))));
        assertTrue(f.pgw().onCreateBearerResponse(rsp));
        f.pgw().onPfcpModificationResponse(new PfcpMessage(
                PfcpMessageType.SESSION_MODIFICATION_RESPONSE, f.seid(), 61,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertNotNull(f.pgw().dedicated(f.imsi(), ebi));
    }

    /** Delete Bearer Command with optional ULI (86), UE Time Zone (114) and RAN/NAS Cause (172). */
    private static Gtpv2Message deleteBearerCommand(int teid, int seq, List<Integer> ebis,
                                                    byte[] uli, byte[] timeZone,
                                                    List<byte[]> ranNasCauses) throws Exception {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                new GtpFteid(0x7777, ip("192.0.2.50"), 6))));
        for (int ebi : ebis) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(
                    List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi})))));
        }
        if (uli != null) {
            ies.add(new Gtpv2Ie(86, 0, uli));
        }
        if (timeZone != null) {
            ies.add(new Gtpv2Ie(114, 0, timeZone));
        }
        for (byte[] cause : ranNasCauses) {
            ies.add(new Gtpv2Ie(172, 0, cause));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, teid, seq, (byte) 1, ies);
    }

    private static DiameterAnswerEvent cca(String sid, long rc, long requestNumber) {
        return new DiameterAnswerEvent(sid, PgwControl.GX_APPLICATION_ID, PgwControl.GX_CCR_CMD,
                rc, 1L, 2L, "pcrf.epc.lab", "epc.lab",
                Map.of(415, Long.toString(requestNumber)), List.of());
    }

    private static boolean hasBearerEbi(Gtpv2Message msg, int instance, int ebi) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == instance && ie.value().length > 0
                    && (ie.value()[0] & 0x0f) == ebi) {
                return true;
            }
        }
        return false;
    }

    @Test
    void deleteBearerCommandSendsTheSubscribedInformationInTheCcrU() throws Exception {
        Fixture f = fixture();
        createDedicated(f, 6, "voice");
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        GxSession session = registerGx(f, List.of(13L, 25L, 53L));
        gtpSent.clear();

        byte[] uli = {(byte) 0x86, 0x12, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05};
        byte[] timeZone = {0x00, 0x08};
        byte[] ranCause = {0x01, 0x02, 0x03};
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1001,
                List.of(6), uli, timeZone, List.of(ranCause))));

        assertEquals(1, gx.updates.size());
        GxUpdate update = gx.updates.get(0);
        assertEquals(f.imsi(), update.imsi());
        assertEquals(f.chargingId(), update.chargingId());
        assertEquals(1L, update.requestNumber(), "the first CCR-U after INITIAL (0)");
        assertEquals(List.of(13L, 25L, 53L), update.reportedEventTriggers());
        assertArrayEquals(uli, update.userLocationInfo());
        assertArrayEquals(timeZone, update.ueTimeZone());
        assertEquals(1, update.ranNasReleaseCauses().size());
        assertArrayEquals(ranCause, update.ranNasReleaseCauses().get(0));
        assertEquals(List.of("voice"), update.affectedRuleNames());
        assertEquals(1L, session.requestNumber());

        Gtpv2Message delete = gtpSent.get(gtpSent.size() - 1).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, delete.type(),
                "the S5 procedure is sent regardless of the Gx answer");
        assertEquals(1, f.pgw().pendingGxUpdateCount(), "the CCR-U waits for its CCA-U");
    }

    /** §4.5.6 :2640: the ULI / UE time zone are sent only when the PCRF subscribed to them. */
    @Test
    void deleteBearerCommandWithoutSubscriptionOmitsTheAccessNetworkInformation() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        registerGx(f, List.of());

        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1008,
                List.of(6), new byte[] {(byte) 0x86, 1}, new byte[] {0, 8}, List.of(new byte[] {1}))));

        GxUpdate update = gx.updates.get(0);
        assertNull(update.userLocationInfo(), "not subscribed: no ULI");
        assertNull(update.ueTimeZone(), "not subscribed: no UE time zone");
        assertTrue(update.reportedEventTriggers().isEmpty());
        assertEquals(1, update.ranNasReleaseCauses().size(),
                "the RAN/NAS cause belongs to the mandated Charging-Rule-Report");
    }

    /** A CCA-U decision re-authorises the default bearer's QER (APN-AMBR) at the PGW-U. */
    @Test
    void ccaUWithDefaultBearerQosReprogramsTheDefaultQer() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        GxSession session = registerGx(f, List.of());
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1007,
                List.of(6), null, null, List.of())));
        QosProfile qos = new QosProfile(7, 4, true, false,
                20_000_000L, 40_000_000L, 1_000_000_000L, 1_000_000_000L);
        gx.answer = new GxPolicy(2001L, 2L, 1L, List.of(), List.of(), List.of(), qos, null);

        assertTrue(f.pgw().onGxAnswer(cca(session.sessionId(), 2001L, 1L)));

        PfcpSessionModification mod = f.pfcp().cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((first, second) -> second).orElseThrow();
        assertEquals(f.seid(), mod.seid());
        PfcpIe update = mod.ies().stream().filter(ie -> ie.type() == PfcpIe.UPDATE_QER)
                .findFirst().orElseThrow();
        PfcpQer qer = PfcpIes.parseUpdateQer(update);
        assertEquals(SxbRules.QER, qer.qerId());
        assertEquals(new PfcpBitrate(20_000L, 40_000L), qer.mbr(), "APN-AMBR in kbps");
        assertEquals(1, f.pgw().gxQerUpdateCount());
        // The UP's answer completes the pending modification.
        f.pgw().onPfcpModificationResponse(new PfcpMessage(
                PfcpMessageType.SESSION_MODIFICATION_RESPONSE, f.seid(), 70,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
    }

    @Test
    void deleteBearerCommandWithoutGxSessionStillAnswersS5() throws Exception {        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        gtpSent.clear();

        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1002,
                List.of(6), null, null, List.of())));

        assertTrue(gx.updates.isEmpty(), "no Gx session: no invented CCR-U");
        assertEquals(1, f.pgw().gxUpdateCounters().refused());
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST,
                gtpSent.get(gtpSent.size() - 1).message().type(), "S5 answer is never lost");
    }

    @Test
    void deleteBearerCommandWithPcrfDownMarksTheSessionFailedButAnswersS5() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        gx.canSend = false;
        f.pgw().setGxPort(() -> gx);
        GxSession session = registerGx(f, List.of(13L));
        gtpSent.clear();

        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1003,
                List.of(6), null, null, List.of())));

        assertTrue(gx.updates.isEmpty());
        assertEquals(GxSession.State.FAILED, session.state());
        assertEquals(1, f.pgw().gxUpdateCounters().refused());
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST,
                gtpSent.get(gtpSent.size() - 1).message().type());
    }

    @Test
    void ccaUAcceptedReauthorisesTheRemainingPolicy() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        GxSession session = registerGx(f, List.of());
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1004,
                List.of(6), null, null, List.of())));
        gx.answer = new GxPolicy(2001L, 2L, 1L, List.of(25L),
                List.of("new-rule"), List.of(), null, null);

        assertTrue(f.pgw().onGxAnswer(cca(session.sessionId(), 2001L, 1L)));

        assertEquals(List.of("new-rule"), session.installedRules());
        assertEquals(List.of(25L), session.eventTriggers());
        assertEquals(GxSession.State.OPEN, session.state());
        assertEquals(0, f.pgw().pendingGxUpdateCount());
    }

    @Test
    void ccaUFailureIsVisibleAndChangesNoBearer() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        GxSession session = registerGx(f, List.of());
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1005,
                List.of(6), null, null, List.of())));
        gx.answer = new GxPolicy(5001L, 2L, 1L, List.of(), List.of("x"), List.of(), null, null);
        int gtpBefore = gtpSent.size();

        assertTrue(f.pgw().onGxAnswer(cca(session.sessionId(), 5001L, 1L)));

        assertEquals(GxSession.State.FAILED, session.state());
        assertTrue(session.failure().contains("5001"), session.failure());
        assertTrue(session.installedRules().isEmpty(), "a refused CCA changes nothing");
        assertEquals(1, f.pgw().gxUpdateCounters().failed());
        assertEquals(gtpBefore, gtpSent.size(), "no bearer action from a refused decision");
    }

    @Test
    void noCcaUTimesOutVisibly() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        GxSession session = registerGx(f, List.of());
        assertTrue(f.pgw().onDeleteBearerCommand(deleteBearerCommand(f.pgwS5cTeid(), 0x80_1006,
                List.of(6), null, null, List.of())));

        assertTrue(f.pgw().onGxTimeout(new DiameterTimeoutEvent(session.sessionId(),
                PgwControl.GX_APPLICATION_ID, PgwControl.GX_CCR_CMD)));

        assertEquals(1, f.pgw().gxUpdateCounters().timedOut());
        assertEquals(GxSession.State.FAILED, session.state());
        assertEquals(0, f.pgw().pendingGxUpdateCount());
    }

    /** A RAR (or CCA-U) that removes a PCC rule terminates the remaining bearer that owned it. */
    @Test
    void rarRemovingARuleTerminatesTheRemainingBearer() throws Exception {
        Fixture f = fixture();
        createDedicated(f, 6, "voice");
        GxSession session = registerGx(f, List.of());
        gtpSent.clear();

        f.pcef().gxPolicy(session.sessionId(), new GxPolicy(2001L, 0L, 0L, List.of(),
                List.of(), List.of("voice"), null, null));

        assertEquals(1, gtpSent.size());
        Gtpv2Message delete = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, delete.type());
        assertTrue(hasBearerEbi(delete, 1, 6), "the bearer of the removed rule is deleted (§4.5.8)");
    }

    /** TS 29.212 §4.5.7: the PDN connection that goes sends its CCR-T once. */
    @Test
    void pdnDisconnectSendsTheCcrTerminationWhenTheSessionIsGone() throws Exception {
        Fixture f = fixture();
        RecordingGx gx = new RecordingGx();
        f.pgw().setGxPort(() -> gx);
        registerGx(f, List.of());
        PgwControl.DisconnectOutcome o = f.pgw().beginPdnDisconnect(f.imsi(), 5);
        assertTrue(o.sent());
        assertTrue(f.pgw().onPdnDeleteBearerResponse(new Gtpv2Message(
                Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0x9001, o.sequence(), (byte) 1,
                List.of(Gtpv2Ies.causeAccepted()))));
        assertTrue(f.pgw().onPfcpDeletionResponse(new PfcpMessage(
                PfcpMessageType.SESSION_DELETION_RESPONSE, f.seid(), 77,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1))))));

        assertEquals(List.of(f.chargingId()), gx.terminations);
        assertNull(f.pgw().gxSessionByChargingId(f.chargingId()).orElse(null),
                "the Gx session is forgotten after the CCR-T");
    }

    /** TS 29.212 §4.5.9: a RAR Session-Release-Cause starts the IP-CAN session release. */
    @Test
    void rarSessionReleaseStartsThePdnDisconnect() throws Exception {
        Fixture f = fixture();
        GxSession session = registerGx(f, List.of());
        gtpSent.clear();

        f.pcef().gxPolicy(session.sessionId(), new GxPolicy(2001L, 0L, 0L, List.of(),
                List.of(), List.of(), null, 1));

        assertEquals(1, gtpSent.size());
        Gtpv2Message delete = gtpSent.get(0).message();
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, delete.type());
        assertTrue(hasBearerEbi(delete, 0, 5), "whole-PDN Delete Bearer Request with the LBI");
        assertFalse(f.pgw().isBearerDeleting(6));
    }
}
