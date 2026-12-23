package et.epc.sgwc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import et.epc.api.Fteid;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The SGW-C's S11 relay shapes read against TS 29.274 Table 7.2.3-1/-2 (Create Bearer Request),
 * Table 7.2.4-1/-2 (Create Bearer Response), Table 7.2.9.2-1 (Delete Bearer Request) and
 * Table 7.2.10.2-1/-2 (Delete Bearer Response) — not against the PGW-C's encoder.
 */
class GtpcShapesBearerTest {

    private static Fteid fteid(int teid, String host, int type) throws Exception {
        return new Fteid(teid, InetAddress.getByName(host), type);
    }

    private static Gtpv2Message roundTrip(Gtpv2Message msg) {
        return Gtpv2Codec.decode(Gtpv2Codec.encode(msg));
    }

    private static List<Gtpv2Ie> firstBearer(Gtpv2Message msg) {
        return Gtpv2Ies.decodeGrouped(msg.first(Gtpv2Ie.BEARER_CONTEXT).value());
    }

    private static Fteid bearerFteid(List<Gtpv2Ie> bearer, int instance) {
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == instance) {
                GtpFteid f = Gtpv2Ies.decodeFteid(ie.value());
                return new Fteid(f.teid(), f.address(), f.interfaceType());
            }
        }
        return null;
    }

    @Test
    void s11CreateBearerRequestAddsS1uSgwFteidAtInstance0() throws Exception {
        byte[] qos = new byte[22];
        qos[0] = 0x60;
        qos[1] = 1; // QCI 1
        Fteid s1uSgw = fteid(0x5001, "192.0.2.40", 1);
        Fteid s5uPgw = fteid(0x9001, "192.0.2.61", 5);
        Gtpv2Message s11 = GtpcShapes.buildS11CreateBearerRequest(5, null, s1uSgw, s5uPgw, qos,
                0xA001, 7, (byte) 1);
        Gtpv2Message wire = roundTrip(s11);

        assertEquals(Gtpv2MessageType.CREATE_BEARER_REQUEST, wire.type());
        assertEquals(0xA001, wire.teid(), "header TEID = MME S11 TEID (§5.5.2)");
        assertEquals(5, GtpcShapes.topEbi(wire), "LBI = default bearer EBI 5 (Table 7.2.3-1)");

        List<Gtpv2Ie> bearer = firstBearer(wire);
        assertEquals(0, GtpcShapes.ebi(wire), "EBI set to 0 (Table 7.2.3-2)");
        Fteid s1u = bearerFteid(bearer, 0);
        assertNotNull(s1u, "S1-U SGW F-TEID (C on S11, instance 0)");
        assertEquals(0x5001, s1u.teid());
        assertEquals(1, s1u.interfaceType(), "interface type 1 = S1-U SGW (§8.22)");
        Fteid s5u = bearerFteid(bearer, 1);
        assertNotNull(s5u, "S5/8-U PGW F-TEID (instance 1)");
        assertEquals(0x9001, s5u.teid());
        // Charging Id is S5/S8-only (Table 7.2.3-2 :1080) — the S11 relay drops it.
        for (Gtpv2Ie ie : bearer) {
            if (ie.type() == Gtpv2Ie.CHARGING_ID) {
                throw new AssertionError("Charging Id must not be relayed on S11");
            }
        }
    }

    @Test
    void s5cCreateBearerResponseCarriesS5uSgwAtInstance2AndPgwAtInstance3() throws Exception {
        Fteid s5uSgw = fteid(0x8801, "192.0.2.40", 4);
        Fteid s5uPgw = fteid(0x9001, "192.0.2.61", 5);
        Gtpv2Message s5 = GtpcShapes.buildS5cCreateBearerResponse(6, GtpcShapes.CAUSE_ACCEPTED,
                s5uSgw, s5uPgw, 0x7777, 7, (byte) 1);
        Gtpv2Message wire = roundTrip(s5);

        assertEquals(Gtpv2MessageType.CREATE_BEARER_RESPONSE, wire.type());
        assertEquals(0x7777, wire.teid(), "header TEID = PGW S5-C TEID (§5.5.2)");
        List<Gtpv2Ie> bearer = firstBearer(wire);
        assertEquals(6, GtpcShapes.ebi(wire), "EBI the MME assigned (Table 7.2.4-2)");
        assertEquals(GtpcShapes.CAUSE_ACCEPTED, GtpcShapes.causeOf(bearer));
        Fteid s5uSgwWire = bearerFteid(bearer, 2);
        assertNotNull(s5uSgwWire, "S5/8-U SGW F-TEID (instance 2)");
        assertEquals(0x8801, s5uSgwWire.teid());
        assertEquals(4, s5uSgwWire.interfaceType(), "interface type 4 = S5/S8-U SGW");
        Fteid s5uPgwWire = bearerFteid(bearer, 3);
        assertNotNull(s5uPgwWire, "S5/8-U PGW F-TEID (instance 3)");
        assertEquals(0x9001, s5uPgwWire.teid());
    }

    @Test
    void bearerQosCarriesTheFiveOctetBitRateFieldsOfFigure815_1() {
        GtpcShapes.BearerQos qos = new GtpcShapes.BearerQos(0x60, 1,
                64_000, 128_000, 32_000, 64_000);

        byte[] v = qos.encode();

        assertEquals(GtpcShapes.BearerQos.VALUE_OCTETS, v.length);
        assertEquals(0x60, v[0] & 0xff, "octet 5 ARP");
        assertEquals(1, v[1], "octet 6 QCI");
        // Figure 8.15-1: octets 7-11 UL MBR, 12-16 DL MBR, 17-21 UL GBR, 22-26 DL GBR, in kbps.
        assertArrayEquals(new byte[] {0, 0, 0, 0, 64}, java.util.Arrays.copyOfRange(v, 2, 7));
        assertArrayEquals(new byte[] {0, 0, 0, 0, (byte) 128}, java.util.Arrays.copyOfRange(v, 7, 12));
        assertArrayEquals(new byte[] {0, 0, 0, 0, 32}, java.util.Arrays.copyOfRange(v, 12, 17));
        assertArrayEquals(new byte[] {0, 0, 0, 0, 64}, java.util.Arrays.copyOfRange(v, 17, 22));
        assertEquals(qos, GtpcShapes.BearerQos.decode(v));
    }

    @Test
    void bearerQosRoundsBitRatesUpwardsToKbps() {
        GtpcShapes.BearerQos qos = new GtpcShapes.BearerQos(0x60, 1, 64_500, 0, 0, 0);

        // TS 29.274 §8.15 :4630-4634: fractions are rounded upwards (64.5 kbps -> 65 kbps).
        assertEquals(65, GtpcShapes.BearerQos.decode(qos.encode()).mbrUlBps() / 1_000);
    }

    @Test
    void s11DeleteBearerRequestCarriesDedicatedEbisAtInstance1() throws Exception {
        Gtpv2Message s11 = GtpcShapes.buildS11DeleteBearerRequest(List.of(6, 7), 0xA001, 9, (byte) 1);
        Gtpv2Message wire = roundTrip(s11);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, wire.type());
        assertEquals(0xA001, wire.teid());
        assertEquals(List.of(6, 7), GtpcShapes.bearerEbis(wire), "EPS Bearer IDs at instance 1");
    }

    @Test
    void deleteBearerResponseBearerCausesParseAndRebuild() throws Exception {
        Gtpv2Message s11 = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0x9001, 9, (byte) 1,
                List.of(
                        Gtpv2Ies.causeAccepted(),
                        GtpcShapes.bearerContext(6, GtpcShapes.CAUSE_ACCEPTED, List.of()),
                        GtpcShapes.bearerContext(7, GtpcShapes.CAUSE_ACCEPTED, List.of())));
        List<GtpcShapes.BearerCause> causes = GtpcShapes.bearerCauses(roundTrip(s11));
        assertEquals(List.of(new GtpcShapes.BearerCause(6, 16), new GtpcShapes.BearerCause(7, 16)), causes);

        Gtpv2Message s5 = GtpcShapes.buildS5cDeleteBearerResponse(causes, GtpcShapes.CAUSE_ACCEPTED,
                0x7777, 10, (byte) 1);
        Gtpv2Message wire = roundTrip(s5);
        assertEquals(Gtpv2MessageType.DELETE_BEARER_RESPONSE, wire.type());
        assertEquals(0x7777, wire.teid());
        assertEquals(causes, GtpcShapes.bearerCauses(wire), "bearer contexts relayed verbatim");
    }

    /** Table 7.2.17.1-1: Bearer Contexts and forwarded IEs are copied, Sender F-TEID added (:2389). */
    @Test
    void s5cDeleteBearerCommandRelaysBearerContextsAndAddsTheSgwFteid() throws Exception {
        Fteid sgwS5c = fteid(0x6001, "192.0.2.30", 6);
        Gtpv2Message fromMme = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, 0xA001, 0x80_0009,
                (byte) 1, List.of(
                        new Gtpv2Ie(GtpcShapes.ULI, 0, new byte[] {0x12, 0x34}),
                        new Gtpv2Ie(GtpcShapes.ULI_TIMESTAMP, 0, new byte[] {1, 2, 3, 4}),
                        new Gtpv2Ie(GtpcShapes.UE_TIME_ZONE, 0, new byte[] {0x08}),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6}),
                                Gtpv2Ies.ranNasCause(1, 2, new byte[] {3})))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {7}))))));
        Gtpv2Message wire = roundTrip(GtpcShapes.buildS5cDeleteBearerCommand(fromMme, sgwS5c, 0x7777));

        assertEquals(Gtpv2MessageType.DELETE_BEARER_COMMAND, wire.type());
        assertEquals(0x7777, wire.teid(), "header TEID = PGW-C S5-C TEID (§5.5.2)");
        assertEquals(0x80_0009, wire.sequence(), "the Command keeps the MME's sequence");
        assertEquals(List.of(6, 7), GtpcShapes.bearerContextEbis(wire), "both Bearer Contexts relayed");
        assertNotNull(wire.first(GtpcShapes.ULI), "ULI forwarded (:2382)");
        assertNotNull(wire.first(GtpcShapes.ULI_TIMESTAMP), "ULI Timestamp forwarded (:2383)");
        assertNotNull(wire.first(GtpcShapes.UE_TIME_ZONE), "UE Time Zone forwarded (:2384-:2385)");
        Gtpv2Ie sender = null;
        for (Gtpv2Ie ie : wire.ies()) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == 0) {
                sender = ie;
            }
        }
        assertNotNull(sender, "Sender F-TEID for Control Plane (CO)");
        GtpFteid f = Gtpv2Ies.decodeFteid(sender.value());
        assertEquals(0x6001, f.teid());
        assertEquals(6, f.interfaceType(), "S5/S8 SGW GTP-C (§8.22)");
        List<Gtpv2Ie> first = Gtpv2Ies.decodeGrouped(wire.first(Gtpv2Ie.BEARER_CONTEXT).value());
        boolean ranNas = first.stream().anyMatch(ie -> ie.type() == Gtpv2Ie.RAN_NAS_CAUSE);
        assertTrue(ranNas, "the Bearer Context's RAN/NAS Release Cause is relayed (Table 7.2.17.1-2)");
    }

    /** Table 7.2.17.1-1 :2390-2391 + §8.132: Secondary RAT Usage is forwarded only with IRPGW=1. */
    @Test
    void s5cDeleteBearerCommandForwardsSecondaryRatUsageOnlyWithIrpgw() throws Exception {
        Fteid sgwS5c = fteid(0x6001, "192.0.2.30", 6);
        // Figure 8.132-1: octet 4 is Spare|Instance (the Gtpv2Ie's own instance field), the value
        // starts at octet 5: bit 1 = IRPGW, bit 2 = IRSGW, then the Secondary RAT Type.
        byte[] forPgw = new byte[] {0x01, 0};
        byte[] forSgwOnly = new byte[] {0x02, 0};
        Gtpv2Message fromMme = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_COMMAND, 0xA001,
                0x80_0009, (byte) 1, List.of(
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {6})))),
                        new Gtpv2Ie(GtpcShapes.SECONDARY_RAT_USAGE, 0, forPgw),
                        new Gtpv2Ie(GtpcShapes.SECONDARY_RAT_USAGE, 1, forSgwOnly)));
        Gtpv2Message wire = roundTrip(GtpcShapes.buildS5cDeleteBearerCommand(fromMme, sgwS5c, 0x7777));

        List<Integer> forwarded = wire.ies().stream()
                .filter(ie -> ie.type() == GtpcShapes.SECONDARY_RAT_USAGE)
                .map(Gtpv2Ie::instance).toList();
        assertEquals(List.of(0), forwarded, "IRPGW=1 forwarded, IRPGW=0 kept at the SGW");
    }

    /** Table 7.2.17.2-1/-2: Cause and failed Bearer Contexts are relayed to the MME. */
    @Test
    void s11DeleteBearerFailureIndicationRelaysCauseAndFailedBearers() throws Exception {
        Gtpv2Message fromPgw = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION,
                0, 0x80_0009, (byte) 1, List.of(
                        Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND),
                        GtpcShapes.bearerContext(6, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND, List.of()),
                        GtpcShapes.bearerContext(7, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND, List.of())));
        Gtpv2Message wire = roundTrip(GtpcShapes.buildS11DeleteBearerFailureIndication(fromPgw, 0xA001));
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, wire.type());
        assertEquals(0xA001, wire.teid(), "header TEID = MME S11 TEID (§5.5.2)");
        assertEquals(0x80_0009, wire.sequence());
        assertEquals(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND, GtpcShapes.cause(wire));
        assertEquals(List.of(new GtpcShapes.BearerCause(6, 64), new GtpcShapes.BearerCause(7, 64)),
                GtpcShapes.bearerCauses(wire));
    }

    /** Table 7.2.9.2-1 :1733: whole-PDN relay carries the LBI and the Cause, no dedicated EBI. */
    @Test
    void s11PdnDeleteBearerRequestCarriesTheLbiAndCause() throws Exception {
        Gtpv2Message wire = roundTrip(GtpcShapes.buildS11PdnDeleteBearerRequest(5, 18, 0xA001, 9, (byte) 1));
        assertEquals(Gtpv2MessageType.DELETE_BEARER_REQUEST, wire.type());
        assertEquals(5, GtpcShapes.topEbi(wire));
        assertTrue(GtpcShapes.bearerEbis(wire).isEmpty(), "no EPS Bearer IDs IE with the LBI");
        assertEquals(18, GtpcShapes.cause(wire), "Cause relayed when the PGW sent one (:1746)");
    }

    @Test
    void s5cPdnDeleteBearerResponseCarriesCauseLbiAndMmeBearerContexts() throws Exception {
        Gtpv2Message fromMme = new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0xA001, 9,
                (byte) 1, List.of(Gtpv2Ies.causeAccepted(),
                        GtpcShapes.bearerContext(6, GtpcShapes.CAUSE_ACCEPTED, List.of())));
        Gtpv2Message wire = roundTrip(GtpcShapes.buildS5cPdnDeleteBearerResponse(fromMme, 5,
                GtpcShapes.CAUSE_ACCEPTED, 0x7777, 10, (byte) 1));
        assertEquals(Gtpv2MessageType.DELETE_BEARER_RESPONSE, wire.type());
        assertEquals(0x7777, wire.teid());
        assertEquals(GtpcShapes.CAUSE_ACCEPTED, GtpcShapes.cause(wire));
        assertEquals(5, GtpcShapes.topEbi(wire), "LBI of the released PDN connection (:1918)");
        assertEquals(List.of(new GtpcShapes.BearerCause(6, 16)), GtpcShapes.bearerCauses(wire));
    }
}
