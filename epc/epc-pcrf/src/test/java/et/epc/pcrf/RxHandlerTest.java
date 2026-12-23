package et.epc.pcrf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import et.epc.api.QosProfile;
import et.epc.api.diameter.GxAvp;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Rx procedure and policy mapping (3GPP TS 29.214 §§4.4.1, 4.4.2, 4.4.4, 5.3.16,
 * 5.3.18; PCC push over Gx is TS 29.212 §5.6.4).
 */
class RxHandlerTest {

    private static final String IMSI = "001010000000001";
    private static final String UE_IP = "10.65.0.2";

    private static PcrfService pcrf() {
        return PcrfService.withHeapPolicy();
    }

    private static PcrfService withSession() {
        PcrfService pcrf = pcrf();
        pcrf.persistDecision(new GxHandler.GxCcr("gx-1", IMSI, "ims", UE_IP, 42L,
                        GxHandler.REQ_TYPE_INITIAL, 1L, "pgw.epc.lab", "epc.lab", 3L, 1004L),
                PccDecision.empty(QosProfile.pilotDefault()));
        return pcrf;
    }

    private static DiameterAvp u32(int code, long value) {
        return DiameterAvp.u32(code, GxHandler.VENDOR_3GPP, value, true);
    }

    private static DiameterAvp sub(long flowNumber, long flowUsage, Long flowStatus,
                                   Long maxUl, Long maxDl, String... filters) {
        List<DiameterAvp> children = new java.util.ArrayList<>();
        children.add(u32(RxHandler.FLOW_NUMBER, flowNumber));
        if (flowStatus != null) {
            children.add(u32(RxHandler.FLOW_STATUS, flowStatus));
        }
        if (flowUsage != RxHandler.FLOW_USAGE_NO_INFORMATION) {
            children.add(u32(RxHandler.FLOW_USAGE, flowUsage));
        }
        for (String filter : filters) {
            children.add(DiameterAvp.octets(RxHandler.FLOW_DESCRIPTION, GxHandler.VENDOR_3GPP,
                    filter.getBytes(java.nio.charset.StandardCharsets.US_ASCII), true));
        }
        if (maxUl != null) {
            children.add(u32(RxHandler.MAX_REQUESTED_BANDWIDTH_UL, maxUl));
        }
        if (maxDl != null) {
            children.add(u32(RxHandler.MAX_REQUESTED_BANDWIDTH_DL, maxDl));
        }
        return DiameterAvp.grouped3gpp(RxHandler.MEDIA_SUB_COMPONENT, children);
    }

    private static DiameterAvp mcd(long number, long mediaType, long flowStatus,
                                   Long maxUl, Long maxDl, Long rr, Long rs,
                                   DiameterAvp... subs) {
        List<DiameterAvp> children = new java.util.ArrayList<>();
        children.add(u32(RxHandler.MEDIA_COMPONENT_NUMBER, number));
        children.add(u32(RxHandler.MEDIA_TYPE, mediaType));
        children.add(u32(RxHandler.FLOW_STATUS, flowStatus));
        if (maxUl != null) {
            children.add(u32(RxHandler.MAX_REQUESTED_BANDWIDTH_UL, maxUl));
        }
        if (maxDl != null) {
            children.add(u32(RxHandler.MAX_REQUESTED_BANDWIDTH_DL, maxDl));
        }
        if (rr != null) {
            children.add(u32(RxHandler.RR_BANDWIDTH, rr));
        }
        if (rs != null) {
            children.add(u32(RxHandler.RS_BANDWIDTH, rs));
        }
        children.addAll(List.of(subs));
        return DiameterAvp.grouped3gpp(RxHandler.MEDIA_COMPONENT_DESCRIPTION, children);
    }

    private static DiameterAvp audio() {
        return mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED, 64_000L, 64_000L,
                null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));
    }

    private static DiameterRequestEvent aar(DiameterAvp... avps) {
        List<DiameterAvp> all = new java.util.ArrayList<>();
        all.add(DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true));
        all.addAll(List.of(avps));
        return new DiameterRequestEvent("rx-1", RxHandler.APP_ID, RxHandler.AA_CMD, 7L, 8L,
                "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab", "ims.lab", Map.of(), all);
    }

    private static DiameterRequestEvent aarWithRequestType(long type, DiameterAvp... avps) {
        List<DiameterAvp> all = new java.util.ArrayList<>();
        all.add(DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L, new byte[]{10, 65, 0, 2}, true));
        all.addAll(List.of(avps));
        all.add(DiameterAvp.enum32(RxHandler.RX_REQUEST_TYPE, GxHandler.VENDOR_3GPP, type, false));
        return new DiameterRequestEvent("rx-1", RxHandler.APP_ID, RxHandler.AA_CMD, 7L, 8L,
                "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab", "ims.lab", Map.of(), all);
    }

    private static DiameterRequestEvent ipv6Aar(byte[] prefix, long hopByHop) {
        return new DiameterRequestEvent("rx-v6", RxHandler.APP_ID, RxHandler.AA_CMD,
                hopByHop, 8L, "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab", "ims.lab",
                Map.of(), List.of(
                        DiameterAvp.octets(RxHandler.FRAMED_IPV6_PREFIX, 0L, prefix, true), audio()));
    }

    private static byte[] rfcPrefix(String address, int prefixLength) throws Exception {
        byte[] raw = java.net.InetAddress.getByName(address).getAddress();
        int octets = (prefixLength + 7) / 8;
        byte[] value = new byte[2 + Math.max(octets, raw.length)];
        value[0] = 0;
        value[1] = (byte) prefixLength;
        System.arraycopy(raw, 0, value, 2, raw.length);
        if (prefixLength < 128) {
            int whole = prefixLength / 8;
            int partial = prefixLength % 8;
            if (partial != 0) {
                value[2 + whole] &= (byte) (0xff << (8 - partial));
                whole++;
            }
            java.util.Arrays.fill(value, 2 + whole, value.length, (byte) 0);
        }
        return value;
    }

    private static DiameterRequestEvent str(String sessionId) {
        return new DiameterRequestEvent(sessionId, RxHandler.APP_ID, RxHandler.ST_CMD, 11L, 12L,
                "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab", "ims.lab", Map.of(), List.of());
    }

    private static DiameterAnswerEvent raa(String sessionId, long resultCode) {
        return new DiameterAnswerEvent(sessionId, GxHandler.APP_ID, RxHandler.RA_CMD,
                resultCode, 21L, 22L, "pgw.epc.lab", "epc.lab", Map.of(), List.of());
    }

    private static DiameterAvp child(List<DiameterAvp> avps, int code) {
        for (DiameterAvp avp : avps) {
            if (avp != null && avp.code() == code) {
                return avp;
            }
        }
        return null;
    }

    private static List<DiameterAvp> children(DiameterAvp avp) {
        return avp.children() == null ? List.of() : avp.children();
    }

    // --- §5.3.16/5.3.18 parsing and policy --------------------------------

    @Test
    void parseAarReadsTypedServiceInformation() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterRequestEvent request = aarWithRequestType(RxHandler.RX_REQUEST_TYPE_INITIAL,
                audio(),
                u32(RxHandler.SPECIFIC_ACTION, 8L));

        RxAar parsed = handler.parseAar(request);

        assertEquals("rx-1", parsed.sessionId());
        assertEquals(UE_IP, parsed.ueIpv4());
        assertEquals(RxHandler.RX_REQUEST_TYPE_INITIAL, parsed.requestType());
        assertEquals(List.of(8L), parsed.specificActions());
        assertEquals(1, parsed.components().size());
        RxAar.Component component = parsed.components().getFirst();
        assertEquals(1, component.number());
        assertEquals(RxHandler.MEDIA_TYPE_AUDIO, component.mediaType());
        assertEquals(1, component.subComponents().size());
        assertEquals(2, component.subComponents().getFirst().flowDescriptions().size());
    }

    @Test
    void parseAarAcceptsFullIpv6PrefixInRfc3162OctetLayout() throws Exception {
        RxAar parsed = new RxHandler(RxSettings.taskDefaults()).parseAar(
                ipv6Aar(rfcPrefix("2001:db8:1::42", 128), 7L));
        assertNull(parsed.ueIpv4());
        assertEquals("2001:db8:1:0:0:0:0:42/128", parsed.ueIpv6Prefix());
    }

    @Test
    void aarBindsIpv6AddressToOneDurableGxPrefix() throws Exception {
        PcrfService pcrf = pcrf();
        pcrf.persistDecision(new GxHandler.GxCcr("gx-v6", IMSI, "ims", null,
                        "2001:db8:1:0:0:0:0:0/64", 42L, GxHandler.REQ_TYPE_INITIAL, 1L,
                        "pgw.epc.lab", "epc.lab", 3L, 1004L),
                PccDecision.empty(QosProfile.pilotDefault()));
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());

        RxHandler.RxPlan plan = handler.handleAar(ipv6Aar(
                rfcPrefix("2001:db8:1::42", 128), 9L));

        assertTrue(plan.deferred());
        assertEquals("gx-v6", plan.requests().getFirst().sessionId());
        assertEquals("2001:db8:1:0:0:0:0:42/128",
                pcrf.afSession("rx-v6").orElseThrow().ueIpv6Prefix());
    }

    @Test
    void malformedIpv6PrefixGetsInvalidAvpValue() {
        RxHandler handler = new RxHandler(pcrf(), RxSettings.taskDefaults());
        RxHandler.RxPlan plan = handler.handleAar(ipv6Aar(new byte[]{1, (byte) 128, 0}, 9L));
        assertEquals(RxHandler.INVALID_AVP_VALUE, plan.answer().resultCode());
    }

    @Test
    void ambiguousIpv6PrefixBindingFailsClosed() throws Exception {
        PcrfService pcrf = pcrf();
        pcrf.persistDecision(new GxHandler.GxCcr("gx-v6-a", IMSI, "ims", null,
                        "2001:db8:1:0:0:0:0:0/64", 42L, GxHandler.REQ_TYPE_INITIAL, 1L,
                        "pgw-a", "epc.lab", 3L, 1004L), PccDecision.empty(QosProfile.pilotDefault()));
        pcrf.persistDecision(new GxHandler.GxCcr("gx-v6-b", IMSI, "ims", null,
                        "2001:db8:1:0:0:0:0:0/48", 43L, GxHandler.REQ_TYPE_INITIAL, 1L,
                        "pgw-b", "epc.lab", 3L, 1004L), PccDecision.empty(QosProfile.pilotDefault()));

        RxHandler.RxPlan plan = new RxHandler(pcrf, RxSettings.taskDefaults())
                .handleAar(ipv6Aar(rfcPrefix("2001:db8:1::42", 128), 9L));

        assertEquals(RxHandler.IP_CAN_SESSION_NOT_AVAILABLE, experimentalCode(plan.answer()));
        assertTrue(plan.requests().isEmpty());
    }

    /** TS 29.214 §5.3.16: a dynamic audio rule is QCI 1, GBR = MBR from the requested bandwidth. */
    @Test
    void dynamicRulesMapAudioToQci1WithGbrEqualToMbr() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        RxAar parsed = handler.parseAar(aar(audio()));

        List<RxPccRule> rules = handler.dynamicRules(parsed);

        assertEquals(1, rules.size());
        RxPccRule rule = rules.getFirst();
        assertEquals(1, rule.qci());
        assertEquals(64_000L, rule.mbrUlBps());
        assertEquals(64_000L, rule.mbrDlBps());
        assertEquals(64_000L, rule.gbrUlBps());
        assertEquals(64_000L, rule.gbrDlBps());
        assertEquals(RxHandler.FLOW_ENABLED, rule.flowStatus());
        assertEquals(2, rule.flows().size());
        assertEquals(java.util.Set.of(1, 2), rule.flows().stream()
                .map(RxFlow::direction).collect(java.util.stream.Collectors.toSet()));
    }

    /**
     * TS 29.214 §4.4.3: an identified RTCP flow is enabled in both directions.
     * TS 29.213 §6.3 Table 6.3.1: with RR and RS present both rates are RR+RS.
     */
    @Test
    void rtcpSubComponentIsEnabledAndUsesTheClauseRate() {
        RxHandler handler = new RxHandler(new RxSettings(1, 1, true, false, 5_000L, 6_000L));
        DiameterAvp component = mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, 7_000L, 8_000L,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"),
                sub(2, RxHandler.FLOW_USAGE_RTCP, null, 4_000L, 4_500L,
                        "permit in udp from 10.65.0.2 5001 to 10.66.0.5 6001",
                        "permit out udp from 10.66.0.5 6001 to 10.65.0.2 5001"));

        List<RxPccRule> rules = handler.dynamicRules(handler.parseAar(aar(component)));

        assertEquals(2, rules.size());
        RxPccRule rtcp = rules.stream().filter(RxPccRule::rtcp).findFirst().orElseThrow();
        assertEquals(RxHandler.FLOW_ENABLED, rtcp.flowStatus());
        assertEquals(15_000L, rtcp.mbrUlBps());
        assertEquals(15_000L, rtcp.mbrDlBps());
    }

    /** TS 29.213 §6.3 Table 6.3.1: no RR/RS -> 5 % of requested; RR -> MAX[5 %, RR]. */
    @Test
    void rtcpRateWithoutReportRatesIsFivePercentAndWithOneIsTheLarger() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterAvp noReports = mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"),
                sub(2, RxHandler.FLOW_USAGE_RTCP, null, null, null,
                        "permit in udp from 10.65.0.2 5001 to 10.66.0.5 6001",
                        "permit out udp from 10.66.0.5 6001 to 10.65.0.2 5001"));
        DiameterAvp rrOnly = mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, 7_000L, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"),
                sub(2, RxHandler.FLOW_USAGE_RTCP, null, null, null,
                        "permit in udp from 10.65.0.2 5001 to 10.66.0.5 6001",
                        "permit out udp from 10.66.0.5 6001 to 10.65.0.2 5001"));

        RxPccRule five = handler.dynamicRules(handler.parseAar(aar(noReports))).stream()
                .filter(RxPccRule::rtcp).findFirst().orElseThrow();
        RxPccRule larger = handler.dynamicRules(handler.parseAar(aar(rrOnly))).stream()
                .filter(RxPccRule::rtcp).findFirst().orElseThrow();

        assertEquals(3_200L, five.mbrUlBps());
        assertEquals(3_200L, five.mbrDlBps());
        assertEquals(7_000L, larger.mbrUlBps());
        assertEquals(7_000L, larger.mbrDlBps());
    }

    /** TS 29.214 §5.3.18: Media-Sub-Component carries 0*2 Flow-Description, so one is valid. */
    @Test
    void singleFlowDescriptionIsAccepted() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterAvp component = mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000"));

        List<RxPccRule> rules = handler.dynamicRules(handler.parseAar(aar(component)));

        assertEquals(1, rules.getFirst().flows().size());
    }

    @Test
    void unknownMediaTypeIsInvalidServiceInformation() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterAvp video = mcd(1, 5L, RxHandler.FLOW_ENABLED, 64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));

        RxHandler.RxFailure failure = assertThrows(RxHandler.RxFailure.class,
                () -> handler.dynamicRules(handler.parseAar(aar(video))));
        assertEquals(RxHandler.INVALID_SERVICE_INFORMATION, failure.resultCode());
    }

    /** TS 29.214 §5.3.8 restrictions are reported as FILTER_RESTRICTIONS (5062). */
    @Test
    void filterRestrictionIs5062() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterAvp bad = mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000-5010 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));

        RxHandler.RxFailure failure = assertThrows(RxHandler.RxFailure.class,
                () -> handler.dynamicRules(handler.parseAar(aar(bad))));
        assertEquals(RxHandler.FILTER_RESTRICTIONS, failure.resultCode());
    }

    // --- §4.4.1 AAR, §4.4.2 update, §4.4.4 STR ----------------------------

    /** TS 29.214 §4.4.1: failed binding -> AAA Experimental IP-CAN_SESSION_NOT_AVAILABLE. */
    @Test
    void aarWithoutIpCanSessionAnswers5065() {
        RxHandler handler = new RxHandler(pcrf(), RxSettings.taskDefaults());

        RxHandler.RxPlan plan = handler.handleAar(aar(audio()));

        assertEquals(5065L, experimentalCode(plan.answer()));
        assertEquals(0L, plan.answer().resultCode(), "Experimental-Result replaces Result-Code");
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void aarPushesGxRarAndDefersAaaUntilRaa() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());

        RxHandler.RxPlan plan = handler.handleAar(aar(audio()));

        assertTrue(plan.deferred());
        assertEquals(1, plan.requests().size());
        SendDiameterRequest rar = plan.requests().getFirst();
        assertEquals("gx-1", rar.sessionId());
        assertEquals(GxHandler.APP_ID, rar.applicationId());
        assertEquals(RxHandler.RA_CMD, rar.commandCode());
        assertEquals("pgw.epc.lab", rar.destinationHost());
        List<DiameterAvp> body = rar.avpsStructured();
        assertEquals(GxHandler.APP_ID, child(body, RxHandler.AUTH_APPLICATION_ID).asUnsigned32());
        assertEquals(0L, child(body, GxHandler.RE_AUTH_REQUEST_TYPE).asUnsigned32());
        DiameterAvp install = child(body, GxHandler.CHARGING_RULE_INSTALL);
        assertNotNull(install);
        DiameterAvp definition = child(children(install), GxHandler.CHARGING_RULE_DEFINITION);
        assertNotNull(definition);
        assertEquals(1L, child(children(child(children(definition),
                GxHandler.QOS_INFORMATION)), GxHandler.QOS_CLASS_IDENTIFIER).asUnsigned32());

        RxHandler.RxPlan completed = handler.onGxAnswer(raa("gx-1", 2001L));

        assertNotNull(completed);
        assertEquals(2001L, completed.answer().resultCode());
        assertEquals(RxAfSession.State.BOUND,
                pcrf.afSession("rx-1").orElseThrow().state());
    }

    @Test
    void pgwRefusalIsRequestedServiceNotAuthorized() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));

        RxHandler.RxPlan completed = handler.onGxAnswer(raa("gx-1", 5012L));

        assertEquals(5063L, experimentalCode(completed.answer()));
        assertEquals(RxAfSession.State.FAILED,
                pcrf.afSession("rx-1").orElseThrow().state());
    }

    @Test
    void pgwTimeoutIsTemporaryFailure() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));

        RxHandler.RxPlan completed = handler.onGxTimeout(
                new DiameterTimeoutEvent("gx-1", GxHandler.APP_ID, RxHandler.RA_CMD));

        assertEquals(4261L, experimentalCode(completed.answer()));
        assertEquals(RxAfSession.State.FAILED,
                pcrf.afSession("rx-1").orElseThrow().state());
    }

    @Test
    void lateRaaIsNotClaimed() {
        RxHandler handler = new RxHandler(withSession(), RxSettings.taskDefaults());
        assertNull(handler.onGxAnswer(raa("gx-1", 2001L)));
        assertNull(handler.onGxTimeout(
                new DiameterTimeoutEvent("gx-1", GxHandler.APP_ID, RxHandler.RA_CMD)));
    }

    /** TS 29.214 §4.4.2: an update for an unknown AF session may be 5002. */
    @Test
    void updateWithoutAfSessionIsUnknownSession() {
        RxHandler handler = new RxHandler(withSession(), RxSettings.taskDefaults());

        RxHandler.RxPlan plan = handler.handleAar(
                aarWithRequestType(RxHandler.RX_REQUEST_TYPE_UPDATE, audio()));

        assertEquals(5002L, plan.answer().resultCode());
        assertTrue(plan.requests().isEmpty());
    }

    /** TS 29.214 §4.4.4: STA first, then Charging-Rule-Remove over Gx. */
    @Test
    void strAnswersStaThenRemovesRules() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));
        handler.onGxAnswer(raa("gx-1", 2001L));

        RxHandler.RxPlan plan = handler.handleStr(str("rx-1"));

        assertEquals(2001L, plan.answer().resultCode());
        assertEquals(1, plan.requests().size());
        DiameterAvp remove = child(plan.requests().getFirst().avpsStructured(),
                GxHandler.CHARGING_RULE_REMOVE);
        assertNotNull(remove);
        assertFalse(children(remove).isEmpty());

        handler.onGxAnswer(raa("gx-1", 2001L));
        assertEquals(RxAfSession.State.TERMINATED,
                pcrf.afSession("rx-1").orElseThrow().state());
    }

    @Test
    void strForUnknownSessionIs5002() {
        RxHandler handler = new RxHandler(withSession(), RxSettings.taskDefaults());
        assertEquals(5002L, handler.handleStr(str("rx-missing")).answer().resultCode());
    }

    @Test
    void secondAarIsQueuedBehindTheOutstandingRar() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));
        DiameterRequestEvent second = new DiameterRequestEvent("rx-2", RxHandler.APP_ID,
                RxHandler.AA_CMD, 9L, 10L, "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab",
                "ims.lab", Map.of(), List.of(
                        DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L,
                                new byte[]{10, 65, 0, 2}, true),
                        audio()));

        RxHandler.RxPlan queued = handler.handleAar(second);

        // One outstanding Gx RAR per IP-CAN session (TS 29.212 §5.6.4): the second AF
        // procedure waits, and its AAA stays pending so a failed install cannot be
        // reported as success.
        assertTrue(queued.deferred());
        assertTrue(queued.requests().isEmpty());

        RxHandler.RxPlan afterRaa = handler.onGxAnswer(raa("gx-1", 2001L));
        assertEquals(1, afterRaa.requests().size());
        assertEquals("rx-2", pcrf.gxRar("gx-1").orElseThrow().afSessionId());
        assertEquals(RxAfSession.State.PENDING_INSTALL,
                pcrf.afSession("rx-2").orElseThrow().state());
    }

    // --- failed Gx provisioning -> Rx failure RAR (TS 29.214 §4.4.1 line 1012) --

    private static DiameterAnswerEvent gxRaa(String sessionId, long resultCode,
                                             DiameterAvp... avps) {
        return new DiameterAnswerEvent(sessionId, GxHandler.APP_ID, RxHandler.RA_CMD,
                resultCode, 21L, 22L, "pgw.epc.lab", "epc.lab", Map.of(), List.of(avps));
    }

    private static DiameterAnswerEvent rxRaa(String sessionId, long resultCode) {
        return new DiameterAnswerEvent(sessionId, RxHandler.APP_ID, RxHandler.RA_CMD,
                resultCode, 31L, 32L, "pcscf.ims.lab", "ims.lab", Map.of(), List.of());
    }

    private static DiameterTimeoutEvent rxRaaTimeout(String sessionId) {
        return new DiameterTimeoutEvent(sessionId, RxHandler.APP_ID, RxHandler.RA_CMD);
    }

    private static DiameterAvp chargingRuleReport(String ruleName, Long contentVersion,
                                                  long failureCode) {
        List<DiameterAvp> children = new java.util.ArrayList<>();
        children.add(DiameterAvp.enum32(GxHandler.RULE_FAILURE_CODE,
                GxHandler.VENDOR_3GPP, failureCode, true));
        children.add(DiameterAvp.utf8(GxHandler.CHARGING_RULE_NAME, GxHandler.VENDOR_3GPP,
                ruleName, true));
        if (contentVersion != null) {
            children.add(GxHandler.u64Vendor(RxHandler.CONTENT_VERSION, contentVersion));
        }
        return DiameterAvp.grouped3gpp(GxHandler.CHARGING_RULE_REPORT, children);
    }

    private static long u64(DiameterAvp avp) {
        return (Long) avp.value();
    }

    private static DiameterAvp withContentVersion(DiameterAvp component, long version) {
        List<DiameterAvp> body = new java.util.ArrayList<>(children(component));
        body.add(GxHandler.u64Vendor(RxHandler.CONTENT_VERSION, version));
        return DiameterAvp.grouped3gpp(RxHandler.MEDIA_COMPONENT_DESCRIPTION, body);
    }

    @Test
    void installFailureSendsFailureRarAndCompletesWithDeferredAaaOnce() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));

        RxHandler.RxPlan failed = handler.onGxAnswer(gxRaa("gx-1", 5012L));

        assertNotNull(failed);
        assertNull(failed.answer(),
                "the AAR is not answered before the AF acknowledges the failure RAR");
        SendDiameterRequest rar = failed.requests().getFirst();
        assertEquals(RxHandler.APP_ID, rar.applicationId());
        assertEquals(RxHandler.RA_CMD, rar.commandCode());
        assertEquals("rx-1", rar.sessionId());
        assertEquals("pcscf.ims.lab", rar.destinationHost());
        List<DiameterAvp> body = rar.avpsStructured();
        DiameterAvp action = child(body, RxHandler.SPECIFIC_ACTION);
        assertEquals(GxHandler.VENDOR_3GPP, action.vendorId());
        assertTrue(action.mandatory());
        assertEquals(RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION,
                action.asUnsigned32());
        DiameterAvp flows = child(body, RxHandler.FLOWS);
        assertNotNull(flows);
        assertEquals(GxHandler.VENDOR_3GPP, flows.vendorId());
        assertTrue(flows.mandatory());
        assertEquals(1L, child(children(flows), RxHandler.MEDIA_COMPONENT_NUMBER).asUnsigned32());
        assertEquals(1L, child(children(flows), RxHandler.FLOW_NUMBER).asUnsigned32());

        RxHandler.RxPlan completed = handler.onRxRaa(rxRaa("rx-1", 2001L));

        assertNotNull(completed);
        assertEquals(RxHandler.REQUESTED_SERVICE_NOT_AUTHORIZED,
                experimentalCode(completed.answer()));
        assertNull(handler.onRxRaa(rxRaa("rx-1", 2001L)),
                "a duplicate RAA completes nothing");
        assertEquals(RxAfSession.State.FAILED, pcrf.afSession("rx-1").orElseThrow().state());
    }

    @Test
    void resourceFailureReportCarriesFlowNumbersAndContentVersion() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        DiameterAvp component = withContentVersion(mcd(1, RxHandler.MEDIA_TYPE_AUDIO,
                RxHandler.FLOW_ENABLED, 64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000")), 7L);
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), component));
        String rule = RxHandler.ruleName("rx-1", 1, 1, false);

        RxHandler.RxPlan plan = handler.onGxAnswer(gxRaa("gx-1", 2001L,
                chargingRuleReport(rule, 7L, RxHandler.RESOURCE_ALLOCATION_FAILURE)));

        SendDiameterRequest rar = plan.requests().getFirst();
        DiameterAvp flows = child(rar.avpsStructured(), RxHandler.FLOWS);
        assertEquals(1L, child(children(flows), RxHandler.FLOW_NUMBER).asUnsigned32());
        assertEquals(7L, u64(child(children(flows), RxHandler.CONTENT_VERSION)));
        assertNull(plan.answer());
    }

    /**
     * TS 29.214 Table 5.3.0.1 (Content-Version row): the Rx RAR's Content-Version is emitted
     * with the V-bit set and the M-bit clear (Must V / Must not M).
     */
    @Test
    void rxRarContentVersionEmitsVSetAndMClear() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        DiameterAvp component = withContentVersion(mcd(1, RxHandler.MEDIA_TYPE_AUDIO,
                RxHandler.FLOW_ENABLED, 64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000")), 7L);
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), component));
        String rule = RxHandler.ruleName("rx-1", 1, 1, false);

        RxHandler.RxPlan plan = handler.onGxAnswer(gxRaa("gx-1", 2001L,
                chargingRuleReport(rule, 7L, RxHandler.RESOURCE_ALLOCATION_FAILURE)));

        DiameterAvp flows = child(plan.requests().getFirst().avpsStructured(), RxHandler.FLOWS);
        DiameterAvp cv = child(children(flows), RxHandler.CONTENT_VERSION);
        assertNotNull(cv, "the RAR carries the Content-Version");
        assertEquals(GxHandler.VENDOR_3GPP, cv.vendorId(), "V-bit must be set (vendor AVP)");
        assertFalse(cv.mandatory(), "M-bit must be clear");
    }

    /**
     * TS 29.214 Table 5.3.0.1 (Content-Version row): an M-set Content-Version is refused as
     * DIAMETER_INVALID_AVP_VALUE, never accepted.
     */
    @Test
    void mSetContentVersionIsRejected() {
        RxHandler handler = new RxHandler(pcrf(), RxSettings.taskDefaults());
        byte[] raw = java.nio.ByteBuffer.allocate(8).putLong(7L).array();
        DiameterAvp mset = DiameterAvp.received(RxHandler.CONTENT_VERSION, GxHandler.VENDOR_3GPP,
                true, DiameterAvp.Type.UNSIGNED64, 7L, raw);
        List<DiameterAvp> body = new java.util.ArrayList<>(children(audio()));
        body.add(mset);
        DiameterAvp component = DiameterAvp.grouped3gpp(RxHandler.MEDIA_COMPONENT_DESCRIPTION, body);

        RxHandler.RxPlan plan = handler.handleAar(aar(component));

        assertEquals(RxHandler.INVALID_AVP_VALUE, plan.answer().resultCode());
    }

    /**
     * TS 29.214 §4.4.1 line 1012: the failure RAR is only sent "if requested by the AF";
     * without the Specific-Action subscription the single AAA carries the outcome.
     */
    @Test
    void noFailureRarWithoutTheAfSubscription() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));

        RxHandler.RxPlan failed = handler.onGxAnswer(gxRaa("gx-1", 5012L));

        assertTrue(failed.requests().isEmpty(), "no RAR was requested");
        assertEquals(RxHandler.REQUESTED_SERVICE_NOT_AUTHORIZED,
                experimentalCode(failed.answer()));
    }

    /** TS 29.214 §5.6.3: the Rx RAR carries Specific-Action, never Re-Auth-Request-Type. */
    @Test
    void failureRarCarriesSpecificActionAndNoReAuthRequestType() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));

        SendDiameterRequest rar = handler.onGxAnswer(gxRaa("gx-1", 5012L)).requests().getFirst();

        assertEquals(RxHandler.APP_ID, rar.applicationId());
        assertEquals(RxHandler.RA_CMD, rar.commandCode());
        List<DiameterAvp> body = rar.avpsStructured();
        assertEquals(RxHandler.APP_ID, child(body, RxHandler.AUTH_APPLICATION_ID).asUnsigned32());
        DiameterAvp action = child(body, RxHandler.SPECIFIC_ACTION);
        assertEquals(GxHandler.VENDOR_3GPP, action.vendorId());
        assertTrue(action.mandatory());
        assertEquals(DiameterAvp.Type.ENUMERATED32, action.type());
        assertEquals(9L, action.asUnsigned32());
        assertNull(child(body, RxHandler.RE_AUTH_REQUEST_TYPE));
    }

    /** A RAR followed by its RAA and a late timeout completes the AF operation exactly once. */
    @Test
    void raaAndLateTimeoutCompleteTheNotificationOnce() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));
        handler.onGxAnswer(gxRaa("gx-1", 5012L));

        assertNotNull(handler.onRxRaa(rxRaa("rx-1", 2001L)));
        assertNull(handler.onRxRaaTimeout(rxRaaTimeout("rx-1")));
    }

    /** TS 29.214 §4.4.2: the AF must wait for the answer to the PCRF-initiated RAR. */
    @Test
    void aarWhileTheFailureRarIsOutstandingIsRefused() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));
        handler.onGxAnswer(gxRaa("gx-1", 5012L));

        RxHandler.RxPlan second = handler.handleAar(
                aarWithRequestType(RxHandler.RX_REQUEST_TYPE_UPDATE, audio()));

        assertEquals(RxHandler.UNABLE_TO_COMPLY, second.answer().resultCode());
        assertTrue(second.requests().isEmpty());
    }

    @Test
    void resourceFailureForAnOlderContentVersionDoesNotNotify() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        DiameterAvp component = mcd(1, RxHandler.MEDIA_TYPE_AUDIO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));
        component = DiameterAvp.grouped3gpp(RxHandler.MEDIA_COMPONENT_DESCRIPTION,
                new java.util.ArrayList<>(children(component)) {{
                    add(GxHandler.u64Vendor(RxHandler.CONTENT_VERSION, 7L));
                }});
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), component));
        String rule = RxHandler.ruleName("rx-1", 1, 1, false);

        RxHandler.RxPlan plan = handler.onGxAnswer(gxRaa("gx-1", 2001L,
                chargingRuleReport(rule, 6L, RxHandler.RESOURCE_ALLOCATION_FAILURE)));

        assertNotNull(plan.answer(), "an old version is not the current rule");
        assertEquals(RxHandler.REQUESTED_SERVICE_NOT_AUTHORIZED,
                experimentalCode(plan.answer()));
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void gxTimeoutSendsFailureRarWithEveryFlowAndThenAaa() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));

        RxHandler.RxPlan timedOut = handler.onGxTimeout(
                new DiameterTimeoutEvent("gx-1", GxHandler.APP_ID, RxHandler.RA_CMD));

        assertNotNull(timedOut);
        assertNull(timedOut.answer());
        DiameterAvp flows = child(timedOut.requests().getFirst().avpsStructured(),
                RxHandler.FLOWS);
        assertEquals(1L, child(children(flows), RxHandler.FLOW_NUMBER).asUnsigned32());

        RxHandler.RxPlan completed = handler.onRxRaaTimeout(rxRaaTimeout("rx-1"));
        assertNotNull(completed);
        assertEquals(RxHandler.TEMPORARILY_NOT_AUTHORIZED,
                experimentalCode(completed.answer()));
        assertNull(handler.onRxRaaTimeout(rxRaaTimeout("rx-1")),
                "the timeout completes nothing twice");
    }

    @Test
    void raaErrorStillCompletesTheDeferredAaaOnce() {
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));
        handler.onGxAnswer(gxRaa("gx-1", 5012L));

        RxHandler.RxPlan completed = handler.onRxRaa(rxRaa("rx-1", 5012L));

        assertNotNull(completed);
        assertEquals(RxHandler.REQUESTED_SERVICE_NOT_AUTHORIZED,
                experimentalCode(completed.answer()));
        assertEquals(RxAfSession.State.FAILED, pcrf.afSession("rx-1").orElseThrow().state());
    }

    @Test
    void anotherHandlerInstanceCompletesTheNotificationFromTheStore() {
        PcrfService pcrf = withSessionAndAnci(gxAnci(new byte[]{4, 2}));
        new RxHandler(pcrf, RxSettings.taskDefaults())
                .handleAar(aar(u32(RxHandler.SPECIFIC_ACTION,
                        RxHandler.SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION), audio()));
        new RxHandler(pcrf, RxSettings.taskDefaults()).onGxAnswer(gxRaa("gx-1", 5012L));

        RxHandler recovered = new RxHandler(pcrf, RxSettings.taskDefaults());
        RxHandler.RxPlan completed = recovered.onRxRaa(rxRaa("rx-1", 2001L));

        assertNotNull(completed);
        assertNotNull(completed.answer());
        // Recovered from the store: the AAA still carries the IP-CAN session's ANcI.
        DiameterAvp identifier = anci(completed.answer().avpsStructured());
        assertNotNull(identifier);
        assertNull(recovered.onRxRaa(rxRaa("rx-1", 2001L)));
    }

    // --- Access-Network-Charging-Identifier in AAA (TS 29.214 §4.4.1, §5.3.3) ---

    private static DiameterAvp anci(List<DiameterAvp> aaaBody) {
        return child(aaaBody, RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER);
    }

    /** Gx Access-Network-Charging-Identifier-Gx (TS 29.212 §5.3.22) as the PCEF sends it. */
    private static DiameterAvp gxAnci(byte[] value, String... ruleNames) {
        List<DiameterAvp> children = new java.util.ArrayList<>();
        children.add(DiameterAvp.octets(RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                GxHandler.VENDOR_3GPP, value, true));
        for (String ruleName : ruleNames) {
            children.add(DiameterAvp.utf8(GxHandler.CHARGING_RULE_NAME, GxHandler.VENDOR_3GPP,
                    ruleName, true));
        }
        return DiameterAvp.grouped3gpp(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, children);
    }

    /** Persist one Gx session, parsing its 1022 through the production Gx parser. */
    private static PcrfService withSessionAndAnci(DiameterAvp... identifiers) {
        PcrfService pcrf = pcrf();
        GxHandler.GxCcr parsed = GxHandler.GxCcr.parse(
                Map.of(GxHandler.SUBSCRIPTION_ID_DATA, IMSI, GxHandler.CALLED_STATION_ID, "ims",
                        GxHandler.FRAMED_IP_ADDRESS, UE_IP, GxHandler.CHARGING_ID, "42",
                        GxHandler.CC_REQUEST_TYPE, GxHandler.REQ_TYPE_INITIAL,
                        GxHandler.CC_REQUEST_NUMBER, "1"),
                List.of(identifiers), "gx-1", "pgw.epc.lab", "epc.lab");
        pcrf.persistDecision(parsed, PccDecision.empty(QosProfile.pilotDefault()));
        return pcrf;
    }

    @Test
    void initialAaaCarriesTheGxAccessNetworkChargingIdentifier() {
        PcrfService pcrf = withSessionAndAnci(gxAnci(new byte[]{(byte) 0xde, (byte) 0xad, 0, 1}));
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));

        SendDiameterAnswer aaa = handler.onGxAnswer(gxRaa("gx-1", 2001L)).answer();

        DiameterAvp identifier = anci(aaa.avpsStructured());
        assertNotNull(identifier);
        assertEquals(GxHandler.VENDOR_3GPP, identifier.vendorId());
        assertTrue(identifier.mandatory());
        assertEquals(DiameterAvp.Type.GROUPED, identifier.type());
        DiameterAvp value = child(children(identifier),
                RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE);
        assertEquals(GxHandler.VENDOR_3GPP, value.vendorId());
        assertTrue(value.mandatory());
        assertEquals(DiameterAvp.Type.OCTET_STRING, value.type());
        // The octets of the received 1022 value, not the four octets of 3GPP-Charging-Id (42).
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new byte[]{(byte) 0xde, (byte) 0xad, 0, 1}, value.asOctets());
        assertNull(child(children(identifier), RxHandler.FLOWS),
                "without Flows the identifier applies to all flows");
        assertNull(child(aaa.avpsStructured(), GxAvp.CHARGING_ID_3GPP),
                "ANcI is not the Gx 3GPP-Charging-Id AVP");
    }

    @Test
    void updateAaaCarriesAccessNetworkChargingIdentifier() throws Exception {
        PcrfService pcrf = withSessionAndAnci(gxAnci(new byte[]{1, 2, 3, 4}));
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));
        handler.onGxAnswer(gxRaa("gx-1", 2001L));

        handler.handleAar(aarWithRequestType(RxHandler.RX_REQUEST_TYPE_UPDATE, audio()));
        SendDiameterAnswer aaa = handler.onGxAnswer(gxRaa("gx-1", 2001L)).answer();

        assertNotNull(anci(aaa.avpsStructured()));
    }

    @Test
    void aCcrUpdateWithoutAnIdentifierKeepsTheBoundOne() {
        PcrfService pcrf = withSessionAndAnci(gxAnci(new byte[]{7, 7}));
        pcrf.persistDecision(new GxHandler.GxCcr("gx-1", IMSI, "ims", UE_IP, 0L,
                        GxHandler.REQ_TYPE_UPDATE, 2L, "pgw.epc.lab", "epc.lab", 3L, 1004L),
                PccDecision.empty(QosProfile.pilotDefault()));
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));

        SendDiameterAnswer aaa = handler.onGxAnswer(gxRaa("gx-1", 2001L)).answer();

        DiameterAvp value = child(children(anci(aaa.avpsStructured())),
                RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE);
        org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[]{7, 7}, value.asOctets());
    }

    @Test
    void aaaOmitsAnUnavailableChargingIdentifier() {
        // The IP-CAN session has a 3GPP-Charging-Id (42) but never received a 1022.
        PcrfService pcrf = withSession();
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(audio()));

        SendDiameterAnswer aaa = handler.onGxAnswer(gxRaa("gx-1", 2001L)).answer();

        assertNull(anci(aaa.avpsStructured()), "no identifier is invented when none is available");
    }

    @Test
    void anIdentifierScopedToARuleCarriesFlowsForThatRule() {
        DiameterAvp component = withContentVersion(mcd(1, RxHandler.MEDIA_TYPE_AUDIO,
                RxHandler.FLOW_ENABLED, 64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000")), 7L);
        String rule = RxHandler.ruleName("rx-1", 1, 1, false);
        PcrfService pcrf = withSessionAndAnci(gxAnci(new byte[]{9, 9}, rule));
        RxHandler handler = new RxHandler(pcrf, RxSettings.taskDefaults());
        handler.handleAar(aar(component));

        SendDiameterAnswer aaa = handler.onGxAnswer(gxRaa("gx-1", 2001L)).answer();

        DiameterAvp identifier = anci(aaa.avpsStructured());
        DiameterAvp flows = child(children(identifier), RxHandler.FLOWS);
        assertNotNull(flows);
        assertEquals(1L, child(children(flows), RxHandler.MEDIA_COMPONENT_NUMBER).asUnsigned32());
        assertEquals(1L, child(children(flows), RxHandler.FLOW_NUMBER).asUnsigned32());
        assertEquals(7L, u64(child(children(flows), RxHandler.CONTENT_VERSION)));
    }

    // --- IPv6 binding (TS 29.214 §4.4.1 line 956, RFC 3162 §2.3) ---------------

    @Test
    void bothAddressFamiliesMustBindToOneIpCanSession() throws Exception {
        PcrfService pcrf = pcrf();
        pcrf.persistDecision(new GxHandler.GxCcr("gx-both", IMSI, "ims", UE_IP,
                        "2001:db8:1:0:0:0:0:0/64", 42L, GxHandler.REQ_TYPE_INITIAL, 1L,
                        "pgw.epc.lab", "epc.lab", 3L, 1004L),
                PccDecision.empty(QosProfile.pilotDefault()));
        DiameterRequestEvent both = new DiameterRequestEvent("rx-both", RxHandler.APP_ID,
                RxHandler.AA_CMD, 9L, 10L, "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab",
                "ims.lab", Map.of(), List.of(
                        DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L,
                                new byte[]{10, 65, 0, 2}, true),
                        DiameterAvp.octets(RxHandler.FRAMED_IPV6_PREFIX, 0L,
                                rfcPrefix("2001:db8:1::42", 128), true), audio()));

        RxHandler.RxPlan plan = new RxHandler(pcrf, RxSettings.taskDefaults())
                .handleAar(both);

        assertTrue(plan.deferred());
        assertEquals("gx-both", plan.requests().getFirst().sessionId());
    }

    @Test
    void ambiguousDualStackBindingFailsClosed() throws Exception {
        PcrfService pcrf = pcrf();
        pcrf.persistDecision(new GxHandler.GxCcr("gx-v4", IMSI, "ims", UE_IP, 42L,
                        GxHandler.REQ_TYPE_INITIAL, 1L, "pgw-a", "epc.lab", 3L, 1004L),
                PccDecision.empty(QosProfile.pilotDefault()));
        pcrf.persistDecision(new GxHandler.GxCcr("gx-v6", IMSI, "ims", null,
                        "2001:db8:1:0:0:0:0:0/64", 43L, GxHandler.REQ_TYPE_INITIAL, 1L,
                        "pgw-b", "epc.lab", 3L, 1004L),
                PccDecision.empty(QosProfile.pilotDefault()));
        DiameterRequestEvent both = new DiameterRequestEvent("rx-both", RxHandler.APP_ID,
                RxHandler.AA_CMD, 9L, 10L, "pcscf.ims.lab", "ims.lab", "pcrf.ims.lab",
                "ims.lab", Map.of(), List.of(
                        DiameterAvp.octets(RxHandler.FRAMED_IP_ADDRESS, 0L,
                                new byte[]{10, 65, 0, 2}, true),
                        DiameterAvp.octets(RxHandler.FRAMED_IPV6_PREFIX, 0L,
                                rfcPrefix("2001:db8:1::42", 128), true), audio()));

        RxHandler.RxPlan plan = new RxHandler(pcrf, RxSettings.taskDefaults())
                .handleAar(both);

        assertEquals(RxHandler.IP_CAN_SESSION_NOT_AVAILABLE, experimentalCode(plan.answer()));
        assertTrue(plan.requests().isEmpty());
    }

    // --- video (TS 29.213 §6.3 Table 6.3.1) -------------------------------

    @Test
    void videoIsQci2ConversationalAndQci4StreamingOnly() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterAvp conversational = mcd(1, RxHandler.MEDIA_TYPE_VIDEO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));
        DiameterAvp streaming = mcd(1, RxHandler.MEDIA_TYPE_VIDEO, RxHandler.FLOW_ENABLED,
                64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));

        assertEquals(2, handler.dynamicRules(handler.parseAar(aar(conversational)))
                .getFirst().qci());
        assertEquals(4, handler.dynamicRules(handler.parseAar(aar(streaming)))
                .getFirst().qci());
    }

    @Test
    void audioRegressionKeepsQci1ForAOneWayFlow() {
        RxHandler handler = new RxHandler(RxSettings.taskDefaults());
        DiameterAvp streamingAudio = mcd(1, RxHandler.MEDIA_TYPE_AUDIO,
                RxHandler.FLOW_ENABLED, 64_000L, 64_000L, null, null,
                sub(1, RxHandler.FLOW_USAGE_NO_INFORMATION, null, null, null,
                        "permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000"));

        assertEquals(1, handler.dynamicRules(handler.parseAar(aar(streamingAudio)))
                .getFirst().qci());
    }

    private static long experimentalCode(SendDiameterAnswer answer) {
        DiameterAvp experimental = child(answer.avpsStructured(), RxHandler.EXPERIMENTAL_RESULT);
        assertNotNull(experimental, "expected Experimental-Result");
        DiameterAvp code = child(children(experimental), RxHandler.EXPERIMENTAL_RESULT_CODE);
        return code.asUnsigned32();
    }
}
