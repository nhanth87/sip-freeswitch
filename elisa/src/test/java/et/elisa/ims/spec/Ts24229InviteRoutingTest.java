package et.elisa.ims.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import et.elisa.cmp.DialogCmpPersistence;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.icscf.IcscfRoutingSbb;
import et.elisa.ims.pcscf.PcscfProxySbb;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.ims.scscf.IscAsRouter;
import et.elisa.ims.scscf.ScscfInviteSbb;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import et.elisa.persist.ImsBinding;
import et.elisa.persist.ImsSubscriber;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * TS 24.229 Gm/Mw INVITE routing — P/I/S CSCF, PAI, ISC, MT via Path/contact.
 */
class Ts24229InviteRoutingTest {

    @Nested
    @DisplayName("P-CSCF (Gm)")
    class Pcscf {

        /**
         * A successful REGISTER as the P-CSCF sees it: the request, then the 200 (OK) with the
         * P-Associated-URI list of TS 24.229 §5.2.2.1 step 4. Only that answer makes an
         * identity assertable for the contact.
         */
        static void registerOk(PcscfProxySbb sbb, CapturingRa ra, String contact, String impu) {
            String callId = "reg-" + contact;
            sbb.onEvent(new SipRegisterEvent(callId, impu, impu, contact, 3600), null);
            sbb.onEvent(new SipResponseEvent(callId, 200, "OK", null, null, "REGISTER",
                    List.of(), Map.of("P-Associated-URI", "<" + impu + ">")), null);
            ra.commands.clear();
        }

        @Test
        void pOnly_moInvite_stampsPaiAndRouteToIcscf() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            registerOk(sbb, ra, "sip:a@ims.lab", "sip:a@ims.lab");
            SipInviteEvent e = invite("c1", "sip:a@ims.lab", "sip:b@ims.lab");
            sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                    et.elisa.ims.pcscf.SipRawMessages.of(e)));
            sbb.onEvent(e, null);
            // TS 24.229 §4.1: the P-CSCF is a proxy; the received request is forwarded
            // (RFC 3261 §16.6), not re-originated with a new leg.
            var fwd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).getFirst();
            assertEquals("sip:icscf.ims.lab:5060", fwd.targetUri());
            assertEquals("sip:b@ims.lab",
                    et.elisa.ims.reg.SipProxyText.requestUri(fwd.rawRequest()));
            assertEquals("<sip:a@ims.lab>",
                    et.elisa.ims.reg.SipProxyText.header(fwd.rawRequest(), "P-Asserted-Identity"));
            assertTrue(et.elisa.ims.reg.SipProxyText.topRoute(fwd.rawRequest()).contains("icscf"));
            assertTrue(ra.ofType(SendInvite.class).isEmpty());
        }

        /**
         * F2 / P1-31: the P-CSCF asserts the originator of the registration, never the From of
         * the request (TS 24.229 §5.2.6.3.1 NOTE 3, TS 33.203 §Q.2 NOTE 1), and a
         * P-Asserted-Identity or P-Preferred-Identity the UE wrote is removed.
         */
        @Test
        void pOnly_invitePaiComesFromTheRegistrationNotFromTheUe() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            registerOk(sbb, ra, "sip:a@ims.lab", "sip:a@ims.lab");
            // The From is not the registered user; the Contact is the registered one.
            SipInviteEvent e = new SipInviteEvent("c-spoof", "sip:spoofed@ims.lab", "sip:b@ims.lab",
                    "sip:a@ims.lab", List.of(), List.of(), List.of(), "v=0", "application/sdp");
            // P1-31: two P-Asserted-Identity values and one P-Preferred-Identity, all the UE's.
            String raw = et.elisa.ims.pcscf.SipRawMessages.of(e)
                    .replace("Content-Type:", "P-Asserted-Identity: <sip:spoofed@ims.lab>\r\n"
                            + "P-Asserted-Identity: <sip:second@ims.lab>\r\n"
                            + "P-Preferred-Identity: <sip:spoofed@ims.lab>\r\nContent-Type:");
            sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(raw));

            sbb.onEvent(e, null);

            var fwd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).getFirst();
            assertEquals(List.of("<sip:a@ims.lab>"),
                    et.elisa.ims.reg.SipProxyText.headers(fwd.rawRequest(), "P-Asserted-Identity"),
                    "exactly one P-Asserted-Identity: the registered identity of the contact, "
                            + "not the From of the request and not the UE's duplicated values");
            assertFalse(et.elisa.ims.reg.SipProxyText.hasHeader(fwd.rawRequest(), "P-Preferred-Identity"),
                    "§5.2.6.3.3 step 6: the UE's P-Preferred-Identity is removed");
        }

        /** No registration context: no identity may be asserted, the request is not forwarded. */
        @Test
        void pOnly_inviteWithoutARegistration_failsClosed() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            SipInviteEvent e = invite("c-noreg", "sip:a@ims.lab", "sip:b@ims.lab");
            sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                    et.elisa.ims.pcscf.SipRawMessages.of(e)));

            sbb.onEvent(e, null);

            assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
            assertTrue(ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).isEmpty(),
                    "no P-Asserted-Identity, no forward");
        }

        @Test
        void pOnly_preservesExistingPani() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            registerOk(sbb, ra, "sip:a@1", "sip:a@ims.lab");
            Map<String, List<String>> ims = Map.of(
                    "P-Access-Network-Info", List.of("3GPP-E-UTRAN;utran-cell-id-3gpp=..."));
            SipInviteEvent e = new SipInviteEvent("c1", "sip:a@ims.lab", "sip:b@ims.lab", "sip:a@1",
                    List.of(), List.of(), List.of(), "v=0", "application/sdp", ims);
            sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                    et.elisa.ims.pcscf.SipRawMessages.of(e)));
            sbb.onEvent(e, null);
            var fwd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).getFirst();
            assertTrue(et.elisa.ims.reg.SipProxyText.hasHeader(fwd.rawRequest(), "P-Asserted-Identity"));
            assertEquals("3GPP-E-UTRAN;utran-cell-id-3gpp=...",
                    et.elisa.ims.reg.SipProxyText.header(fwd.rawRequest(), "P-Access-Network-Info"),
                    "TS 24.229: P-CSCF must preserve P-Access-Network-Info toward core");
        }

        @Test
        void colocated_doesNotAnswerRegisterOrInvite() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, true, true, true));
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(new SipRegisterEvent("r", "sip:a@ims.lab", "sip:a@ims.lab", "sip:a@1", 600), null);
            sbb.onEvent(invite("i", "sip:a@ims.lab", "sip:b@ims.lab"), null);
            assertTrue(ra.commands.isEmpty());
        }

        @Test
        void pOnly_responsePassthrough() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(new SipResponseEvent("c1", 183, "Session Progress", "v=0", "application/sdp", List.of()), null);
            assertEquals(183, ra.ofType(SendResponse.class).getFirst().statusCode());
        }

        @Test
        void pOnly_401_relaysWwwAuthenticate() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            Map<String, String> www = Map.of("WWW-Authenticate",
                    "Digest realm=\"ims.lab\", nonce=\"n1\", algorithm=MD5, qop=\"auth\"");
            sbb.onEvent(new SipResponseEvent("r1", 401, "Unauthorized", null, null, List.of(), www), null);
            SendResponse r = ra.ofType(SendResponse.class).getFirst();
            assertEquals(401, r.statusCode());
            assertTrue(r.headers().get("WWW-Authenticate").contains("algorithm=MD5"));
        }

        @Test
        void pOnly_200WithSdp_forwardsOfferAnswer() {
            CapturingRa ra = new CapturingRa();
            PcscfProxySbb sbb = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null,
                new MemoryBindings());
            ImsTestSupport.injectRa(sbb, ra);
            String sdp = "v=0\r\nm=audio 4000 RTP/AVP 9\r\na=rtpmap:9 G722/8000";
            sbb.onEvent(new SipResponseEvent("c-hd", 200, "OK", sdp, "application/sdp", List.of()), null);
            assertEquals(sdp, ra.ofType(SendResponse.class).getFirst().sdp());
        }
    }

    @Nested
    @DisplayName("I-CSCF (Cx UAR/LIR)")
    class Icscf {

        @Test
        void mtInvite_lirOk_forwardsToHomeScscf() {
            CapturingRa ra = new CapturingRa();
            StubCx cx = new StubCx(Map.of(), CxCodec.liaAvps("sip:scscf-home.ims.lab:5060"));
            IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
            ImsTestSupport.injectRa(sbb, ra);
            SipInviteEvent e = invite("mt1", "sip:ext@other", "sip:bob@ims.lab");
            sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                    et.elisa.ims.pcscf.SipRawMessages.of(e)));
            sbb.onEvent(e, null);
            var fwd = ra.ofType(com.microjainslee.ra.sipservlet.command.SendProxyRequest.class).getFirst();
            assertEquals("sip:bob@ims.lab",
                    et.elisa.ims.reg.SipProxyText.requestUri(fwd.rawRequest()));
            assertEquals("sip:scscf-home.ims.lab:5060", fwd.targetUri());
            assertTrue(ra.ofType(SendInvite.class).isEmpty());
        }

        @Test
        void mtInvite_lirMissingUser_404() {
            CapturingRa ra = new CapturingRa();
            StubCx cx = new StubCx(Map.of(), Map.of(CxCodec.RESULT_CODE, "5001"));
            IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
            ImsTestSupport.injectRa(sbb, ra);
            SipInviteEvent e = invite("mt2", "sip:ext@other", "sip:unknown@ims.lab");
            sbb.withInboundText(et.elisa.ims.pcscf.SipRawMessages.text(
                    et.elisa.ims.pcscf.SipRawMessages.of(e)));
            sbb.onEvent(e, null);
            assertEquals(404, ra.ofType(SendResponse.class).getFirst().statusCode());
        }

        @Test
        void iOnly_401_relaysWwwAuthenticate() {
            CapturingRa ra = new CapturingRa();
            IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), new StubCx(Map.of(), Map.of()));
            ImsTestSupport.injectRa(sbb, ra);
            Map<String, String> www = Map.of("WWW-Authenticate",
                    "Digest realm=\"ims.lab\", nonce=\"n1\", algorithm=MD5, qop=\"auth\"");
            sbb.onEvent(new SipResponseEvent("r1", 401, "Unauthorized", null, null, List.of(), www), null);
            SendResponse r = ra.ofType(SendResponse.class).getFirst();
            assertEquals(401, r.statusCode());
            assertTrue(r.headers().get("WWW-Authenticate").contains("algorithm=MD5"));
        }

        @Test
        void register_uarOk_iOnly_forwardsMwRegisterToScscf() {
            CapturingRa ra = new CapturingRa();
            StubCx cx = new StubCx(CxCodec.uaaAvps("sip:scscf.ims.lab"), Map.of());
            IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, false, false), cx);
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(new SipRegisterEvent("r1", "sip:a@ims.lab", "sip:a@ims.lab", "sip:a@1", 3600,
                    null, null, "pcscf.ims.lab", 5060, "UDP"), null);
            assertTrue(ra.ofType(SendResponse.class).isEmpty(), "I-only must not answer REGISTER after UAR OK");
            SendRegister fwd = ra.ofType(SendRegister.class).getFirst();
            assertEquals("sip:scscf.ims.lab", fwd.requestUri());
            assertEquals("r1", fwd.callId());
        }

        @Test
        void colocated_invite_doesNotDoubleForward() {
            CapturingRa ra = new CapturingRa();
            StubCx cx = new StubCx(Map.of(), CxCodec.liaAvps("sip:scscf.ims.lab"));
            IcscfRoutingSbb sbb = new IcscfRoutingSbb(ImsTestSupport.roles(false, true, true, false), cx);
            ImsTestSupport.injectRa(sbb, ra);
            SipInviteEvent fromTrustedPeer = new SipInviteEvent("c", "sip:a@ims.lab", "sip:b@ims.lab",
                    "sip:a@1", List.of("SIP/2.0/UDP pcscf.ims.lab:5060;branch=z9hG4bK-c"),
                    List.of(), List.of(), "v=0", "application/sdp");
            sbb.onEvent(fromTrustedPeer, null);
            assertTrue(ra.ofType(SendInvite.class).isEmpty(),
                    "co-located S owns INVITE — I must not SendInvite");
        }
    }

    @Nested
    @DisplayName("S-CSCF session (ISC / MT)")
    class Scscf {

        @Test
        void moInvite_defaultIfc_routesToAsWithPaiAndRoute() {
            CapturingRa ra = new CapturingRa();
            IscAsRouter isc = router("sip:as@127.0.0.1:5062");
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    isc, new EmptyBindings(), new DialogCmpPersistence().withoutPg(),
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            // The P-CSCF asserted the originator; the S-CSCF forwards that value.
            sbb.onEvent(invite("mo1", "sip:alice@ims.lab", "sip:bob@ims.lab",
                    Map.of("P-Asserted-Identity", List.of("sip:asserted@ims.lab"))), null);

            SendInvite inv = ra.ofType(SendInvite.class).getFirst();
            assertEquals("sip:bob@ims.lab", inv.toUri(),
                    "TS 24.229 §5.4.3.2 step 5a: the Request-URI stays the callee");
            assertEquals("sip:as@127.0.0.1:5062", inv.nextHopUri());
            assertEquals("sip:asserted@ims.lab",
                    inv.extensionHeaders().get("P-Asserted-Identity").getFirst(),
                    "the received P-Asserted-Identity, never one minted from From");
            List<String> routes = inv.extensionHeaders().get("Route");
            assertEquals(2, routes.size(), "AS topmost, then the S-CSCF URI with the ODi token");
            assertTrue(routes.get(0).contains("as@127.0.0.1"));
            assertTrue(routes.get(1).contains("scscf.ims.lab"));
            assertTrue(AsDialogRegistry.isToken(AsDialogRegistry.userOf(routes.get(1))),
                    "128-bit token in the user part of the S-CSCF URI");
            assertEquals("mo1", inv.extensionHeaders().get("X-Elisa-Sip-Call-Id").getFirst());
        }

        @Test
        void bye_isRelayedAndAnsweredByTheFarEnd() {
            CapturingRa ra = new CapturingRa();
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    router("sip:1000@freeswitch:5060"), new EmptyBindings(),
                    new DialogCmpPersistence().withoutPg(),
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);
            // A BYE is in-dialog (RFC 3261 §12.2.2): set the dialog up first.
            sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipInviteEvent(
                    "bye-fs", "sip:alice@ims.lab", "sip:1000@ims.lab", "sip:alice@10.0.0.9:5060",
                    java.util.List.of(), java.util.List.of(), java.util.List.of(), "v=0", "application/sdp",
                    java.util.Map.of()), null);
            ra.commands.clear();
            sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipByeEvent("bye-fs"), null);
            assertEquals(1, ra.commands.size(), "the 200 comes from the far end (TS 24.229 §5.4.5.2)");
            assertTrue(ra.commands.get(0) instanceof com.microjainslee.ra.sipservlet.command.SendBye);
            sbb.onEvent(new SipResponseEvent("bye-fs", 200, "OK", null, null, "BYE", List.of(), Map.of()), null);
            assertEquals(200, ((SendResponse) ra.commands.get(1)).statusCode());
        }

        @Test
        void moInvite_ifcSkipAs_mustNotStillForceAsUri() {
            CapturingRa ra = new CapturingRa();
            IscAsRouter isc = router("sip:as@127.0.0.1:5062");
            StubHss hss = new StubHss();
            hss.ifcByImpu.put("sip:alice@ims.lab", "{\"skip\":true}");
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    isc, new EmptyBindings(), new DialogCmpPersistence().withoutPg(),
                    null, hss, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mo-skip", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);

            SendInvite inv = ra.ofType(SendInvite.class).getFirst();
            assertFalse(inv.toUri().contains("as@127.0.0.1"),
                    "BUG: shouldInvokeAs(false) still targets isc.asUri() — iFC skip is a no-op");
            assertEquals("sip:bob@ims.lab", inv.toUri());
        }

        @Test
        void mtInvite_fromAs_routesToRegisteredContactThroughPath() {
            CapturingRa ra = new CapturingRa();
            ImsBinding b = new ImsBinding();
            b.impu = "sip:bob@ims.lab";
            b.contact = "sip:bob@10.0.0.9:5060";
            b.expiresAt = Instant.now().plusSeconds(600);
            b.pathHeader = "<sip:pcscf;lr>";
            LiveBindings bindings = new LiveBindings(b);
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    router("sip:as@fs"), bindings, new DialogCmpPersistence().withoutPg(),
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mt", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);
            String odi = odiRoute(ra);
            sbb.onEvent(returned("mt", "sip:alice@ims.lab", "sip:bob@ims.lab", odi), null);

            SendInvite term = ra.ofType(SendInvite.class).get(1);
            assertEquals("sip:bob@10.0.0.9:5060", term.toUri(),
                    "TS 24.229 §5.4.3.3 step 10 b: Request-URI = registered Contact");
            assertEquals(List.of("<sip:pcscf;lr>"), term.extensionHeaders().get("Route"),
                    "step 10 d: Route = Path saved at registration");
            assertEquals("sip:pcscf;lr", term.nextHopUri(), "next hop = topmost Path URI");
            assertFalse(term.extensionHeaders().getOrDefault("Route", List.of()).stream()
                    .anyMatch(r -> r.contains("as@fs")), "no second AS visit");
        }

        @Test
        void mtInvite_routesThroughPath_notDirectToUeFlow() {
            CapturingRa ra = new CapturingRa();
            ImsBinding b = new ImsBinding();
            b.impu = "sip:alice@ims.lab";
            b.contact = "sip:alice@172.21.0.1:5060";
            b.receivedHost = "192.0.2.80";
            b.receivedPort = 5060;
            b.receivedTransport = "UDP";
            b.expiresAt = Instant.now().plusSeconds(600);
            b.pathHeader = "<sip:pcscf.ims.lab:5060;lr;ob>";
            LiveBindings bindings = new LiveBindings(b);
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    router("sip:as@fs"), bindings, new DialogCmpPersistence().withoutPg(),
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mt-nat", "sip:bob@ims.lab", "sip:alice@ims.lab"), null);
            sbb.onEvent(returned("mt-nat", "sip:bob@ims.lab", "sip:alice@ims.lab", odiRoute(ra)), null);

            SendInvite term = ra.ofType(SendInvite.class).get(1);
            assertEquals("sip:alice@172.21.0.1:5060", term.toUri(), "Request-URI stays registered Contact");
            assertEquals("sip:pcscf.ims.lab:5060;lr;ob", term.nextHopUri(),
                    "MT next hop is the P-CSCF Path, never the UE's private flow");
            assertFalse(term.nextHopUri().contains("192.0.2.80"),
                    "the direct-to-UE shortcut is gone from the S-CSCF");
        }

        @Test
        void mtInvite_bareUserMatchesRegisteredImpu() {
            CapturingRa ra = new CapturingRa();
            ImsBinding b = new ImsBinding();
            b.impu = "sip:bob@ims.lab";
            b.contact = "sip:bob@10.0.0.9:5060";
            b.expiresAt = Instant.now().plusSeconds(600);
            MatchingBindings bindings = new MatchingBindings(b);
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    router("sip:as@fs"), bindings, new DialogCmpPersistence().withoutPg(),
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(invite("mt-bare", "sip:alice@ims.lab", "sip:bob@10.0.0.1"), null);
            sbb.onEvent(returned("mt-bare", "sip:alice@ims.lab", "sip:bob@10.0.0.1", odiRoute(ra)), null);
            assertEquals("sip:bob@10.0.0.9:5060", ra.ofType(SendInvite.class).get(1).toUri());
        }

        @Test
        void moInvite_knownUnregisteredCallee_480() {
            CapturingRa ra = new CapturingRa();
            StubHss hss = new StubHss();
            ImsSubscriber bob = new ImsSubscriber();
            bob.impu = "sip:bob@ims.lab";
            bob.ifcJson = "{\"skip\":true}";
            hss.ifcByImpu.put("sip:bob@ims.lab", bob.ifcJson);
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    router("sip:as@fs"), new EmptyBindings(), new DialogCmpPersistence().withoutPg(),
                    null, hss, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(invite("unreg", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);
            sbb.onEvent(returned("unreg", "sip:alice@ims.lab", "sip:bob@ims.lab", odiRoute(ra)), null);
            assertEquals(480, ra.ofType(SendResponse.class).getFirst().statusCode());
        }

        @Test
        void mt200WithSdp_updatesOfferAnswer() {
            CapturingRa ra = new CapturingRa();
            DialogCmpPersistence store = new DialogCmpPersistence().withoutPg();
            ImsBinding b = new ImsBinding();
            b.impu = "sip:bob@ims.lab";
            b.contact = "sip:bob@10.0.0.9:5060";
            b.expiresAt = Instant.now().plusSeconds(600);
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    router("sip:as@fs"), new LiveBindings(b), store,
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(invite("hd1", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);
            String answer = "v=0\r\nm=audio 4000 RTP/AVP 9 0\r\na=rtpmap:9 G722/8000";
            sbb.onEvent(new SipResponseEvent("hd1", 200, "OK", answer, "application/sdp", List.of()), null);
            assertEquals(answer, ra.ofType(SendResponse.class).getFirst().sdp());
        }

        @Test
        void provisional183_forwardedAndCmpEarly() {
            CapturingRa ra = new CapturingRa();
            DialogCmpPersistence store = new DialogCmpPersistence().withoutPg();
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    router("sip:as@fs"), new EmptyBindings(), store,
                    null, null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);
            sbb.onEvent(invite("early", "sip:a@ims.lab", "sip:b@ims.lab"), null);
            sbb.onEvent(new SipResponseEvent("early", 183, "Session Progress", "v=0", "application/sdp", List.of()), null);
            assertEquals(183, ra.ofType(SendResponse.class).getFirst().statusCode());
            assertEquals("EARLY", sbb.getDialogState());
        }

        @Test
        void remote_unregisteredOriginator_403() {
            CapturingRa ra = new CapturingRa();
            CxUserDataStore profiles = new CxUserDataStore()
                    .shareMemory(new java.util.concurrent.ConcurrentHashMap<>());
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    router("sip:as@127.0.0.1:5062"), new EmptyBindings(),
                    new DialogCmpPersistence().withoutPg(), null, null, "elisa-1", "fs-1")
                    .withUserDataStore(profiles).withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mo-unreg", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);

            assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode(),
                    "an originating call from an unregistered user is forbidden");
            assertTrue(ra.ofType(SendInvite.class).isEmpty());
        }

        @Test
        void remote_cachedProfileDrivesIfcImpuAndMsisdn() {
            CapturingRa ra = new CapturingRa();
            CxUserDataStore profiles = new CxUserDataStore()
                    .shareMemory(new java.util.concurrent.ConcurrentHashMap<>());
            profiles.put(new CxUserData("alice@ims.lab",
                    List.of(new CxUserData.PublicId("sip:alice@ims.lab", false)),
                    List.of(new CxUserData.Ifc(0, "sip:as@127.0.0.1:5062")), "1234567890", 1L));
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    router("sip:as@127.0.0.1:5062"), new EmptyBindings(),
                    new DialogCmpPersistence().withoutPg(), null, null, "elisa-1", "fs-1")
                    .withUserDataStore(profiles).withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mo-prof", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);

            SendInvite inv = ra.ofType(SendInvite.class).getFirst();
            assertEquals("sip:bob@ims.lab", inv.toUri(),
                    "TS 24.229 §5.4.3.2 step 5a: Request-URI stays the callee");
            assertEquals("sip:as@127.0.0.1:5062", inv.nextHopUri(),
                    "iFC from the SAA profile selects the AS");
            assertTrue(inv.extensionHeaders().get("Route").getFirst().contains("as@127.0.0.1"));
            assertEquals("sip:alice@ims.lab",
                    inv.extensionHeaders().get("X-Elisa-Impu").getFirst());
            assertEquals("alice@ims.lab",
                    inv.extensionHeaders().get("X-Elisa-Impi").getFirst());
            assertEquals("1234567890", sbb.getMsisdn());
        }

        /**
         * TS 24.611 §4.5.2.6.1 (ts_124611v160000p.txt:742-743): when the terminating ICB
         * service rejects a communication the answer is 603 (Decline).
         */
        @Test
        void mtInvite_barredAtTheTerminatingSide_603Decline() {
            CapturingRa ra = new CapturingRa();
            StubHss hss = new StubHss();
            hss.ifcByImpu.put("sip:alice@ims.lab", "{\"skip\":true}"); // no AS: straight to the terminating side
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    router("sip:as@fs"), new EmptyBindings(), new DialogCmpPersistence().withoutPg(),
                    null, hss, null, new BarringMmtel(), null, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mt-bar", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);

            SendResponse r = ra.ofType(SendResponse.class).getFirst();
            assertEquals(603, r.statusCode());
            assertEquals("Decline", r.reason());
            assertTrue(ra.ofType(SendInvite.class).isEmpty(), "no INVITE after the barring decision");
        }

        @Test
        void remote_barredOriginator_403() {
            CapturingRa ra = new CapturingRa();
            CxUserDataStore profiles = new CxUserDataStore()
                    .shareMemory(new java.util.concurrent.ConcurrentHashMap<>());
            profiles.put(new CxUserData("alice@ims.lab",
                    List.of(new CxUserData.PublicId("sip:alice@ims.lab", true)),
                    List.of(), null, 1L));
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    router("sip:as@fs"), new EmptyBindings(),
                    new DialogCmpPersistence().withoutPg(), null, null, "elisa-1", "fs-1")
                    .withUserDataStore(profiles).withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mo-barred", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);

            assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
            assertTrue(ra.ofType(SendInvite.class).isEmpty());
        }

        /**
         * F4: the terminating iFC of the served user is evaluated (TS 24.229 §5.4.3.3 step 5 a)
         * — the terminating INVITE is routed to the terminating AS before the registered contact.
         */
        @Test
        void mtInvite_calleeTerminatingIfc_routesToTheTerminatingAs() {
            CapturingRa ra = new CapturingRa();
            StubHss hss = new StubHss();
            hss.ifcByImpu.put("sip:alice@ims.lab", "{\"skip\":true}"); // no originating AS for the caller
            hss.ifcByImpu.put("sip:bob@ims.lab", "{\"as\":\"sip:term-as@127.0.0.1:5090\"}");
            ImsBinding b = new ImsBinding();
            b.impu = "sip:bob@ims.lab";
            b.contact = "sip:bob@10.0.0.9:5060";
            b.expiresAt = Instant.now().plusSeconds(600);
            ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, true),
                    router("sip:as@fs"), new LiveBindings(b), new DialogCmpPersistence().withoutPg(),
                    null, hss, "elisa-1", "fs-1").withAsDialogs(registry());
            ImsTestSupport.injectRa(sbb, ra);

            sbb.onEvent(invite("mt-term", "sip:alice@ims.lab", "sip:bob@ims.lab"), null);

            SendInvite term = ra.ofType(SendInvite.class).getFirst();
            assertEquals("sip:term-as@127.0.0.1:5090", term.nextHopUri(),
                    "the callee's terminating iFC selects the terminating AS");
            assertEquals("sip:bob@ims.lab", term.toUri(), "Request-URI stays the callee");
            List<String> routes = term.extensionHeaders().get("Route");
            assertEquals(2, routes.size(), "terminating AS topmost, then our URI with the ODi");
            assertTrue(routes.get(0).contains("term-as@127.0.0.1"));
            assertTrue(routes.get(1).contains("scscf.ims.lab"));

            // The terminating AS returns: the S-CSCF routes to the contact without re-invoking iFC.
            sbb.onEvent(returned("mt-term", "sip:alice@ims.lab", "sip:bob@ims.lab", odiRoute(ra)), null);
            SendInvite toContact = ra.ofType(SendInvite.class).get(1);
            assertEquals("sip:bob@10.0.0.9:5060", toContact.toUri(),
                    "TS 24.229 §5.4.3.3 step 10 b: Request-URI = registered contact");
        }
    }

    private static SipInviteEvent invite(String callId, String from, String to) {
        return new SipInviteEvent(callId, from, to, from,
                List.of(), List.of(), List.of(), "v=0\r\no=- 0 0 IN IP4 10.0.0.1", "application/sdp");
    }

    private static SipInviteEvent invite(String callId, String from, String to,
                                         Map<String, List<String>> imsHeaders) {
        return new SipInviteEvent(callId, from, to, from,
                List.of(), List.of(), List.of(), "v=0\r\no=- 0 0 IN IP4 10.0.0.1",
                "application/sdp", imsHeaders);
    }

    private static AsDialogRegistry registry() {
        return new AsDialogRegistry(new DialogCheckpointStore().memoryBackend(), 300,
                System::currentTimeMillis);
    }

    /** S-CSCF URI with the ODi token, as put in the Route by the first visit. */
    private static String odiRoute(CapturingRa ra) {
        SendInvite inv = ra.ofType(SendInvite.class).getFirst();
        return inv.extensionHeaders().get("Route").get(1);
    }

    /** The AS returning the request: topmost Route is the S-CSCF URI with the token. */
    private static SipInviteEvent returned(String callId, String from, String to, String route) {
        return new SipInviteEvent(callId, from, to, from, List.of(), List.of(), List.of(route),
                "v=0", "application/sdp", Map.of());
    }

    private static IscAsRouter router(String as) {
        try {
            var roles = ImsTestSupport.roles(true, true, true, true);
            ImsTestSupport.set(roles, "iscAsUri", as);
            IscAsRouter r = new IscAsRouter();
            ImsTestSupport.set(r, "roles", roles);
            ImsTestSupport.set(r, "trunks", null);
            ImsTestSupport.set(r, "fallbackTrunk", "sip:fallback@127.0.0.1:5062");
            ImsTestSupport.set(r, "bgcfUri", "");
            return r;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static final class StubCx extends CxClient {
        final Map<Integer, String> uar;
        final Map<Integer, String> lir;

        StubCx(Map<Integer, String> uar, Map<Integer, String> lir) {
            this.uar = uar;
            this.lir = lir;
        }

        @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
            cb.onAnswer(CxAnswer.answer(uar));
        }

        @Override public void lir(String impu, String dedupeKey, CxCallback cb) {
            cb.onAnswer(CxAnswer.answer(lir));
        }
    }

    static final class EmptyBindings extends BindingStore {
        @Override public Optional<ImsBinding> findLive(String impu) { return Optional.empty(); }
    }

    /** P-CSCF state of a unit test: the in-memory maps only, no Postgres behind the flow mirror. */
    static final class MemoryBindings extends BindingStore {
        @Override
        protected void applyFlowToBindings(String contact, ReceivedFlow flow) {
        }
    }

    /** Terminating barring decision of the MMTel-lite AS (TS 24.611 §4.5.2.6.1). */
    static final class BarringMmtel extends et.elisa.ims.mmtel.MmtelService {
        @Override
        public Decision evaluate(String fromUri, String toUri, boolean terminating) {
            return terminating ? Decision.barred() : Decision.cont();
        }
    }

    static final class LiveBindings extends BindingStore {
        final ImsBinding binding;

        LiveBindings(ImsBinding binding) {
            this.binding = binding;
        }

        @Override public Optional<ImsBinding> findLive(String impu) {
            return Optional.ofNullable(binding);
        }
    }

    static final class MatchingBindings extends BindingStore {
        final ImsBinding binding;

        MatchingBindings(ImsBinding binding) {
            this.binding = binding;
        }

        @Override
        public Optional<ImsBinding> findLive(String impu) {
            if (binding == null || impu == null) {
                return Optional.empty();
            }
            if (et.elisa.ims.hss.ImsIdentityKeys.bindingKeys(impu).contains(binding.impu)
                    || binding.impu.equals(impu)) {
                return Optional.of(binding);
            }
            return Optional.empty();
        }
    }

    static final class StubHss extends HssLiteService {
        final Map<String, String> ifcByImpu = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public Optional<ImsSubscriber> findByImpu(String impu) {
            String ifc = ifcByImpu.get(impu);
            if (ifc == null) {
                return Optional.empty();
            }
            ImsSubscriber s = new ImsSubscriber();
            s.impu = impu;
            s.ifcJson = ifc;
            return Optional.of(s);
        }

        @Override
        public Optional<ImsSubscriber> findByImpi(String impi) {
            return Optional.empty();
        }

        @Override
        public Optional<ImsSubscriber> findByMsisdn(String msisdn) {
            return Optional.empty();
        }

        @Override
        public Optional<ImsSubscriber> resolveIdentity(String raw) {
            return findByImpu(raw == null ? "" : raw.trim());
        }
    }
}
