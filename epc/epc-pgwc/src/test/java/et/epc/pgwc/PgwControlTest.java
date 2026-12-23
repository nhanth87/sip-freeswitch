package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.PfcpSessionDeletion;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.pcef.Cdr;
import et.epc.pcef.PcefService;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PgwControlTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    private static final class RecordingPort implements RaCommandPort {
        final List<OutboundCommand> cmds = new ArrayList<>();

        @Override
        public void sendCommand(OutboundCommand command) {
            cmds.add(command);
        }

        List<PfcpSessionEstablishment> establishments() {
            return cmds.stream().filter(PfcpSessionEstablishment.class::isInstance)
                    .map(PfcpSessionEstablishment.class::cast).toList();
        }

        List<PfcpSessionDeletion> deletions() {
            return cmds.stream().filter(PfcpSessionDeletion.class::isInstance)
                    .map(PfcpSessionDeletion.class::cast).toList();
        }
    }

    private static Fteid sgwS5u() throws Exception {
        return new Fteid(0x2222, InetAddress.getByName("192.0.2.50"), 4);
    }

    private static PgwControl newPgw(HeapSessionStore store, RecordingPort pfcp, PcefService pcef, Ipam ipam)
            throws Exception {
        return new PgwControl(EpcClusterConfig.local("epc-pgw-1"), ipam, pcef, store, pfcp,
                InetAddress.getByName("192.0.2.30"),
                new InetSocketAddress("192.0.2.40", 8805),
                InetAddress.getByName("192.0.2.99"), 2_000_000L, 30, 5_000L);
    }

    /** A PFCP Session Establishment Response for {@code cpSeid} with the given Cause. */
    static PfcpMessage establishmentResponse(long cpSeid, int seq, int cause) throws Exception {
        return new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, cpSeid, seq,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(cause),
                        PfcpIes.fSeid(9_000L + cpSeid, InetAddress.getByName("192.0.2.40")))));
    }

    /** A PFCP Session Deletion Response carrying final Usage Reports (type 79, §7.5.7). */
    static PfcpMessage deletionResponse(long cpSeid, int seq, int cause, List<PfcpUsageReport> reports)
            throws Exception {
        List<com.microjainslee.ra.pfcp.PfcpIe> ies = new ArrayList<>(List.of(PfcpIes.cause(cause)));
        for (PfcpUsageReport r : reports) {
            ies.add(PfcpIes.usageReport(PfcpIe.USAGE_REPORT_SDR, r));
        }
        return new PfcpMessage(PfcpMessageType.SESSION_DELETION_RESPONSE, cpSeid, seq,
                PfcpCodec.encodeIes(ies));
    }

    private static PgwControl.EstablishOutcome acceptEstablishment(PgwControl pgw, long seid) throws Exception {
        return pgw.onPfcpEstablishmentResponse(establishmentResponse(seid, 41, 1)).orElseThrow();
    }

    @Test
    void createSessionProgramsPfcpAndCheckpointsPgwOnCause1() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), new Ipam());
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        // Phase 1 sent the request; nothing is checkpointed before the UP accepts.
        assertEquals(1, pfcp.cmds.size());
        assertTrue(pfcp.cmds.get(0) instanceof PfcpSessionEstablishment);
        PfcpSessionEstablishment p = pfcp.establishments().get(0);
        assertEquals(alloc.seid(), p.seid());
        assertEquals(0, store.size(), "no checkpoint before PFCP Cause 1");
        assertEquals(1, pgw.pendingEstablishmentCount());
        // Sxb anchor rules as TS 29.244 IEs (SxbRules) incl. URR 1 on both PDRs.
        var tunnels = com.microjainslee.ra.pfcp.PfcpSessionState.empty().apply(p.ies()).tunnels(p.seid());
        assertEquals(1, tunnels.size());
        assertEquals(alloc.pgwS5u().teid(), tunnels.get(0).local().teid());
        assertEquals(sgwS5u().teid(), tunnels.get(0).remote().teid());
        assertNotNull(tunnels.get(0).urr(), "URR 1 measured on the programmed tunnel");
        assertEquals(1, tunnels.get(0).urr().urrId());
        assertEquals(PfcpIe.MM_VOLUME | PfcpIe.MM_DURATION, tunnels.get(0).urr().measurementMethod());
        assertEquals(PfcpIe.UT_TIMTH | PfcpIe.UT_VOLTH, tunnels.get(0).urr().reportingTriggers());
        assertEquals(2_000_000L, tunnels.get(0).urr().volumeThresholdBytes());
        assertEquals(30, tunnels.get(0).urr().timeThresholdSeconds());

        var outcome = acceptEstablishment(pgw, alloc.seid());
        assertTrue(outcome.accepted());
        CreateSessionResult r = outcome.result();
        assertNotNull(r.ue().ipv4());
        assertNotNull(r.pgwS5c());
        assertNotNull(r.pgwS5u());
        assertEquals(1, r.chargingId().value());
        assertEquals(alloc.seid(), r.pfcpSeid());
        assertEquals(0, pgw.pendingEstablishmentCount());
        assertEquals(1, store.size());
        SessionCheckpoint cp = store.get(SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(IMSI, new et.epc.api.BearerId(5)))).orElseThrow();
        assertEquals("pgw", cp.role());
        assertNotNull(cp.pgwS5u());
        assertEquals(sgwS5u().key(), cp.sgwS5u().key());
        // User-plane F-TEID carries the PGW-U address, control F-TEID the CP address.
        assertEquals(InetAddress.getByName("192.0.2.99"), r.pgwS5u().address(), "S5-U PGW = PGW-U");
        assertEquals(InetAddress.getByName("192.0.2.30"), r.pgwS5c().address(), "S5-C PGW = PGW-C");
    }

    @Test
    void establishmentRejectedReleasesEverything() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, pcef, ipam);
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        assertEquals(1, ipam.size());

        var outcome = pgw.onPfcpEstablishmentResponse(establishmentResponse(alloc.seid(), 42, 73)).orElseThrow();
        assertFalse(outcome.accepted());
        assertEquals(73, outcome.pfcpCause());
        assertEquals(0, store.size());
        assertEquals(0, ipam.size(), "UE address released");
        assertEquals(0, pgw.pendingEstablishmentCount());
        assertEquals(1, pfcp.deletions().size(), "half-built UP session deleted");
        assertEquals(alloc.seid(), pfcp.deletions().get(0).seid());
        assertEquals(1, pcef.cdrs().size(), "charging session closed on release");
    }

    @Test
    void establishmentTimeoutReleasesEverything() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, pcef, ipam);
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());

        var outcome = pgw.onEstablishmentTimeout(alloc.seid()).orElseThrow();
        assertFalse(outcome.accepted());
        assertEquals(-1, outcome.pfcpCause());
        assertEquals(0, store.size());
        assertEquals(0, ipam.size());
        assertEquals(1, pfcp.deletions().size());
        assertTrue(pgw.onEstablishmentTimeout(alloc.seid()).isEmpty(), "timeout completes once");
    }

    @Test
    void duplicateEstablishmentResponseIsIgnored() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), new Ipam());
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        assertTrue(acceptEstablishment(pgw, alloc.seid()).accepted());
        assertTrue(pgw.onPfcpEstablishmentResponse(establishmentResponse(alloc.seid(), 43, 1)).isEmpty());
        assertEquals(1, store.size(), "still exactly one session");
    }

    @Test
    void deleteSessionReleasesIpChargingAndCheckpointOnDeletionResponse() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, pcef, ipam);
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        acceptEstablishment(pgw, alloc.seid());

        pgw.deleteSession(IMSI, 5);
        assertEquals(0, store.size(), "checkpoint gone at delete start");
        assertEquals(1, pgw.pendingDeletionCount(), "final usage still awaited");
        assertEquals(1, ipam.size(), "IP held until the deletion completes");
        assertEquals(0, pcef.cdrs().size());
        assertEquals(1, pfcp.deletions().size());

        assertTrue(pgw.onPfcpDeletionResponse(deletionResponse(alloc.seid(), 44, 1, List.of())));
        assertEquals(0, pgw.pendingDeletionCount());
        assertEquals(0, ipam.size());
        assertEquals(1, pcef.cdrs().size());
    }

    @Test
    void deleteSessionTimeoutFinalisesWithoutFinalUsage() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, pcef, ipam);
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        acceptEstablishment(pgw, alloc.seid());
        pgw.deleteSession(IMSI, 5);

        assertTrue(pgw.onDeletionTimeout(alloc.seid()));
        assertEquals(0, ipam.size());
        assertEquals(1, pcef.cdrs().size());
        assertFalse(pgw.onPfcpDeletionResponse(deletionResponse(alloc.seid(), 45, 1, List.of())),
                "late deletion response ignored after timeout finalised");
    }

    @Test
    void deleteUnknownSessionIsNoop() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), new Ipam());
        pgw.deleteSession(IMSI, 5);
        assertEquals(0, store.size());
        assertEquals(0, pfcp.deletions().size());
    }

    @Test
    void seidMonotonicAcrossSessions() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), new Ipam());
        var a = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var b = pgw.beginCreate(new Imsi("001010000000002"), ApnConfig.internet(), 5, sgwS5u());
        assertTrue(b.seid() > a.seid());
        assertTrue(b.charging().value() > a.charging().value());
        acceptEstablishment(pgw, a.seid());
        assertTrue(acceptEstablishment(pgw, b.seid()).result().chargingId().value() > a.charging().value());
    }

    @Test
    void reportUsageMapsSeidToChargingSessionAndFinalUsageLandsAtDeletion() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        PgwControl pgw = newPgw(store, pfcp, pcef, new Ipam());
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var outcome = acceptEstablishment(pgw, alloc.seid());
        CreateSessionResult r = outcome.result();

        assertTrue(pgw.reportUsage(r.pfcpSeid(), List.of(
                new PfcpUsageReport(1, PfcpIe.UT_VOLTH, 100, 250, 3),
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 40, 60, 2))));

        pgw.deleteSession(IMSI, 5);
        // Final usage arrives inside the Session Deletion Response (§7.5.7).
        assertTrue(pgw.onPfcpDeletionResponse(deletionResponse(r.pfcpSeid(), 46, 1,
                List.of(new PfcpUsageReport(1, PfcpIe.UT_QUHTI, 50, 60, 9)))));
        Cdr cdr = pcef.cdrs().get(0);
        assertEquals(r.chargingId(), cdr.chargingId());
        assertEquals(190, cdr.uplinkOctets());
        assertEquals(370, cdr.downlinkOctets());
    }

    @Test
    void reportUsageUnknownSeidIsIgnored() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        PgwControl pgw = newPgw(store, pfcp, pcef, new Ipam());

        assertFalse(pgw.reportUsage(0xdeadbeefL, List.of(
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 10, 10, 1))));
        assertTrue(pcef.cdrs().isEmpty());
    }

    @Test
    void reportUsageAfterDeleteIsIgnored() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        PgwControl pgw = newPgw(store, pfcp, pcef, new Ipam());
        var alloc = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var r = acceptEstablishment(pgw, alloc.seid()).result();
        pgw.deleteSession(IMSI, 5);
        pgw.onPfcpDeletionResponse(deletionResponse(r.pfcpSeid(), 47, 1, List.of()));

        assertFalse(pgw.reportUsage(r.pfcpSeid(), List.of(
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 10, 10, 1))));
        assertEquals(1, pcef.cdrs().size());
    }

    @Test
    void reattachForSameImsiAndApnReleasesOldSession() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, pcef, ipam);
        var first = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var firstResult = acceptEstablishment(pgw, first.seid()).result();
        assertEquals(1, store.size());

        // UE re-attached: new Create Session for the same IMSI + APN, no Delete first.
        var second = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        assertTrue(second.seid() != first.seid());
        assertEquals(1, pfcp.deletions().size(), "old PFCP session deleted");
        assertEquals(first.seid(), pfcp.deletions().get(0).seid());
        assertEquals(1, pgw.pendingDeletionCount(), "old session awaits final usage");
        assertEquals(0, store.size(), "old checkpoint superseded before the new acceptance");

        var secondResult = acceptEstablishment(pgw, second.seid()).result();
        assertTrue(secondResult.chargingId().value() != firstResult.chargingId().value());
        assertEquals(firstResult.ue().ipv4(), secondResult.ue().ipv4(), "UE keeps its address on re-attach");

        // The old session's final usage lands on the old charging id, then it closes.
        assertTrue(pgw.onPfcpDeletionResponse(deletionResponse(first.seid(), 48, 1,
                List.of(new PfcpUsageReport(1, PfcpIe.UT_QUHTI, 10, 20, 5)))));
        assertEquals(1, store.size(), "new session untouched by the old deletion");
        assertEquals(1, pcef.cdrs().size());
    }

    /**
     * W9 failover: a fresh PGW-C over the same checkpoint store finds both PDN connections by
     * their SEID / S5-C TEID / EBI, charges the right Gx session and deletes only the named one.
     */
    @Test
    void failoverRestoresBothPdnConnectionsFromTheCheckpointStore() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        PcefService pcef = new PcefService();
        Ipam ipam = new Ipam();
        PgwControl first = newPgw(store, pfcp, pcef, ipam);
        var a = first.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var b = first.beginCreate(IMSI, ApnConfig.ims("192.0.2.10"), 6, sgwS5u());
        var ra = acceptEstablishment(first, a.seid()).result();
        var rb = acceptEstablishment(first, b.seid()).result();
        first.registerS5c(ra.pgwS5c().teid(), new PgwControl.S5cPeer(IMSI, "internet", 5, sgwS5c()));
        first.registerS5c(rb.pgwS5c().teid(), new PgwControl.S5cPeer(IMSI, "ims", 6, sgwS5c()));

        // New process, same shared store: every local map (SEID, S5-C peer) starts cold.
        PgwControl restored = newPgw(store, pfcp, pcef, ipam);
        assertEquals(ra.chargingId().value(), restored.chargingId(IMSI, 5));
        assertEquals(rb.chargingId().value(), restored.chargingId(IMSI, 6), "EBI picks the Gx session");
        assertEquals("ims", restored.s5cPeer(rb.pgwS5c().teid()).apn());
        assertEquals(6, restored.s5cPeer(rb.pgwS5c().teid()).ebi());

        // A PGW-U usage report for the ims SEID is charged to the ims session only.
        assertTrue(restored.reportUsage(rb.pfcpSeid(), List.of(
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 10, 20, 1))));

        restored.deleteByS5cTeid(rb.pgwS5c().teid());
        assertTrue(restored.onPfcpDeletionResponse(deletionResponse(rb.pfcpSeid(), 60, 1, List.of())));
        assertEquals(1, pcef.cdrs().size());
        assertEquals(rb.chargingId(), pcef.cdrs().get(0).chargingId());
        assertEquals(1, ipam.size(), "the internet connection keeps its address");
        assertTrue(store.get(SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(IMSI, new et.epc.api.BearerId(5)))).isPresent());
    }

    /** Two PDN connections to the same APN are allowed: [IMSI, EBI] is the identity, not the APN. */
    @Test
    void twoConnectionsToTheSameApnAreAllowed() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), ipam);
        var a = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var b = pgw.beginCreate(IMSI, ApnConfig.internet(), 6, sgwS5u());
        var ra = acceptEstablishment(pgw, a.seid()).result();
        var rb = acceptEstablishment(pgw, b.seid()).result();
        assertEquals(2, store.size());
        assertTrue(!ra.ue().ipv4().equals(rb.ue().ipv4()), "one address per PDN connection");
        assertTrue(ra.chargingId().value() != rb.chargingId().value(), "one Gx session each");
    }

    private static Fteid sgwS5c() throws Exception {
        return new Fteid(0x1111, InetAddress.getByName("192.0.2.50"), 6);
    }

    /**
     * W9: two PDN connections of one UE (internet EBI 5, ims EBI 6) live side by side, each with
     * its own SEID, TEIDs, charging id and address; deleting one leaves the other intact and the
     * last deletion releases the pool (TS 29.274 §7.2.1, TS 23.401 §5.10.2/§5.10.3).
     */
    @Test
    void twoPdnConnectionsOfOneImsiLiveSideBySide() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), ipam);
        var internet = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var ims = pgw.beginCreate(IMSI, ApnConfig.ims("192.0.2.10"), 6, sgwS5u());
        assertEquals(2, ipam.size());
        assertTrue(internet.seid() != ims.seid());
        assertTrue(internet.pgwS5c().teid() != ims.pgwS5c().teid());
        assertTrue(internet.pgwS5u().teid() != ims.pgwS5u().teid());
        assertTrue(internet.charging().value() != ims.charging().value());

        var ri = acceptEstablishment(pgw, internet.seid()).result();
        var rm = acceptEstablishment(pgw, ims.seid()).result();
        assertTrue(!ri.ue().ipv4().equals(rm.ue().ipv4()), "one address per PDN connection");
        assertEquals(2, store.size());

        pgw.deleteSession(IMSI, 5);
        assertEquals(1, store.size(), "the ims connection stays");
        assertTrue(store.get(SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(IMSI, new et.epc.api.BearerId(6)))).isPresent());
        assertTrue(pgw.onPfcpDeletionResponse(deletionResponse(internet.seid(), 50, 1, List.of())));
        assertEquals(1, ipam.size(), "the ims address is kept");

        pgw.deleteSession(IMSI, 6);
        assertTrue(pgw.onPfcpDeletionResponse(deletionResponse(ims.seid(), 51, 1, List.of())));
        assertEquals(0, ipam.size(), "last PDN connection released");
    }

    /** §7.2.1: the collision identity at the PGW is [IMSI, EBI] (+ interface type): only that PDN dies. */
    @Test
    void recreateOfOnePdnConnectionLeavesTheOther() throws Exception {
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        Ipam ipam = new Ipam();
        PgwControl pgw = newPgw(store, pfcp, new PcefService(), ipam);
        var first = pgw.beginCreate(IMSI, ApnConfig.internet(), 5, sgwS5u());
        var other = pgw.beginCreate(IMSI, ApnConfig.ims("192.0.2.10"), 6, sgwS5u());
        acceptEstablishment(pgw, first.seid());
        acceptEstablishment(pgw, other.seid());
        assertEquals(2, store.size());

        var second = pgw.beginCreate(IMSI, ApnConfig.ims("192.0.2.10"), 6, sgwS5u());
        assertEquals(1, store.size(), "only the EBI 6 context was superseded");
        assertTrue(store.get(SessionCheckpoint.pgwId(
                new et.epc.api.SessionKeys(IMSI, new et.epc.api.BearerId(5)))).isPresent());
        assertTrue(second.pgwS5c().teid() != other.pgwS5c().teid(),
                "a new S5/S8-C F-TEID for the new PDN connection (§7.2.1)");
        acceptEstablishment(pgw, second.seid());
        assertEquals(2, store.size());
    }
}
