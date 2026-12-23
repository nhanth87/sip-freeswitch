package et.epc.up.linux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** UpdClient against a real Unix-socket fake daemon: protocol, errors, timeout, reconnect, watch. */
class UpdClientTest {

    private FakeUpdServer server;
    private UpdClient client;

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    private UpdClient clientFor(FakeUpdServer daemon) {
        client = new UpdClient(daemon.socket);
        return client;
    }

    @Test
    void pingParsesVersionAndSessions() throws Exception {
        server = new FakeUpdServer();
        server.sessions = 3;
        assertEquals(new UpdPing(1, 3), clientFor(server).ping());
    }

    @Test
    void putSendsTheWholeSessionAndReadsOk() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);

        upd.put(9L, List.of("PDR id=1 prec=100 src=access far=1 teid=4097 addr=192.0.2.16 ue=10.64.0.2 urr=5",
                "FAR id=1 action=forw teid=8193 addr=192.0.2.13", "URR id=5"));

        server.awaitPut(1);
        assertEquals(List.of("PUT seid=9",
                "PDR id=1 prec=100 src=access far=1 teid=4097 addr=192.0.2.16 ue=10.64.0.2 urr=5",
                "FAR id=1 action=forw teid=8193 addr=192.0.2.13",
                "URR id=5",
                "END"), server.puts.get(0));
    }

    @Test
    void putErrBecomesUpdErrorWithCode() throws Exception {
        server = new FakeUpdServer();
        server.putReply = "ERR CONFLICT teid already used";
        UpdClient upd = clientFor(server);

        UpdError error = assertThrows(UpdError.class, () -> upd.put(1L, List.of("URR id=1")));
        assertEquals("CONFLICT", error.code());
        assertTrue(error.getMessage().contains("teid already used"));
    }

    @Test
    void deleteFlushStatsAndCountersRoundTrip() throws Exception {
        server = new FakeUpdServer();
        server.statsLines.add("URR seid=9 id=1 ul_bytes=100 dl_bytes=40 ul_pkts=2 dl_pkts=1");
        server.statsLines.add("URR seid=9 id=2 ul_bytes=7 dl_bytes=8 ul_pkts=1 dl_pkts=1");
        UpdClient upd = clientFor(server);

        upd.delete(9L);
        upd.flush();
        List<UpdStatsEntry> stats = upd.stats();
        UpdCounters counters = upd.counters();

        assertEquals(List.of(9L), server.deletes);
        assertEquals(1, server.flushes.get());
        assertEquals(List.of(
                new UpdStatsEntry(9, 1, 100, 40, 2, 1),
                new UpdStatsEntry(9, 2, 7, 8, 1, 1)), stats);
        assertEquals(new UpdCounters(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), counters);
    }

    @Test
    void unreachableSocketIsUpdExceptionNotHang() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);
        server.close();
        server = null;

        UpdException error = assertThrows(UpdException.class, upd::ping);
        assertTrue(error.getMessage().contains("PING"), error.getMessage());
    }

    @Test
    void readTimeoutBoundsTheCall() throws Exception {
        server = new FakeUpdServer();
        server.replyDelayMs = 500;
        client = new UpdClient(server.socket, Duration.ofMillis(200), Duration.ofMillis(100));

        assertThrows(UpdException.class, client::ping);
    }

    @Test
    void reconnectsAfterDaemonRestartAndNotifiesOnce() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);
        AtomicInteger reconnects = new AtomicInteger();
        upd.setReconnectListener(reconnects::incrementAndGet);

        assertEquals(1, upd.ping().version());
        assertEquals(0, reconnects.get(), "healthy start is not a reconnect");

        Path socket = server.socket;
        server.close();
        assertThrows(UpdException.class, upd::ping);

        server = new FakeUpdServer(socket);
        assertEquals(1, upd.ping().version());
        assertEquals(1, reconnects.get(), "reconnect after failure fires the replay hook");
    }

    @Test
    void watchDeliversDdnUntilClosed() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);
        CountDownLatch ddn = new CountDownLatch(1);
        List<UpdDdn> seen = new ArrayList<>();
        UpdClient.Watch watch = upd.watch(event -> {
            seen.add(event);
            ddn.countDown();
        });
        try {
            assertTrue(watch.awaitWatching(5000));
            server.awaitWatch(1);
            server.pushDdn(9L, 2);
            assertTrue(ddn.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(new UpdDdn(9L, 2)), seen);
        } finally {
            watch.close();
        }
    }

    @Test
    void concurrentRequestsAreThreadSafe() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<UpdPing>> pings = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                pings.add(pool.submit(upd::ping));
            }
            for (var future : pings) {
                assertEquals(1, future.get(10, TimeUnit.SECONDS).version());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(40, server.pings.get());
    }

    @Test
    void ruleLinesCannotInjectProtocolLines() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);

        assertThrows(IllegalArgumentException.class,
                () -> upd.put(1L, List.of("URR id=1\nPING")));
    }

    @Test
    void rejectedBadTimeout() {
        assertThrows(IllegalArgumentException.class,
                () -> new UpdClient(Path.of("/tmp/x.sock"), Duration.ZERO, Duration.ofSeconds(1)));
    }

    @Test
    void closedClientRejectsRequests() throws Exception {
        server = new FakeUpdServer();
        UpdClient upd = clientFor(server);
        upd.close();
        assertThrows(UpdException.class, upd::ping);
    }
}
