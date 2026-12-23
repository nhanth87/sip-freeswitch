package et.epc.pcrf.sbbs;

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
import et.epc.api.QosProfile;
import et.epc.pcrf.GxHandler;
import et.epc.pcrf.HeapPccCache;
import et.epc.pcrf.HeapPolicyRepository;
import et.epc.pcrf.PccDecision;
import et.epc.pcrf.PccRule;
import et.epc.pcrf.PcrfService;
import et.epc.pcrf.RxAfSession;
import et.epc.pcrf.RxHandler;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** PCRF Gx/Rx Diameter gateway SBB demux + procedure glue, driven without a container. */
class PcrfSbbTest {

    private final List<OutboundCommand> sent = new ArrayList<>();
    private final RaCommandPort recordingPort = sent::add;
    private PcrfSbb.$Concrete sbb;
    private PcrfService pcrf;

    @BeforeEach
    void setUp() throws Exception {
        HeapPolicyRepository repo = new HeapPolicyRepository();
        repo.upsertRule("ims", PccRule.imsSignalQci5());
        pcrf = new PcrfService(new HeapPccCache(repo), repo);
        sbb = new PcrfSbb.$Concrete(pcrf);
        inject(sbb, "diameterRa", recordingPort);
    }

    private void bindIpCanSession() {
        pcrf.persistDecision(new GxHandler.GxCcr("gx-1", "001010000000001", "ims",
                        "10.65.0.2", null, 42L, GxHandler.REQ_TYPE_INITIAL, 1L,
                        "pgw.epc.lab", "epc.lab", 3L, 1004L, "0a0b"),
                PccDecision.empty(QosProfile.pilotDefault()));
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field f = PcrfSbb.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static DiameterRequestEvent req(long appId, int cc, Map<Integer, String> avps) {
        return new DiameterRequestEvent("sess-1", appId, cc, 9L, 10L,
                "pcef.host", "epc.mno", "pcrf.epc", "epc.lab", avps);
    }

    private static DiameterRequestEvent reqStructured(long appId, int cc,
                                                      Map<Integer, String> avps,
                                                      List<DiameterAvp> structured) {
        return new DiameterRequestEvent("sess-1", appId, cc, 9L, 10L,
                "pcef.host", "epc.mno", "pcrf.epc", "epc.lab", avps, structured);
    }

    private static DiameterRequestEvent rxRequest(int command, String sessionId,
                                                  List<DiameterAvp> structured) {
        return new DiameterRequestEvent(sessionId, PcrfSbb.RX, command, 9L, 10L,
                "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab", "ims.lab", Map.of(), structured);
    }

    private static DiameterAnswerEvent raa(String sessionId, long resultCode) {
        return new DiameterAnswerEvent(sessionId, PcrfSbb.GX, PcrfSbb.GX_RAR_CMD,
                resultCode, 21L, 22L, "pgw.epc.lab", "epc.lab", Map.of(), List.of());
    }

    private static DiameterAnswerEvent rxRaa(String sessionId, long resultCode) {
        return new DiameterAnswerEvent(sessionId, PcrfSbb.RX, PcrfSbb.RX_RAR_CMD,
                resultCode, 31L, 32L, "pcscf.ims.lab", "ims.lab", Map.of(), List.of());
    }

    private static DiameterAvp u32(int code, long value) {
        return DiameterAvp.u32(code, GxHandler.VENDOR_3GPP, value, true);
    }

    private static DiameterAvp audioMcd() {
        DiameterAvp sub = DiameterAvp.grouped3gpp(RxHandler.MEDIA_SUB_COMPONENT, List.of(
                u32(RxHandler.FLOW_NUMBER, 1L),
                DiameterAvp.octets(RxHandler.FLOW_DESCRIPTION, GxHandler.VENDOR_3GPP,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000"
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII), true),
                DiameterAvp.octets(RxHandler.FLOW_DESCRIPTION, GxHandler.VENDOR_3GPP,
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII), true)));
        return DiameterAvp.grouped3gpp(RxHandler.MEDIA_COMPONENT_DESCRIPTION, List.of(
                u32(RxHandler.MEDIA_COMPONENT_NUMBER, 1L),
                u32(RxHandler.MEDIA_TYPE, RxHandler.MEDIA_TYPE_AUDIO),
                u32(RxHandler.FLOW_STATUS, RxHandler.FLOW_ENABLED),
                u32(RxHandler.MAX_REQUESTED_BANDWIDTH_UL, 64_000L),
                u32(RxHandler.MAX_REQUESTED_BANDWIDTH_DL, 64_000L),
                sub));
    }

    private SendDiameterAnswer last() {
        assertFalse(sent.isEmpty(), "expected at least one answer");
        return (SendDiameterAnswer) sent.get(sent.size() - 1);
    }

    private SendDiameterRequest lastRequest() {
        for (int i = sent.size() - 1; i >= 0; i--) {
            if (sent.get(i) instanceof SendDiameterRequest request) {
                return request;
            }
        }
        throw new AssertionError("expected an outbound SendDiameterRequest");
    }

    @Test
    void ccrAnswersCcaWithChargingRuleInstallAndDefaultBearerQos() {
        Map<Integer, String> ccr = Map.of(
                GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001",
                GxHandler.CALLED_STATION_ID, "ims",
                GxHandler.FRAMED_IP_ADDRESS, "10.65.0.2",
                GxHandler.CHARGING_ID, "42",
                GxHandler.CC_REQUEST_TYPE, GxHandler.REQ_TYPE_INITIAL,
                GxHandler.CC_REQUEST_NUMBER, "1");

        sbb.onEvent(req(PcrfSbb.GX, GxHandler.CCR_CMD, ccr), null);

        SendDiameterAnswer ans = last();
        assertEquals(PcrfSbb.GX, ans.applicationId());
        assertEquals(GxHandler.CCR_CMD, ans.commandCode());
        assertEquals(2001L, ans.resultCode());

        // Typed CCA only (TS 29.212 §5.6.3): no string-encoded grouped AVPs on the wire.
        assertTrue(ans.avps().isEmpty());
        assertEquals(GxHandler.APP_ID, child(ans.avpsStructured(), 258).asUnsigned32());
        assertEquals(1L, child(ans.avpsStructured(), GxHandler.CC_REQUEST_TYPE).asUnsigned32());
        DiameterAvp dq = child(ans.avpsStructured(), et.epc.api.diameter.GxAvp.DEFAULT_EPS_BEARER_QOS);
        assertNotNull(dq, "Default-EPS-Bearer-QoS(1049)");
        assertEquals(5L, child(children(dq), GxHandler.QOS_CLASS_IDENTIFIER).asUnsigned32());

        assertFalse(ans.avpsStructured().isEmpty());

        DiameterAvp installAvp = child(ans.avpsStructured(), GxHandler.CHARGING_RULE_INSTALL);
        assertNotNull(installAvp, "CCA must carry grouped Charging-Rule-Install(1001)");
        DiameterAvp definition = child(children(installAvp), GxHandler.CHARGING_RULE_DEFINITION);
        assertNotNull(definition, "install must carry grouped Charging-Rule-Definition(1003)");
        assertNotNull(child(children(definition), GxHandler.CHARGING_RULE_NAME));
    }

    /**
     * CCR-U (TS 29.212 §4.5.6, §5.6.2): the PCRF acknowledges with the echoed request number, an
     * updated PCC decision and its complete Event-Trigger set.
     */
    @Test
    void ccrUpdateIsAcknowledgedWithTheDecisionAndEventTriggers() {
        List<DiameterAvp> structured = List.of(
                DiameterAvp.u32(GxHandler.CC_REQUEST_TYPE, GxHandler.VENDOR_3GPP, 2L, true),
                DiameterAvp.u32(GxHandler.CC_REQUEST_NUMBER, GxHandler.VENDOR_3GPP, 1L, true),
                DiameterAvp.grouped3gpp(443, List.of(DiameterAvp.utf8(GxHandler.SUBSCRIPTION_ID_DATA,
                        GxHandler.VENDOR_3GPP, "001010000000001", true))),
                DiameterAvp.utf8(GxHandler.CALLED_STATION_ID, "ims"),
                DiameterAvp.enum32(GxHandler.EVENT_TRIGGER, GxHandler.VENDOR_3GPP, 53L, true),
                DiameterAvp.grouped3gpp(GxHandler.CHARGING_RULE_REPORT, List.of(
                        DiameterAvp.utf8(GxHandler.CHARGING_RULE_NAME, GxHandler.VENDOR_3GPP,
                                "ims-signal-qci5", true),
                        DiameterAvp.enum32(GxHandler.PCC_RULE_STATUS, GxHandler.VENDOR_3GPP, 1L, true),
                        DiameterAvp.enum32(GxHandler.RULE_FAILURE_CODE, GxHandler.VENDOR_3GPP, 10L, true))));

        sbb.onEvent(reqStructured(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(), structured), null);

        SendDiameterAnswer ans = last();
        assertEquals(2001L, ans.resultCode());
        assertEquals(2L, child(ans.avpsStructured(), GxHandler.CC_REQUEST_TYPE).asUnsigned32());
        assertEquals(1L, child(ans.avpsStructured(), GxHandler.CC_REQUEST_NUMBER).asUnsigned32());
        List<DiameterAvp> triggers = ans.avpsStructured().stream()
                .filter(a -> a.code() == GxHandler.EVENT_TRIGGER).toList();
        assertEquals(List.of(13L, 25L, 53L),
                triggers.stream().map(DiameterAvp::asUnsigned32).toList());
        assertNotNull(child(ans.avpsStructured(), GxHandler.CHARGING_RULE_INSTALL),
                "the updated PCC decision is provisioned");
    }

    /** CCR-T (TS 29.212 §4.5.7): accepted, typed head echoed, no rules. */    @Test
    void ccrTerminationIsAcceptedWithoutRules() {
        List<DiameterAvp> structured = List.of(
                DiameterAvp.enum32(GxHandler.CC_REQUEST_TYPE, 3L),
                DiameterAvp.u32(GxHandler.CC_REQUEST_NUMBER, 1L),
                DiameterAvp.grouped(443, 0L, true, List.of(
                        DiameterAvp.enum32(450, 1L), DiameterAvp.utf8(444, "001010000000001"))));
        sbb.onEvent(reqStructured(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(), structured), null);
        SendDiameterAnswer ans = last();
        assertEquals(2001L, ans.resultCode());
        assertEquals(3L, child(ans.avpsStructured(), GxHandler.CC_REQUEST_TYPE).asUnsigned32());
        assertEquals(null, child(ans.avpsStructured(), GxHandler.CHARGING_RULE_INSTALL));
    }

    /**
     * RFC 6733 §7 bullets (:4946-4948) + §7.1.5 (:5176-5180): an AVP value the PCRF cannot process is answered with
     * DIAMETER_INVALID_AVP_VALUE instead of leaving the CCR unanswered.
     */
    @Test
    void malformedGxChargingIdentifierIsInvalidAvpValue() {
        DiameterAvp identifier = DiameterAvp.grouped3gpp(
                GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, List.of(
                        DiameterAvp.u32(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                                GxHandler.VENDOR_3GPP, 7L, true)));

        sbb.onEvent(reqStructured(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(),
                List.of(identifier)), null);

        assertEquals(RxHandler.INVALID_AVP_VALUE, last().resultCode());
    }

    /** No IMSI in the CCR → DIAMETER_USER_UNKNOWN (RFC 4006 §9.1). */
    @Test
    void ccrWithoutImsiIsUserUnknown() {
        sbb.onEvent(reqStructured(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(),
                List.of(DiameterAvp.enum32(GxHandler.CC_REQUEST_TYPE, 1L))), null);
        assertEquals(5030L, last().resultCode());
    }

    @Test
    void ccrReadsImsiAndApnFromStructuredSubscriptionIdWhenFlatMapLacksThem() {
        List<DiameterAvp> structured = List.of(
                DiameterAvp.grouped3gpp(443, List.of(
                        DiameterAvp.utf8(GxHandler.SUBSCRIPTION_ID_DATA, GxHandler.VENDOR_3GPP,
                                "001010000000001", true))),
                DiameterAvp.utf8(GxHandler.CALLED_STATION_ID, "ims"));

        sbb.onEvent(reqStructured(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(), structured), null);

        SendDiameterAnswer ans = last();
        assertEquals(2001L, ans.resultCode());
        assertNotNull(child(ans.avpsStructured(), GxHandler.CHARGING_RULE_INSTALL));
    }

    /**
     * TS 29.214 §4.4.1: AAR → Gx RAR (TS 29.212 §5.6.4) → RAA → deferred AAA.
     */
    @Test
    void aarPushesGxRarAndAnswersAfterRaa() {
        bindIpCanSession();

        sbb.onEvent(rxRequest(RxHandler.AA_CMD, "rx-1", List.of(
                DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true),
                audioMcd())), null);

        SendDiameterRequest rar = lastRequest();
        assertEquals(PcrfSbb.GX, rar.applicationId());
        assertEquals(PcrfSbb.GX_RAR_CMD, rar.commandCode());
        assertEquals("gx-1", rar.sessionId());
        assertNotNull(child(rar.avpsStructured(), GxHandler.CHARGING_RULE_INSTALL));

        sbb.onEvent(raa("gx-1", 2001L), null);

        SendDiameterAnswer aaa = last();
        assertEquals(PcrfSbb.RX, aaa.applicationId());
        assertEquals(RxHandler.AA_CMD, aaa.commandCode());
        assertEquals(2001L, aaa.resultCode());
        assertNotNull(child(aaa.avpsStructured(),
                RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER), "§4.4.1 ANcI when available");
        assertEquals(RxAfSession.State.BOUND, pcrf.afSession("rx-1").orElseThrow().state());
    }

    /**
     * TS 29.214 §4.4.1 line 1012: a failed Gx install is reported to the AF with an
     * Rx failure RAR; the single deferred AAA follows only after the AF's RAA.
     */
    @Test
    void failedGxProvisioningPushesRxFailureRarThenAaaAfterRaa() {
        bindIpCanSession();

        sbb.onEvent(rxRequest(RxHandler.AA_CMD, "rx-1", List.of(
                DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true),
                u32(RxHandler.SPECIFIC_ACTION,
                        RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION),
                audioMcd())), null);

        SendDiameterRequest gxRar = lastRequest();
        assertEquals(PcrfSbb.GX, gxRar.applicationId());

        sbb.onEvent(raa("gx-1", 5012L), null);

        SendDiameterRequest rxRar = lastRequest();
        assertEquals(PcrfSbb.RX, rxRar.applicationId());
        assertEquals(PcrfSbb.RX_RAR_CMD, rxRar.commandCode());
        assertNotNull(child(rxRar.avpsStructured(), RxHandler.FLOWS));
        assertTrue(sent.stream().noneMatch(command -> command instanceof SendDiameterAnswer a
                && a.applicationId() == PcrfSbb.RX), "the AAA waits for the RAA");

        sbb.onEvent(rxRaa("rx-1", 2001L), null);

        SendDiameterAnswer aaa = last();
        assertEquals(PcrfSbb.RX, aaa.applicationId());
        assertEquals(RxHandler.AA_CMD, aaa.commandCode());
        assertEquals(0L, aaa.resultCode());
        assertNotNull(child(aaa.avpsStructured(), RxHandler.EXPERIMENTAL_RESULT));

        int before = sent.size();
        sbb.onEvent(rxRaa("rx-1", 2001L), null);
        assertEquals(before, sent.size(), "a duplicate RAA sends nothing");
    }

    /** TS 29.214 §4.4.4: STA is sent first, then the rules are removed over Gx. */
    @Test
    void strAnswersStaAndRemovesRxRules() {
        bindIpCanSession();
        sbb.onEvent(rxRequest(RxHandler.AA_CMD, "rx-1", List.of(
                DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true),
                audioMcd())), null);
        sbb.onEvent(raa("gx-1", 2001L), null);

        sbb.onEvent(rxRequest(RxHandler.ST_CMD, "rx-1", List.of()), null);

        SendDiameterAnswer sta = last();
        assertEquals(RxHandler.ST_CMD, sta.commandCode());
        assertEquals(2001L, sta.resultCode());
        assertNotNull(child(lastRequest().avpsStructured(), GxHandler.CHARGING_RULE_REMOVE));

        sbb.onEvent(raa("gx-1", 2001L), null);
        assertEquals(RxAfSession.State.TERMINATED, pcrf.afSession("rx-1").orElseThrow().state());
    }

    /**
     * TS 29.214 §4.4.6.1: an IP-CAN session termination aborts the AF session with an Rx ASR
     * (TS 29.214 §5.6.7) before the Gx CCA is sent.
     */
    @Test
    void ccrTerminationAbortsBoundAfSessions() {
        bindIpCanSession();
        sbb.onEvent(rxRequest(RxHandler.AA_CMD, "rx-1", List.of(
                DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true),
                audioMcd())), null);
        sbb.onEvent(raa("gx-1", 2001L), null);
        sent.clear();

        sbb.onEvent(new DiameterRequestEvent("gx-1", PcrfSbb.GX, GxHandler.CCR_CMD, 9L, 10L,
                "pgw.epc.lab", "epc.lab", "pcrf.epc", "epc.lab", Map.of(),
                List.of(DiameterAvp.enum32(GxHandler.CC_REQUEST_TYPE, 3L),
                        DiameterAvp.u32(GxHandler.CC_REQUEST_NUMBER, 1L))), null);

        SendDiameterRequest asr = sent.stream().filter(SendDiameterRequest.class::isInstance)
                .map(SendDiameterRequest.class::cast).findFirst().orElseThrow();
        assertEquals(PcrfSbb.RX, asr.applicationId());
        assertEquals(PcrfSbb.ASR_CMD, asr.commandCode());
        assertEquals("rx-1", asr.sessionId());
        assertEquals(2001L, last().resultCode());
        assertTrue(pcrf.afSession("rx-1").isEmpty(), "AF state is removed with the IP-CAN session");
    }

    /**
     * TS 29.214 §4.4.1 binding plus TS 29.212 §5.6.4 routing: the PCEF route stored
     * on the Gx session is the Destination-Host/Realm of the Rx-triggered RAR.
     */
    @Test
    void gxCcrRouteIsUsedByTheRxRar() {
        sbb.onEvent(req(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(
                GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001",
                GxHandler.CALLED_STATION_ID, "ims",
                GxHandler.FRAMED_IP_ADDRESS, "10.65.0.2",
                GxHandler.CHARGING_ID, "42",
                GxHandler.CC_REQUEST_TYPE, GxHandler.REQ_TYPE_INITIAL,
                GxHandler.CC_REQUEST_NUMBER, "1")), null);

        sbb.onEvent(rxRequest(RxHandler.AA_CMD, "rx-1", List.of(
                DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true),
                audioMcd())), null);

        SendDiameterRequest rar = lastRequest();
        assertEquals("pcef.host", rar.destinationHost());
        assertEquals("epc.mno", rar.destinationRealm());
        RxAfSession af = pcrf.afSession("rx-1").orElseThrow();
        assertEquals("sess-1", af.ipCanSessionId());
        assertEquals(RxAfSession.State.PENDING_INSTALL, af.state());
    }

    @Test
    void cachesSessionAndApplicationOnCmp() {
        sbb.onEvent(req(PcrfSbb.GX, GxHandler.CCR_CMD, Map.of(
                GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001",
                GxHandler.CALLED_STATION_ID, "ims")), null);
        assertEquals("sess-1", sbb.getSessionId());
        assertEquals((Long) PcrfSbb.GX, sbb.getApplicationId());
    }

    private static DiameterAvp child(List<DiameterAvp> avps, int code) {
        for (DiameterAvp a : avps) {
            if (a.code() == code) {
                return a;
            }
        }
        return null;
    }

    private static List<DiameterAvp> children(DiameterAvp avp) {
        return avp.children() == null ? List.of() : avp.children();
    }
}
