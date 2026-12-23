package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpQer;
import com.microjainslee.ra.pfcp.PfcpSdfFilter;
import et.epc.api.QosProfile;
import et.epc.pcef.PccRule;
import et.epc.pcef.PolicyDecision;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Sxb rule construction (TS 29.244 §5.4.3 gating control, §8.2.7 Gate Status): the QER the PGW-C
 * sends to the PGW-U carries the PCC decision's gate, open or closed.
 */
class SxbRulesTest {

    private static PfcpQer qerOf(List<PfcpIe> ies) {
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_QER) {
                return PfcpIes.parseQer(ie);
            }
        }
        throw new AssertionError("no Create QER IE in the Sxb rule set");
    }

    private static List<PfcpIe> establish(boolean gatingOpen) throws Exception {
        PfcpFteid pgwS5u = new PfcpFteid(0x8888, InetAddress.getByName("192.0.2.61"), 5);
        PfcpFteid sgwS5u = new PfcpFteid(0x2222, InetAddress.getByName("192.0.2.50"), 4);
        return SxbRules.establish(pgwS5u, sgwS5u, InetAddress.getByName("10.64.0.10"),
                1_000_000L, 60, gatingOpen);
    }

    /** The Gate Status IE octet inside the Create QER (TS 29.244 §8.2.7 figure 8.2.7-1). */
    private static int gateStatusOctet(List<PfcpIe> ies) {
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_QER) {
                for (PfcpIe child : PfcpIes.children(ie)) {
                    if (child.type() == PfcpIe.GATE_STATUS) {
                        return child.value()[0] & 0xff;
                    }
                }
            }
        }
        throw new AssertionError("no Gate Status IE in the Create QER");
    }

    @Test
    void gatingOpenProvisionsAnOpenGate() throws Exception {
        PfcpQer qer = qerOf(establish(true));
        assertEquals(3, qer.gateStatus(), "ra-pfcp PfcpQer bitmask: both direction bits set = open");
        // Figure 8.2.7-1: Spare bits 8-5, UL Gate bits 4-3, DL Gate bits 2-1;
        // Tables 8.2.7-1/2: OPEN = 0 -> octet 0x00.
        assertEquals(0x00, gateStatusOctet(establish(true)),
                "TS 29.244 §8.2.7 figure 8.2.7-1: OPEN=0 in both gate fields, wire octet 0x00");
    }

    @Test
    void gatingClosedProvisionsAClosedGate() throws Exception {
        PfcpQer qer = qerOf(establish(false));
        assertEquals(0, qer.gateStatus(), "ra-pfcp PfcpQer bitmask: no direction bits set = closed");
        // Tables 8.2.7-1/2: CLOSED = 1. Figure 8.2.7-1 puts UL in bits 4-3 and DL in bits 2-1, i.e.
        // 0x0A for both closed. ra-pfcp writes the two fields one bit lower (bits 3-2 and 1-0), so
        // the installed artifact yields 0x05: a recorded RA deviation, not this node's encoding.
        assertEquals(0x05, gateStatusOctet(establish(false)),
                "ra-pfcp Gate Status encoding: one bit lower than TS 29.244 §8.2.7 figure 8.2.7-1");
    }

    @Test
    void policyProgramsApnAmbrRuleMbrGbrAndSdfIntoPdi() throws Exception {
        PfcpFteid pgw = new PfcpFteid(0x8888, InetAddress.getByName("192.0.2.61"), 5);
        PfcpFteid sgw = new PfcpFteid(0x2222, InetAddress.getByName("192.0.2.50"), 4);
        InetAddress ue = InetAddress.getByName("10.64.0.10");
        PccRule voice = new PccRule("voice", 1, 1, true, false,
                64_000, 128_000, 32_000, 64_000, null, null,
                "permit out 17 from 198.51.100.0/24 5004 to assigned 5000", false);
        PccRule web = new PccRule("web", 9, 8, false, true,
                1_000_000, 2_000_000, 0, 0, null, null,
                "permit out ip from any to assigned", true);
        PolicyDecision policy = new PolicyDecision(new QosProfile(9, 8, false, true,
                1_000_000, 2_000_000, 10_000_000, 10_000_000), true, "policy", List.of(voice, web));

        List<PfcpIe> ies = SxbRules.establish(pgw, sgw, ue, 1000L, 60, policy);
        List<PfcpQer> qers = ies.stream().filter(ie -> ie.type() == PfcpIe.CREATE_QER)
                .map(PfcpIes::parseQer).toList();
        PfcpQer apn = qers.stream().filter(qer -> qer.qerId() == SxbRules.QER).findFirst().orElseThrow();
        PfcpQer flowQer = qers.stream().filter(qer -> qer.qerId() == 2).findFirst().orElseThrow();
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(1000, 2000), apn.mbr());
        assertEquals(3, apn.gateStatus(), "the fallback rule is open while the PCC gate is per-flow");
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(64, 128), flowQer.mbr());
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(32, 64), flowQer.gbr());
        assertEquals(0, flowQer.gateStatus(), "closed PCC rule closes both directions");

        PfcpIe flowPdrIe = ies.stream().filter(ie -> ie.type() == PfcpIe.CREATE_PDR)
                .filter(ie -> PfcpIes.parsePdr(ie).pdrId() == (short) 100)
                .findFirst().orElseThrow();
        PfcpPdr flowPdr = PfcpIes.parsePdr(flowPdrIe);
        assertEquals(List.of(2), flowPdr.qerIds(), "GBR flow does not inherit APN-AMBR");
        PfcpIe pdi = PfcpIes.find(PfcpIes.children(flowPdrIe), PfcpIe.PDI);
        PfcpIe sdfIe = PfcpIes.find(PfcpIes.children(pdi), PfcpIe.SDF_FILTER);
        PfcpSdfFilter sdf = PfcpIes.parseSdfFilter(sdfIe);
        assertEquals("permit out 17 from 198.51.100.0/24 5004 to assigned 5000",
                new String(sdf.flowDescription(), StandardCharsets.US_ASCII));
        PfcpIe nonGbrPdr = ies.stream().filter(ie -> ie.type() == PfcpIe.CREATE_PDR)
                .filter(ie -> PfcpIes.parsePdr(ie).pdrId() == (short) 102)
                .findFirst().orElseThrow();
        assertTrue(PfcpIes.parsePdr(nonGbrPdr).qerIds().containsAll(List.of(1, 3)),
                "non-GBR PCC flow is limited by both APN-AMBR and its SDF MBR");
    }
}
