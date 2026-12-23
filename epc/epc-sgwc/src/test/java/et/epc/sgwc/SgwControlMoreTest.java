package et.epc.sgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.command.PfcpSessionModification;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

class SgwControlMoreTest {

    private static Fteid enb(int teid) throws Exception {
        return new Fteid(teid, InetAddress.getByName("192.0.2.50"), 0);
    }

    private static SgwControlTest.Fixture established(Imsi imsi) throws Exception {
        SgwControlTest.Fixture f = SgwControlTest.fixture();
        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.internet(), SgwControlTest.s11Context(4), null, 0).isEmpty());
        SgwControl.CreateOutcome o = SgwControlTest.acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertTrue(o.accepted());
        return f;
    }

    @Test
    void twoImsisGetDistinctUeIps() throws Exception {
        SgwControlTest.Fixture f = SgwControlTest.fixture();
        assertTrue(f.sgw.beginCreateSession(new Imsi("001010000000001"), ApnConfig.internet(),
                SgwControlTest.s11Context(4), null, 0).isEmpty());
        assertTrue(f.sgw.beginCreateSession(new Imsi("001010000000002"), ApnConfig.internet(),
                SgwControlTest.s11Context(5), null, 0).isEmpty());
        SgwControlTest.acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertEquals(2, f.outcomes.stream().filter(SgwControl.CreateOutcome.class::isInstance).count());
        List<SgwCreateSessionResult> results = f.outcomes.stream()
                .filter(SgwControl.CreateOutcome.class::isInstance)
                .map(SgwControl.CreateOutcome.class::cast)
                .map(SgwControl.CreateOutcome::result).toList();
        assertNotNull(results.get(0).ue().ipv4());
        assertNotNull(results.get(1).ue().ipv4());
        assertTrue(!results.get(0).ue().ipv4().getHostAddress().equals(results.get(1).ue().ipv4().getHostAddress()));
        assertEquals(4, f.store.size(), "one sgw + one pgw checkpoint per session");
    }

    @Test
    void modifyBearerWaitsForSxaModificationResponse() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = established(imsi);
        var created = ((SgwControl.CreateOutcome) f.outcomes.stream()
                .filter(SgwControl.CreateOutcome.class::isInstance).findFirst().orElse(null));
        // established() cleared outcomes; rebuild the created result from the store path instead.
        int s11cTeid = s11TeidOf(f);
        assertTrue(s11cTeid != 0);
        f.outcomes.clear();
        f.sgw.setEndMarkerSupport(() -> true);

        f.sgw.beginModifyAccessByTeid(s11cTeid, enb(0x3333), SgwControlTest.s11Context(8));
        assertEquals(0, f.outcomes.size(), "no outcome before the PFCP response");
        PfcpSessionModification mod = f.pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        assertTrue(PfcpIes.parsePfcpSmReqFlags(
                PfcpIes.find(mod.ies(), PfcpIe.PFCPSM_REQ_FLAGS)).sendEndMarker());

        var accepted = f.sgw.onPfcpModificationResponse(new PfcpMessage(
                PfcpMessageType.SESSION_MODIFICATION_RESPONSE, mod.seid(), 61,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1))))).orElseThrow();
        assertTrue(accepted.accepted());
        assertEquals(s11cTeid, accepted.s11cTeid());
        assertNotNull(accepted.sgwS1u());
        assertEquals(1, f.outcomes.size(), "listener notified once");
        assertTrue(created == null || created.accepted());
    }

    @Test
    void modifyBearerDoesNotRequestEndMarkerWithoutPeerEmput() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);

        f.sgw.beginModifyAccessByTeid(s11cTeid, enb(0x4444), SgwControlTest.s11Context(9));

        PfcpSessionModification mod = f.pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        assertTrue(PfcpIes.find(mod.ies(), PfcpIe.PFCPSM_REQ_FLAGS) == null);
    }

    @Test
    void modifyBearerRejectedByPfcpAnswersCause72() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);
        f.outcomes.clear();
        f.sgw.beginModifyAccessByTeid(s11cTeid, enb(0x3333), SgwControlTest.s11Context(8));
        long seid = f.store.findByS11cTeid(s11cTeid).orElseThrow().pfcpSeid();

        var rejected = f.sgw.onPfcpModificationResponse(new PfcpMessage(
                PfcpMessageType.SESSION_MODIFICATION_RESPONSE, seid, 62,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(73))))).orElseThrow();
        assertFalse(rejected.accepted());
        assertEquals(GtpcShapes.CAUSE_SYSTEM_FAILURE, rejected.cause());
        assertEquals(1, f.outcomes.size());
    }

    @Test
    void modifyBearerTimeoutAnswersCause72() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);
        f.outcomes.clear();
        f.sgw.beginModifyAccessByTeid(s11cTeid, enb(0x3333), SgwControlTest.s11Context(8));
        long seid = f.store.findByS11cTeid(s11cTeid).orElseThrow().pfcpSeid();

        var timedOut = f.sgw.onModifyTimeout(seid).orElseThrow();
        assertFalse(timedOut.accepted());
        assertEquals(GtpcShapes.CAUSE_SYSTEM_FAILURE, timedOut.cause());
        assertTrue(f.sgw.onModifyTimeout(seid).isEmpty(), "timeout completes once");
    }

    @Test
    void secondModifyWhileOneInFlightThrows() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);
        f.sgw.beginModifyAccessByTeid(s11cTeid, enb(0x3333), SgwControlTest.s11Context(8));
        assertThrows(IllegalStateException.class,
                () -> f.sgw.beginModifyAccessByTeid(s11cTeid, enb(0x4444), SgwControlTest.s11Context(9)));
    }

    @Test
    void modifyAccessByTeidUnknownThrows() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        assertThrows(java.util.NoSuchElementException.class,
                () -> f.sgw.beginModifyAccessByTeid(0xdead, enb(0x1111), SgwControlTest.s11Context(8)));
    }

    @Test
    void releaseAccessUnknownTeidThrows() throws Exception {
        SgwControlTest.Fixture f = SgwControlTest.fixture();
        assertThrows(java.util.NoSuchElementException.class,
                () -> f.sgw.beginReleaseAccess(0xdead, ctx(8, 5, null)));
    }

    /** TS 23.401 §5.3.5 steps 2-3: the Release Access Bearers outcome waits for the Sxa modification. */
    @Test
    void releaseAccessCompletesOnlyAfterTheSxaModificationIsAccepted() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);
        f.outcomes.clear();
        f.sgw.beginReleaseAccess(s11cTeid, ctx(8, 5, null));
        assertEquals(0, f.outcomes.size(), "no outcome before the PFCP modification response");
        long seid = f.store.findByS11cTeid(s11cTeid).orElseThrow().pfcpSeid();

        f.sgw.onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                seid, 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        assertEquals(1, f.outcomes.size(), "one release-access outcome after the acceptance");
        assertTrue(((SgwControl.ReleaseAccessOutcome) f.outcomes.get(0)).accepted());
    }

    /** A rejected or timed-out Sxa modification must never be reported as a Release Access success. */
    @Test
    void rejectedReleaseAccessIsNotReportedAsSuccess() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);
        f.outcomes.clear();
        f.sgw.beginReleaseAccess(s11cTeid, ctx(8, 5, null));
        long seid = f.store.findByS11cTeid(s11cTeid).orElseThrow().pfcpSeid();

        assertTrue(f.sgw.onPfcpModificationResponse(new PfcpMessage(
                PfcpMessageType.SESSION_MODIFICATION_RESPONSE, seid, 62,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(73))))).isEmpty(),
                "release-access response is not a ModifyOutcome");
        assertEquals(1, f.outcomes.size(), "one release-access outcome");
        SgwControl.ReleaseAccessOutcome ro = (SgwControl.ReleaseAccessOutcome) f.outcomes.get(0);
        assertFalse(ro.accepted(), "a rejected modification is never success");
        assertEquals(GtpcShapes.CAUSE_SYSTEM_FAILURE, ro.cause());
    }

    @Test
    void sameImsiSameApnReusesUeIp() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = established(imsi);
        String firstIp = f.store.get(et.epc.api.cluster.SessionCheckpoint.sgwId(
                new et.epc.api.SessionKeys(imsi, new et.epc.api.BearerId(5))))
                .orElseThrow().ueIpv4();

        // Re-attach without Delete: a fresh create supersedes the old SGW session.
        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.internet(), SgwControlTest.s11Context(6), null, 0).isEmpty());
        SgwControl.CreateOutcome o = SgwControlTest.acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertTrue(o.accepted());
        assertEquals(firstIp, o.result().ue().ipv4().getHostAddress());
    }

    @Test
    void dldrReportSendsOneDdnWithEbiUntilTheMmeAcks() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        int s11cTeid = s11TeidOf(f);
        long sxaSeid = f.store.findByS11cTeid(s11cTeid).orElseThrow().pfcpSeid();
        InetSocketAddress sgwu = new InetSocketAddress("192.0.2.40", 8805);
        PfcpMessage dldr = PfcpMessage.sessionReportRequest(sxaSeid, 70,
                List.of(PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR)));

        SgwControl.DownlinkNotification ddn = f.sgw.onSessionReport(dldr, sgwu).orElseThrow();
        assertEquals(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION, ddn.message().type());
        assertEquals(5, ddn.message().first(Gtpv2Ie.EBI).value()[0] & 0xff, "EBI of the bearer");
        assertEquals(0x60, ddn.message().first(GtpcShapes.ARP).value()[0] & 0xff,
                "ARP of the bearer (TS 29.274 Table 7.2.11.1-1): the authorised ARP (PL=8), not the request");
        assertEquals(0xA001, ddn.message().teid(), "DDN goes to the MME's S11 TEID");
        assertEquals(ip("192.0.2.9"), ddn.mme().getAddress());
        assertEquals(1, f.sgw.pendingDdnCount());
        assertTrue(f.pfcp.cmds.stream().anyMatch(SendPfcpMessage.class::isInstance),
                "PFCP Session Report Response sent");

        // A second report while the DDN is unacknowledged does not notify twice.
        assertTrue(f.sgw.onSessionReport(dldr, sgwu).isEmpty());
        assertEquals(1, f.sgw.pendingDdnCount());

        Gtpv2Message ack = new Gtpv2Message(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE,
                0xA001, ddn.message().sequence(), (byte) 1, List.of(Gtpv2Ies.causeAccepted()));
        assertTrue(f.sgw.onDdnAck(ack));
        assertEquals(0, f.sgw.pendingDdnCount());
        assertFalse(f.sgw.onDdnAck(ack), "the Ack completes once");

        // After the Ack a new downlink report notifies again.
        assertTrue(f.sgw.onSessionReport(dldr, sgwu).isPresent());
    }

    /** TS 29.244 §5.10 / TS 29.274 Table 7.2.11.1-1: an Error Indication Report becomes a DDN with Cause 6. */
    @Test
    void errorIndicationReportSendsDdnWithCauseSix() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        et.epc.api.cluster.SessionCheckpoint cp = f.store.findByS11cTeid(s11TeidOf(f)).orElseThrow();
        InetSocketAddress sgwu = new InetSocketAddress("192.0.2.40", 8805);
        com.microjainslee.ra.pfcp.PfcpFteid remote = new com.microjainslee.ra.pfcp.PfcpFteid(
                cp.pgwS5u().teid(), cp.pgwS5u().address(), cp.pgwS5u().interfaceType());
        PfcpMessage erir = PfcpMessage.sessionReportRequest(cp.pfcpSeid(), 71, List.of(
                PfcpIes.reportType(PfcpIe.REPORT_TYPE_ERIR),
                PfcpIes.errorIndicationReport(List.of(remote))));

        SgwControl.DownlinkNotification ddn = f.sgw.onSessionReport(erir, sgwu).orElseThrow();

        assertEquals(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION, ddn.message().type());
        assertEquals(GtpcShapes.CAUSE_ERROR_INDICATION,
                ddn.message().first(Gtpv2Ie.CAUSE).value()[0] & 0xff,
                "Cause 6: Error Indication received from RNC/eNodeB/S4-SGSN/MME");
        assertEquals(cp.ebi(), ddn.message().first(Gtpv2Ie.EBI).value()[0] & 0xff,
                "EBI of the bearer context the Error Indication belongs to");
        assertEquals(0xA001, ddn.message().teid());
    }

    /** TS 29.244 Table 8.2.1-1 NOTE 1: causes 1 to 63 are acceptances. */
    @Test
    void unknownAcceptanceCauseIsAccepted() {
        assertTrue(et.epc.pgwc.PgwControl.pfcpAccepted(1));
        assertTrue(et.epc.pgwc.PgwControl.pfcpAccepted(2));
        assertTrue(et.epc.pgwc.PgwControl.pfcpAccepted(63));
        assertFalse(et.epc.pgwc.PgwControl.pfcpAccepted(64));
        assertFalse(et.epc.pgwc.PgwControl.pfcpAccepted(0));
        assertFalse(et.epc.pgwc.PgwControl.pfcpAccepted(-1));
    }

    /** TS 29.274 §7.6: a DDN nobody acknowledges must not silence paging for the UE for good. */
    @Test
    void unansweredDdnIsForgottenSoTheNextDownlinkPacketPagesAgain() throws Exception {
        SgwControlTest.Fixture f = established(new Imsi("001010000000001"));
        long sxaSeid = f.store.findByS11cTeid(s11TeidOf(f)).orElseThrow().pfcpSeid();
        InetSocketAddress sgwu = new InetSocketAddress("192.0.2.40", 8805);
        PfcpMessage dldr = PfcpMessage.sessionReportRequest(sxaSeid, 70,
                List.of(PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR)));
        SgwControl.DownlinkNotification ddn = f.sgw.onSessionReport(dldr, sgwu).orElseThrow();
        assertTrue(f.sgw.onS5cTimeout(ddn.message().sequence()).isEmpty());
        assertEquals(0, f.sgw.pendingDdnCount());
        assertTrue(f.sgw.onSessionReport(dldr, sgwu).isPresent());
    }

    @Test
    void duplicateCreateWhileInFlightIsAnsweredOnce() throws Exception {
        SgwControlTest.Fixture f = SgwControlTest.fixture();
        Imsi imsi = new Imsi("001010000000001");
        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.internet(), SgwControlTest.s11Context(4), null, 0).isEmpty());
        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.internet(), SgwControlTest.s11Context(4), null, 0).isEmpty(),
                "S11 retransmission dropped");
        SgwControl.CreateOutcome o = SgwControlTest.acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertTrue(o.accepted());
        assertEquals(1, f.outcomes.size(), "one S11 answer for the duplicated request");
        assertEquals(2, f.pfcp.establishments().size(), "one Sxb + one Sxa establishment");
    }

    private static InetAddress ip(String host) throws Exception {
        return InetAddress.getByName(host);
    }

    private static SgwControl.S11Context ctx(int seq, int ebi, byte[] qos) throws Exception {
        return new SgwControl.S11Context(new InetSocketAddress("192.0.2.9", 2123), seq, (byte) 1,
                new Fteid(0xA001, ip("192.0.2.9"), GtpcShapes.IF_S11_MME), ebi, qos, List.of());
    }

    /** Bearer QoS (TS 29.274 §8.15): first octet = ARP (PCI/PL/PVI + priority), then QCI. */
    private static byte[] qos(int arp) {
        byte[] v = new byte[22];
        v[0] = (byte) arp;
        v[1] = 9;
        return v;
    }

    /** One UE with two PDN connections: EBI 5 internet (ARP 0x64), EBI 6 ims (ARP 0x44). */
    private static SgwControlTest.Fixture establishTwo(Imsi imsi) throws Exception {
        SgwControlTest.Fixture f = SgwControlTest.fixture();
        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.internet(), ctx(4, 5, qos(0x64)),
                null, 0).isEmpty());
        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.ims("192.0.2.10"), ctx(5, 6, qos(0x44)),
                null, 0).isEmpty());
        SgwControlTest.acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        return f;
    }

    private static et.epc.api.cluster.SessionCheckpoint checkpoint(
            SgwControlTest.Fixture f, Imsi imsi, int ebi) {
        return f.store.get(et.epc.api.cluster.SessionCheckpoint.sgwId(
                new et.epc.api.SessionKeys(imsi, new et.epc.api.BearerId(ebi)))).orElseThrow();
    }

    /**
     * W9: internet (EBI 5) and ims (EBI 6) of one UE: one S11 tunnel, two of everything else
     * (TS 29.274 §7.2.1, §5.5.2; TS 23.401 §5.10.2).
     */
    @Test
    void twoPdnConnectionsShareOneS11TunnelAndKeepTheirOwnState() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = establishTwo(imsi);
        var cp5 = checkpoint(f, imsi, 5);
        var cp6 = checkpoint(f, imsi, 6);

        assertEquals(cp5.s11cTeid(), cp6.s11cTeid(), "one S11-C TEID per UE (§5.5.2, §7.2.21)");
        assertTrue(cp5.pfcpSeid() != cp6.pfcpSeid());
        assertTrue(cp5.sgwS1u() != null && cp5.sgwS1u().teid() != cp6.sgwS1u().teid());
        assertTrue(!cp5.ueIpv4().equals(cp6.ueIpv4()), "one address per PDN connection");
        assertEquals("internet", cp5.apn());
        assertEquals("ims", cp6.apn());
        assertEquals(2, f.store.findAllByS11cTeid(cp5.s11cTeid()).size());
        assertEquals(4, f.store.size(), "two SGW + two PGW rows");

        // S1 release: every PDN connection of the UE on that S11 tunnel gets its FAR buffered, and
        // the Release Access outcome waits for both Sxa modifications (TS 23.401 §5.3.5 steps 2-3).
        f.pfcp.cmds.clear();
        f.outcomes.clear();
        f.sgw.beginReleaseAccess(cp5.s11cTeid(), ctx(8, 5, null));
        List<PfcpSessionModification> relMods = f.pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(2, relMods.size());
        assertEquals(0, f.outcomes.size(), "no release-access outcome before both modifications answer");
        for (PfcpSessionModification mod : relMods) {
            f.sgw.onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                    mod.seid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        }
        assertEquals(1, f.outcomes.size(), "one release-access outcome after both accept");
        assertTrue(((SgwControl.ReleaseAccessOutcome) f.outcomes.get(0)).accepted());

        // DDN per bearer: the EBI and ARP of the bearer that has data (§7.2.11).
        InetSocketAddress sgwu = new InetSocketAddress("192.0.2.40", 8805);
        SgwControl.DownlinkNotification d5 = f.sgw.onSessionReport(
                PfcpMessage.sessionReportRequest(cp5.pfcpSeid(), 70,
                        List.of(PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR))), sgwu).orElseThrow();
        SgwControl.DownlinkNotification d6 = f.sgw.onSessionReport(
                PfcpMessage.sessionReportRequest(cp6.pfcpSeid(), 71,
                        List.of(PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR))), sgwu).orElseThrow();
        assertEquals(5, d5.message().first(Gtpv2Ie.EBI).value()[0] & 0xff);
        assertEquals(0x60, d5.message().first(GtpcShapes.ARP).value()[0] & 0xff, "internet authorised ARP PL=8");
        assertEquals(6, d6.message().first(Gtpv2Ie.EBI).value()[0] & 0xff);
        assertEquals(0x05, d6.message().first(GtpcShapes.ARP).value()[0] & 0xff, "ims authorised ARP PL=1");
        assertTrue(f.sgw.onDdnAck(new Gtpv2Message(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE,
                0xA001, d5.message().sequence(), (byte) 1, List.of(Gtpv2Ies.causeAccepted()))));
        assertTrue(f.sgw.onDdnAck(new Gtpv2Message(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE,
                0xA001, d6.message().sequence(), (byte) 1, List.of(Gtpv2Ies.causeAccepted()))));

        // Service request: Modify Bearer names one bearer; only that Sxa session is modified.
        f.pfcp.cmds.clear();
        f.sgw.beginModifyAccessByTeid(cp5.s11cTeid(), enb(0x3333), ctx(8, 6, null));
        List<PfcpSessionModification> mods = f.pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(1, mods.size(), "only the bearer the request names");
        assertEquals(cp6.pfcpSeid(), mods.get(0).seid());
        f.sgw.onPfcpModificationResponse(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                cp6.pfcpSeid(), 61, PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));

        // Delete one: the other stays.
        SgwControl.DeleteOutcome deleted5 =
                f.sgw.beginDeleteSession(cp5.s11cTeid(), ctx(9, 5, null)).orElseThrow();
        assertEquals(GtpcShapes.CAUSE_ACCEPTED, deleted5.cause());
        assertTrue(f.store.findAllByS11cTeid(cp5.s11cTeid()).size() == 1);
        assertTrue(f.store.get(cp6.sessionId()).isPresent(), "ims connection untouched");

        // Delete the last one.
        SgwControl.DeleteOutcome deleted6 =
                f.sgw.beginDeleteSession(cp6.s11cTeid(), ctx(10, 6, null)).orElseThrow();
        assertEquals(GtpcShapes.CAUSE_ACCEPTED, deleted6.cause());
        assertTrue(f.store.findAllByS11cTeid(cp6.s11cTeid()).isEmpty());
    }

    /**
     * W9 failover: a fresh node over the same checkpoint store rebuilds both PDN connections,
     * and the DDN ARP/EBI come from the checkpoint, not from node-local maps.
     */
    @Test
    void failoverRestoresBothPdnConnections() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = establishTwo(imsi);
        var cp5 = checkpoint(f, imsi, 5);
        var cp6 = checkpoint(f, imsi, 6);

        SgwControl restored = new SgwControl(
                et.epc.api.cluster.EpcClusterConfig.local("epc-2"), f.store, f.pgw, f.pfcp,
                ip("192.0.2.30"), ip("192.0.2.30"), new InetSocketAddress("192.0.2.40", 8805));

        assertEquals(2, f.store.findAllByS11cTeid(cp5.s11cTeid()).size());
        assertEquals(0xA001, restored.mmeS11(cp5.s11cTeid()).teid(), "MME peer rebuilt from the checkpoint");

        InetSocketAddress sgwu = new InetSocketAddress("192.0.2.40", 8805);
        for (var cp : List.of(cp5, cp6)) {
            SgwControl.DownlinkNotification ddn = restored.onSessionReport(
                    PfcpMessage.sessionReportRequest(cp.pfcpSeid(), 72,
                            List.of(PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR))), sgwu).orElseThrow();
            assertEquals(cp.ebi(), ddn.message().first(Gtpv2Ie.EBI).value()[0] & 0xff);
            assertEquals(cp.arp(), ddn.message().first(GtpcShapes.ARP).value()[0] & 0xff);
        }

        f.pfcp.cmds.clear();
        restored.beginReleaseAccess(cp5.s11cTeid(), ctx(12, 5, null));
        List<PfcpSessionModification> relMods = f.pfcp.cmds.stream()
                .filter(PfcpSessionModification.class::isInstance)
                .map(PfcpSessionModification.class::cast).toList();
        assertEquals(2, relMods.size());
        for (PfcpSessionModification mod : relMods) {
            restored.onPfcpModificationResponse(new PfcpMessage(
                    PfcpMessageType.SESSION_MODIFICATION_RESPONSE, mod.seid(), 61,
                    PfcpCodec.encodeIes(List.of(PfcpIes.cause(1)))));
        }

        f.pfcp.cmds.clear();
        restored.beginModifyAccessByTeid(cp5.s11cTeid(), enb(0x4444), ctx(11, 5, null));
        assertTrue(f.pfcp.cmds.stream().anyMatch(PfcpSessionModification.class::isInstance),
                "modify after failover finds the restored session");
        assertTrue(restored.beginDeleteSession(cp5.s11cTeid(), ctx(12, 5, null)).isPresent(),
                "in-process delete answered without the old node's local cache");
    }

    /** Table 7.2.9.1-1: without LBI a UE with several PDN connections cannot be resolved (103). */
    @Test
    void deleteWithoutLbiForTwoPdnConnectionsIsConditionalIeMissing() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = establishTwo(imsi);
        SgwControl.DeleteOutcome o = f.sgw.beginDeleteSession(
                checkpoint(f, imsi, 5).s11cTeid(), ctx(9, -1, null)).orElseThrow();
        assertEquals(GtpcShapes.CAUSE_CONDITIONAL_IE_MISSING, o.cause());
        assertEquals(2, f.store.findAllByS11cTeid(checkpoint(f, imsi, 5).s11cTeid()).size());
    }

    /** With one PDN connection the LBI can be derived (handover/TAU/RAU case). */
    @Test
    void deleteWithoutLbiForOnePdnConnectionIsAccepted() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = established(imsi);
        int teid = s11TeidOf(f);
        SgwControl.DeleteOutcome o = f.sgw.beginDeleteSession(teid, ctx(9, -1, null)).orElseThrow();
        assertEquals(GtpcShapes.CAUSE_ACCEPTED, o.cause());
    }

    /** §7.2.1 at the SGW: a new Create colliding on [IMSI, EBI] replaces only that PDN connection. */
    @Test
    void collisionReplacesOnlyTheSamePdnConnection() throws Exception {
        Imsi imsi = new Imsi("001010000000001");
        SgwControlTest.Fixture f = establishTwo(imsi);
        var cp6 = checkpoint(f, imsi, 6);

        assertTrue(f.sgw.beginCreateSession(imsi, ApnConfig.internet(), ctx(7, 5, qos(0x64)),
                null, checkpoint(f, imsi, 5).s11cTeid()).isEmpty());
        assertTrue(checkpoint(f, imsi, 6).sessionId().equals(cp6.sessionId()),
                "EBI 6 is not the collision tuple [IMSI, EBI 5]");
        SgwControlTest.acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertEquals(2, f.store.findAllByS11cTeid(cp6.s11cTeid()).size());
    }

    private static int s11TeidOf(SgwControlTest.Fixture f) {
        return f.outcomes.stream()
                .filter(SgwControl.CreateOutcome.class::isInstance)
                .map(SgwControl.CreateOutcome.class::cast)
                .map(SgwControl.CreateOutcome::result)
                .map(r -> r.sgwS11c().teid())
                .findFirst()
                .orElseGet(() -> f.store.findByS11cTeid(0).map(cp -> cp.s11cTeid()).orElse(0));
    }
}
