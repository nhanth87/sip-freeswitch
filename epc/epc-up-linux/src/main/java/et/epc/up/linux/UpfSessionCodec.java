package et.epc.up.linux;

import com.microjainslee.ra.pfcp.PfcpFar;
import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpQer;
import com.microjainslee.ra.pfcp.PfcpSdfFilter;
import com.microjainslee.ra.pfcp.PfcpSessionState;
import com.microjainslee.ra.pfcp.PfcpUrr;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Translates a PFCP session state (TS 29.244 §7.5) into the epc-upd PUT rule lines and back out
 * the URR identities a session references.
 *
 * <p>Line grammar of the daemon protocol v1:
     * {@code PDR id= prec= src=access|core far= [teid= addr=] [ue=] [flow=] [urr=] [qer=]},
     * {@code FAR id= action=forw|buff|drop [teid= addr=]}, {@code URR id=},
     * {@code QER id= [mbr_ul=] [mbr_dl=] [gbr_ul=] [gbr_dl=] [gate_ul=open|closed] [gate_dl=open|closed]}.
 */
public final class UpfSessionCodec {

    private UpfSessionCodec() {
    }

    /** Rule lines for one session, in a deterministic order (PDR, FAR, URR, QER by id). */
    public static List<String> rules(long seid, PfcpSessionState state) {
        return rules(seid, state, Map.of(), Set.of());
    }

    /** Rule lines including SDF filters the installed RA model does not retain in PfcpPdr. */
    public static List<String> rules(long seid, PfcpSessionState state,
                                     Map<Integer, String> sdfFlows, Set<Integer> sendEndMarkers) {
        if (state == null) {
            throw new IllegalArgumentException("session state is required");
        }
        List<String> out = new ArrayList<>();
        List<PfcpPdr> pdrs = new ArrayList<>(state.pdrs().values());
        pdrs.sort(Comparator.comparingInt(p -> Short.toUnsignedInt(p.pdrId())));
        for (PfcpPdr pdr : pdrs) {
            out.add(pdrLine(pdr, state.ueIpv4(), sdfFlows == null ? null : sdfFlows.get(
                    Short.toUnsignedInt(pdr.pdrId()))));
        }
        List<PfcpFar> fars = new ArrayList<>(state.fars().values());
        fars.sort(Comparator.comparingInt(PfcpFar::farId));
        for (PfcpFar far : fars) {
            out.add(farLine(far, sendEndMarkers != null && sendEndMarkers.contains(far.farId())));
        }
        for (int urrId : urrIds(state)) {
            out.add("URR id=" + Integer.toUnsignedString(urrId));
        }
        for (int qerId : qerIds(state)) {
            PfcpQer qer = state.qers().get(qerId);
            if (qer == null) {
                throw new IllegalArgumentException("PDR references missing QER " + qerId);
            }
            out.add(qerLine(qer));
        }
        return List.copyOf(out);
    }

    /** URR ids referenced by the session's PDRs, ascending. */
    public static Set<Integer> urrIds(PfcpSessionState state) {
        Set<Integer> ids = new TreeSet<>();
        if (state != null) {
            for (PfcpPdr pdr : state.pdrs().values()) {
                ids.addAll(pdr.urrIds());
            }
        }
        return ids;
    }

    /** QER ids referenced by the session's PDRs, ascending. */
    public static Set<Integer> qerIds(PfcpSessionState state) {
        Set<Integer> ids = new TreeSet<>();
        if (state != null) {
            for (PfcpPdr pdr : state.pdrs().values()) {
                ids.addAll(pdr.qerIds());
            }
        }
        return ids;
    }

    /** FARs whose old and new downstream F-TEIDs differ; SNDEM applies only to these FARs. */
    public static Set<Integer> changedFarIds(PfcpSessionState before, PfcpSessionState after) {
        Set<Integer> changed = new TreeSet<>();
        if (before == null || after == null) {
            return changed;
        }
        for (Map.Entry<Integer, PfcpFar> entry : after.fars().entrySet()) {
            PfcpFar old = before.fars().get(entry.getKey());
            PfcpFteid previous = old == null ? null : old.remote();
            PfcpFteid current = entry.getValue().remote();
            if (previous != null && current != null && !previous.equals(current)) {
                changed.add(entry.getKey());
            }
        }
        return Set.copyOf(changed);
    }

    /** Create URR definitions carried by a request, by URR id (last one wins). */
    public static Map<Integer, PfcpUrr> urrDefinitions(List<PfcpIe> ies) {
        Map<Integer, PfcpUrr> out = new LinkedHashMap<>();
        if (ies == null) {
            return out;
        }
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_URR) {
                PfcpUrr urr = PfcpIes.parseUrr(ie);
                out.put(urr.urrId(), urr);
            }
        }
        return out;
    }

    /** Applies the Create URR and Measurement-Period Update URR primitives retained by ra-pfcp. */
    public static Map<Integer, PfcpUrr> applyUrrDefinitions(Map<Integer, PfcpUrr> current,
                                                             List<PfcpIe> ies) {
        Map<Integer, PfcpUrr> out = new LinkedHashMap<>();
        if (current != null) {
            out.putAll(current);
        }
        if (ies == null) {
            return Map.copyOf(out);
        }
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_URR) {
                PfcpUrr urr = PfcpIes.parseUrr(ie);
                validatePeriod(urr);
                out.put(urr.urrId(), urr);
            } else if (ie.type() == PfcpIe.UPDATE_URR) {
                List<PfcpIe> children = PfcpIes.children(ie);
                PfcpIe idIe = PfcpIes.find(children, PfcpIe.URR_ID);
                if (idIe == null || idIe.value().length != 4) {
                    throw new IllegalArgumentException("Update URR lacks a valid URR ID");
                }
                int id = (int) ByteBuffer.wrap(idIe.value()).getInt();
                PfcpUrr old = out.get(id);
                if (old == null) {
                    throw new IllegalArgumentException("Update URR references unknown URR " + id);
                }
                Integer period = null;
                Integer triggers = null;
                for (PfcpIe child : children) {
                    if (child.type() == PfcpIe.URR_ID) {
                        continue;
                    }
                    if (child.type() == PfcpIe.MEASUREMENT_PERIOD) {
                        period = unsigned32(child, "Measurement Period");
                    } else if (child.type() == PfcpIe.REPORTING_TRIGGERS) {
                        triggers = PfcpIes.flags(child.value());
                    } else {
                        throw new IllegalArgumentException("Update URR IE " + child.type()
                                + " is not supported by the UP measurement path");
                    }
                }
                PfcpUrr updated = new PfcpUrr(id, old.measurementMethod(),
                        triggers == null ? old.reportingTriggers() : triggers,
                        old.volumeThresholdBytes(), old.timeThresholdSeconds(),
                        period == null ? old.measurementPeriod() : period);
                validatePeriod(updated);
                out.put(id, updated);
            }
        }
        return Map.copyOf(out);
    }

    private static int unsigned32(PfcpIe ie, String name) {
        if (ie.value().length != 4) {
            throw new IllegalArgumentException(name + " must be four octets");
        }
        long value = Integer.toUnsignedLong(ByteBuffer.wrap(ie.value()).getInt());
        if (value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(name + " exceeds the installed RA's signed range");
        }
        return (int) value;
    }

    private static void validatePeriod(PfcpUrr urr) {
        if ((urr.reportingTriggers() & PfcpIe.UT_PERIO) != 0 && urr.measurementPeriod() <= 0) {
            throw new IllegalArgumentException("PERIO requires a positive Measurement Period "
                    + "(TS 29.244 Table 7.5.9.2-1 :9125)");
        }
    }

    private static String pdrLine(PfcpPdr pdr, InetAddress sessionUe, String flow) {
        if (pdr.farId() == null) {
            throw new IllegalArgumentException("PDR " + Short.toUnsignedInt(pdr.pdrId()) + " has no FAR");
        }
        StringBuilder line = new StringBuilder("PDR id=")
                .append(Short.toUnsignedInt(pdr.pdrId()))
                .append(" prec=").append(Integer.toUnsignedString(pdr.precedence()))
                .append(" src=").append(sourceInterface(pdr.sourceInterface()))
                .append(" far=").append(Integer.toUnsignedString(pdr.farId()));
        PfcpFteid local = pdr.local();
        if (local != null && local.teid() != 0 && local.address() != null) {
            line.append(" teid=").append(Integer.toUnsignedString(local.teid()))
                    .append(" addr=").append(ipv4(local.address(), "PDR local"));
        }
        InetAddress ue = pdr.ueIpv4() != null ? pdr.ueIpv4() : sessionUe;
        if (ue != null) {
            line.append(" ue=").append(ipv4(ue, "UE"));
        }
        if (flow != null) {
            line.append(" flow=").append(flow);
        }
        if (!pdr.urrIds().isEmpty()) {
            line.append(" urr=").append(joinIds(pdr.urrIds()));
        }
        // QER definitions are retained by ra-pfcp's PfcpSessionState and serialized below.
        if (!pdr.qerIds().isEmpty()) {
            line.append(" qer=").append(joinIds(pdr.qerIds()));
        }
        return line.toString();
    }

    private static String farLine(PfcpFar far, boolean sendEndMarker) {
        int action = far.applyAction();
        String apply;
        if ((action & PfcpIe.APPLY_FORW) != 0 && far.remote() != null) {
            apply = "forw";
        } else if ((action & PfcpIe.APPLY_BUFF) != 0) {
            apply = "buff";
        } else if ((action & PfcpIe.APPLY_FORW) != 0) {
            apply = "forw"; // no peer: send the inner packet to SGi
        } else {
            apply = "drop";
        }
        StringBuilder line = new StringBuilder("FAR id=")
                .append(Integer.toUnsignedString(far.farId()))
                .append(" action=").append(apply);
        if ("forw".equals(apply) && far.remote() != null) {
            line.append(" teid=").append(Integer.toUnsignedString(far.remote().teid()))
                    .append(" addr=").append(ipv4(far.remote().address(), "FAR remote"));
        }
        if (sendEndMarker && "forw".equals(apply) && far.remote() != null) {
            line.append(" sndem=1");
        }
        return line.toString();
    }

    private static String qerLine(PfcpQer qer) {
        StringBuilder line = new StringBuilder("QER id=")
                .append(Integer.toUnsignedString(qer.qerId()))
                .append(" gate_ul=").append((qer.gateStatus() & 1) != 0 ? "open" : "closed")
                .append(" gate_dl=").append((qer.gateStatus() & 2) != 0 ? "open" : "closed");
        if (qer.mbr() != null) {
            line.append(" mbr_ul=").append(bps(qer.mbr().ulKbps()))
                    .append(" mbr_dl=").append(bps(qer.mbr().dlKbps()));
        }
        if (qer.gbr() != null) {
            line.append(" gbr_ul=").append(bps(qer.gbr().ulKbps()))
                    .append(" gbr_dl=").append(bps(qer.gbr().dlKbps()));
        }
        return line.toString();
    }

    private static long bps(long kbps) {
        return Math.multiplyExact(kbps, 1_000L);
    }

    /**
     * Merge Create/Remove PDR SDF IEs into the metadata map retained alongside PfcpSessionState.
     * The installed PfcpPdr record has no SDF field, so dropping this map would lose the PDI.
     */
    public static Map<Integer, String> applySdfFilters(Map<Integer, String> current, List<PfcpIe> ies) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (current != null) {
            out.putAll(current);
        }
        if (ies == null) {
            return Map.copyOf(out);
        }
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_PDR) {
                PfcpPdr pdr = PfcpIes.parsePdr(ie);
                int pdrId = Short.toUnsignedInt(pdr.pdrId());
                PfcpIe pdi = PfcpIes.find(PfcpIes.children(ie), PfcpIe.PDI);
                List<PfcpIe> sdfIes = pdi == null ? List.of()
                        : PfcpIes.children(pdi).stream()
                                .filter(child -> child.type() == PfcpIe.SDF_FILTER).toList();
                if (sdfIes.size() > 1) {
                    throw new IllegalArgumentException("multiple SDF filters in PDR " + pdrId
                            + " are not supported by epc-upd");
                }
                if (sdfIes.isEmpty()) {
                    out.remove(pdrId);
                } else {
                    PfcpSdfFilter sdf = PfcpIes.parseSdfFilter(sdfIes.getFirst());
                    byte[] description = sdf.flowDescription();
                    if (description == null || description.length == 0) {
                        throw new IllegalArgumentException("SDF filter in PDR " + pdrId
                                + " has no Flow-Description");
                    }
                    out.put(pdrId, toUpdFlow(new String(description, StandardCharsets.US_ASCII)));
                }
            } else if (ie.type() == PfcpIe.REMOVE_PDR) {
                out.remove(PfcpIes.parseRemovedId(ie));
            }
        }
        return Map.copyOf(out);
    }

    /** TS 29.212 §5.4.2 :10702-10726 Flow-Description to the daemon's explicit IPv4 5-tuple. */
    static String toUpdFlow(String description) {
        String[] parts = description.trim().split("\\s+");
        if (parts.length < 7 || !"permit".equals(parts[0]) || !"out".equals(parts[1])
                || !"from".equals(parts[3])) {
            throw new IllegalArgumentException("unsupported Flow-Description: " + description);
        }
        String protocol = "ip".equals(parts[2]) ? "any" : decimal(parts[2], "protocol", 255);
        int to = -1;
        for (int i = 4; i < parts.length; i++) {
            if ("to".equals(parts[i])) {
                to = i;
                break;
            }
        }
        if (to < 0 || to > 6 || to + 1 >= parts.length || parts.length > to + 3) {
            throw new IllegalArgumentException("unsupported Flow-Description fields: " + description);
        }
        String remote = addressFilter(parts[4], false);
        String remotePort = to == 6 ? portFilter(parts[5]) : "any";
        String local = addressFilter(parts[to + 1], true);
        String localPort = parts.length == to + 3 ? portFilter(parts[to + 2]) : "any";
        return protocol + "," + remote + "," + local + "," + remotePort + "," + localPort;
    }

    private static String addressFilter(String value, boolean destination) {
        if ("any".equals(value) || destination && "assigned".equals(value)) {
            return "any";
        }
        if (value.indexOf(':') >= 0 || value.startsWith("!")) {
            throw new IllegalArgumentException("unsupported IPv6/inverted Flow-Description address: " + value);
        }
        return value;
    }

    private static String portFilter(String value) {
        if (value.matches("[0-9]{1,5}")) {
            int port = Integer.parseInt(value);
            if (port > 65_535) {
                throw new IllegalArgumentException("port out of range: " + value);
            }
            return port + "-" + port;
        }
        if (value.matches("[0-9]{1,5}-[0-9]{1,5}")) {
            String[] range = value.split("-");
            int first = Integer.parseInt(range[0]);
            int last = Integer.parseInt(range[1]);
            if (first > 65_535 || last > 65_535 || first > last) {
                throw new IllegalArgumentException("port range out of range: " + value);
            }
            return value;
        }
        throw new IllegalArgumentException("unsupported Flow-Description port: " + value);
    }

    private static String decimal(String value, String what, int max) {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 0 || parsed > max) {
                throw new IllegalArgumentException(what + " out of range: " + value);
            }
            return Integer.toString(parsed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("unsupported " + what + ": " + value, e);
        }
    }

    private static String ipv4(InetAddress address, String what) {
        if (!(address instanceof java.net.Inet4Address)) {
            throw new IllegalArgumentException(what + " address is not IPv4: " + address);
        }
        return address.getHostAddress();
    }

    private static String sourceInterface(int iface) {
        if (iface == PfcpIe.INTERFACE_ACCESS) {
            return "access";
        }
        if (iface == PfcpIe.INTERFACE_CORE || iface == PfcpIe.INTERFACE_SGI_N6_LAN) {
            return "core";
        }
        throw new IllegalArgumentException("unsupported source interface " + iface);
    }

    private static String joinIds(List<Integer> ids) {
        StringBuilder out = new StringBuilder();
        for (int id : ids) {
            if (!out.isEmpty()) {
                out.append(',');
            }
            out.append(Integer.toUnsignedString(id));
        }
        return out.toString();
    }
}
