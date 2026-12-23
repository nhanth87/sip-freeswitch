package et.epc.pcrf;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Typed Rx codec and W12 audio policy derivation (TS 29.214). */
public final class RxHandler {

    private static final Logger LOG = LogManager.getLogger(RxHandler.class);

    public static final long APP_ID = 16_777_236L;
    public static final int AA_CMD = 265;
    public static final int RA_CMD = 258;
    public static final int AS_CMD = 274;
    public static final int ST_CMD = 275;

    public static final int RESULT_CODE = 268;
    public static final int AUTH_APPLICATION_ID = 258;
    public static final int AUTH_SESSION_STATE = 277;
    public static final int EXPERIMENTAL_RESULT = 297;
    public static final int EXPERIMENTAL_RESULT_CODE = 298;
    public static final int VENDOR_ID = 266;
    public static final int FRAMED_IP_ADDRESS = 8;
    public static final int FRAMED_IPV6_PREFIX = 97;
    public static final int ABORT_CAUSE = 500;
    public static final int ACCESS_NETWORK_CHARGING_IDENTIFIER = 502;
    public static final int ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE = 503;
    public static final int FLOW_DESCRIPTION = 507;
    public static final int FLOW_NUMBER = 509;
    public static final int FLOW_STATUS = 511;
    public static final int FLOW_USAGE = 512;
    public static final int SPECIFIC_ACTION = 513;
    public static final int FLOWS = 510;
    public static final int MEDIA_COMPONENT_STATUS = 549;
    public static final int CONTENT_VERSION = 552;
    public static final int MAX_REQUESTED_BANDWIDTH_DL = 515;
    public static final int MAX_REQUESTED_BANDWIDTH_UL = 516;
    public static final int MEDIA_COMPONENT_DESCRIPTION = 517;
    public static final int MEDIA_COMPONENT_NUMBER = 518;
    public static final int MEDIA_SUB_COMPONENT = 519;
    public static final int MEDIA_TYPE = 520;
    public static final int RR_BANDWIDTH = 521;
    public static final int RS_BANDWIDTH = 522;
    public static final int RX_REQUEST_TYPE = 533;
    public static final int AF_APPLICATION_IDENTIFIER = 504;
    public static final int RE_AUTH_REQUEST_TYPE = 285;

    public static final long MEDIA_TYPE_AUDIO = 0L;
    public static final long MEDIA_TYPE_VIDEO = 1L;
    public static final long FLOW_USAGE_NO_INFORMATION = 0L;
    public static final long FLOW_USAGE_RTCP = 1L;
    public static final long FLOW_ENABLED_UPLINK = 0L;
    public static final long FLOW_ENABLED_DOWNLINK = 1L;
    public static final long FLOW_ENABLED = 2L;
    public static final long FLOW_DISABLED = 3L;
    public static final long FLOW_REMOVED = 4L;
    public static final long SPECIFIC_ACTION_IP_CAN_CHANGE = 6L;
    public static final long DEFAULT_IP_CAN_EPS = 5L;

    public static final long SUCCESS = 2001L;
    public static final long INVALID_SERVICE_INFORMATION = 5061L;
    public static final long FILTER_RESTRICTIONS = 5062L;
    public static final long REQUESTED_SERVICE_NOT_AUTHORIZED = 5063L;
    public static final long IP_CAN_SESSION_NOT_AVAILABLE = 5065L;
    public static final long TEMPORARILY_NOT_AUTHORIZED = 4261L;
    public static final long RESOURCE_ALLOCATION_FAILURE = 10L;
    public static final long SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION = 9L;

    private static final long UINT32_MAX = 0xffff_ffffL;

    private final RxSettings settings;
    private final PcrfService pcrf;

    public RxHandler(PcrfService pcrf) {
        this(pcrf, RxSettings.fromSystem());
    }

    public RxHandler(RxSettings settings) {
        this(null, settings);
    }

    public RxHandler(PcrfService pcrf, RxSettings settings) {
        this.pcrf = pcrf;
        this.settings = Objects.requireNonNull(settings);
    }

    /** Parse only typed groups; the flat IPv4 fallback exists for legacy in-process callers. */
    public RxAar parseAar(DiameterRequestEvent req) {
        Objects.requireNonNull(req);
        List<DiameterAvp> typed = req.avpsStructured() == null ? List.of() : req.avpsStructured();
        Map<Integer, String> flat = req.avps() == null ? Map.of() : req.avps();
        String ip = null;
        DiameterAvp framed = first(typed, FRAMED_IP_ADDRESS);
        if (framed != null) {
            if (framed.vendorId() != 0L || framed.type() != DiameterAvp.Type.OCTET_STRING
                    || !framed.mandatory() || framed.asOctets() == null
                    || framed.asOctets().length != 4) {
                throw new IllegalArgumentException("Framed-IP-Address has invalid Diameter AVP header/value type");
            }
            ip = ipv4(framed.asOctets());
        }
        if (ip == null) {
            ip = canonicalIpv4(flat.get(FRAMED_IP_ADDRESS));
        }
        String ipv6Prefix = null;
        DiameterAvp framedIpv6 = first(typed, FRAMED_IPV6_PREFIX);
        if (framedIpv6 != null) {
            if (framedIpv6.vendorId() != 0L || framedIpv6.type() != DiameterAvp.Type.OCTET_STRING
                    || !framedIpv6.mandatory()) {
                throw new IllegalArgumentException("Framed-IPv6-Prefix has invalid Diameter AVP header/value type");
            }
            ipv6Prefix = Ipv6Prefix.parse(framedIpv6.asOctets());
        }
        List<Long> actions = new ArrayList<>();
        for (DiameterAvp a : all(typed, SPECIFIC_ACTION)) {
            actions.add(a.asUnsigned32());
        }
        if (actions.isEmpty() && flat.get(SPECIFIC_ACTION) != null) {
            actions.add(parseLong(flat.get(SPECIFIC_ACTION), -1L));
        }
        List<RxAar.Component> components = new ArrayList<>();
        for (DiameterAvp mcd : all(typed, MEDIA_COMPONENT_DESCRIPTION)) {
            components.add(component(mcd));
        }
        DiameterAvp requestType = first(typed, RX_REQUEST_TYPE);
        Long rxRequestType = requestType == null ? null : requestType.asUnsigned32();
        return new RxAar(req.sessionId(), ip, ipv6Prefix, req.originHost(), req.originRealm(),
                List.copyOf(actions), List.copyOf(components), rxRequestType);
    }

    private static RxAar.Component component(DiameterAvp mcd) {
        List<DiameterAvp> body = children(mcd);
        List<RxAar.SubComponent> subs = new ArrayList<>();
        for (DiameterAvp sub : all(body, MEDIA_SUB_COMPONENT)) {
            List<DiameterAvp> sb = children(sub);
            List<String> filters = new ArrayList<>();
            for (DiameterAvp f : all(sb, FLOW_DESCRIPTION)) {
                filters.add(text(f));
            }
            subs.add(new RxAar.SubComponent(
                    uintOr(first(sb, FLOW_NUMBER), -1L),
                    uintOr(first(sb, FLOW_USAGE), FLOW_USAGE_NO_INFORMATION),
                    nullableUint(first(sb, FLOW_STATUS)),
                    nullableUint(first(sb, MAX_REQUESTED_BANDWIDTH_UL)),
                    nullableUint(first(sb, MAX_REQUESTED_BANDWIDTH_DL)),
                    List.copyOf(filters)));
        }
        return new RxAar.Component(
                uintOr(first(body, MEDIA_COMPONENT_NUMBER), -1L),
                uintOr(first(body, MEDIA_TYPE), -1L),
                uintOr(first(body, FLOW_STATUS), -1L),
                nullableUint(first(body, MAX_REQUESTED_BANDWIDTH_UL)),
                nullableUint(first(body, MAX_REQUESTED_BANDWIDTH_DL)),
                nullableUint(first(body, RR_BANDWIDTH)),
                nullableUint(first(body, RS_BANDWIDTH)),
                List.copyOf(subs), nullableUint64(first(body, CONTENT_VERSION)));
    }

    /**
     * Build RTP and explicitly identified RTCP rules. TS 29.214 §5.3.18 gives
     * subcomponent bandwidth precedence; §4.4.3 forces identified RTCP gates on.
     * RTCP authorized bandwidth follows TS 29.213 §6.3 Table 6.3.1 (RR+RS, else
     * 5 % of the requested bandwidth with RS/RR, else the operator setting).
     */
    public List<RxPccRule> dynamicRules(RxAar aar) {
        if (aar.components().isEmpty()) {
            throw new RxFailure(INVALID_SERVICE_INFORMATION, "Media-Component-Description is required");
        }
        boolean streamingOnly = streamingOnly(aar);
        List<RxPccRule> out = new ArrayList<>();
        for (RxAar.Component component : aar.components()) {
            if (component.number() < 0 || component.number() > UINT32_MAX
                    || component.mediaType() != MEDIA_TYPE_AUDIO
                    && component.mediaType() != MEDIA_TYPE_VIDEO
                    || component.subComponents().isEmpty()) {
                throw new RxFailure(INVALID_SERVICE_INFORMATION, "unsupported or incomplete media component");
            }
            int qci;
            if (component.mediaType() == MEDIA_TYPE_AUDIO) {
                qci = settings.audioQci();
            } else if (settings.videoQci() != null) {
                qci = settings.videoQci();
            } else {
                // TS 29.213 §6.3 Table 6.3.1: video QCI 2 (conversational) or 4
                // (streaming, i.e. only one flow direction in the AF session).
                qci = streamingOnly ? 4 : 2;
            }
            for (RxAar.SubComponent sub : component.subComponents()) {
                RxPccRule rule = rule(aar.sessionId(), component, sub, qci);
                if (rule != null) {
                    out.add(rule);
                }
            }
        }
        return List.copyOf(out);
    }

    private RxPccRule rule(String afSessionId, RxAar.Component component,
                           RxAar.SubComponent sub, int qci) {
        if (sub.flowNumber() < 0 || sub.flowNumber() > UINT32_MAX
                || sub.flowUsage() != FLOW_USAGE_NO_INFORMATION
                && sub.flowUsage() != FLOW_USAGE_RTCP) {
            throw new RxFailure(INVALID_SERVICE_INFORMATION, "invalid media subcomponent");
        }
        boolean rtcp = sub.flowUsage() == FLOW_USAGE_RTCP;
        long afStatus = sub.flowStatus() != null ? sub.flowStatus() : component.flowStatus();
        if (afStatus < FLOW_ENABLED_UPLINK || afStatus > FLOW_REMOVED) {
            throw new RxFailure(INVALID_SERVICE_INFORMATION, "Flow-Status is required");
        }
        if (afStatus == FLOW_REMOVED) {
            return null; // TS 29.214 §5.3.16: the SBB removes the previous deterministic rule.
        }
        List<RxFlow> flows = flows(sub.flowDescriptions());
        long status = rtcp ? FLOW_ENABLED : afStatus;
        Long ul;
        Long dl;
        if (rtcp) {
            // TS 29.213 §6.3 Table 6.3.1 RTCP branch: both RR and RS -> their sum;
            // otherwise MAX[5 % of Max-Requested-Bandwidth, RS or RR]; with no
            // requested bandwidth the operator setting applies.
            Long rr = component.rrBandwidth();
            Long rs = component.rsBandwidth();
            if (rr != null && rs != null) {
                ul = rr + rs;
                dl = rr + rs;
            } else {
                Long mrbUl = sub.maxRequestedUl() != null
                        ? sub.maxRequestedUl() : component.maxRequestedUl();
                Long mrbDl = sub.maxRequestedDl() != null
                        ? sub.maxRequestedDl() : component.maxRequestedDl();
                ul = rtcpRate(mrbUl, rr, rs, settings.rtcpDefaultUlBps());
                dl = rtcpRate(mrbDl, rr, rs, settings.rtcpDefaultDlBps());
            }
        } else {
            ul = sub.maxRequestedUl() != null ? sub.maxRequestedUl() : component.maxRequestedUl();
            dl = sub.maxRequestedDl() != null ? sub.maxRequestedDl() : component.maxRequestedDl();
        }
        if (ul == null || dl == null || ul <= 0 || dl <= 0 || ul > UINT32_MAX || dl > UINT32_MAX) {
            throw new RxFailure(INVALID_SERVICE_INFORMATION, "UL/DL bandwidth is required in bits/s");
        }
        String name = ruleName(afSessionId, component.number(), sub.flowNumber(), rtcp);
        return new RxPccRule(component.number(), sub.flowNumber(), rtcp, name,
                qci, settings.audioArpPriority(),
                settings.audioPreemptionCapable(), settings.audioPreemptionVulnerable(),
                ul, dl, ul, dl, status, flows, component.contentVersion());
    }

    /**
     * TS 29.213 §6.3 Table 6.3.1: streaming means only uplink or only downlink Flow-Description
     * AVPs are supplied for all audio/video IP flows without Flow-Usage RTCP.
     */
    private static boolean streamingOnly(RxAar aar) {
        int direction = 0;
        boolean any = false;
        for (RxAar.Component component : aar.components()) {
            for (RxAar.SubComponent sub : component.subComponents()) {
                if (sub.flowUsage() == FLOW_USAGE_RTCP) {
                    continue;
                }
                for (String description : sub.flowDescriptions()) {
                    int current = validateFilter(description);
                    if (direction != 0 && current != direction) {
                        return false;
                    }
                    direction = current;
                    any = true;
                }
            }
        }
        return any;
    }

    /** TS 29.213 §6.3 Table 6.3.1 RTCP rate; a null result is refused by the caller as 5061. */
    private static Long rtcpRate(Long mrb, Long rr, Long rs, Long operatorDefault) {
        if (mrb == null || mrb <= 0) {
            return operatorDefault;
        }
        long fivePercent = Math.max(1L, Math.round(mrb * 0.05d));
        if (rs != null && rr == null) {
            return Math.max(fivePercent, rs);
        }
        if (rs == null && rr != null) {
            return Math.max(fivePercent, rr);
        }
        return fivePercent;
    }

    private static List<RxFlow> flows(List<String> descriptions) {
        // TS 29.214 §5.3.18: Media-Sub-Component carries 0*2 Flow-Description (UL and/or DL).
        if (descriptions.size() > 2) {
            throw new RxFailure(INVALID_SERVICE_INFORMATION, "at most two Flow-Descriptions");
        }
        List<RxFlow> out = new ArrayList<>(descriptions.size());
        for (String description : descriptions) {
            int direction = validateFilter(description);
            if (out.stream().anyMatch(f -> f.direction() == direction)) {
                throw new RxFailure(INVALID_SERVICE_INFORMATION, "duplicate filter direction");
            }
            out.add(new RxFlow(description, direction));
        }
        return List.copyOf(out);
    }

    private static Optional<IpCanSession> bindIpCan(PcrfService service, RxAar aar) {
        Optional<IpCanSession> ipv4 = aar.ueIpv4() == null
                ? Optional.empty() : service.ipCanByIpv4(aar.ueIpv4());
        Optional<IpCanSession> ipv6 = Optional.empty();
        if (aar.ueIpv6Prefix() != null) {
            // TS 29.214 §4.4.1 line 956 requires the full UE address for session binding.
            int slash = aar.ueIpv6Prefix().lastIndexOf('/');
            if (slash < 0 || !"128".equals(aar.ueIpv6Prefix().substring(slash + 1))) {
                return Optional.empty();
            }
            ipv6 = service.ipCanByIpv6(aar.ueIpv6Prefix().substring(0, slash));
        }
        if (aar.ueIpv4() != null && aar.ueIpv6Prefix() != null) {
            return ipv4.isPresent() && ipv6.isPresent()
                    && ipv4.get().sessionId().equals(ipv6.get().sessionId()) ? ipv4 : Optional.empty();
        }
        return aar.ueIpv4() != null ? ipv4 : ipv6;
    }

    /** TS 29.214 §5.3.8 Rx IPFilterRule restrictions; violations map to 5062. */
    static int validateFilter(String description) {
        if (description == null || description.isBlank()) {
            throw new RxFailure(FILTER_RESTRICTIONS, "empty Flow-Description");
        }
        String lower = description.toLowerCase(Locale.ROOT);
        if (lower.contains("!") || lower.matches(".*\\bassigned\\b.*")) {
            throw new RxFailure(FILTER_RESTRICTIONS, "inversion/assigned is forbidden on Rx");
        }
        String[] t = description.trim().split("\\s+");
        if (t.length < 7 || !t[0].equalsIgnoreCase("permit")
                || !t[3].equalsIgnoreCase("from")) {
            throw new RxFailure(FILTER_RESTRICTIONS, "invalid IPFilterRule");
        }
        int direction;
        if (t[1].equalsIgnoreCase("in")) {
            direction = 2; // TS 29.212 §5.3.65 UPLINK
        } else if (t[1].equalsIgnoreCase("out")) {
            direction = 1; // TS 29.212 §5.3.65 DOWNLINK
        } else {
            throw new RxFailure(FILTER_RESTRICTIONS, "filter direction must be in or out");
        }
        int to = -1;
        for (int i = 4; i < t.length; i++) {
            if (t[i].equalsIgnoreCase("to")) {
                if (to >= 0) {
                    throw new RxFailure(FILTER_RESTRICTIONS, "multiple destination separators");
                }
                to = i;
            }
        }
        if (to < 5 || to != t.length - 2 && to != t.length - 3
                || to - 4 > 2 || t.length - to - 1 > 2) {
            throw new RxFailure(FILTER_RESTRICTIONS, "invalid source/destination or options");
        }
        if (to - 4 == 2) {
            validatePort(t[5]);
        }
        if (t.length - to - 1 == 2) {
            validatePort(t[to + 2]);
        } else if (!"tcp".equalsIgnoreCase(t[2])) {
            // §5.3.8 NOTE 2: only for TCP may the destination port be omitted.
            throw new RxFailure(FILTER_RESTRICTIONS, "destination port is required for " + t[2]);
        }
        return direction;
    }

    private static void validatePort(String token) {
        if (token.contains(",") || token.contains("-") || !token.chars().allMatch(Character::isDigit)) {
            throw new RxFailure(FILTER_RESTRICTIONS, "port lists/ranges are forbidden");
        }
        try {
            int port = Integer.parseInt(token);
            if (port < 0 || port > 65_535) {
                throw new RxFailure(FILTER_RESTRICTIONS, "port out of range");
            }
        } catch (NumberFormatException e) {
            throw new RxFailure(FILTER_RESTRICTIONS, "invalid port");
        }
    }

    /** AAA head/body (TS 29.214 §5.6.2); errors carry Experimental-Result and no Result-Code. */
    public List<DiameterAvp> aaaStructured(Long ipCanType, Long ratType, Long experimental) {
        return aaaStructured(ipCanType, ratType, experimental, List.of());
    }

    /** AAA body with the optional Access-Network-Charging-Identifier(s) of the IP-CAN session. */
    public List<DiameterAvp> aaaStructured(Long ipCanType, Long ratType, Long experimental,
                                           List<DiameterAvp> anChargingIdentifiers) {
        return aaaBody(ipCanType, ratType, experimental, anChargingIdentifiers);
    }

    /** Rx RAR uses Specific-Action, never Re-Auth-Request-Type (TS 29.214 §5.6.3). */
    public List<DiameterAvp> rarStructured(RxAfSession session) {
        List<DiameterAvp> out = new ArrayList<>();
        out.add(DiameterAvp.u32(AUTH_APPLICATION_ID, APP_ID));
        out.add(DiameterAvp.enum32(SPECIFIC_ACTION, GxHandler.VENDOR_3GPP,
                SPECIFIC_ACTION_IP_CAN_CHANGE, true));
        if (session != null) {
            out.add(DiameterAvp.enum32(GxHandler.IP_CAN_TYPE, GxHandler.VENDOR_3GPP,
                    session.ipCanType() == null ? DEFAULT_IP_CAN_EPS : session.ipCanType(), true));
            if (session.ratType() != null) {
                out.add(DiameterAvp.enum32(GxHandler.RAT_TYPE, GxHandler.VENDOR_3GPP,
                        session.ratType(), false));
            }
        } else {
            out.add(DiameterAvp.enum32(GxHandler.IP_CAN_TYPE, GxHandler.VENDOR_3GPP,
                    DEFAULT_IP_CAN_EPS, true));
        }
        return List.copyOf(out);
    }

    /** ASR head/body (TS 29.214 §5.6.7). */
    public List<DiameterAvp> asrStructured(long abortCause) {
        return List.of(
                DiameterAvp.u32(AUTH_APPLICATION_ID, APP_ID),
                DiameterAvp.enum32(ABORT_CAUSE, GxHandler.VENDOR_3GPP, abortCause, true));
    }

    public static DiameterAvp experimentalResult(long code) {
        return DiameterAvp.grouped(EXPERIMENTAL_RESULT, 0L, true, List.of(
                DiameterAvp.u32(VENDOR_ID, 0L, GxHandler.VENDOR_3GPP, true),
                DiameterAvp.u32(EXPERIMENTAL_RESULT_CODE, 0L, code, true)));
    }

    // ---------------------------------------------------------------------
    // Rx procedures (TS 29.214 §4.4.1 initial, §4.4.2 update, §4.4.4 end).
    // The SBB owns the RA port; this class only plans the answer/requests.
    // ---------------------------------------------------------------------

    public static final long RX_REQUEST_TYPE_INITIAL = 0L;
    public static final long RX_REQUEST_TYPE_UPDATE = 1L;
    /** RFC 6733 DIAMETER_UNKNOWN_SESSION_ID. */
    public static final long UNKNOWN_SESSION_ID = 5002L;
    /** RFC 6733 DIAMETER_MISSING_AVP. */
    public static final long MISSING_AVP = 5005L;
    /** RFC 6733 DIAMETER_INVALID_AVP_VALUE. */
    public static final long INVALID_AVP_VALUE = 5004L;
    /** RFC 6733 DIAMETER_UNABLE_TO_COMPLY. */
    public static final long UNABLE_TO_COMPLY = 5012L;

    /**
     * Planned reaction to one inbound Rx request: the answer to send (may be
     * deferred until the Gx RAA) plus any requests the SBB must emit first.
     */
    public record RxPlan(SendDiameterAnswer answer, List<SendDiameterRequest> requests) {
        public RxPlan {
            requests = requests == null ? List.of() : List.copyOf(requests);
        }

        public boolean deferred() {
            return answer == null;
        }
    }

    /**
     * AAR (TS 29.214 §4.4.1): bind to the IP-CAN session by Framed-IP-Address
     * (§4.4.1, binding in TS 29.213), derive the dynamic rules and push them to
     * the PCEF with a Gx RAR (TS 29.212 §5.6.4). The AAA is sent when the RAA
     * arrives, which §4.4.1 permits ("before or in parallel"); if another Gx
     * procedure already owns the RAR slot the AAA goes first and the RAR follows
     * when the slot frees.
     */
    public RxPlan handleAar(DiameterRequestEvent req) {
        PcrfService service = requirePcrf();
        if (!service.rxStoreAvailable()) {
            // No durable AF store: refuse visibly instead of losing the session.
            return new RxPlan(aaaBase(req, UNABLE_TO_COMPLY), List.of());
        }
        RxAar aar;
        try {
            aar = parseAar(req);
        } catch (RuntimeException e) {
            // RFC 6733 §7 bullets (:4946-4948) + §7.1.5 (:5176-5180): an AVP value the PCRF cannot process -> 5004, visibly.
            LOG.warn("Rx AAR refused session={}: {}", req.sessionId(), e.toString());
            return new RxPlan(aaaBase(req, INVALID_AVP_VALUE), List.of());
        }
        if (aar.ueIpv4() == null && aar.ueIpv6Prefix() == null) {
            // No Framed-IP-Address/Framed-Ipv6-Prefix: session binding cannot be executed (§4.4.1 -> 5065).
            return new RxPlan(aaaExperimental(req, null, IP_CAN_SESSION_NOT_AVAILABLE), List.of());
        }
        Optional<IpCanSession> ipCan = bindIpCan(service, aar);
        if (ipCan.isEmpty()) {
            // §4.4.1: session binding failed -> Experimental IP-CAN_SESSION_NOT_AVAILABLE.
            return new RxPlan(aaaExperimental(req, null, IP_CAN_SESSION_NOT_AVAILABLE), List.of());
        }
        IpCanSession session = ipCan.get();
        Optional<RxAfSession> previous = service.afSession(aar.sessionId());
        boolean update = aar.requestType() != null && aar.requestType() == RX_REQUEST_TYPE_UPDATE;
        if (update && previous.isEmpty()) {
            // §4.4.2: no existing session for a modified Rx session -> 5002 is allowed.
            return new RxPlan(aaaBase(req, UNKNOWN_SESSION_ID), List.of());
        }
        if (previous.filter(old -> old.state() == RxAfSession.State.PENDING_INSTALL
                        || old.state() == RxAfSession.State.PENDING_REMOVE
                        || old.state() == RxAfSession.State.PENDING_NOTIFICATION).isPresent()) {
            // §4.4.2: the AF must wait for the previous AA-Answer (and for the answer to a
            // PCRF-initiated RAR); refuse instead of overwriting the correlated operation.
            return new RxPlan(aaaBase(req, UNABLE_TO_COMPLY), List.of());
        }
        List<RxPccRule> rules;
        try {
            rules = dynamicRules(aar);
        } catch (RxFailure failure) {
            return new RxPlan(aaaExperimental(req, session, failure.resultCode()), List.of());
        }
        List<String> remove = previous.map(old -> old.rules().stream()
                        .map(RxPccRule::name)
                        .filter(name -> rules.stream().noneMatch(r -> r.name().equals(name)))
                        .toList())
                .orElse(List.of());
        String operationId = UUID.randomUUID().toString();
        RxAfSession af = new RxAfSession(aar.sessionId(), session.sessionId(), aar.ueIpv4(),
                aar.ueIpv6Prefix(),
                aar.originHost(), aar.originRealm(), session.originHost(), session.originRealm(),
                session.ipCanType(), session.ratType(), aar.specificActions(), rules, remove,
                RxAfSession.State.PENDING_INSTALL, operationId,
                req.hopByHopId(), req.endToEndId(), null);
        service.saveAfSession(af);
        GxRarOperation operation = new GxRarOperation(session.sessionId(), af.afSessionId(),
                operationId, GxRarOperation.Purpose.INSTALL);
        if (service.tryStartGxRar(operation)) {
            return new RxPlan(null, List.of(gxRar(session, af)));
        }
        // One outstanding Gx RAR per IP-CAN session (TS 29.212 §5.6.4); the queued
        // AF procedure is started from onGxAnswer/onGxTimeout. Its AAA stays pending
        // so the AF is never told that a failed install succeeded.
        return new RxPlan(null, List.of());
    }

    /**
     * STR (TS 29.214 §4.4.4): acknowledge first, then release the PCC rules with
     * a Gx RAR carrying Charging-Rule-Remove (TS 29.212 §5.6.4).
     */
    public RxPlan handleStr(DiameterRequestEvent req) {
        PcrfService service = requirePcrf();
        Optional<RxAfSession> found = service.afSession(req.sessionId());
        if (found.isEmpty()) {
            return new RxPlan(aaaBase(req, UNKNOWN_SESSION_ID), List.of());
        }
        RxAfSession af = found.get();
        if (af.state() == RxAfSession.State.PENDING_INSTALL
                || af.state() == RxAfSession.State.PENDING_NOTIFICATION) {
            // §4.4.4 requires the AF to wait for the AA-Answer (and for the answer to a
            // PCRF-initiated RAR); refuse visibly rather than overwrite the procedure.
            return new RxPlan(aaaBase(req, UNABLE_TO_COMPLY), List.of());
        }
        Optional<IpCanSession> ipCan = service.ipCanSession(af.ipCanSessionId());
        List<String> installed = af.rules().stream().map(RxPccRule::name).toList();
        String operationId = UUID.randomUUID().toString();
        RxAfSession pending = new RxAfSession(af.afSessionId(), af.ipCanSessionId(), af.ueIpv4(),
                af.ueIpv6Prefix(),
                af.afOriginHost(), af.afOriginRealm(), af.pcefOriginHost(), af.pcefOriginRealm(),
                af.ipCanType(), af.ratType(), af.specificActions(), List.of(), installed,
                RxAfSession.State.PENDING_REMOVE, operationId, null, null, null);
        service.saveAfSession(pending);
        SendDiameterAnswer sta = new SendDiameterAnswer(req.sessionId(), APP_ID, ST_CMD,
                SendDiameterAnswer.SUCCESS, req.hopByHopId(), req.endToEndId(), Map.of(), List.of());
        if (ipCan.isPresent() && !installed.isEmpty()
                && service.tryStartGxRar(new GxRarOperation(ipCan.get().sessionId(),
                        pending.afSessionId(), operationId, GxRarOperation.Purpose.REMOVE))) {
            return new RxPlan(sta, List.of(gxRar(ipCan.get(), pending)));
        }
        if (ipCan.isEmpty() || installed.isEmpty()) {
            // Nothing left to release (the Gx session is already gone).
            service.saveAfSession(pending.withState(RxAfSession.State.TERMINATED, 2001L));
        }
        return new RxPlan(sta, List.of());
    }

    /**
     * Gx RAA for one of our RARs (TS 29.212 §5.6.5): completes the AF procedure and
     * plans its single deferred AAA (or nothing for a removal), then starts the next
     * queued procedure for the IP-CAN session. When TS 29.214 §4.4.1 requires a
     * failure-notification RAR, the AAA is planned only after the AF's RAA.
     *
     * @return null when the answer is not for a pending Rx procedure
     */
    public RxPlan onGxAnswer(DiameterAnswerEvent answer) {
        if (answer == null || answer.applicationId() != GxHandler.APP_ID
                || answer.commandCode() != RA_CMD) {
            return null;
        }
        PcrfService service = requirePcrf();
        Optional<GxRarOperation> pending = service.gxRar(answer.sessionId());
        if (pending.isEmpty()) {
            return null;
        }
        GxRarOperation operation = pending.get();
        Optional<RxAfSession> af = service.afSession(operation.afSessionId());
        IpCanSession ipCan = service.ipCanSession(operation.ipCanSessionId()).orElse(null);
        GxFailureReport report;
        try {
            report = failureReport(answer, af.orElse(null));
        } catch (RuntimeException ex) {
            // A malformed PCEF answer must still release the RAR slot and answer the AF:
            // treat the whole procedure as failed and keep the error visible.
            LOG.error("Gx RAA for AF session {} is malformed: {}",
                    operation.afSessionId(), ex.toString(), ex);
            report = new GxFailureReport(true, af.map(RxAfSession::rules).orElse(List.of()));
        }
        boolean accepted = answer.resultCode() == SUCCESS && !report.anyFailure();
        long aaaCode = accepted ? SUCCESS
                : answer.resultCode() == UNKNOWN_SESSION_ID ? IP_CAN_SESSION_NOT_AVAILABLE
                : REQUESTED_SERVICE_NOT_AUTHORIZED;
        boolean notifyAf = operation.purpose() == GxRarOperation.Purpose.INSTALL
                && answer.resultCode() != UNKNOWN_SESSION_ID
                && !report.resourceFailureRules().isEmpty()
                && af.map(session -> session.specificActions().contains(
                        SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION)).orElse(false);
        RxAfSession.State outcome = operation.purpose() == GxRarOperation.Purpose.REMOVE
                ? RxAfSession.State.TERMINATED
                : notifyAf ? RxAfSession.State.PENDING_NOTIFICATION
                : accepted ? RxAfSession.State.BOUND : RxAfSession.State.FAILED;
        if (!service.completeGxRar(operation, outcome, aaaCode)) {
            return null;
        }
        List<SendDiameterRequest> requests = new ArrayList<>();
        SendDiameterAnswer deferred = null;
        if (notifyAf && af.isPresent()) {
            if (service.tryStartRxRar(af.get().afSessionId(), operation.operationId())) {
                requests.add(failedResourcesRar(af.get(), report.resourceFailureRules()));
            } else {
                // A notification is already outstanding; never send a second one, but the
                // AF's AAR still needs its answer - the two outcomes are logged together.
                LOG.error("Rx failure notification already outstanding for AF session {};"
                        + " answering the AAR with {}", af.get().afSessionId(), aaaCode);
                deferred = deferredAnswer(af.get(), false, aaaCode, ipCan);
            }
        } else {
            deferred = af.map(session -> deferredAnswer(session, accepted, aaaCode, ipCan))
                    .orElse(null);
        }
        if (deferred != null) {
            service.afSession(operation.afSessionId())
                    .ifPresent(done -> service.saveAfSession(done.withoutPendingAnswer()));
        }
        requests.addAll(nextRar(operation.ipCanSessionId()));
        return new RxPlan(deferred, requests);
    }

    /** Gx RAA timeout: TS 29.214 §4.4.1/§4.4.3 temporary failure, reported to the AF the same way. */
    public RxPlan onGxTimeout(DiameterTimeoutEvent timeout) {
        if (timeout == null || timeout.applicationId() != GxHandler.APP_ID
                || timeout.commandCode() != RA_CMD) {
            return null;
        }
        PcrfService service = requirePcrf();
        Optional<GxRarOperation> pending = service.gxRar(timeout.sessionId());
        if (pending.isEmpty()) {
            return null;
        }
        GxRarOperation operation = pending.get();
        Optional<RxAfSession> af = service.afSession(operation.afSessionId());
        IpCanSession ipCan = service.ipCanSession(operation.ipCanSessionId()).orElse(null);
        long aaaCode = TEMPORARILY_NOT_AUTHORIZED;
        boolean notifyAf = operation.purpose() == GxRarOperation.Purpose.INSTALL
                && af.map(session -> !session.rules().isEmpty()
                        && session.specificActions().contains(
                                SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION)).orElse(false);
        RxAfSession.State outcome = operation.purpose() == GxRarOperation.Purpose.REMOVE
                ? RxAfSession.State.TERMINATED
                : notifyAf ? RxAfSession.State.PENDING_NOTIFICATION : RxAfSession.State.FAILED;
        if (!service.completeGxRar(operation, outcome, aaaCode)) {
            return null;
        }
        List<SendDiameterRequest> requests = new ArrayList<>();
        SendDiameterAnswer deferred = null;
        if (notifyAf && af.isPresent()) {
            if (service.tryStartRxRar(af.get().afSessionId(), operation.operationId())) {
                requests.add(failedResourcesRar(af.get(), af.get().rules()));
            } else {
                deferred = deferredAnswer(af.get(), false, aaaCode, ipCan);
            }
        } else {
            deferred = af.map(session -> deferredAnswer(session, false, aaaCode, ipCan))
                    .orElse(null);
        }
        if (deferred != null) {
            service.afSession(operation.afSessionId())
                    .ifPresent(done -> service.saveAfSession(done.withoutPendingAnswer()));
        }
        requests.addAll(nextRar(operation.ipCanSessionId()));
        return new RxPlan(deferred, requests);
    }

    /**
     * Complete the failure-notification RAR: claim its RAA (or timeout) exactly once
     * and plan the deferred AAA, so the AF gets one final result for its AAR.
     */
    public RxPlan onRxRaa(DiameterAnswerEvent answer) {
        if (answer == null || answer.applicationId() != APP_ID || answer.commandCode() != RA_CMD) {
            return null;
        }
        return completeNotification(answer.sessionId());
    }

    public RxPlan onRxRaaTimeout(DiameterTimeoutEvent timeout) {
        if (timeout == null || timeout.applicationId() != APP_ID || timeout.commandCode() != RA_CMD) {
            return null;
        }
        return completeNotification(timeout.sessionId());
    }

    private RxPlan completeNotification(String afSessionId) {
        PcrfService service = requirePcrf();
        Optional<RxAfSession> af = service.afSession(afSessionId);
        if (af.isEmpty() || af.get().state() != RxAfSession.State.PENDING_NOTIFICATION) {
            return null;
        }
        RxAfSession session = af.get();
        if (!service.completeRxRar(session.afSessionId(), session.operationId())) {
            return null; // duplicate/late RAA: the first one already completed the procedure
        }
        RxAfSession done = service.afSession(afSessionId).orElse(session);
        long code = done.aaaResult() == null ? UNABLE_TO_COMPLY : done.aaaResult();
        IpCanSession ipCan = service.ipCanSession(done.ipCanSessionId()).orElse(null);
        SendDiameterAnswer aaa = deferredAnswer(done, false, code, ipCan);
        if (aaa != null) {
            service.saveAfSession(done.withoutPendingAnswer());
        }
        return new RxPlan(aaa, List.of());
    }

    /** Oldest queued install/removal for the IP-CAN session, if any. */
    private List<SendDiameterRequest> nextRar(String ipCanSessionId) {
        PcrfService service = requirePcrf();
        Optional<IpCanSession> ipCan = service.ipCanSession(ipCanSessionId);
        Optional<RxAfSession> candidate = service.nextGxRarCandidate(ipCanSessionId);
        if (ipCan.isEmpty() || candidate.isEmpty()) {
            return List.of();
        }
        RxAfSession af = candidate.get();
        String operationId = UUID.randomUUID().toString();
        // A mixed update (install + remove) is still an install outcome; only a pure
        // removal terminates the AF session when the RAA completes.
        GxRarOperation.Purpose purpose = af.rules().isEmpty() && !af.removeRuleNames().isEmpty()
                ? GxRarOperation.Purpose.REMOVE : GxRarOperation.Purpose.INSTALL;
        RxAfSession claimed = new RxAfSession(af.afSessionId(), af.ipCanSessionId(), af.ueIpv4(),
                af.ueIpv6Prefix(),
                af.afOriginHost(), af.afOriginRealm(), af.pcefOriginHost(), af.pcefOriginRealm(),
                af.ipCanType(), af.ratType(), af.specificActions(), af.rules(),
                af.removeRuleNames(), af.state(), operationId,
                af.pendingHopByHopId(), af.pendingEndToEndId(), af.aaaResult());
        if (!service.tryStartGxRar(new GxRarOperation(ipCanSessionId, claimed.afSessionId(),
                operationId, purpose))) {
            return List.of();
        }
        service.saveAfSession(claimed);
        return List.of(gxRar(ipCan.get(), claimed));
    }

    private record GxFailureReport(boolean anyFailure, List<RxPccRule> resourceFailureRules) {
        private GxFailureReport {
            resourceFailureRules = List.copyOf(resourceFailureRules);
        }
    }

    private static GxFailureReport failureReport(DiameterAnswerEvent answer, RxAfSession af) {
        if (af == null) {
            return new GxFailureReport(false, List.of());
        }
        if (answer.resultCode() != SUCCESS) {
            // The whole Re-Auth-Request failed, so every service data flow of this
            // procedure is among the resources that could not be allocated
            // (TS 29.214 §4.4.1 line 1012).
            return new GxFailureReport(true, af.rules());
        }
        List<DiameterAvp> wire = answer.avpsStructured() == null ? List.of() : answer.avpsStructured();
        java.util.Set<String> resourceNames = new java.util.HashSet<>();
        java.util.Map<String, Long> versions = new java.util.HashMap<>();
        boolean anyFailure = false;
        for (DiameterAvp report : wire) {
            if (report == null || report.code() != GxHandler.CHARGING_RULE_REPORT) {
                continue;
            }
            if (report.vendorId() != GxHandler.VENDOR_3GPP
                    || report.type() != DiameterAvp.Type.GROUPED || !report.mandatory()) {
                throw new IllegalArgumentException("Gx Charging-Rule-Report has invalid AVP header");
            }
            List<DiameterAvp> children = children(report);
            DiameterAvp failureCode = first(children, GxHandler.RULE_FAILURE_CODE);
            if (failureCode == null) {
                continue;
            }
            if (failureCode.vendorId() != GxHandler.VENDOR_3GPP
                    || failureCode.type() != DiameterAvp.Type.ENUMERATED32
                    || !failureCode.mandatory()) {
                throw new IllegalArgumentException("Gx Rule-Failure-Code has invalid AVP header");
            }
            anyFailure = true;
            Long contentVersion = nullableUint64(first(children, CONTENT_VERSION));
            for (DiameterAvp nameAvp : all(children, GxHandler.CHARGING_RULE_NAME)) {
                if (nameAvp.vendorId() != GxHandler.VENDOR_3GPP
                        || nameAvp.type() != DiameterAvp.Type.UTF8_STRING || !nameAvp.mandatory()) {
                    throw new IllegalArgumentException("Gx Charging-Rule-Name has invalid AVP header");
                }
                String name = nameAvp.asUtf8();
                if (name != null) {
                    if (failureCode.asUnsigned32() == RESOURCE_ALLOCATION_FAILURE) {
                        resourceNames.add(name);
                        if (contentVersion != null) {
                            versions.put(name, contentVersion);
                        }
                    }
                }
            }
        }
        List<RxPccRule> resourceRules = af.rules().stream()
                .filter(rule -> resourceNames.contains(rule.name()))
                .filter(rule -> !versions.containsKey(rule.name())
                        || versions.get(rule.name()).equals(rule.contentVersion()))
                .toList();
        return new GxFailureReport(anyFailure, resourceRules);
    }

    /** TS 29.214 §4.4.1 line 1012, §5.3.10 lines 2602-2626, §5.3.49 lines 3321-3325. */
    private SendDiameterRequest failedResourcesRar(RxAfSession af, List<RxPccRule> failedRules) {
        List<DiameterAvp> body = new ArrayList<>();
        body.add(DiameterAvp.u32(AUTH_APPLICATION_ID, APP_ID));
        body.add(DiameterAvp.enum32(SPECIFIC_ACTION, GxHandler.VENDOR_3GPP,
                SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION, true));
        // §5.3.10: Flows = {Media-Component-Number} *[Flow-Number] *[Content-Version].
        Map<Long, List<RxPccRule>> byComponent = new java.util.LinkedHashMap<>();
        for (RxPccRule rule : failedRules) {
            byComponent.computeIfAbsent(rule.mediaComponentNumber(), ignored -> new ArrayList<>())
                    .add(rule);
        }
        for (Map.Entry<Long, List<RxPccRule>> entry : byComponent.entrySet()) {
            List<DiameterAvp> fields = new ArrayList<>();
            fields.add(DiameterAvp.u32(MEDIA_COMPONENT_NUMBER, GxHandler.VENDOR_3GPP,
                    entry.getKey(), true));
            for (RxPccRule rule : entry.getValue()) {
                fields.add(DiameterAvp.u32(FLOW_NUMBER, GxHandler.VENDOR_3GPP,
                        rule.flowNumber(), true));
            }
            entry.getValue().stream().map(RxPccRule::contentVersion).filter(Objects::nonNull)
                    .distinct()
                    .forEach(version -> fields.add(GxHandler.u64Vendor(CONTENT_VERSION, version)));
            body.add(DiameterAvp.grouped3gpp(FLOWS, fields));
        }
        return new SendDiameterRequest(af.afSessionId(), APP_ID, RA_CMD,
                af.afOriginHost(), af.afOriginRealm(), Map.of(), List.copyOf(body));
    }

    private static SendDiameterAnswer deferredAnswer(RxAfSession af, boolean accepted, long aaaCode,
                                                    IpCanSession ipCan) {
        Long hop = af.pendingHopByHopId();
        Long end = af.pendingEndToEndId();
        if (hop == null || end == null) {
            return null; // removals were already acknowledged with STA
        }
        List<DiameterAvp> ancis = anChargingIdentifiers(ipCan, af.rules());
        if (accepted) {
            return new SendDiameterAnswer(af.afSessionId(), APP_ID, AA_CMD, SUCCESS,
                    hop, end, Map.of(), aaaBody(af.ipCanType(), af.ratType(), null, ancis));
        }
        return new SendDiameterAnswer(af.afSessionId(), APP_ID, AA_CMD, 0L,
                hop, end, Map.of(), aaaBody(null, null, aaaCode, ancis));
    }

    /**
     * Access-Network-Charging-Identifier(s) for the AF: the stored Gx identifiers
     * (TS 29.212 §5.3.22) re-encoded as Rx AVPs (TS 29.214 §5.3.3), scoped to the AF rules
     * the Gx identifier named. Unavailable identifiers stay absent; the
     * 3GPP-Charging-Id is never substituted.
     */
    static List<DiameterAvp> anChargingIdentifiers(IpCanSession ipCan, List<RxPccRule> afRules) {
        if (ipCan == null) {
            return List.of();
        }
        return AnChargingIdentifier.toRx(
                AnChargingIdentifier.decode(ipCan.anChargingIdentifier()), afRules);
    }

    private SendDiameterRequest gxRar(IpCanSession ipCan, RxAfSession af) {
        List<DiameterAvp> body = new ArrayList<>(GxHandler.rarHead());
        if (!af.rules().isEmpty()) {
            body.add(GxHandler.chargingRuleInstallStructured(af.rules()));
        }
        if (!af.removeRuleNames().isEmpty()) {
            body.add(GxHandler.chargingRuleRemoveStructured(af.removeRuleNames()));
        }
        return new SendDiameterRequest(ipCan.sessionId(), GxHandler.APP_ID, RA_CMD,
                ipCan.originHost(), ipCan.originRealm(), Map.of(), List.copyOf(body));
    }

    private SendDiameterAnswer aaaSuccess(DiameterRequestEvent req, IpCanSession ipCan) {
        return new SendDiameterAnswer(req.sessionId(), APP_ID, AA_CMD, SUCCESS,
                req.hopByHopId(), req.endToEndId(), Map.of(),
                aaaBody(ipCan.ipCanType(), ipCan.ratType(), null,
                        anChargingIdentifiers(ipCan, List.of())));
    }

    private SendDiameterAnswer aaaExperimental(DiameterRequestEvent req, IpCanSession ipCan,
                                               long code) {
        return new SendDiameterAnswer(req.sessionId(), APP_ID, AA_CMD, 0L,
                req.hopByHopId(), req.endToEndId(), Map.of(),
                aaaBody(ipCan == null ? null : ipCan.ipCanType(),
                        ipCan == null ? null : ipCan.ratType(), code,
                        anChargingIdentifiers(ipCan, List.of())));
    }

    private SendDiameterAnswer aaaBase(DiameterRequestEvent req, long resultCode) {
        // Base Diameter outcome: Result-Code in the header, no Experimental-Result.
        return new SendDiameterAnswer(req.sessionId(), APP_ID, AA_CMD, resultCode,
                req.hopByHopId(), req.endToEndId(), Map.of(), List.of(
                        DiameterAvp.u32(AUTH_APPLICATION_ID, APP_ID),
                        DiameterAvp.enum32(AUTH_SESSION_STATE, 0L, 1L, true)));
    }

    private static List<DiameterAvp> aaaBody(Long ipCanType, Long ratType, Long experimental,
                                             List<DiameterAvp> anChargingIdentifiers) {
        List<DiameterAvp> out = new ArrayList<>();
        out.add(DiameterAvp.u32(AUTH_APPLICATION_ID, APP_ID));
        out.add(DiameterAvp.enum32(AUTH_SESSION_STATE, 0L, 1L, true));
        if (experimental != null) {
            out.add(experimentalResult(experimental));
            out.addAll(anChargingIdentifiers);
            return List.copyOf(out);
        }
        out.add(DiameterAvp.enum32(GxHandler.IP_CAN_TYPE, GxHandler.VENDOR_3GPP,
                ipCanType == null ? DEFAULT_IP_CAN_EPS : ipCanType, true));
        if (ratType != null) {
            out.add(DiameterAvp.enum32(GxHandler.RAT_TYPE, GxHandler.VENDOR_3GPP, ratType, false));
        }
        out.addAll(anChargingIdentifiers);
        return List.copyOf(out);
    }

    private PcrfService requirePcrf() {
        if (pcrf == null) {
            throw new IllegalStateException("Rx procedure needs the PCRF policy store");
        }
        return pcrf;
    }

    public static String canonicalIpv4(String value) {
        if (value == null) {
            return null;
        }
        String[] parts = value.trim().split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] raw = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || !parts[i].chars().allMatch(Character::isDigit)) {
                return null;
            }
            try {
                int v = Integer.parseInt(parts[i]);
                if (v > 255) {
                    return null;
                }
                raw[i] = (byte) v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return ipv4(raw);
    }

    public static String ipv4(byte[] raw) {
        if (raw == null || raw.length != 4) {
            return null;
        }
        return (raw[0] & 0xff) + "." + (raw[1] & 0xff) + "."
                + (raw[2] & 0xff) + "." + (raw[3] & 0xff);
    }

    public static String ruleName(String afSessionId, long component, long flow, boolean rtcp) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(afSessionId.getBytes(StandardCharsets.UTF_8));
            return "rx-" + HexFormat.of().formatHex(digest, 0, 8)
                    + "-m" + component + "-f" + flow + (rtcp ? "-rtcp" : "-rtp");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static List<DiameterAvp> children(DiameterAvp avp) {
        return avp == null || avp.children() == null ? List.of() : avp.children();
    }

    static DiameterAvp first(List<DiameterAvp> avps, int code) {
        for (DiameterAvp a : avps) {
            if (a != null && a.code() == code) {
                return a;
            }
        }
        return null;
    }

    static List<DiameterAvp> all(List<DiameterAvp> avps, int code) {
        return avps.stream().filter(a -> a != null && a.code() == code).toList();
    }

    private static Long nullableUint(DiameterAvp avp) {
        return avp == null ? null : avp.asUnsigned32();
    }

    private static Long nullableUint64(DiameterAvp avp) {
        if (avp == null) {
            return null;
        }
        // TS 29.214 §5.3.49 lines 3321-3325 and Table 5.3.0.1: Content-Version is
        // Unsigned64, 3GPP vendor AVP, V-bit set and M-bit clear.
        if (avp.code() != CONTENT_VERSION || avp.vendorId() != GxHandler.VENDOR_3GPP
                || avp.type() != DiameterAvp.Type.UNSIGNED64 || avp.mandatory()) {
            throw new IllegalArgumentException("Content-Version has invalid Diameter AVP header/value type");
        }
        if (avp.value() instanceof Long value) {
            return value;
        }
        byte[] raw = avp.asOctets();
        if (raw == null || raw.length != 8) {
            throw new IllegalArgumentException("Content-Version is not an eight-octet Unsigned64");
        }
        return java.nio.ByteBuffer.wrap(raw).getLong();
    }

    private static long uintOr(DiameterAvp avp, long fallback) {
        return avp == null ? fallback : avp.asUnsigned32();
    }

    private static String text(DiameterAvp avp) {
        if (avp.asUtf8() != null) {
            return avp.asUtf8();
        }
        byte[] raw = avp.asOctets();
        return raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
    }

    private static long parseLong(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Visible Rx refusal; never converted into a successful flat answer. */
    public static final class RxFailure extends RuntimeException {
        private final long resultCode;

        public RxFailure(long resultCode, String message) {
            super(message);
            this.resultCode = resultCode;
        }

        public long resultCode() {
            return resultCode;
        }
    }
}
