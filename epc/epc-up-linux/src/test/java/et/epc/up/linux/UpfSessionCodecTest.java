package et.epc.up.linux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpFar;
import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpPdr;
import com.microjainslee.ra.pfcp.PfcpQer;
import com.microjainslee.ra.pfcp.PfcpSdfFilter;
import com.microjainslee.ra.pfcp.PfcpSessionState;
import com.microjainslee.ra.pfcp.PfcpUrr;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** PfcpSessionState → epc-upd PUT lines (TS 29.244 §7.5). */
class UpfSessionCodecTest {

    private static final InetAddress UE = address("10.64.0.2");

    private static InetAddress address(String ip) {
        try {
            return InetAddress.getByName(ip);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static PfcpSessionState fullState() {
        PfcpPdr access = new PfcpPdr((short) 1, 100, PfcpIe.INTERFACE_ACCESS,
                new PfcpFteid(0x1001, address("192.0.2.16"), 0), UE, 1,
                List.of(3), List.of(5));
        PfcpPdr core = new PfcpPdr((short) 2, 200, PfcpIe.INTERFACE_CORE,
                null, UE, 2, List.of(), List.of(5, 6));
        PfcpFar forward = new PfcpFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(0x2001, address("192.0.2.13"), 0));
        PfcpFar buffer = new PfcpFar(2, PfcpIe.APPLY_BUFF | PfcpIe.APPLY_NOCP, null);
        PfcpUrr urr5 = new PfcpUrr(5, PfcpIe.MM_VOLUME, PfcpIe.UT_PERIO, 1000L, 60, 60);
        List<PfcpIe> ies = new ArrayList<>();
        ies.add(PfcpIes.createPdr(access));
        ies.add(PfcpIes.createFar(forward));
        ies.add(PfcpIes.createPdr(core));
        ies.add(PfcpIes.createFar(buffer, PfcpIe.INTERFACE_ACCESS));
        ies.add(PfcpIes.createUrr(urr5));
        ies.add(PfcpIes.createQer(new PfcpQer(3, 3, null, null)));
        return PfcpSessionState.empty().apply(ies);
    }

    @Test
    void rulesCarryEveryPdrFarAndUrr() {
        List<String> rules = UpfSessionCodec.rules(9L, fullState());

        assertEquals(List.of(
                "PDR id=1 prec=100 src=access far=1 teid=4097 addr=192.0.2.16 ue=10.64.0.2 urr=5 qer=3",
                "PDR id=2 prec=200 src=core far=2 ue=10.64.0.2 urr=5,6",
                "FAR id=1 action=forw teid=8193 addr=192.0.2.13",
                "FAR id=2 action=buff",
                "URR id=5",
                "URR id=6",
                "QER id=3 gate_ul=open gate_dl=open"), rules);
    }

    @Test
    void pdrWithoutFarIsRejectedNotSilentlyDropped() {
        PfcpPdr orphan = new PfcpPdr((short) 7, 10, PfcpIe.INTERFACE_ACCESS, null, null, null,
                List.of(), List.of());
        PfcpSessionState state = PfcpSessionState.empty().apply(List.of(PfcpIes.createPdr(orphan)));

        assertThrows(IllegalArgumentException.class, () -> UpfSessionCodec.rules(1L, state));
    }

    @Test
    void cpFunctionSourceInterfaceIsRejected() {
        PfcpPdr cp = new PfcpPdr((short) 8, 10, PfcpIe.INTERFACE_CP_FUNCTION, null, null, 1,
                List.of(), List.of());
        List<PfcpIe> ies = List.of(PfcpIes.createPdr(cp),
                PfcpIes.createFar(new PfcpFar(1, PfcpIe.APPLY_DROP, null)));
        PfcpSessionState state = PfcpSessionState.empty().apply(ies);

        assertThrows(IllegalArgumentException.class, () -> UpfSessionCodec.rules(1L, state));
    }

    @Test
    void dropAndSgiForwardActions() {
        PfcpFar drop = new PfcpFar(3, PfcpIe.APPLY_DROP, null);
        PfcpFar sgi = new PfcpFar(4, PfcpIe.APPLY_FORW, null);
        PfcpPdr pdr = new PfcpPdr((short) 1, 1, PfcpIe.INTERFACE_CORE, null, UE, 3,
                List.of(), List.of());
        List<PfcpIe> ies = List.of(PfcpIes.createPdr(pdr),
                PfcpIes.createFar(drop), PfcpIes.createFar(sgi, PfcpIe.INTERFACE_CORE));

        List<String> rules = UpfSessionCodec.rules(1L, PfcpSessionState.empty().apply(ies));

        assertTrue(rules.contains("FAR id=3 action=drop"));
        assertTrue(rules.contains("FAR id=4 action=forw"));
    }

    @Test
    void nonIpv4TunnelPeerIsRejected() {
        PfcpFar far = new PfcpFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(7, address("2001:db8::1"), 0));
        PfcpPdr pdr = new PfcpPdr((short) 1, 1, PfcpIe.INTERFACE_ACCESS, null, null, 1,
                List.of(), List.of());
        List<PfcpIe> ies = List.of(PfcpIes.createPdr(pdr), PfcpIes.createFar(far));

        assertThrows(IllegalArgumentException.class,
                () -> UpfSessionCodec.rules(1L, PfcpSessionState.empty().apply(ies)));
    }

    @Test
    void urrDefinitionsComeFromCreateUrrIes() {
        PfcpUrr urr = new PfcpUrr(5, PfcpIe.MM_VOLUME, PfcpIe.UT_VOLTH, 1000L, 60);
        Map<Integer, PfcpUrr> defs = UpfSessionCodec.urrDefinitions(
                List.of(PfcpIes.createUrr(urr)));

        assertEquals(Map.of(5, urr), defs);
        assertEquals(Set.of(), UpfSessionCodec.urrIds(null));
        assertEquals(Set.of(5, 6), UpfSessionCodec.urrIds(fullState()));
        assertEquals(Set.of(3), UpfSessionCodec.qerIds(fullState()), "QER referenced by the access PDR");
    }

    @Test
    void updateUrrMeasurementPeriodUpdatesTheRetainedDefinition() {
        PfcpUrr before = new PfcpUrr(5, PfcpIe.MM_VOLUME, PfcpIe.UT_PERIO, 1000L, 60, 30);

        Map<Integer, PfcpUrr> after = UpfSessionCodec.applyUrrDefinitions(
                Map.of(5, before), List.of(PfcpIes.updateUrr(5, null, null, 90, null, null)));

        assertEquals(90, after.get(5).measurementPeriod());
        assertEquals(1000L, after.get(5).volumeThresholdBytes());
        assertEquals(PfcpIe.UT_PERIO, after.get(5).reportingTriggers());
    }

    @Test
    void qerGateAndMbrAreSerializedPerDirectionInBitsPerSecond() {
        PfcpPdr pdr = new PfcpPdr((short) 1, 100, PfcpIe.INTERFACE_ACCESS,
                new PfcpFteid(0x1001, address("192.0.2.16"), 0), UE, 1,
                List.of(3), List.of());
        List<PfcpIe> ies = List.of(PfcpIes.createPdr(pdr),
                PfcpIes.createFar(new PfcpFar(1, PfcpIe.APPLY_FORW, null)),
                PfcpIes.createQer(new PfcpQer(3, 1, new PfcpBitrate(1234, 500), null)));

        assertTrue(UpfSessionCodec.rules(1L, PfcpSessionState.empty().apply(ies))
                .contains("QER id=3 gate_ul=open gate_dl=closed mbr_ul=1234000 mbr_dl=500000"));
    }

    @Test
    void qerGbrIsSerializedForTheDaemonInsteadOfRejected() {
        PfcpPdr pdr = new PfcpPdr((short) 1, 100, PfcpIe.INTERFACE_ACCESS,
                new PfcpFteid(0x1001, address("192.0.2.16"), 0), UE, 1,
                List.of(3), List.of());
        List<PfcpIe> ies = List.of(PfcpIes.createPdr(pdr),
                PfcpIes.createFar(new PfcpFar(1, PfcpIe.APPLY_FORW, null)),
                PfcpIes.createQer(new PfcpQer(3, 3, new PfcpBitrate(1234, 500),
                        new PfcpBitrate(600, 250))));

        assertTrue(UpfSessionCodec.rules(1L, PfcpSessionState.empty().apply(ies))
                .contains("QER id=3 gate_ul=open gate_dl=open mbr_ul=1234000 mbr_dl=500000"
                        + " gbr_ul=600000 gbr_dl=250000"),
                "GBR is a reservation, not a policing limit (TS 29.244 §8.2.9): carried, not dropped");
    }

    @Test
    void sdfFlowDescriptionSurvivesTheSessionStateModelAsDaemonFilter() {
        PfcpPdr pdr = new PfcpPdr((short) 9, 10, PfcpIe.INTERFACE_ACCESS,
                new PfcpFteid(9, address("192.0.2.9"), 0), UE, 9, List.of(3), List.of());
        PfcpIe encoded = PfcpIes.createPdr(pdr);
        List<PfcpIe> pdrChildren = new ArrayList<>(PfcpIes.children(encoded));
        for (int i = 0; i < pdrChildren.size(); i++) {
            if (pdrChildren.get(i).type() == PfcpIe.PDI) {
                List<PfcpIe> pdi = new ArrayList<>(PfcpIes.children(pdrChildren.get(i)));
                pdi.add(PfcpIes.sdfFilter(new PfcpSdfFilter(
                        "permit out 6 from 198.51.100.0/24 5060 to assigned 4000-5000"
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        null, null, null, null)));
                pdrChildren.set(i, new PfcpIe(PfcpIe.PDI, PfcpCodec.encodeIes(pdi)));
            }
        }
        PfcpIe withSdf = new PfcpIe(PfcpIe.CREATE_PDR, PfcpCodec.encodeIes(pdrChildren));
        List<PfcpIe> ies = List.of(withSdf,
                PfcpIes.createFar(new PfcpFar(9, PfcpIe.APPLY_FORW, null)),
                PfcpIes.createQer(new PfcpQer(3, 3)));
        PfcpSessionState state = PfcpSessionState.empty().apply(ies);
        Map<Integer, String> flows = UpfSessionCodec.applySdfFilters(Map.of(), ies);

        assertEquals(Map.of(9, "6,198.51.100.0/24,any,5060-5060,4000-5000"), flows);
        assertTrue(UpfSessionCodec.rules(1L, state, flows, Set.of()).getFirst().contains(
                "flow=6,198.51.100.0/24,any,5060-5060,4000-5000"));
    }

    @Test
    void endMarkerIsAttachedOnlyToChangedFar() {
        PfcpPdr pdr = new PfcpPdr((short) 1, 100, PfcpIe.INTERFACE_ACCESS,
                new PfcpFteid(0x1001, address("192.0.2.16"), 0), UE, 1,
                List.of(3), List.of());
        PfcpSessionState before = PfcpSessionState.empty().apply(List.of(
                PfcpIes.createPdr(pdr),
                PfcpIes.createFar(new PfcpFar(1, PfcpIe.APPLY_FORW,
                        new PfcpFteid(10, address("192.0.2.10"), 0))),
                PfcpIes.createQer(new PfcpQer(3, 3))));
        PfcpSessionState after = before.apply(List.of(PfcpIes.updateFar(1, PfcpIe.APPLY_FORW,
                new PfcpFteid(11, address("192.0.2.11"), 0), PfcpIe.INTERFACE_ACCESS)));

        assertEquals(Set.of(1), UpfSessionCodec.changedFarIds(before, after));
        assertTrue(UpfSessionCodec.rules(1L, after, Map.of(), Set.of(1)).stream()
                .anyMatch(line -> line.equals("FAR id=1 action=forw teid=11 addr=192.0.2.11 sndem=1")));
    }
}
