package et.elisa.ims.rx;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * SDP offer/answer to FINAL_SERVICE_INFORMATION MCDs (3GPP TS 29.214 Annex A.1).
 *
 * <p>The implemented option is the normal completed offer/answer exchange: every MCD carries two
 * Codec-Data AVPs, one for the offer and one for its answer (TS 29.214 §§5.3.7, 5.3.16).
 * Audio/video RTP/AVP and RTP/AVPF over UDP are supported. Negotiated rtcp-mux uses one shared
 * subcomponent as required by TS 29.213 §6.2 lines 6197-6199 and 6446-6452.</p>
 */
public final class RxSdpMapper {

    private static final long UINT32_MAX = 0xffff_ffffL;
    private static final String OFFER = "offer";
    private static final String ANSWER = "answer";

    private RxSdpMapper() {}

    /** SDP role used in the second Codec-Data line (TS 29.214 §5.3.7). */
    public enum SdpRole {
        OFFER,
        ANSWER
    }

    /**
     * Map a completed offer/answer pair. MCD numbers are the one-based m-line ordinals and therefore
     * remain stable on re-INVITE/UPDATE (TS 29.214 Annex B.1.1/B.1.2.1).
     *
     * <p>The answer's direction attribute controls Flow-Status. For negotiated rtcp-mux,
     * TS 29.213 §6.2 lines 6197-6199 requires ENABLED and one shared RTP/RTCP flow (lines 6446-6452).</p>
     */
    public static List<DiameterAvp> mapFinalServiceInformation(
            String offer,
             String answer,
             RxSdpSource offerSource,
             RxSdpSource answerSource) throws RxProtocolException {
        return mapFinalServiceInformation(offer, answer, offerSource, answerSource, null);
    }

    /**
     * Operator-specific Max-Requested-Bandwidth used only where Table 6.2.1 says
     * "&lt;Operator specific setting&gt;": neither b=AS nor a supported b=TIAS is present.
     * A null setting keeps the visible refusal (no guessed bandwidth).
     */
    public static List<DiameterAvp> mapFinalServiceInformation(
            String offer,
             String answer,
             RxSdpSource offerSource,
             RxSdpSource answerSource,
             Long operatorDefaultBandwidthBps) throws RxProtocolException {
        if (operatorDefaultBandwidthBps != null
                && (operatorDefaultBandwidthBps <= 0 || operatorDefaultBandwidthBps > UINT32_MAX)) {
            throw new RxProtocolException("Operator default bandwidth is outside Unsigned32");
        }
        Objects.requireNonNull(offerSource, "offerSource");
        Objects.requireNonNull(answerSource, "answerSource");
        if (offerSource == answerSource) {
            throw new RxProtocolException("SDP offer and answer must come from opposite directions");
        }
        Sdp offerSdp = parse(offer);
        Sdp answerSdp = parse(answer);
        if (offerSdp.media.isEmpty() || offerSdp.media.size() != answerSdp.media.size()) {
            throw new RxProtocolException("SDP offer/answer m-line counts differ or are empty");
        }
        List<DiameterAvp> out = new ArrayList<>(offerSdp.media.size());
        for (int i = 0; i < offerSdp.media.size(); i++) {
            Media offered = offerSdp.media.get(i);
            Media answered = answerSdp.media.get(i);
            if (offered.ordinal != answered.ordinal || !offered.media.equals(answered.media)
                    || !offered.transport.equals(answered.transport)) {
                throw new RxProtocolException("SDP offer/answer m-line " + (i + 1) + " does not match");
            }
            if (answered.rtcpMux && !offered.rtcpMux) {
                throw new RxProtocolException("SDP answer selects rtcp-mux without an offer");
            }

            Endpoint ue = endpoint(offerSource == RxSdpSource.UPLINK ? offered : answered,
                    offerSource == RxSdpSource.UPLINK ? offerSdp : answerSdp);
            Endpoint network = endpoint(offerSource == RxSdpSource.DOWNLINK ? offered : answered,
                    offerSource == RxSdpSource.DOWNLINK ? offerSdp : answerSdp);
            if (ue.ipv6 != network.ipv6) {
                throw new RxProtocolException("RTP endpoints use different IP address families");
            }

            boolean rtcpMux = offered.rtcpMux && answered.rtcpMux;
            // TS 29.213 §6.2 Table 6.2.2 NOTE 4/NOTE 5: the answer's direction governs,
            // except that an offer's a=inactive wins for interoperability.
            Direction direction = answered.direction;
            RxSdpSource directionSource = answerSource;
            if (offered.direction == Direction.INACTIVE) {
                direction = Direction.INACTIVE;
                directionSource = offerSource;
            }
            long uplinkBandwidth = requiredAsBits(network.media, network.sdp, rtcpMux,
                    operatorDefaultBandwidthBps);
            long downlinkBandwidth = requiredAsBits(ue.media, ue.sdp, rtcpMux,
                    operatorDefaultBandwidthBps);
            OptionalLong rr = bandwidthPreferAnswer(offered, offerSdp, answered, answerSdp,
                    BandwidthType.RR);
            OptionalLong rs = bandwidthPreferAnswer(offered, offerSdp, answered, answerSdp,
                    BandwidthType.RS);

            List<Flow> flows = new ArrayList<>(2);
            flows.add(Flow.rtp(ue, network));
            if (!rtcpMux) {
                flows.add(Flow.rtcp(ue, network));
            }
            flows.sort(Comparator.comparingInt(Flow::downlinkDestinationPort));
            int nextFlowNumber = 1;
            List<DiameterAvp> children = new ArrayList<>();
            children.add(RxCodec.rxUnsigned(RxCodec.MEDIA_COMPONENT_NUMBER, offered.ordinal));
            for (Flow flow : flows) {
                children.add(subComponent(flow, nextFlowNumber++, direction, directionSource, rtcpMux));
            }
            children.add(RxCodec.rxEnumerated(RxCodec.MEDIA_TYPE, mediaType(offered.media)));
            children.add(RxCodec.rxUnsigned(RxCodec.MAX_REQUESTED_BANDWIDTH_UL, uplinkBandwidth));
            children.add(RxCodec.rxUnsigned(RxCodec.MAX_REQUESTED_BANDWIDTH_DL, downlinkBandwidth));
            children.add(RxCodec.rxEnumerated(RxCodec.FLOW_STATUS,
                    rtcpMux ? RxCodec.FLOW_STATUS_ENABLED : flowStatus(direction, directionSource)));
            if (rr.isPresent()) {
                children.add(RxCodec.rxUnsigned(RxCodec.RR_BANDWIDTH, rr.getAsLong()));
            }
            if (rs.isPresent()) {
                children.add(RxCodec.rxUnsigned(RxCodec.RS_BANDWIDTH, rs.getAsLong()));
            }
            children.add(codecData(offered, SdpRole.OFFER, offerSource));
            children.add(codecData(answered, SdpRole.ANSWER, answerSource));
            out.add(RxCodec.rxGrouped(RxCodec.MEDIA_COMPONENT_DESCRIPTION, children));
        }
        return List.copyOf(out);
    }

    /**
     * Build one Codec-Data AVP for a selected one-based m-line ordinal. A caller constructing an MCD
     * may include zero, one (this method), or the offer+answer pair produced by
     * {@link #mapFinalServiceInformation} (TS 29.214 §5.3.16).
     */
    public static DiameterAvp codecData(
            String sdp, int mediaOrdinal, SdpRole role, RxSdpSource source) throws RxProtocolException {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(source, "source");
        Sdp parsed = parse(sdp);
        if (mediaOrdinal <= 0 || mediaOrdinal > parsed.media.size()) {
            throw new RxProtocolException("No SDP m-line at ordinal " + mediaOrdinal);
        }
        return codecData(parsed.media.get(mediaOrdinal - 1), role, source);
    }

    private static DiameterAvp codecData(Media media, SdpRole role, RxSdpSource source)
            throws RxProtocolException {
        StringBuilder value = new StringBuilder();
        value.append(source == RxSdpSource.UPLINK ? "uplink\n" : "downlink\n");
        value.append(role == SdpRole.OFFER ? OFFER : ANSWER).append('\n');
        value.append(media.mLine).append('\n');
        for (String line : media.codecLines) {
            value.append(line).append('\n');
        }
        String text = value.toString();
        if (!StandardCharsets.US_ASCII.newEncoder().canEncode(text)) {
            throw new RxProtocolException("Codec-Data SDP lines must be ASCII (TS 29.214 §5.3.7)");
        }
        return RxCodec.rxOctets(RxCodec.CODEC_DATA, text.getBytes(StandardCharsets.US_ASCII));
    }

    private static DiameterAvp subComponent(Flow flow, int flowNumber, Direction direction,
                                            RxSdpSource directionSource, boolean rtcpMux) {
        List<DiameterAvp> children = new ArrayList<>();
        children.add(RxCodec.rxUnsigned(RxCodec.FLOW_NUMBER, flowNumber));
        // TS 29.213 §6.2 Table 6.2.2 Flow-Description: for RTCP and RTP/RTCP multiplexed
        // flows both directions are always supplied; otherwise the SDP direction decides.
        boolean uplink;
        boolean downlink;
        if (flow.rtcp || rtcpMux) {
            uplink = true;
            downlink = true;
        } else {
            boolean both = direction == Direction.SENDRECV || direction == Direction.INACTIVE;
            uplink = both || direction == Direction.RECVONLY && directionSource == RxSdpSource.DOWNLINK
                    || direction == Direction.SENDONLY && directionSource == RxSdpSource.UPLINK;
            downlink = both || direction == Direction.RECVONLY && directionSource == RxSdpSource.UPLINK
                    || direction == Direction.SENDONLY && directionSource == RxSdpSource.DOWNLINK;
        }
        if (uplink) {
            children.add(RxCodec.ipFilterRule(filter("in", flow)));
        }
        if (downlink) {
            children.add(RxCodec.ipFilterRule(filter("out", flow)));
        }
        if (flow.rtcp) {
            // TS 29.213 §6.2 Table 6.2.2 (text lines 6796-6801): Flow-Status is not
            // supplied in the Media-Sub-Component; Flow-Usage is RTCP for an RTCP-only
            // flow. TS 29.214 §4.4.3 makes the PCRF open both RTCP directions instead.
            children.add(RxCodec.rxEnumerated(RxCodec.FLOW_USAGE, RxCodec.FLOW_USAGE_RTCP));
        }
        return RxCodec.rxGrouped(RxCodec.MEDIA_SUB_COMPONENT, children);
    }

    private static String filter(String direction, Flow flow) {
        // Direction is the IPFilterRule direction: in=UL and out=DL (TS 29.214 §5.3.8).
        // TS 29.213 §6.2 Table 6.2.2 (text line 6800): "Source ports shall not be supplied"
        // for UDP transport; the only source-port exceptions in that passage are TCP-specific,
        // and this mapper emits RTP/AVP and RTP/AVPF over UDP only (parseMedia rejects any
        // other transport), so the source port is always omitted (wildcard). TS 29.214
        // §5.3.8 (text line 2580) permits the omission ("The Source Port may be omitted").
        // The destination port stays as the table demands.
        if ("in".equals(direction)) {
            return "permit in udp from " + sourceAddress(flow.ue)
                    + " to " + flow.network.address + " " + flow.uplinkDestinationPort;
        }
        return "permit out udp from " + sourceAddress(flow.network)
                + " to " + flow.ue.address + " " + flow.downlinkDestinationPort;
    }

    /**
     * Source address of a flow filter. TS 29.214 Annex A.1 lines 4863-4869: for IPv6 only the
     * 64-bit prefix of the SDP address may be used as the source, and if it cannot be formed the
     * source shall be wildcarded as "any"; TS 29.213 §6.2 line 6785 repeats the rule. IPv4 uses
     * the address of the c= line (TS 29.213 line 6790).
     */
    private static String sourceAddress(Endpoint endpoint) {
        if (!endpoint.ipv6) {
            return endpoint.address;
        }
        try {
            byte[] raw = InetAddress.getByName(endpoint.address).getAddress();
            if (raw.length != 16) {
                return "any";
            }
            // Keep the first four 16-bit groups, clear every octet after bit 64.
            java.util.Arrays.fill(raw, 8, 16, (byte) 0);
            return InetAddress.getByAddress(raw).getHostAddress();
        } catch (UnknownHostException e) {
            return "any";
        }
    }

    private static long flowStatus(Direction direction, RxSdpSource answerSource) {
        return switch (direction) {
            case SENDRECV -> RxCodec.FLOW_STATUS_ENABLED;
            case INACTIVE -> RxCodec.FLOW_STATUS_DISABLED;
            case SENDONLY -> answerSource == RxSdpSource.UPLINK
                    ? RxCodec.FLOW_STATUS_ENABLED_UPLINK : RxCodec.FLOW_STATUS_ENABLED_DOWNLINK;
            case RECVONLY -> answerSource == RxSdpSource.UPLINK
                    ? RxCodec.FLOW_STATUS_ENABLED_DOWNLINK : RxCodec.FLOW_STATUS_ENABLED_UPLINK;
        };
    }

    private static OptionalLong bandwidthPreferAnswer(
            Media offer, Sdp offerSdp, Media answer, Sdp answerSdp, BandwidthType type)
            throws RxProtocolException {
        // TS 29.213 §6.2 lines 6422-6429: report RR/RS when present; available answer
        // information takes precedence over offer information (Note 6, line 6653).
        OptionalLong fromAnswer = bandwidthBits(answer, answerSdp, type);
        return fromAnswer.isPresent() ? fromAnswer : bandwidthBits(offer, offerSdp, type);
    }

    private static long requiredAsBits(Media media, Sdp sdp, boolean rtcpMux,
                                       Long operatorDefaultBandwidthBps) throws RxProtocolException {
        OptionalLong value = bandwidthBits(media, sdp, BandwidthType.AS);
        // TS 29.213 §6.2 lines 6240-6249/6257-6293 says supported TIAS takes
        // precedence. Its transport-dependent conversion requires RFC 3890 §6.4 and
        // maxprate. That referenced text is not supplied, so TIAS is not claimed as supported
        // and the clause's b=AS branch is used when present, else its
        // "<Operator specific setting>" option.
        if (value.isEmpty() || value.getAsLong() == 0) {
            if (operatorDefaultBandwidthBps != null) {
                return operatorDefaultBandwidthBps;
            }
            throw new RxProtocolException("m-line " + media.ordinal
                    + " has no supported positive b=AS bandwidth; TIAS conversion needs RFC 3890 §6.4");
        }
        long asKbps = value.getAsLong() / 1000L;
        try {
            long base = Math.multiplyExact(asKbps, 1000L);
            if (rtcpMux) {
                OptionalLong rr = bandwidthBits(media, sdp, BandwidthType.RR);
                OptionalLong rs = bandwidthBits(media, sdp, BandwidthType.RS);
                if (rr.isPresent() || rs.isPresent()) {
                    base = Math.addExact(base, Math.addExact(rr.orElse(0L), rs.orElse(0L)));
                } else {
                    // TS 29.213 §6.2 lines 6260-6267 and 6334-6341: 1050 bit/s per
                    // offered AS kbit/s when mux is negotiated and RR/RS are absent.
                    base = Math.multiplyExact(asKbps, 1050L);
                }
            }
            if (base <= 0 || base > UINT32_MAX) {
                throw new RxProtocolException("Derived bandwidth exceeds Unsigned32 at m-line "
                        + media.ordinal);
            }
            return base;
        } catch (ArithmeticException ex) {
            throw new RxProtocolException("Derived bandwidth overflow at m-line " + media.ordinal, ex);
        }
    }

    private static OptionalLong bandwidthBits(Media media, Sdp sdp, BandwidthType type)
            throws RxProtocolException {
        Long kbps = media.bandwidth.get(type);
        if (kbps == null) {
            kbps = sdp.sessionBandwidth.get(type);
        }
        if (kbps == null) {
            return OptionalLong.empty();
        }
        try {
            // TS 29.213 §6.2 Table 6.2.1: only b=AS (kbit/s) is multiplied by 1000;
            // b=RR/b=RS are already bit/s (they are added to b=AS * 1000 as they are).
            long bits = type == BandwidthType.AS || type == BandwidthType.TIAS
                    ? Math.multiplyExact(kbps, 1000L) : kbps;
            if (bits < 0 || bits > UINT32_MAX) {
                throw new RxProtocolException("Bandwidth exceeds Unsigned32 at m-line " + media.ordinal);
            }
            return OptionalLong.of(bits);
        } catch (ArithmeticException ex) {
            throw new RxProtocolException("Invalid b=" + type + " value at m-line " + media.ordinal, ex);
        }
    }

    private static Endpoint endpoint(Media media, Sdp sdp) throws RxProtocolException {
        String connection = media.connection != null ? media.connection : sdp.sessionConnection;
        if (connection == null) {
            throw new RxProtocolException("No c= line for audio m-line " + media.ordinal);
        }
        Connection parsed = parseConnection(connection);
        int rtcpPort = media.rtcpMux ? media.port
                : media.rtcpPort != null ? media.rtcpPort : media.port + 1;
        if (rtcpPort > 65_535) {
            throw new RxProtocolException("Default RTCP port exceeds 65535 at m-line " + media.ordinal);
        }
        if (!media.rtcpMux && rtcpPort == media.port) {
            throw new RxProtocolException("Separate RTCP and RTP ports must differ");
        }
        return new Endpoint(media, sdp, parsed.address, parsed.ipv6, media.port, rtcpPort);
    }

    private static Connection parseConnection(String line) throws RxProtocolException {
        String[] parts = line.substring(2).trim().split("\\s+");
        if (parts.length != 3 || !"IN".equalsIgnoreCase(parts[0])) {
            throw new RxProtocolException("Unsupported c= line: " + line);
        }
        boolean ipv6;
        if ("IP4".equalsIgnoreCase(parts[1])) {
            ipv6 = false;
            if (!parts[2].matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) {
                throw new RxProtocolException("Only literal IPv4 c= addresses are supported");
            }
        } else if ("IP6".equalsIgnoreCase(parts[1])) {
            ipv6 = true;
            if (!parts[2].matches("[0-9A-Fa-f:]+") || !parts[2].contains(":")) {
                throw new RxProtocolException("Only literal, unzoned IPv6 c= addresses are supported");
            }
        } else {
            throw new RxProtocolException("Unsupported c= address type: " + parts[1]);
        }
        try {
            InetAddress address = InetAddress.getByName(parts[2]);
            if (!ipv6 && !(address instanceof Inet4Address) || ipv6 && !(address instanceof Inet6Address)) {
                throw new RxProtocolException("c= address family mismatch: " + line);
            }
        } catch (UnknownHostException ex) {
            throw new RxProtocolException("Malformed IP literal in c= line", ex);
        }
        return new Connection(parts[2], ipv6);
    }

    private static Sdp parse(String text) throws RxProtocolException {
        if (text == null || text.isBlank()) {
            throw new RxProtocolException("SDP is empty");
        }
        Sdp sdp = new Sdp();
        Media current = null;
        for (String raw : text.split("\\r\\n|\\n|\\r", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.length() < 2 || line.charAt(1) != '=') {
                throw new RxProtocolException("Malformed SDP line: " + line);
            }
            if (line.startsWith("m=")) {
                current = parseMedia(line, sdp.media.size() + 1);
                sdp.media.add(current);
                continue;
            }
            if (line.startsWith("c=")) {
                if (current == null) {
                    if (sdp.sessionConnection != null) {
                        throw new RxProtocolException("Multiple session-level c= lines are unsupported");
                    }
                    sdp.sessionConnection = line;
                } else {
                    if (current.connection != null) {
                        throw new RxProtocolException("Multiple c= lines at m-line " + current.ordinal);
                    }
                    current.connection = line;
                }
                continue;
            }
            if (line.startsWith("b=")) {
                parseBandwidth(line, current == null ? sdp.sessionBandwidth : current.bandwidth);
                if (current != null && includeInCodecData(line)) {
                    current.codecLines.add(line);
                }
                continue;
            }
            if (line.startsWith("a=")) {
                if (current != null) {
                    parseMediaAttribute(current, line);
                    if (includeInCodecData(line)) {
                        current.codecLines.add(line);
                    }
                } else {
                    Direction direction = direction(line);
                    if (direction != null) {
                        if (sdp.sessionDirectionSet) {
                            throw new RxProtocolException("Conflicting session-level SDP direction attributes");
                        }
                        sdp.sessionDirection = direction;
                        sdp.sessionDirectionSet = true;
                    }
                }
            }
        }
        for (Media media : sdp.media) {
            if (!media.directionSet) {
                media.direction = sdp.sessionDirection;
            }
        }
        return sdp;
    }

    private static Media parseMedia(String line, int ordinal) throws RxProtocolException {
        String[] parts = line.substring(2).trim().split("\\s+");
        if (parts.length < 4) {
            throw new RxProtocolException("Malformed m= line: " + line);
        }
        String media = parts[0].toLowerCase(Locale.ROOT);
        if (!"audio".equals(media) && !"video".equals(media)) {
            throw new RxProtocolException("Unsupported SDP media '" + parts[0] + "'");
        }
        String transport = parts[2].toUpperCase(Locale.ROOT);
        if (!"RTP/AVP".equals(transport) && !"RTP/AVPF".equals(transport)) {
            throw new RxProtocolException("Unsupported audio transport '" + parts[2]
                    + "'; only RTP/AVP and RTP/AVPF over UDP are supported");
        }
        if (parts[1].contains("/")) {
            throw new RxProtocolException("Multi-port m= lines are not supported: " + line);
        }
        int port = port(parts[1], "RTP");
        if (port == 0) {
            throw new RxProtocolException("Rejected/zero-port media needs explicit removal semantics");
        }
        return new Media(ordinal, line, media, port, transport);
    }

    private static void parseMediaAttribute(Media media, String line) throws RxProtocolException {
        Direction direction = direction(line);
        if (direction != null) {
            if (media.directionSet) {
                throw new RxProtocolException("Conflicting direction attributes at m-line " + media.ordinal);
            }
            media.direction = direction;
            media.directionSet = true;
            return;
        }
        if ("a=rtcp-mux".equalsIgnoreCase(line)) {
            media.rtcpMux = true;
            return;
        }
        if (line.regionMatches(true, 0, "a=rtcp:", 0, 7)) {
            if (media.rtcpPort != null) {
                throw new RxProtocolException("Duplicate a=rtcp at m-line " + media.ordinal);
            }
            String value = line.substring(7).trim();
            if (value.matches(".*\\s+.*")) {
                throw new RxProtocolException("Address-qualified a=rtcp is not supported: " + line);
            }
            media.rtcpPort = port(value, "RTCP");
        }
    }

    private static Direction direction(String line) {
        if ("a=sendrecv".equalsIgnoreCase(line)) return Direction.SENDRECV;
        if ("a=sendonly".equalsIgnoreCase(line)) return Direction.SENDONLY;
        if ("a=recvonly".equalsIgnoreCase(line)) return Direction.RECVONLY;
        if ("a=inactive".equalsIgnoreCase(line)) return Direction.INACTIVE;
        return null;
    }

    private static boolean includeInCodecData(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        // TS 29.214 §5.3.7: direction, a=bw-info and b=AS/RS/RR may be omitted as
        // duplicates of typed AVPs; every other available a=/b= line is kept.
        return direction(line) == null && !lower.startsWith("a=bw-info")
                && !lower.startsWith("b=as:") && !lower.startsWith("b=rr:")
                && !lower.startsWith("b=rs:");
    }

    private static void parseBandwidth(String line, Map<BandwidthType, Long> target)
            throws RxProtocolException {
        int colon = line.indexOf(':');
        if (colon < 0) {
            throw new RxProtocolException("Malformed bandwidth line: " + line);
        }
        BandwidthType type;
        try {
            type = BandwidthType.valueOf(line.substring(2, colon).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return; // Unrelated b= modifiers remain Codec-Data, not bandwidth AVPs.
        }
        if (target.putIfAbsent(type, parseNonNegative(line.substring(colon + 1).trim(), line)) != null) {
            throw new RxProtocolException("Duplicate b=" + type + " line: " + line);
        }
    }

    private static long parseNonNegative(String raw, String line) throws RxProtocolException {
        if (!raw.matches("[0-9]+")) {
            throw new RxProtocolException("Malformed numeric SDP bandwidth: " + line);
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new RxProtocolException("SDP bandwidth is too large: " + line, ex);
        }
    }

    private static int port(String raw, String kind) throws RxProtocolException {
        if (!raw.matches("[0-9]+")) {
            throw new RxProtocolException("Malformed " + kind + " port: " + raw);
        }
        try {
            int port = Integer.parseInt(raw);
            if (port < 0 || port > 65_535) {
                throw new RxProtocolException(kind + " port outside 0..65535: " + raw);
            }
            return port;
        } catch (NumberFormatException ex) {
            throw new RxProtocolException("Malformed " + kind + " port: " + raw, ex);
        }
    }

    private enum Direction { SENDRECV, SENDONLY, RECVONLY, INACTIVE }
    private enum BandwidthType { AS, TIAS, RR, RS }

    private static final class Sdp {
        private final List<Media> media = new ArrayList<>();
        private final Map<BandwidthType, Long> sessionBandwidth = new EnumMap<>(BandwidthType.class);
        private String sessionConnection;
        private Direction sessionDirection = Direction.SENDRECV;
        private boolean sessionDirectionSet;
    }

    private static final class Media {
        private final int ordinal;
        private final String mLine;
        private final String media;
        private final int port;
        private final String transport;
        private final Map<BandwidthType, Long> bandwidth = new EnumMap<>(BandwidthType.class);
        private final List<String> codecLines = new ArrayList<>();
        private String connection;
        private Direction direction = Direction.SENDRECV;
        private boolean directionSet;
        private Integer rtcpPort;
        private boolean rtcpMux;

        private Media(int ordinal, String mLine, String media, int port, String transport) {
            this.ordinal = ordinal;
            this.mLine = mLine;
            this.media = media;
            this.port = port;
            this.transport = transport;
        }
    }

    private record Connection(String address, boolean ipv6) {}

    private record Endpoint(Media media, Sdp sdp, String address, boolean ipv6, int rtpPort, int rtcpPort) {}

    private static final class Flow {
        private final Endpoint ue;
        private final Endpoint network;
        private final boolean rtcp;
        private final int uplinkDestinationPort;
        private final int downlinkDestinationPort;

        private Flow(Endpoint ue, Endpoint network, boolean rtcp) {
            this.ue = ue;
            this.network = network;
            this.rtcp = rtcp;
            this.uplinkDestinationPort = rtcp ? network.rtcpPort : network.rtpPort;
            this.downlinkDestinationPort = rtcp ? ue.rtcpPort : ue.rtpPort;
        }

        private static Flow rtp(Endpoint ue, Endpoint network) {
            return new Flow(ue, network, false);
        }

        private static Flow rtcp(Endpoint ue, Endpoint network) {
            return new Flow(ue, network, true);
        }

        private int downlinkDestinationPort() {
            return downlinkDestinationPort;
        }

        private boolean rtcp() {
            return rtcp;
        }
    }

    private static long mediaType(String media) {
        return "audio".equals(media) ? RxCodec.MEDIA_TYPE_AUDIO : RxCodec.MEDIA_TYPE_VIDEO;
    }
}
