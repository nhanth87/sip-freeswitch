package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.core.MicroSleeContainer;
import et.epc.api.Fteid;
import et.epc.api.cluster.EpcClusterConfig;
import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Codec;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class EpcSleeLayeringTest {

    private MicroSleeContainer slee;
    private EpcBootstrap bootstrap;

    @AfterEach
    void tearDown() {
        if (bootstrap != null) {
            bootstrap.stop();
        }
        if (slee != null && slee.getState() == MicroSleeContainer.State.STARTED) {
            slee.stop();
        }
    }

    @Test
    void echoStaysInRaCreateSessionGoesToSbb() throws Exception {
        slee = new MicroSleeContainer();
        bootstrap = new EpcBootstrap(
                new EpcRoles(false, true, false, false, false, false), EpcClusterConfig.local("epc-sgwc-1"));
        bootstrap.withUserAddresses(InetAddress.getLoopbackAddress(), null);
        bootstrap.attachTo(slee);
        CopyOnWriteArrayList<byte[]> sent = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<byte[]> pfcpSent = new CopyOnWriteArrayList<>();
        bootstrap.gtp().setSink((bytes, peer) -> sent.add(bytes));
        bootstrap.pfcp().setSink((bytes, peer) -> pfcpSent.add(bytes));
        InetSocketAddress mme = new InetSocketAddress("192.0.2.10", 2123);

        bootstrap.gtp().receive(Gtpv2Codec.encode(Gtpv2Message.echoRequest(1, (byte) 9)), mme);
        assertEquals(Gtpv2MessageType.ECHO_RESPONSE, waitDecode(sent, 1).type());
        assertTrue(bootstrap.sessions().size() == 0);

        Fteid enb = new Fteid(0x1111, InetAddress.getByName("192.0.2.50"), 0);
        byte[] qos = new byte[22];
        qos[0] = 0x64;
        qos[1] = 9;
        Gtpv2Message csr = new Gtpv2Message(
                Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, 7, (byte) 1,
                List.of(
                        new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd("001010000000001")),
                        new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn("internet")),
                        new Gtpv2Ie(Gtpv2Ie.FTEID, 0, Gtpv2Ies.encodeFteid(
                                new GtpFteid(enb.teid(), enb.address(), enb.interfaceType()))),
                        new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0, Gtpv2Codec.encodeIes(List.of(
                                new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {5}),
                                new Gtpv2Ie(et.epc.sgwc.GtpcShapes.BEARER_QOS, 0, qos))))));
        bootstrap.gtp().receive(Gtpv2Codec.encode(csr), mme);
        // Sxb then Sxa: the S11 answer follows both PFCP Cause 1 responses.
        answerPfcpUntil(sent, 2, pfcpSent);
        Gtpv2Message rsp = waitDecode(sent, 2);
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE, rsp.type());
        assertEquals(7, rsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, rsp.first(Gtpv2Ie.CAUSE).value()[0] & 0xff);
        assertNotNull(rsp.first(Gtpv2Ie.FTEID));
        Gtpv2Ie bearer = rsp.first(Gtpv2Ie.BEARER_CONTEXT);
        assertNotNull(bearer);
        List<Gtpv2Ie> inner = Gtpv2Ies.decodeGrouped(bearer.value());
        assertTrue(inner.stream().anyMatch(i -> i.type() == Gtpv2Ie.EBI && (i.value()[0] & 0xff) == 5));
        assertTrue(inner.stream().anyMatch(i -> i.type() == Gtpv2Ie.FTEID));
        GtpFteid s1u = Gtpv2Ies.s1uFromBearerContext(rsp);
        assertNotNull(s1u);

        int sgwS11 = Gtpv2Ies.decodeFteid(rsp.first(Gtpv2Ie.FTEID).value()).teid();
        Gtpv2Message rab = new Gtpv2Message(
                Gtpv2MessageType.RELEASE_ACCESS_BEARERS_REQUEST, sgwS11, 8, (byte) 1, List.of());
        bootstrap.gtp().receive(Gtpv2Codec.encode(rab), mme);
        // TS 23.401 §5.3.5 steps 2-3: the RAB Response waits for the Sxa modification Cause 1.
        answerPfcpModification(sent, 3, pfcpSent);
        Gtpv2Message rabRsp = waitDecode(sent, 3);
        assertEquals(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE, rabRsp.type());
        assertEquals(8, rabRsp.sequence());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, rabRsp.first(Gtpv2Ie.CAUSE).value()[0] & 0xff);
        assertTrue(bootstrap.sessions().size() >= 1);
        assertNotNull(bootstrap.gtp());
        assertTrue(bootstrap.slee() == slee);
    }

    @Test
    void releaseAccessUnknownTeidAnswersContextNotFound() throws Exception {
        slee = new MicroSleeContainer();
        bootstrap = new EpcBootstrap(
                new EpcRoles(false, true, false, false, false, false), EpcClusterConfig.local("epc-sgwc-1"));
        bootstrap.withUserAddresses(InetAddress.getLoopbackAddress(), null);
        bootstrap.attachTo(slee);
        CopyOnWriteArrayList<byte[]> sent = new CopyOnWriteArrayList<>();
        bootstrap.gtp().setSink((bytes, peer) -> sent.add(bytes));
        InetSocketAddress mme = new InetSocketAddress("192.0.2.10", 2123);
        Gtpv2Message rab = new Gtpv2Message(
                Gtpv2MessageType.RELEASE_ACCESS_BEARERS_REQUEST, 0xdead, 3, (byte) 1, List.of());
        bootstrap.gtp().receive(Gtpv2Codec.encode(rab), mme);
        Gtpv2Message rsp = waitDecode(sent, 1);
        assertEquals(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE, rsp.type());
        assertEquals(Gtpv2Ies.CAUSE_CONTEXT_NOT_FOUND, rsp.first(Gtpv2Ie.CAUSE).value()[0] & 0xff);
    }

    @Test
    void inboundDdnIsAcknowledged() throws Exception {
        slee = new MicroSleeContainer();
        bootstrap = new EpcBootstrap(
                new EpcRoles(false, true, false, false, false, false), EpcClusterConfig.local("epc-sgwc-1"));
        bootstrap.withUserAddresses(InetAddress.getLoopbackAddress(), null);
        bootstrap.attachTo(slee);
        CopyOnWriteArrayList<byte[]> sent = new CopyOnWriteArrayList<>();
        bootstrap.gtp().setSink((bytes, peer) -> sent.add(bytes));
        InetSocketAddress mme = new InetSocketAddress("192.0.2.10", 2123);
        Gtpv2Message ddn = new Gtpv2Message(
                Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION, 0, 4, (byte) 1, List.of());
        bootstrap.gtp().receive(Gtpv2Codec.encode(ddn), mme);
        Gtpv2Message ack = waitDecode(sent, 1);
        assertEquals(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE, ack.type());
        assertEquals(Gtpv2Ies.CAUSE_REQUEST_ACCEPTED, ack.first(Gtpv2Ie.CAUSE).value()[0] & 0xff);
    }

    private static Gtpv2Message waitDecode(CopyOnWriteArrayList<byte[]> sent, int min) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (sent.size() < min && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(sent.size() >= min, "expected " + min + " GTP writes, got " + sent.size());
        return Gtpv2Codec.decode(sent.get(min - 1));
    }

    /**
     * Answer every PFCP Session Establishment the host sends with Cause 1 until
     * {@code gtp} has {@code expectedGtp} writes: the Sxb response chains into Sxa.
     *
     * <p>Responses are handed to the controls directly: the RA's inbound event for
     * a session the SBB never attached to has no ACI in this bare container, so
     * the PFCP event path itself is covered by {@code GtpGatewaySbbTest}.
     */
    private void answerPfcpUntil(CopyOnWriteArrayList<byte[]> gtp, int expectedGtp,
                                 CopyOnWriteArrayList<byte[]> pfcp) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        int answered = 0;
        String diagnostic = "none";
        while (gtp.size() < expectedGtp && System.nanoTime() < deadline) {
            while (answered < pfcp.size()) {
                PfcpMessage req = PfcpCodec.decode(pfcp.get(answered++));
                if (req.type() != PfcpMessageType.SESSION_ESTABLISHMENT_REQUEST) {
                    continue;
                }
                // TS 29.244 §7.2.2.4: the request header SEID is 0; the CP SEID the UP
                // echoes in its response header is the F-SEID IE.
                PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE,
                        cpSeid(req), req.sequence(), PfcpCodec.encodeIes(List.of(
                                PfcpIes.cause(1),
                                PfcpIes.fSeid(9_000L + cpSeid(req), InetAddress.getByName("192.0.2.40")))));
                var pgwOutcome = bootstrap.pgw().onPfcpEstablishmentResponse(rsp);
                if (pgwOutcome.isEmpty()) {
                    bootstrap.sgw().onPfcpEstablishmentResponse(rsp);
                }
                diagnostic = "seid=" + cpSeid(req)
                        + " raw=" + java.util.Arrays.toString(req.first(PfcpIe.F_SEID).value())
                        + " pgw=" + pgwOutcome + " pfcpNow=" + pfcp.size();
            }
            Thread.sleep(20);
        }
        assertTrue(gtp.size() >= expectedGtp,
                "expected " + expectedGtp + " GTP writes after the PFCP causes, got " + gtp.size()
                        + " (pfcp requests seen: " + pfcp.size() + ", " + diagnostic + ")");
    }

    /**
     * Answer every PFCP Session Modification the host sends with Cause 1 until {@code gtp} has
     * {@code expectedGtp} writes (a Release Access Bearers waits for its Sxa modification).
     */
    private void answerPfcpModification(CopyOnWriteArrayList<byte[]> gtp, int expectedGtp,
                                        CopyOnWriteArrayList<byte[]> pfcp) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        int answered = 0;
        while (gtp.size() < expectedGtp && System.nanoTime() < deadline) {
            while (answered < pfcp.size()) {
                PfcpMessage req = PfcpCodec.decode(pfcp.get(answered++));
                if (req.type() != PfcpMessageType.SESSION_MODIFICATION_REQUEST) {
                    continue;
                }
                PfcpMessage rsp = new PfcpMessage(PfcpMessageType.SESSION_MODIFICATION_RESPONSE,
                        req.seid(), req.sequence(), PfcpCodec.encodeIes(List.of(PfcpIes.cause(1))));
                bootstrap.sgw().onPfcpModificationResponse(rsp);
            }
            Thread.sleep(20);
        }
        assertTrue(gtp.size() >= expectedGtp,
                "expected " + expectedGtp + " GTP writes after the PFCP modification cause, got "
                        + gtp.size() + " (pfcp requests seen: " + pfcp.size() + ")");
    }

    /**
     * CP SEID carried in a request's F-SEID IE. {@code ra-pfcp} encodes it as
     * [address-type flags][8-byte SEID][address] (see {@code PfcpIes.fSeid}).
     */
    private static long cpSeid(PfcpMessage req) {
        PfcpIe fseid = req.first(PfcpIe.F_SEID);
        assertNotNull(fseid, "establishment request carries the CP F-SEID");
        return java.nio.ByteBuffer.wrap(fseid.value(), 1, 8).getLong();
    }
}
