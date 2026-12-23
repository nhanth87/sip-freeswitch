package et.elisa.ims.pcscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import et.elisa.ims.gm.GmSecurityMode;
import et.elisa.ims.gm.GmSecurityService;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PcscfProxySbbTest {

    @Test
    void colocated_registerDoesNot503() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, true, true, true));
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(new SipRegisterEvent("c1", "sip:a@ims.lab", "sip:a@ims.lab", "sip:a@1", 600));
        assertTrue(ra.commands.isEmpty(), "co-located P must not answer REGISTER when S owns it");
    }

    @Test
    void pOnly_registerMwForwardsToIcscfWithPath() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(new SipRegisterEvent("c1", "sip:a@ims.lab", "sip:a@ims.lab", "sip:a@1", 600));
        SendRegister reg = ra.ofType(SendRegister.class).getFirst();
        assertTrue(reg.requestUri().contains("icscf"));
        assertTrue(reg.extensionHeaders().get("Path").getFirst().contains("pcscf"));
        assertTrue(reg.extensionHeaders().get("Path").getFirst().contains(";ob"),
                "RFC 5626-lite: P-CSCF Path should mark outbound");
        assertEquals(600, reg.expires());
    }

    /** RFC 3327 §5.2: the proxy's own Path value is the topmost one. */
    @Test
    void pOnly_registerPathIsPrependedToReceivedValues() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-path", "sip:a@ims.lab", "sip:a@ims.lab", "sip:a@1",
                600, null, "<sip:upstream.ims.lab;lr>"));

        String path = ra.ofType(SendRegister.class).getFirst().extensionHeaders().get("Path").getFirst();
        assertTrue(path.startsWith("<sip:"), path);
        assertTrue(path.indexOf("pcscf.ims.lab") < path.indexOf("upstream.ims.lab"),
                "our value first, the received one after it: " + path);
    }

    /** RFC 5626 §3.4: the Path URI carries a per-flow identifier in its user portion. */
    @Test
    void pOnly_registerPathCarriesTheFlowUniqueIdentifier() {
        CapturingRa ra = new CapturingRa();
        FlowBindings bindings = new FlowBindings(null);
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c1", "sip:a@ims.lab", "sip:a@ims.lab",
                "sip:a@172.21.0.1:5060", 600, null, null, "192.0.2.80", 5060, "UDP"));

        SendRegister reg = ra.ofType(SendRegister.class).getFirst();
        String path = reg.extensionHeaders().get("Path").getFirst();
        assertTrue(path.startsWith("<sip:"), "Path is a loose route: " + path);
        assertTrue(path.contains("@pcscf.ims.lab:5060;lr;ob"),
                "identifier rides in the user portion: " + path);
        String user = path.substring("<sip:".length(), path.indexOf('@'));
        assertTrue(!user.isBlank(), "the flow identifier must not be empty: " + path);
        assertEquals("sip:a@192.0.2.80:5060;transport=udp", bindings.flowByIdentifier(user),
                "the identifier maps back to the flow it was minted for");
    }

    /**
     * TS 24.229 §5.2.2.1 step 4B + §5.2.2.2 step 1: the UE's integrity-protected value is
     * removed and the P-CSCF's own is inserted ("no" while no association exists for the
     * contact, "yes" only for a known flow carrying a challenge response).
     */
    @Test
    void integrityProtectedIsRewrittenByThePcscf() {
        String ue = "Digest username=\"a@ims.lab\", response=\"abcdef\", algorithm=AKAv1-MD5, integrity-protected=yes";
        String noFlow = PcscfProxySbb.integrityProtected(ue, false);
        assertTrue(noFlow.contains("integrity-protected=no"), noFlow);
        assertEquals(1, count(noFlow, "integrity-protected="), "exactly one value, the UE's is gone");
        assertTrue(PcscfProxySbb.integrityProtected(ue, true).contains("integrity-protected=yes"));
        org.junit.jupiter.api.Assertions.assertNull(PcscfProxySbb.integrityProtected(null, true),
                "no Authorization, nothing to rewrite");
        String digest = "Digest username=\"a\", response=\"abcdef\"";
        assertTrue(PcscfProxySbb.integrityProtected(digest, false).contains("ip-assoc-pending"),
                "§5.2.2.3 step 1 b");
        assertTrue(PcscfProxySbb.integrityProtected(digest, true).contains("ip-assoc-yes"),
                "§5.2.2.3 step 1 c");
        // §5.2.2.3 step 1a: an empty response="" is no challenge response; without an
        // IP association no integrity-protected parameter is included at all. (The lab
        // UE's initial REGISTER carries response=""; wire-proven turn 97.)
        String emptyResponse = "Digest username=\"a\", nonce=\"\", response=\"\"";
        assertFalse(PcscfProxySbb.integrityProtected(emptyResponse, false).contains("integrity-protected="),
                "§5.2.2.3 step 1a: empty response is not a challenge response");
        String emptyAka = "Digest username=\"a@ims.lab\", response=\"\", algorithm=AKAv1-MD5";
        assertTrue(PcscfProxySbb.integrityProtected(emptyAka, true).contains("integrity-protected=no"),
                "§5.2.2.2 step 1: AKA without a response is no, even on a known flow");
    }

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    /** The Mw REGISTER carries the P-CSCF's value, never the one the UE wrote. */
    @Test
    void pOnly_registerForwardsThePcscfIntegrityProtected() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-auth", "sip:a@ims.lab", "sip:a@ims.lab",
                "sip:a@172.21.0.1:5060", 3600,
                "Digest username=\"a@ims.lab\", response=\"abcdef\", algorithm=AKAv1-MD5, integrity-protected=yes", null,
                "192.0.2.80", 5060, "UDP"));

        String auth = ra.ofType(SendRegister.class).getFirst().extensionHeaders().get("Authorization").getFirst();
        assertTrue(auth.contains("integrity-protected=no"), auth);
        org.junit.jupiter.api.Assertions.assertFalse(auth.contains("integrity-protected=yes"),
                "the UE's value was removed first (§5.2.2.1 step 4B)");
    }

    @Test
    void pOnly_inviteStampsPaiAndRoutesToIcscf() {
        CapturingRa ra = new CapturingRa();
        FlowBindings bindings = new FlowBindings(null);
        // The registration context of the contact (TS 24.229 §5.2.2.1 step 4 / §5.2.6.3.1).
        bindings.rememberRegisteredIdentities("sip:a@1", List.of("sip:a@ims.lab"));
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent invite = new SipInviteEvent("c2", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp", Map.of());
        sbb.withInboundText(SipRawMessages.text(SipRawMessages.of(invite)));
        sbb.onInvite(invite);
        // TS 24.229 §4.1: the P-CSCF is a proxy; RFC 3261 §16.6 forwards the received
        // request (same Call-ID, tags, Contact), the RA adds Via and Max-Forwards.
        var fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:icscf.ims.lab:5060", fwd.targetUri());
        assertTrue(fwd.rawRequest().contains("Call-ID: c2\r\n"));
        assertTrue(fwd.rawRequest().contains("From: <sip:a@ims.lab>;tag=fromtag-c2\r\n"));
        assertTrue(fwd.rawRequest().contains("Contact: <sip:a@1>\r\n"));
        assertTrue(fwd.rawRequest().contains("P-Asserted-Identity: <sip:a@ims.lab>\r\n"),
                "§5.2.6.3.3 step 6");
        assertTrue(fwd.rawRequest().contains("Route: <sip:icscf.ims.lab:5060;lr>\r\n"),
                "§5.2.6.3.3 step 2: I-CSCF topmost Route");
        assertTrue(fwd.rawRequest().contains("P-Charging-Vector: "),
                "§5.2.6.3.3 step 7");
        assertTrue(ra.ofType(SendInvite.class).isEmpty(), "no new dialog leg at the P-CSCF");
    }

    @Test
    void pOnly_byeIsRelayedAndAnsweredByTheFarEnd() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipByeEvent("bye1"), null);
        assertEquals(1, ra.commands.size(), "no answer of its own (TS 24.229 §5.2.8.2 waits for the 2xx)");
        assertTrue(ra.commands.get(0) instanceof com.microjainslee.ra.sipservlet.command.SendBye);
        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipResponseEvent("bye1", 200, "OK", null, null, "BYE",
                List.of(), Map.of()), null);
        var ok = (com.microjainslee.ra.sipservlet.command.SendResponse) ra.commands.get(1);
        assertEquals(200, ok.statusCode());
        assertEquals("BYE", ok.cseqMethod());
    }

    /** RFC 3261 §12.2.1.1/§14 + RFC 4028 §7.4: re-INVITE on the existing dialog, timers kept. */
    @Test
    void pOnly_reInviteContinuesTheDialogWithItsHeaders() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("c-ri", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp",
                Map.of("Session-Expires", List.of("600;refresher=uac")), "to-tag"));

        var cmd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendReinvite.class).getFirst();
        assertEquals("600;refresher=uac", cmd.headers().get("Session-Expires"));
        assertTrue(ra.ofType(SendInvite.class).isEmpty(), "no second initial INVITE");
    }

    /** RFC 3261 §9/§16.10: the CANCEL is relayed; the RA answers it. */
    @Test
    void pOnly_cancelIsRelayedAndNotAnswered() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipCancelEvent("c-can"), null);

        assertEquals(1, ra.ofType(com.microjainslee.ra.sipservlet.command.SendCancel.class).size());
        assertTrue(ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class).isEmpty(),
                "the 200 to CANCEL is the RA's (§9.2)");
    }

    /** RFC 3262/3311: PRACK, UPDATE and INFO go through the w4 commands. */
    @Test
    void pOnly_prackUpdateInfoUseTheW4Commands() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipPrackEvent("c", "9", "INVITE", "v=0"), null);
        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipUpdateEvent("c", "sip:a@x", "sip:b@x", "v=0"), null);
        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipInfoEvent(
                "c", "sip:a@x", "sip:b@x", "application/dtmf-relay", "Signal=5"), null);

        assertEquals(new com.microjainslee.ra.sipservlet.command.SendPrack("c", "v=0", 9L),
                ra.commands.get(0));
        assertEquals(new com.microjainslee.ra.sipservlet.command.SendUpdate("c", "v=0"),
                ra.commands.get(1));
        assertEquals(new com.microjainslee.ra.sipservlet.command.SendInfo(
                "c", "application/dtmf-relay", "Signal=5"), ra.commands.get(2));
    }

    @Test
    void colocated_inviteDoesNotDoubleSend() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, true, true, true));
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onInvite(new SipInviteEvent("c3", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp"));
        assertTrue(ra.commands.isEmpty());
    }

    @Test
    void pOnly_mtInvite_usesStoredFlowNotPrivateContact() {
        CapturingRa ra = new CapturingRa();
        et.elisa.persist.ImsBinding b = new et.elisa.persist.ImsBinding();
        b.impu = "sip:alice@ims.lab";
        b.contact = "sip:alice@172.21.0.1:5060";
        b.receivedHost = "192.0.2.80";
        b.receivedPort = 5060;
        b.receivedTransport = "UDP";
        b.expiresAt = java.time.Instant.now().plusSeconds(600);
        FlowBindings bindings = new FlowBindings(b);
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onInvite(new SipInviteEvent("mt-nat", "sip:bob@ims.lab", "sip:alice@172.21.0.1:5060",
                "sip:bob@10.0.0.9", List.of(), List.of(), List.of(), "v=0", "application/sdp"));
        SendInvite inv = ra.ofType(SendInvite.class).getFirst();
        assertTrue(inv.nextHopUri().contains("192.0.2.80"));
        org.junit.jupiter.api.Assertions.assertFalse(inv.nextHopUri().contains("172.21.0.1"));
        org.junit.jupiter.api.Assertions.assertFalse(inv.nextHopUri().contains("icscf"));
    }

    /**
     * P1-37: the shared binding row may carry another CSCF's previous hop. The P-CSCF's
     * own flow (RFC 5626) is what reaches the UE (TS 24.229 §5.4.3.3 step 10 d).
     */
    @Test
    void mtInvite_prefersThisPcscfsOwnFlowOverTheSharedRow() {
        CapturingRa ra = new CapturingRa();
        et.elisa.persist.ImsBinding row = new et.elisa.persist.ImsBinding();
        row.impu = "sip:alice@ims.lab";
        row.contact = "sip:alice@172.21.0.1:5060";
        row.receivedHost = "172.28.10.21";   // what an S-CSCF had stored: the I-CSCF hop
        row.receivedPort = 5060;
        row.expiresAt = java.time.Instant.now().plusSeconds(600);
        FlowBindings bindings = new FlowBindings(row);
        bindings.rememberFlow(row.contact, "192.0.2.80", 5060, "UDP"); // this P-CSCF's flow
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("mt-own-flow", "sip:bob@ims.lab", "sip:alice@172.21.0.1:5060",
                "sip:bob@10.0.0.9", List.of(), List.of(),
                List.of("<sip:pcscf.ims.lab:5060;lr;ob>"), "v=0", "application/sdp",
                Map.of("P-Called-Party-ID", List.of("<sip:alice@ims.lab>"))));

        SendInvite inv = ra.ofType(SendInvite.class).getFirst();
        assertTrue(inv.nextHopUri().contains("192.0.2.80"), "own flow wins: " + inv.nextHopUri());
        org.junit.jupiter.api.Assertions.assertFalse(inv.nextHopUri().contains("172.28.10.21"),
                "not the stored previous hop: " + inv.nextHopUri());
    }

    @Test
    void mtInvite_ownPathRoute_goesToUeWithoutAddingItself() {
        CapturingRa ra = new CapturingRa();
        et.elisa.persist.ImsBinding b = new et.elisa.persist.ImsBinding();
        b.impu = "sip:alice@ims.lab";
        b.contact = "sip:alice@172.21.0.1:5060";
        b.receivedHost = "192.0.2.80";
        b.receivedPort = 5060;
        b.expiresAt = java.time.Instant.now().plusSeconds(600);
        FlowBindings bindings = new FlowBindings(b);
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("mt-path", "sip:bob@ims.lab", "sip:alice@172.21.0.1:5060",
                "sip:bob@10.0.0.9", List.of(), List.of(),
                List.of("<sip:pcscf.ims.lab:5060;lr;ob>"), "v=0", "application/sdp",
                Map.of("P-Called-Party-ID", List.of("<sip:alice@ims.lab>"))));

        SendInvite inv = ra.ofType(SendInvite.class).getFirst();
        assertEquals("sip:alice@172.21.0.1:5060", inv.toUri());
        assertTrue(inv.nextHopUri().contains("192.0.2.80"), "route to the stored flow of the UE");
        org.junit.jupiter.api.Assertions.assertFalse(inv.extensionHeaders().containsKey("Route"),
                "TS 24.229 §5.2.6.4.3: do not add itself as if the UE had sent the request");
        org.junit.jupiter.api.Assertions.assertFalse(
                inv.extensionHeaders().containsKey("P-Asserted-Identity"));
    }

    @Test
    void mtInvite_ignoresAStoredFlowThatPointsAtThisPcscf() {
        CapturingRa ra = new CapturingRa();
        et.elisa.persist.ImsBinding b = new et.elisa.persist.ImsBinding();
        b.impu = "sip:alice@ims.lab";
        b.contact = "sip:alice@172.21.0.1:5060";
        b.receivedHost = "pcscf.ims.lab";
        b.receivedPort = 5060;
        b.expiresAt = java.time.Instant.now().plusSeconds(600);
        FlowBindings bindings = new FlowBindings(b);
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent mt = new SipInviteEvent("mt-loop", "sip:bob@ims.lab", "sip:alice@172.21.0.1:5060",
                "sip:bob@10.0.0.9", List.of(), List.of(),
                List.of("<sip:pcscf.ims.lab:5060;lr;ob>"), "v=0", "application/sdp",
                Map.of("P-Called-Party-ID", List.of("<sip:alice@ims.lab>")));
        sbb.withInboundText(SipRawMessages.text(SipRawMessages.of(mt)));
        sbb.onInvite(mt);

        // The flow is this P-CSCF itself: the next hop is the Request-URI, which the proxy
        // slice can serve (target == Request-URI, RFC 3261 §16.6 items 2 and 7).
        var fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:alice@172.21.0.1:5060", fwd.targetUri(),
                "a flow that is this P-CSCF itself is a loop: fall back to the Request-URI");
        assertTrue(fwd.rawRequest().startsWith("INVITE sip:alice@172.21.0.1:5060 SIP/2.0\r\n"));
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
    }

    /** RFC 5626 §3.4: a terminating request routed to the identifier resolves to its own flow. */
    @Test
    void mtInvite_resolvesThePathIdentifierToItsOwnFlow() {
        CapturingRa ra = new CapturingRa();
        FlowBindings bindings = new FlowBindings(null); // no binding row: only the identifier resolves
        String token = bindings.rememberFlow("sip:alice@172.21.0.1:5060", "192.0.2.80", 5060, "UDP");
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, bindings);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("mt-tok", "sip:bob@ims.lab", "sip:alice@172.21.0.1:5060",
                "sip:bob@10.0.0.9", List.of(), List.of(),
                List.of("<sip:" + token + "@pcscf.ims.lab:5060;lr;ob>"), "v=0", "application/sdp",
                Map.of("P-Called-Party-ID", List.of("<sip:alice@ims.lab>"))));

        SendInvite inv = ra.ofType(SendInvite.class).getFirst();
        assertTrue(inv.nextHopUri().contains("192.0.2.80"),
                "the identifier resolves to its own flow: " + inv.nextHopUri());
    }

    // ── Gm IPsec sec-agree (TS 24.229 §5.2.2.2, RFC 3329, TS 33.203 clause 7) ──

    private static final String SECURE_CLIENT =
            "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=esp;mod=trans"
                    + ";spi-c=287454020;spi-s=382349941;port-c=37624;port-s=37625";

    private static SipRegisterEvent gmRegister(String callId, List<String> securityClient,
                                              List<String> securityVerify, List<String> require) {
        return new SipRegisterEvent(callId, "sip:impi@ims.lab", "sip:impi@ims.lab",
                "sip:ue@192.0.2.80:5060", 3600, null, null, "192.0.2.80", 5060, "UDP",
                require, List.of(), securityClient, securityVerify, null, null, null, null, null);
    }

    private static PcscfProxySbb gmSbb(GmSecurityMode mode, CapturingRa ra) {
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                null, null, new GmSecurityService(mode, null));
        ImsTestSupport.injectRa(sbb, ra);
        return sbb;
    }

    @Test
    void gmRequired_registerWithoutSecurityClientIs421() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = gmSbb(GmSecurityMode.REQUIRED, ra);

        sbb.onRegister(gmRegister("gm-1", List.of(), List.of(), List.of()));

        var resp = ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class).getFirst();
        assertEquals(421, resp.statusCode(), "RFC 3329 §2.3.2");
        assertTrue(resp.headers().get("Security-Server").contains("ipsec-3gpp"));
        assertEquals("sec-agree", resp.headers().get("Require"));
        assertTrue(ra.ofType(SendRegister.class).isEmpty(), "not forwarded");
    }

    @Test
    void gmClientRegisterForwardsWithoutSecAgreeRequire() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = gmSbb(GmSecurityMode.REQUIRED, ra);

        sbb.onRegister(gmRegister("gm-2", List.of(SECURE_CLIENT), List.of(),
                List.of("sec-agree", "path")));

        SendRegister reg = ra.ofType(SendRegister.class).getFirst();
        assertEquals(List.of("path"), reg.extensionHeaders().get("Require"),
                "RFC 3329 §2.3.1: sec-agree is removed once the agreement is handled");
        assertFalse(reg.extensionHeaders().containsKey("Security-Client"),
                "TS 24.229 §5.2.2.2 step 2a: the P-CSCF removes and stores it");
    }

    @Test
    void gm401RelayInjectsSecurityServer() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = gmSbb(GmSecurityMode.REQUIRED, ra);
        sbb.onRegister(gmRegister("gm-3", List.of(SECURE_CLIENT), List.of(), List.of("sec-agree")));

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipResponseEvent("gm-3", 401,
                "Unauthorized", null, null, "REGISTER", List.of(),
                Map.of("WWW-Authenticate", "Digest realm=\"ims.lab\", nonce=\"abc\"")), null);

        var resp = ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class).getFirst();
        assertEquals(401, resp.statusCode());
        assertTrue(resp.headers().get("Security-Server")
                .startsWith("ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc"));
        assertEquals("Digest realm=\"ims.lab\", nonce=\"abc\"", resp.headers().get("WWW-Authenticate"));
    }

    @Test
    void gm401RemovesCkAndIkBeforeTheUe() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = gmSbb(GmSecurityMode.REQUIRED, ra);
        sbb.onRegister(gmRegister("gm-4", List.of(SECURE_CLIENT), List.of(), List.of("sec-agree")));

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipResponseEvent("gm-4", 401,
                "Unauthorized", null, null, "REGISTER", List.of(),
                Map.of("WWW-Authenticate",
                        "Digest realm=\"ims.lab\", nonce=\"abc\", ck=\"0011\", ik=\"2233\"")), null);

        String www = ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class)
                .getFirst().headers().get("WWW-Authenticate");
        assertFalse(www.contains("ck="), www);
        assertFalse(www.contains("ik="), www);
        assertTrue(www.contains("nonce=\"abc\""), www);
        assertTrue(PcscfProxySbb.removeCkIk(new java.util.LinkedHashMap<>(
                Map.of("WWW-Authenticate", "Digest realm=\"x\", ck=a, ik=b"))));
    }

    /** sf.ims.gm.security=off must keep the pre-Gm REGISTER behaviour byte for byte. */
    @Test
    void gmOff_isByteIdenticalToNoGmService() {
        SipRegisterEvent event = gmRegister("gm-5", List.of(SECURE_CLIENT), List.of(),
                List.of("sec-agree", "path"));

        CapturingRa baseline = new CapturingRa();
        PcscfProxySbb plain = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false));
        ImsTestSupport.injectRa(plain, baseline);
        plain.onRegister(event);

        CapturingRa off = new CapturingRa();
        gmSbb(GmSecurityMode.OFF, off).onRegister(event);

        assertEquals(baseline.ofType(SendRegister.class).getFirst(),
                off.ofType(SendRegister.class).getFirst(),
                "off: same command, same Require (sec-agree kept), no Security header");
    }

    @Test
    void gmVerifyMismatchIs494AndNotForwarded() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = gmSbb(GmSecurityMode.REQUIRED, ra);
        sbb.onRegister(gmRegister("gm-6", List.of(SECURE_CLIENT), List.of(), List.of("sec-agree")));
        ra.commands.clear();

        sbb.onRegister(gmRegister("gm-6", List.of(SECURE_CLIENT),
                List.of("ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=1;spi-s=2;port-c=3;port-s=4"),
                List.of("sec-agree")));

        var resp = ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class).getFirst();
        assertEquals(494, resp.statusCode());
        assertTrue(ra.ofType(SendRegister.class).isEmpty());
    }

    @Test
    void gmValidVerifyWithoutKeysIs500AndNotForwarded() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = gmSbb(GmSecurityMode.REQUIRED, ra);
        sbb.onRegister(gmRegister("gm-7", List.of(SECURE_CLIENT), List.of(), List.of("sec-agree")));

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipResponseEvent("gm-7", 401,
                "Unauthorized", null, null, "REGISTER", List.of(), Map.of()), null);
        // The real Security-Server carries our random SPIs/ports: mirror the stored one.
        var challenge = ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class).getFirst();
        String server = challenge.headers().get("Security-Server");
        ra.commands.clear();

        sbb.onRegister(gmRegister("gm-7", List.of(SECURE_CLIENT), List.of(server),
                List.of("sec-agree")));

        var resp = ra.ofType(com.microjainslee.ra.sipservlet.command.SendResponse.class).getFirst();
        assertEquals(500, resp.statusCode(), "no CK/IK from the RA: never a silent success");
        assertTrue(ra.ofType(SendRegister.class).isEmpty(), "the S-CSCF never sees a successful REGISTER");
    }

    static final class FlowBindings extends et.elisa.ims.reg.BindingStore {
        final et.elisa.persist.ImsBinding binding;

        FlowBindings(et.elisa.persist.ImsBinding binding) {
            this.binding = binding;
        }

        @Override
        public java.util.Optional<et.elisa.persist.ImsBinding> findLive(String impu) {
            return java.util.Optional.ofNullable(binding);
        }

        @Override
        protected void applyFlowToBindings(String contact, ReceivedFlow flow) {
            // unit test — no PG; the edge proxy's own key is still kept
        }
    }
}
