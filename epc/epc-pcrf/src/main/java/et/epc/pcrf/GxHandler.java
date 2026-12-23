package et.epc.pcrf;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import et.epc.api.QosProfile;
import et.epc.api.diameter.GxAvp;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Gx (TS 29.212) CCR/CCA handler over the vendor {@code ra-diameter} flat AVP
 * model: {@code Map<Integer,String>}. Transport never lives here. Command code
 * for both CCR and CCA is {@link #CCR_CMD} (272).
 *
 * <p><b>Flat AVP encoding contract</b> (documented so the lead can wire
 * {@code DiameterGatewaySbb}):</p>
 * <ul>
 *   <li>Discovery is Application-Id {@link #APP_ID} ({@code 16777238}); demux
 *       on command code 272.</li>
 *   <li>Request-side keys: IMSI = {@link #SUBSCRIPTION_ID_DATA} (444), APN =
 *       {@link #CALLED_STATION_ID} (30), UE IP = {@link #FRAMED_IP_ADDRESS}
 *       (8), charging id = {@link #CHARGING_ID} (2), request type =
 *       {@link #CC_REQUEST_TYPE} (416).</li>
 *   <li>Answer-side keys: {@link #RESULT_CODE} (268), {@link #CC_REQUEST_TYPE}
 *       (416), {@link #CC_REQUEST_NUMBER} (415),
 *       {@link #CHARGING_RULE_INSTALL} (1001), {@link #DEFAULT_EPS_BEARER_QOS}
 *       (1023), {@link #USAGE_MONITORING_INFORMATION} (1067).</li>
 *   <li>Grouped AVPs are strings because the vendor map is single-valued.
 *       Rules: {@code name=..;qci=..;arp=p,cap,vuln;mbr=ul,dl;gbr=ul,dl;
 *       ratingGroup=r|_;serviceId=s|_;flow=..;gating=true|false}. Multiple
 *       rules are pipe-joined ({@code |}).</li>
 * </ul>
 */
public final class GxHandler {

    public static final long APP_ID = 16_777_238L;
    public static final int CCR_CMD = 272;

    public static final int USER_NAME = 1;
    public static final int FRAMED_IP_ADDRESS = 8;
    public static final int FRAMED_IPV6_PREFIX = 97;
    public static final int CALLED_STATION_ID = 30;
    public static final int CHARGING_ID = 2;                 // 3GPP-Charging-Id (TS 32.299)
    public static final int RESULT_CODE = 268;
    public static final int AUTH_SESSION_STATE = 277;         // base Diameter enum, NO_STATE_MAINTAINED=1
    public static final int CC_REQUEST_TYPE = 416;
    public static final int CC_REQUEST_NUMBER = 415;
    public static final int SUBSCRIPTION_ID_DATA = 444;
    public static final int SUBSCRIPTION_ID_TYPE = 450;
    public static final int CHARGING_RULE_INSTALL = 1001;
    public static final int CHARGING_RULE_REMOVE = 1002;
    public static final int CHARGING_RULE_DEFINITION = 1003;
    public static final int CHARGING_RULE_NAME = 1005;
    /** TS 29.212 §5.3.7 Event-Trigger (M,V in Table 5.3.0.1). */
    public static final int EVENT_TRIGGER = 1006;
    /** TS 29.212 §5.3.18 Charging-Rule-Report and its children. */
    public static final int CHARGING_RULE_REPORT = 1018;
    public static final int PCC_RULE_STATUS = 1019;
    public static final int BEARER_IDENTIFIER = 1020;
    public static final int BEARER_OPERATION = 1021;
    public static final int RULE_FAILURE_CODE = 1031;
    /** TS 29.212 §5.3.106 RAN-NAS-Release-Cause (inside Charging-Rule-Report). */
    public static final int RAN_NAS_RELEASE_CAUSE = 2819;
    /** TS 29.212 §5.3.29 Session-Release-Cause (RAR/CCA). */
    public static final int SESSION_RELEASE_CAUSE = 1045;
    /**
     * 3GPP-User-Location-Info (22), User-Location-Info-Time (2812) and 3GPP-MS-TimeZone (23):
     * TS 29.212 §4.5.6 :2640 requires them on a bearer-loss CCR-U when the PCRF subscribed; the
     * AVP codes are in TS 32.299 Table 7.2.1 (definition referred to TS 29.061, not in .agent/specs).
     */
    public static final int USER_LOCATION_INFO = 22;
    public static final int MS_TIMEZONE = 23;
    public static final int USER_LOCATION_INFO_TIME = 2812;
    public static final int DEFAULT_EPS_BEARER_QOS = GxAvp.DEFAULT_EPS_BEARER_QOS;
    public static final int USAGE_MONITORING_INFORMATION = 1067;
    /** TS 29.212 §5.3.22 access network charging identifier towards the AF (TS 29.214 §5.3.3). */
    public static final int ACCESS_NETWORK_CHARGING_IDENTIFIER_GX =
            GxAvp.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX;
    public static final int ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE =
            GxAvp.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE;
    public static final int FLOW_DESCRIPTION = 507;
    public static final int FLOW_STATUS = 511;
    public static final int RATING_GROUP = 432;
    public static final int SERVICE_IDENTIFIER = 439;
    public static final int ONLINE = 1009;
    public static final int OFFLINE = 1008;
    public static final int FLOW_INFORMATION = 1058;
    public static final int FLOW_DIRECTION = 1080;
    public static final int PRECEDENCE = GxAvp.PRECEDENCE;
    public static final int QOS_INFORMATION = 1016;
    public static final int QOS_CLASS_IDENTIFIER = 1028;
    public static final int MAX_REQUESTED_BANDWIDTH_UL = GxAvp.MAX_REQUESTED_BANDWIDTH_UL;
    public static final int MAX_REQUESTED_BANDWIDTH_DL = GxAvp.MAX_REQUESTED_BANDWIDTH_DL;
    public static final int GUARANTEED_BITRATE_UL = GxAvp.GUARANTEED_BITRATE_UL;
    public static final int GUARANTEED_BITRATE_DL = GxAvp.GUARANTEED_BITRATE_DL;
    public static final int ALLOCATION_RETENTION_PRIORITY = 1034;
    public static final int PRIORITY_LEVEL = 1046;
    public static final int PRE_EMPTION_CAPABILITY = 1047;
    public static final int PRE_EMPTION_VULNERABILITY = 1048;
    public static final int APN_AGGREGATE_MAX_BITRATE_UL = GxAvp.APN_AGGREGATE_MAX_BITRATE_UL;
    public static final int APN_AGGREGATE_MAX_BITRATE_DL = GxAvp.APN_AGGREGATE_MAX_BITRATE_DL;
    public static final int IP_CAN_TYPE = 1027;
    public static final int RAT_TYPE = 1032;
    public static final int CONTENT_VERSION = 552;

    /** 3GPP vendor id used on Gx/Rx vendor-specific AVPs (TS 29.212/29.214). */
    public static final long VENDOR_3GPP = 10415L;

    /** Flow-Direction values (TS 29.212 §5.3.65). */
    public static final long FLOW_DIRECTION_UNSPECIFIED = 0L;
    public static final long FLOW_DIRECTION_DOWNLINK = 1L;
    public static final long FLOW_DIRECTION_UPLINK = 2L;
    public static final long FLOW_DIRECTION_BIDIRECTIONAL = 3L;
    public static final int RE_AUTH_REQUEST_TYPE = 285;
    public static final int AUTH_APPLICATION_ID = 258;

    /** Online / Offline (TS 29.212 §5.3.?, RFC 4006 style): 1 = ENABLE, 0 = DISABLE. */
    private static final long ENUM_ENABLED = 1L;
    private static final long ENUM_DISABLED = 0L;
    /** Pre-emption-Capability / -Vulnerability (§5.3.46 / §5.3.47): 0 = ENABLED, 1 = DISABLED. */
    static final long PRE_EMPTION_ENABLED = 0L, PRE_EMPTION_DISABLED = 1L;
    /** Flow-Status (TS 29.214 §5.3.11): 2 = ENABLED, 3 = DISABLED. */
    static final long FLOW_ENABLED = 2L, FLOW_DISABLED = 3L;
    private static final long DEFAULT_RULE_PRECEDENCE = 1L;

    public static final String RESULT_SUCCESS = "2001";
    public static final String RESULT_USER_UNKNOWN = "5001";
    public static final String REQ_TYPE_INITIAL = "1";
    public static final String REQ_TYPE_UPDATE = "2";
    public static final String REQ_TYPE_TERMINATION = "3";

    private final PcrfService pcrf;

    public GxHandler(PcrfService pcrf) {
        this.pcrf = Objects.requireNonNull(pcrf);
    }

    /** Parsed CCR request fields (request flag is conveyed by the event type). */
    public record GxCcr(String sessionId, String imsi, String apn, String framedIp,
                        String framedIpv6Prefix,
                        long chargingId, String requestType, long ccRequestNumber,
                        String originHost, String originRealm, Long ipCanType, Long ratType,
                        String anChargingIdentifier) {

        public GxCcr(String sessionId, String imsi, String apn, String framedIp,
                     long chargingId, String requestType, long ccRequestNumber) {
            this(sessionId, imsi, apn, framedIp, null, chargingId, requestType, ccRequestNumber,
                    null, null, null, null, null);
        }

        public GxCcr(String sessionId, String imsi, String apn, String framedIp,
                     long chargingId, String requestType, long ccRequestNumber,
                     String originHost, String originRealm, Long ipCanType, Long ratType) {
            this(sessionId, imsi, apn, framedIp, null, chargingId, requestType, ccRequestNumber,
                    originHost, originRealm, ipCanType, ratType, null);
        }

        public GxCcr(String sessionId, String imsi, String apn, String framedIp,
                     String framedIpv6Prefix, long chargingId, String requestType,
                     long ccRequestNumber, String originHost, String originRealm,
                     Long ipCanType, Long ratType) {
            this(sessionId, imsi, apn, framedIp, framedIpv6Prefix, chargingId, requestType,
                    ccRequestNumber, originHost, originRealm, ipCanType, ratType, null);
        }

        /**
         * CCR (TS 29.212 §5.6.2) from the typed AVP tree: Subscription-Id {END_USER_IMSI, Data},
         * Called-Station-Id, Framed-IP-Address (4 octets), 3GPP-Charging-Id, CC-Request-Type /
         * -Number. Missing typed values fall back to the flat view.
         */
        public static GxCcr parse(Map<Integer, String> flat, List<DiameterAvp> typed, String sessionId) {
            return parse(flat, typed, sessionId, null, null);
        }

        public static GxCcr parse(Map<Integer, String> flat, List<DiameterAvp> typed, String sessionId,
                                  String originHost, String originRealm) {
            GxCcr f = parse(flat, sessionId);
            List<DiameterAvp> t = typed == null ? List.of() : typed;
            String imsi = null;
            for (DiameterAvp a : t) {
                if (a.code() == GxAvp.SUBSCRIPTION_ID) {
                    DiameterAvp type = child(a.children(), GxAvp.SUBSCRIPTION_ID_TYPE);
                    DiameterAvp data = child(a.children(), GxAvp.SUBSCRIPTION_ID_DATA);
                    if (data != null && (type == null || type.asUnsigned32() == GxAvp.SUBSCRIPTION_END_USER_IMSI)) {
                        imsi = data.asUtf8();
                        break;
                    }
                }
            }
            DiameterAvp apn = child(t, GxAvp.CALLED_STATION_ID);
            DiameterAvp ip = child(t, GxAvp.FRAMED_IP_ADDRESS);
            String framed = f.framedIp();
            if (ip != null && ip.asOctets() != null && ip.asOctets().length == 4) {
                byte[] b = ip.asOctets();
                framed = (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + "." + (b[3] & 0xff);
            }
            if (framed != null && framed.isBlank()) {
                framed = null;
            }
            DiameterAvp ipv6 = child(t, FRAMED_IPV6_PREFIX);
            if (ipv6 != null && (ipv6.vendorId() != 0L
                    || ipv6.type() != DiameterAvp.Type.OCTET_STRING || !ipv6.mandatory())) {
                throw new IllegalArgumentException(
                        "Framed-IPv6-Prefix has invalid Diameter AVP header/value type");
            }
            String framedIpv6Prefix = ipv6 == null ? null : Ipv6Prefix.parse(ipv6.asOctets());
            DiameterAvp cid = null;
            for (DiameterAvp a : t) {
                if (a.code() == GxAvp.CHARGING_ID_3GPP && a.vendorId() == GxAvp.VENDOR_3GPP) {
                    cid = a;
                }
            }
            DiameterAvp type = child(t, GxAvp.CC_REQUEST_TYPE);
            DiameterAvp number = child(t, GxAvp.CC_REQUEST_NUMBER);
            DiameterAvp ipCan = child(t, IP_CAN_TYPE);
            DiameterAvp rat = child(t, RAT_TYPE);
            String anChargingIdentifier = AnChargingIdentifier.encode(
                    AnChargingIdentifier.fromGx(t));
            return new GxCcr(sessionId,
                    imsi != null && !imsi.isBlank() ? imsi : f.imsi(),
                    apn != null && apn.asUtf8() != null ? apn.asUtf8() : f.apn(),
                    framed,
                    framedIpv6Prefix,
                    cid != null ? cid.asUnsigned32() : f.chargingId(),
                    type != null ? Long.toString(type.asUnsigned32()) : f.requestType(),
                    number != null ? number.asUnsigned32() : f.ccRequestNumber(),
                    originHost, originRealm,
                    ipCan != null ? Long.valueOf(ipCan.asUnsigned32()) : f.ipCanType(),
                    rat != null ? Long.valueOf(rat.asUnsigned32()) : f.ratType(),
                    anChargingIdentifier);
        }

        private static DiameterAvp child(List<DiameterAvp> avps, int code) {
            for (DiameterAvp a : avps) {
                if (a.code() == code) {
                    return a;
                }
            }
            return null;
        }

        public static GxCcr parse(Map<Integer, String> avps, String sessionId) {
            Map<Integer, String> a = avps == null ? Map.of() : avps;
            String imsi = a.getOrDefault(SUBSCRIPTION_ID_DATA,
                    a.getOrDefault(USER_NAME, ""));
            return new GxCcr(
                    sessionId,
                    imsi,
                    a.getOrDefault(CALLED_STATION_ID, ""),
                    a.getOrDefault(FRAMED_IP_ADDRESS, ""),
                    null,
                    parseLong(a.get(CHARGING_ID), 0L),
                    a.getOrDefault(CC_REQUEST_TYPE, REQ_TYPE_INITIAL),
                    parseLong(a.get(CC_REQUEST_NUMBER), 1L),
                    null, null,
                    a.containsKey(IP_CAN_TYPE) ? parseLong(a.get(IP_CAN_TYPE), RxHandler.DEFAULT_IP_CAN_EPS) : null,
                    a.containsKey(RAT_TYPE) ? parseLong(a.get(RAT_TYPE), 0L) : null);
        }
    }

    /**
     * The bearer-loss report of a CCR-U (TS 29.212 §4.5.6, §5.6.2): the reported Event-Triggers,
     * the PCC rules the PCEF reports inactive (Charging-Rule-Report §5.3.18), the bearer it refers
     * to (§5.3.20 Bearer-Identifier, §5.3.21 Bearer-Operation), the access-network information
     * (§4.5.6 :2640) and the RAN/NAS release cause(s) (§5.3.106). Empty fields mean "not present".
     */
    public record GxReport(
            List<Long> eventTriggers,
            List<String> inactiveRuleNames,
            int bearerIdentifier,
            Long bearerOperation,
            byte[] userLocationInfo,
            byte[] userLocationInfoTime,
            byte[] ueTimeZone,
            List<byte[]> ranNasReleaseCauses) {

        public GxReport {
            eventTriggers = eventTriggers == null ? List.of() : List.copyOf(eventTriggers);
            inactiveRuleNames = inactiveRuleNames == null ? List.of() : List.copyOf(inactiveRuleNames);
            userLocationInfo = copy(userLocationInfo);
            userLocationInfoTime = copy(userLocationInfoTime);
            ueTimeZone = copy(ueTimeZone);
            ranNasReleaseCauses = ranNasReleaseCauses == null ? List.of()
                    : ranNasReleaseCauses.stream().map(GxReport::copy).toList();
        }

        @Override public byte[] userLocationInfo() { return copy(userLocationInfo); }
        @Override public byte[] userLocationInfoTime() { return copy(userLocationInfoTime); }
        @Override public byte[] ueTimeZone() { return copy(ueTimeZone); }
        @Override public List<byte[]> ranNasReleaseCauses() {
            return ranNasReleaseCauses.stream().map(GxReport::copy).toList();
        }

        public boolean isEmpty() {
            return eventTriggers.isEmpty() && inactiveRuleNames.isEmpty() && bearerIdentifier < 0
                    && bearerOperation == null && userLocationInfo == null && userLocationInfoTime == null
                    && ueTimeZone == null && ranNasReleaseCauses.isEmpty();
        }

        public static GxReport parse(Map<Integer, String> flat, List<DiameterAvp> typed) {
            Map<Integer, String> a = flat == null ? Map.of() : flat;
            List<DiameterAvp> t = typed == null ? List.of() : typed;
            List<Long> triggers = new java.util.ArrayList<>();
            String flatTrigger = a.get(EVENT_TRIGGER);
            if (flatTrigger != null && !flatTrigger.isBlank()) {
                for (String part : flatTrigger.split("[|,]")) {
                    try {
                        triggers.add(Long.parseLong(part.trim()));
                    } catch (NumberFormatException ignored) {
                        // not a trigger value: leave it out
                    }
                }
            }
            for (DiameterAvp avp : collect(t, EVENT_TRIGGER, new java.util.ArrayList<>())) {
                triggers.add(avp.asUnsigned32());
            }
            List<String> inactive = new java.util.ArrayList<>();
            for (DiameterAvp report : collect(t, CHARGING_RULE_REPORT, new java.util.ArrayList<>())) {
                for (DiameterAvp child : children(report)) {
                    if (child.code() == CHARGING_RULE_NAME && child.asUtf8() != null) {
                        inactive.add(child.asUtf8());
                    }
                }
            }
            DiameterAvp bearer = find(t, BEARER_IDENTIFIER);
            DiameterAvp operation = find(t, BEARER_OPERATION);
            DiameterAvp uli = find(t, USER_LOCATION_INFO);
            DiameterAvp uliTime = find(t, USER_LOCATION_INFO_TIME);
            DiameterAvp timeZone = find(t, MS_TIMEZONE);
            List<byte[]> ranCauses = new java.util.ArrayList<>();
            for (DiameterAvp cause : collect(t, RAN_NAS_RELEASE_CAUSE, new java.util.ArrayList<>())) {
                if (cause.asOctets() != null) {
                    ranCauses.add(cause.asOctets());
                }
            }
            return new GxReport(triggers, inactive,
                    bearer == null || bearer.asOctets() == null || bearer.asOctets().length == 0
                            ? -1 : bearer.asOctets()[0] & 0xff,
                    operation == null ? null : operation.asUnsigned32(),
                    uli == null ? null : uli.asOctets(),
                    uliTime == null ? null : uliTime.asOctets(),
                    timeZone == null ? null : timeZone.asOctets(),
                    ranCauses);
        }

        private static byte[] copy(byte[] v) {
            return v == null ? null : java.util.Arrays.copyOf(v, v.length);
        }

        private static List<DiameterAvp> children(DiameterAvp avp) {
            return avp == null || avp.children() == null ? List.of() : avp.children();
        }

        private static DiameterAvp find(List<DiameterAvp> avps, int code) {
            for (DiameterAvp avp : avps) {
                if (avp == null) {
                    continue;
                }
                if (avp.code() == code) {
                    return avp;
                }
                DiameterAvp nested = find(children(avp), code);
                if (nested != null) {
                    return nested;
                }
            }
            return null;
        }

        private static List<DiameterAvp> collect(List<DiameterAvp> avps, int code,
                                                 List<DiameterAvp> out) {
            for (DiameterAvp avp : avps) {
                if (avp == null) {
                    continue;
                }
                if (avp.code() == code) {
                    out.add(avp);
                } else {
                    collect(children(avp), code, out);
                }
            }
            return out;
        }
    }

    /** Full CCR→CCA. Decides via {@link PcrfService}, persists the snapshot, encodes CCA. */
    public Map<Integer, String> handleCcr(Map<Integer, String> avps, String sessionId) {        GxCcr ccr = GxCcr.parse(avps, sessionId);
        if (ccr.imsi().isBlank()) {
            Map<Integer, String> err = new LinkedHashMap<>();
            err.put(RESULT_CODE, RESULT_USER_UNKNOWN);
            return Map.copyOf(err);
        }
        PccDecision decision = pcrf.decide(ccr.imsi(), ccr.apn());
        pcrf.persistDecision(sessionId, ccr.imsi(), ccr.apn(),
                ccr.framedIp(), ccr.chargingId(), decision);
        return cca(ccr, decision);
    }

    public Map<Integer, String> cca(GxCcr ccr, PccDecision decision) {
        Objects.requireNonNull(ccr);
        Objects.requireNonNull(decision);
        LinkedHashMap<Integer, String> out = new LinkedHashMap<>();
        out.put(RESULT_CODE, RESULT_SUCCESS);
        out.put(CC_REQUEST_TYPE, ccr.requestType());
        out.put(CC_REQUEST_NUMBER, Long.toString(ccr.ccRequestNumber()));
        if (!decision.rules().isEmpty()) {
            out.put(CHARGING_RULE_INSTALL, encodeRules(decision.rules()));
        }
        out.put(DEFAULT_EPS_BEARER_QOS, encodeDefaultBearerQos(decision.defaultBearerQos()));
        if (decision.usageMonitorThreshold() != null) {
            out.put(USAGE_MONITORING_INFORMATION,
                    encodeUsageMonitor(decision.usageMonitorThreshold()));
        }
        return Map.copyOf(out);
    }

    /**
     * Grouped CCA body for the RA structured-AVP layer. Kept additive: the flat
     * string encoders above stay the authority for tests, debug logs and the
     * persistence snapshot; this carries the real 3GPP groups a PCEF can decode.
     */
    public List<DiameterAvp> ccaStructured(GxCcr ccr, PccDecision decision) {
        Objects.requireNonNull(ccr);
        Objects.requireNonNull(decision);
        List<DiameterAvp> body = new ArrayList<>();
        // §4.5.3 :2341-2349: the PCRF provisions its complete Event-Trigger subscription set in
        // the CCA (M,V per Table 5.3.0.1). The PCEF replaces its set with this list.
        for (long trigger : pcrf.eventTriggers()) {
            body.add(DiameterAvp.enum32(EVENT_TRIGGER, VENDOR_3GPP, trigger, true));
        }
        if (!decision.rules().isEmpty()) {
            List<DiameterAvp> install = new ArrayList<>();
            for (PccRule rule : decision.rules()) {
                install.add(chargingRuleDefinition(rule, decision.defaultBearerQos()));
            }
            body.add(DiameterAvp.grouped3gpp(CHARGING_RULE_INSTALL, install));
        }
        body.add(defaultEpsBearerQosGroup(decision.defaultBearerQos()));
        if (decision.usageMonitorThreshold() != null) {
            // §5.3.60 Usage-Monitoring-Information {Monitoring-Key, Granted-Service-Unit
            // {CC-Total-Octets}, Usage-Monitoring-Level SESSION_LEVEL (0)}.
            body.add(DiameterAvp.grouped3gpp(USAGE_MONITORING_INFORMATION, List.of(
                    DiameterAvp.octets(1066, VENDOR_3GPP,
                            PcrfService.MONITORING_KEY.getBytes(StandardCharsets.UTF_8), true),
                    DiameterAvp.grouped(431, 0L, true, List.of(
                            DiameterAvp.u64(421, decision.usageMonitorThreshold()))),
                    DiameterAvp.v3gpp(1068, 0L))));
        }
        // §4.5.2.6 / §5.3.15: the authorized APN-AMBR travels in a command-level QoS-Information.
        // Table 5.3.0.1: 1040/1041 are V-only (M must not be set).
        body.add(DiameterAvp.grouped3gpp(QOS_INFORMATION, List.of(
                DiameterAvp.u32(APN_AGGREGATE_MAX_BITRATE_UL, VENDOR_3GPP,
                        decision.defaultBearerQos().apnAmbrUlBps(), false),
                DiameterAvp.u32(APN_AGGREGATE_MAX_BITRATE_DL, VENDOR_3GPP,
                        decision.defaultBearerQos().apnAmbrDlBps(), false))));
        return List.copyOf(body);
    }

    /**
     * CCA head (TS 29.212 §5.6.3): Auth-Application-Id, CC-Request-Type, CC-Request-Number —
     * typed, never through the string map.
     */
    public static List<DiameterAvp> ccaHead(GxCcr ccr) {
        long type = parseLong(ccr.requestType(), GxAvp.REQUEST_INITIAL);
        return List.of(
                DiameterAvp.u32(GxAvp.AUTH_APPLICATION_ID, APP_ID),
                DiameterAvp.enum32(CC_REQUEST_TYPE, type),
                DiameterAvp.u32(CC_REQUEST_NUMBER, ccr.ccRequestNumber()));
    }

    /**
     * Structured Charging-Rule-Install(1001) AVP for a server-initiated Gx RAR
     * push to the PCEF. Carries a self-contained Charging-Rule-Definition(1003)
     * built from the rule alone (no session default-bearer QoS dependency).
     */
    public static DiameterAvp chargingRuleInstallStructured(PccRule rule) {
        Objects.requireNonNull(rule);
        List<DiameterAvp> def = new ArrayList<>();
        def.add(DiameterAvp.utf8(CHARGING_RULE_NAME, VENDOR_3GPP, rule.name(), true));
        if (rule.flowDescription() != null && !rule.flowDescription().isBlank()) {
            def.add(flowInformation(rule.flowDescription(), FLOW_DIRECTION_BIDIRECTIONAL));
        }
        // TS 29.212 §5.3.4: Flow-Status belongs to Charging-Rule-Definition, not Flow-Information.
        def.add(DiameterAvp.enum32(FLOW_STATUS, VENDOR_3GPP,
                rule.gatingOpen() ? FLOW_ENABLED : FLOW_DISABLED, true));
        addChargingAndQos(def, rule, null);
        return DiameterAvp.grouped3gpp(CHARGING_RULE_INSTALL, List.of(
                DiameterAvp.grouped3gpp(CHARGING_RULE_DEFINITION, def)));
    }

    /**
     * Unsigned64 Content-Version with the 3GPP Vendor-Id and the M-bit clear: TS 29.214
     * Table 5.3.0.1 (Content-Version row) requires V and forbids M, and TS 29.212 §5.3.0.1
     * defers this AVP's definition to TS 29.214. ra-diameter's {@code u64} factory is
     * base-only, so the typed value is built with the generic received-AVP factory and its
     * exact eight network-order octets.
     */
    static DiameterAvp u64Vendor(int code, long value) {
        byte[] raw = java.nio.ByteBuffer.allocate(8).putLong(value).array();
        return DiameterAvp.received(code, VENDOR_3GPP, false, DiameterAvp.Type.UNSIGNED64,
                value, raw);
    }

    /** Complete dynamic Rx rule install (TS 29.212 §4.5.2.0 and §5.3.2). */
    public static DiameterAvp chargingRuleInstallStructured(List<RxPccRule> rules) {
        List<DiameterAvp> definitions = new ArrayList<>();
        for (RxPccRule rule : rules) {
            List<DiameterAvp> def = new ArrayList<>();
            def.add(DiameterAvp.utf8(CHARGING_RULE_NAME, VENDOR_3GPP, rule.name(), true));
            if (rule.contentVersion() != null) {
                def.add(u64Vendor(CONTENT_VERSION, rule.contentVersion()));
            }
            for (RxFlow flow : rule.flows()) {
                def.add(flowInformation(flow.description(), flow.direction()));
            }
            def.add(DiameterAvp.enum32(FLOW_STATUS, VENDOR_3GPP, rule.flowStatus(), true));
            def.add(DiameterAvp.enum32(ONLINE, VENDOR_3GPP, ENUM_DISABLED, true));
            def.add(DiameterAvp.enum32(OFFLINE, VENDOR_3GPP, ENUM_ENABLED, true));
            def.add(DiameterAvp.u32(PRECEDENCE, VENDOR_3GPP, DEFAULT_RULE_PRECEDENCE, true));
            def.add(DiameterAvp.grouped3gpp(QOS_INFORMATION, List.of(
                    DiameterAvp.enum32(QOS_CLASS_IDENTIFIER, VENDOR_3GPP, rule.qci(), true),
                    DiameterAvp.u32(MAX_REQUESTED_BANDWIDTH_UL, VENDOR_3GPP, rule.mbrUlBps(), true),
                    DiameterAvp.u32(MAX_REQUESTED_BANDWIDTH_DL, VENDOR_3GPP, rule.mbrDlBps(), true),
                    DiameterAvp.u32(GUARANTEED_BITRATE_UL, VENDOR_3GPP, rule.gbrUlBps(), true),
                    DiameterAvp.u32(GUARANTEED_BITRATE_DL, VENDOR_3GPP, rule.gbrDlBps(), true),
                    arpGroup(rule.arpPriority(), rule.preemptionCapable(), rule.preemptionVulnerable()))));
            definitions.add(DiameterAvp.grouped3gpp(CHARGING_RULE_DEFINITION, def));
        }
        return DiameterAvp.grouped3gpp(CHARGING_RULE_INSTALL, definitions);
    }

    private static DiameterAvp flowInformation(String description, long direction) {
        return DiameterAvp.grouped(FLOW_INFORMATION, VENDOR_3GPP, false, List.of(
                DiameterAvp.octets(FLOW_DESCRIPTION, VENDOR_3GPP,
                        description.getBytes(StandardCharsets.UTF_8), true),
                DiameterAvp.enum32(FLOW_DIRECTION, VENDOR_3GPP, direction, false)));
    }

    private static void addChargingAndQos(List<DiameterAvp> def, PccRule rule, QosProfile sessionQos) {
        if (rule.ratingGroup() != null) {
            def.add(DiameterAvp.u32(RATING_GROUP, rule.ratingGroup().longValue()));
        }
        Integer serviceId = parseServiceId(rule.serviceId());
        if (serviceId != null) {
            def.add(DiameterAvp.u32(SERVICE_IDENTIFIER, serviceId.longValue()));
        }
        def.add(DiameterAvp.enum32(ONLINE, VENDOR_3GPP, ENUM_DISABLED, true));
        def.add(DiameterAvp.enum32(OFFLINE, VENDOR_3GPP, ENUM_ENABLED, true));
        def.add(DiameterAvp.u32(PRECEDENCE, VENDOR_3GPP, DEFAULT_RULE_PRECEDENCE, true));
        def.add(qosInformation(rule, sessionQos));
    }

    /** Mandatory RAR head (TS 29.212 §5.6.4), AUTHORIZE_ONLY(0). */
    public static List<DiameterAvp> rarHead() {
        return List.of(
                DiameterAvp.u32(AUTH_APPLICATION_ID, APP_ID),
                DiameterAvp.enum32(RE_AUTH_REQUEST_TYPE, 0L));
    }

    /** Structured Charging-Rule-Remove(1002) AVP for a server-initiated Gx RAR push. */
    public static DiameterAvp chargingRuleRemoveStructured(String ruleName) {
        return chargingRuleRemoveStructured(List.of(ruleName));
    }

    public static DiameterAvp chargingRuleRemoveStructured(List<String> ruleNames) {
        List<DiameterAvp> names = new ArrayList<>();
        for (String name : ruleNames) {
            names.add(DiameterAvp.utf8(CHARGING_RULE_NAME, VENDOR_3GPP, name, true));
        }
        return DiameterAvp.grouped3gpp(CHARGING_RULE_REMOVE, names);
    }

    private static DiameterAvp chargingRuleDefinition(PccRule r, QosProfile sessionQos) {
        List<DiameterAvp> def = new ArrayList<>();
        def.add(DiameterAvp.utf8(CHARGING_RULE_NAME, VENDOR_3GPP, r.name(), true));
        if (r.flowDescription() != null && !r.flowDescription().isBlank()) {
            def.add(DiameterAvp.grouped3gpp(FLOW_INFORMATION, List.of(
                    DiameterAvp.octets(FLOW_DESCRIPTION, VENDOR_3GPP,
                            r.flowDescription().getBytes(StandardCharsets.UTF_8), true),
                    DiameterAvp.v3gpp(FLOW_DIRECTION, FLOW_DIRECTION_BIDIRECTIONAL),
                    DiameterAvp.v3gpp(FLOW_STATUS, r.gatingOpen() ? FLOW_ENABLED : FLOW_DISABLED))));
        }
        if (r.ratingGroup() != null) {
            def.add(DiameterAvp.u32(RATING_GROUP, r.ratingGroup().longValue()));
        }
        Integer serviceId = parseServiceId(r.serviceId());
        if (serviceId != null) {
            def.add(DiameterAvp.u32(SERVICE_IDENTIFIER, serviceId.longValue()));
        }
        def.add(DiameterAvp.enum32(ONLINE, ENUM_DISABLED));
        def.add(DiameterAvp.enum32(OFFLINE, ENUM_ENABLED));
        def.add(DiameterAvp.u32(PRECEDENCE, VENDOR_3GPP, DEFAULT_RULE_PRECEDENCE, true));
        def.add(qosInformation(r, sessionQos));
        return DiameterAvp.grouped3gpp(CHARGING_RULE_DEFINITION, def);
    }

    private static DiameterAvp qosInformation(PccRule r, QosProfile sessionQos) {
        List<DiameterAvp> children = new ArrayList<>();
        children.add(DiameterAvp.v3gpp(QOS_CLASS_IDENTIFIER, r.qci()));
        children.add(DiameterAvp.u32(MAX_REQUESTED_BANDWIDTH_UL, VENDOR_3GPP, r.mbrUlBps(), true));
        children.add(DiameterAvp.u32(MAX_REQUESTED_BANDWIDTH_DL, VENDOR_3GPP, r.mbrDlBps(), true));
        children.add(DiameterAvp.u32(GUARANTEED_BITRATE_UL, VENDOR_3GPP, r.gbrUlBps(), true));
        children.add(DiameterAvp.u32(GUARANTEED_BITRATE_DL, VENDOR_3GPP, r.gbrDlBps(), true));
        children.add(arpGroup(r.arpPriority(), r.preemptionCapable(), r.preemptionVulnerable()));
        if (sessionQos != null) {
            // APN-AMBR is session level (TS 29.212 §5.3.5); a rule-only RAR carries no session QoS.
            // Table 5.3.0.1: APN-Aggregate-Max-Bitrate-UL/DL are V-only (M must not be set).
            children.add(DiameterAvp.u32(APN_AGGREGATE_MAX_BITRATE_UL, VENDOR_3GPP,
                    sessionQos.apnAmbrUlBps(), false));
            children.add(DiameterAvp.u32(APN_AGGREGATE_MAX_BITRATE_DL, VENDOR_3GPP,
                    sessionQos.apnAmbrDlBps(), false));
        }
        return DiameterAvp.grouped3gpp(QOS_INFORMATION, children);
    }

    private static DiameterAvp defaultEpsBearerQosGroup(QosProfile q) {
        // TS 29.212 Table 5.3.0.1: Default-EPS-Bearer-QoS is V-only (M must not be set);
        // its QoS-Class-Identifier child is M,V.
        return DiameterAvp.grouped(DEFAULT_EPS_BEARER_QOS, VENDOR_3GPP, false, List.of(
                DiameterAvp.v3gpp(QOS_CLASS_IDENTIFIER, q.qci()),
                arpGroup(q.arpPriority(), q.preemptionCapability(), q.preemptionVulnerability())));
    }

    /**
     * Allocation-Retention-Priority with its children (TS 29.212 §5.3.32).
     * TS 29.212 Table 5.3.0.1: 1034, 1046, 1047 and 1048 are V-only, the M-bit must not be set.
     */
    private static DiameterAvp arpGroup(int priority, boolean capable, boolean vulnerable) {
        return DiameterAvp.grouped(ALLOCATION_RETENTION_PRIORITY, VENDOR_3GPP, false, List.of(
                DiameterAvp.u32(PRIORITY_LEVEL, VENDOR_3GPP, priority, false),
                DiameterAvp.enum32(PRE_EMPTION_CAPABILITY, VENDOR_3GPP,
                        capable ? PRE_EMPTION_ENABLED : PRE_EMPTION_DISABLED, false),
                DiameterAvp.enum32(PRE_EMPTION_VULNERABILITY, VENDOR_3GPP,
                        vulnerable ? PRE_EMPTION_ENABLED : PRE_EMPTION_DISABLED, false)));
    }

    private static Integer parseServiceId(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String encodeRules(List<PccRule> rules) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < rules.size(); i++) {
            if (i > 0) {
                b.append('|');
            }
            b.append(encodeRule(rules.get(i)));
        }
        return b.toString();
    }

    public static String encodeRule(PccRule r) {
        return "name=" + r.name()
                + ";qci=" + r.qci()
                + ";arp=" + r.arpPriority() + "," + bit(r.preemptionCapable()) + "," + bit(r.preemptionVulnerable())
                + ";mbr=" + r.mbrUlBps() + "," + r.mbrDlBps()
                + ";gbr=" + r.gbrUlBps() + "," + r.gbrDlBps()
                + ";ratingGroup=" + (r.ratingGroup() == null ? "-" : r.ratingGroup())
                + ";serviceId=" + (r.serviceId() == null ? "-" : r.serviceId())
                + ";flow=" + (r.flowDescription() == null ? "" : r.flowDescription())
                + ";gating=" + r.gatingOpen();
    }

    public static String encodeDefaultBearerQos(QosProfile q) {
        return "qci=" + q.qci()
                + ";arp=" + q.arpPriority() + "," + bit(q.preemptionCapability())
                + "," + bit(q.preemptionVulnerability())
                + ";apnAmbr=" + q.apnAmbrUlBps() + "," + q.apnAmbrDlBps()
                + ";ueAmbr=" + q.ueAmbrUlBps() + "," + q.ueAmbrDlBps();
    }

    public static String encodeUsageMonitor(long thresholdBytes) {
        return "key=" + PcrfService.MONITORING_KEY + ";threshold=" + thresholdBytes;
    }

    /** Compact JSON snapshot persisted to {@code epc_ipcan_session.decision_json}. */
    public static String toDecisionJson(PccDecision d) {
        StringBuilder b = new StringBuilder("{\"rules\":[");
        for (int i = 0; i < d.rules().size(); i++) {
            if (i > 0) {
                b.append(',');
            }
            b.append('"').append(escape(encodeRule(d.rules().get(i)))).append('"');
        }
        b.append("],\"usageMonitorThreshold\":")
                .append(d.usageMonitorThreshold() == null ? "null" : d.usageMonitorThreshold());
        b.append(",\"defaultBearerQos\":\"")
                .append(escape(encodeDefaultBearerQos(d.defaultBearerQos())))
                .append("\"}");
        return b.toString();
    }

    private static String bit(boolean v) {
        return v ? "1" : "0";
    }

    private static long parseLong(String s, long def) {
        if (s == null || s.isBlank()) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
