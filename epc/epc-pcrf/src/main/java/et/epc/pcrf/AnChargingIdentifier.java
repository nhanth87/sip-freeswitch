package et.epc.pcrf;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Access-Network-Charging-Identifier correlation between Gx and Rx.
 *
 * <p>Gx: {@code Access-Network-Charging-Identifier-Gx} (TS 29.212 §5.3.22, AVP 1022,
 * Grouped, vendor 10415, M-bit) carries an
 * {@code Access-Network-Charging-Identifier-Value} (AVP 503, OctetString) and optional
 * {@code Charging-Rule-Name}(s) (AVP 1005). Rx: the PCRF forwards the identifier to the AF
 * in {@code Access-Network-Charging-Identifier} (TS 29.214 §5.3.3, AVP 502, Grouped,
 * vendor 10415, M-bit), whose value AVP is the same code 503 (§5.3.4); {@code Flows}
 * (§5.3.10) scopes it to the affected service data flows.</p>
 *
 * <p>Persisted form (one TEXT column): entries separated by {@code ;}, each
 * {@code <hex of 503 octets>[#<rule name>[|<rule name>...]]}. Rule names are
 * percent-escaped for {@code %} {@code ;} {@code #} {@code |}.</p>
 */
final class AnChargingIdentifier {

    private static final char ENTRY_SEP = ';';
    private static final char SCOPE_SEP = '#';
    private static final char NAME_SEP = '|';

    private AnChargingIdentifier() {}

    /** One Gx identifier and the PCC rule names it is scoped to (empty = whole session). */
    record Entry(String valueHex, List<String> ruleNames) {
        Entry {
            Objects.requireNonNull(valueHex);
            if (valueHex.isEmpty() || !valueHex.equals(valueHex.toLowerCase(java.util.Locale.ROOT)))
                throw new IllegalArgumentException("charging identifier must be lower-case hex");
            byte[] octets = HexFormat.of().parseHex(valueHex);
            if (octets.length == 0) {
                throw new IllegalArgumentException("charging identifier must not be empty");
            }
            ruleNames = ruleNames == null ? List.of() : List.copyOf(ruleNames);
        }

        byte[] octets() {
            return HexFormat.of().parseHex(valueHex);
        }
    }

    /**
     * Read every typed 1022 of a Gx message. A malformed identifier is refused, never
     * silently dropped: the header/type is checked against TS 29.212 §5.3.22 and the
     * Table 5.3.0.1 flags.
     */
    static List<Entry> fromGx(List<DiameterAvp> avps) {
        if (avps == null) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>();
        for (DiameterAvp avp : avps) {
            if (avp == null || avp.code() != GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX) {
                continue;
            }
            if (avp.vendorId() != GxHandler.VENDOR_3GPP || !avp.mandatory()
                    || avp.type() != DiameterAvp.Type.GROUPED) {
                throw new IllegalArgumentException(
                        "Access-Network-Charging-Identifier-Gx has invalid Diameter AVP header");
            }
            List<DiameterAvp> children = RxHandler.children(avp);
            DiameterAvp value = RxHandler.first(children, GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE);
            if (value == null) {
                throw new IllegalArgumentException(
                        "Access-Network-Charging-Identifier-Gx without its value (TS 29.212 §5.3.22)");
            }
            if (value.vendorId() != GxHandler.VENDOR_3GPP || !value.mandatory()
                    || value.asOctets() == null || value.asOctets().length == 0
                    || !(value.type() == DiameterAvp.Type.OCTET_STRING
                        // The vendor RA has no 3GPP dictionary: its classifier decodes a
                        // 4-octet, non-UTF-8 AVP as UNSIGNED32 (DiameterEventClassifier
                        // .leafOf), so the wire OctetString 503 arrives as U32 with the
                        // same four octets. Accepted, never the reverse.
                        || (value.type() == DiameterAvp.Type.UNSIGNED32
                            && value.asOctets().length == 4))) {
                throw new IllegalArgumentException(
                        "Access-Network-Charging-Identifier-Value has invalid header/value");
            }
            List<String> names = new ArrayList<>();
            for (DiameterAvp name : RxHandler.all(children, GxHandler.CHARGING_RULE_NAME)) {
                if (name.vendorId() != GxHandler.VENDOR_3GPP || !name.mandatory()
                        || name.type() != DiameterAvp.Type.UTF8_STRING || name.asUtf8() == null) {
                    throw new IllegalArgumentException("Charging-Rule-Name has invalid Diameter AVP header");
                }
                names.add(name.asUtf8());
            }
            out.add(new Entry(HexFormat.of().formatHex(value.asOctets()), names));
        }
        return List.copyOf(out);
    }

    static String encode(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        StringBuilder b = new StringBuilder();
        for (Entry entry : entries) {
            if (b.length() > 0) {
                b.append(ENTRY_SEP);
            }
            b.append(entry.valueHex());
            if (!entry.ruleNames().isEmpty()) {
                b.append(SCOPE_SEP);
                boolean first = true;
                for (String name : entry.ruleNames()) {
                    if (!first) {
                        b.append(NAME_SEP);
                    }
                    b.append(escape(name));
                    first = false;
                }
            }
        }
        return b.toString();
    }

    static List<Entry> decode(String stored) {
        if (stored == null || stored.isBlank()) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>();
        for (String part : stored.split(String.valueOf(ENTRY_SEP), -1)) {
            if (part.isEmpty()) {
                continue;
            }
            int hash = part.indexOf(SCOPE_SEP);
            String hex = hash < 0 ? part : part.substring(0, hash);
            List<String> names = new ArrayList<>();
            if (hash >= 0) {
                for (String name : part.substring(hash + 1).split("\\" + NAME_SEP, -1)) {
                    if (!name.isEmpty()) {
                        names.add(unescape(name));
                    }
                }
            }
            out.add(new Entry(hex, names));
        }
        return List.copyOf(out);
    }

    /**
     * Rx {@code Access-Network-Charging-Identifier} AVPs (TS 29.214 §5.3.3, Table 5.3.0.1:
     * code 502, vendor 10415, M-bit, Grouped). An entry scoped to rule names carries a
     * {@code Flows} AVP for the matching AF rules; an unscoped entry applies to all flows
     * and carries none. An identifier whose rule names match no AF rule is not sent.
     */
    static List<DiameterAvp> toRx(List<Entry> entries, List<RxPccRule> afRules) {
        List<DiameterAvp> out = new ArrayList<>();
        for (Entry entry : entries) {
            List<DiameterAvp> children = new ArrayList<>();
            children.add(DiameterAvp.octets(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                    GxHandler.VENDOR_3GPP, entry.octets(), true));
            if (!entry.ruleNames().isEmpty()) {
                List<RxPccRule> scoped = afRules == null ? List.of() : afRules.stream()
                        .filter(rule -> entry.ruleNames().contains(rule.name()))
                        .toList();
                if (scoped.isEmpty()) {
                    continue;
                }
                Map<Long, List<RxPccRule>> byComponent = new LinkedHashMap<>();
                for (RxPccRule rule : scoped) {
                    byComponent.computeIfAbsent(rule.mediaComponentNumber(),
                            ignored -> new ArrayList<>()).add(rule);
                }
                for (Map.Entry<Long, List<RxPccRule>> component : byComponent.entrySet()) {
                    List<DiameterAvp> flows = new ArrayList<>();
                    flows.add(DiameterAvp.u32(RxHandler.MEDIA_COMPONENT_NUMBER,
                            GxHandler.VENDOR_3GPP, component.getKey(), true));
                    for (RxPccRule rule : component.getValue()) {
                        flows.add(DiameterAvp.u32(RxHandler.FLOW_NUMBER, GxHandler.VENDOR_3GPP,
                                rule.flowNumber(), true));
                    }
                    component.getValue().stream().map(RxPccRule::contentVersion)
                            .filter(Objects::nonNull).distinct()
                            .forEach(version -> flows.add(GxHandler.u64Vendor(
                                    RxHandler.CONTENT_VERSION, version)));
                    children.add(DiameterAvp.grouped3gpp(RxHandler.FLOWS, flows));
                }
            }
            out.add(DiameterAvp.grouped(RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER,
                    GxHandler.VENDOR_3GPP, true, List.copyOf(children)));
        }
        return List.copyOf(out);
    }

    private static String escape(String name) {
        StringBuilder b = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            if (c == '%' || c == ENTRY_SEP || c == SCOPE_SEP || c == NAME_SEP) {
                b.append('%').append(String.format("%02X", (int) c));
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    private static String unescape(String name) {
        StringBuilder b = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '%' && i + 2 < name.length()) {
                b.append((char) Integer.parseInt(name.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }
}
