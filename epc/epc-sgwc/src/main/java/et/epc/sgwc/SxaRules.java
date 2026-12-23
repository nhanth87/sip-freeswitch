package et.epc.sgwc;

import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpFar;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpQer;
import et.epc.api.Fteid;
import java.net.InetAddress;
import java.util.List;

/**
 * The Sxa rule set of one default bearer at the SGW-U (TS 29.244 §5.2, TS 23.214 §5.2.2):
 *
 * <pre>
 *  PDR 1 (ACCESS, F-TEID S1-U SGW, OHR GTP-U) → FAR 1 FORW  → CORE,   OHC S5-U PGW
 *  PDR 2 (CORE,   F-TEID S5-U SGW, OHR GTP-U) → FAR 2 BUFF|NOCP until Modify Bearer,
 *                                               then FORW → ACCESS, OHC S1-U eNB
 * </pre>
 *
 * Modify Bearer and Release Access Bearers only ever touch FAR 2 (Update FAR), so the
 * Session Modification carries no state that has to be read back first.
 */
public final class SxaRules {

    public static final int UPLINK = 1, DOWNLINK = 2, QER = 1;

    /**
     * Gate Status bitmask in ra-pfcp's {@code PfcpQer} convention (bit set = gate open): bit 1
     * = one direction, bit 0 = the other. The RA encoder maps open to the TS 29.244 §8.2.7
     * value 0 and closed to 1 per direction (Tables 8.2.7-1/2). Gating both directions
     * together is what a bearer-level QER needs (§5.4.3).
     */
    public static final int GATE_OPEN = 3, GATE_CLOSED = 0;

    private SxaRules() {}

    /** Session Establishment IEs (Create PDR / FAR / QER); Node ID and CP F-SEID come from pfcp-ra. */
    public static List<PfcpIe> establish(Fteid sgwS1u, Fteid sgwS5u, Fteid pgwS5u, Fteid enbS1u, InetAddress ue) {
        return establish(sgwS1u, sgwS5u, pgwS5u, enbS1u, ue, null, null, GATE_OPEN);
    }

    /**
     * Session Establishment IEs with the bearer's MBR/GBR in QER 1 (TS 29.244 §8.2.8 /
     * §8.2.9). The SGW applies the bearer-level QoS parameters (TS 23.401 §4.7.3 :7087);
     * a non-GBR bearer carries no rate IE ({@code null}).
     */
    public static List<PfcpIe> establish(Fteid sgwS1u, Fteid sgwS5u, Fteid pgwS5u, Fteid enbS1u,
                                         InetAddress ue, PfcpBitrate mbr, PfcpBitrate gbr, int gate) {
        PfcpFar dl = enbS1u == null
                ? new PfcpFar(DOWNLINK, PfcpIe.APPLY_BUFF | PfcpIe.APPLY_NOCP, null)
                : new PfcpFar(DOWNLINK, PfcpIe.APPLY_FORW, pf(enbS1u));
        return List.of(
                PfcpIes.createPdr(new PfcpPdr((short) UPLINK, 255, PfcpIe.INTERFACE_ACCESS, pf(sgwS1u), ue,
                        UPLINK, List.of(QER), List.of(), PfcpIes.OHR_GTPU_UDP_IPV4)),
                PfcpIes.createFar(new PfcpFar(UPLINK, PfcpIe.APPLY_FORW, pf(pgwS5u)), PfcpIe.INTERFACE_CORE),
                PfcpIes.createPdr(new PfcpPdr((short) DOWNLINK, 254, PfcpIe.INTERFACE_CORE, pf(sgwS5u), ue,
                        DOWNLINK, List.of(QER), List.of(), PfcpIes.OHR_GTPU_UDP_IPV4)),
                PfcpIes.createFar(dl, PfcpIe.INTERFACE_ACCESS),
                PfcpIes.createQer(new PfcpQer(QER, gate, mbr, gbr)));
    }

    /** Modify Bearer: Update FAR 2 → FORW, Outer Header Creation toward the eNB (§7.5.4.3). */
    public static List<PfcpIe> downlinkTo(Fteid enbS1u) {
        return List.of(PfcpIes.updateFar(DOWNLINK, PfcpIe.APPLY_FORW, pf(enbS1u), PfcpIe.INTERFACE_ACCESS));
    }

    /** Release Access Bearers: Update FAR 2 → BUFF | NOCP (the UP buffers and reports DL data). */
    public static List<PfcpIe> downlinkBuffered() {
        return List.of(PfcpIes.updateFar(DOWNLINK, PfcpIe.APPLY_BUFF | PfcpIe.APPLY_NOCP, null,
                PfcpIe.INTERFACE_ACCESS));
    }

    /**
     * Rule-id scheme shared with {@code SxbRules}: a dedicated bearer (EBI 5–15) owns the UL
     * PDR/FAR id {@code 2·EBI} and the DL PDR/FAR id {@code 2·EBI + 1}, never colliding with the
     * default bearer's ids 1/2.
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
     * Session Modification IEs that create the dedicated bearer's PDR/FAR pair at the SGW-U
     * (TS 29.244 §7.5.4.17, Create PDR/FAR encoded as in §7.5.2.2 / §7.5.2.3): an uplink PDR on
     * the dedicated S1-U SGW F-TEID (ACCESS → CORE toward the S5-U PGW dedicated F-TEID) and a
     * downlink PDR on the dedicated S5-U SGW F-TEID (CORE → ACCESS toward the S1-U eNodeB
     * dedicated F-TEID). The downlink FAR starts buffered until the eNB F-TEID is known; the
     * caller passes the eNB F-TEID when the MME's Create Bearer Response already carries it.
     */
    public static List<PfcpIe> createDedicated(int ebi, Fteid s1uSgw, Fteid s5uSgw, Fteid s5uPgw, Fteid enbS1u) {
        return createDedicated(ebi, s1uSgw, s5uSgw, s5uPgw, enbS1u, null, null, GATE_OPEN);
    }

    /**
     * The dedicated bearer's PDR/FAR pair with its own QER carrying the bearer QoS (TS 29.244
     * §8.2.8 MBR / §8.2.9 GBR) so a GBR bearer's rate is enforced on its own traffic and never
     * inherits the default bearer's QER (TS 23.401 §4.7.3 :7087).
     */
    public static List<PfcpIe> createDedicated(int ebi, Fteid s1uSgw, Fteid s5uSgw, Fteid s5uPgw,
                                               Fteid enbS1u, PfcpBitrate mbr, PfcpBitrate gbr,
                                               int gate) {
        int ul = dedicatedUlId(ebi);
        int dl = dedicatedDlId(ebi);
        int qer = dedicatedQerId(ebi);
        PfcpFar dlFar = enbS1u == null
                ? new PfcpFar(dl, PfcpIe.APPLY_BUFF | PfcpIe.APPLY_NOCP, null)
                : new PfcpFar(dl, PfcpIe.APPLY_FORW, pf(enbS1u));
        return List.of(
                PfcpIes.createPdr(new PfcpPdr((short) ul, 255, PfcpIe.INTERFACE_ACCESS, pf(s1uSgw), null,
                        ul, List.of(qer), List.of(), PfcpIes.OHR_GTPU_UDP_IPV4)),
                PfcpIes.createFar(new PfcpFar(ul, PfcpIe.APPLY_FORW, pf(s5uPgw)), PfcpIe.INTERFACE_CORE),
                PfcpIes.createPdr(new PfcpPdr((short) dl, 254, PfcpIe.INTERFACE_CORE, pf(s5uSgw), null,
                        dl, List.of(qer), List.of(), PfcpIes.OHR_GTPU_UDP_IPV4)),
                PfcpIes.createFar(dlFar, PfcpIe.INTERFACE_ACCESS),
                PfcpIes.createQer(new PfcpQer(qer, gate, mbr, gbr)));
    }

    /**
     * Session Modification IEs that remove the dedicated bearer's PDR/FAR pair (TS 29.244
     * §7.5.4.6 Remove PDR / §7.5.4.7 Remove FAR), PDRs before the FARs they reference.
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

    static PfcpFteid pf(Fteid f) {
        return new PfcpFteid(f.teid(), f.address(), f.interfaceType());
    }

    /**
     * Bearer QoS MBR as a PFCP MBR (TS 29.244 §8.2.8), or null when the bearer carries none
     * (non-GBR, TS 29.274 §8.15 :4634-4636). kbps, rounded upwards (§8.2.8 :13581-13586).
     */
    public static PfcpBitrate mbr(GtpcShapes.BearerQos qos) {
        return bitrate(qos == null ? 0 : qos.mbrUlBps(), qos == null ? 0 : qos.mbrDlBps());
    }

    /** Bearer QoS GBR as a PFCP GBR (TS 29.244 §8.2.9), or null when absent. */
    public static PfcpBitrate gbr(GtpcShapes.BearerQos qos) {
        return bitrate(qos == null ? 0 : qos.gbrUlBps(), qos == null ? 0 : qos.gbrDlBps());
    }

    private static PfcpBitrate bitrate(long ulBps, long dlBps) {
        if (ulBps == 0 && dlBps == 0) {
            return null;
        }
        return new PfcpBitrate(kbpsCeiling(ulBps), kbpsCeiling(dlBps));
    }

    private static long kbpsCeiling(long bps) {
        return bps / 1_000L + (bps % 1_000L == 0 ? 0 : 1);
    }
}
