package et.epc.pgwc;

import com.microjainslee.ra.pfcp.PfcpFar;
import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpQer;
import com.microjainslee.ra.pfcp.PfcpSdfFilter;
import com.microjainslee.ra.pfcp.PfcpUrr;
import et.epc.pcef.PccRule;
import et.epc.pcef.PolicyDecision;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The Sxb rule set of one default bearer at the PGW-U, the IP anchor (TS 23.214 §5.2.2):
 *
 * <pre>
 *  PDR 1 (ACCESS, F-TEID S5-U PGW, UE IP src, OHR GTP-U) → FAR 1 FORW → CORE (SGi), URR 1
 *  PDR 2 (CORE,   UE IP dst)                            → FAR 2 FORW → ACCESS, OHC S5-U SGW, URR 1
 * </pre>
 *
 * <p>URR 1 (TS 29.244 §5.2.2) measures volume and duration on both directions and reports when the
     * time threshold (trigger TIMTH) or the volume threshold (VOLTH) is reached. So the PGW-C receives
 * Usage Reports (Session Report Request, and a final one in the Session Deletion
 * Response, §7.5.7) without polling the UP.
 */
public final class SxbRules {

    public static final int UPLINK = 1, DOWNLINK = 2, QER = 1, URR = 1;

    /**
     * Gate Status bitmask in ra-pfcp's {@code PfcpQer} convention (bit set = gate open): bit 0 =
     * UL open, bit 1 = DL open (the same reading as {@code UpfSessionCodec.qerLine}). The RA maps
     * an open field to the TS 29.244 §8.2.7 value 0 and a closed one to 1 (Tables 8.2.7-1/2), but
     * writes the two fields one bit lower than Figure 8.2.7-1 (UL bits 4-3, DL bits 2-1): the
     * symmetric wire octet is 0x00 when open and 0x05 when closed, where the figure gives 0x0A.
     * The RA is a fixed artifact (no source in this tree); the deviation is recorded in REPORT.
     * Gating open sets both directions open; gating closed sets both closed (§5.4.3).
     */
    static final int GATE_OPEN = 3, GATE_CLOSED = 0;

    /** Default periodic/volume reporting thresholds used by the compat overload. */
    public static final long DEFAULT_VOLUME_THRESHOLD_BYTES = 1_048_576L;
    public static final int DEFAULT_TIME_THRESHOLD_SECONDS = 60;

    private SxbRules() {}

    public static List<PfcpIe> establish(PfcpFteid pgwS5u, PfcpFteid sgwS5u, InetAddress ue) {
        return establish(pgwS5u, sgwS5u, ue, DEFAULT_VOLUME_THRESHOLD_BYTES, DEFAULT_TIME_THRESHOLD_SECONDS, true);
    }

    /**
     * @param volumeThresholdBytes URR volume threshold in octets (0 = no volume IE)
     * @param timeThresholdSeconds URR time threshold (0 = no time IE)
     */
    public static List<PfcpIe> establish(PfcpFteid pgwS5u, PfcpFteid sgwS5u, InetAddress ue,
                                         long volumeThresholdBytes, int timeThresholdSeconds) {
        return establish(pgwS5u, sgwS5u, ue, volumeThresholdBytes, timeThresholdSeconds, true);
    }

    /**
     * @param gatingOpen TS 29.244 §5.4.3 gating control: the QER's Gate Status IE — open (forward)
     *                   or closed (discard) in both directions (§8.2.7).
     */
    public static List<PfcpIe> establish(PfcpFteid pgwS5u, PfcpFteid sgwS5u, InetAddress ue,
                                         long volumeThresholdBytes, int timeThresholdSeconds,
                                         boolean gatingOpen) {
        int gate = gatingOpen ? GATE_OPEN : GATE_CLOSED;
        return List.of(
                PfcpIes.createPdr(new PfcpPdr((short) UPLINK, 255, PfcpIe.INTERFACE_ACCESS, pgwS5u, ue,
                        UPLINK, List.of(QER), List.of(URR), PfcpIes.OHR_GTPU_UDP_IPV4)),
                PfcpIes.createFar(new PfcpFar(UPLINK, PfcpIe.APPLY_FORW, null), PfcpIe.INTERFACE_CORE),
                PfcpIes.createPdr(new PfcpPdr((short) DOWNLINK, 254, PfcpIe.INTERFACE_CORE, null, ue,
                        DOWNLINK, List.of(QER), List.of(URR), null)),
                PfcpIes.createFar(new PfcpFar(DOWNLINK, PfcpIe.APPLY_FORW, sgwS5u), PfcpIe.INTERFACE_ACCESS),
                PfcpIes.createQer(new PfcpQer(QER, gate)),
                PfcpIes.createUrr(new PfcpUrr(URR, PfcpIe.MM_VOLUME | PfcpIe.MM_DURATION,
                        PfcpIe.UT_TIMTH | PfcpIe.UT_VOLTH, volumeThresholdBytes, timeThresholdSeconds)));
    }

    /**
     * Sxb rules for the current Gx decision. A PCC Flow-Description gets its own pair of PDRs and
     * QER so one rule's gate/rate cannot affect another. The base QER enforces APN-AMBR on the
     * non-GBR fallback PDRs and is also referenced by non-GBR PCC PDRs (TS 29.244 §7.5.2.5
     * :9415-9438; APN-AMBR applies to non-GBR bearers, TS 23.401 §4.7.3 :7132-7138).
     *
     * <p>The existing PccRule model has no rule precedence or Flow-Direction field. Current local
     * Gx construction emits BIDIRECTIONAL filters; rule list order is retained as precedence here.
     * The external direction/precedence loss remains an explicit input-model limitation.
     */
    public static List<PfcpIe> establish(PfcpFteid pgwS5u, PfcpFteid sgwS5u, InetAddress ue,
                                         long volumeThresholdBytes, int timeThresholdSeconds,
                                         PolicyDecision policy) {
        if (policy == null) {
            throw new IllegalArgumentException("policy is required");
        }
        List<PccRule> rules = policy.rules();
        if (rules.size() > 7) {
            throw new IllegalArgumentException("at most seven filtered PCC rules fit the UP PDR limit");
        }
        for (PccRule rule : rules) {
            if (rule.flowDescription().isBlank()) {
                throw new IllegalArgumentException("PCC rule " + rule.name()
                        + " has no Flow-Description; SDF-scoped QoS cannot be enforced");
            }
        }

        boolean baseGateOpen = !rules.isEmpty() || policy.gatingOpen();
        List<PfcpIe> ies = new ArrayList<>();
        List<Integer> defaultQer = List.of(QER);
        ies.add(PfcpIes.createPdr(new PfcpPdr((short) UPLINK, 255, PfcpIe.INTERFACE_ACCESS,
                pgwS5u, ue, UPLINK, defaultQer, List.of(URR), PfcpIes.OHR_GTPU_UDP_IPV4)));
        ies.add(PfcpIes.createFar(new PfcpFar(UPLINK, PfcpIe.APPLY_FORW, null), PfcpIe.INTERFACE_CORE));
        ies.add(PfcpIes.createPdr(new PfcpPdr((short) DOWNLINK, 254, PfcpIe.INTERFACE_CORE,
                null, ue, DOWNLINK, defaultQer, List.of(URR), null)));
        ies.add(PfcpIes.createFar(new PfcpFar(DOWNLINK, PfcpIe.APPLY_FORW, sgwS5u),
                PfcpIe.INTERFACE_ACCESS));
        ies.add(PfcpIes.createQer(new PfcpQer(QER, baseGateOpen ? GATE_OPEN : GATE_CLOSED,
                bitrate(policy.qos().apnAmbrUlBps(), policy.qos().apnAmbrDlBps()), null)));
        ies.add(PfcpIes.createUrr(new PfcpUrr(URR, PfcpIe.MM_VOLUME | PfcpIe.MM_DURATION,
                PfcpIe.UT_TIMTH | PfcpIe.UT_VOLTH, volumeThresholdBytes, timeThresholdSeconds)));

        for (int index = 0; index < rules.size(); index++) {
            PccRule rule = rules.get(index);
            int pdrId = 100 + 2 * index;
            int qerId = 2 + index;
            boolean gbr = rule.gbrUlBps() > 0 || rule.gbrDlBps() > 0;
            List<Integer> qers = gbr ? List.of(qerId) : List.of(QER, qerId);
            PfcpBitrate mbr = bitrate(rule.mbrUlBps(), rule.mbrDlBps());
            PfcpBitrate guaranteed = bitrate(rule.gbrUlBps(), rule.gbrDlBps());
            int gate = rule.gatingOpen() ? GATE_OPEN : GATE_CLOSED;
            PfcpPdr uplink = new PfcpPdr((short) pdrId, index + 1, PfcpIe.INTERFACE_ACCESS,
                    pgwS5u, ue, pdrId, qers, List.of(URR), PfcpIes.OHR_GTPU_UDP_IPV4);
            PfcpPdr downlink = new PfcpPdr((short) (pdrId + 1), index + 1,
                    PfcpIe.INTERFACE_CORE, null, ue, pdrId + 1, qers, List.of(URR), null);
            ies.add(createPdrWithSdf(uplink, rule.flowDescription()));
            ies.add(PfcpIes.createFar(new PfcpFar(pdrId, PfcpIe.APPLY_FORW, null),
                    PfcpIe.INTERFACE_CORE));
            ies.add(createPdrWithSdf(downlink, rule.flowDescription()));
            ies.add(PfcpIes.createFar(new PfcpFar(pdrId + 1, PfcpIe.APPLY_FORW, sgwS5u),
                    PfcpIe.INTERFACE_ACCESS));
            ies.add(PfcpIes.createQer(new PfcpQer(qerId, gate, mbr, guaranteed)));
        }
        return List.copyOf(ies);
    }

    private static PfcpIe createPdrWithSdf(PfcpPdr pdr, String flowDescription) {
        byte[] flow = flowDescription.getBytes(StandardCharsets.US_ASCII);
        if (!flowDescription.equals(new String(flow, StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException("Flow-Description must contain US-ASCII bytes");
        }
        PfcpIe encoded = PfcpIes.createPdr(pdr);
        List<PfcpIe> pdrChildren = new ArrayList<>(PfcpIes.children(encoded));
        for (int i = 0; i < pdrChildren.size(); i++) {
            PfcpIe pdi = pdrChildren.get(i);
            if (pdi.type() != PfcpIe.PDI) {
                continue;
            }
            List<PfcpIe> pdiChildren = new ArrayList<>(PfcpIes.children(pdi));
            pdiChildren.add(PfcpIes.sdfFilter(new PfcpSdfFilter(flow, null, null, null, null)));
            pdrChildren.set(i, new PfcpIe(PfcpIe.PDI, PfcpCodec.encodeIes(pdiChildren)));
            return new PfcpIe(PfcpIe.CREATE_PDR, PfcpCodec.encodeIes(pdrChildren));
        }
        throw new IllegalStateException("Create PDR lacks PDI");
    }

    private static PfcpBitrate bitrate(long ulBps, long dlBps) {        if (ulBps < 0 || dlBps < 0) {
            throw new IllegalArgumentException("bit rates must be non-negative");
        }
        if (ulBps == 0 && dlBps == 0) {
            return null;
        }
        return new PfcpBitrate(kbpsCeiling(ulBps), kbpsCeiling(dlBps));
    }

    private static long kbpsCeiling(long bps) {
        return bps / 1_000L + (bps % 1_000L == 0 ? 0 : 1);
    }

    /** A PCC rule's MBR as a QER MBR (TS 29.244 §8.2.8), null when the rule carries none. */
    static PfcpBitrate ruleMbr(PccRule rule) {
        return rule == null ? null : bitrate(rule.mbrUlBps(), rule.mbrDlBps());
    }

    /** A PCC rule's GBR as a QER GBR (TS 29.244 §8.2.9), null when the rule carries none. */
    static PfcpBitrate ruleGbr(PccRule rule) {
        return rule == null ? null : bitrate(rule.gbrUlBps(), rule.gbrDlBps());
    }

    /** A PCC rule's gate as ra-pfcp's Gate Status bitmask (TS 29.244 §8.2.7), open without a rule. */
    static int ruleGate(PccRule rule) {
        return rule == null || rule.gatingOpen() ? GATE_OPEN : GATE_CLOSED;
    }

    /** A PCC rule's Flow-Description for the PDI SDF filter (TS 29.244 §8.2.5), or null. */
    static String ruleFlow(PccRule rule) {
        return rule == null || rule.flowDescription().isBlank() ? null : rule.flowDescription();
    }

    /**
     * Rule-id scheme shared with {@code SxaRules}: a dedicated bearer (EBI 5–15) owns the UL
     * PDR/FAR id {@code 2·EBI} and the DL PDR/FAR id {@code 2·EBI + 1} — never colliding with the
     * default bearer's ids 1/2. Each dedicated bearer has a separate QER so it cannot inherit
     * another bearer's gate/rate by sharing QER 1 (TS 29.244 §7.5.2.5 :9415-9427).
     */
    public static int dedicatedUlId(int ebi) {
        return 2 * ebi;
    }

    public static int dedicatedDlId(int ebi) {
        return 2 * ebi + 1;
    }

    /** Dedicated-bearer QER ID, disjoint from default/PCC QER IDs. */
    public static int dedicatedQerId(int ebi) {
        if (ebi < 5 || ebi > 15) {
            throw new IllegalArgumentException("dedicated EBI out of range: " + ebi);
        }
        return 32 + ebi;
    }

    /**
     * Session Modification IEs that create the dedicated bearer's PDR/FAR pair at the PGW-U
     * (TS 29.244 §7.5.4.17, Create PDR/FAR encoded as in §7.5.2.2 / §7.5.2.3): an uplink PDR on
     * the dedicated S5-U PGW F-TEID (ACCESS → CORE/SGi) and a downlink PDR on the UE IP
     * (CORE → ACCESS) toward the dedicated S5-U SGW F-TEID. Without a rule this is an
     * open-gate, unlimited-QER pair; {@link #createDedicated(int, PfcpFteid, PfcpFteid,
     * InetAddress, PfcpBitrate, PfcpBitrate, int, String)} carries the rule's gate, rates and
     * SDF into the PDI.
     */
    public static List<PfcpIe> createDedicated(int ebi, PfcpFteid pgwS5u, PfcpFteid sgwS5u, InetAddress ue) {
        return createDedicated(ebi, pgwS5u, sgwS5u, ue, null, null, GATE_OPEN, null);
    }

    /**
     * The dedicated bearer's PDR/FAR pair with its own QER carrying the bearer's gate, MBR and
     * GBR (TS 29.244 §8.2.7 / §8.2.8 / §8.2.9) and, when the PCC rule has a Flow-Description,
     * an SDF filter in both PDRs' PDI (§8.2.5). A dedicated bearer never shares the default
     * bearer's QER (§7.5.2.5), so a differing rule cannot inherit its gate or rate.
     */
    public static List<PfcpIe> createDedicated(int ebi, PfcpFteid pgwS5u, PfcpFteid sgwS5u,
                                               InetAddress ue, PfcpBitrate mbr, PfcpBitrate gbr,
                                               int gate, String flowDescription) {
        int ul = dedicatedUlId(ebi);
        int dl = dedicatedDlId(ebi);
        int qer = dedicatedQerId(ebi);
        // A non-GBR dedicated bearer is still under APN-AMBR (TS 23.401 :7132-7138), so it
        // references QER 1 as well; a GBR bearer is outside the APN-AMBR scope and keeps only
        // its own QER (§7.5.2.5).
        List<Integer> qers = gbr == null ? List.of(QER, qer) : List.of(qer);
        PfcpPdr uplink = new PfcpPdr((short) ul, 255, PfcpIe.INTERFACE_ACCESS, pgwS5u, ue,
                ul, qers, List.of(URR), PfcpIes.OHR_GTPU_UDP_IPV4);
        PfcpPdr downlink = new PfcpPdr((short) dl, 254, PfcpIe.INTERFACE_CORE, null, ue,
                dl, qers, List.of(URR), null);
        // §5.2.1A.2A :1672-1674: the Flow Description goes into the PDI of the PDR whether it
        // matches uplink or downlink traffic; the UP swaps source/destination for ACCESS.
        boolean sdf = flowDescription != null && !flowDescription.isBlank();
        return List.of(
                sdf ? createPdrWithSdf(uplink, flowDescription) : PfcpIes.createPdr(uplink),
                PfcpIes.createFar(new PfcpFar(ul, PfcpIe.APPLY_FORW, null), PfcpIe.INTERFACE_CORE),
                sdf ? createPdrWithSdf(downlink, flowDescription) : PfcpIes.createPdr(downlink),
                PfcpIes.createFar(new PfcpFar(dl, PfcpIe.APPLY_FORW, sgwS5u), PfcpIe.INTERFACE_ACCESS),
                PfcpIes.createQer(new PfcpQer(qer, gate, mbr, gbr)));
    }

    /**
     * Session Modification IEs that remove the dedicated bearer's PDR/FAR pair (TS 29.244
     * §7.5.4.6 Remove PDR / §7.5.4.7 Remove FAR): the PDRs are removed before the FARs they
     * reference so the UP never holds a dangling FAR reference.
     */
    public static List<PfcpIe> removeDedicated(int ebi) {
        return List.of(
                PfcpIes.removePdr(dedicatedUlId(ebi)),
                PfcpIes.removePdr(dedicatedDlId(ebi)),
                PfcpIes.removeFar(dedicatedUlId(ebi)),
                PfcpIes.removeFar(dedicatedDlId(ebi)),
                PfcpIes.removeQer(dedicatedQerId(ebi)));
    }

    /** {@link #removeDedicated(int)} for several dedicated bearers, in one Session Modification. */
    public static List<PfcpIe> removeDedicated(List<Integer> ebis) {
        List<PfcpIe> out = new java.util.ArrayList<>();
        for (int ebi : ebis) {
            out.addAll(removeDedicated(ebi));
        }
        return out;
    }
}
