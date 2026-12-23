package et.epc.up.linux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpSessionState;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Start sequence (PING, FLUSH, replay), link truth and reconnect replay of the N4 service. */
class UpfN4ServiceTest {

    private static final InetSocketAddress CP = new InetSocketAddress("192.0.2.20", 8805);

    private FakeUpdServer daemon;
    private UpdClient upd;
    private UpfSessionTable sessions;
    private LinuxUrrRegistry urr;
    private UpfN4Service n4;

    @BeforeEach
    void setUp() throws Exception {
        daemon = new FakeUpdServer();
        upd = new UpdClient(daemon.socket);
        sessions = new UpfSessionTable();
        urr = new LinuxUrrRegistry(new HeapUrrDatastore());
        n4 = new UpfN4Service(upd, sessions, urr, Runnable::run, Duration.ZERO);
    }

    @AfterEach
    void tearDown() {
        if (n4 != null) {
            n4.close();
        }
        if (daemon != null) {
            daemon.close();
        }
    }

    private static PfcpSessionState state() {
        try {
            PfcpPdr pdr = new PfcpPdr((short) 1, 100, PfcpIe.INTERFACE_ACCESS,
                    new PfcpFteid(0x1001, InetAddress.getByName("192.0.2.16"), 0),
                    InetAddress.getByName("10.64.0.2"), 1, List.of(), List.of());
            return PfcpSessionState.empty().apply(List.of(
                    PfcpIes.createPdr(pdr),
                    PfcpIes.createFar(new com.microjainslee.ra.pfcp.PfcpFar(1,
                            PfcpIe.APPLY_FORW, new PfcpFteid(0x2001, InetAddress.getByName("192.0.2.13"), 0)))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void startPingsThenFlushesThenReplaysHeldSessions() {
        sessions.put(9L, state(), CP);
        sessions.put(10L, state(), CP);

        n4.start();

        assertTrue(n4.linkUp());
        assertTrue(n4.linkEvidence().startsWith("PING OK version=1"));
        assertEquals(1, daemon.flushes.get(), "stale daemon sessions are flushed at JVM start");
        assertEquals(2, daemon.puts.size(), "held sessions are replayed");
        int ping = daemon.commands.indexOf("PING");
        int flush = daemon.commands.indexOf("FLUSH");
        int put = daemon.commands.indexOf("PUT seid=9");
        assertTrue(ping >= 0 && ping < flush, "PING before FLUSH: " + daemon.commands);
        assertTrue(flush < put, "FLUSH before replay: " + daemon.commands);
    }

    @Test
    void startWithoutDaemonLeavesLinkDownAndDoesNotFlush() throws Exception {
        daemon.close();
        daemon = null;

        n4.start();

        assertFalse(n4.linkUp());
        assertTrue(n4.linkEvidence().contains("PING failed"), n4.linkEvidence());
    }

    @Test
    void pingNowFlipsLinkTruth() throws Exception {
        n4.start();
        assertTrue(n4.linkUp());

        daemon.close();
        daemon = null;
        assertFalse(n4.pingNow());
        assertTrue(n4.linkEvidence().contains("PING failed"));
    }

    @Test
    void reconnectReplaysSessions() throws Exception {
        n4.start();
        sessions.put(9L, state(), CP);
        Path socket = daemon.socket;
        daemon.close();

        assertThrows(UpdException.class, upd::ping);
        daemon = new FakeUpdServer(socket);
        upd.ping();

        FakeUpdServer.await(() -> daemon.puts.size() >= 1, 5000);
        assertEquals("PUT seid=9", daemon.puts.get(0).get(0));
    }

    @Test
    void enqueueKeepsOrderAndAwaitIdleSeesCompletion() {
        List<Integer> order = new java.util.concurrent.CopyOnWriteArrayList<>();
        n4.enqueue(9L, () -> order.add(1));
        n4.enqueue(9L, () -> order.add(2));
        n4.enqueue(9L, () -> order.add(3));
        n4.awaitIdle(5000);

        assertEquals(List.of(1, 2, 3), order);
    }

    @Test
    void downlinkDataReportCarriesTheFullTwoOctetPdrId() {
        PfcpIe report = UpfN4Service.downlinkDataReport(0x1234);

        assertEquals(PfcpIe.DOWNLINK_DATA_REPORT, report.type());
        List<PfcpIe> children = PfcpIes.children(report);
        assertEquals(1, children.size());
        assertEquals(PfcpIe.PDR_ID, children.get(0).type());
        assertArrayEquals(new byte[] {0x12, 0x34}, children.get(0).value());
        assertThrows(IllegalArgumentException.class, () -> UpfN4Service.downlinkDataReport(0x10000));
    }

    @Test
    void statsSamplerMapsDaemonEntriesToSessionKeys() throws Exception {
        daemon.statsLines.add("URR seid=9 id=1 ul_bytes=100 dl_bytes=40 ul_pkts=2 dl_pkts=1");
        daemon.statsLines.add("URR seid=10 id=1 ul_bytes=7 dl_bytes=8 ul_pkts=1 dl_pkts=1");
        UpdStatsSampler sampler = new UpdStatsSampler(upd);

        var sample = sampler.sample();

        assertEquals(new UrrSample(100, 40), sample.get(new UrrKey(9, 1)));
        assertEquals(new UrrSample(7, 8), sample.get(new UrrKey(10, 1)),
                "the same URR id in another session is a different key");
    }
}
