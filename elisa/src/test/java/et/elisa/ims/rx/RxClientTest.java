package et.elisa.ims.rx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Non-blocking AAR/STR sequencing of the Rx AF client (3GPP TS 29.214 §§4.4.1–4.4.4). */
class RxClientTest {

    private static final long RX = RxCodec.RX_APPLICATION_ID;

    private static final class Port implements RaCommandPort {
        private final List<OutboundCommand> commands = new ArrayList<>();

        @Override public void sendCommand(OutboundCommand command) {
            commands.add(command);
        }

        private List<SendDiameterRequest> requests() {
            return commands.stream().filter(SendDiameterRequest.class::isInstance)
                    .map(SendDiameterRequest.class::cast).toList();
        }

        private List<SendDiameterAnswer> answers() {
            return commands.stream().filter(SendDiameterAnswer.class::isInstance)
                    .map(SendDiameterAnswer.class::cast).toList();
        }
    }

    private static final class Results implements RxClient.RxCallback {
        private final List<RxClient.RxResult> results = new ArrayList<>();

        @Override public void onResult(RxClient.RxResult result) {
            results.add(result);
        }
    }

    private static RxClientConfig enabled() {
        return new RxClientConfig(true, "pcscf.ims.lab", "pcrf.ims.lab", "ims.lab",
                Duration.ofSeconds(5), RxNoAnswerPolicy.RELEASE, 64);
    }

    private static List<DiameterAvp> media() {
        return List.of(DiameterAvp.grouped3gpp(RxCodec.MEDIA_COMPONENT_DESCRIPTION, List.of(
                DiameterAvp.u32(RxCodec.MEDIA_COMPONENT_NUMBER, RxCodec.VENDOR_3GPP, 1, true),
                DiameterAvp.enum32(RxCodec.MEDIA_TYPE, RxCodec.VENDOR_3GPP,
                        RxCodec.MEDIA_TYPE_AUDIO, true))));
    }

    private static RxClient client(Port port, boolean linkUp, List<RxClient.RxRelease> releases,
                                   List<RxClient.RxNotification> notifications) {
        return new RxClient(port, enabled(), () -> linkUp,
                releases::add, notifications::add);
    }

    private static void initial(RxClient client, Results results) throws Exception {
        client.initial("af-1", InetAddress.getByName("10.65.0.2"), media(), results);
    }

    private static DiameterAnswerEvent aaa(String sessionId, long resultCode, long endToEnd) {
        return new DiameterAnswerEvent(sessionId, RX, RxCodec.AAA, resultCode, 7L, endToEnd,
                "pcrf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true)));
    }

    private static DiameterAnswerEvent sta(String sessionId, long resultCode, long endToEnd) {
        return new DiameterAnswerEvent(sessionId, RX, RxCodec.STA, resultCode, 7L, endToEnd,
                "pcrf.ims.lab", "ims.lab", Map.of(), List.of());
    }

    @Test
    void initialSendsAarAndCompletesOnSuccess() throws Exception {
        Port port = new Port();
        RxClient client = client(port, true, List.of(), List.of());
        Results results = new Results();

        initial(client, results);

        assertEquals(1, port.requests().size());
        SendDiameterRequest aar = port.requests().getFirst();
        assertEquals(RxCodec.AAR, aar.commandCode());
        assertTrue(results.results.isEmpty());

        client.onAnswer(aaa(aar.sessionId(), 2001L, 11L));

        assertEquals(1, results.results.size());
        assertEquals(RxClient.RxOutcome.SUCCESS, results.results.getFirst().outcome());
        client.close();
    }

    @Test
    void disabledIsReportedNotFaked() throws Exception {
        Port port = new Port();
        RxClient closed = new RxClient(port, new RxClientConfig(false, "pcscf.ims.lab", null,
                "ims.lab", Duration.ofSeconds(1), RxNoAnswerPolicy.RELEASE, 8), () -> true,
                release -> {}, notification -> {});
        Results results = new Results();

        initial(closed, results);

        assertTrue(port.requests().isEmpty());
        assertEquals(RxClient.RxOutcome.DISABLED, results.results.getFirst().outcome());
        closed.close();
    }

    @Test
    void linkDownIsReportedAndReleases() throws Exception {
        Port port = new Port();
        RxClient client = client(port, false, List.of(), List.of());
        Results results = new Results();

        initial(client, results);

        assertEquals(RxClient.RxOutcome.LINK_DOWN, results.results.getFirst().outcome());
        assertTrue(results.results.getFirst().shouldRelease());
        client.close();
    }

    @Test
    void timeoutCompletesOnceAndLateAnswerIsIgnored() throws Exception {
        Port port = new Port();
        RxClient client = client(port, true, List.of(), List.of());
        Results results = new Results();
        initial(client, results);
        String sessionId = port.requests().getFirst().sessionId();

        client.onTimeout(new DiameterTimeoutEvent(sessionId, RX, RxCodec.AAR));
        client.onAnswer(aaa(sessionId, 2001L, 11L));

        assertEquals(1, results.results.size());
        assertEquals(RxClient.RxOutcome.TIMEOUT, results.results.getFirst().outcome());
        client.close();
    }

    @Test
    void updateWaitsForThePreviousAaa() throws Exception {
        Port port = new Port();
        RxClient client = client(port, true, List.of(), List.of());
        Results initial = new Results();
        initial(client, initial);
        String sessionId = port.requests().getFirst().sessionId();
        client.onAnswer(aaa(sessionId, 2001L, 11L));

        Results first = new Results();
        Results second = new Results();
        client.update("af-1", media(), first);
        client.update("af-1", media(), second);

        assertEquals(2, port.requests().size(), "only one AAR in flight (§4.4.2)");
        client.onAnswer(aaa(sessionId, 2001L, 12L));
        assertEquals(1, first.results.size());
        assertEquals(3, port.requests().size(), "queued update follows the acknowledgement");

        client.onAnswer(aaa(sessionId, 2001L, 13L));
        assertEquals(1, second.results.size());
        client.close();
    }

    @Test
    void terminateAfterInitialAaaSendsStr() throws Exception {
        Port port = new Port();
        RxClient client = client(port, true, List.of(), List.of());
        Results initial = new Results();
        initial(client, initial);
        String sessionId = port.requests().getFirst().sessionId();
        client.onAnswer(aaa(sessionId, 2001L, 11L));

        Results termination = new Results();
        client.terminate("af-1", termination);
        SendDiameterRequest str = port.requests().get(1);
        assertEquals(RxCodec.STR, str.commandCode());
        assertEquals(sessionId, str.sessionId());

        client.onAnswer(sta(sessionId, 2001L, 12L));
        assertEquals(1, termination.results.size());
        assertEquals(RxClient.RxOutcome.SUCCESS, termination.results.getFirst().outcome());
        client.close();
    }

    @Test
    void terminateBeforeInitialAaaIsHeldUntilItArrives() throws Exception {
        Port port = new Port();
        RxClient client = client(port, true, List.of(), List.of());
        Results initial = new Results();
        initial(client, initial);
        String sessionId = port.requests().getFirst().sessionId();

        Results termination = new Results();
        client.terminate("af-1", termination);
        assertEquals(1, port.requests().size(), "STR only after a successful initial AAA (§4.4.4)");

        client.onAnswer(aaa(sessionId, 2001L, 11L));
        assertEquals(RxCodec.STR, port.requests().get(1).commandCode());
        assertEquals(1, initial.results.size());
        assertTrue(termination.results.isEmpty());
        client.close();
    }

    @Test
    void asrAbortsTheSessionAndNotifiesTheReleaseListener() throws Exception {
        Port port = new Port();
        List<RxClient.RxRelease> releases = new ArrayList<>();
        RxClient client = client(port, true, releases, List.of());
        Results initial = new Results();
        initial(client, initial);
        String sessionId = port.requests().getFirst().sessionId();
        client.onAnswer(aaa(sessionId, 2001L, 11L));

        client.onRequest(new DiameterRequestEvent(sessionId, RX, RxCodec.ASR, 21L, 22L,
                "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true),
                        DiameterAvp.enum32(RxCodec.ABORT_CAUSE, RxCodec.VENDOR_3GPP, 0L, true))));

        assertEquals(1, releases.size());
        assertEquals(0, releases.getFirst().abortCause());
        assertTrue(releases.getFirst().asaSent());
        assertEquals(RxCodec.ASA, port.answers().getFirst().commandCode());
        assertTrue(client.diameterSessionId("af-1").isEmpty(), "aborted session is forgotten");
        client.close();
    }

    @Test
    void rarIsAcknowledgedBeforeTheNotification() throws Exception {
        Port port = new Port();
        List<RxClient.RxNotification> notifications = new ArrayList<>();
        RxClient client = client(port, true, List.of(), notifications);
        Results initial = new Results();
        initial(client, initial);
        String sessionId = port.requests().getFirst().sessionId();
        client.onAnswer(aaa(sessionId, 2001L, 11L));

        client.onRequest(new DiameterRequestEvent(sessionId, RX, RxCodec.RAR, 21L, 22L,
                "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true),
                        DiameterAvp.enum32(RxCodec.SPECIFIC_ACTION, RxCodec.VENDOR_3GPP, 1L, true))));

        assertEquals(1, notifications.size());
        assertEquals(List.of(1), notifications.getFirst().specificActions());
        assertTrue(notifications.getFirst().raaSent());
        assertEquals(RxCodec.RAA, port.answers().getFirst().commandCode());
        client.close();
    }

    @Test
    void duplicateAnswerEndToEndIsIgnored() throws Exception {
        Port port = new Port();
        RxClient client = client(port, true, List.of(), List.of());
        Results results = new Results();
        initial(client, results);
        String sessionId = port.requests().getFirst().sessionId();

        client.onAnswer(aaa(sessionId, 2001L, 11L));
        client.onAnswer(aaa(sessionId, 2001L, 11L));

        assertEquals(1, results.results.size());
        client.close();
    }
}
