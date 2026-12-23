package et.epc.sgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import et.epc.api.Fteid;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The SGW-U dedicated-bearer PDR/FAR pair (TS 29.244 §7.5.4.17 Create PDR/FAR): an uplink PDR on
 * the dedicated S1-U SGW F-TEID and a downlink PDR on the dedicated S5-U SGW F-TEID, matched on
 * their own GTP-U F-TEIDs (no SDF), referencing a QER unique to this bearer.
 */
class SxaRulesDedicatedTest {

    private static Fteid fteid(int teid, String host, int type) throws Exception {
        return new Fteid(teid, InetAddress.getByName(host), type);
    }

    @Test
    void createDedicatedMatchesOnTheDedicatedBearersOwnFteids() throws Exception {
        int ebi = 6;
        Fteid s1uSgw = fteid(0x5001, "192.0.2.40", 1);
        Fteid s5uSgw = fteid(0x8801, "192.0.2.40", 4);
        Fteid s5uPgw = fteid(0x9001, "192.0.2.61", 5);
        Fteid enbS1u = fteid(0x4001, "192.0.2.50", 0);
        List<PfcpIe> ies = SxaRules.createDedicated(ebi, s1uSgw, s5uSgw, s5uPgw, enbS1u);

        int createPdr = 0, createFar = 0;
        List<Integer> pdrIds = new ArrayList<>();
        List<Integer> farIds = new ArrayList<>();
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_PDR) {
                createPdr++;
                PfcpPdr pdr = PfcpIes.parsePdr(ie);
                pdrIds.add((int) pdr.pdrId());
                assertEquals(List.of(SxaRules.dedicatedQerId(ebi)), pdr.qerIds(),
                        "dedicated PDR does not share the default bearer's QER");
            } else if (ie.type() == PfcpIe.CREATE_FAR) {
                createFar++;
                farIds.add(PfcpIes.parseFar(ie).farId());
            }
        }
        assertEquals(2, createPdr);
        assertEquals(2, createFar);
        assertTrue(ies.stream().anyMatch(ie -> ie.type() == PfcpIe.CREATE_QER
                && PfcpIes.parseQer(ie).qerId() == SxaRules.dedicatedQerId(ebi)));
        assertEquals(List.of(2 * ebi, 2 * ebi + 1), pdrIds);
        assertEquals(List.of(2 * ebi, 2 * ebi + 1), farIds);
    }

    @Test
    void removeDedicatedRemovesPdrsBeforeFars() {
        List<PfcpIe> ies = SxaRules.removeDedicated(6);
        assertEquals(PfcpIe.REMOVE_PDR, ies.get(0).type());
        assertEquals(PfcpIe.REMOVE_PDR, ies.get(1).type());
        assertEquals(PfcpIe.REMOVE_FAR, ies.get(2).type());
        assertEquals(PfcpIe.REMOVE_FAR, ies.get(3).type());
        assertEquals(PfcpIe.REMOVE_QER, ies.get(4).type());
        assertEquals(12, PfcpIes.parseRemovedId(ies.get(0)));
        assertEquals(13, PfcpIes.parseRemovedId(ies.get(1)));
    }
}
