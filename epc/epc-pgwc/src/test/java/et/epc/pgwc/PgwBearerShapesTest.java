package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import et.epc.api.Fteid;
import et.epc.api.QosProfile;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The PGW-C's S5/S8 dedicated-bearer message shapes read against TS 29.274 Table 7.2.3-1/-2
 * (Create Bearer Request) and Table 7.2.9.2-1 (Delete Bearer Request), not against the SGW-C's
 * encoder.
 */
class PgwBearerShapesTest {

    private static Fteid fteid(int teid, String host, int type) throws Exception {
        return new Fteid(teid, InetAddress.getByName(host), type);
    }

    private static Gtpv2Message roundTrip(Gtpv2Message msg) {
        return Gtpv2Codec.decode(Gtpv2Codec.encode(msg));
    }

    /** Bearer Context inner IEs of the first Bearer Context. */
    private static List<Gtpv2Ie> firstBearer(Gtpv2Message msg) {
        Gtpv2Ie bc = msg.first(Gtpv2Ie.BEARER_CONTEXT);
        return Gtpv2Ies.decodeGrouped(bc.value());
    }

    @Test
    void createBearerRequestCarriesLbiAndEbiZeroBearerContext() throws Exception {
        QosProfile qos = new QosProfile(1, 5, true, false, 100_000_000L, 100_000_000L,
                100_000_000L, 100_000_000L);
        Fteid s5uPgw = fteid(0x9001, "192.0.2.61", 5);
        Gtpv2Message req = PgwBearerShapes.buildCreateBearerRequest(5, null, s5uPgw,
                PgwBearerShapes.bearerQos(qos), 0x0102_0304L, 0x7777, 7, (byte) 1);
        Gtpv2Message wire = roundTrip(req);

        assertEquals(Gtpv2MessageType.CREATE_BEARER_REQUEST, wire.type());
        assertEquals(0x7777, wire.teid(), "header TEID = the SGW-C's S5-C TEID (§5.5.2)");

        // Table 7.2.3-1 :1040 — Linked EPS Bearer ID (top-level EBI instance 0) = default bearer EBI.
        Gtpv2Ie lbi = null;
        for (Gtpv2Ie ie : wire.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 0) {
                lbi = ie;
            }
        }
        assertNotNull(lbi, "Linked EPS Bearer ID (M)");
        assertEquals(5, lbi.value()[0] & 0x0f, "LBI = default bearer EBI 5");

        // Table 7.2.3-2 :1071 — the Bearer Context's EPS Bearer ID "shall be set to 0".
        List<Gtpv2Ie> bearer = firstBearer(wire);
        Gtpv2Ie ebi = null;
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.EBI) {
                ebi = ie;
            }
        }
        assertNotNull(ebi, "EPS Bearer ID (M) in the Bearer Context");
        assertEquals(0, ebi.value()[0] & 0x0f, "EBI set to 0 (the MME assigns it, TS 23.401 §5.4.1 step 4)");

        // Table 7.2.3-2 :1074 — S5/8-U PGW F-TEID at instance 1 (interface type 5).
        Fteid fteid = null;
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == 1) {
                GtpFteid f = Gtpv2Ies.decodeFteid(ie.value());
                fteid = new Fteid(f.teid(), f.address(), f.interfaceType());
            }
        }
        assertNotNull(fteid, "S5/8-U PGW F-TEID (C on S5/S8)");
        assertEquals(0x9001, fteid.teid());
        assertEquals(5, fteid.interfaceType(), "interface type 5 = S5/S8 PGW GTP-U (§8.22)");

        // Table 7.2.3-2 :1079 — Bearer Level QoS (M), QCI in octet 2 of the 22-octet IE (§8.15).
        Gtpv2Ie qosIe = null;
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == PgwBearerShapes.BEARER_QOS) {
                qosIe = ie;
            }
        }
        assertNotNull(qosIe, "Bearer Level QoS (M)");
        assertEquals(22, qosIe.value().length, "§8.15 Bearer QoS is 22 octets");
        assertEquals(1, qosIe.value()[1] & 0xff, "QCI 1 in octet 2");

        // Table 7.2.3-2 :1080 — Charging Id (C on S5/S8), 4 octets network byte order (§8.16).
        Gtpv2Ie chg = null;
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.CHARGING_ID) {
                chg = ie;
            }
        }
        assertNotNull(chg, "Charging Id (C on S5/S8)");
        assertArrayEquals(new byte[] {0x01, 0x02, 0x03, 0x04}, chg.value());

        // TFT is mandatory in Table 7.2.3-2 :1072 but its coding is TS 24.008 §10.5.6.12 (not in the
        // spec set); the builder omits it when the policy carries none — see REPORT.
        Gtpv2Ie tft = null;
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == PgwBearerShapes.BEARER_TFT) {
                tft = ie;
            }
        }
        assertNull(tft, "no TFT when the policy carries none (deviation from M, see REPORT)");
    }

    @Test
    void createBearerRequestCarriesTheTftWhenProvided() throws Exception {
        QosProfile qos = QosProfile.pilotDefault();
        Fteid s5uPgw = fteid(0x9002, "192.0.2.61", 5);
        byte[] tft = {0x11}; // opaque TFT value (coded per TS 24.008 §10.5.6.12 when available)
        Gtpv2Message req = PgwBearerShapes.buildCreateBearerRequest(5, tft, s5uPgw,
                PgwBearerShapes.bearerQos(qos), 1L, 0x7777, 8, (byte) 1);
        Gtpv2Message wire = roundTrip(req);
        Gtpv2Ie tftIe = null;
        for (Gtpv2Ie ie : firstBearer(wire)) {
            if (ie.type() == PgwBearerShapes.BEARER_TFT) {
                tftIe = ie;
            }
        }
        assertNotNull(tftIe, "Bearer TFT relayed verbatim when the policy carries one");
        assertArrayEquals(tft, tftIe.value());
    }

    @Test
    void deleteBearerRequestCarriesTheDedicatedEbisAtInstance1() throws Exception {
        // Table 7.2.9.2-1 :1735 — EPS Bearer IDs (instance 1) for dedicated bearers.
        Gtpv2Message req = PgwBearerShapes.buildDeleteBearerRequest(List.of(6, 7), 0x7777, 9, (byte) 1);
        Gtpv2Message wire = roundTrip(req);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, wire.type());
        assertEquals(0x7777, wire.teid());
        int count = 0;
        for (Gtpv2Ie ie : wire.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 1) {
                count++;
            }
        }
        assertEquals(2, count, "one EPS Bearer ID IE per dedicated bearer");
    }

    @Test
    void createBearerResponseBearerContextParsesEbiAndS5uSgw() throws Exception {
        // Table 7.2.4-2 — S5/8-U SGW F-TEID at instance 2, interface type 4.
        Fteid s5uSgw = fteid(0x8801, "192.0.2.50", 4);
        Gtpv2Message rsp = new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, 0x9001, 7, (byte) 1,
                List.of(
                        Gtpv2Ies.causeAccepted(),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                Gtpv2Ies.causeAccepted(),
                                new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(
                                        new GtpFteid(0x8801, InetAddress.getByName("192.0.2.50"), 4))))))));
        Gtpv2Message wire = roundTrip(rsp);
        List<Gtpv2Ie> bearer = PgwBearerShapes.firstBearer(wire);
        assertEquals(6, PgwBearerShapes.ebiOf(bearer), "EBI the MME assigned");
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, PgwBearerShapes.causeOf(bearer));
        assertEquals(0x8801, PgwBearerShapes.s5uSgw(bearer).teid(), "S5/8-U SGW F-TEID");
    }

    /** Table 7.2.17.1-1/-2: the Command names dedicated EBIs in its Bearer Contexts and carries the SGW S5-C F-TEID. */
    @Test
    void deleteBearerCommandParsesItsBearerContextsAndSenderFteid() throws Exception {
        InetAddress sgw = InetAddress.getByName("192.0.2.50");
        Gtpv2Message cmd = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, 0x4444, 0x80_0007,
                (byte) 1, List.of(
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0,
                                Gtpv2Ies.encodeFteid(new GtpFteid(0x7777, sgw, 6))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6})))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {7}))))));
        Gtpv2Message wire = roundTrip(cmd);
        assertEquals(List.of(6, 7), PgwBearerShapes.bearerContextEbis(wire),
                "one Bearer Context per dedicated bearer");
        Fteid sender = PgwBearerShapes.senderFteid(wire);
        assertNotNull(sender, "Sender F-TEID for Control Plane (CO)");
        assertEquals(0x7777, sender.teid());
        assertEquals(6, sender.interfaceType(), "S5/S8 SGW GTP-C (§8.22 type 6)");
    }

    /**
     * Table 7.2.17.2-1/-2 :2420-2421: the Failure Indication carries the Cause and the list of failed
     * bearers (EBI + Cause in each Bearer Context), with the Command's sequence (§7.6 :3641).
     */
    @Test
    void failureIndicationCarriesCauseAndFailedBearerContexts() {
        Gtpv2Message fi = PgwBearerShapes.buildDeleteBearerFailureIndication(0x7777, 0x80_0007,
                (byte) 1, PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND,
                List.of(new PgwBearerShapes.BearerCause(6, 64), new PgwBearerShapes.BearerCause(7, 64)));
        Gtpv2Message wire = roundTrip(fi);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, wire.type());
        assertEquals(0x7777, wire.teid());
        assertEquals(0x80_0007, wire.sequence(), "same sequence as the Command, MSB set");
        assertEquals(64, PgwBearerShapes.topCause(wire), "Cause (M): Context not found");
        assertEquals(List.of(new PgwBearerShapes.BearerCause(6, 64), new PgwBearerShapes.BearerCause(7, 64)),
                PgwBearerShapes.bearerCauses(wire), "Bearer Context (M): the failed bearers");
    }

    /** Table 7.2.9.2-1 :1733: LBI only for a whole PDN connection, never an EPS Bearer IDs IE. */
    @Test
    void pdnDisconnectRequestCarriesTheLbiOnly() {
        Gtpv2Message req = PgwBearerShapes.buildPdnDisconnectRequest(5, 0x7777, 11, (byte) 1);
        Gtpv2Message wire = roundTrip(req);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, wire.type());
        int lbi = -1;
        int dedicated = 0;
        for (Gtpv2Ie ie : wire.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 0) {
                lbi = ie.value()[0] & 0x0f;
            } else if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 1) {
                dedicated++;
            }
        }
        assertEquals(5, lbi, "Linked EPS Bearer ID = default bearer");
        assertEquals(0, dedicated, "no EPS Bearer IDs IE with the LBI");
        assertNull(wire.first(Gtpv2Ie.BEARER_CONTEXT), "no Bearer Context");
    }

    /** Table 7.2.9.2-1 :1735-:1736: deleted EBIs at instance 1, failed ones as Bearer Contexts with Cause. */
    @Test
    void partialDeleteBearerRequestCarriesFailedBearerContexts() {
        Gtpv2Message req = PgwBearerShapes.buildDeleteBearerRequest(List.of(6),
                List.of(new PgwBearerShapes.BearerCause(7, 64)), 0x7777, 0x80_0007, (byte) 1);
        Gtpv2Message wire = roundTrip(req);
        Gtpv2Ie ebi = null;
        for (Gtpv2Ie ie : wire.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 1) {
                ebi = ie;
            }
        }
        assertNotNull(ebi);
        assertEquals(6, ebi.value()[0] & 0x0f, "the bearer that was deleted");
        assertEquals(List.of(new PgwBearerShapes.BearerCause(7, 64)),
                PgwBearerShapes.bearerCauses(wire), "the failed bearer with its Cause");
    }
}
