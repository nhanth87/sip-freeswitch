package et.epc.pgwc;

import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import et.epc.api.Fteid;
import et.epc.api.QosProfile;
import et.epc.pcef.PccRule;
import java.util.ArrayList;
import java.util.List;

/**
 * The PGW-C side of the S5/S8 dedicated-bearer messages (TS 29.274 §7.2.3 Create Bearer Request,
 * §7.2.4 Create Bearer Response, §7.2.9.2 Delete Bearer Request, §7.2.10.2 Delete Bearer
 * Response). Lives in {@code epc-pgwc} (which must not depend on {@code epc-sgwc}), so it keeps its
 * own IE-type and interface-type constants; the SGW-C's relay shapes live in
 * {@code et.epc.sgwc.GtpcShapes}. Both ends are read against the same tables, not against each
 * other.
 */
public final class PgwBearerShapes {

    /** §8.15 Bearer QoS, §8.19 Bearer TFT (the RA names type 80 {@code UE_IP} — a misnomer). */
    public static final int BEARER_QOS = 80, BEARER_TFT = 84;
    /** §8.4 Cause "Request accepted". */
    public static final int CAUSE_ACCEPTED = Gtpv2Ies.CAUSE_REQUEST_ACCEPTED;
    /** §8.4 Table 8.4-1: "Context not found" (also the only message-specific Cause of 7.2.17.2). */
    public static final int CAUSE_CONTEXT_NOT_FOUND = 64;
    /** §8.4 Table 8.4-1: "Mandatory IE missing". */
    public static final int CAUSE_MANDATORY_IE_MISSING = 70;
    /** §8.22 interface type 5 = S5/S8 PGW GTP-U, 7 = S5/S8 PGW GTP-C. */
    public static final int IF_S5U_PGW = 5, IF_S5C_PGW = 7;

    private PgwBearerShapes() {}

    /**
     * §8.15 Bearer QoS (22 octets) from an authorised QosProfile: PCI/PL/PVI, QCI, then MBR/GBR
     * (zero for the default bearer). PCI bit = 1 means "may NOT pre-empt" (inverse of capability).
     */
    public static byte[] bearerQos(QosProfile q) {
        byte[] v = new byte[22];
        int pci = q.preemptionCapability() ? 0 : 1;
        int pvi = q.preemptionVulnerability() ? 0 : 1;
        v[0] = (byte) ((pci << 6) | ((q.arpPriority() & 0x0f) << 2) | pvi);
        v[1] = (byte) q.qci();
        return v;
    }

    /**
     * §8.15 Bearer QoS (Figure 8.15-1 :4611-4636) of a dedicated bearer: the ARP/QCI of the
     * authorised profile plus the PCC rule's MBR/GBR in the five-octet kbps fields (rounded
     * upwards, :4630-4634). A rule without rates leaves them zero (non-GBR, :4634-4636).
     */
    public static byte[] bearerQos(QosProfile q, PccRule rule) {
        byte[] v = bearerQos(q);
        if (rule != null) {
            putRate(v, 2, rule.mbrUlBps());
            putRate(v, 7, rule.mbrDlBps());
            putRate(v, 12, rule.gbrUlBps());
            putRate(v, 17, rule.gbrDlBps());
        }
        return v;
    }

    private static void putRate(byte[] v, int offset, long bps) {
        long kbps = bps / 1_000L + (bps % 1_000L == 0 ? 0 : 1);
        if (kbps > 0xff_ffff_ffffL) {
            throw new IllegalArgumentException("bit rate exceeds the five-octet field: " + bps);
        }
        for (int i = 0; i < 5; i++) {
            v[offset + i] = (byte) (kbps >>> (8 * (4 - i)));
        }
    }

    private static Gtpv2Ie fteid(int instance, Fteid f) {
        return new Gtpv2Ie(Gtpv2Ie.FTEID, instance,
                Gtpv2Ies.encodeFteid(new GtpFteid(f.teid(), f.address(), f.interfaceType())));
    }

    private static Gtpv2Ie bearerContext(int ebi, Integer cause, List<Gtpv2Ie> inner) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi}));
        if (cause != null) {
            ies.add(Gtpv2Ies.cause(cause));
        }
        ies.addAll(inner);
        return new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(ies));
    }

    /**
     * Create Bearer Request on S5/S8 (Table 7.2.3-1/-2): Linked EPS Bearer ID (the default bearer's
     * EBI, instance 0) and a Bearer Context to be created whose EPS Bearer ID is 0 (the MME assigns
     * the EBI, TS 23.401 §5.4.1 step 4), with the TFT (omitted here when the policy carried none —
     * see REPORT on the TFT M-presence), the S5/8-U PGW F-TEID (instance 1), the Bearer QoS and the
     * Charging Id (S5/S8 only). Header TEID = the SGW-C's S5-C TEID (§5.5.2).
     */
    public static Gtpv2Message buildCreateBearerRequest(int lbi, byte[] tft, Fteid s5uPgw,
                                                        byte[] bearerQos, long chargingId,
                                                        int headerTeid, int sequence, byte recovery) {
        List<Gtpv2Ie> bc = new ArrayList<>();
        if (tft != null) {
            bc.add(new Gtpv2Ie(BEARER_TFT, 0, tft));
        }
        bc.add(fteid(1, s5uPgw));
        bc.add(new Gtpv2Ie(BEARER_QOS, 0, bearerQos));
        bc.add(new Gtpv2Ie(Gtpv2Ie.CHARGING_ID, 0, chargingId(chargingId)));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_REQUEST, headerTeid, sequence, recovery,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) lbi}),
                        bearerContext(0, null, bc)));
    }

    /** §8.16 Charging Id: 4 octets, network byte order. */
    static byte[] chargingId(long id) {
        return new byte[] {(byte) (id >>> 24), (byte) (id >>> 16), (byte) (id >>> 8), (byte) id};
    }

    /**
     * The first Bearer Context of a Create Bearer Response (Table 7.2.4-2): its EBI and the
     * S5/8-U SGW F-TEID (interface type 4). The cause is read by the caller from the same context.
     */
    public static List<Gtpv2Ie> firstBearer(Gtpv2Message msg) {
        Gtpv2Ie bc = msg.first(Gtpv2Ie.BEARER_CONTEXT);
        return bc == null ? List.of() : Gtpv2Ies.decodeGrouped(bc.value());
    }

    /** EBI of the first Bearer Context of a Create/Delete Bearer Response, or -1. */
    public static int ebiOf(List<Gtpv2Ie> bearer) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.EBI && ie.value().length > 0) {
                return ie.value()[0] & 0x0f;
            }
        }
        return -1;
    }

    /** Cause of the first Bearer Context of a Create/Delete Bearer Response, or -1. */
    public static int causeOf(List<Gtpv2Ie> bearer) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.CAUSE && ie.value().length > 0) {
                return ie.value()[0] & 0xff;
            }
        }
        return -1;
    }

    /** The S5/8-U SGW F-TEID (interface type 4) of a Create Bearer Response bearer context, or null. */
    public static Fteid s5uSgw(List<Gtpv2Ie> bearer) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.FTEID) {
                GtpFteid f = Gtpv2Ies.decodeFteid(ie.value());
                if (f.interfaceType() == 4) {
                    return new Fteid(f.teid(), f.address(), f.interfaceType());
                }
            }
        }
        return null;
    }

    /**
     * Delete Bearer Request on S5/S8 (Table 7.2.9.2-1 :1735): the dedicated-bearer EPS Bearer IDs at
     * instance 1. Header TEID = the SGW-C's S5-C TEID (§5.5.2).
     */
    public static Gtpv2Message buildDeleteBearerRequest(List<Integer> ebis, int headerTeid,
                                                        int sequence, byte recovery) {
        return buildDeleteBearerRequest(ebis, List.of(), headerTeid, sequence, recovery);
    }

    /** One bearer's {EBI, Cause} in a Bearer Context (Tables 7.2.9.2-2, 7.2.10.2-2, 7.2.17.2-2). */
    public record BearerCause(int ebi, int cause) {}

    /**
     * Delete Bearer Request on S5/S8 (Table 7.2.9.2-1 :1735-:1736): the dedicated EPS Bearer IDs at
     * instance 1 and, when a Delete Bearer Command named bearers this node could not delete, one
     * Failed Bearer Context per such bearer (Bearer Context, Table 7.2.9.2-2: EPS Bearer ID and the
     * Cause of the unsuccessful handling). The sequence is the Command's, MSB set (§7.6 :3641).
     */
    public static Gtpv2Message buildDeleteBearerRequest(List<Integer> ebis, List<BearerCause> failed,
                                                        int headerTeid, int sequence, byte recovery) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        for (int ebi : ebis) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 1, new byte[] {(byte) ebi}));
        }
        for (BearerCause f : failed) {
            ies.add(bearerContext(f.ebi(), f.cause(), List.of()));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST, headerTeid, sequence, recovery, ies);
    }

    /**
     * Delete Bearer Request for a whole PDN connection (Table 7.2.9.2-1 :1733): the Linked EPS Bearer
     * ID of the default bearer at instance 0, and no EPS Bearer IDs IE. Sent by the PGW-C when it
     * deactivates the PDN connection (TS 23.401 §5.4.4.1 step 2).
     */
    public static Gtpv2Message buildPdnDisconnectRequest(int lbi, int headerTeid, int sequence,
                                                         byte recovery) {
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST, headerTeid, sequence, recovery,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) lbi})));
    }

    /**
     * Delete Bearer Failure Indication (Table 7.2.17.2-1/-2): Cause, then one Bearer Context per
     * failed bearer carrying EPS Bearer ID and Cause. Sent only when none of the bearers named in
     * the Delete Bearer Command could be deleted (§7.2.17.2 :2420); its sequence is the Command's
     * (§7.6 :3641) and it has no reply (§4.2.5 :309).
     */
    public static Gtpv2Message buildDeleteBearerFailureIndication(int headerTeid, int sequence,
                                                                  byte recovery, int cause,
                                                                  List<BearerCause> failed) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(Gtpv2Ies.cause(cause));
        for (BearerCause f : failed) {
            ies.add(bearerContext(f.ebi(), f.cause(), List.of()));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, headerTeid,
                sequence, recovery, ies);
    }

    /**
     * EPS Bearer IDs of every Bearer Context of a Delete Bearer Command (Table 7.2.17.1-2: EPS
     * Bearer ID M), in message order.
     */
    public static List<Integer> bearerContextEbis(Gtpv2Message msg) {
        List<Integer> out = new ArrayList<>();
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() != Gtpv2Ie.BEARER_CONTEXT) {
                continue;
            }
            for (Gtpv2Ie child : Gtpv2Ies.decodeGrouped(ie.value())) {
                if (child.type() == Gtpv2Ie.EBI && child.value().length > 0) {
                    out.add(child.value()[0] & 0x0f);
                    break;
                }
            }
        }
        return out;
    }

    /** Sender F-TEID for Control Plane at instance 0 (Table 7.2.17.1-1), or null. */
    public static Fteid senderFteid(Gtpv2Message msg) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == 0) {
                GtpFteid f = Gtpv2Ies.decodeFteid(ie.value());
                return new Fteid(f.teid(), f.address(), f.interfaceType());
            }
        }
        return null;
    }

    /** Linked EPS Bearer ID at instance 0 (Table 7.2.9.2-1 :1733), or -1 when absent. */
    public static int topEbiOf(Gtpv2Message msg) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 0 && ie.value().length > 0) {
                return ie.value()[0] & 0x0f;
            }
        }
        return -1;
    }

    /**
     * The {EBI, Cause} pairs of every Bearer Context of a Delete Bearer Response (Table 7.2.10.2-2)
     * or Failure Indication (Table 7.2.17.2-2), in order.
     */
    public static List<BearerCause> bearerCauses(Gtpv2Message msg) {
        List<BearerCause> out = new ArrayList<>();
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() != Gtpv2Ie.BEARER_CONTEXT) {
                continue;
            }
            int ebi = -1;
            int cause = -1;
            for (Gtpv2Ie child : Gtpv2Ies.decodeGrouped(ie.value())) {
                if (child.type() == Gtpv2Ie.EBI && child.value().length > 0) {
                    ebi = child.value()[0] & 0x0f;
                } else if (child.type() == Gtpv2Ie.CAUSE && child.value().length > 0) {
                    cause = child.value()[0] & 0xff;
                }
            }
            out.add(new BearerCause(ebi, cause));
        }
        return out;
    }

    /** Top-level Cause of a message (Table 8.4-1), or -1 when absent. */
    public static int topCause(Gtpv2Message msg) {
        Gtpv2Ie c = msg.first(Gtpv2Ie.CAUSE);
        return c == null || c.value().length == 0 ? -1 : c.value()[0] & 0xff;
    }
}
