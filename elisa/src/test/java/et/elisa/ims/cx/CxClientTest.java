package et.elisa.ims.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Remote Cx: no HSS-lite fallback, async continuation, deadline and retransmission dedupe. */
class CxClientTest {

    static final class FakeBridge extends DiameterRaBridge {
        private final boolean ready;

        FakeBridge(boolean ready) {
            this.ready = ready;
        }

        @Override public boolean peerReady() {
            return ready;
        }

        @Override public boolean bound() {
            return true;
        }
    }

    private static CxClient remote(CapturingRa ra) {
        CxClient c = new CxClient();
        c.diameter = new FakeBridge(true);
        c.hssMode = "remote";
        c.bindDiameter(ra);
        return c;
    }

    @Test
    void defaultModeIsRemote() {
        assertEquals("remote", new CxClient().mode());
        assertTrue(!new CxClient().embedded());
    }

    @Test
    void peerDown_answersLinkDownImmediately_noFallback() {
        CxClient c = new CxClient();
        c.diameter = new FakeBridge(false);
        HssLiteService hss = new HssLiteService();
        c.hss = hss;
        AtomicReference<CxClient.CxAnswer> got = new AtomicReference<>();

        c.uar("i@ims.lab", "sip:i@ims.lab", "k1", got::set);

        assertEquals(CxClient.Outcome.LINK_DOWN, got.get().outcome(),
                "remote mode must not fall back to HSS-lite when the peer is down");
        assertTrue(got.get().avps().isEmpty());
    }

    @Test
    void sendsDiameterRequestAndContinuesOnAnswerEvent() {
        CapturingRa ra = new CapturingRa();
        CxClient c = remote(ra);
        AtomicReference<CxClient.CxAnswer> got = new AtomicReference<>();

        c.uar("i@ims.lab", "sip:i@ims.lab", "k1", got::set);
        assertNull(got.get(), "no answer before the answer event");
        SendDiameterRequest req = ra.ofType(SendDiameterRequest.class).getFirst();
        assertEquals(CxCodec.UAR, req.commandCode());
        assertEquals(CxCodec.CX_APP_ID, req.applicationId());

        c.onAnswer(req.sessionId(), Map.of(CxCodec.RESULT_CODE, "2001"));

        assertEquals("2001", got.get().resultCode());
        assertEquals(CxClient.Outcome.ANSWER, got.get().outcome());
        assertEquals(0, c.pendingCount());
    }

    @Test
    void deadlineCompletesPendingWithTimeout() {
        CapturingRa ra = new CapturingRa();
        CxClient c = remote(ra);
        AtomicReference<CxClient.CxAnswer> got = new AtomicReference<>();

        c.mar("i@ims.lab", "sip:i@ims.lab", "k2", got::set);
        String sid = ra.ofType(SendDiameterRequest.class).getFirst().sessionId();
        c.onTimeout(sid);

        assertTrue(got.get().timedOut());
        assertEquals(0, c.pendingCount());
    }

    @Test
    void retransmissionWhilePending_doesNotStartSecondRequest() {
        CapturingRa ra = new CapturingRa();
        CxClient c = remote(ra);
        AtomicReference<CxClient.CxAnswer> first = new AtomicReference<>();
        AtomicReference<CxClient.CxAnswer> second = new AtomicReference<>();

        c.uar("i@ims.lab", "sip:i@ims.lab", "same-key", first::set);
        c.uar("i@ims.lab", "sip:i@ims.lab", "same-key", second::set);

        assertEquals(1, ra.ofType(SendDiameterRequest.class).size(),
                "a retransmitted REGISTER must not start a second Cx request");
        String sid = ra.ofType(SendDiameterRequest.class).getFirst().sessionId();
        c.onAnswer(sid, Map.of(CxCodec.RESULT_CODE, "2001"));

        assertEquals("2001", first.get().resultCode());
        assertNull(second.get(), "the retransmission is suppressed, not answered twice");

        // After completion the same key may be used for a new transaction.
        c.uar("i@ims.lab", "sip:i@ims.lab", "same-key", second::set);
        assertEquals(2, ra.ofType(SendDiameterRequest.class).size());
        String sid2 = ra.ofType(SendDiameterRequest.class).get(1).sessionId();
        c.onAnswer(sid, Map.of(CxCodec.RESULT_CODE, "2001"));
        assertNull(second.get(), "a late duplicate from the old Session-Id cannot finish the newer request");
        assertEquals(1, c.pendingCount());
        c.onAnswer(sid2, Map.of(CxCodec.RESULT_CODE, "2001"));
        assertEquals("2001", second.get().resultCode());
    }

    @Test
    void pendingSessionIsRegisteredBeforeTheRaCanAnswerSynchronously() {
        CxClient c = new CxClient();
        c.diameter = new FakeBridge(true);
        c.hssMode = "remote";
        AtomicReference<CxClient.CxAnswer> got = new AtomicReference<>();
        c.bindDiameter(command -> {
            assertEquals(1, c.pendingCount(), "pending state must exist before sendCommand");
            SendDiameterRequest request = (SendDiameterRequest) command;
            c.onAnswer(request.sessionId(), Map.of(CxCodec.RESULT_CODE, "2001"));
        });

        c.uar("i@ims.lab", "sip:i@ims.lab", "sync-key", got::set);

        assertEquals("2001", got.get().resultCode());
        assertEquals(0, c.pendingCount());
    }

    @Test
    void timeoutRemovesDedupeSessionAndLateAnswerCannotCompleteRetry() {
        CapturingRa ra = new CapturingRa();
        CxClient c = remote(ra);
        AtomicReference<CxClient.CxAnswer> first = new AtomicReference<>();
        AtomicReference<CxClient.CxAnswer> retry = new AtomicReference<>();
        c.mar("i@ims.lab", "sip:i@ims.lab", "retry-key", first::set);
        String oldSession = ra.ofType(SendDiameterRequest.class).getFirst().sessionId();
        c.onTimeout(oldSession);
        assertTrue(first.get().timedOut());

        c.mar("i@ims.lab", "sip:i@ims.lab", "retry-key", retry::set);
        String newSession = ra.ofType(SendDiameterRequest.class).get(1).sessionId();
        c.onAnswer(oldSession, Map.of(CxCodec.RESULT_CODE, "2001"));

        assertNull(retry.get(), "late answer is scoped to the expired Session-Id");
        assertEquals(1, c.pendingCount());
        c.onAnswer(newSession, Map.of(CxCodec.RESULT_CODE, "2001"));
        assertEquals("2001", retry.get().resultCode());
    }

    @Test
    void embeddedModeServesFromHssLiteWithoutDiameter() {
        CxClient c = new CxClient();
        c.hssMode = "embedded";
        c.hss = new HssLiteService() {
            @Override public Map<Integer, String> handleUar(String impi, String impu) {
                return CxCodec.uaaAvps("sip:scscf.ims.lab");
            }
        };
        AtomicReference<CxClient.CxAnswer> got = new AtomicReference<>();

        c.uar("i@ims.lab", "sip:i@ims.lab", "k3", got::set);

        assertEquals(CxClient.Outcome.ANSWER, got.get().outcome());
        assertEquals("sip:scscf.ims.lab", got.get().avps().get(CxCodec.SERVER_NAME));
    }

    @Test
    void deadlineTimerFiresWithoutManualTimeout() throws Exception {
        CapturingRa ra = new CapturingRa();
        CxClient c = remote(ra);
        c.requestTimeoutMs = 30;
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<CxClient.CxAnswer> got = new AtomicReference<>();

        c.lir("sip:i@ims.lab", "k4", a -> {
            got.set(a);
            latch.countDown();
        });

        assertTrue(latch.await(2, TimeUnit.SECONDS), "deadline executor must complete the pending request");
        assertTrue(got.get().timedOut());
        assertEquals(0, c.pendingCount());
    }

    @Test
    void continuationExceptionDoesNotEscapeTheAnswerThread() {
        CapturingRa ra = new CapturingRa();
        CxClient c = remote(ra);
        c.uar("i@ims.lab", "sip:i@ims.lab", "k5", a -> {
            throw new IllegalStateException("boom");
        });
        String sid = ra.ofType(SendDiameterRequest.class).getFirst().sessionId();
        c.onAnswer(sid, Map.of(CxCodec.RESULT_CODE, "2001"));
        assertEquals(0, c.pendingCount(), "pending state is removed even when the continuation fails");
    }

    @Test
    void embeddedStartupLogsWarn_remoteStartupDoesNot() {
        CapturingAppender app = new CapturingAppender();
        org.apache.logging.log4j.core.Logger logger =
                (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager
                        .getLogger(CxClient.class);
        org.apache.logging.log4j.Level previous = logger.getLevel();
        app.start();
        logger.addAppender(app);
        logger.setLevel(org.apache.logging.log4j.Level.DEBUG);
        try {
            CxClient embedded = new CxClient();
            embedded.hssMode = "embedded";
            embedded.onStart(new io.quarkus.runtime.StartupEvent());
            assertTrue(app.messages.stream().anyMatch(m -> m.contains("embedded")
                            && m.contains("HSS-lite")),
                    "embedded mode must announce itself with a WARN: " + app.messages);

            app.messages.clear();
            CxClient remote = new CxClient();
            remote.hssMode = "remote";
            remote.onStart(new io.quarkus.runtime.StartupEvent());
            assertTrue(app.messages.stream().noneMatch(m -> m.startsWith("WARN")
                            || m.contains("embedded")),
                    "remote mode is the normal path, no lab warning: " + app.messages);
        } finally {
            logger.setLevel(previous);
            logger.removeAppender(app);
            app.stop();
        }
    }

    static final class CapturingAppender extends org.apache.logging.log4j.core.appender.AbstractAppender {
        final java.util.List<String> messages = new java.util.concurrent.CopyOnWriteArrayList<>();

        CapturingAppender() {
            super("cx-capture", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY);
        }

        @Override public void append(org.apache.logging.log4j.core.LogEvent event) {
            messages.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
        }
    }

    @Test
    void modeReflectsConfig() throws Exception {
        CxClient c = new CxClient();
        ImsTestSupport.set(c, "hssMode", "embedded");
        assertTrue(c.embedded());
        assertEquals("embedded", c.mode());
    }
}
