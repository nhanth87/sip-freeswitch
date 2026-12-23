package et.epc.pgwc.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.gtpv2c.event.Gtpv2MessageEvent;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.api.BearerId;
import et.epc.api.Imsi;
import et.epc.api.SessionKeys;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.api.cluster.SessionStore;
import et.epc.pcef.Cdr;
import et.epc.pcef.PcefService;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** PGW-C SBB procedures driven directly, without a SLEE container. */
class PgwSbbTest {

    private static final Imsi IMSI = new Imsi("001010000000001");
    private static final InetSocketAddress MME = new InetSocketAddress("192.0.2.10", 2123);
    private static final InetSocketAddress PGWU = new InetSocketAddress("192.0.2.40", 8805);

    private final List<OutboundCommand> gtpSent = new ArrayList<>();
    private final RaCommandPort gtpPort = gtpSent::add;
    private final List<OutboundCommand> pfcpSent = new ArrayList<>();
    private final RaCommandPort pfcpPort = pfcpSent::add;

    private HeapSessionStore store;
    private Ipam ipam;
    private PcefService pcef;
    private PgwControl pgw;
    private PgwSbb.$Concrete sbb;

    @BeforeEach
    void setUp() throws Exception {
        store = new HeapSessionStore();
        ipam = new Ipam();
        pcef = new PcefService();
        pgw = new PgwControl(EpcClusterConfig.local("epc-pgw-1"), ipam, pcef, store, pfcpPort,
                InetAddress.getByName("192.0.2.30"),
                new InetSocketAddress("192.0.2.40", 8805));
        sbb = new PgwSbb.$Concrete(pgw);
        inject(sbb, "gtpRa", gtpPort);
        inject(sbb, "pfcpRa", pfcpPort);
        gtpSent.clear();
        pfcpSent.clear();
    }

    @Test
    void createSessionAnswersOnlyAfterSxbCause1() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        assertTrue(gtpSent.isEmpty(), "no S5-C answer before the PFCP response");
        assertEquals(1, pfcpSent.size());
        assertTrue(pfcpSent.get(0) instanceof PfcpSessionEstablishment);
        assertEquals(0, store.size(), "no checkpoint before PFCP Cause 1");
        assertEquals(1, ipam.size());

        driveEstablishment(1);

        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(7, rsp.sequence());
        assertEquals(0x1111, rsp.teid(), "header TEID = SGW S5-C TEID");
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
        assertNotNull(rsp.first(Gtpv2Ie.FTEID));
        assertNotNull(rsp.first(Gtpv2Ie.PDN_ADDRESS));
        assertNotNull(rsp.first(Gtpv2Ie.BEARER_CONTEXT));
        assertEquals("001010000000001", sbb.getImsi());
        assertEquals("internet", sbb.getApn());
        assertNotNull(sbb.getS5cTeid());
        assertNotNull(sbb.getPfcpSeid());

        assertEquals(1, store.size());
        SessionCheckpoint cp = store.get(SessionCheckpoint.pgwId(
                new SessionKeys(IMSI, new BearerId(5)))).orElseThrow();
        assertEquals("pgw", cp.role());
        assertEquals(1, ipam.size());
        assertEquals(0, pcef.cdrs().size());
        assertTrue(cp.chargingId() > 0);
    }

    @Test
    void sxbRejectionAnswersCause73AndReleases() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(73);
        assertEquals(73, lastCause());
        // §5.5.2 (:410): the SGW S5-C TEID from the request's Sender F-TEID, not the request
        // header TEID (zero on a first create).
        assertEquals(0x1111, lastGtp().teid(), "Sender F-TEID, not the zero request header");
        assertEquals(0, store.size());
        assertEquals(0, ipam.size(), "UE address released on PFCP rejection");
    }

    @Test
    void deleteSessionClosesChargingAndReleasesIpAfterDeletionResponse() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(1);
        SessionCheckpoint cp = store.get(SessionCheckpoint.pgwId(
                new SessionKeys(IMSI, new BearerId(5)))).orElseThrow();
        long chargingId = cp.chargingId();
        long seid = cp.pfcpSeid();
        assertEquals(1, ipam.size());
        gtpSent.clear();
        pfcpSent.clear();

        sbb.onEvent(new Gtpv2MessageEvent(dsr(cp.s5cTeid(), 8, 5), MME), null);

        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.DELETE_SESSION_RESPONSE, rsp.type());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
        assertEquals(0, store.size());
        assertEquals(1, ipam.size(), "IP held until the PFCP deletion completes");
        assertEquals(0, pcef.cdrs().size());

        sbb.onEvent(new PfcpMessageEvent(deletionResponse(seid, 1, List.of()), PGWU), null);
        assertEquals(0, ipam.size());
        assertEquals(1, pcef.cdrs().size());
        assertEquals(chargingId, pcef.cdrs().get(0).chargingId().value());
    }

    @Test
    void modifyBearerPassthrough() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(1);
        int pgwS5c = store.get(SessionCheckpoint.pgwId(
                new SessionKeys(IMSI, new BearerId(5)))).orElseThrow().s5cTeid();
        gtpSent.clear();
        pfcpSent.clear();

        sbb.onEvent(new Gtpv2MessageEvent(mbr(pgwS5c, 9, 0x2222), MME), null);

        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, lastCause());
        assertEquals(0x1111, rsp.teid(), "header TEID = SGW S5-C TEID (TS 29.274 §5.5), not our PGW S5-C TEID");
        assertEquals(0, pfcpSent.size());
    }

    /** §8.4: an S5-C TEID with no context is answered "Context not found", not a blind accept. */
    @Test
    void modifyBearerUnknownContextAnswers64() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(mbr(0x1111, 9, 0x2222), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(64, lastCause());
        // §5.5.2 (:409): unknown TEID-C -> header TEID zero, never the request header TEID.
        assertEquals(0, rsp.teid());
    }

    @Test
    void pfcpAssociationAndHeartbeatAreObservedWithoutGtpResponse() {
        sbb.onEvent(new PfcpMessageEvent(PfcpMessage.associationSetupRequest(1), MME), null);
        sbb.onEvent(new PfcpMessageEvent(PfcpMessage.heartbeatRequest(2), MME), null);
        assertTrue(gtpSent.isEmpty());
    }

    @Test
    void pfcpSessionEstablishmentStoresSeid() {
        sbb.onEvent(new PfcpMessageEvent(new PfcpMessage(
                PfcpMessageType.SESSION_ESTABLISHMENT_REQUEST, 0x1234L, 3, new byte[0]), MME), null);
        assertEquals(Long.valueOf(0x1234L), sbb.getPfcpSeid());
    }

    @Test
    void sessionReportDecodesUsageReportsAndAnswersAccepted() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(1);
        SessionCheckpoint cp = store.get(SessionCheckpoint.pgwId(
                new SessionKeys(IMSI, new BearerId(5)))).orElseThrow();
        long seid = cp.pfcpSeid();
        gtpSent.clear();
        pfcpSent.clear();

        byte[] payload = PfcpCodec.encodeUsageReports(List.of(
                new PfcpUsageReport(1, PfcpIe.UT_VOLTH, 1000, 2000, 5),
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 300, 400, 5)));
        sbb.onEvent(new PfcpMessageEvent(new PfcpMessage(
                PfcpMessageType.SESSION_REPORT_REQUEST, seid, 11, payload), PGWU), null);

        SendPfcpMessage rsp = lastPfcp();
        assertEquals(PfcpMessageType.SESSION_REPORT_RESPONSE, rsp.message().type());
        assertEquals(seid, rsp.message().seid());
        assertEquals(11, rsp.message().sequence());
        assertEquals(PfcpIe.CAUSE_REQUEST_ACCEPTED,
                rsp.message().first(PfcpIe.CAUSE).value()[0] & 0xff);
        assertEquals(PGWU, rsp.peer());

        // Delete, then the final usage arrives in the Deletion Response (§7.5.7).
        sbb.onEvent(new Gtpv2MessageEvent(dsr(cp.s5cTeid(), 8, 5), MME), null);
        sbb.onEvent(new PfcpMessageEvent(deletionResponse(seid, 1,
                List.of(new PfcpUsageReport(1, PfcpIe.UT_QUHTI, 100, 200, 30))), PGWU), null);
        Cdr cdr = pcef.cdrs().get(0);
        assertEquals(cp.chargingId(), cdr.chargingId().value());
        assertEquals(1400, cdr.uplinkOctets());
        assertEquals(2600, cdr.downlinkOctets());
    }

    @Test
    void sessionReportUnknownSeidAnswersSessionContextNotFound() {
        byte[] payload = PfcpCodec.encodeUsageReports(List.of(
                new PfcpUsageReport(1, PfcpIe.UT_PERIO, 10, 20, 1)));
        sbb.onEvent(new PfcpMessageEvent(new PfcpMessage(
                PfcpMessageType.SESSION_REPORT_REQUEST, 0xdeadL, 12, payload), PGWU), null);

        SendPfcpMessage rsp = lastPfcp();
        assertEquals(PfcpMessageType.SESSION_REPORT_RESPONSE, rsp.message().type());
        assertEquals(0xdeadL, rsp.message().seid());
        assertEquals(12, rsp.message().sequence());
        assertEquals(65, rsp.message().first(PfcpIe.CAUSE).value()[0] & 0xff);
        assertTrue(gtpSent.isEmpty());
        assertTrue(pcef.cdrs().isEmpty());
    }

    /** Table 7.2.1-2: no EBI in the Bearer Context is a mandatory IE error, never a default. */
    @Test
    void createSessionWithoutEbiAnswersCause70() throws Exception {
        InetAddress peer = InetAddress.getByName("192.0.2.50");
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(
                new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(new GtpFteid(0x2222, peer, 4))),
                new Gtpv2Ie(80, 0, new byte[22])));
        Gtpv2Message noEbi = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 5, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(new GtpFteid(0x1111, peer, 6))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer)));
        sbb.onEvent(new Gtpv2MessageEvent(noEbi, MME), null);
        Gtpv2Ie cause = lastGtp().first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.EBI, cause.value()[2] & 0xff, "offending IE named");
        assertTrue(pfcpSent.isEmpty(), "nothing was programmed");
    }

    /** §7.2.9: a Delete whose LBI names another PDN than the S5-C context is "Context not found". */
    @Test
    void deleteSessionWithMismatchedLbiAnswersContextNotFound() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(1);
        SessionCheckpoint cp = store.get(SessionCheckpoint.pgwId(
                new SessionKeys(IMSI, new BearerId(5)))).orElseThrow();
        gtpSent.clear();

        sbb.onEvent(new Gtpv2MessageEvent(dsr(cp.s5cTeid(), 8, 6), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(64, lastCause());
        // §5.5.2 (:410): the peer TEID is known from the S5-C context, so it is used; the
        // header is never the request's own TEID.
        assertEquals(0x1111, rsp.teid(), "response header = SGW S5-C TEID from the session");
        assertNotEquals(cp.s5cTeid(), rsp.teid(), "never the request header TEID (our own)");
        assertEquals(1, store.size(), "the PDN connection was not deleted");
    }

    /**
     * TS 29.274 Table 7.2.2-1 (:919-920): on S5/S8 the PGW emits its control-plane F-TEID as the
     * "PGW S5/S8 F-TEID for ... GTP based Control Plane interface" at instance 1 — not the
     * instance-0 "Sender F-TEID for Control Plane" which is the S11/S4 shape. The dedicated SGW-C
     * decoder requires instance 1, so the dedicated pair could never complete a create on the old
     * instance-0-only bytes.
     */
    @Test
    void createSessionResponseEmitsTheS5cControlFteidAtInstance1() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(1);
        Gtpv2Message rsp = lastGtp();
        Gtpv2Ie ctl = fteidIe(rsp.ies(), 1);
        assertNotNull(ctl, "PGW S5/S8 control F-TEID at instance 1");
        assertNull(fteidIe(rsp.ies(), 0), "no instance-0 Sender F-TEID on S5/S8");
        GtpFteid f = Gtpv2Ies.decodeFteid(ctl.value());
        // §8.22 (TS_29.274.txt:4885): interface type 7 = S5/S8 PGW GTP-C (control plane).
        assertEquals(7, f.interfaceType());
        assertEquals(sbb.getS5cTeid().intValue(), f.teid(), "the allocated PGW S5-C TEID");
        assertEquals(InetAddress.getByName("192.0.2.30"), f.address(), "the advertised S5-C address");
    }

    /**
     * TS 29.274 §7.7.6 (:3685) + Table 7.2.1-2 (:839): the S5/S8-U SGW F-TEID is a conditional
     * IE (instance 2) inside the Bearer Context; its absence is "Conditional IE missing" naming the
     * offending F-TEID, not the mandatory-missing cause 70.
     */
    @Test
    void createSessionWithoutSgwS5uFteidAnswersCause103AndNamesTheIe() throws Exception {
        InetAddress peer = InetAddress.getByName("192.0.2.50");
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(
                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                new Gtpv2Ie(80, 0, new byte[22])));
        Gtpv2Message noS5u = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 6, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(new GtpFteid(0x1111, peer, 6))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer)));
        sbb.onEvent(new Gtpv2MessageEvent(noS5u, MME), null);
        Gtpv2Ie cause = lastGtp().first(Gtpv2Ie.CAUSE);
        assertEquals(103, cause.value()[0] & 0xff, "§7.7.6: Conditional IE missing");
        assertEquals(Gtpv2Ie.FTEID, cause.value()[2] & 0xff, "offending F-TEID named");
        assertEquals(2, cause.value()[5] & 0xff, "instance 2 of the missing S5/S8-U SGW F-TEID");
        assertEquals(0x02, cause.value()[1] & 0xff, "BCE: the error is in the Bearer Context");
        assertTrue(pfcpSent.isEmpty(), "nothing was programmed");
    }

    /** TS 29.274 §8.4 (:4214): no PGW-C control → "Service not supported" (68), not 73. */
    @Test
    void createSessionWithoutPgwControlAnswersCause68() throws Exception {
        PgwSbb.$Concrete bare = new PgwSbb.$Concrete();
        inject(bare, "gtpRa", gtpPort);
        bare.onEvent(new Gtpv2MessageEvent(csr(11), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(68, lastCause());
        assertEquals(0, rsp.teid(), "§5.5.2: no context can be looked up → header TEID zero");
    }

    /** §7.7.6 (:3682) + §8.4 (:4206): a create with no IEs names the missing Sender F-TEID. */
    @Test
    void createSessionWithoutAnyMandatoryIeNamesTheOffendingFteid() throws Exception {
        Gtpv2Message bare = new Gtpv2Message(
                Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 2, (byte) 1, List.of());
        sbb.onEvent(new Gtpv2MessageEvent(bare, MME), null);
        Gtpv2Ie cause = lastGtp().first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.FTEID, cause.value()[2] & 0xff, "§8.4: offending F-TEID named");
        assertEquals(0, cause.value()[5] & 0xff, "instance 0 of the missing Sender F-TEID");
    }

    /**
     * TS 29.274 §8.4 (:4216): a generic error condition is "System failure" (72), not "No
     * resources available" (73). A transient session-store failure while resolving the S5-C peer
     * drives the catch-all.
     */
    @Test
    void modifyBearerStoreFailureAnswersSystemFailureNotNoResources() throws Exception {
        SessionStore throwing = new SessionStore() {
            private int s5cLookups = 0;

            @Override public void put(SessionCheckpoint c) {}
            @Override public Optional<SessionCheckpoint> get(String id) { return Optional.empty(); }
            @Override public void remove(String id) {}
            @Override public int size() { return 0; }
            @Override public java.util.List<SessionCheckpoint> list() { return java.util.List.of(); }

            @Override public Optional<SessionCheckpoint> findByS5cTeid(int t) {
                if (s5cLookups++ == 0) {
                    throw new RuntimeException("store boom");
                }
                return Optional.empty();
            }
        };
        PgwControl failing = new PgwControl(EpcClusterConfig.local("epc-pgw-2"), new Ipam(),
                new PcefService(), throwing, pfcpPort, InetAddress.getByName("192.0.2.31"),
                new InetSocketAddress("192.0.2.41", 8805));
        PgwSbb.$Concrete s = new PgwSbb.$Concrete(failing);
        inject(s, "gtpRa", gtpPort);
        s.onEvent(new Gtpv2MessageEvent(mbr(0x4444, 9, 0x2222), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, rsp.type());
        assertEquals(72, lastCause(), "§8.4: System failure for a generic error");
        assertNotEquals(73, lastCause(), "never 'No resources available' for a generic error");
    }

    private static Gtpv2Ie fteidIe(List<Gtpv2Ie> ies, int instance) {
        for (Gtpv2Ie ie : ies) {
            if (ie.type() == Gtpv2Ie.FTEID && ie.instance() == instance) {
                return ie;
            }
        }
        return null;
    }

    /** Feed the PFCP Establishment Response for the (single) pending Sxb command. */
    private void driveEstablishment(int cause) throws Exception {
        PfcpSessionEstablishment est = pfcpSent.stream()
                .filter(PfcpSessionEstablishment.class::isInstance)
                .map(PfcpSessionEstablishment.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE, est.seid(), 21,
                PfcpCodec.encodeIes(List.of(PfcpIes.cause(cause),
                        PfcpIes.fSeid(9_000L + est.seid(), PGWU.getAddress()))));
        sbb.onEvent(new PfcpMessageEvent(rsp, PGWU), null);
    }

    private static PfcpMessage deletionResponse(long seid, int cause, List<PfcpUsageReport> reports)
            throws Exception {
        List<com.microjainslee.ra.pfcp.PfcpIe> ies = new ArrayList<>(List.of(PfcpIes.cause(cause)));
        for (PfcpUsageReport r : reports) {
            ies.add(PfcpIes.usageReport(PfcpIe.USAGE_REPORT_SDR, r));
        }
        return new PfcpMessage(PfcpMessageType.SESSION_DELETION_RESPONSE, seid, 22,
                PfcpCodec.encodeIes(ies));
    }

    private SendPfcpMessage lastPfcp() {
        assertTrue(!pfcpSent.isEmpty(), "expected an outbound PFCP message");
        return (SendPfcpMessage) pfcpSent.get(pfcpSent.size() - 1);
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field f = PgwSbb.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Gtpv2Message csr(int seq) throws Exception {
        InetAddress peer = InetAddress.getByName("192.0.2.50");
        byte[] bearer = Gtpv2Codec.encodeIes(List.of(
                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                new Gtpv2Ie(Gtpv2Ie.FTEID, 2, Gtpv2Ies.encodeFteid(new GtpFteid(0x2222, peer, 4))),
                new Gtpv2Ie(80, 0, new byte[22])));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, seq, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new GtpFteid(0x1111, peer, 6))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bearer)));
    }

    private static Gtpv2Message mbr(int teid, int seq, int enbTeid) throws Exception {
        byte[] bc = Gtpv2Ies.encodeBearerContext((byte) 5,
                new GtpFteid(enbTeid, InetAddress.getByName("192.0.2.51"), 0),
                Gtpv2Ies.causeAccepted());
        return new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_REQUEST, teid, seq, (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, bc)));
    }

    private static Gtpv2Message dsr(int teid, int seq, int lbi) {
        return new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST, teid, seq, (byte) 1,
                lbi < 0 ? List.of() : List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) lbi})));
    }

    private Gtpv2Message lastGtp() {
        assertTrue(!gtpSent.isEmpty(), "expected an outbound GTP message");
        return ((SendGtpv2Message) gtpSent.get(gtpSent.size() - 1)).message();
    }

    private int lastCause() {
        return lastGtp().first(Gtpv2Ie.CAUSE).value()[0] & 0xff;
    }

    /** §5.5.2 (:410): a Create Session Request has no session yet; its Sender F-TEID is the peer TEID. */
    @Test
    void createSessionRejectionUsesTheSenderFteidNotTheRequestHeader() throws Exception {
        InetAddress peer = InetAddress.getByName("192.0.2.50");
        Gtpv2Message withSender = new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST,
                0, 4, (byte) 1, List.of(new Gtpv2Ie(Gtpv2Ie.FTEID, 0,
                        Gtpv2Ies.encodeFteid(new GtpFteid(0x1111, peer, 6)))));
        sbb.onEvent(new Gtpv2MessageEvent(withSender, MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        Gtpv2Ie cause = rsp.first(Gtpv2Ie.CAUSE);
        assertEquals(70, cause.value()[0] & 0xff);
        assertEquals(Gtpv2Ie.IMSI, cause.value()[2] & 0xff, "§8.4: offending IMSI named");
        assertEquals(0x1111, rsp.teid(), "Sender F-TEID, not the zero request header");
    }

    /** §5.5.2 (:410): known peer, protocol-error rejection → that peer TEID, not the request one. */
    @Test
    void invalidLbiWithKnownTeidAnswersTheSgwS5cTeid() throws Exception {
        sbb.onEvent(new Gtpv2MessageEvent(csr(7), MME), null);
        driveEstablishment(1);
        SessionCheckpoint cp = store.get(SessionCheckpoint.pgwId(
                new SessionKeys(IMSI, new BearerId(5)))).orElseThrow();
        gtpSent.clear();
        sbb.onEvent(new Gtpv2MessageEvent(dsr(cp.s5cTeid(), 8, 3), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(69, lastCause(), "§7.7.8: reserved LBI is a mandatory IE incorrect");
        assertEquals(0x1111, rsp.teid(), "response header = SGW S5-C TEID from the session");
        assertNotEquals(cp.s5cTeid(), rsp.teid(), "never the request header TEID (our own)");
    }

    /** §5.5.2 (:410) implementation option: zero header only with a cause that is not 64. */
    @Test
    void invalidLbiWithUnknownTeidAnswersZeroHeaderAndNonContextNotFoundCause() {
        sbb.onEvent(new Gtpv2MessageEvent(dsr(0xdead, 9, 3), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(0, rsp.teid(), "§5.5.2: no peer TEID known -> header zero");
        assertEquals(69, lastCause());
        assertNotEquals(64, lastCause(), "§5.5.2: header zero forbids the Context not found cause");
    }

    /** §5.5.2 (:409): unknown TEID-C without a PGW control → Context not found, header zero. */
    @Test
    void deleteWithoutPgwControlAnswersContextNotFoundWithZeroHeader() throws Exception {
        PgwSbb.$Concrete bare = new PgwSbb.$Concrete();
        inject(bare, "gtpRa", gtpPort);
        bare.onEvent(new Gtpv2MessageEvent(dsr(0xdead, 10, -1), MME), null);
        Gtpv2Message rsp = lastGtp();
        assertEquals(Gtpv2MessageType.DELETE_SESSION_RESPONSE, rsp.type());
        assertEquals(0, rsp.teid());
        assertEquals(64, lastCause());
    }
}
