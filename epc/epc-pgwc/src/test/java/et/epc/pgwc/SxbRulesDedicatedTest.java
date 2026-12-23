package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The PGW-U dedicated-bearer PDR/FAR pair (TS 29.244 §7.5.4.17 Create PDR/FAR, encoded per §7.5.2.2
 * / §7.5.2.3): a Session Modification carries Create PDR / Create FAR / a bearer-scoped QER; removal
 * removes the PDRs, FARs and that QER (§7.5.4.6 / §7.5.4.7 / §7.5.4.9).
 */
class SxbRulesDedicatedTest {

    private static PfcpFteid fteid(int teid, String host, int type) throws Exception {
        return new PfcpFteid(teid, InetAddress.getByName(host), type);
    }

    @Test
    void createDedicatedBuildsUlAndDlPdrFarWithBearerScopedQer() throws Exception {
        int ebi = 6;
        PfcpFteid pgwS5u = fteid(0x9001, "192.0.2.61", 5);
        PfcpFteid sgwS5u = fteid(0x8801, "192.0.2.50", 4);
        List<PfcpIe> ies = SxbRules.createDedicated(ebi, pgwS5u, sgwS5u,
                InetAddress.getByName("10.64.0.10"));

        int createPdr = 0, createFar = 0;
        List<Integer> pdrIds = new ArrayList<>();
        List<Integer> farIds = new ArrayList<>();
        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_PDR) {
                createPdr++;
                PfcpPdr pdr = PfcpIes.parsePdr(ie);
                pdrIds.add((int) pdr.pdrId());
                assertTrue(pdr.qerIds().contains(SxbRules.dedicatedQerId(ebi)),
                        "dedicated PDR references its own QER");
                assertEquals(List.of(SxbRules.QER, SxbRules.dedicatedQerId(ebi)), pdr.qerIds(),
                        "a non-GBR bearer is also under APN-AMBR (QER 1) but never replaces its own QER");
                assertTrue(pdr.urrIds().contains(1), "dedicated PDR references URR 1");
            } else if (ie.type() == PfcpIe.CREATE_FAR) {
                createFar++;
                farIds.add(PfcpIes.parseFar(ie).farId());
            }
        }
        assertEquals(2, createPdr, "one Create PDR per direction");
        assertEquals(2, createFar, "one Create FAR per direction");
        assertTrue(ies.stream().anyMatch(ie -> ie.type() == PfcpIe.CREATE_QER
                && PfcpIes.parseQer(ie).qerId() == SxbRules.dedicatedQerId(ebi)));
        assertEquals(List.of(2 * ebi, 2 * ebi + 1), pdrIds, "UL id 2·EBI, DL id 2·EBI+1");
        assertEquals(List.of(2 * ebi, 2 * ebi + 1), farIds);
    }

    @Test
    void createDedicatedCarriesItsOwnQerRatesGateAndDownlinkSdf() throws Exception {
        int ebi = 6;
        PfcpFteid pgwS5u = fteid(0x9001, "192.0.2.61", 5);
        PfcpFteid sgwS5u = fteid(0x8801, "192.0.2.50", 4);
        String flow = "permit out 17 from 198.51.100.0/24 5004 to assigned 5000";
        List<PfcpIe> ies = SxbRules.createDedicated(ebi, pgwS5u, sgwS5u,
                InetAddress.getByName("10.64.0.10"),
                new com.microjainslee.ra.pfcp.PfcpBitrate(64, 128),
                new com.microjainslee.ra.pfcp.PfcpBitrate(32, 64), SxbRules.GATE_CLOSED, flow);

        com.microjainslee.ra.pfcp.PfcpQer qer = ies.stream()
                .filter(ie -> ie.type() == PfcpIe.CREATE_QER)
                .map(PfcpIes::parseQer).findFirst().orElseThrow();
        assertEquals(SxbRules.dedicatedQerId(ebi), qer.qerId());
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(64, 128), qer.mbr());
        assertEquals(new com.microjainslee.ra.pfcp.PfcpBitrate(32, 64), qer.gbr());
        assertEquals(SxbRules.GATE_CLOSED, qer.gateStatus(), "the rule's gate, not QER 1's");

        for (int pdrId : new int[] {2 * ebi, 2 * ebi + 1}) {
            PfcpIe pdr = ies.stream().filter(ie -> ie.type() == PfcpIe.CREATE_PDR)
                    .filter(ie -> PfcpIes.parsePdr(ie).pdrId() == (short) pdrId)
                    .findFirst().orElseThrow();
            PfcpIe pdi = PfcpIes.find(PfcpIes.children(pdr), PfcpIe.PDI);
            com.microjainslee.ra.pfcp.PfcpSdfFilter sdf =
                    PfcpIes.parseSdfFilter(PfcpIes.find(PfcpIes.children(pdi), PfcpIe.SDF_FILTER));
            assertEquals(flow,
                    new String(sdf.flowDescription(), java.nio.charset.StandardCharsets.US_ASCII),
                    "the PCC rule's Flow-Description becomes the PDI SDF filter of PDR " + pdrId
                            + " (§8.2.5, §5.2.1A.2A :1672-1674)");
        }
    }

    @Test
    void gbrDedicatedBearerIsNotUnderApnAmbr() throws Exception {
        int ebi = 6;
        PfcpFteid pgwS5u = fteid(0x9001, "192.0.2.61", 5);
        PfcpFteid sgwS5u = fteid(0x8801, "192.0.2.50", 4);
        List<PfcpIe> ies = SxbRules.createDedicated(ebi, pgwS5u, sgwS5u,
                InetAddress.getByName("10.64.0.10"),
                new com.microjainslee.ra.pfcp.PfcpBitrate(64, 128),
                new com.microjainslee.ra.pfcp.PfcpBitrate(32, 64), SxbRules.GATE_OPEN, null);

        for (PfcpIe ie : ies) {
            if (ie.type() == PfcpIe.CREATE_PDR) {
                assertEquals(List.of(SxbRules.dedicatedQerId(ebi)), PfcpIes.parsePdr(ie).qerIds(),
                        "a GBR bearer is outside the APN-AMBR scope (TS 23.401 :7138)");
            }
        }
    }

    @Test
    void removeDedicatedRemovesPdrsBeforeFars() throws Exception {
        List<PfcpIe> ies = SxbRules.removeDedicated(6);
        List<Integer> types = ies.stream().map(PfcpIe::type).toList();
        assertEquals(PfcpIe.REMOVE_PDR, types.get(0));
        assertEquals(PfcpIe.REMOVE_PDR, types.get(1));
        assertEquals(PfcpIe.REMOVE_FAR, types.get(2), "PDRs removed before the FARs they reference");
        assertEquals(PfcpIe.REMOVE_FAR, types.get(3));
        assertEquals(PfcpIe.REMOVE_QER, types.get(4));
        assertEquals(12, PfcpIes.parseRemovedId(ies.get(0)), "Remove PDR 2·EBI");
        assertEquals(13, PfcpIes.parseRemovedId(ies.get(1)), "Remove PDR 2·EBI+1");
    }

    @Test
    void removeDedicatedListFlattensSeveralBearers() {
        List<PfcpIe> ies = SxbRules.removeDedicated(List.of(6, 7));
        assertEquals(10, ies.size(), "5 IEs per bearer, including a distinct QER, two bearers");
    }
}
