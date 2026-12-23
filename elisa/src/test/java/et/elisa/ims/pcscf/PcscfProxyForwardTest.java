package et.elisa.ims.pcscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendCancel;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import et.elisa.ims.reg.InboundSipText;
import et.elisa.ims.reg.SipProxyText;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import et.elisa.persist.ImsBinding;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P-CSCF proxy adoption (TS 24.229 §4.1, §5.2.6.3.3, §5.2.6.4.3) at the SBB boundary with a
 * recording RA command port: the received request is forwarded with {@code SendProxyRequest}
 * instead of being re-originated, and a rejected forward is relayed upstream.
 */
class PcscfProxyForwardTest {

    private static final String PCF = "sip:pcscf.ims.lab:5060";

    private static PcscfProxySbb sbb(CapturingRa ra, InboundSipText text, BindingStoreLike bindings) {
        PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                bindings == null ? null : bindings.store());
        sbb.withInboundText(text);
        ImsTestSupport.injectRa(sbb, ra);
        return sbb;
    }

    @Test
    void originatingInviteIsForwardedWithTheOriginalDialogIdentifiers() {
        CapturingRa ra = new CapturingRa();
        String raw = String.join("\r\n",
                "INVITE sip:bob@ims.lab SIP/2.0",
                "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-ue-1",
                "From: <sip:alice@ims.lab>;tag=ue-from-tag",
                "To: <sip:bob@ims.lab>",
                "Call-ID: dial-id-1@10.0.0.9",
                "CSeq: 7 INVITE",
                "Contact: <sip:alice@10.0.0.9:5060>",
                "X-Unknown-Header: kept",
                "Content-Length: 0",
                "",
                "");
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(raw),
                registered("sip:alice@10.0.0.9:5060", "sip:alice@ims.lab"));

        sbb.onInvite(new SipInviteEvent("dial-id-1@10.0.0.9", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(), "v=0", "application/sdp"));

        SendProxyRequest fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:icscf.ims.lab:5060", fwd.targetUri());
        String out = fwd.rawRequest();
        assertEquals("INVITE sip:bob@ims.lab SIP/2.0", out.lines().findFirst().orElse(""));
        assertEquals("dial-id-1@10.0.0.9", SipProxyText.header(out, "Call-ID"));
        assertEquals("<sip:alice@ims.lab>;tag=ue-from-tag", SipProxyText.header(out, "From"));
        assertEquals("<sip:bob@ims.lab>", SipProxyText.header(out, "To"));
        assertEquals("<sip:alice@10.0.0.9:5060>", SipProxyText.header(out, "Contact"));
        assertEquals("7 INVITE", SipProxyText.header(out, "CSeq"));
        assertEquals("kept", SipProxyText.header(out, "X-Unknown-Header"),
                "RFC 3261 §16.6 item 1: fields not detailed are not removed");
        assertTrue(SipProxyText.topRoute(out).contains("icscf"));
        // §16.6 item 4: exactly one Record-Route value from this proxy. The SBB inserts
        // its marked value into the raw request, so the RA must not insert a second
        // one (recordRoute=false on the command); the received request had none.
        assertEquals(1, SipProxyText.headers(out, "Record-Route").size(),
                "exactly one Record-Route header field value from this proxy");
        assertTrue(SipProxyText.headers(out, "Record-Route").stream()
                        .anyMatch(r -> r.contains(SipProxyText.PROXY_ROUTE_PARAM)),
                "RFC 3261 §16.6 item 4: the P-CSCF stays on the dialog path");
        assertFalse(fwd.recordRoute(),
                "the RA must not add a second Record-Route (§16.6 item 4, one value per proxy)");
        assertTrue(ra.ofType(SendInvite.class).isEmpty(),
                "no new dialog leg: the P-CSCF is a proxy, not a UA here");
    }

    @Test
    void terminatingInviteAlongTheRegisteredPathIsDeliveredToTheContact() {
        CapturingRa ra = new CapturingRa();
        String raw = String.join("\r\n",
                "INVITE sip:alice@172.21.0.1:5060 SIP/2.0",
                "Via: SIP/2.0/UDP 10.0.0.1:5060;branch=z9hG4bK-ss-1",
                "From: <sip:bob@ims.lab>;tag=ss-from",
                "To: <sip:alice@ims.lab>",
                "Call-ID: mt-1@10.0.0.1",
                "CSeq: 1 INVITE",
                "Route: <" + PCF + ";lr;ob>",
                "Content-Length: 0",
                "",
                "");
        // No stored flow for the contact: the next hop is the Request-URI itself, which the
        // proxy slice can serve (RFC 3261 §16.5).
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(raw), null);

        sbb.onInvite(new SipInviteEvent("mt-1@10.0.0.1", "sip:bob@ims.lab",
                "sip:alice@172.21.0.1:5060", "sip:bob@10.0.0.9", List.of(), List.of(),
                List.of("<" + PCF + ";lr;ob>"), "v=0", "application/sdp",
                Map.of("P-Called-Party-ID", List.of("<sip:alice@ims.lab>"))));

        SendProxyRequest fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:alice@172.21.0.1:5060", fwd.targetUri(),
                "RFC 5626 §3.4 / TS 24.229 §5.2.6.4.3: deliver to the registered contact");
        assertFalse(SipProxyText.topRouteIsOwn(fwd.rawRequest(), PCF),
                "RFC 3261 §16.4: our own topmost Route is removed before forwarding");
        assertEquals(1, SipProxyText.headers(fwd.rawRequest(), "Record-Route").size(),
                "exactly one Record-Route header field value from this proxy");
        assertTrue(SipProxyText.headers(fwd.rawRequest(), "Record-Route").stream()
                        .anyMatch(r -> r.contains(SipProxyText.PROXY_ROUTE_PARAM)),
                "§5.2.6.4.3 step 4: add our Record-Route on the terminating side");
        assertFalse(fwd.recordRoute(),
                "the RA must not add a second Record-Route (§16.6 item 4, one value per proxy)");
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
    }

    /**
     * The slice hands one target URI to the RA, so a stored flow different from the contact
     * cannot be expressed (Request-URI would become the flow, RFC 3261 §16.6 item 2). The hop
     * keeps the dialog path and the reason is asserted, not hidden.
     */
    @Test
    void terminatingInviteWithAStoredFlowKeepsTheDialogPath() {
        CapturingRa ra = new CapturingRa();
        ImsBinding b = new ImsBinding();
        b.impu = "sip:alice@ims.lab";
        b.contact = "sip:alice@172.21.0.1:5060";
        b.receivedHost = "192.0.2.80";
        b.receivedPort = 5060;
        b.expiresAt = Instant.now().plusSeconds(600);
        FlowBindings bindings = new FlowBindings(b);
        String raw = "INVITE sip:alice@172.21.0.1:5060 SIP/2.0\r\n"
                + "Route: <" + PCF + ";lr;ob>\r\nCall-ID: mt-flow\r\nCSeq: 1 INVITE\r\n"
                + "From: <sip:bob@ims.lab>;tag=x\r\nTo: <sip:alice@ims.lab>\r\n"
                + "Content-Length: 0\r\n\r\n";
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(raw), new BindingStoreLike(bindings));

        sbb.onInvite(new SipInviteEvent("mt-flow", "sip:bob@ims.lab", "sip:alice@172.21.0.1:5060",
                "sip:bob@10.0.0.9", List.of(), List.of(), List.of("<" + PCF + ";lr;ob>"),
                "v=0", "application/sdp", Map.of("P-Called-Party-ID", List.of("<sip:alice@ims.lab>"))));

        assertTrue(ra.ofType(SendProxyRequest.class).isEmpty());
        var inv = ra.ofType(SendInvite.class).getFirst();
        assertEquals("sip:alice@172.21.0.1:5060", inv.toUri(), "Request-URI stays the contact");
        assertTrue(inv.nextHopUri().contains("192.0.2.80"), "next hop is the stored flow");
    }

    @Test
    void inDialogByeIsForwardedWithTheRouteSet() {
        CapturingRa ra = new CapturingRa();
        String raw = String.join("\r\n",
                "BYE sip:bob@10.0.0.9:5060 SIP/2.0",
                "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-bye-1",
                "From: <sip:alice@ims.lab>;tag=ue-from-tag",
                "To: <sip:bob@ims.lab>;tag=far-to-tag",
                "Call-ID: dial-bye@10.0.0.9",
                "CSeq: 8 BYE",
                "Route: <" + PCF + ";lr;" + SipProxyText.PROXY_ROUTE_PARAM + ">, <sip:scscf.ims.lab:5060;lr>",
                // A UE has no right to assert an identity (RFC 3325 §5.1, TS 24.229 §4.4.2).
                "P-Asserted-Identity: <sip:spoofed@ims.lab>",
                "P-Preferred-Identity: <sip:spoofed@ims.lab>",
                "Content-Length: 0",
                "",
                "");
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(raw), null);

        sbb.onEvent(new SipByeEvent("dial-bye@10.0.0.9"), null);

        SendProxyRequest fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:scscf.ims.lab:5060;lr", fwd.targetUri(),
                "RFC 3261 §16.4/§16.5: next hop is the next Route value");
        // §16.12.1.1: a loose-routing hop with a Route value remaining does not change
        // the Request-URI; the received Request-URI is carried explicitly so the RA
        // sends to the next hop without replacing it (P1-58(a)).
        assertEquals("sip:bob@10.0.0.9:5060", fwd.requestUri(),
                "RFC 3261 §16.12 steps 1/3: the Request-URI is kept at a loose-routing hop");
        assertEquals("sip:scscf.ims.lab:5060;lr", SipProxyText.topRoute(fwd.rawRequest()),
                "the rest of the route set is preserved");
        assertEquals("8 BYE", SipProxyText.header(fwd.rawRequest(), "CSeq"));
        assertEquals("dial-bye@10.0.0.9", SipProxyText.header(fwd.rawRequest(), "Call-ID"));
        assertFalse(SipProxyText.hasHeader(fwd.rawRequest(), "P-Asserted-Identity"),
                "the UE-supplied P-Asserted-Identity is removed on the dialog path");
        assertFalse(SipProxyText.hasHeader(fwd.rawRequest(), "P-Preferred-Identity"));
        assertTrue(ra.ofType(SendBye.class).isEmpty(), "no dialog leg of its own");
    }

    @Test
    void proxyRejectionIsRelayedUpstreamAndNothingIsForwardedDownstream() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(SipRawMessages.invite("rej-1",
                "sip:alice@ims.lab", "sip:bob@ims.lab", "sip:alice@10.0.0.9:5060", List.of())),
                registered("sip:alice@10.0.0.9:5060", "sip:alice@ims.lab"));
        sbb.onInvite(new SipInviteEvent("rej-1", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(), "v=0", "application/sdp"));
        assertEquals(1, ra.ofType(SendProxyRequest.class).size());
        ra.commands.clear();

        // RFC 3261 §16.3 item 4 loop / item 3 Max-Forwards: the RA rejects with 482/483.
        sbb.onEvent(new SipResponseEvent("rej-1", 483, "Too Many Hops", null, null, "INVITE",
                List.of(), Map.of()), null);

        SendResponse relayed = ra.ofType(SendResponse.class).getFirst();
        assertEquals(483, relayed.statusCode());
        assertEquals("INVITE", relayed.cseqMethod());
        assertTrue(ra.ofType(SendProxyRequest.class).isEmpty(),
                "nothing is forwarded downstream after the rejection");
        assertTrue(ra.ofType(SendInvite.class).isEmpty(),
                "no B2BUA re-origination as a fallback");
        assertTrue(ra.ofType(SendCancel.class).isEmpty());
    }

    @Test
    void cancelIsForwardedWithTheBranchOfTheInvite() {
        CapturingRa ra = new CapturingRa();
        String invite = SipRawMessages.invite("can-1", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of());
        String branch = branchOf(invite);
        String cancel = SipRawMessages.cancel("can-1", "sip:bob@ims.lab", branch);
        InboundSipText text = (callId, method) -> method.equals("CANCEL") ? cancel : invite;
        PcscfProxySbb sbb = sbb(ra, text, registered("sip:alice@10.0.0.9:5060", "sip:alice@ims.lab"));

        sbb.onInvite(new SipInviteEvent("can-1", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(), "v=0", "application/sdp"));
        ra.commands.clear();

        sbb.onEvent(new SipCancelEvent("can-1"), null);

        SendProxyRequest fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:icscf.ims.lab:5060", fwd.targetUri(), "same next hop as the INVITE");
        assertEquals(branch, branchOf(fwd.rawRequest()),
                "RFC 3261 §9.1: the CANCEL keeps the branch of the request it cancels, "
                        + "which is how the RA matches the pending client transaction (§16.10)");
        assertTrue(ra.ofType(SendCancel.class).isEmpty(),
                "the RA answers the CANCEL and cancels the client transaction");
    }

    @Test
    void missingReceivedTextFailsVisiblyInsteadOfReOriginating() {
        CapturingRa ra = new CapturingRa();
        PcscfProxySbb sbb = sbb(ra, (callId, method) -> null, null);

        sbb.onInvite(new SipInviteEvent("gone-1", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@1", List.of(), List.of(), List.of(), "v=0", "application/sdp"));

        assertEquals(500, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertTrue(ra.ofType(SendInvite.class).isEmpty(), "never a silent B2BUA fallback");
    }

    /** RFC 3261 §16.5: an empty target set is answered, never sent with a null target. */
    @Test
    void missingNextHopFailsVisiblyInsteadOfForwarding() throws Exception {
        CapturingRa ra = new CapturingRa();
        var roles = ImsTestSupport.roles(true, false, false, false);
        ImsTestSupport.set(roles, "icscfUri", null);
        PcscfProxySbb sbb = new PcscfProxySbb(roles, null,
                registered("sip:alice@1", "sip:alice@ims.lab").store());
        sbb.withInboundText(SipRawMessages.text(SipRawMessages.invite("no-hop",
                "sip:alice@ims.lab", "sip:bob@ims.lab", "sip:alice@1", List.of())));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("no-hop", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@1", List.of(), List.of(), List.of(), "v=0", "application/sdp"));

        assertEquals(500, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertTrue(ra.ofType(SendProxyRequest.class).isEmpty());
    }

    @Test
    void ackOfA2xxOnAProxyDialogIsForwardedNotAnswered() {
        CapturingRa ra = new CapturingRa();
        String raw = String.join("\r\n",
                "ACK sip:bob@10.0.0.9:5060 SIP/2.0",
                "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-ack-1",
                "From: <sip:alice@ims.lab>;tag=ue-from-tag",
                "To: <sip:bob@ims.lab>;tag=far-to-tag",
                "Call-ID: dial-ack@10.0.0.9",
                "CSeq: 7 ACK",
                "Route: <" + PCF + ";lr;" + SipProxyText.PROXY_ROUTE_PARAM + ">",
                "Content-Length: 0",
                "",
                "");
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(raw), null);

        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipAckEvent("dial-ack@10.0.0.9"), null);

        // RFC 3261 §17.2.1: the ACK of a 2xx is a request of its own, §16.6 forwards it.
        SendProxyRequest fwd = ra.ofType(SendProxyRequest.class).getFirst();
        assertEquals("sip:bob@10.0.0.9:5060", fwd.targetUri());
        assertEquals("7 ACK", SipProxyText.header(fwd.rawRequest(), "CSeq"));
        assertTrue(ra.ofType(com.microjainslee.ra.sipservlet.command.SendAck.class).isEmpty(),
                "no second dialog leg");
        assertTrue(ra.ofType(SendResponse.class).isEmpty(), "an ACK is never answered");
    }

    /**
     * RFC 3261 §16.3 item 4: a request whose next hop is this proxy would loop. The proxy path
     * refuses it and the dialog relay keeps handling the message.
     */
    @Test
    void inDialogRequestWhoseNextHopIsThisProxyIsNotLooped() {
        CapturingRa ra = new CapturingRa();
        String raw = String.join("\r\n",
                "BYE sip:pcscf.ims.lab:5060 SIP/2.0",
                "Via: SIP/2.0/UDP 10.0.0.1:5060;branch=z9hG4bK-loop",
                "From: <sip:bob@ims.lab>;tag=far",
                "To: <sip:alice@ims.lab>;tag=ue",
                "Call-ID: loop-1@10.0.0.1",
                "CSeq: 2 BYE",
                "Route: <" + PCF + ";lr;" + SipProxyText.PROXY_ROUTE_PARAM + ">",
                "Content-Length: 0",
                "",
                "");
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(raw), null);

        sbb.onEvent(new SipByeEvent("loop-1@10.0.0.1"), null);

        assertTrue(ra.ofType(SendProxyRequest.class).isEmpty(), "never forward to itself");
        assertEquals(1, ra.ofType(SendBye.class).size(), "the dialog relay keeps the message");
    }

    /** A stored request of another method is never forwarded in place of the event's method. */
    @Test
    void inDialogRequestWithAStaleStoredRequestIsNotForwarded() {
        CapturingRa ra = new CapturingRa();
        String invite = "INVITE sip:bob@10.0.0.9:5060 SIP/2.0\r\n"
                + "Route: <" + PCF + ";lr;" + SipProxyText.PROXY_ROUTE_PARAM + ">\r\n"
                + "Call-ID: stale-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n";
        PcscfProxySbb sbb = sbb(ra, SipRawMessages.text(invite), null);

        sbb.onEvent(new SipByeEvent("stale-1"), null);

        assertTrue(ra.ofType(SendProxyRequest.class).isEmpty(),
                "an INVITE text must not be forwarded as a BYE");
        assertEquals(1, ra.ofType(SendBye.class).size(), "the dialog relay keeps the message");
    }

    private static String branchOf(String raw) {
        String via = SipProxyText.header(raw, "Via");
        int at = via == null ? -1 : via.indexOf("branch=");
        return at < 0 ? null : via.substring(at + "branch=".length()).split("[;,\\s]")[0];
    }

    /** A binding store that already holds the identities of one registered contact. */
    private static BindingStoreLike registered(String contact, String impu) {
        FlowBindings store = new FlowBindings(null);
        store.rememberRegisteredIdentities(contact, List.of(impu));
        return new BindingStoreLike(store);
    }

    /** Binding store that answers for one contact (no PG in a unit test). */
    record BindingStoreLike(et.elisa.ims.reg.BindingStore store) {
        BindingStoreLike(ImsBinding binding) {
            this(new FlowBindings(binding));
        }
    }

    static final class FlowBindings extends et.elisa.ims.reg.BindingStore {
        final ImsBinding binding;

        FlowBindings(ImsBinding binding) {
            this.binding = binding;
        }

        @Override
        public java.util.Optional<ImsBinding> findLive(String impu) {
            return java.util.Optional.ofNullable(binding);
        }

        @Override
        protected void applyFlowToBindings(String contact, ReceivedFlow flow) {
            // unit test — no PG; the edge proxy's own key is still kept
        }
    }
}
