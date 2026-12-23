package et.elisa.ims.rx;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Typed Rx command codec (3GPP TS 29.214 §§5.3, 5.6).
 *
 * <p>Every Rx-specific AVP has Vendor-Id 10415 and the M-bit required by Table 5.3.0.1.
 * Notably Rx-Request-Type is the exception: its M-bit is clear. Grouped service information is
 * represented as {@link DiameterAvp} trees, never as a flat code/string map.</p>
 */
public final class RxCodec {

    public static final long RX_APPLICATION_ID = 16_777_236L;
    public static final long VENDOR_3GPP = 10_415L;

    public static final int AAR = 265;
    public static final int AAA = 265;
    public static final int RAR = 258;
    public static final int RAA = 258;
    public static final int STR = 275;
    public static final int STA = 275;
    public static final int ASR = 274;
    public static final int ASA = 274;

    public static final int FRAMED_IP_ADDRESS = 8;
    public static final int FRAMED_IPV6_PREFIX = 97;
    public static final int AUTH_APPLICATION_ID = 258;
    public static final int SESSION_ID = 263;
    public static final int RESULT_CODE = 268;
    public static final int TERMINATION_CAUSE = 295;
    public static final int AUTH_SESSION_STATE = 277;
    public static final int VENDOR_ID = 266;
    public static final int EXPERIMENTAL_RESULT = 297;
    public static final int EXPERIMENTAL_RESULT_CODE = 298;

    public static final int ABORT_CAUSE = 500;
    public static final int FLOW_DESCRIPTION = 507;
    public static final int FLOW_NUMBER = 509;
    public static final int FLOW_STATUS = 511;
    public static final int FLOW_USAGE = 512;
    public static final int SPECIFIC_ACTION = 513;
    public static final int MAX_REQUESTED_BANDWIDTH_DL = 515;
    public static final int MAX_REQUESTED_BANDWIDTH_UL = 516;
    public static final int MEDIA_COMPONENT_DESCRIPTION = 517;
    public static final int MEDIA_COMPONENT_NUMBER = 518;
    public static final int MEDIA_SUB_COMPONENT = 519;
    public static final int MEDIA_TYPE = 520;
    public static final int RR_BANDWIDTH = 521;
    public static final int RS_BANDWIDTH = 522;
    public static final int CODEC_DATA = 524;
    public static final int SERVICE_INFO_STATUS = 527;
    public static final int RX_REQUEST_TYPE = 533;

    public static final long DIAMETER_SUCCESS = 2001L;
    public static final long NO_STATE_MAINTAINED = 1L;
    public static final long DIAMETER_LOGOUT = 1L;
    public static final long FINAL_SERVICE_INFORMATION = 0L;
    public static final long MEDIA_TYPE_AUDIO = 0L;
    public static final long MEDIA_TYPE_VIDEO = 1L;
    public static final long FLOW_USAGE_RTCP = 1L;
    public static final long FLOW_STATUS_ENABLED_UPLINK = 0L;
    public static final long FLOW_STATUS_ENABLED_DOWNLINK = 1L;
    public static final long FLOW_STATUS_ENABLED = 2L;
    public static final long FLOW_STATUS_DISABLED = 3L;
    public static final long SUCCESSFUL_RESOURCES_ALLOCATION = 8L;
    public static final long FAILED_RESOURCES_ALLOCATION = 9L;

    private RxCodec() {}

    /** AAR according to TS 29.214 §§4.4.1, 4.4.2 and 5.6.1. */
    public static SendDiameterRequest aar(
            String sessionId,
            InetAddress ueAddress,
            RxRequestType requestType,
            List<DiameterAvp> mediaComponents,
            String destinationHost,
            String destinationRealm) throws RxProtocolException {
        requireSession(sessionId);
        Objects.requireNonNull(ueAddress, "ueAddress");
        Objects.requireNonNull(requestType, "requestType");
        Objects.requireNonNull(mediaComponents, "mediaComponents");
        if (destinationRealm == null || destinationRealm.isBlank()) {
            throw RxProtocolException.missing("Destination-Realm");
        }
        List<DiameterAvp> wire = new ArrayList<>();
        wire.add(baseUnsigned(AUTH_APPLICATION_ID, RX_APPLICATION_ID));
        wire.add(baseEnumerated(AUTH_SESSION_STATE, NO_STATE_MAINTAINED));
        for (DiameterAvp component : mediaComponents) {
            if (component == null || component.code() != MEDIA_COMPONENT_DESCRIPTION
                    || component.vendorId() != VENDOR_3GPP || !component.mandatory()
                    || component.type() != DiameterAvp.Type.GROUPED) {
                throw new RxProtocolException("AAR media components must be typed 3GPP Grouped MCD AVPs");
            }
            wire.add(component);
        }
        wire.add(rxEnumerated(SERVICE_INFO_STATUS, FINAL_SERVICE_INFORMATION));
        // TS 29.214 §5.3.13: two independent, repeated subscription AVPs.
        wire.add(rxEnumerated(SPECIFIC_ACTION, SUCCESSFUL_RESOURCES_ALLOCATION));
        wire.add(rxEnumerated(SPECIFIC_ACTION, FAILED_RESOURCES_ALLOCATION));
        wire.add(framedAddress(ueAddress));
        // Table 5.3.0.1: Vendor-Id=10415, V set, M must not be set.
        wire.add(DiameterAvp.enum32(RX_REQUEST_TYPE, VENDOR_3GPP, requestType.wireValue(), false));
        return new SendDiameterRequest(sessionId, RX_APPLICATION_ID, AAR,
                destinationHost, destinationRealm, java.util.Map.of(), List.copyOf(wire));
    }

    /** STR according to TS 29.214 §§4.4.4 and 5.6.5. */
    public static SendDiameterRequest str(
            String sessionId, String destinationHost, String destinationRealm) throws RxProtocolException {
        requireSession(sessionId);
        if (destinationRealm == null || destinationRealm.isBlank()) {
            throw RxProtocolException.missing("Destination-Realm");
        }
        return new SendDiameterRequest(sessionId, RX_APPLICATION_ID, STR,
                destinationHost, destinationRealm, java.util.Map.of(), List.of(
                        baseUnsigned(AUTH_APPLICATION_ID, RX_APPLICATION_ID),
                        baseEnumerated(TERMINATION_CAUSE, DIAMETER_LOGOUT)));
    }

    /** Validated AAA; Auth-Application-Id and optional Auth-Session-State follow TS 29.214 §5.6.2. */
    public static RxAnswer parseAaa(DiameterAnswerEvent event) throws RxProtocolException {
        return parseAnswer(event, AAA, true);
    }

    /** Validated STA; TS 29.214 §5.6.6 does not define Auth-Application-Id in this answer. */
    public static RxAnswer parseSta(DiameterAnswerEvent event) throws RxProtocolException {
        return parseAnswer(event, STA, false);
    }

    /** Validated PCRF ASR, including mandatory Abort-Cause (TS 29.214 §§5.3.1, 5.6.7). */
    public static RxAsr parseAsr(DiameterRequestEvent event) throws RxProtocolException {
        List<DiameterAvp> wire = parseRequest(event, ASR);
        DiameterAvp abort = required(wire, ABORT_CAUSE, VENDOR_3GPP,
                DiameterAvp.Type.ENUMERATED32, "Abort-Cause");
        long cause = unsigned(abort, "Abort-Cause");
        if (cause < 0 || cause > 5) {
            throw new RxProtocolException("Unknown ASR Abort-Cause " + cause);
        }
        return new RxAsr(event.sessionId(), Math.toIntExact(cause), event.hopByHopId(), event.endToEndId());
    }

    /** Validated PCRF RAR, preserving every Specific-Action (TS 29.214 §§5.3.13, 5.6.3). */
    public static RxRar parseRar(DiameterRequestEvent event) throws RxProtocolException {
        List<DiameterAvp> wire = parseRequest(event, RAR);
        List<Integer> actions = new ArrayList<>();
        for (DiameterAvp avp : wire) {
            if (avp.code() == SPECIFIC_ACTION) {
                check(avp, SPECIFIC_ACTION, VENDOR_3GPP, DiameterAvp.Type.ENUMERATED32, "Specific-Action");
                actions.add(Math.toIntExact(unsigned(avp, "Specific-Action")));
            }
        }
        if (actions.isEmpty()) {
            throw RxProtocolException.missing("Specific-Action in RAR");
        }
        Integer abortCause = null;
        DiameterAvp abort = optional(wire, ABORT_CAUSE);
        if (abort != null) {
            check(abort, ABORT_CAUSE, VENDOR_3GPP, DiameterAvp.Type.ENUMERATED32, "Abort-Cause");
            long cause = unsigned(abort, "Abort-Cause");
            if (cause > 5) {
                throw new RxProtocolException("Unknown RAR Abort-Cause " + cause);
            }
            abortCause = Math.toIntExact(cause);
        }
        return new RxRar(event.sessionId(), List.copyOf(actions), abortCause,
                event.hopByHopId(), event.endToEndId());
    }

    /** ASA with the ASR hop-by-hop/end-to-end IDs and Result-Code in the answer command (§5.6.8). */
    public static SendDiameterAnswer asa(RxAsr request, long resultCode) {
        Objects.requireNonNull(request, "request");
        return answer(ASA, request.sessionId(), request.hopByHopId(), request.endToEndId(), resultCode);
    }

    /** RAA with the RAR hop-by-hop/end-to-end IDs and Result-Code in the answer command (§5.6.4). */
    public static SendDiameterAnswer raa(RxRar request, long resultCode) {
        Objects.requireNonNull(request, "request");
        return answer(RAA, request.sessionId(), request.hopByHopId(), request.endToEndId(), resultCode);
    }

    /** Error ASA/RAA for a malformed request whose command and header IDs were available. */
    public static SendDiameterAnswer answer(
            int commandCode, String sessionId, long hopByHopId, long endToEndId, long resultCode) {
        if (commandCode != ASA && commandCode != RAA) {
            throw new IllegalArgumentException("Only ASA/RAA are server answers produced by the Rx AF client");
        }
        return new SendDiameterAnswer(sessionId, RX_APPLICATION_ID, commandCode, resultCode,
                hopByHopId, endToEndId, java.util.Map.of(), List.of());
    }

    private static RxAnswer parseAnswer(
            DiameterAnswerEvent event, int expectedCommand, boolean authApplicationRequired)
            throws RxProtocolException {
        if (event == null) {
            throw new RxProtocolException("Null Diameter answer");
        }
        if (event.applicationId() != RX_APPLICATION_ID || event.commandCode() != expectedCommand) {
            throw new RxProtocolException("Unexpected Diameter application/command in Rx answer");
        }
        requireSession(event.sessionId());
        List<DiameterAvp> wire = safeList(event.avpsStructured());
        validateSessionAvp(wire, event.sessionId());
        DiameterAvp auth = optional(wire, AUTH_APPLICATION_ID);
        if (auth == null && authApplicationRequired) {
            throw RxProtocolException.missing("Auth-Application-Id in AAA");
        }
        if (auth != null) {
            check(auth, AUTH_APPLICATION_ID, 0L, DiameterAvp.Type.UNSIGNED32, "Auth-Application-Id");
            if (unsigned(auth, "Auth-Application-Id") != RX_APPLICATION_ID) {
                throw new RxProtocolException("Wrong Auth-Application-Id in Rx answer");
            }
        }
        DiameterAvp state = optional(wire, AUTH_SESSION_STATE);
        if (state != null) {
            check(state, AUTH_SESSION_STATE, 0L, DiameterAvp.Type.ENUMERATED32, "Auth-Session-State");
            if (unsigned(state, "Auth-Session-State") != NO_STATE_MAINTAINED) {
                throw new RxProtocolException("Rx answer must use NO_STATE_MAINTAINED");
            }
        }
        long result = resultCode(event, wire);
        return new RxAnswer(event.sessionId(), result, List.copyOf(wire));
    }

    private static List<DiameterAvp> parseRequest(DiameterRequestEvent event, int expectedCommand)
            throws RxProtocolException {
        if (event == null) {
            throw new RxProtocolException("Null Diameter request");
        }
        if (event.applicationId() != RX_APPLICATION_ID || event.commandCode() != expectedCommand) {
            throw new RxProtocolException("Unexpected Diameter application/command in Rx request");
        }
        requireSession(event.sessionId());
        List<DiameterAvp> wire = safeList(event.avpsStructured());
        validateSessionAvp(wire, event.sessionId());
        DiameterAvp auth = required(wire, AUTH_APPLICATION_ID, 0L,
                DiameterAvp.Type.UNSIGNED32, "Auth-Application-Id");
        if (unsigned(auth, "Auth-Application-Id") != RX_APPLICATION_ID) {
            throw new RxProtocolException("Wrong Auth-Application-Id in Rx request");
        }
        return wire;
    }

    private static long resultCode(DiameterAnswerEvent event, List<DiameterAvp> wire)
            throws RxProtocolException {
        if (event.resultCode() != 0) {
            return event.resultCode();
        }
        DiameterAvp direct = optional(wire, RESULT_CODE);
        if (direct != null) {
            check(direct, RESULT_CODE, 0L, DiameterAvp.Type.UNSIGNED32, "Result-Code");
            return unsigned(direct, "Result-Code");
        }
        DiameterAvp experimental = optional(wire, EXPERIMENTAL_RESULT);
        if (experimental == null) {
            throw RxProtocolException.missing("Result-Code or Experimental-Result");
        }
        check(experimental, EXPERIMENTAL_RESULT, 0L, DiameterAvp.Type.GROUPED, "Experimental-Result");
        DiameterAvp vendor = required(experimental.children(), VENDOR_ID, 0L,
                DiameterAvp.Type.UNSIGNED32, "Experimental-Result Vendor-Id");
        if (unsigned(vendor, "Vendor-Id") != VENDOR_3GPP) {
            throw new RxProtocolException("Experimental-Result is not a 3GPP result");
        }
        return unsigned(required(experimental.children(), EXPERIMENTAL_RESULT_CODE, 0L,
                DiameterAvp.Type.UNSIGNED32, "Experimental-Result-Code"), "Experimental-Result-Code");
    }

    private static DiameterAvp framedAddress(InetAddress address) throws RxProtocolException {
        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address) {
            return DiameterAvp.octets(FRAMED_IP_ADDRESS, 0L, raw, true);
        }
        if (address instanceof Inet6Address) {
            // TS 29.214 §4.4.1 line 956 requires the full UE address. RFC 3162 §2.3
            // lines 192-234 defines reserved=0, prefix length, then prefix octets.
            // The Diameter AVP value omits the RADIUS Type/Length bytes.
            byte[] value = new byte[18];
            value[0] = 0;
            value[1] = (byte) 128;
            System.arraycopy(raw, 0, value, 2, raw.length);
            return DiameterAvp.octets(FRAMED_IPV6_PREFIX, 0L, value, true);
        }
        throw new RxProtocolException("Unsupported UE address type for Framed-IP address");
    }

    private static void validateSessionAvp(List<DiameterAvp> wire, String sessionId)
            throws RxProtocolException {
        DiameterAvp session = optional(wire, SESSION_ID);
        if (session != null) {
            check(session, SESSION_ID, 0L, DiameterAvp.Type.UTF8_STRING, "Session-Id");
            if (!sessionId.equals(session.asUtf8())) {
                throw new RxProtocolException("Diameter Session-Id AVP/header mismatch");
            }
        }
    }

    private static DiameterAvp required(
            List<DiameterAvp> wire, int code, long vendor, DiameterAvp.Type type, String name)
            throws RxProtocolException {
        DiameterAvp avp = optional(wire, code);
        if (avp == null) {
            throw RxProtocolException.missing(name);
        }
        check(avp, code, vendor, type, name);
        return avp;
    }

    private static DiameterAvp optional(List<DiameterAvp> wire, int code) throws RxProtocolException {
        DiameterAvp found = null;
        for (DiameterAvp avp : wire) {
            if (avp != null && avp.code() == code) {
                if (found != null) {
                    throw new RxProtocolException("Duplicate AVP " + code);
                }
                found = avp;
            }
        }
        return found;
    }

    private static void check(
            DiameterAvp avp, int code, long vendor, DiameterAvp.Type type, String name)
            throws RxProtocolException {
        if (avp.code() != code || avp.vendorId() != vendor || avp.type() != type || !avp.mandatory()) {
            throw new RxProtocolException(name + " has wrong code/vendor/type/M-bit");
        }
    }

    private static long unsigned(DiameterAvp avp, String name) throws RxProtocolException {
        try {
            return avp.asUnsigned32();
        } catch (RuntimeException ex) {
            throw new RxProtocolException(name + " is not an Unsigned32/Enumerated value", ex);
        }
    }

    private static List<DiameterAvp> safeList(List<DiameterAvp> value) {
        return value == null ? List.of() : value;
    }

    private static void requireSession(String sessionId) throws RxProtocolException {
        if (sessionId == null || sessionId.isBlank()) {
            throw RxProtocolException.missing("Session-Id");
        }
    }

    static DiameterAvp rxEnumerated(int code, long value) {
        return DiameterAvp.enum32(code, VENDOR_3GPP, value, true);
    }

    static DiameterAvp rxUnsigned(int code, long value) {
        return DiameterAvp.u32(code, VENDOR_3GPP, value, true);
    }

    static DiameterAvp rxOctets(int code, byte[] value) {
        return DiameterAvp.octets(code, VENDOR_3GPP, value, true);
    }

    static DiameterAvp rxGrouped(int code, List<DiameterAvp> children) {
        return DiameterAvp.grouped(code, VENDOR_3GPP, true, children);
    }

    static DiameterAvp ipFilterRule(String value) {
        // ra-diameter has no IPFilterRule enum; OctetString preserves its exact wire octets (§5.3.8).
        return rxOctets(FLOW_DESCRIPTION, value.getBytes(StandardCharsets.US_ASCII));
    }

    private static DiameterAvp baseUnsigned(int code, long value) {
        return DiameterAvp.u32(code, 0L, value, true);
    }

    private static DiameterAvp baseEnumerated(int code, long value) {
        return DiameterAvp.enum32(code, 0L, value, true);
    }

    /** Parsed AAA/STA; successful means DIAMETER_SUCCESS (2001). */
    public record RxAnswer(String sessionId, long resultCode, List<DiameterAvp> avps) {
        public RxAnswer {
            avps = List.copyOf(avps);
        }

        public boolean successful() {
            return resultCode == DIAMETER_SUCCESS;
        }
    }

    public record RxAsr(String sessionId, int abortCause, long hopByHopId, long endToEndId) {}

    public record RxRar(
            String sessionId,
            List<Integer> specificActions,
            Integer abortCause,
            long hopByHopId,
            long endToEndId) {
        public RxRar {
            specificActions = List.copyOf(specificActions);
        }
    }
}
