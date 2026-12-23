package et.epc.sgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpQer;
import et.epc.api.Fteid;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The SGW-U QER carries the bearer-level QoS the SGW owns (TS 23.401 §4.7.3 :7087): the MBR
 * and GBR of the Bearer QoS (TS 29.274 §8.15) and the gate (TS 29.244 §8.2.7).
 */
class SxaRulesQerTest {

    private static Fteid fteid(int teid, String host, int type) throws Exception {
        return new Fteid(teid, InetAddress.getByName(host), type);
    }

    private static PfcpQer qerOf(List<PfcpIe> ies) {
        return ies.stream().filter(ie -> ie.type() == PfcpIe.CREATE_QER)
                .map(PfcpIes::parseQer).findFirst().orElseThrow();
    }

    @Test
    void defaultBearerQerCarriesMbrGbrAndGate() throws Exception {
        PfcpQer qer = qerOf(SxaRules.establish(
                fteid(0x5001, "192.0.2.40", 1), fteid(0x8801, "192.0.2.40", 4),
                fteid(0x9001, "192.0.2.61", 5), null, InetAddress.getByName("10.64.0.10"),
                new PfcpBitrate(64, 128), new PfcpBitrate(32, 64), SxaRules.GATE_CLOSED));

        assertEquals(SxaRules.QER, qer.qerId());
        assertEquals(new PfcpBitrate(64, 128), qer.mbr(), "TS 29.244 §8.2.8 MBR");
        assertEquals(new PfcpBitrate(32, 64), qer.gbr(), "TS 29.244 §8.2.9 GBR");
        assertEquals(SxaRules.GATE_CLOSED, qer.gateStatus(), "TS 29.244 §8.2.7 gate");
    }

    @Test
    void dedicatedBearerQerIsItsOwnAndCarriesItsRates() throws Exception {
        int ebi = 6;
        PfcpQer qer = qerOf(SxaRules.createDedicated(ebi,
                fteid(0x5001, "192.0.2.40", 1), fteid(0x8801, "192.0.2.40", 4),
                fteid(0x9001, "192.0.2.61", 5), fteid(0x4001, "192.0.2.50", 0),
                new PfcpBitrate(64, 128), new PfcpBitrate(32, 64), SxaRules.GATE_OPEN));

        assertEquals(SxaRules.dedicatedQerId(ebi), qer.qerId());
        assertEquals(new PfcpBitrate(64, 128), qer.mbr());
        assertEquals(new PfcpBitrate(32, 64), qer.gbr());
        assertEquals(SxaRules.GATE_OPEN, qer.gateStatus());
    }

    @Test
    void bearerQosBecomesPfcpRatesInKbpsRoundedUpwards() {
        GtpcShapes.BearerQos qos = new GtpcShapes.BearerQos(0x60, 1,
                64_000, 128_500, 32_000, 64_001);

        assertEquals(new PfcpBitrate(64, 129), SxaRules.mbr(qos),
                "TS 29.244 §8.2.8 :13581-13586 rounds fractions upwards");
        assertEquals(new PfcpBitrate(32, 65), SxaRules.gbr(qos));
    }

    @Test
    void nonGbrBearerCarriesNoRateIe() {
        GtpcShapes.BearerQos qos = new GtpcShapes.BearerQos(0x40, 9, 0, 0, 0, 0);

        assertNull(SxaRules.mbr(qos), "TS 29.274 §8.15 :4634-4636 zero for non-GBR bearers");
        assertNull(SxaRules.gbr(qos));
        assertNull(SxaRules.mbr(null));
    }
}
