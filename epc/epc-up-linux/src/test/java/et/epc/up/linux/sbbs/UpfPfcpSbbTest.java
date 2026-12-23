package et.epc.up.linux.sbbs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpFar;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpRule;
import com.microjainslee.ra.pfcp.PfcpUrr;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.PfcpSessionAnswer;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.up.linux.FakeUpdServer;
import et.epc.up.linux.HeapUrrDatastore;
import et.epc.up.linux.LinuxUrrRegistry;
import et.epc.up.linux.LinuxUrrUsage;
import et.epc.up.linux.UpdClient;
import et.epc.up.linux.UpfN4Service;
import et.epc.up.linux.UpfSessionTable;
import et.epc.up.linux.UrrKey;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * N4 session procedures against a real Unix-socket fake daemon: PUT on the wire, cause only after
 * OK, failure causes with unchanged state, deletion, Query-URR from STATS, DDN report to the
 * owning peer, per-SEID ordering.
 */
class UpfPfcpSbbTest {

    private static final InetSocketAddress CP = new InetSocketAddress("192.0.2.20", 8805);

    private final List<OutboundCommand> sent = new CopyOnWriteArrayList<>();
    private final RaCommandPort pfcpPort = sent::add;

    private FakeUpdServer daemon;
    private UpdClient upd;
    private UpfN4Service n4;
    private UpfPfcpSbb.$Concrete sbb;
    private ExecutorService asyncExecutor;

    @BeforeEach
    void setUp() throws Exception {
        daemon = new FakeUpdServer();
        upd = new UpdClient(daemon.socket);
        n4 = newN4(Runnable::run);
        sbb = newSbb();
    }

    @AfterEach
    void tearDown() {
        if (asyncExecutor != null) {
            asyncExecutor.shutdownNow();
        }
        if (n4 != null) {
            n4.close();
        }
        if (daemon != null) {
            daemon.close();
        }
    }

    private UpfN4Service newN4(java.util.concurrent.Executor executor) {
        UpfN4Service service = new UpfN4Service(upd, new UpfSessionTable(),
                new LinuxUrrRegistry(new HeapUrrDatastore()), executor, Duration.ZERO);
        service.attachPfcp(pfcpPort);
        return service;
    }

    /** Swaps the direct-executor service for a real asynchronous one. */
    private void useAsync() {
        n4.close();
        upd = new UpdClient(daemon.socket);
        n4 = newN4(asyncExecutor);
        sbb = newSbb();
    }

    private UpfPfcpSbb.$Concrete newSbb() {
        UpfPfcpSbb.$Concrete out = new UpfPfcpSbb.$Concrete(n4);
        inject(out, "pfcpRa", pfcpPort);
        return out;
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field f = UpfPfcpSbb.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static InetAddress address(String ip) {
        try {
            return InetAddress.getByName(ip);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static PfcpRule rule() {
        return new PfcpRule(9L, "pdr",
                new PfcpFteid(0x1001, address("192.0.2.16"), 0),
                new PfcpFteid(0x2001, address("192.0.2.13"), 0),
                "qer-1", true);
    }

    private static PfcpRule ruleWithUrr(PfcpUrr urr) {
        return new PfcpRule(9L, "pdr",
                new PfcpFteid(0x1001, address("192.0.2.16"), 0),
                new PfcpFteid(0x2001, address("192.0.2.13"), 0),
                "qer-1", true, urr);
    }

    /** Legacy private rule payload (first octet non-zero) still maps onto Create PDR/FAR IEs. */
    private static PfcpMessage establishment(long seid, int seq, PfcpRule rule, InetAddress ue) {
        return new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_REQUEST, seid, seq,
                PfcpCodec.encodeRules(List.of(rule), ue));
    }

    private static PfcpMessage modification(long seid, int seq, List<PfcpIe> ies) {
        return new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_REQUEST, seid, seq,
                PfcpCodec.encodeIes(ies));
    }

    private static PfcpMessage deletion(long seid, int seq) {
        return new PfcpMessage(PfcpMessageType.SESSION_DELETION_REQUEST, seid, seq, new byte[0]);
    }

    private void on(PfcpMessage msg) {
        sbb.onEvent(new PfcpMessageEvent(msg, CP), null);
    }

    private PfcpSessionAnswer lastAnswer() {
        for (int i = sent.size() - 1; i >= 0; i--) {
            if (sent.get(i) instanceof PfcpSessionAnswer answer) {
                return answer;
            }
        }
        throw new AssertionError("no PFCP answer sent");
    }

    @Test
    void establishmentProgramsTheDaemonAndAnswersAcceptedAfterOk() {
        on(establishment(9L, 5, rule(), address("10.64.0.2")));

        assertEquals(9L, sbb.getPfcpSeid());
        assertEquals(1, daemon.puts.size());
        List<String> block = daemon.puts.get(0);
        assertEquals("PUT seid=9", block.get(0));
        assertEquals("END", block.get(block.size() - 1));
        assertTrue(block.stream().anyMatch(l -> l.startsWith("PDR id=1 ")), block.toString());
        assertTrue(block.stream().anyMatch(l -> l.startsWith("FAR id=1 action=forw teid=")), block.toString());
        assertTrue(block.stream().anyMatch(l -> l.startsWith("PDR ") && l.contains("ue=10.64.0.2")));

        assertEquals(1, sent.size());
        PfcpSessionAnswer answer = lastAnswer();
        assertEquals(PfcpMessageType.SESSION_ESTABLISHMENT_REQUEST, answer.request().type());
        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED, answer.cause());
        assertNotNull(n4.sessions().get(9L));
        assertEquals(CP, n4.sessions().peer(9L), "the CP peer is remembered for reports");
    }

    @Test
    void establishmentWithUrrRegistersCounterUnderSeidAndUrrId() {
        // A legacy private rule payload (PfcpCodec.encodeRules) carries no Measurement Period
        // field, so the URR here has no PERIO trigger: TS 29.244 Table 7.5.9.2-1 :9125 makes
        // Measurement Period conditional on periodic reporting. The PERIO rejection is pinned
        // by periodicUrrWithoutAMeasurementPeriodIsRejected below.
        on(establishment(9L, 1, ruleWithUrr(new PfcpUrr(5, PfcpIe.MM_VOLUME,
                PfcpIe.UT_VOLTH, 1000L, 60)), address("10.64.0.2")));

        UrrKey key = new UrrKey(9L, 5);
        assertEquals(1, n4.urr().size());
        assertEquals(1000L, n4.urr().spec(key).orElseThrow().volumeThresholdBytes());
        assertEquals(9L, n4.urr().spec(key).orElseThrow().seid());
    }

    @Test
    void periodicUrrWithoutAMeasurementPeriodIsRejected() {
        // TS 29.244 Table 7.5.9.2-1 :9125: Measurement Period shall be present if periodic
        // reporting is required. The legacy codec drops the field, so the request is malformed.
        on(establishment(9L, 1, ruleWithUrr(new PfcpUrr(5, PfcpIe.MM_VOLUME,
                PfcpIe.UT_PERIO, 1000L, 60, 60)), address("10.64.0.2")));

        assertEquals(73, lastAnswer().cause());
        assertEquals(0, n4.urr().size(), "no URR context for a malformed periodic URR");
        assertTrue(daemon.puts.isEmpty(), "nothing is programmed for a rejected request");
    }

    @Test
    void daemonRuleErrorAnswersCause73AndKeepsStateUnchanged() {
        daemon.putReply = "ERR CONFLICT teid already used";

        on(establishment(9L, 1, ruleWithUrr(new PfcpUrr(5)), address("10.64.0.2")));

        assertEquals(73, lastAnswer().cause());
        assertNull(n4.sessions().get(9L), "state unchanged on daemon error");
        assertEquals(0, n4.urr().size(), "no URR context installed on daemon error");
    }

    @Test
    void unreachableDaemonAnswersCause77AndKeepsStateUnchanged() {
        daemon.close();
        daemon = null;

        on(establishment(9L, 1, rule(), address("10.64.0.2")));

        assertEquals(77, lastAnswer().cause());
        assertNull(n4.sessions().get(9L));
    }

    @Test
    void unencodableRulesAnswerCause73WithoutPut() {
        PfcpPdr orphan = new PfcpPdr((short) 7, 10, PfcpIe.INTERFACE_ACCESS, null, null, null,
                List.of(), List.of());
        PfcpMessage msg = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_REQUEST, 9L, 1,
                PfcpCodec.encodeIes(List.of(PfcpIes.createPdr(orphan))));

        on(msg);

        assertEquals(73, lastAnswer().cause());
        assertTrue(daemon.puts.isEmpty(), "nothing is programmed for an incomplete rule set");
        assertNull(n4.sessions().get(9L));
    }

    @Test
    void retransmittedEstablishmentStaysIdempotent() {
        PfcpMessage msg = establishment(9L, 1, ruleWithUrr(new PfcpUrr(5)), address("10.64.0.2"));

        on(msg);
        on(msg);

        assertEquals(2, daemon.puts.size());
        assertEquals(daemon.puts.get(0), daemon.puts.get(1), "same session content, no duplicate rules");
        assertEquals(1, n4.sessions().size());
        assertEquals(1, n4.urr().size());
        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED, lastAnswer().cause());
    }

    @Test
    void reEstablishmentReplacesTheSessionInsteadOfDuplicatingTunnels() {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        PfcpRule moved = new PfcpRule(9L, "pdr",
                new PfcpFteid(0x1001, address("192.0.2.16"), 0),
                new PfcpFteid(0x3001, address("192.0.2.99"), 0),
                "qer-1", true);
        on(establishment(9L, 2, moved, address("10.64.0.2")));

        assertEquals(1, n4.sessions().size());
        assertEquals(1, sbb.tunnels(9L).size(), "one tunnel for the SEID, not two");
        assertTrue(daemon.puts.get(1).stream().anyMatch(l -> l.contains("addr=192.0.2.99")));
    }

    @Test
    void modificationOfAnUnknownSessionIsContextNotFound() {
        on(modification(9L, 3, PfcpIes.fromRules(
                List.of(ruleWithUrr(new PfcpUrr(5))), address("10.64.0.2"))));

        assertEquals(65, lastAnswer().cause());
        assertEquals(0, n4.urr().size());
        assertTrue(daemon.puts.isEmpty());
    }

    @Test
    void modificationProgramsTheWholeUpdatedSession() {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        PfcpFar movedFar = new PfcpFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(0x4001, address("192.0.2.77"), 0));

        on(modification(9L, 2, List.of(PfcpIes.updateFar(1, PfcpIe.APPLY_FORW,
                movedFar.remote(), PfcpIe.INTERFACE_ACCESS))));

        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED, lastAnswer().cause());
        assertEquals(2, daemon.puts.size());
        assertTrue(daemon.puts.get(1).stream().anyMatch(l -> l.contains("addr=192.0.2.77")));
    }

    @Test
    void modificationDaemonErrorKeepsPreviousState() {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        daemon.putReply = "ERR LIMIT too many sessions";

        on(modification(9L, 2, List.of(PfcpIes.updateFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(0x4001, address("192.0.2.77"), 0), PfcpIe.INTERFACE_ACCESS))));

        assertEquals(73, lastAnswer().cause());
        assertEquals(0x2001, n4.sessions().get(9L).fars().get(1).remote().teid(),
                "the previous FAR is still installed");
    }

    @Test
    void deletionSendsDelAndForgetsTheSession() {
        on(establishment(9L, 1, ruleWithUrr(new PfcpUrr(5)), address("10.64.0.2")));
        sent.clear();

        on(deletion(9L, 2));

        assertEquals(List.of(9L), daemon.deletes);
        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED, lastAnswer().cause());
        assertNull(n4.sessions().get(9L));
        assertEquals(0, n4.urr().size());
    }

    @Test
    void deletionNotKnownByDaemonStillAnswersAccepted() {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        daemon.delReply = "ERR NOTFOUND no session";

        on(deletion(9L, 2));

        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED, lastAnswer().cause());
        assertNull(n4.sessions().get(9L), "the CP's delete is satisfied and the local state dropped");
    }

    @Test
    void deletionOfUnknownSessionIsContextNotFound() {
        on(deletion(9L, 2));

        assertEquals(65, lastAnswer().cause());
        assertTrue(daemon.deletes.isEmpty(), "nothing is sent for an unknown SEID");
    }

    @Test
    void queryUrrAnswersBothVolumesFromStatsWithoutAdvancingBaseline() {
        on(establishment(9L, 1, ruleWithUrr(new PfcpUrr(5)), address("10.64.0.2")));
        UrrKey key = new UrrKey(9L, 5);
        n4.urr().addBytes(key, 150, 50);
        daemon.statsLines.add("URR seid=9 id=5 ul_bytes=400 dl_bytes=100 ul_pkts=4 dl_pkts=2");
        sent.clear();

        byte[] query = PfcpCodec.encodeIes(List.of(new PfcpIe(PfcpIe.QUERY_URR, new byte[] {0, 0, 0, 5})));
        on(new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_REQUEST, 9L, 2, query));

        PfcpSessionAnswer answer = lastAnswer();
        assertEquals(PfcpMessageType.SESSION_MODIFICATION_REQUEST, answer.request().type());
        assertEquals(2, answer.request().sequence());
        List<PfcpUsageReport> reports = PfcpCodec.decodeUsageReports(PfcpCodec.encodeIes(answer.ies()));
        assertEquals(List.of(new PfcpUsageReport(5, PfcpIe.UT_PERIO, 400L, 100L, 0)), reports);
        LinuxUrrUsage usage = n4.urr().readCounter(key).orElseThrow();
        assertEquals(150, usage.deltaUplinkBytes(), "Query-URR is read-only: baseline does not advance");
        assertEquals(50, usage.deltaDownlinkBytes());
    }

    @Test
    void ddnSendsSessionReportToTheOwningPeer() throws Exception {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        n4.start();
        daemon.awaitWatch(1);
        sent.clear();

        daemon.pushDdn(9L, 2);

        FakeUpdServer.await(() -> sent.stream().anyMatch(SendPfcpMessage.class::isInstance), 5000);
        SendPfcpMessage report = (SendPfcpMessage) sent.stream()
                .filter(SendPfcpMessage.class::isInstance).findFirst().orElseThrow();
        assertEquals(CP, report.peer(), "report goes to the peer that established the session");
        assertEquals(PfcpMessageType.SESSION_REPORT_REQUEST, report.message().type());
        assertEquals(9L, report.message().seid());
        List<PfcpIe> ies = report.message().ies();
        assertTrue(ies.stream().anyMatch(ie -> ie.type() == PfcpIe.REPORT_TYPE
                && ie.value()[0] == PfcpIe.REPORT_TYPE_DLDR), "Report Type DLDR");
        PfcpIe dlReport = ies.stream()
                .filter(ie -> ie.type() == PfcpIe.DOWNLINK_DATA_REPORT)
                .findFirst().orElseThrow();
        List<PfcpIe> dlChildren = PfcpIes.children(dlReport);
        assertEquals(1, dlChildren.size());
        assertEquals(PfcpIe.PDR_ID, dlChildren.get(0).type());
        assertArrayEquals(new byte[] {0, 2}, dlChildren.get(0).value(),
                "Downlink Data Report carries the PDR ID IE (§7.5.8.2)");
    }

    @Test
    void errorIndicationSendsAnErrorIndicationReportToTheOwningPeer() throws Exception {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        n4.start();
        daemon.awaitWatch(1);
        sent.clear();

        daemon.pushEi(9L, 0x2001, "192.0.2.13");

        FakeUpdServer.await(() -> sent.stream().anyMatch(SendPfcpMessage.class::isInstance), 5000);
        SendPfcpMessage report = (SendPfcpMessage) sent.stream()
                .filter(SendPfcpMessage.class::isInstance).findFirst().orElseThrow();
        assertEquals(CP, report.peer(), "report goes to the CP that owns the session");
        assertEquals(PfcpMessageType.SESSION_REPORT_REQUEST, report.message().type());
        List<PfcpIe> ies = report.message().ies();
        assertTrue(ies.stream().anyMatch(ie -> ie.type() == PfcpIe.REPORT_TYPE
                && (ie.value()[0] & PfcpIe.REPORT_TYPE_ERIR) != 0), "Report Type ERIR");
        PfcpIe eiReport = ies.stream()
                .filter(ie -> ie.type() == PfcpIe.ERROR_INDICATION_REPORT)
                .findFirst().orElseThrow();
        PfcpFteid remote = PfcpIes.parseFteid(PfcpIes.children(eiReport).get(0));
        assertEquals(0x2001, remote.teid(), "the remote F-TEID the GTP-U error named (§7.5.8.4)");
        assertEquals(address("192.0.2.13"), remote.address());
    }

    @Test
    void usageReportGoesToTheOwningPeer() {
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        sent.clear();

        n4.reportUsage(9L, List.of(new PfcpUsageReport(5, PfcpIe.UT_PERIO, 100L, 40L, 0)));

        SendPfcpMessage report = (SendPfcpMessage) sent.get(0);
        assertEquals(CP, report.peer());
        assertEquals(PfcpMessageType.SESSION_REPORT_REQUEST, report.message().type());
        assertTrue(report.message().ies().stream().anyMatch(ie -> ie.type() == PfcpIe.REPORT_TYPE
                && ie.value()[0] == PfcpIe.REPORT_TYPE_USAR));
    }

    @Test
    void exchangeRunsOffTheEventThread() throws Exception {
        asyncExecutor = Executors.newVirtualThreadPerTaskExecutor();
        useAsync();
        daemon.replyDelayMs = 300;

        long start = System.nanoTime();
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(elapsedMs < 150, "onEvent returned after " + elapsedMs + "ms");
        assertTrue(sent.isEmpty(), "no answer before the daemon replied");
        n4.awaitIdle(5000);
        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED, lastAnswer().cause());
    }

    @Test
    void exchangesOfOneSeidStayOrdered() throws Exception {
        asyncExecutor = Executors.newVirtualThreadPerTaskExecutor();
        useAsync();
        on(establishment(9L, 1, rule(), address("10.64.0.2")));
        n4.awaitIdle(5000);

        on(modification(9L, 2, List.of(PfcpIes.updateFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(0x4001, address("192.0.2.77"), 0), PfcpIe.INTERFACE_ACCESS))));
        on(modification(9L, 3, List.of(PfcpIes.updateFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(0x5001, address("192.0.2.88"), 0), PfcpIe.INTERFACE_ACCESS))));
        n4.awaitIdle(5000);

        assertEquals(0x5001, n4.sessions().get(9L).fars().get(1).remote().teid());
        assertEquals(3, daemon.puts.size());
        assertTrue(daemon.puts.get(1).stream().anyMatch(l -> l.contains("addr=192.0.2.77")));
        assertTrue(daemon.puts.get(2).stream().anyMatch(l -> l.contains("addr=192.0.2.88")));
    }

    @Test
    void sbbWithoutN4ServiceAnswersSystemFailure() {
        UpfPfcpSbb.$Concrete bare = new UpfPfcpSbb.$Concrete();
        inject(bare, "pfcpRa", pfcpPort);

        bare.onEvent(new PfcpMessageEvent(establishment(9L, 1, rule(), address("10.64.0.2")), CP), null);

        assertEquals(77, ((PfcpSessionAnswer) sent.get(0)).cause());
    }

    @Test
    void unknownEventIsIgnored() {
        sbb.onEvent(new com.microjainslee.api.SleeEvent() {}, null);
        assertTrue(sent.isEmpty());
        assertTrue(daemon.puts.isEmpty());
    }
}
