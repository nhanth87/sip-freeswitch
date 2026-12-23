package et.elisa.ims.rx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P-CSCF Rx glue: AAR on every SDP answer, held responses, STR at the end and
 * PCRF-initiated release (3GPP TS 29.214 Annex A.1, §§5.6.7).
 */
class RxCallCoordinatorTest {

    private static final long RX = RxCodec.RX_APPLICATION_ID;
    private static final String CALL = "call-1";

    private static final String OFFER = """
            v=0
            o=- 1 1 IN IP4 10.65.0.2
            s=-
            c=IN IP4 10.65.0.2
            t=0 0
            m=audio 5000 RTP/AVP 0
            a=sendrecv
            b=AS:64
            """;

    private static final String ANSWER = """
            v=0
            o=- 2 2 IN IP4 10.66.0.5
            s=-
            c=IN IP4 10.66.0.5
            t=0 0
            m=audio 6000 RTP/AVP 0
            a=sendrecv
            b=AS:64
            """;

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

        private List<SendResponse> responses() {
            return commands.stream().filter(SendResponse.class::isInstance)
                    .map(SendResponse.class::cast).toList();
        }

        private List<SendBye> byes() {
            return commands.stream().filter(SendBye.class::isInstance)
                    .map(SendBye.class::cast).toList();
        }
    }

    private static SipInviteEvent invite(String sdp) {
        return new SipInviteEvent(CALL, "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.65.0.2", List.of(), List.of(), List.of(), sdp,
                "application/sdp", Map.of());
    }

    private static SipResponseEvent response(int status, String sdp) {
        return new SipResponseEvent(CALL, status, status == 200 ? "OK" : "Session Progress",
                sdp, "application/sdp", "INVITE", List.of(), Map.of());
    }

    private static DiameterAnswerEvent aaa(String sessionId, long resultCode, long endToEnd) {
        return new DiameterAnswerEvent(sessionId, RX, RxCodec.AAA, resultCode, 7L, endToEnd,
                "pcrf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true)));
    }

    private static DiameterAnswerEvent aaaExperimental(String sessionId, long code, long endToEnd) {
        return new DiameterAnswerEvent(sessionId, RX, RxCodec.AAA, 0L, 7L, endToEnd,
                "pcrf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true),
                        DiameterAvp.grouped(RxCodec.EXPERIMENTAL_RESULT, 0L, true, List.of(
                                DiameterAvp.u32(RxCodec.VENDOR_ID, 0L, RxCodec.VENDOR_3GPP, true),
                                DiameterAvp.u32(RxCodec.EXPERIMENTAL_RESULT_CODE, 0L, code, true)))));
    }

    private static DiameterRequestEvent asr(String sessionId) {
        return new DiameterRequestEvent(sessionId, RX, RxCodec.ASR, 21L, 22L,
                "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true),
                        DiameterAvp.enum32(RxCodec.ABORT_CAUSE, RxCodec.VENDOR_3GPP, 0L, true)));
    }

    @Test
    void initialInviteIsNotSentToRxBeforeTheAnswer() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);

        coordinator.onInitialInvite(invite(OFFER), true);

        assertTrue(diameter.commands.isEmpty(), "TS 29.214 Annex A.1: AAR only with the SDP answer");
        coordinator.close();
    }

    @Test
    void answerStartsAarAndHoldsTheResponse() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);

        assertTrue(coordinator.onResponse(response(200, ANSWER), sip));

        assertEquals(1, diameter.requests().size());
        SendDiameterRequest aar = diameter.requests().getFirst();
        assertEquals(RxCodec.AAR, aar.commandCode());
        assertEquals(RX, aar.applicationId());
        assertTrue(sip.responses().isEmpty(), "the 200 OK waits for the AAA");
        coordinator.close();
    }

    @Test
    void successfulAaaReleasesTheHeldResponse() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();

        coordinator.onDiameterAnswer(aaa(sessionId, 2001L, 11L));

        assertEquals(1, sip.responses().size());
        assertEquals(200, sip.responses().getFirst().statusCode());
        coordinator.close();
    }

    /**
     * TS 24.229 §5.2.7.2 (UE-originating): a received AAA refusal with no
     * acceptable bandwidth and no P-CSCF SIP-overload signal -> SIP 500.
     * (Reviewer correction: this used to assert 503 from TS 29.214 Annex A.22,
     * whose "should" covers the terminating health-monitoring case only.)
     */
    @Test
    void refusedOriginatingAaaReleasesTheCallWith500() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();

        coordinator.onDiameterAnswer(aaaExperimental(sessionId, 5065L, 11L));

        assertEquals(1, sip.responses().size());
        assertEquals(500, sip.responses().getFirst().statusCode());
        coordinator.close();
    }

    /**
     * Terminating refusal: no clause in the tree maps it; the taken option is
     * 503, following TS 29.214 Annex A.22's "should" for 5065 at a terminating
     * P-CSCF. Recorded as OPEN-ISSUES P1-34.
     */
    @Test
    void refusedTerminatingAaaReleasesTheCallWith503() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), false);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();

        coordinator.onDiameterAnswer(aaaExperimental(sessionId, 5065L, 11L));

        assertEquals(1, sip.responses().size());
        assertEquals(503, sip.responses().getFirst().statusCode());
        coordinator.close();
    }

    @Test
    void continuePolicyRelaysTheResponseOnTimeout() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "CONTINUE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();

        coordinator.onDiameterTimeout(new DiameterTimeoutEvent(sessionId, RX, RxCodec.AAR));

        assertEquals(1, sip.responses().size());
        assertEquals(200, sip.responses().getFirst().statusCode());
        coordinator.close();
    }

    @Test
    void byeEndsTheRxSessionWithStr() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();
        coordinator.onDiameterAnswer(aaa(sessionId, 2001L, 11L));

        coordinator.endCall(CALL);

        SendDiameterRequest str = diameter.requests().get(1);
        assertEquals(RxCodec.STR, str.commandCode());
        assertEquals(sessionId, str.sessionId());
        coordinator.close();
    }

    @Test
    void reinviteWithNewAnswerSendsAnUpdate() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();
        coordinator.onDiameterAnswer(aaa(sessionId, 2001L, 11L));

        coordinator.onReinvite(new SipInviteEvent(CALL, "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.65.0.2", List.of(), List.of(), List.of(), OFFER,
                "application/sdp", Map.of(), "tag-2"));
        coordinator.onResponse(response(200, ANSWER), sip);

        assertEquals(2, diameter.requests().size());
        assertEquals(RxCodec.AAR, diameter.requests().get(1).commandCode());
        assertTrue(diameter.requests().get(1).avpsStructured().stream().anyMatch(
                a -> a.code() == RxCodec.RX_REQUEST_TYPE && a.asUnsigned32() == 1L),
                "update AAR carries Rx-Request-Type UPDATE_REQUEST");
        coordinator.close();
    }

    @Test
    void asrFromPcrfEndsTheCallWithBye() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();
        coordinator.onDiameterAnswer(aaa(sessionId, 2001L, 11L));

        coordinator.onDiameterRequest(asr(sessionId));

        assertEquals(1, sip.byes().size());
        assertEquals(CALL, sip.byes().getFirst().callId());
        assertEquals(RxCodec.ASA, diameter.answers().getFirst().commandCode());
        coordinator.close();
    }

    /**
     * TS 29.214 §5.3.13: INDICATION_OF_RELEASE_OF_BEARER (4) in a RAR ends the call, and the
     * RAA is sent before the BYE.
     */
    @Test
    void rarReportingReleaseOfBearerEndsTheCall() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();
        coordinator.onDiameterAnswer(aaa(sessionId, 2001L, 11L));

        coordinator.onDiameterRequest(new DiameterRequestEvent(sessionId, RX, RxCodec.RAR,
                21L, 22L, "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true),
                        DiameterAvp.enum32(RxCodec.SPECIFIC_ACTION, RxCodec.VENDOR_3GPP, 4L, true))));

        assertEquals(RxCodec.RAA, diameter.answers().getFirst().commandCode());
        assertEquals(1, sip.byes().size());
        coordinator.close();
    }

    /**
     * TS 29.214 §4.4.1 line 1012 / §5.3.13 line 2736: a failure-notification RAR while the
     * INVITE is still waiting for its AAA answers the held response like a received refusal
     * (TS 24.229 §5.2.7.2: UE-originating, no overload signal -> 500) and the RAA is sent.
     */
    @Test
    void rarReportingFailedResourcesAnswersTheHeldResponseWith500() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);
        coordinator.onResponse(response(200, ANSWER), sip);
        String sessionId = diameter.requests().getFirst().sessionId();

        coordinator.onDiameterRequest(new DiameterRequestEvent(sessionId, RX, RxCodec.RAR,
                21L, 22L, "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(DiameterAvp.u32(RxCodec.AUTH_APPLICATION_ID, 0L, RX, true),
                        DiameterAvp.enum32(RxCodec.SPECIFIC_ACTION, RxCodec.VENDOR_3GPP, 9L, true))));

        assertEquals(RxCodec.RAA, diameter.answers().getFirst().commandCode());
        assertEquals(1, sip.responses().size());
        assertEquals(500, sip.responses().getFirst().statusCode());
        coordinator.close();
    }

    /**
     * Coordinator regression (turn 8): an SDP answer the mapper refuses (no b=AS and
     * no supported b=TIAS conversion, TS 29.213 §6.2 Table 6.2.1) must not relay
     * silently without policy. RELEASE (the default) answers 503; CONTINUE relays, explicitly.
     * This is a local failure — no AAA/IP-CAN indication was received — so
     * TS 24.229 §5.2.7.2 does not map it; 503 is the RELEASE policy, not §5.2.7.2.
     */
    @Test
    void unmappableAnswerFollowsTheNoAnswerPolicy() {
        // No b=AS and no supported b=TIAS conversion: TS 29.213 §6.2 table 6.2.1 has no
        // bandwidth to map, so the answer is unmappable (corrected: rtcp-mux maps now).
        String unmappableAnswer = ANSWER.replace("b=AS:64\n", "");
        String unmappableOffer = OFFER.replace("b=AS:64\n", "");

        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", null));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(unmappableOffer), true);

        assertTrue(coordinator.onResponse(response(200, unmappableAnswer), sip),
                "RELEASE takes over the response instead of relaying it unpoliced");
        assertEquals(1, sip.responses().size());
        assertEquals(503, sip.responses().getFirst().statusCode());
        assertTrue(diameter.requests().isEmpty(), "no AAR was sent for the unmappable answer");
        coordinator.close();

        Port sip2 = new Port();
        Port diameter2 = new Port();
        RxCallCoordinator continuing = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "CONTINUE", null));
        continuing.bindSip(sip2);
        continuing.bindDiameter(diameter2, () -> true);
        continuing.onInitialInvite(invite(unmappableOffer), true);

        assertFalse(continuing.onResponse(response(200, unmappableAnswer), sip2),
                "CONTINUE hands the response back to the normal relay path");
        assertTrue(sip2.responses().isEmpty());
        continuing.close();
    }

    @Test
    void errorResponseKeepsNormalRelay() {
        Port sip = new Port();
        Port diameter = new Port();
        RxCallCoordinator coordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                "pcscf.ims.lab",
                "pcrf.ims.lab", "ims.lab", 3000, "RELEASE", 5_000L));
        coordinator.bindSip(sip);
        coordinator.bindDiameter(diameter, () -> true);
        coordinator.onInitialInvite(invite(OFFER), true);

        assertFalse(coordinator.onResponse(response(486, ANSWER), sip));
        assertTrue(diameter.commands.isEmpty());
        coordinator.close();
    }
}
