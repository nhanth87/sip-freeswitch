package et.epc.pcrf;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import et.epc.api.QosProfile;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GxHandlerTest {

    private static PcrfService pcrfWith(List<PccRule> rules) {
        PolicyRepository repo = new PolicyRepository() {
            @Override public List<PccRule> loadRules(String imsi, String apn) {
                return rules;
            }
            @Override public void upsertIpCanSession(String s, String i, String a, String u, long c, String j) {
            }
        };
        return new PcrfService(new HeapPccCache(repo), repo);
    }

    @Test
    void parsesCcrFromFlatAvps() {
        Map<Integer, String> in = new HashMap<>();
        in.put(GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001");
        in.put(GxHandler.CALLED_STATION_ID, "ims");
        in.put(GxHandler.FRAMED_IP_ADDRESS, "10.65.0.2");
        in.put(GxHandler.CHARGING_ID, "42");
        in.put(GxHandler.CC_REQUEST_TYPE, GxHandler.REQ_TYPE_INITIAL);
        in.put(GxHandler.CC_REQUEST_NUMBER, "1");

        GxHandler.GxCcr ccr = GxHandler.GxCcr.parse(in, "gx-session-1");
        assertEquals("gx-session-1", ccr.sessionId());
        assertEquals("001010000000001", ccr.imsi());
        assertEquals("ims", ccr.apn());
        assertEquals("10.65.0.2", ccr.framedIp());
        assertEquals(42L, ccr.chargingId());
        assertEquals("1", ccr.requestType());
        assertEquals(1L, ccr.ccRequestNumber());
    }

    @Test
    void parsesFramedIpv6PrefixAsItsOwnFamily() throws Exception {
        byte[] value = {0, 64, 0x20, 0x01, 0x0d, (byte) 0xb8, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        DiameterAvp prefix = DiameterAvp.octets(GxHandler.FRAMED_IPV6_PREFIX, 0L, value, true);
        GxHandler.GxCcr ccr = GxHandler.GxCcr.parse(Map.of(
                        GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001",
                        GxHandler.CALLED_STATION_ID, "ims"), List.of(prefix), "gx-v6");
        assertEquals(null, ccr.framedIp());
        assertEquals("2001:db8:1:0:0:0:0:0/64", ccr.framedIpv6Prefix());
    }

    /**
     * TS 29.212 §5.3.22: Access-Network-Charging-Identifier-Gx is parsed as its own value
     * (503 octets + scoped rule names), never from the 3GPP-Charging-Id.
     */
    @Test
    void parsesAccessNetworkChargingIdentifierGx() {
        DiameterAvp identifier = DiameterAvp.grouped3gpp(
                GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, List.of(
                        DiameterAvp.octets(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                                GxHandler.VENDOR_3GPP, new byte[]{0x0a, 0x0b}, true),
                        DiameterAvp.utf8(GxHandler.CHARGING_RULE_NAME, GxHandler.VENDOR_3GPP,
                                "rx-m1-f1-rtp", true)));

        GxHandler.GxCcr ccr = GxHandler.GxCcr.parse(Map.of(
                        GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001",
                        GxHandler.CALLED_STATION_ID, "ims",
                        GxHandler.CHARGING_ID, "42"),
                List.of(identifier), "gx-1");

        assertEquals("0a0b#rx-m1-f1-rtp", ccr.anChargingIdentifier());
        assertEquals(42L, ccr.chargingId(), "the 3GPP-Charging-Id is a different AVP");
    }

    @Test
    void ccaEncodesInstallDefaultBearerAndUsageMonitor() {
        GxHandler handler = new GxHandler(pcrfWith(List.of(PccRule.imsSignalQci5())));
        Map<Integer, String> in = new HashMap<>();
        in.put(GxHandler.SUBSCRIPTION_ID_DATA, "001010000000001");
        in.put(GxHandler.CALLED_STATION_ID, "ims");
        Map<Integer, String> cca = handler.handleCcr(in, "gx-a");

        assertEquals(GxHandler.RESULT_SUCCESS, cca.get(GxHandler.RESULT_CODE));
        String install = cca.get(GxHandler.CHARGING_RULE_INSTALL);
        assertTrue(install.contains("name=ims-signal-qci5"));
        assertTrue(install.contains("qci=5"));
        String qos = cca.get(GxHandler.DEFAULT_EPS_BEARER_QOS);
        assertTrue(qos.contains("qci=5"));
        String um = cca.get(GxHandler.USAGE_MONITORING_INFORMATION);
        assertTrue(um.contains("key=pilot-volume"));
        assertTrue(um.contains("threshold=1000000000"));
    }

    @Test
    void missingImsiFailsClosedWithUserUnknown() {
        GxHandler handler = new GxHandler(pcrfWith(List.of(PccRule.imsSignalQci5())));
        Map<Integer, String> cca = handler.handleCcr(Map.of(), "gx-missing");
        assertEquals(GxHandler.RESULT_USER_UNKNOWN, cca.get(GxHandler.RESULT_CODE));
    }

    @Test
    void encodeRuleIsDeterministic() {
        String s = GxHandler.encodeRule(PccRule.imsVoiceQci1());
        assertEquals("name=ims-voice-qci1;qci=1;arp=1,1,0;mbr=512000000,512000000;"
                + "gbr=512000000,512000000;ratingGroup=-;serviceId=ims-rtp;"
                + "flow=permit out udp from any to any;gating=true", s);
    }

    @Test
    void decisionJsonRoundTripsExpectedFragments() {
        PccDecision d = new PccDecision(List.of(PccRule.imsSignalQci5()), 1_000_000_000L,
                et.epc.api.QosProfile.pilotDefault());
        String json = GxHandler.toDecisionJson(d);
        assertTrue(json.startsWith("{\"rules\":[\"name=ims-signal-qci5"));
        assertTrue(json.contains("\"usageMonitorThreshold\":1000000000"));
    }

    @Test
    void ccaStructuredEmitsGroupedRuleFlowQosAndDefaultBearer() {
        PccRule rule = new PccRule("rule-a", 9, 8, false, true,
                1_000_000_000L, 1_000_000_000L, 0L, 0L,
                7, "100", "permit out ip from any to any", true);
        QosProfile defaultQos = QosProfile.pilotDefault();

        GxHandler handler = new GxHandler(pcrfWith(List.of(rule)));
        List<DiameterAvp> body = handler.ccaStructured(
                new GxHandler.GxCcr("gx-1", "001010000000001", "ims", "10.65.0.2", 42L, "1", 1L),
                new PccDecision(List.of(rule), null, defaultQos));

        DiameterAvp install = child(body, GxHandler.CHARGING_RULE_INSTALL);
        assertNotNull(install);
        assertEquals(GxHandler.VENDOR_3GPP, install.vendorId());
        assertEquals(DiameterAvp.Type.GROUPED, install.type());

        DiameterAvp definition = child(install.children(), GxHandler.CHARGING_RULE_DEFINITION);
        assertNotNull(definition);
        assertEquals(GxHandler.VENDOR_3GPP, definition.vendorId());

        DiameterAvp qosInfo = child(definition.children(), GxHandler.QOS_INFORMATION);
        assertNotNull(qosInfo);
        DiameterAvp qci = child(qosInfo.children(), GxHandler.QOS_CLASS_IDENTIFIER);
        assertNotNull(qci);
        assertEquals(rule.qci(), qci.asUnsigned32());

        DiameterAvp flowInfo = child(definition.children(), GxHandler.FLOW_INFORMATION);
        assertNotNull(flowInfo);
        DiameterAvp flowDesc = child(flowInfo.children(), GxHandler.FLOW_DESCRIPTION);
        assertNotNull(flowDesc);
        assertEquals("permit out ip from any to any",
                new String(flowDesc.asOctets(), StandardCharsets.UTF_8));

        DiameterAvp flowStatus = child(flowInfo.children(), GxHandler.FLOW_STATUS);
        assertNotNull(flowStatus, "Flow-Information must carry Flow-Status(511)");
        assertEquals(GxHandler.VENDOR_3GPP, flowStatus.vendorId());
        assertEquals(2L, flowStatus.asUnsigned32(), "TS 29.214 §5.3.11 ENABLED = 2");

        // QoS-Information: QCI + ARP + MBR/GBR leaves.
        DiameterAvp arp = child(qosInfo.children(), GxHandler.ALLOCATION_RETENTION_PRIORITY);
        assertNotNull(arp);
        assertEquals(rule.arpPriority(),
                child(arp.children(), GxHandler.PRIORITY_LEVEL).asUnsigned32());
        assertEquals(rule.mbrUlBps(),
                child(qosInfo.children(), GxHandler.MAX_REQUESTED_BANDWIDTH_UL).asUnsigned32());
        assertEquals(rule.mbrDlBps(),
                child(qosInfo.children(), GxHandler.MAX_REQUESTED_BANDWIDTH_DL).asUnsigned32());
        assertEquals(rule.gbrUlBps(),
                child(qosInfo.children(), GxHandler.GUARANTEED_BITRATE_UL).asUnsigned32());
        assertEquals(rule.gbrDlBps(),
                child(qosInfo.children(), GxHandler.GUARANTEED_BITRATE_DL).asUnsigned32());

        assertNotNull(child(body, GxHandler.DEFAULT_EPS_BEARER_QOS));
        assertEquals(defaultQos.qci(), child(child(body, GxHandler.DEFAULT_EPS_BEARER_QOS).children(),
                GxHandler.QOS_CLASS_IDENTIFIER).asUnsigned32());

        // §5.3.15: authorized APN-AMBR in a command-level QoS-Information (1040 DL / 1041 UL).
        DiameterAvp ambr = child(body, GxHandler.QOS_INFORMATION);
        assertNotNull(ambr);
        assertEquals(defaultQos.apnAmbrDlBps(), child(ambr.children(), 1040).asUnsigned32());
        assertEquals(defaultQos.apnAmbrUlBps(), child(ambr.children(), 1041).asUnsigned32());
    }

    /**
     * TS 29.212 Table 5.3.0.1: inside the RAR's QoS-Information, Allocation-Retention-Priority,
     * Priority-Level, Pre-emption-Capability/-Vulnerability are V-only (M must not be set),
     * while QoS-Information itself and QoS-Class-Identifier carry M.
     */
    @Test
    void rarQosGroupFlagsFollowTheGxTable() {
        RxPccRule rule = new RxPccRule(1, 1, false, "rx-m1-f1-rtp", 1, 1, true, false,
                64_000, 64_000, 64_000, 64_000, 2,
                List.of(new RxFlow("permit in udp from a 1 to b 2", 2)));
        DiameterAvp install = GxHandler.chargingRuleInstallStructured(List.of(rule));
        DiameterAvp definition = install.children().getFirst();
        DiameterAvp qos = child(definition.children(), GxHandler.QOS_INFORMATION);
        assertTrue(qos.mandatory());
        assertTrue(child(qos.children(), GxHandler.QOS_CLASS_IDENTIFIER).mandatory());
        DiameterAvp arp = child(qos.children(), GxHandler.ALLOCATION_RETENTION_PRIORITY);
        assertFalse(arp.mandatory());
        assertFalse(child(arp.children(), GxHandler.PRIORITY_LEVEL).mandatory());
        assertFalse(child(arp.children(), GxHandler.PRE_EMPTION_CAPABILITY).mandatory());
        assertFalse(child(arp.children(), GxHandler.PRE_EMPTION_VULNERABILITY).mandatory());
    }

    /**
     * TS 29.214 Table 5.3.0.1 (Content-Version row): the emitted AVP has the V-bit set and
     * the M-bit clear (Must V / Must not M). Removing either check must fail this test.
     */
    @Test
    void contentVersionEmitsVSetAndMClear() {
        RxPccRule rule = new RxPccRule(1, 1, false, "rx-m1-f1-rtp", 1, 1, true, false,
                64_000, 64_000, 64_000, 64_000, 2,
                List.of(new RxFlow("permit in udp from a to b 2", 2)), 7L);
        DiameterAvp install = GxHandler.chargingRuleInstallStructured(List.of(rule));
        DiameterAvp definition = install.children().getFirst();
        DiameterAvp cv = child(definition.children(), GxHandler.CONTENT_VERSION);
        assertNotNull(cv, "a rule with a content version emits the Content-Version AVP");
        assertEquals(GxHandler.VENDOR_3GPP, cv.vendorId(), "V-bit must be set (vendor AVP)");
        assertFalse(cv.mandatory(), "M-bit must be clear");
    }

    /** TS 29.212 Table 5.3.0.1: Default-EPS-Bearer-QoS and APN-AMBR are V-only. */
    @Test
    void ccaDefaultBearerAndAmbrFlagsFollowTheGxTable() {
        PccRule rule = PccRule.imsSignalQci5();
        GxHandler handler = new GxHandler(pcrfWith(List.of(rule)));
        List<DiameterAvp> body = handler.ccaStructured(
                new GxHandler.GxCcr("gx-1", "001010000000001", "ims", "10.65.0.2", 42L, "1", 1L),
                new PccDecision(List.of(rule), null, QosProfile.pilotDefault()));

        DiameterAvp defaultBearer = child(body, GxHandler.DEFAULT_EPS_BEARER_QOS);
        assertFalse(defaultBearer.mandatory());
        assertTrue(child(defaultBearer.children(), GxHandler.QOS_CLASS_IDENTIFIER).mandatory());
        DiameterAvp ambr = child(body, GxHandler.QOS_INFORMATION);
        assertTrue(ambr.mandatory());
        assertFalse(child(ambr.children(), GxHandler.APN_AGGREGATE_MAX_BITRATE_UL).mandatory());
        assertFalse(child(ambr.children(), GxHandler.APN_AGGREGATE_MAX_BITRATE_DL).mandatory());
    }

    @Test
    void reportParsesBearerTerminationInformation() {
        List<DiameterAvp> typed = List.of(
                DiameterAvp.enum32(GxHandler.EVENT_TRIGGER, GxHandler.VENDOR_3GPP, 13L, true),
                DiameterAvp.grouped3gpp(GxHandler.CHARGING_RULE_REPORT, List.of(
                        DiameterAvp.utf8(GxHandler.CHARGING_RULE_NAME, GxHandler.VENDOR_3GPP, "voice", true),
                        DiameterAvp.enum32(GxHandler.PCC_RULE_STATUS, GxHandler.VENDOR_3GPP, 1L, true),
                        DiameterAvp.enum32(GxHandler.RULE_FAILURE_CODE, GxHandler.VENDOR_3GPP, 10L, true),
                        DiameterAvp.octets(GxHandler.RAN_NAS_RELEASE_CAUSE, GxHandler.VENDOR_3GPP,
                                new byte[] {1, 2, 3}, false))),
                DiameterAvp.octets(GxHandler.BEARER_IDENTIFIER, GxHandler.VENDOR_3GPP,
                        new byte[] {6}, true),
                DiameterAvp.enum32(GxHandler.BEARER_OPERATION, GxHandler.VENDOR_3GPP, 0L, true),
                DiameterAvp.octets(GxHandler.USER_LOCATION_INFO, GxHandler.VENDOR_3GPP,
                        new byte[] {(byte) 0x86, 1}, false),
                DiameterAvp.octets(GxHandler.MS_TIMEZONE, GxHandler.VENDOR_3GPP,
                        new byte[] {0, 8}, false));

        GxHandler.GxReport report = GxHandler.GxReport.parse(Map.of(), typed);

        assertEquals(List.of(13L), report.eventTriggers());
        assertEquals(List.of("voice"), report.inactiveRuleNames());
        assertEquals(6, report.bearerIdentifier());
        assertEquals(0L, report.bearerOperation());
        assertArrayEquals(new byte[] {(byte) 0x86, 1}, report.userLocationInfo());
        assertArrayEquals(new byte[] {0, 8}, report.ueTimeZone());
        assertEquals(1, report.ranNasReleaseCauses().size());
        assertArrayEquals(new byte[] {1, 2, 3}, report.ranNasReleaseCauses().get(0));
    }

    /** §4.5.3: the CCA provisions the complete Event-Trigger set (M,V). */
    @Test
    void ccaStructuredProvisionsTheEventTriggerSubscription() {
        GxHandler handler = new GxHandler(pcrfWith(List.of(PccRule.imsSignalQci5()))
                .withEventTriggers(13L, 25L));

        List<DiameterAvp> body = handler.ccaStructured(
                new GxHandler.GxCcr("gx-1", "001010000000001", "ims", "10.65.0.2", 42L, "1", 1L),
                new PccDecision(List.of(PccRule.imsSignalQci5()), null, QosProfile.pilotDefault()));

        List<DiameterAvp> triggers = body.stream()
                .filter(a -> a.code() == GxHandler.EVENT_TRIGGER).toList();
        assertEquals(List.of(13L, 25L),
                triggers.stream().map(DiameterAvp::asUnsigned32).toList());
        assertTrue(triggers.stream().allMatch(DiameterAvp::mandatory), "Table 5.3.0.1: M,V");
    }

    private static DiameterAvp child(List<DiameterAvp> avps, int code) {
        for (DiameterAvp a : avps) {
            if (a.code() == code) {
                return a;
            }
        }
        return null;
    }
}
