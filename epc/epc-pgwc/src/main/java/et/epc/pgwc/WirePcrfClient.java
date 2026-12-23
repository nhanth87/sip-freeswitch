package et.epc.pgwc;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import et.epc.api.Imsi;
import et.epc.api.QosProfile;
import et.epc.api.diameter.GxAvp;
import et.epc.pcef.GxPolicy;
import et.epc.pcef.GxSessionId;
import et.epc.pcef.GxUpdate;
import et.epc.pcef.PccRule;
import et.epc.pcef.PcrfClient;
import et.epc.pcef.PolicyDecision;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Gx wire seam (Phase C): PCEF→PCRF over Diameter, app 16777238 (TS 29.212),
 * CCR/CCA command 272. Implements {@link PcrfClient} for
 * {@code PcefService.beginGxSession}; the CCR goes out on the injected
 * {@code diameter-ra} command port and the CCA comes back as a
 * {@link DiameterAnswerEvent} handed to {@link #decision(String, DiameterAnswerEvent)}
 * (the epc-host event-routing owner wires that seam).
 *
 * <p><b>Peer truth:</b> a CCR is only emitted in {@code wire} mode
 * ({@link GxWireConfig#wire()}) <i>and</i> when the supplied
 * {@code isPeerReady} supplier is true (CER/CEA accepted) — never on "socket
 * bound". Without an answer the S5-C procedure rejects the session, unless
 * {@link GxWireConfig#localPolicyOnNoAnswer()} is set. {@link #beginGxSession}
 * never throws.</p>
 *
 * <p><b>Flat AVP contract</b> mirrors {@code et.epc.pcrf.GxHandler}
 * (documented there): request keys IMSI=444, APN=30, UE-IP=8, charging-id=2,
 * request type=416; answer keys Result-Code=268, Charging-Rule-Install=1001
 * as pipe-joined {@code name=..;qci=..;arp=p,c,v;mbr=ul,dl;gbr=ul,dl;
 * ratingGroup=r|_;serviceId=s|_;flow=..;gating=true|false} rules,
 * Default-EPS-Bearer-QoS=1023 as
 * {@code qci=..;arp=p,c,v;apnAmbr=ul,dl;ueAmbr=ul,dl}. Structured
 * Charging-Rule-Install grouped AVPs are parsed as a fallback when the flat
 * map is empty.</p>
 *
 * <p><b>JSR 240:</b> nothing here waits. {@link #sendCcr} returns at once; the CCA is a
 * {@link DiameterAnswerEvent} and silence a {@code DiameterTimeoutEvent} (the RA's Tx timer,
 * {@link GxWireConfig#ccrTimeoutMs()}), both handled by the PGW-C procedure.</p>
 */
public final class WirePcrfClient implements PcrfClient, PgwControl.GxPort {

    /** Gx Diameter application id (TS 29.212). */
    public static final long GX_APP_ID = 16_777_238L;
    /** Credit-Control-Request/Answer command code (Gx CCR/CCA). */
    public static final int CCR_CMD = 272;

    /** CC-Request-Type INITIAL (TS 29.212 §5.3.23). */
    public static final String REQ_TYPE_INITIAL = "1";

    // Flat AVP codes — request side (CCR).
    static final int CHARGING_ID = 2;
    static final int FRAMED_IP_ADDRESS = 8;
    static final int FRAMED_IPV6_PREFIX = GxAvp.FRAMED_IPV6_PREFIX;
    static final int CALLED_STATION_ID = 30;
    static final int RESULT_CODE = 268;
    static final int AUTH_SESSION_STATE = 277;      // NO_STATE_MAINTAINED = 1
    static final int CC_REQUEST_NUMBER = 415;
    static final int CC_REQUEST_TYPE = 416;
    static final int SUBSCRIPTION_ID_DATA = 444;
    static final int SUBSCRIPTION_ID_TYPE = 450;    // END-USER-IMSI = 1
    /**
     * 3GPP-User-Location-Info (22) and 3GPP-MS-TimeZone (23): their AVP codes are listed in
     * TS 32.299 Table 7.2.1 with the definition referred to TS 29.061 (not in .agent/specs).
     * TS 29.212 §4.5.6 :2640 requires both in the CCR-U when the PCRF subscribed.
     */
    static final int USER_LOCATION_INFO = 22;
    static final int MS_TIMEZONE = 23;
    // Flat AVP codes — answer side (CCA), plus structured group codes.
    static final int CHARGING_RULE_INSTALL = 1001;
    static final int CHARGING_RULE_REMOVE = 1002;
    static final int CHARGING_RULE_DEFINITION = 1003;
    static final int CHARGING_RULE_NAME = 1005;
    static final int EVENT_TRIGGER = 1006;
    static final int CHARGING_RULE_REPORT = 1018;
    static final int PCC_RULE_STATUS = 1019;
    static final int RULE_FAILURE_CODE = 1031;
    static final int SESSION_RELEASE_CAUSE = 1045;
    /** TS 29.212 §5.3.106: RAN/NAS release cause (value = TS 29.274 §8.103 from Octet 5). */
    static final int RAN_NAS_RELEASE_CAUSE = 2819;
    static final int DEFAULT_EPS_BEARER_QOS = GxAvp.DEFAULT_EPS_BEARER_QOS;
    static final int QOS_INFORMATION = 1016;
    static final int QOS_CLASS_IDENTIFIER = 1028;
    static final int MAX_REQUESTED_BANDWIDTH_UL = GxAvp.MAX_REQUESTED_BANDWIDTH_UL;
    static final int MAX_REQUESTED_BANDWIDTH_DL = GxAvp.MAX_REQUESTED_BANDWIDTH_DL;
    static final int GUARANTEED_BITRATE_UL = GxAvp.GUARANTEED_BITRATE_UL;
    static final int GUARANTEED_BITRATE_DL = GxAvp.GUARANTEED_BITRATE_DL;
    static final int ALLOCATION_RETENTION_PRIORITY = 1034;
    static final int PRIORITY_LEVEL = 1046;
    static final int PRE_EMPTION_CAPABILITY = 1047;
    static final int PRE_EMPTION_VULNERABILITY = 1048;
    static final int RATING_GROUP = 432;
    static final int SERVICE_IDENTIFIER = 439;
    static final int FLOW_INFORMATION = 1058;
    static final int FLOW_DESCRIPTION = 507;
    static final int FLOW_STATUS = 511;
    /** TS 29.212 §5.3.19 PCC-Rule-Status INACTIVE and §5.3.38 Rule-Failure-Code RESOURCE_ALLOCATION_FAILURE. */
    static final long PCC_RULE_STATUS_INACTIVE = 1L;
    static final long RULE_FAILURE_RESOURCE_ALLOCATION = 10L;
    /** TS 29.212 §5.3.22: Access-Network-Charging-Identifier-Gx {503, *1005, ...}. */
    static final int ACCESS_NETWORK_CHARGING_IDENTIFIER_GX =
            GxAvp.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX;
    static final int ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE =
            GxAvp.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE;

    static final long RESULT_SUCCESS = 2001L;

    private static final Logger LOG = LogManager.getLogger(WirePcrfClient.class);
    private static final String DEFAULT_ORIGIN_HOST = "epc-pgwc-1.epc.lab";

    private final RaCommandPort sender;
    private final BooleanSupplier peerReady;
    private final GxWireConfig config;
    private final String originHost;

    public WirePcrfClient(RaCommandPort sender, BooleanSupplier peerReady) {
        this(sender, peerReady, GxWireConfig.fromEnv(), DEFAULT_ORIGIN_HOST);
    }

    public WirePcrfClient(RaCommandPort sender, BooleanSupplier peerReady, GxWireConfig config) {
        this(sender, peerReady, config, DEFAULT_ORIGIN_HOST);
    }

    public WirePcrfClient(RaCommandPort sender, BooleanSupplier peerReady,
                          GxWireConfig config, String originHost) {
        this.sender = Objects.requireNonNull(sender, "diameter command port");
        this.peerReady = Objects.requireNonNull(peerReady, "isPeerReady supplier");
        this.config = Objects.requireNonNull(config);
        this.originHost = (originHost == null || originHost.isBlank())
                ? DEFAULT_ORIGIN_HOST : originHost.trim();
    }

    /**
     * Synchronous seam of {@link PcrfClient}: never waits on the wire (the CCA is a SLEE event
     * the waiting thread would have to deliver). Returns the static decision; the wire Gx
     * procedure is {@link #sendCcr} → CCA / timeout event → {@link #decision}.
     */
    @Override
    public PolicyDecision beginGxSession(Imsi imsi, String apn, String ueIpv4,
                                         long chargingId, String requestType) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        return staticByApn(apn);
    }

    /** Operator choice for a PCRF that is down or silent: accept with the local policy instead of rejecting. */
    public boolean localPolicyOnNoAnswer() {
        return config.localPolicyOnNoAnswer();
    }

    public boolean wire() {
        return config.wire();
    }

    /** True when a CCR can go out now: wire mode and the PCRF peer CEA-ready. */
    public boolean canSend() {
        return config.wire() && peerReady.getAsBoolean();
    }

    /**
     * Gx Session-Id (RFC 6733 §8.8) for one IP-CAN session: Origin-Host + Charging-Id. Derived,
     * not stored, so whichever cluster node handles the Delete Session can send the CCR-T.
     */
    public String sessionIdFor(long chargingId) {
        return GxSessionId.of(originHost, chargingId);
    }

    /**
     * Send a CCR (TS 29.212 §5.6.2) without waiting: INITIAL with the UE address, TERMINATION
     * when the PDN connection goes. The CCA comes back as a {@link DiameterAnswerEvent} (or a
     * {@code DiameterTimeoutEvent} from the RA's Tx timer) on the returned Session-Id.
     *
     * @return the Gx Session-Id, or empty when the CCR could not be sent (not wire / peer down)
     */
    public Optional<String> sendCcr(Imsi imsi, String apn, String ueIpv4, long chargingId,
                                    int requestType, long requestNumber) {
        return sendCcr(imsi, apn, ueIpv4, null, chargingId, requestType, requestNumber);
    }

    /**
     * Dual-stack CCR: both the IPv4 address and the IPv6 address (as a /128
     * Framed-IPv6-Prefix, RFC 3162 §2.3) go out when the UE has both
     * (TS 29.212 §5.6.2: "the UE Ipv4 address within the Framed-IP-Address and/or the UE
     * Ipv6 prefix within the Framed-Ipv6-Prefix AVP").
     */
    public Optional<String> sendCcr(Imsi imsi, String apn, String ueIpv4, String ueIpv6,
                                    long chargingId, int requestType, long requestNumber) {
        if (!canSend()) {
            LOG.debug("Gx CCR skipped imsi={} apn={}: wire={} peer-ready={}", imsi, apn, config.wire(),
                    peerReady.getAsBoolean());
            return Optional.empty();
        }
        String sid = sessionIdFor(chargingId);
        try {
            sender.sendCommand(new SendDiameterRequest(sid, GX_APP_ID, CCR_CMD,
                    config.peerHost(), config.destRealm(), Map.of(),
                    ccr(imsi, apn, ueIpv4, ueIpv6, chargingId, requestType, requestNumber)));
            return Optional.of(sid);
        } catch (RuntimeException e) {
            LOG.warn("Gx CCR send failed sid={}: {}", sid, e.toString());
            return Optional.empty();
        }
    }

    /**
     * PCEF-initiated IP-CAN Session Modification (TS 29.212 §4.5.6, §5.6.2): send the CCR-U of one
     * {@link GxUpdate} without waiting. The CCA-U comes back as a {@link DiameterAnswerEvent} (or
     * the RA's Tx timer raises a timeout event) on the same Session-Id.
     *
     * @return the Gx Session-Id, or empty when the CCR could not be sent (not wire / peer down)
     */
    public Optional<String> sendCcrUpdate(GxUpdate update) {        Objects.requireNonNull(update);
        if (!canSend()) {
            LOG.debug("Gx CCR-U skipped imsi={} charging={}: wire={} peer-ready={}",
                    update.imsi().digits(), update.chargingId(), config.wire(), peerReady.getAsBoolean());
            return Optional.empty();
        }
        String sid = sessionIdFor(update.chargingId());
        try {
            sender.sendCommand(new SendDiameterRequest(sid, GX_APP_ID, CCR_CMD,
                    config.peerHost(), config.destRealm(), Map.of(), ccrUpdate(update)));
            return Optional.of(sid);
        } catch (RuntimeException e) {
            LOG.warn("Gx CCR-U send failed sid={}: {}", sid, e.toString());
            return Optional.empty();
        }
    }

    /** CCR-T of a PDN connection that is gone (TS 29.212 §4.5.7), fire-and-forget like the INITIAL path. */
    @Override
    public Optional<String> sendCcrTermination(Imsi imsi, String apn, long chargingId,
                                               long requestNumber) {
        return sendCcr(imsi, apn, null, chargingId, GxAvp.REQUEST_TERMINATION, requestNumber);
    }

    /**
     * Typed CCR-U body (TS 29.212 §5.6.2): Auth-Application-Id, CC-Request-Type UPDATE_REQUEST,
     * CC-Request-Number, Subscription-Id {END-USER_IMSI}, the subscribed access-network information
     * (3GPP-User-Location-Info / 3GPP-MS-TimeZone, §4.5.6 :2640), the Charging-Rule-Report of the
     * terminated bearer(s) (§5.3.18: PCC-Rule-Status INACTIVE, Rule-Failure-Code
     * RESOURCE_ALLOCATION_FAILURE, RAN-NAS-Release-Cause) and the reported Event-Triggers.
     */
    static List<DiameterAvp> ccrUpdate(GxUpdate u) {
        List<DiameterAvp> out = new ArrayList<>();
        out.add(DiameterAvp.u32(GxAvp.AUTH_APPLICATION_ID, GX_APP_ID));
        out.add(DiameterAvp.enum32(GxAvp.CC_REQUEST_TYPE, GxAvp.REQUEST_UPDATE));
        out.add(DiameterAvp.u32(GxAvp.CC_REQUEST_NUMBER, u.requestNumber()));
        out.add(DiameterAvp.grouped(GxAvp.SUBSCRIPTION_ID, 0L, true, List.of(
                DiameterAvp.enum32(GxAvp.SUBSCRIPTION_ID_TYPE, GxAvp.SUBSCRIPTION_END_USER_IMSI),
                DiameterAvp.utf8(GxAvp.SUBSCRIPTION_ID_DATA, u.imsi().digits()))));
        // The APN identifies the IP-CAN session for the PCRF's decision on the update.
        out.add(DiameterAvp.utf8(GxAvp.CALLED_STATION_ID, u.apn()));
        byte[] uli = u.userLocationInfo();
        if (uli != null) {
            out.add(DiameterAvp.octets(USER_LOCATION_INFO, GxAvp.VENDOR_3GPP, uli, false));
        }
        byte[] tz = u.ueTimeZone();
        if (tz != null) {
            out.add(DiameterAvp.octets(MS_TIMEZONE, GxAvp.VENDOR_3GPP, tz, false));
        }
        out.add(chargingRuleReport(u));
        for (long trigger : u.reportedEventTriggers()) {
            out.add(DiameterAvp.enum32(EVENT_TRIGGER, GxAvp.VENDOR_3GPP, trigger, true));
        }
        return List.copyOf(out);
    }

    /**
     * Charging-Rule-Report (TS 29.212 §5.3.18) of a terminated bearer: the affected PCC rule names
     * (when known), PCC-Rule-Status INACTIVE (§5.3.19), Rule-Failure-Code RESOURCE_ALLOCATION_FAILURE
     * (§5.3.38: "the bearer was released") and the RAN/NAS release cause(s) (§5.3.106).
     */
    static DiameterAvp chargingRuleReport(GxUpdate u) {
        List<DiameterAvp> report = new ArrayList<>();
        for (String name : u.affectedRuleNames()) {
            report.add(DiameterAvp.utf8(CHARGING_RULE_NAME, GxAvp.VENDOR_3GPP, name, true));
        }
        report.add(DiameterAvp.enum32(PCC_RULE_STATUS, GxAvp.VENDOR_3GPP,
                PCC_RULE_STATUS_INACTIVE, true));
        report.add(DiameterAvp.enum32(RULE_FAILURE_CODE, GxAvp.VENDOR_3GPP,
                RULE_FAILURE_RESOURCE_ALLOCATION, true));
        for (byte[] cause : u.ranNasReleaseCauses()) {
            report.add(DiameterAvp.octets(RAN_NAS_RELEASE_CAUSE, GxAvp.VENDOR_3GPP, cause, false));
        }
        return DiameterAvp.grouped(CHARGING_RULE_REPORT, GxAvp.VENDOR_3GPP, true, report);
    }


    /**
     * Typed CCR body (TS 29.212 §5.6.2; Session-Id / Origin / Destination come from the RA):
     * Auth-Application-Id, CC-Request-Type, CC-Request-Number, Subscription-Id {END_USER_IMSI},
     * Framed-IP-Address (4 octets) and/or Framed-IPv6-Prefix (/128, RFC 3162 §2.3), IP-CAN-Type
     * 3GPP-EPS, RAT-Type EUTRAN, Called-Station-Id, 3GPP-Charging-Id.
     */
    static List<DiameterAvp> ccr(Imsi imsi, String apn, String ueIpv4, long chargingId,
                                 int requestType, long requestNumber) {
        return ccr(imsi, apn, ueIpv4, null, chargingId, requestType, requestNumber);
    }

    static List<DiameterAvp> ccr(Imsi imsi, String apn, String ueIpv4, String ueIpv6,
                                 long chargingId, int requestType, long requestNumber) {
        List<DiameterAvp> out = new ArrayList<>();
        out.add(DiameterAvp.u32(GxAvp.AUTH_APPLICATION_ID, GX_APP_ID));
        out.add(DiameterAvp.enum32(GxAvp.CC_REQUEST_TYPE, requestType));
        out.add(DiameterAvp.u32(GxAvp.CC_REQUEST_NUMBER, requestNumber));
        out.add(DiameterAvp.grouped(GxAvp.SUBSCRIPTION_ID, 0L, true, List.of(
                DiameterAvp.enum32(GxAvp.SUBSCRIPTION_ID_TYPE, GxAvp.SUBSCRIPTION_END_USER_IMSI),
                DiameterAvp.utf8(GxAvp.SUBSCRIPTION_ID_DATA, imsi.digits()))));
        // TS 29.212 §5.3.22: the PCEF reports the access network charging identifier it
        // assigned, in its own AVP 1022 {503} - never by re-labelling 3GPP-Charging-Id.
        if (chargingId > 0) {
            out.add(accessNetworkChargingIdentifier(chargingId));
        }
        if (requestType == GxAvp.REQUEST_INITIAL) {
            byte[] ip = ipv4(ueIpv4);
            if (ip != null) {
                out.add(DiameterAvp.octets(GxAvp.FRAMED_IP_ADDRESS, 0L, ip, true));
            }
            // A single argument may already be the IPv6 address; a dual-stack UE
            // supplies ueIpv4 and ueIpv6 separately.
            byte[] ipv6 = ipv6Prefix(ueIpv6 != null ? ueIpv6 : (ip == null ? ueIpv4 : null));
            if (ipv6 != null) {
                out.add(DiameterAvp.octets(FRAMED_IPV6_PREFIX, 0L, ipv6, true));
            }
            out.add(DiameterAvp.enum32(GxAvp.IP_CAN_TYPE, GxAvp.VENDOR_3GPP, GxAvp.IP_CAN_3GPP_EPS, true));
            // TS 29.212 Table 5.3.0.1: RAT-Type is V-only (M must not be set).
            out.add(DiameterAvp.enum32(GxAvp.RAT_TYPE, GxAvp.VENDOR_3GPP, GxAvp.RAT_EUTRAN, false));
            out.add(DiameterAvp.utf8(GxAvp.CALLED_STATION_ID, apn));
            if (chargingId > 0) {
                out.add(DiameterAvp.octets(GxAvp.CHARGING_ID_3GPP, GxAvp.VENDOR_3GPP,
                        java.nio.ByteBuffer.allocate(4).putInt((int) chargingId).array(), false));
            }
        }
        return List.copyOf(out);
    }

    /**
     * TS 29.212 §5.3.22: Access-Network-Charging-Identifier-Gx (1022, Grouped, vendor 10415,
     * M-bit) carrying the PCEF-assigned identifier in
     * Access-Network-Charging-Identifier-Value (503, OctetString). The value octets are the
     * four network-order octets of the charging identifier; no Charging-Rule-Name is added,
     * so the identifier applies to the whole IP-CAN session (NOTE 1 of §5.3.22).
     */
    static DiameterAvp accessNetworkChargingIdentifier(long chargingId) {
        return DiameterAvp.grouped(ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, GxAvp.VENDOR_3GPP, true,
                List.of(DiameterAvp.octets(ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                        GxAvp.VENDOR_3GPP,
                        java.nio.ByteBuffer.allocate(4).putInt((int) chargingId).array(), true)));
    }

    private static byte[] ipv4(String dotted) {
        if (dotted == null || dotted.isBlank()) {
            return null;
        }
        try {
            byte[] a = java.net.InetAddress.getByName(dotted.trim()).getAddress();
            return a.length == 4 ? a : null;
        } catch (java.net.UnknownHostException e) {
            return null;
        }
    }

    /** RFC 3162 §2.3 value: Reserved=0, Prefix-Length=128, then 16 network-order octets. */
    private static byte[] ipv6Prefix(String literal) {
        if (literal == null || !literal.matches("[0-9A-Fa-f:]+") || !literal.contains(":")) {
            return null;
        }
        try {
            byte[] address = java.net.InetAddress.getByName(literal).getAddress();
            if (address.length != 16) {
                return null;
            }
            byte[] value = new byte[18];
            value[0] = 0;
            value[1] = (byte) 128;
            System.arraycopy(address, 0, value, 2, address.length);
            return value;
        } catch (java.net.UnknownHostException e) {
            return null;
        }
    }

    /**
     * Policy from a CCA: the PCRF decision, {@code null} when the PCRF refused the session
     * (Result-Code ≠ 2001 — the PDN connection is rejected, TS 29.212 §4.5.1).
     */
    public PolicyDecision decision(String apn, DiameterAnswerEvent cca) {
        return toDecision(apn, cca);
    }

    /**
     * Gx CCA/RAR → {@link GxPolicy}: the Result-Code, CC-Request-Type/-Number (§5.6.2), the complete
     * Event-Trigger subscription list (§4.5.3), the rules to install/remove (§5.3.2, §5.3.3), the
     * default bearer QoS (§5.3.48) and a Session-Release-Cause (§5.3.29).
     */
    public GxPolicy policy(String apn, DiameterAnswerEvent cca) {
        return toPolicy(apn, cca);
    }

    static GxPolicy toPolicy(String apn, DiameterAnswerEvent cca) {
        if (cca == null) {
            return null;
        }
        Map<Integer, String> flat = cca.avps() == null ? Map.of() : cca.avps();
        long rc = cca.resultCode();
        String flatRc = flat.get(RESULT_CODE);
        if (flatRc != null && !flatRc.isBlank()) {
            rc = parseLong(flatRc, rc);
        }
        List<DiameterAvp> typed = cca.avpsStructured() == null ? List.of() : cca.avpsStructured();
        long requestType = u32(find(typed, CC_REQUEST_TYPE), parseLong(flat.get(CC_REQUEST_TYPE), 0L));
        long requestNumber = u32(find(typed, CC_REQUEST_NUMBER), parseLong(flat.get(CC_REQUEST_NUMBER), 0L));
        QosProfile qos = typedDefaultBearerQos(typed);
        if (qos == null && flat.containsKey(DEFAULT_EPS_BEARER_QOS)) {
            qos = parseDefaultBearerQos(flat.get(DEFAULT_EPS_BEARER_QOS));
        }
        DiameterAvp release = find(typed, SESSION_RELEASE_CAUSE);
        Integer releaseCause = release != null ? Integer.valueOf((int) release.asUnsigned32())
                : parseNullableInt(flat.get(SESSION_RELEASE_CAUSE));
        return new GxPolicy(rc, requestType, requestNumber, eventTriggers(flat, typed),
                installRuleNames(flat, typed), removeRuleNames(flat, typed), qos, releaseCause);
    }

    /** Every Event-Trigger(1006) of the answer: flat values (comma-separated) and typed repeats. */
    static List<Long> eventTriggers(Map<Integer, String> flat, List<DiameterAvp> typed) {
        List<Long> out = new ArrayList<>();
        String flatValue = flat.get(EVENT_TRIGGER);
        if (flatValue != null && !flatValue.isBlank()) {
            for (String part : flatValue.split("[|,]")) {
                if (!part.isBlank()) {
                    out.add(parseLong(part, -1L));
                }
            }
        }
        List<DiameterAvp> found = new ArrayList<>();
        collect(typed, EVENT_TRIGGER, found);
        for (DiameterAvp a : found) {
            out.add(a.asUnsigned32());
        }
        return out.stream().filter(v -> v >= 0).distinct().toList();
    }

    /** Rule names to install: the flat rule encoding or structured Charging-Rule-Definition/-Name. */
    static List<String> installRuleNames(Map<Integer, String> flat, List<DiameterAvp> typed) {
        List<String> out = new ArrayList<>();
        String encoded = flat.get(CHARGING_RULE_INSTALL);
        if (encoded != null && !encoded.isBlank()) {
            out.addAll(parseRules(encoded).stream().map(PccRule::name).toList());
        }
        List<DiameterAvp> installs = new ArrayList<>();
        collect(typed, CHARGING_RULE_INSTALL, installs);
        for (DiameterAvp install : installs) {
            for (DiameterAvp child : children(install)) {
                if (child.code() == CHARGING_RULE_DEFINITION) {
                    DiameterAvp name = find(children(child), CHARGING_RULE_NAME);
                    if (name != null && name.asUtf8() != null) {
                        out.add(name.asUtf8());
                    }
                } else if (child.code() == CHARGING_RULE_NAME && child.asUtf8() != null) {
                    out.add(child.asUtf8());
                }
            }
        }
        return out.stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
    }

    /** Rule names to remove: Charging-Rule-Remove(1002) names (structured or flat token list). */
    static List<String> removeRuleNames(Map<Integer, String> flat, List<DiameterAvp> typed) {
        List<String> out = new ArrayList<>();
        String encoded = flat.get(CHARGING_RULE_REMOVE);
        if (encoded != null && !encoded.isBlank()) {
            for (String part : encoded.split("[|,]")) {
                if (!part.isBlank()) {
                    out.add(part.trim());
                }
            }
        }
        List<DiameterAvp> removes = new ArrayList<>();
        collect(typed, CHARGING_RULE_REMOVE, removes);
        for (DiameterAvp remove : removes) {
            for (DiameterAvp child : children(remove)) {
                if (child.code() == CHARGING_RULE_NAME && child.asUtf8() != null) {
                    out.add(child.asUtf8());
                }
            }
        }
        return out.stream().distinct().toList();
    }

    /** Is this answer a Gx CCA (app 16777238, command 272)? */
    public static boolean isCca(DiameterAnswerEvent ev) {
        return ev != null && ev.applicationId() == GX_APP_ID && ev.commandCode() == CCR_CMD;
    }

    /**
     * CCA → {@link PolicyDecision}; {@code null} when the answer is unusable
     * (non-2001 or unparsable rules) so the caller falls back to static.
     */
    static PolicyDecision toDecision(String apn, DiameterAnswerEvent cca) {
        long rc = cca.resultCode();
        Map<Integer, String> avps = cca.avps() == null ? Map.of() : cca.avps();
        String flatRc = avps.get(RESULT_CODE);
        if (flatRc != null && !flatRc.isBlank()) {
            try {
                rc = Long.parseLong(flatRc.trim());
            } catch (NumberFormatException ignored) {
                // keep the event-level result code
            }
        }
        if (rc != RESULT_SUCCESS) {
            return null;
        }
        try {
            List<PccRule> rules = parseRules(avps.get(CHARGING_RULE_INSTALL));
            if (rules.isEmpty()) {
                rules = parseStructuredRules(cca.avpsStructured());
            }
            QosProfile qos = typedDefaultBearerQos(cca.avpsStructured());
            if (qos == null) {
                qos = parseDefaultBearerQos(avps.get(DEFAULT_EPS_BEARER_QOS));
            }
            String ruleName = rules.isEmpty() ? "gx-wire-none" : rules.get(0).name();
            boolean gatingOpen = rules.isEmpty() || rules.get(0).gatingOpen();
            return new PolicyDecision(qos, gatingOpen, ruleName, rules);
        } catch (RuntimeException e) {
            LOG.warn("Gx CCA parse failed apn={}: {}", apn, e.toString());
            return null;
        }
    }

    /** Static fallback — mirrors {@code PcefService.staticByApn} (fail-open). */
    static PolicyDecision staticByApn(String apn) {
        return "ims".equalsIgnoreCase(apn) ? PolicyDecision.ims() : PolicyDecision.staticDefault();
    }

    /** Pipe-joined flat rule encoding (GxHandler.encodeRules contract). */
    static List<PccRule> parseRules(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return List.of();
        }
        List<PccRule> out = new ArrayList<>();
        for (String token : encoded.split("\\|")) {
            if (!token.isBlank()) {
                out.add(parseRule(token));
            }
        }
        return List.copyOf(out);
    }

    private static PccRule parseRule(String token) {
        Map<String, String> kv = splitKv(token);
        int[] arp = parseTriple(kv.get("arp"), 8, 0, 1);
        long[] mbr = parsePair(kv.get("mbr"), 1_000_000_000L);
        long[] gbr = parsePair(kv.get("gbr"), 0L);
        return new PccRule(
                kv.getOrDefault("name", "gx-unknown"),
                parseInt(kv.get("qci"), 9),
                arp[0], arp[1] != 0, arp[2] != 0,
                mbr[0], mbr[1], gbr[0], gbr[1],
                parseNullableInt(kv.get("ratingGroup")),
                dashToNull(kv.get("serviceId")),
                kv.getOrDefault("flow", ""),
                Boolean.parseBoolean(kv.getOrDefault("gating", "true")));
    }

    /**
     * Default-EPS-Bearer-QoS {QCI, ARP} (TS 29.212 §5.3.48) and the command-level QoS-Information
     * APN-AMBR (§5.3.15) of a typed CCA; null when the CCA carries no Default-EPS-Bearer-QoS.
     */
    static QosProfile typedDefaultBearerQos(List<DiameterAvp> avps) {
        if (avps == null) {
            return null;
        }
        DiameterAvp dq = null;
        DiameterAvp ambr = null;
        for (DiameterAvp a : avps) {
            if (a.code() == GxAvp.DEFAULT_EPS_BEARER_QOS) {
                dq = a;
            } else if (a.code() == GxAvp.QOS_INFORMATION) {
                ambr = a;
            }
        }
        if (dq == null) {
            return null;
        }
        QosProfile d = QosProfile.pilotDefault();
        List<DiameterAvp> q = children(dq);
        int qci = (int) u32(find(q, QOS_CLASS_IDENTIFIER), d.qci());
        int prio = d.arpPriority();
        boolean cap = d.preemptionCapability();
        boolean vuln = d.preemptionVulnerability();
        DiameterAvp arp = find(q, ALLOCATION_RETENTION_PRIORITY);
        if (arp != null) {
            List<DiameterAvp> a = children(arp);
            prio = (int) u32(find(a, PRIORITY_LEVEL), prio);
            // Pre-emption-Capability / -Vulnerability: 0 = ENABLED, 1 = DISABLED (§5.3.46 / §5.3.47).
            DiameterAvp pc = find(a, PRE_EMPTION_CAPABILITY);
            DiameterAvp pv = find(a, PRE_EMPTION_VULNERABILITY);
            if (pc != null) {
                cap = pc.asUnsigned32() == 0L;
            }
            if (pv != null) {
                vuln = pv.asUnsigned32() == 0L;
            }
        }
        long ul = d.apnAmbrUlBps();
        long dl = d.apnAmbrDlBps();
        if (ambr != null) {
            ul = u32(find(children(ambr), GxAvp.APN_AGGREGATE_MAX_BITRATE_UL), ul);
            dl = u32(find(children(ambr), GxAvp.APN_AGGREGATE_MAX_BITRATE_DL), dl);
        }
        return new QosProfile(qci, prio, cap, vuln, ul, dl, d.ueAmbrUlBps(), d.ueAmbrDlBps());
    }

    /** Default-EPS-Bearer-QoS flat string → QosProfile (pilot default on miss). */
    static QosProfile parseDefaultBearerQos(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return QosProfile.pilotDefault();
        }
        Map<String, String> kv = splitKv(encoded);
        int[] arp = parseTriple(kv.get("arp"), 8, 0, 1);
        long[] apnAmbr = parsePair(kv.get("apnAmbr"), 1_000_000_000L);
        long[] ueAmbr = parsePair(kv.get("ueAmbr"), 1_000_000_000L);
        return new QosProfile(parseInt(kv.get("qci"), 9), arp[0], arp[1] != 0, arp[2] != 0,
                apnAmbr[0], apnAmbr[1], ueAmbr[0], ueAmbr[1]);
    }

    private static Map<String, String> splitKv(String encoded) {
        Map<String, String> kv = new LinkedHashMap<>();
        for (String part : encoded.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                kv.put(part.substring(0, eq), part.substring(eq + 1));
            }
        }
        return kv;
    }

    /** Structured Charging-Rule-Install(1001) fallback parse. */
    static List<PccRule> parseStructuredRules(List<DiameterAvp> avps) {
        DiameterAvp install = find(avps, CHARGING_RULE_INSTALL);
        if (install == null) {
            return List.of();
        }
        List<PccRule> out = new ArrayList<>();
        for (DiameterAvp def : children(install)) {
            if (def.code() == CHARGING_RULE_DEFINITION) {
                out.add(parseStructuredRule(def));
            }
        }
        return List.copyOf(out);
    }

    private static PccRule parseStructuredRule(DiameterAvp def) {
        List<DiameterAvp> body = children(def);
        String name = utf8(find(body, CHARGING_RULE_NAME));
        int qci = 9, prio = 8;
        boolean cap = false, vuln = true;
        long mbrUl = 1_000_000_000L, mbrDl = 1_000_000_000L, gbrUl = 0L, gbrDl = 0L;
        DiameterAvp qos = find(body, QOS_INFORMATION);
        if (qos != null) {
            List<DiameterAvp> q = children(qos);
            qci = (int) u32(find(q, QOS_CLASS_IDENTIFIER), 9L);
            mbrUl = u32(find(q, MAX_REQUESTED_BANDWIDTH_UL), mbrUl);
            mbrDl = u32(find(q, MAX_REQUESTED_BANDWIDTH_DL), mbrDl);
            gbrUl = u32(find(q, GUARANTEED_BITRATE_UL), 0L);
            gbrDl = u32(find(q, GUARANTEED_BITRATE_DL), 0L);
            DiameterAvp arp = find(q, ALLOCATION_RETENTION_PRIORITY);
            if (arp != null) {
                List<DiameterAvp> a = children(arp);
                prio = (int) u32(find(a, PRIORITY_LEVEL), 8L);
                // §5.3.46 / §5.3.47: 0 = ENABLED, 1 = DISABLED.
                cap = u32(find(a, PRE_EMPTION_CAPABILITY), 1L) == 0L;
                vuln = u32(find(a, PRE_EMPTION_VULNERABILITY), 1L) == 0L;
            }
        }
        Integer ratingGroup = null;
        DiameterAvp rg = find(body, RATING_GROUP);
        if (rg != null) {
            ratingGroup = (int) rg.asUnsigned32();
        }
        String serviceId = null;
        DiameterAvp si = find(body, SERVICE_IDENTIFIER);
        if (si != null) {
            serviceId = Long.toString(si.asUnsigned32());
        }
        String flow = "";
        boolean gating = true;
        DiameterAvp flowInfo = find(body, FLOW_INFORMATION);
        if (flowInfo != null) {
            List<DiameterAvp> f = children(flowInfo);
            DiameterAvp fd = find(f, FLOW_DESCRIPTION);
            if (fd != null && fd.asOctets() != null) {
                flow = new String(fd.asOctets(), StandardCharsets.UTF_8);
            }
            DiameterAvp fs = find(f, FLOW_STATUS);
            if (fs != null) {
                // TS 29.214 §5.3.11: 0/1/2 = enabled (UL / DL / both), 3 = DISABLED, 4 = REMOVED.
                gating = fs.asUnsigned32() <= 2L;
            }
        }
        return new PccRule(name == null || name.isBlank() ? "gx-unknown" : name,
                qci, prio, cap, vuln, mbrUl, mbrDl, gbrUl, gbrDl,
                ratingGroup, serviceId, flow, gating);
    }

    // ---- small AVP helpers --------------------------------------------------

    private static DiameterAvp find(List<DiameterAvp> avps, int code) {
        if (avps == null) {
            return null;
        }
        for (DiameterAvp avp : avps) {
            if (avp == null) {
                continue;
            }
            if (avp.code() == code) {
                return avp;
            }
            DiameterAvp nested = find(avp.children(), code);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    /** Every AVP of {@code code}, depth-first, for repeated AVPs (Event-Trigger, rule groups). */
    private static void collect(List<DiameterAvp> avps, int code, List<DiameterAvp> out) {
        if (avps == null) {
            return;
        }
        for (DiameterAvp avp : avps) {
            if (avp == null) {
                continue;
            }
            if (avp.code() == code) {
                out.add(avp);
            } else {
                collect(avp.children(), code, out);
            }
        }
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

    private static List<DiameterAvp> children(DiameterAvp avp) {
        return avp == null || avp.children() == null ? List.of() : avp.children();
    }

    private static long u32(DiameterAvp avp, long def) {
        return avp == null ? def : avp.asUnsigned32();
    }

    private static String utf8(DiameterAvp avp) {
        return avp == null ? null : avp.asUtf8();
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.isBlank()) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static Integer parseNullableInt(String s) {
        if (s == null || s.isBlank() || "-".equals(s.trim())) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String dashToNull(String s) {
        return s == null || s.isBlank() || "-".equals(s.trim()) ? null : s.trim();
    }

    private static int[] parseTriple(String s, int d0, int d1, int d2) {
        int[] out = {d0, d1, d2};
        if (s == null || s.isBlank()) {
            return out;
        }
        String[] parts = s.split(",");
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignored) {
                // keep default component
            }
        }
        return out;
    }

    private static long[] parsePair(String s, long def) {
        long[] out = {def, def};
        if (s == null || s.isBlank()) {
            return out;
        }
        String[] parts = s.split(",");
        for (int i = 0; i < Math.min(2, parts.length); i++) {
            try {
                out[i] = Long.parseLong(parts[i].trim());
            } catch (NumberFormatException ignored) {
                // keep default component
            }
        }
        return out;
    }

    // ---- status accessors -----------------------------------------------------

    public GxWireConfig config() {
        return config;
    }

    public boolean wireEnabled() {
        return config.wire();
    }

    public boolean peerReady() {
        return peerReady.getAsBoolean();
    }


}
