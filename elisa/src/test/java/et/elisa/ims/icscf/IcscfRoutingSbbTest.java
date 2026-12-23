package et.elisa.ims.icscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxClient.CxAnswer;
import et.elisa.ims.cx.CxClient.CxCallback;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.DiameterRaBridge;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class IcscfRoutingSbbTest {

    /** A REGISTER received from the trusted P-CSCF of the own domain (TS 24.229 §5.3.1.2). */
    private static SipRegisterEvent register(String callId, String impu) {
        return new SipRegisterEvent(callId, impu, impu, "sip:u@1", 3600, null, null,
                "pcscf.ims.lab", 5060, "UDP");
    }

    @Test
    void register_uarFail_403() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(Map.of(CxCodec.RESULT_CODE, "5001"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(register("c1", "sip:u@ims.lab"));
        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    @Test
    void register_iOnly_mwForwardsToScscf() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(register("c1", "sip:u@ims.lab"));
        SendRegister reg = ra.ofType(SendRegister.class).getFirst();
        assertTrue(reg.requestUri().contains("scscf"));
        assertEquals(3600, reg.expires());
    }

    /**
     * TS 24.229 §5.3.1.2 step 3 (forward the REGISTER): the Require option-tags and the
     * P-Visited-Network-ID the P-CSCF inserted (§5.2.2.1 steps 2/4) reach the S-CSCF, whose
     * 420 (RFC 3261 §8.2.2.3) and charging depend on them. Fails on the old whitelist
     * (Authorization + Path only).
     */
    @Test
    void register_iOnly_forwardsRequireAndPVisitedNetworkId() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(new SipRegisterEvent("c-req", "sip:u@ims.lab", "sip:u@ims.lab", "sip:u@1",
                3600, null, null, "pcscf.ims.lab", 5060, "UDP",
                List.of("path", "foo"), List.of(), List.of(), List.of(), null, "ims.lab",
                null, null, null));
        SendRegister reg = ra.ofType(SendRegister.class).getFirst();
        assertEquals(List.of("path", "foo"), reg.extensionHeaders().get("Require"),
                "the registrar's 420 needs the received Require tags");
        assertEquals(List.of("ims.lab"), reg.extensionHeaders().get("P-Visited-Network-ID"));
    }

    @Test
    void invite_lirOk_forwardsToScscfWhenIOnly() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(Map.of(), CxCodec.liaAvps("sip:scscf.ims.lab:5060"));
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent invite = new SipInviteEvent("c2", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp");
        sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                et.elisa.ims.pcscf.SipRawMessages.of(invite)));
        sbb.onInvite(invite);
        var fwd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).getFirst();
        assertEquals("sip:scscf.ims.lab:5060", fwd.targetUri(),
                "LIR target must be the Mw next hop (S-CSCF)");
        assertEquals("sip:b@ims.lab",
                et.elisa.ims.reg.SipProxyText.requestUri(fwd.rawRequest()),
                "Request-URI remains the callee in the forwarded request");
        assertEquals("<sip:scscf.ims.lab:5060;lr>",
                "<" + et.elisa.ims.reg.SipProxyText.topRoute(fwd.rawRequest()) + ">",
                "TS 24.229 §5.3.2.1: S-CSCF URI as the topmost Route");
        assertTrue(fwd.rawRequest().contains("Route: <sip:b@ims.lab;elisa-ruri>\r\n"),
                "RFC 3261 §16.6 item 6: the Request-URI travels as the last Route value");
        // P1-58(d) is open: the S-CSCF drops this carrying Route without restoring the
        // Request-URI (RFC 3261 §16.4), and no node on this path calls
        // restoreStrictRoute yet. This test therefore asserts only the carrying form
        // the I-CSCF produces, not a restore the S-CSCF does not perform
        // (REVIEW-20261221-1704 finding 3). restoreStrictRoute itself is covered by
        // SipProxyTextTest.
        assertTrue(ra.ofType(SendInvite.class).isEmpty(), "no new dialog leg at the I-CSCF");
    }

    /** RFC 3261 §12.2.1.1/§14 + RFC 4028 §7.4: in-dialog INVITE keeps the dialog and its timers. */
    /**
     * TS 24.229 §5.3.2.1 step 3: the location query is for the user indicated in or derived
     * from the Request-URI. A strict-router upstream carries that Request-URI as the last
     * Route value (RFC 3261 §16.6 item 6), so the I-CSCF restores it (§16.4) first.
     */
    @Test
    void invite_locationQueryUsesTheRestoredRequestUri() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(Map.of(), CxCodec.liaAvps("sip:scscf.ims.lab:5060"));
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        String raw = "INVITE sip:icscf.ims.lab:5060 SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP pcscf.ims.lab:5060;branch=z9hG4bK-restore\r\n"
                + "From: <sip:alice@ims.lab>;tag=from-1\r\n"
                + "To: <sip:to-header@ims.lab>\r\n"
                + "Call-ID: restore-1\r\n"
                + "CSeq: 1 INVITE\r\n"
                + "Route: <sip:icscf.ims.lab:5060;lr>\r\n"
                + "Route: <sip:carol@ims.lab;elisa-ruri>\r\n"
                + "Content-Length: 0\r\n\r\n";
        sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(raw));

        sbb.onInvite(new SipInviteEvent("restore-1", "sip:alice@ims.lab", "sip:to-header@ims.lab",
                "sip:alice@1", List.of(), List.of(), List.of("<sip:icscf.ims.lab:5060;lr>"),
                "v=0", "application/sdp"));

        assertEquals("sip:carol@ims.lab", cx.lirImpu,
                "the restored Request-URI, not the To header field");
    }

    @Test
    void invite_inDialogUsesSendReinviteWithSessionTimers() {
        CapturingRa ra = new CapturingRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false),
                new StubCx(Map.of(), Map.of()));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("c-ri", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp",
                Map.of("Session-Expires", List.of("600"), "Min-SE", List.of("90")), "to-tag"));

        var cmd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendReinvite.class).getFirst();
        assertEquals("600", cmd.headers().get("Session-Expires"));
        assertEquals("90", cmd.headers().get("Min-SE"));
    }

    @Test
    void invite_lirFail_404() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(Map.of(), Map.of(CxCodec.RESULT_CODE, "5001"));
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent invite = new SipInviteEvent("c2", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp");
        sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                et.elisa.ims.pcscf.SipRawMessages.of(invite)));
        sbb.onInvite(invite);
        assertEquals(404, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    @Test
    void register_linkDown_480() {
        CapturingRa ra = new CapturingRa();
        CxClient cx = new CxClient() {
            @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
                cb.onAnswer(CxAnswer.linkDown());
            }
        };
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(register("c-down", "sip:u@ims.lab"));
        assertEquals(480, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "TS 24.229 §5.3.1.3: the UAR cannot be completed → 480, not a local answer");
    }

    @Test
    void invite_linkDown_504() {
        CapturingRa ra = new CapturingRa();
        CxClient cx = new CxClient() {
            @Override public void lir(String impu, String dedupeKey, CxCallback cb) {
                cb.onAnswer(CxAnswer.linkDown());
            }
        };
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent invite = new SipInviteEvent("c-down2", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp");
        sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                et.elisa.ims.pcscf.SipRawMessages.of(invite)));
        sbb.onInvite(invite);
        assertEquals(504, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "HSS down → INVITE 504 at once");
    }

    /** TS 24.229 §5.3.2.2: 487 for the INVITE, and nothing goes to an S-CSCF when the answer comes after all. */
    @Test
    void cancelWhileTheLocationQueryIsPendingEndsTheInvite() throws Exception {
        CapturingRa ra = new CapturingRa();
        CxClient cx = new CxClient();
        ImsTestSupport.set(cx, "diameter", new DiameterRaBridge() {
            @Override public boolean peerReady() {
                return true;
            }
        });
        ImsTestSupport.set(cx, "hssMode", "remote");
        cx.bindDiameter(ra);
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent pending = new SipInviteEvent("c-can", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp");
        sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                et.elisa.ims.pcscf.SipRawMessages.of(pending)));
        sbb.onInvite(pending);
        String sid = ra.ofType(com.microjainslee.ra.diameter.command.SendDiameterRequest.class).getFirst().sessionId();

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipCancelEvent("c-can"), null);
        cx.onAnswer(sid, Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.SERVER_NAME, "sip:scscf@ims.lab"));

        assertEquals(List.of(487), ra.ofType(SendResponse.class).stream().map(SendResponse::statusCode).toList());
        assertEquals("INVITE", ra.ofType(SendResponse.class).getFirst().cseqMethod(),
                "RFC 3261 §9.2: the 487 answers the INVITE, not the CANCEL");
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
        assertTrue(ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).isEmpty(),
                "nothing goes to an S-CSCF when the answer comes after the CANCEL");
        assertEquals(0, cx.pendingCount());
    }

    @Test
    void retransmittedRegisterWhilePending_singleUar() throws Exception {
        CapturingRa ra = new CapturingRa();
        CxClient cx = new CxClient();
        ImsTestSupport.set(cx, "diameter", new DiameterRaBridge() {
            @Override public boolean peerReady() {
                return true;
            }

            @Override public boolean bound() {
                return true;
            }
        });
        ImsTestSupport.set(cx, "hssMode", "remote");
        cx.bindDiameter(ra);
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        SipRegisterEvent e = register("retx", "sip:u@ims.lab");

        sbb.onRegister(e);
        sbb.onRegister(e);

        assertEquals(1, ra.ofType(com.microjainslee.ra.diameter.command.SendDiameterRequest.class).size(),
                "a retransmitted REGISTER must not start a second UAR");
        String sid = ra.ofType(com.microjainslee.ra.diameter.command.SendDiameterRequest.class)
                .getFirst().sessionId();
        cx.onAnswer(sid, CxCodec.uaaAvps("sip:scscf.ims.lab"));
        assertEquals(1, ra.ofType(SendRegister.class).size());
    }

    // ── P1-30: the optional peer retarget probe is asynchronous ────────────

    @Test
    void byeWithoutConfiguredPeerProbesNothing() {
        QueueRa ra = new QueueRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), null);
        ImsTestSupport.injectRa(sbb, ra);
        AtomicInteger probes = new AtomicInteger();
        sbb.withHopProbe(uri -> {
            probes.incrementAndGet();
            return false;
        });

        sbb.onBye(new SipByeEvent("bye-default"));

        assertEquals(1, ra.count(SendBye.class), "one BYE, no peer retarget by default");
        assertEquals(0, probes.get(), "no probe without an explicitly configured peer");
    }

    @Test
    void byeWithReachablePeerSendsOneBye() throws Exception {
        QueueRa ra = new QueueRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(rolesWithPeer(), null);
        ImsTestSupport.injectRa(sbb, ra);
        CountDownLatch probed = new CountDownLatch(1);
        sbb.withHopProbe(uri -> {
            probed.countDown();
            return true;
        });

        sbb.onBye(new SipByeEvent("bye-ok"));
        assertTrue(probed.await(2, TimeUnit.SECONDS), "the probe runs");
        assertEquals(1, ra.count(SendBye.class));
        assertNull(((SendBye) ra.take(2, TimeUnit.SECONDS)).nextHopUri());
        assertNull(ra.poll(200, TimeUnit.MILLISECONDS),
                "a reachable home S-CSCF means no second BYE");
    }

    /**
     * The probe blocks until the latch is released: the event thread must return at
     * once. Fails on the old inline probe (assertTimeoutPreemptively).
     */
    @Test
    void byeProbeDoesNotBlockTheEventThread() throws Exception {
        QueueRa ra = new QueueRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(rolesWithPeer(), null);
        ImsTestSupport.injectRa(sbb, ra);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        sbb.withHopProbe(uri -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            return true;
        });

        assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> sbb.onBye(new SipByeEvent("bye-slow")),
                "onBye must not run the blocking probe on the event thread");
        assertTrue(started.await(2, TimeUnit.SECONDS), "the probe runs in the background");
        release.countDown();

        assertEquals(1, ra.count(SendBye.class), "slow but reachable peer: still one BYE");
    }

    @Test
    void byeProbeTimeoutUsesTheExplicitlyConfiguredPeer() throws Exception {
        QueueRa ra = new QueueRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(rolesWithPeer(), null);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.withHopProbe(uri -> false);   // the connect timed out / failed

        sbb.onBye(new SipByeEvent("bye-timeout"));

        SendBye first = (SendBye) ra.take(2, TimeUnit.SECONDS);
        SendBye second = (SendBye) ra.take(2, TimeUnit.SECONDS);
        assertNull(first.nextHopUri(), "the first BYE follows the dialog");
        assertEquals("sip:scscf2.ims.lab:5060", second.nextHopUri(),
                "only the configured peer, never an invented default");
    }

    private static ImsRoleFlags rolesWithPeer() {
        try {
            ImsRoleFlags roles = ImsTestSupport.roles(false, true, false, false);
            ImsTestSupport.set(roles, "scscfPeerUri", "sip:scscf2.ims.lab:5060");
            return roles;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Thread-safe command sink: the second BYE arrives from the probe's virtual thread. */
    static final class QueueRa implements RaCommandPort {
        private final BlockingQueue<OutboundCommand> commands = new LinkedBlockingQueue<>();

        @Override public void sendCommand(OutboundCommand command) {
            commands.add(command);
        }

        int count(Class<?> type) {
            return (int) commands.stream().filter(type::isInstance).count();
        }

        OutboundCommand poll(long timeout, TimeUnit unit) throws InterruptedException {
            return commands.poll(timeout, unit);
        }

        /** Next command (any non-null), or null after the timeout. */
        OutboundCommand take(long timeout, TimeUnit unit) throws InterruptedException {
            OutboundCommand c = commands.poll(timeout, unit);
            return c;
        }
    }

    static final class StubCx extends CxClient {
        final Map<Integer, String> uar;
        final Map<Integer, String> lir;
        String lirImpu;
        String uarImpi;
        String uarImpu;
        final AtomicInteger uarCalls = new AtomicInteger();
        final AtomicInteger lirCalls = new AtomicInteger();

        StubCx(Map<Integer, String> uar, Map<Integer, String> lir) {
            this.uar = uar;
            this.lir = lir;
        }

        @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
            uarCalls.incrementAndGet();
            uarImpi = impi;
            uarImpu = impu;
            cb.onAnswer(CxAnswer.answer(uar));
        }

        @Override public void lir(String impu, String dedupeKey, CxCallback cb) {
            lirCalls.incrementAndGet();
            lirImpu = impu;
            cb.onAnswer(CxAnswer.answer(lir));
        }
    }

    // ── F9 trust domain (TS 24.229 §5.3.1.2, §5.3.2.1A) ─────────────────────

    @Test
    void register_fromUntrustedPeer_403_withoutUar() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-evil", "sip:u@ims.lab", "sip:u@ims.lab", "sip:u@1",
                3600, null, null, "evil.example", 5060, "UDP"));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "TS 24.229 §5.3.1.2: REGISTER from a non trusted domain is forbidden");
        assertEquals(0, cx.uarCalls.get(), "no HSS query for an untrusted REGISTER");
        assertTrue(ra.ofType(SendRegister.class).isEmpty());
    }

    @Test
    void register_fromTrustedPeer_queriesHss() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(register("c-ok", "sip:u@ims.lab"));

        assertEquals(1, cx.uarCalls.get());
        assertTrue(ra.ofType(SendResponse.class).isEmpty());
    }

    @Test
    void register_withoutPeerAddress_failsClosed() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-nopeer", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@1", 3600));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "no source address (the RA event carries none) → cannot verify → 403");
        assertEquals(0, cx.uarCalls.get());
    }

    /** TS 24.229 §5.3.1.2: derive the IMPI from the To IMPU when there is no Authorization. */
    @Test
    void register_withoutAuthorization_impiFromToWithoutSchemePortAndParameters() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-derive", "sip:from-user@ims.lab",
                "sip:alice@ims.lab:5060;transport=TCP", "sip:from-user@1", 3600, null, null,
                "pcscf.ims.lab", 5060, "UDP"));

        assertEquals("alice@ims.lab", cx.uarImpi,
                "scheme, port number, URI parameters and To parameters removed");
        assertEquals("sip:alice@ims.lab", cx.uarImpu);
    }

    /**
     * F11: the IMPI is the Authorization "username" parameter (TS 24.229 §5.4.1.2.1 step 1),
     * not the From user part.
     */
    @Test
    void register_withAuthorization_impiIsTheUsernameNotTheFromUser() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        String auth = "Digest username=\"alice@ims.lab\", realm=\"ims.lab\", "
                + "nonce=\"n\", uri=\"sip:ims.lab\", response=\"\"";
        sbb.onRegister(new SipRegisterEvent("c-auth", "sip:spoofed@ims.lab",
                "sip:alice@ims.lab", "sip:spoofed@1", 3600, auth, null,
                "pcscf.ims.lab", 5060, "UDP"));

        assertEquals("alice@ims.lab", cx.uarImpi,
                "the private identity comes from Authorization, not from the From header field");
    }

    @Test
    void invite_fromUntrustedPeer_403_withoutLocationQuery() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx(Map.of(), CxCodec.liaAvps("sip:scscf.ims.lab"));
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
        ImsTestSupport.injectRa(sbb, ra);
        String raw = "INVITE sip:b@ims.lab SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.9.9.9:5060;branch=z9hG4bK-evil\r\n"
                + "From: <sip:a@ims.lab>;tag=1\r\nTo: <sip:b@ims.lab>\r\n"
                + "Call-ID: evil-inv\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n";
        sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(raw));

        sbb.onInvite(new SipInviteEvent("evil-inv", "sip:a@ims.lab", "sip:b@ims.lab",
                "sip:a@1", List.of(), List.of(), List.of(), "v=0", "application/sdp"));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "TS 24.229 §5.3.2.1A: request from a non trusted domain → 403");
        assertEquals(0, cx.lirCalls.get());
    }

    /** TS 24.229 §5.3.5: an untrusted subsequent request loses every P-Charging-Vector. */
    @Test
    void inDialogInvite_fromUntrustedPeer_dropsPChargingVector() {
        CapturingRa ra = new CapturingRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false),
                new StubCx(Map.of(), Map.of()));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("c-pcv", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of("SIP/2.0/UDP evil.example:5060;branch=z9hG4bK-x"), List.of(), List.of(),
                "v=0", "application/sdp",
                Map.of("P-Charging-Vector", List.of("icid-value=ue;orig-ioi=ue.net")), "to-tag"));

        var cmd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendReinvite.class).getFirst();
        org.junit.jupiter.api.Assertions.assertFalse(cmd.headers().containsKey("P-Charging-Vector"),
                "removed for a request from outside the trust domain");
    }

    @Test
    void inDialogInvite_fromTrustedPeer_keepsPChargingVector() {
        CapturingRa ra = new CapturingRa();
        IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false),
                new StubCx(Map.of(), Map.of()));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("c-pcv-ok", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of("SIP/2.0/UDP pcscf.ims.lab:5060;branch=z9hG4bK-x"), List.of(), List.of(),
                "v=0", "application/sdp",
                Map.of("P-Charging-Vector", List.of("icid-value=net;orig-ioi=ims.lab")), "to-tag"));

        var cmd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendReinvite.class).getFirst();
        assertEquals("icid-value=net;orig-ioi=ims.lab", cmd.headers().get("P-Charging-Vector"));
    }
}
