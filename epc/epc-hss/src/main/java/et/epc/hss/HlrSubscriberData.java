package et.epc.hss;

import java.util.ArrayList;
import java.util.List;
/**
 * Subscriber data an HLR sends in MAP-INSERT-SUBSCRIBER-DATA
 * (TS 29.002 §8.8.1), built from the same tables as the HSS:
 * MSISDN and subscriber status from {@code epc_subscriber}, GPRS data per
 * APN from {@code epc_apn_profile}.
 *
 * <p>The MAP parameter classes are jSS7 types created by the SBB, so this
 * record stays transport-free: names of {@code ExtBearerServiceCode} /
 * {@code ExtTeleserviceCode} values plus the operator-provided MAP octet
 * encodings. {@code QoS-Subscribed} is TS 29.002 §7.6.3.47
 * (ts_129002v180000p.txt:5399-5402: "Octets are coded according to TS 24.008
 * Quality of Service Octets 3-5"; ASN.1 {@code QoS-Subscribed ::= OCTET STRING
 * (SIZE (3))} at ts_129002v180000p.txt:27804); the 3 octets are validated against
 * TS 24.008 §10.5.6.5 figure 10.5.138 (ts_124008v160700p.txt:43494-43566)
 * before they are sent.</p>
 *
 * @param networkAccessMode TS 29.002 {@code NetworkAccessMode} name for an
 *                          SGSN segment, {@code null} for a VLR segment
 */
public record HlrSubscriberData(
        String msisdn,
        int subscriberStatus,
        List<String> bearerServices,
        List<String> teleservices,
        List<PdpContext> gprsContexts,
        Integer chargingCharacteristics,
        String networkAccessMode) {

    /** TS 29.002 §7.6.3 {@code SubscriberStatus}: serviceGranted. */
    public static final int SUBSCRIBER_STATUS_SERVICE_GRANTED = 0;

    /** TS 29.002 §7.6.3 {@code NetworkAccessMode}: onlyPacket (HSS model, TS 29.272). */
    public static final String NETWORK_ACCESS_MODE_ONLY_PACKET = "onlyPacket";

    /** One MAP PDP-Context (TS 29.002 §8.8.1, GPRSSubscriptionData). */
    public record PdpContext(int contextId, String apn, String pdpTypeHex,
                             String qosSubscribedHex, int chargingCharacteristics) {}

    public HlrSubscriberData {
        bearerServices = List.copyOf(bearerServices == null ? List.of() : bearerServices);
        teleservices = List.copyOf(teleservices == null ? List.of() : teleservices);
        gprsContexts = List.copyOf(gprsContexts == null ? List.of() : gprsContexts);
    }

    /**
     * Build the data for one location update. APN rows whose MAP octet encodings are
     * absent or invalid cannot be encoded as a PDP-Context and are left out; the
     * caller reports them (see {@link #mapEncodingProblems}).
     */
    public static HlrSubscriberData from(SubscriberRecord rec, HlrRepository.Subscription sub,
                                         List<HlrRepository.ApnMapData> apns, boolean gprs) {
        List<PdpContext> contexts = new ArrayList<>();
        if (gprs) {
            int id = 0;
            for (HlrRepository.ApnMapData a : apns) {
                if (!mapEncodingProblems(a).isEmpty()) {
                    continue;
                }
                contexts.add(new PdpContext(++id, a.apn(), a.pdpTypeHex(),
                        a.qosSubscribedHex(), a.chargingCharacteristics()));
            }
        }
        return new HlrSubscriberData(
                rec.profile().msisdn(),
                SUBSCRIBER_STATUS_SERVICE_GRANTED,
                names(sub.bearerServicesCsv()),
                names(sub.teleservicesCsv()),
                contexts,
                gprs ? rec.profile().chargingCharacteristics() : null,
                gprs ? NETWORK_ACCESS_MODE_ONLY_PACKET : null);
    }

    /** APN names of {@code apns} that have no MAP PDP type / QoS encoding. */
    public static List<String> apnsWithoutMapEncodings(List<HlrRepository.ApnMapData> apns) {
        List<String> out = new ArrayList<>();
        for (HlrRepository.ApnMapData a : apns) {
            if (a.pdpTypeHex() == null || a.qosSubscribedHex() == null) {
                out.add(a.apn());
            }
        }
        return out;
    }

    /**
     * One APN left out of GPRS subscription data, with the reason.
     * {@code invalid=true} means the operator provisioned a value but it is not a valid
     * MAP encoding (an error to report), {@code false} means it is absent.
     */
    public record MapEncodingProblem(String apn, String reason, boolean invalid) {}

    /** Every problem of one APN row: both MAP octet encodings checked, none silently skipped. */
    public static List<MapEncodingProblem> mapEncodingProblems(HlrRepository.ApnMapData a) {
        List<MapEncodingProblem> out = new ArrayList<>(2);
        String pdp = pdpTypeProblem(a.pdpTypeHex());
        if (pdp != null) {
            out.add(new MapEncodingProblem(a.apn(), "PDP-Type " + pdp, a.pdpTypeHex() != null));
        }
        String qos = qosSubscribedProblem(a.qosSubscribedHex());
        if (qos != null) {
            out.add(new MapEncodingProblem(a.apn(), "QoS-Subscribed " + qos, a.qosSubscribedHex() != null));
        }
        return out;
    }

    /**
     * PDP-Type of a PDP-Context (TS 29.002 §7.6.2.44): the allowed values are PPP (01),
     * Non-IP (02), IPv4 (21) and IPv6 (57) as the first octet. The ASN.1 declares
     * {@code OCTET STRING (SIZE (2))} while the clause names the value as HEX (21); the
     * second octet is coded per TS 29.060, which is not in this tree, so 1 or 2 octets
     * are accepted and the missing document is named in the report.
     */
    static String pdpTypeProblem(String hex) {
        if (hex == null || hex.isBlank()) {
            return "missing (mandatory in PDP-Context)";
        }
        byte[] b = octets(hex);
        if (b == null) {
            return "is not an octet string: " + hex;
        }
        if (b.length < 1 || b.length > 2) {
            return "must be 1 or 2 octets, got " + b.length;
        }
        int v = b[0] & 0xff;
        if (v != 0x01 && v != 0x02 && v != 0x21 && v != 0x57) {
            return String.format("0x%02X is not PPP(01)/Non-IP(02)/IPv4(21)/IPv6(57)", v);
        }
        return null;
    }

    /**
     * QoS-Subscribed of a PDP-Context: exactly 3 octets (TS 29.002 §7.6.3.47,
     * {@code QoS-Subscribed ::= OCTET STRING (SIZE (3))} at
     * ts_129002v180000p.txt:27804, coded as TS 24.008 §10.5.6.5 QoS octets 3-5,
     * ts_124008v160700p.txt:43494-43566), with the spare bits of figure 10.5.138
     * zero and no reserved class value.
     */
    static String qosSubscribedProblem(String hex) {
        if (hex == null || hex.isBlank()) {
            return "missing (mandatory in PDP-Context)";
        }
        byte[] b = octets(hex);
        if (b == null) {
            return "is not an octet string: " + hex;
        }
        if (b.length != 3) {
            return "is 3 octets (TS 29.002 §7.6.3.47), got " + b.length;
        }
        int o3 = b[0] & 0xff;
        int o4 = b[1] & 0xff;
        int o5 = b[2] & 0xff;
        if ((o3 & 0xC0) != 0) {
            return "octet 3 bits 8-7 are spare and shall be 0 (TS 24.008 §10.5.6.5)";
        }
        if ((o4 & 0x08) != 0) {
            return "octet 4 bit 4 is spare and shall be 0 (TS 24.008 §10.5.6.5)";
        }
        if ((o5 & 0xE0) != 0) {
            return "octet 5 bits 8-6 are spare and shall be 0 (TS 24.008 §10.5.6.5)";
        }
        if (((o3 >> 3) & 0x7) == 0x7) {
            return "has the reserved Delay class 111";
        }
        if ((o3 & 0x7) == 0x7) {
            return "has the reserved Reliability class 111";
        }
        if ((o4 & 0x7) == 0x7) {
            return "has the reserved Precedence class 111";
        }
        if (((o4 >> 4) & 0xF) == 0xF) {
            return "has the reserved Peak throughput 1111";
        }
        if ((o5 & 0x1F) == 0x1E) {
            return "has the reserved Mean throughput 11110";
        }
        return null;
    }

    /** Even-length hex octet string, or {@code null} when it is empty / odd / not hex. */
    static byte[] octets(String hex) {
        if (hex == null) {
            return null;
        }
        String v = hex.trim().replace(" ", "");
        if (v.isEmpty() || v.length() % 2 != 0) {
            return null;
        }
        try {
            return java.util.HexFormat.of().parseHex(v);
        } catch (IllegalArgumentException notHex) {
            return null;
        }
    }

    /**
     * Split the data into valid InsertSubscriberData arguments of at most
     * {@code maxItems} entries per list (TS 29.002 Annex C.3.1: every segment
     * must be a valid parameter; §8.8.1: networkAccessMode only in the first
     * segment). Always at least one segment.
     */
    public List<HlrSubscriberData> segments(int maxItems) {
        int max = Math.max(1, maxItems);
        int longest = Math.max(teleservices.size(),
                Math.max(bearerServices.size(), gprsContexts.size()));
        int count = Math.max(1, (longest + max - 1) / max);
        List<HlrSubscriberData> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new HlrSubscriberData(msisdn, subscriberStatus,
                    slice(bearerServices, i, max), slice(teleservices, i, max),
                    slice(gprsContexts, i, max), chargingCharacteristics,
                    i == 0 ? networkAccessMode : null));
        }
        return List.copyOf(out);
    }

    private static <T> List<T> slice(List<T> values, int index, int max) {
        int from = Math.min(values.size(), index * max);
        int to = Math.min(values.size(), from + max);
        return values.subList(from, to);
    }

    private static List<String> names(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }
}
