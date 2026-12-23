package et.epc.sgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.pcef.PcefService;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SgwControlTest {

    /** Recording PFCP port shared by the PGW-C and SGW-C controls of one test. */
    static final class RecordingPort implements RaCommandPort {
        final List<OutboundCommand> cmds = new ArrayList<>();

        @Override
        public void sendCommand(OutboundCommand command) {
            cmds.add(command);
        }

        List<PfcpSessionEstablishment> establishments() {
            return cmds.stream().filter(PfcpSessionEstablishment.class::isInstance)
                    .map(PfcpSessionEstablishment.class::cast).toList();
        }
    }

    static PfcpMessage establishmentResponse(long cpSeid, int cause) throws Exception {
        return new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, cpSeid, 51,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(cause),
                        PfcpIes.fSeid(8_000L + cpSeid, InetAddress.getByName("192.0.2.40")))));
    }

    /**
     * Answer every recorded establishment with Cause 1, in send order. Accepting
     * the Sxb establishment synchronously chains the Sxa send (appended to the
     * live list), so this loops by index. Returns the outcome of the last answer.
     */
    static SgwControl.CreateOutcome acceptAllEstablishments(PgwControl pgw, SgwControl sgw, RecordingPort pfcp)
            throws Exception {
        SgwControl.CreateOutcome last = null;
        for (int i = 0; i < pfcp.cmds.size(); i++) {
            if (pfcp.cmds.get(i) instanceof PfcpSessionEstablishment est) {
                PfcpMessage rsp = establishmentResponse(est.seid(), 1);
                var pgwOutcome = pgw.onPfcpEstablishmentResponse(rsp);
                if (pgwOutcome.isEmpty()) {
                    last = sgw.onPfcpEstablishmentResponse(rsp).orElse(last);
                }
            }
        }
        return last;
    }

    static SgwControl.S11Context s11Context(int seq) throws Exception {
        return new SgwControl.S11Context(new InetSocketAddress("192.0.2.9", 2123), seq, (byte) 1,
                new Fteid(0xA001, InetAddress.getByName("192.0.2.9"), GtpcShapes.IF_S11_MME), 5, qos(), List.of());
    }

    /** Bearer QoS (TS 29.274 §8.15): ARP octet PCI=1, PL=9, PVI=0, then QCI 9. */
    static byte[] qos() {
        byte[] v = new byte[22];
        v[0] = 0x40 | (9 << 2);
        v[1] = 9;
        return v;
    }

    static final class Fixture {
        HeapSessionStore store;
        RecordingPort pfcp;
        Ipam ipam;
        PgwControl pgw;
        SgwControl sgw;
        final List<Object> outcomes = new ArrayList<>();
    }

    static Fixture fixture() throws Exception {
        Fixture f = new Fixture();
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-1");
        f.store = new HeapSessionStore();
        f.pfcp = new RecordingPort();
        f.ipam = new Ipam();
        InetAddress local = InetAddress.getByName("192.0.2.30");
        InetSocketAddress up = new InetSocketAddress("192.0.2.40", 8805);
        f.pgw = new PgwControl(cfg, f.ipam, new PcefService(), f.store, f.pfcp, local, up);
        f.sgw = new SgwControl(cfg, f.store, f.pgw, f.pfcp, local, local, up);
        f.sgw.addOutcomeListener(f.outcomes::add);
        return f;
    }

    private Fixture beginInProcess(Imsi imsi, ApnConfig apn) throws Exception {
        Fixture f = fixture();
        assertTrue(f.sgw.beginCreateSession(imsi, apn, s11Context(4), null, 0).isEmpty(),
                "in-process create is two-phase now");
        return f;
    }

    @Test
    void createSessionAllocatesIpAndProgramsPfcpAfterCause1() throws Exception {
        Fixture f = beginInProcess(new Imsi("001010000000001"), ApnConfig.internet());
        assertEquals(0, f.outcomes.size(), "no outcome before the PFCP phases complete");
        assertEquals(0, f.store.size(), "no checkpoint before both UPs accept");

        SgwControl.CreateOutcome o = acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertNotNull(o);
        assertTrue(o.accepted());
        assertEquals(1, f.outcomes.size());
        SgwCreateSessionResult r = o.result();
        assertNotNull(r.ue().ipv4());
        assertNotNull(r.ue().ipv6Prefix());
        assertEquals(1, (r.sgwS11c().teid() >>> 24) & 0xff);
        assertEquals(GtpcShapes.IF_S11_SGW, r.sgwS11c().interfaceType());
        assertEquals(GtpcShapes.IF_S1U_SGW, r.sgwS1u().interfaceType());
        assertEquals(2, f.store.size(), "SGW + PGW checkpoints after both causes");
        assertEquals(2, f.pfcp.establishments().size(), "Sxb and Sxa establishments sent");
    }

    @Test
    void imsApnStillGetsDefaultBearerWithoutRxClaim() throws Exception {
        Fixture f = beginInProcess(new Imsi("001010000000002"), ApnConfig.ims("192.0.2.10"));
        SgwControl.CreateOutcome o = acceptAllEstablishments(f.pgw, f.sgw, f.pfcp);
        assertTrue(o.accepted());
        assertEquals("ims-qci5", o.result().pgw().policy().ruleName());
        assertEquals(5, o.result().pgw().policy().qos().qci());
    }

    @Test
    void releaseAccessBuffersS1uKeepsSessionAndRejectsUnknownTeid() throws Exception {
        Fixture f = beginInProcess(new Imsi("001010000000001"), ApnConfig.internet());
        SgwCreateSessionResult r = acceptAllEstablishments(f.pgw, f.sgw, f.pfcp).result();
        f.sgw.beginReleaseAccess(r.sgwS11c().teid(), s11Context(9));
        assertTrue(f.store.findByS11cTeid(r.sgwS11c().teid()).isPresent(), "S5 checkpoint kept");
        assertThrows(java.util.NoSuchElementException.class,
                () -> f.sgw.beginReleaseAccess(0xdead, s11Context(10)));
    }

    @Test
    void sxaRejectionRejectsCreateAndReleasesPgwLeg() throws Exception {
        Fixture f = beginInProcess(new Imsi("001010000000001"), ApnConfig.internet());
        // Accept Sxb (first establishment), reject Sxa (second) with PFCP cause 73.
        PfcpSessionEstablishment sxb = f.pfcp.establishments().get(0);
        assertTrue(f.pgw.onPfcpEstablishmentResponse(establishmentResponse(sxb.seid(), 1))
                .orElseThrow().accepted());
        PfcpSessionEstablishment sxa = f.pfcp.establishments().get(1);
        SgwControl.CreateOutcome o = f.sgw.onPfcpEstablishmentResponse(
                establishmentResponse(sxa.seid(), 73)).orElseThrow();
        assertFalse(o.accepted());
        assertEquals(GtpcShapes.CAUSE_NO_RESOURCES, o.cause());
        assertEquals(1, f.outcomes.size(), "listener notified once");
        assertEquals(0, f.store.size(), "no SGW checkpoint, PGW checkpoint already removed by delete");
        assertEquals(1, f.pgw.pendingDeletionCount(), "PGW leg released via pending deletion");
        assertTrue(f.pgw.onPfcpDeletionResponse(new PfcpMessage(
                PfcpMessageType.SESSION_DELETION_RESPONSE, sxb.seid(), 52,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(1))))));
        assertEquals(0, f.store.size());
        assertEquals(0, f.ipam.size());
    }

    @Test
    void sxaTimeoutRejectsCreate() throws Exception {
        Fixture f = beginInProcess(new Imsi("001010000000001"), ApnConfig.internet());
        PfcpSessionEstablishment sxb = f.pfcp.establishments().get(0);
        f.pgw.onPfcpEstablishmentResponse(establishmentResponse(sxb.seid(), 1));
        PfcpSessionEstablishment sxa = f.pfcp.establishments().get(1);
        SgwControl.CreateOutcome o = f.sgw.onSxaEstablishTimeout(sxa.seid()).orElseThrow();
        assertFalse(o.accepted());
        assertEquals(GtpcShapes.CAUSE_NO_RESOURCES, o.cause());
        assertEquals(1, f.outcomes.size());
        assertTrue(f.sgw.onSxaEstablishTimeout(sxa.seid()).isEmpty(), "timeout completes once");
    }

    @Test
    void userPlaneFteidsCarryUpAddressControlFteidsCarryCpAddress() throws Exception {
        EpcClusterConfig cfg = EpcClusterConfig.local("epc-1");
        HeapSessionStore store = new HeapSessionStore();
        RecordingPort pfcp = new RecordingPort();
        InetAddress cp = InetAddress.getByName("192.0.2.30");
        InetAddress sgwuUser = InetAddress.getByName("192.0.2.99");
        InetAddress pgwuUser = InetAddress.getByName("192.0.2.98");
        InetSocketAddress up = new InetSocketAddress("192.0.2.40", 8805);
        PgwControl pgw = new PgwControl(cfg, new Ipam(), new PcefService(), store, pfcp, cp, up,
                pgwuUser, 1_048_576L, 60, 5_000L);
        SgwControl sgw = new SgwControl(cfg, store, pgw, pfcp, cp, sgwuUser, up, null, false, null, 5_000L);

        assertTrue(sgw.beginCreateSession(new Imsi("001010000000001"), ApnConfig.internet(),
                s11Context(4), null, 0).isEmpty());
        SgwCreateSessionResult r = acceptAllEstablishments(pgw, sgw, pfcp).result();

        assertEquals(sgwuUser, r.sgwS1u().address(), "S1-U SGW = SGW-U address");
        assertEquals(sgwuUser, r.sgwS5u().address(), "S5-U SGW = SGW-U address");
        assertEquals(cp, r.sgwS11c().address(), "S11 SGW = control address");
        assertEquals(pgwuUser, r.pgw().pgwS5u().address(), "S5-U PGW = PGW-U address");
        assertEquals(cp, r.pgw().pgwS5c().address(), "S5-C PGW = control address");
    }
}
