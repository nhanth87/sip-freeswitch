package et.epc.sgwc;

import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import et.epc.api.Fteid;
import et.epc.api.QosProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * TS 29.274 message shapes shared by the SGW-C (S11 + S5-C client) and the PGW-C (S5-C server):
 * F-TEID interface types (§8.22), IE instances (Tables 7.2.1-x / 7.2.2-x) and the response
 * header TEID rule (§5.5.2: a response carries the requester's Sender F-TEID TEID).
 */
public final class GtpcShapes {

    /** §8.22 F-TEID interface types. */
    public static final int IF_S1U_ENB = 0, IF_S1U_SGW = 1, IF_S5U_SGW = 4, IF_S5U_PGW = 5,
            IF_S5C_SGW = 6, IF_S5C_PGW = 7, IF_S11_MME = 10, IF_S11_SGW = 11;

    /** EBI values 5-15 are EPS bearers; 0-4 are reserved (TS 29.274 §8.8, §7.7.8). */
    public static boolean validEbi(int ebi) {
        return ebi >= 5 && ebi <= 15;
    }

    /** §8.15 Bearer QoS, §8.21 ULI, §8.18 Serving Network, §8.17 RAT Type, §8.57 PDN Type … */
    public static final int MEI = 75, MSISDN = 76, AMBR = 72, BEARER_QOS = 80, RAT_TYPE = 82,
            SERVING_NETWORK = 83, ULI = 86, PDN_TYPE = 99, SELECTION_MODE = 128, ARP = 155;
    /** §8.19 EPS Bearer Level Traffic Flow Template (Bearer TFT), §8.35 Procedure Transaction Id. */
    public static final int BEARER_TFT = 84, PTI = 100;
    /** §8.44 UE Time Zone (type 114), §8.101 ULI Timestamp (type 170), §8.132 Secondary RAT Usage Data Report (type 201). */
    public static final int UE_TIME_ZONE = 114, ULI_TIMESTAMP = 170, SECONDARY_RAT_USAGE = 201;
    /** §12.3 Overload Control Information (Table 7.2.17.1-3: IE type 180). */
    public static final int OVERLOAD_CONTROL_INFORMATION = 180;

    /** IEs an SGW-C carries from the S11 Delete Bearer Command onto S5-C (Table 7.2.17.1-1 :2382-:2391). */
    public static final Set<Integer> DBC_S5_PASS_THROUGH = Set.of(ULI, UE_TIME_ZONE, ULI_TIMESTAMP,
            SECONDARY_RAT_USAGE, OVERLOAD_CONTROL_INFORMATION);

    /**
     * Figure 8.132-1 octet 5 bit 1 = IRPGW. §8.132: "If set to 1 the SGW shall forward it to PGW
     * and PGW shall store it. If set to zero SGW shall not forward it to PGW." Table 7.2.17.1-1
     * :2390-2391 repeats it for the Delete Bearer Command. Octet 4 is Spare|Instance and is not
     * part of {@link Gtpv2Ie#value()} (the IE carries its instance separately), so the value starts
     * at octet 5: {@code value[0]} holds IRPGW (bit 1), IRSGW (bit 2), SRUDN (bit 3).
     */
    public static boolean intendedForPgw(Gtpv2Ie secondaryRatUsage) {
        byte[] v = secondaryRatUsage.value();
        return v.length >= 1 && (v[0] & 0x01) != 0;
    }

    /** IEs an SGW-C carries from the S11 Create Session Request onto S5-C (Table 7.2.1-1). */
    public static final Set<Integer> S5_PASS_THROUGH =
            Set.of(MSISDN, MEI, ULI, SERVING_NETWORK, RAT_TYPE, SELECTION_MODE, PDN_TYPE, AMBR, Gtpv2Ie.PCO);

    /** §8.4 Cause values used here. */
    public static final int CAUSE_ACCEPTED = 16, CAUSE_CONTEXT_NOT_FOUND = 64,
            CAUSE_SERVICE_NOT_SUPPORTED = 68, CAUSE_MANDATORY_IE_INCORRECT = 69,
            CAUSE_MANDATORY_IE_MISSING = 70, CAUSE_SYSTEM_FAILURE = 72, CAUSE_NO_RESOURCES = 73,
            CAUSE_REMOTE_PEER_NOT_RESPONDING = 100, CAUSE_CONDITIONAL_IE_MISSING = 103,
            CAUSE_INVALID_REPLY_FROM_REMOTE_PEER = 107;
    /** §8.4 Table 8.4-1 :4274: Error Indication received from RNC/eNodeB/S4-SGSN/MME. */
    public static final int CAUSE_ERROR_INDICATION = 6;

    /** §8.4 Cause IE flags (octet 6): CS bit 1, BCE bit 2, PCE bit 3. */
    public static final int CAUSE_FLAG_BCE = 0x02, CAUSE_FLAG_PCE = 0x04;

    private GtpcShapes() {}

    public static Gtpv2Ie fteid(int instance, Fteid f) {
        return new Gtpv2Ie(Gtpv2Ie.FTEID, instance, Gtpv2Ies.encodeFteid(gtp(f)));
    }

    /** Bearer Context: EBI, optional Cause, then the given F-TEIDs (each with its instance). */
    public static Gtpv2Ie bearerContext(int ebi, Integer cause, List<Gtpv2Ie> inner) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi}));
        if (cause != null) {
            ies.add(Gtpv2Ies.cause(cause));
        }
        ies.addAll(inner);
        return new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(ies));
    }

    /** The F-TEID at {@code instance} at the top level, or null. */
    public static Fteid fteidAt(Gtpv2Message msg, int instance) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == instance) {
                return api(Gtpv2Ies.decodeFteid(ie.value()));
            }
        }
        return null;
    }

    /** First Bearer Context's IEs, or an empty list. */
    public static List<Gtpv2Ie> firstBearer(Gtpv2Message msg) {
        Gtpv2Ie bc = msg.first(Gtpv2Ie.BEARER_CONTEXT);
        return bc == null ? List.of() : Gtpv2Ies.decodeGrouped(bc.value());
    }

    /** The F-TEID inside a Bearer Context with that interface type (instances vary by message). */
    public static Fteid bearerFteid(List<Gtpv2Ie> bearer, int interfaceType) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.FTEID) {
                GtpFteid f = Gtpv2Ies.decodeFteid(ie.value());
                if (f.interfaceType() == interfaceType) {
                    return api(f);
                }
            }
        }
        return null;
    }

    public static byte[] bearerIe(List<Gtpv2Ie> bearer, int type) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == type) {
                return ie.value();
            }
        }
        return null;
    }

    /** Cause of a Bearer Context (Table 7.2.4-2 / 7.2.10.2-2), or -1 when absent. */
    public static int causeOf(List<Gtpv2Ie> bearer) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.CAUSE && ie.value().length > 0) {
                return ie.value()[0] & 0xff;
            }
        }
        return -1;
    }

    /** IMSI digits, or null when the IE is absent (Table 7.2.1-1: C on S4/S11). */
    public static String imsiDigits(Gtpv2Message msg) {
        Gtpv2Ie ie = msg.first(Gtpv2Ie.IMSI);
        return ie == null ? null : Gtpv2Ies.tbcdToDigits(ie.value());
    }

    /** APN name, or null when the IE is absent (Table 7.2.1-1: M): never a default APN. */
    public static String apn(Gtpv2Message msg) {
        Gtpv2Ie ie = msg.first(Gtpv2Ie.APN);
        return ie == null ? null : Gtpv2Ies.decodeApn(ie.value());
    }

    public static int cause(Gtpv2Message msg) {
        Gtpv2Ie c = msg.first(Gtpv2Ie.CAUSE);
        return c == null || c.value().length == 0 ? -1 : c.value()[0] & 0xff;
    }

    /**
     * EBI of the first Bearer Context (Table 7.2.1-2: M), else of a top-level EBI IE;
     * -1 when the message carries none. Never a default: the caller answers
     * "Mandatory IE missing" (TS 29.274 §7.7.6).
     */
    public static int ebi(Gtpv2Message msg) {
        byte[] ebi = bearerIe(firstBearer(msg), Gtpv2Ie.EBI);
        if (ebi == null) {
            Gtpv2Ie top = msg.first(Gtpv2Ie.EBI);
            ebi = top == null ? null : top.value();
        }
        return ebi == null || ebi.length == 0 ? -1 : ebi[0] & 0x0f;
    }

    /** Linked EPS Bearer ID (Table 7.2.9.1-1: EBI type 73 instance 0 at the top level), or -1. */
    public static int lbi(Gtpv2Message msg) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 0 && ie.value().length > 0) {
                return ie.value()[0] & 0x0f;
            }
        }
        return -1;
    }

    /**
     * Cause IE carrying the offending IE (TS 29.274 §8.4 Figure 8.4-1, n = 6): cause
     * value, flags, then the type, a zero length and the instance of that IE.
     */
    public static Gtpv2Ie causeWithOffendingIe(int cause, int ieType, int instance, int flags) {
        return new Gtpv2Ie(Gtpv2Ie.CAUSE, 0, new byte[] {
                (byte) cause, (byte) flags, (byte) ieType, 0, 0, (byte) instance});
    }

    public static GtpFteid gtp(Fteid f) {
        return new GtpFteid(f.teid(), f.address(), f.interfaceType());
    }

    public static Fteid api(GtpFteid g) {
        return new Fteid(g.teid(), g.address(), g.interfaceType());
    }

    /**
     * §8.15 Bearer QoS (22 octets) from an authorised QosProfile: PCI/PL/PVI, QCI, then
     * MBR/GBR (zero for the default bearer this node provisions). PCI bit = 1 means "may NOT
     * pre-empt" (the inverse of the capability flag, TS 29.274 §8.15).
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
     * Bearer QoS value (TS 29.274 §8.15, Figure 8.15-1 :4611-4636): the ARP octet, the QCI
     * and the four bit-rate fields, each five octets in kbps (1 kbps = 1000 bps, rounded
     * upwards from bits per second, :4630-4634). For a non-GBR bearer MBR and GBR are zero
     * (:4634-4636). The bit rates are carried through so the SGW-U can enqueue the bearer's
     * MBR/GBR in its QER (TS 29.244 §8.2.8 / §8.2.9).
     */
    public record BearerQos(int arpOctet, int qci, long mbrUlBps, long mbrDlBps,
                            long gbrUlBps, long gbrDlBps) {

        /** Value octets: ARP + QCI + 4 bit-rate fields of Figure 8.15-1. */
        public static final int VALUE_OCTETS = 22;

        public byte[] encode() {
            byte[] v = new byte[VALUE_OCTETS];
            v[0] = (byte) arpOctet;
            v[1] = (byte) qci;
            putRate(v, 2, mbrUlBps);
            putRate(v, 7, mbrDlBps);
            putRate(v, 12, gbrUlBps);
            putRate(v, 17, gbrDlBps);
            return v;
        }

        /**
         * The bit rates of a received Bearer QoS IE value; null-safe. Values shorter than
         * Figure 8.15-1's 22 octets are accepted: a trailing bit-rate field the sender omitted
         * reads as zero (no rate), the same as a non-GBR bearer.
         */
        public static BearerQos decode(byte[] value) {
            if (value == null) {
                return null;
            }
            if (value.length < 2) {
                throw new IllegalArgumentException(
                        "Bearer QoS lacks the ARP and QCI octets of Figure 8.15-1: " + value.length);
            }
            return new BearerQos(value[0] & 0xff, value[1] & 0xff,
                    rate(value, 2), rate(value, 7), rate(value, 12), rate(value, 17));
        }

        /** True when the bearer carries no GBR/MBR (non-GBR, §8.15 :4634-4636). */
        public boolean nonGbr() {
            return mbrUlBps == 0 && mbrDlBps == 0 && gbrUlBps == 0 && gbrDlBps == 0;
        }

        /** One five-octet bit-rate field as kbps, or 0 when all five octets are zero. */
        private static void putRate(byte[] v, int offset, long bps) {
            long kbps = bps / 1_000L + (bps % 1_000L == 0 ? 0 : 1);
            if (kbps > 0xff_ffff_ffffL) {
                throw new IllegalArgumentException("bit rate exceeds the five-octet field: " + bps);
            }
            for (int i = 0; i < 5; i++) {
                v[offset + i] = (byte) (kbps >>> (8 * (4 - i)));
            }
        }

        private static long rate(byte[] v, int offset) {
            if (v.length < offset + 5) {
                return 0;
            }
            long kbps = 0;
            for (int i = 0; i < 5; i++) {
                kbps = (kbps << 8) | (v[offset + i] & 0xffL);
            }
            return kbps * 1_000L;
        }
    }

    /**
     * Linked EPS Bearer ID of a Create Bearer Request / Delete Bearer Request / Delete Bearer
     * Response: a top-level EBI IE (type 73) at instance 0 (Tables 7.2.3-1 :1040, 7.2.9.2-1 :1733,
     * 7.2.10.2-1 :1918), or -1 when absent.
     */
    public static int topEbi(Gtpv2Message msg) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 0 && ie.value().length > 0) {
                return ie.value()[0] & 0x0f;
            }
        }
        return -1;
    }

    /**
     * Dedicated EPS Bearer IDs of a Delete Bearer Request: top-level EBI IEs at instance 1
     * (Table 7.2.9.2-1 :1735). Ascending, de-duplicated.
     */
    public static List<Integer> bearerEbis(Gtpv2Message msg) {
        List<Integer> out = new ArrayList<>();
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 1 && ie.value().length > 0) {
                out.add(ie.value()[0] & 0x0f);
            }
        }
        out.sort(Integer::compareTo);
        return out;
    }

    /**
     * Create Bearer Request relayed on S11 (Table 7.2.3-1/-2): the SGW-C copies the PGW-C's LBI and
     * bearer-context body, replacing the S5/S8-only shape with the S11 shape — EBI 0, the TFT, the
     * S1-U SGW F-TEID (instance 0) and the S5/8-U PGW F-TEID (instance 1), Bearer QoS. The Charging
     * Id (S5/S8 only, Table 7.2.3-2 :1080) is dropped. {@code tft} is {@code null} when the PGW-C
     * sent none (see REPORT: TFT is M but its coding is TS 24.008 §10.5.6.12, not in the spec set).
     */
    public static Gtpv2Message buildS11CreateBearerRequest(int lbi, byte[] tft, Fteid s1uSgw,
                                                           Fteid s5uPgw, byte[] bearerQos,
                                                           int headerTeid, int sequence, byte recovery) {
        List<Gtpv2Ie> bc = new ArrayList<>();
        if (tft != null) {
            bc.add(new Gtpv2Ie(BEARER_TFT, 0, tft));
        }
        bc.add(fteid(0, s1uSgw));                 // S1-U SGW F-TEID, instance 0
        bc.add(fteid(1, s5uPgw));                 // S5/8-U PGW F-TEID, instance 1
        bc.add(new Gtpv2Ie(BEARER_QOS, 0, bearerQos));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_REQUEST, headerTeid, sequence, recovery,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) lbi}),
                        bearerContext(0, null, bc)));
    }

    /**
     * Create Bearer Response relayed on S5/S8 (Table 7.2.4-1/-2): Cause, then the Bearer Context the
     * SGW-C answers to the PGW-C — EBI (from the MME), Cause, the S5/8-U SGW F-TEID (instance 2) and
     * the S5/8-U PGW F-TEID (instance 3, echoed from the request).
     */
    public static Gtpv2Message buildS5cCreateBearerResponse(int ebi, int cause, Fteid s5uSgw,
                                                            Fteid s5uPgw, int headerTeid,
                                                            int sequence, byte recovery) {
        return new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, headerTeid, sequence, recovery,
                List.of(Gtpv2Ies.cause(cause),
                        bearerContext(ebi, cause, List.of(fteid(2, s5uSgw), fteid(3, s5uPgw)))));
    }

    /**
     * Delete Bearer Request relayed on S11 (Table 7.2.9.2-1 :1735): the dedicated-bearer EPS Bearer
     * IDs at instance 1. Header TEID = the MME's S11 TEID (§5.5.2).
     */
    public static Gtpv2Message buildS11DeleteBearerRequest(List<Integer> ebis, int headerTeid,
                                                           int sequence, byte recovery) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        for (int ebi : ebis) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 1, new byte[] {(byte) ebi}));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST, headerTeid, sequence, recovery, ies);
    }

    /** One dedicated bearer's {EBI, Cause} from a Delete Bearer Response bearer context. */
    public record BearerCause(int ebi, int cause) {}

    /**
     * The {EBI, Cause} pairs of every Bearer Context of a Delete Bearer Response (Table 7.2.10.2-2
     * :1960-1961), in order.
     */
    public static List<BearerCause> bearerCauses(Gtpv2Message msg) {
        List<BearerCause> out = new ArrayList<>();
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() != Gtpv2Ie.BEARER_CONTEXT) {
                continue;
            }
            List<Gtpv2Ie> inner = Gtpv2Ies.decodeGrouped(ie.value());
            int ebi = -1;
            int cause = -1;
            for (Gtpv2Ie child : inner) {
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

    /**
     * Delete Bearer Response relayed on S5/S8 (Table 7.2.10.2-1/-2): Cause, then one Bearer Context
     * per deleted dedicated bearer carrying {EBI, Cause}.
     */
    public static Gtpv2Message buildS5cDeleteBearerResponse(List<BearerCause> causes, int topCause,
                                                            int headerTeid, int sequence, byte recovery) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(Gtpv2Ies.cause(topCause));
        for (BearerCause bc : causes) {
            ies.add(bearerContext(bc.ebi(), bc.cause(), List.of()));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, headerTeid, sequence, recovery, ies);
    }

    /**
     * Delete Bearer Response for a whole PDN connection (Table 7.2.10.2-1 :1917-:1920): Cause, the
     * LBI of the released PDN connection, then the Bearer Contexts the MME answered.
     */
    public static Gtpv2Message buildS5cPdnDeleteBearerResponse(Gtpv2Message fromMme, int lbi,
                                                               int topCause, int headerTeid,
                                                               int sequence, byte recovery) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(Gtpv2Ies.cause(topCause));
        ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) lbi}));
        for (Gtpv2Ie ie : fromMme.ies()) {
            if (ie.type() == Gtpv2Ie.BEARER_CONTEXT) {
                ies.add(ie);
            }
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, headerTeid, sequence, recovery, ies);
    }

    /**
     * Delete Bearer Command relayed on S5/S8 (Table 7.2.17.1-1): the MME's Bearer Contexts (with the
     * RAN/NAS Cause they carry, Table 7.2.17.1-2) and the IEs the SGW shall forward are copied, and
     * the Sender F-TEID for Control Plane (instance 0) is set to the last value sent to the PGW
     * (:2389). Header TEID = the PGW-C's S5-C TEID (§5.5.2). The Secondary RAT Usage Data Report is
     * forwarded only with its IRPGW flag set (:2390-2391, §8.132).
     */
    public static Gtpv2Message buildS5cDeleteBearerCommand(Gtpv2Message fromMme, Fteid sgwS5c,
                                                           int headerTeid) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        for (Gtpv2Ie ie : fromMme.ies()) {
            if (ie.type() == Gtpv2Ie.BEARER_CONTEXT
                    || (DBC_S5_PASS_THROUGH.contains(ie.type())
                            && (ie.type() != SECONDARY_RAT_USAGE || intendedForPgw(ie)))) {
                ies.add(ie);
            }
        }
        ies.add(fteid(0, sgwS5c));
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, headerTeid,
                fromMme.sequence(), fromMme.recovery(), ies);
    }

    /**
     * Delete Bearer Failure Indication relayed on S11 (Table 7.2.17.2-1/-2): Cause and every failed
     * Bearer Context are copied; header TEID = the MME's S11 TEID, or 0 when the context is unknown
     * (§5.5.2).
     */
    public static Gtpv2Message buildS11DeleteBearerFailureIndication(Gtpv2Message fromPgw,
                                                                     int headerTeid) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        for (Gtpv2Ie ie : fromPgw.ies()) {
            if (ie.type() == Gtpv2Ie.CAUSE || ie.type() == Gtpv2Ie.BEARER_CONTEXT) {
                ies.add(ie);
            }
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, headerTeid,
                fromPgw.sequence(), fromPgw.recovery(), ies);
    }

    /**
     * Delete Bearer Failure Indication built by the SGW itself when it cannot route the Command
     * (Table 7.2.17.2-1/-2): Cause, then one Bearer Context per failed bearer with {EBI, Cause}.
     */
    public static Gtpv2Message buildS11DeleteBearerFailureIndication(int cause, List<BearerCause> failed,
                                                                     int headerTeid, int sequence,
                                                                     byte recovery) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(Gtpv2Ies.cause(cause));
        for (BearerCause bc : failed) {
            ies.add(bearerContext(bc.ebi(), bc.cause(), List.of()));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, headerTeid,
                sequence, recovery, ies);
    }

    /**
     * Whole-PDN Delete Bearer Request relayed on S11 (Table 7.2.9.2-1 :1733): the LBI at instance 0
     * and the Cause when the PGW sent one (:1746). Header TEID = the MME's S11 TEID (§5.5.2).
     */
    public static Gtpv2Message buildS11PdnDeleteBearerRequest(int lbi, Integer cause, int headerTeid,
                                                              int sequence, byte recovery) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) lbi}));
        if (cause != null) {
            ies.add(Gtpv2Ies.cause(cause));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_REQUEST, headerTeid, sequence,
                recovery, ies);
    }

    /**
     * EPS Bearer IDs of every Bearer Context IE (Table 7.2.17.1-2: EPS Bearer ID M), in message
     * order; the SGW forwards the Bearer Contexts themselves unchanged.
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
}
