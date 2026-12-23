package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import et.elisa.ims.aka.AkaMd5;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxClient.CxAnswer;
import et.elisa.ims.cx.CxClient.CxCallback;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.cx.DiameterRaBridge;
import et.elisa.ims.digest.SipDigestAuth;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.pcscf.PcscfProxySbb;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.UeAka;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import et.elisa.persist.ImsSubscriber;
import et.elisa.security.SipDigestHasher;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ScscfRegisterSbbTest {

    /** RFC 3310 nonce the S-CSCF challenged with (base64 RAND ‖ AUTN). */
    private static final String NONCE = AkaMd5.nonce(new byte[16], new byte[16]);

    @Test
    void challenge_whenAuthorizationHasEmptyResponse() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.uar = CxCodec.uaaAvps("sip:scscf.ims.lab:5060");
        cx.mar = CxCodec.maaAvps("u@ims.lab", "ab".repeat(32), "cd".repeat(8), "ef".repeat(16), "01".repeat(16));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        // Open5GS lab SIPp uac_register_challenge.xml ships empty Digest response=""
        String emptyAuth = "Digest username=\"u@ims.lab\", realm=\"ims.lab\", uri=\"sip:ims.lab\", "
                + "nonce=\"\", response=\"\", algorithm=AKAv1-MD5";
        sbb.onRegister(new SipRegisterEvent("c-empty-auth", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600, emptyAuth, null));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(401, r.statusCode(),
                "empty Authorization response must challenge (401), not authenticate-fail 403");
        assertEquals(1, cx.uarCalls.get());
        assertEquals(1, cx.marCalls.get());
    }

    @Test
    void challenge_whenNoAuthorization() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.uar = CxCodec.uaaAvps("sip:scscf.ims.lab:5060");
        cx.mar = CxCodec.maaAvps("u@ims.lab", "ab".repeat(32), "cd".repeat(8), "ef".repeat(16), "01".repeat(16));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c1", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600, null, null));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(401, r.statusCode());
        assertTrue(r.headers().get("WWW-Authenticate").contains("AKAv1-MD5"));
        assertEquals(1, cx.uarCalls.get());
        assertEquals(1, cx.marCalls.get());
    }

    @Test
    void forbidden_whenUarFails() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.uar = Map.of(CxCodec.RESULT_CODE, "5001");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c1", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1", 3600));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertEquals(0, cx.marCalls.get());
    }

    @Test
    void serverError_whenAuthenticateTooShort() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.uar = CxCodec.uaaAvps("sip:scscf");
        cx.mar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.SIP_AUTHENTICATE, "aabb"); // < 32
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c1", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1", 3600));

        assertEquals(500, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    @Test
    void authenticateExactly32Hex_shouldRejectIncompleteAutn() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.uar = CxCodec.uaaAvps("sip:scscf");
        // RAND only (32 hex) — AUTN missing; production check is length < 32, so this slips through
        cx.mar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.SIP_AUTHENTICATE, "aa".repeat(16));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c1", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1", 3600));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(500, r.statusCode(),
                "BUG: RAND||AUTN must be 64 hex chars; length==32 currently issues 401 with empty AUTN");
    }

    @Test
    void success_registersBindingAndServiceRoute() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        StubBindings bindings = new StubBindings();
        AtomicInteger notify = new AtomicInteger();
        byte[] xres = AkaMd5.parseHex("1122334455667788");
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab", xres, NONCE));
        IscThirdPartyRegister tp = new IscThirdPartyRegister() {
            @Override
            public void notifyAs(String impu, String contact, int expires) {
                // the UE already has its 200 OK: the AS refresh never delays the registration
                assertEquals(200, ra.ofType(SendResponse.class).getFirst().statusCode());
                notify.incrementAndGet();
            }
        };
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, tp);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres), "yes");
        sbb.onRegister(new SipRegisterEvent("c2", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().get("Service-Route").contains("scscf"));
        assertEquals("<sip:pcscf;lr>", r.headers().get("Path"));
        assertEquals(1, cx.sarCalls.get());
        assertEquals(1, bindings.upserts.get());
        assertEquals(1, notify.get());
    }

    /**
     * P1-37: the REGISTER source at the S-CSCF is the previous hop (I-CSCF), not the
     * UE flow. Only the P-CSCF owns that flow (RFC 5626; TS 24.229 §5.4.3.3 step 10 d).
     */
    @Test
    void success_storesContactAndPathOnly_neverThePreviousHopAsFlow() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        StubBindings bindings = new StubBindings();
        byte[] xres = AkaMd5.parseHex("1122334455667788");
        hss.pending = Optional.of(new HssLiteService.PendingAuth("alice@ims.lab", "sip:alice@ims.lab", xres, NONCE));
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>alice@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:alice@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(false, false, true, false),
                cx, hss, bindings, null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("alice@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres), "yes");
        sbb.onRegister(new SipRegisterEvent("c-nat", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:alice@172.21.0.1:5060", 3600, auth, "<sip:pcscf.ims.lab:5060;lr;ob>",
                "172.28.10.21", 5060, "UDP"));

        assertEquals(200, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertEquals(1, bindings.upserts.get());
        assertEquals("sip:alice@172.21.0.1:5060", bindings.lastContact.get());
        assertEquals("<sip:pcscf.ims.lab:5060;lr;ob>", bindings.lastPath.get());
        assertNull(bindings.lastReceivedHost.get(),
                "the I-CSCF hop is not the UE flow");
        assertNull(bindings.row.receivedHost,
                "the shared row keeps no previous hop");
    }

    /**
     * P1-37, two roles apart on one shared store: the P-CSCF keeps its own flow and a
     * REGISTER processed by the S-CSCF must not replace it with the I-CSCF hop. On the
     * old behaviour the terminating INVITE went to the I-CSCF.
     */
    @Test
    void pcscfOwnFlowSurvivesAScscfRegisterOnTheSharedStore() {
        CapturingRa pcscfRa = new CapturingRa();
        CapturingRa scscfRa = new CapturingRa();
        StubBindings shared = new StubBindings();
        PcscfProxySbb pcscf = new PcscfProxySbb(ImsTestSupport.roles(true, false, false, false), null, shared);
        ImsTestSupport.injectRa(pcscf, pcscfRa);
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        byte[] xres = AkaMd5.parseHex("1122334455667788");
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab", xres, NONCE));
        ScscfRegisterSbb scscf = new ScscfRegisterSbb(ImsTestSupport.roles(false, false, true, false),
                cx, hss, shared, null);
        ImsTestSupport.injectRa(scscf, scscfRa);

        // REGISTER reaches the P-CSCF from the UE over the edge flow.
        pcscf.onEvent(new SipRegisterEvent("c-shared", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@172.21.0.1:5060", 3600, null, null, "192.0.2.80", 5060, "UDP"), null);
        // The S-CSCF receives the same REGISTER from the I-CSCF.
        String auth = UeAka.withIntegrity(
                UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres), "yes");
        scscf.onRegister(new SipRegisterEvent("c-shared", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@172.21.0.1:5060", 3600, auth, "<sip:pcscf.ims.lab:5060;lr;ob>",
                "172.28.10.21", 5060, "UDP"));

        // Terminating INVITE at the P-CSCF along its Path.
        pcscf.onEvent(new SipInviteEvent("mt-shared", "sip:caller@ims.lab", "sip:u@172.21.0.1:5060",
                "sip:caller@10.0.0.9:5060", List.of(), List.of(),
                List.of("<sip:pcscf.ims.lab:5060;lr;ob>"), "v=0", "application/sdp",
                Map.of("P-Called-Party-ID", List.of("<sip:u@ims.lab>"))), null);

        var inv = pcscfRa.ofType(com.microjainslee.ra.sipservlet.command.SendInvite.class).getFirst();
        assertTrue(inv.nextHopUri().contains("192.0.2.80"),
                "the UE flow of this P-CSCF, not the shared row: " + inv.nextHopUri());
        org.junit.jupiter.api.Assertions.assertFalse(inv.nextHopUri().contains("172.28.10.21"),
                "the I-CSCF hop must never be used as the UE flow: " + inv.nextHopUri());
    }

    @Test
    void digestRegister_dashboardSipClient() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.uar = CxCodec.uaaAvps("sip:scscf.ims.lab:5060");
        // The SAA profile names the subscription the digest user belongs to.
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>alice@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:alice@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        DigestHss hss = new DigestHss();
        StubBindings bindings = new StubBindings();
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-dig", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:alice@10.0.0.8:5060", 3600, null, null));
        SendResponse challenge = ra.ofType(SendResponse.class).getFirst();
        assertEquals(401, challenge.statusCode());
        assertTrue(challenge.headers().get("WWW-Authenticate").contains("algorithm=MD5"));
        assertEquals(0, cx.marCalls.get());

        String nonce = SipDigestAuth.nonceOf(challenge.headers().get("WWW-Authenticate"));
        String ha1 = hss.sub.fsA1Hash;
        String uri = "sip:ims.lab";
        String ha2 = SipDigestAuth.md5Hex("REGISTER:" + uri);
        String response = SipDigestAuth.md5Hex(ha1 + ":" + nonce + ":" + ha2);
        String auth = "Digest username=\"alice\", realm=\"ims.lab\", nonce=\"" + nonce
                + "\", uri=\"" + uri + "\", response=\"" + response + "\", algorithm=MD5"
                // TS 24.229 §5.2.2.3 step 1 b: challenge response without an IP association.
                + ", integrity-protected=ip-assoc-pending";
        sbb.onRegister(new SipRegisterEvent("c-dig", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:alice@10.0.0.8:5060", 3600, auth, "<sip:pcscf;lr>"));
        SendResponse ok = ra.ofType(SendResponse.class).get(1);
        assertEquals(200, ok.statusCode());
        assertEquals(1, bindings.upserts.get());
        assertEquals(1, cx.sarCalls.get());
    }

    @Test
    void badRes_forbidden() {
        CapturingRa ra = new CapturingRa();
        StubHss hss = new StubHss();
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab",
                AkaMd5.parseHex("1122334455667788"), NONCE));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                new StubCx(), hss, new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c3", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1", 3600,
                UeAka.withIntegrity(
                        UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab", NONCE, new byte[8]), "yes"),
                null));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    @Test
    void roleOff_sendsNothing() {
        CapturingRa ra = new CapturingRa();
        ImsRoleFlags roles = ImsTestSupport.roles(true, true, false, true);
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(roles, new StubCx(), new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);
        sbb.onRegister(new SipRegisterEvent("c4", "sip:u@ims.lab", "sip:u@ims.lab", "sip:u@1", 3600));
        assertTrue(ra.commands.isEmpty());
    }

    @Test
    void npe_whenCxNullButScscfEnabled() {
        CapturingRa ra = new CapturingRa();
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                null, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);
        try {
            sbb.onRegister(new SipRegisterEvent("c5", "sip:u@ims.lab", "sip:u@ims.lab", "sip:u@1", 3600));
            org.junit.jupiter.api.Assertions.fail("BUG: expected NPE when cx is null");
        } catch (NullPointerException expected) {
            // documents bootstrap must never leave cx null when scscf=true
        }
    }

    /** Remote Cx that keeps the MAR pending until the test fires the answer. */
    static final class PendingCx extends CxClient {
        final AtomicInteger marCalls = new AtomicInteger();
        CxCallback marCallback;

        @Override public boolean embedded() {
            return false;
        }

        @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
            cb.onAnswer(CxAnswer.answer(CxCodec.uaaAvps("sip:scscf.ims.lab:5060")));
        }

        @Override public void mar(String impi, String impu, String dedupeKey, CxCallback cb) {
            marCalls.incrementAndGet();
            marCallback = cb;
        }
    }

    @Test
    void remote_retransmittedRegisterWhilePending_singleMar() throws Exception {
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
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, false, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);
        SipRegisterEvent e = new SipRegisterEvent("retx", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600);

        sbb.onRegister(e);
        sbb.onRegister(e); // SIP retransmission while the MAR is in flight

        assertEquals(1, ra.ofType(SendDiameterRequest.class).size(),
                "a retransmitted REGISTER must not start a second Cx request");
        String sid = ra.ofType(SendDiameterRequest.class).getFirst().sessionId();
        cx.onAnswer(sid, CxCodec.maaAvps(
                "u@ims.lab", "ab".repeat(32), "cd".repeat(8), "ef".repeat(16), "01".repeat(16)));
        assertEquals(401, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    @Test
    void remote_peerDown_register504() {
        CapturingRa ra = new CapturingRa();
        CxClient cx = new CxClient() {
            @Override public boolean embedded() {
                return false;
            }

            @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
                cb.onAnswer(CxAnswer.linkDown());
            }
        };
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("down", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600));

        assertEquals(504, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "remote HSS down must answer 504, never a local HSS-lite registration");
    }

    @Test
    void remote_diameterTimeout_register504() {
        CapturingRa ra = new CapturingRa();
        PendingCx cx = new PendingCx();
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, false, true, true),
                cx, new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("to", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600));
        cx.marCallback.onAnswer(CxAnswer.timeout());

        assertEquals(504, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    @Test
    void remote_saaProfileCachedForWholeImplicitSet() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.embedded = false;
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>u@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:u@ims.lab</Identity></PublicIdentity>"
                        + "<PublicIdentity><Identity>sip:alias@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        StubHss hss = new StubHss();
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab",
                AkaMd5.parseHex("1122334455667788"), NONCE));
        StubBindings bindings = new StubBindings();
        CxUserDataStore store = new CxUserDataStore()
                .shareMemory(new java.util.concurrent.ConcurrentHashMap<>()).mode("remote");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null, null, store);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab",
                NONCE, AkaMd5.parseHex("1122334455667788")), "yes");
        sbb.onRegister(new SipRegisterEvent("c-profile", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600, auth, null));

        assertEquals(200, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertTrue(store.find("sip:u@ims.lab").isPresent());
        assertTrue(store.find("sip:alias@ims.lab").isPresent(), "whole implicit set is registered");
        assertEquals(2, bindings.upserts.get(), "one binding per implicit-set IMPU");
    }

    @Test
    void remote_saaWithoutUserData_500() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.embedded = false;
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001");
        StubHss hss = new StubHss();
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab",
                AkaMd5.parseHex("1122334455667788"), NONCE));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab",
                NONCE, AkaMd5.parseHex("1122334455667788")), "yes");
        sbb.onRegister(new SipRegisterEvent("c-nodata", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600, auth, null));

        assertEquals(500, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "an SAA without the TS 29.228 profile is a visible failure, not a silent registration");
    }

    @Test
    void remote_expires0_sarUserDeregistration_removesWholeImplicitSet() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        cx.embedded = false;
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001"); // a deregistration SAA carries no User-Data
        StubHss hss = new StubHss();
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab",
                AkaMd5.parseHex("1122334455667788"), NONCE));
        StubBindings bindings = new StubBindings();
        CxUserDataStore store = new CxUserDataStore()
                .shareMemory(new java.util.concurrent.ConcurrentHashMap<>()).mode("remote");
        store.put(CxUserData.parse("<IMSSubscription><PrivateID>u@ims.lab</PrivateID>"
                + "<ServiceProfile>"
                + "<PublicIdentity><Identity>sip:u@ims.lab</Identity></PublicIdentity>"
                + "<PublicIdentity><Identity>sip:alias@ims.lab</Identity></PublicIdentity>"
                + "</ServiceProfile></IMSSubscription>"));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null, null, store);
        ImsTestSupport.injectRa(sbb, ra);
        // The implicit set was registered before (one live contact).
        bindings.row.impu = "sip:u@ims.lab";
        bindings.row.contact = "sip:u@10.0.0.1:5060";

        String auth = UeAka.withIntegrity(UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab",
                NONCE, AkaMd5.parseHex("1122334455667788")), "yes");
        sbb.onRegister(new SipRegisterEvent("c-exp0", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 0, auth, null));

        assertEquals(200, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertEquals(CxCodec.SAT_USER_DEREGISTRATION, cx.lastSarType.get(),
                "Expires 0 is a SAR deregistration, not a registration");
        assertEquals(2, bindings.deregisterContactCalls.get(),
                "both IMPUs of the implicit set are deregistered");
        assertTrue(store.find("sip:u@ims.lab").isEmpty());
    }

    // ── F1: IMPI ↔ IMPU association at the S-CSCF (TS 29.228 §6.3.1, RFC 3261 §10.3 step 4) ──

    /**
     * An IMPI that authenticated correctly must not register another subscriber's IMPU:
     * the SAA profile names alice's subscription, the REGISTER asks for bob's identity.
     */
    @Test
    void authenticatedImpiCannotRegisterAnotherSubscribersImpu() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        StubBindings bindings = new StubBindings();
        byte[] xres = AkaMd5.parseHex("1122334455667788");
        hss.pending = Optional.of(new HssLiteService.PendingAuth("alice@ims.lab", "sip:alice@ims.lab", xres, NONCE));
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>alice@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:alice@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("alice@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres), "yes");
        sbb.onRegister(new SipRegisterEvent("c-cross", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "RFC 3261 §10.3 step 4: the authenticated user may not modify this AoR");
        assertEquals(0, bindings.upserts.get(), "no binding for an IMPU outside the IMPI's subscription");
    }

    /** The SAA profile's PrivateID is not the authenticated IMPI: 403, no binding. */
    @Test
    void saaProfileOfAnotherPrivateIdentityIsForbidden() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        StubBindings bindings = new StubBindings();
        byte[] xres = AkaMd5.parseHex("1122334455667788");
        hss.pending = Optional.of(new HssLiteService.PendingAuth("alice@ims.lab", "sip:alice@ims.lab", xres, NONCE));
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>bob@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:alice@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("alice@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres), "yes");
        sbb.onRegister(new SipRegisterEvent("c-priv", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:alice@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertEquals(0, bindings.upserts.get());
    }

    /** TS 24.229 §5.4.1.2.3A last paragraph: no user matches the pair → 500. */
    @Test
    void protectedRegisterForAnUnknownPair_500() {
        CapturingRa ra = new CapturingRa();
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                new StubCx(), new StubHss(), new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("ghost@ims.lab", "ims.lab", "sip:ims.lab", NONCE, new byte[8]), "yes");
        sbb.onRegister(new SipRegisterEvent("c-ghost", "sip:ghost@ims.lab", "sip:ghost@ims.lab",
                "sip:ghost@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

        assertEquals(500, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    // ── F5: integrity-protected and TS 24.229 §5.4.1.2.1 / §5.4.1.2.3A ─────

    /**
     * Without the parameter (or with "no") the S-CSCF treats the REGISTER as an initial
     * registration and ignores the response parameter, even when a challenge is pending.
     */
    @Test
    void responseWithoutIntegrityProtectedIsAnInitialRegistration() {
        for (String integrity : new String[] {null, "no"}) {
            CapturingRa ra = new CapturingRa();
            StubCx cx = new StubCx();
            cx.mar = CxCodec.maaAvps("u@ims.lab", "ab".repeat(32), "cd".repeat(8),
                    "ef".repeat(16), "01".repeat(16));
            StubHss hss = new StubHss();
            byte[] xres = AkaMd5.parseHex("1122334455667788");
            hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab", xres, NONCE));
            ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                    cx, hss, new StubBindings(), null);
            ImsTestSupport.injectRa(sbb, ra);
            String auth = UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres);
            if (integrity != null) {
                auth = UeAka.withIntegrity(auth, integrity);
            }

            sbb.onRegister(new SipRegisterEvent("c-init-" + integrity, "sip:u@ims.lab", "sip:u@ims.lab",
                    "sip:u@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

            assertEquals(401, ra.ofType(SendResponse.class).getFirst().statusCode(),
                    "integrity-protected=" + integrity + " is an initial registration (§5.4.1.2.1)");
            assertEquals(0, cx.sarCalls.get(), "no registration state update");
        }
    }

    /** integrity-protected=yes with no matching challenge: the expected REGISTER does not match → 403. */
    @Test
    void protectedRegisterWithoutAMatchingChallenge_403() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        hss.pending = Optional.of(new HssLiteService.PendingAuth("u@ims.lab", "sip:u@ims.lab",
                AkaMd5.parseHex("1122334455667788"), NONCE));
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("u@ims.lab", "ims.lab", "sip:ims.lab", NONCE, new byte[8]), "yes");
        sbb.onRegister(new SipRegisterEvent("c-bad", "sip:u@ims.lab", "sip:u@ims.lab",
                "sip:u@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertEquals(0, cx.sarCalls.get());
    }

    // ── F11: private identity from the Authorization username ──────────────

    /**
     * TS 24.229 §5.4.1.2.1 step 1: the IMPI is the Authorization "username" parameter, so a
     * REGISTER whose From user part is somebody else still registers alice.
     */
    @Test
    void impiFromAuthorizationUsername_whenFromIsAnotherUser() {
        CapturingRa ra = new CapturingRa();
        StubCx cx = new StubCx();
        StubHss hss = new StubHss();
        byte[] xres = AkaMd5.parseHex("1122334455667788");
        hss.pending = Optional.of(new HssLiteService.PendingAuth("alice@ims.lab", "sip:alice@ims.lab", xres, NONCE));
        cx.sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>alice@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:alice@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new StubBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        String auth = UeAka.withIntegrity(
                UeAka.authorization("alice@ims.lab", "ims.lab", "sip:ims.lab", NONCE, xres), "yes");
        sbb.onRegister(new SipRegisterEvent("c-f11", "sip:stranger@ims.lab", "sip:alice@ims.lab",
                "sip:alice@10.0.0.1:5060", 3600, auth, "<sip:pcscf;lr>"));

        assertEquals("alice@ims.lab", cx.lastSarImpi.get(),
                "the Cx User-Name is the private identity of the Authorization header field");
        assertEquals(200, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    static final class StubCx extends CxClient {
        final AtomicReference<String> lastSarImpi = new AtomicReference<>();
        final AtomicReference<String> lastMarImpi = new AtomicReference<>();
        Map<Integer, String> uar = Map.of(CxCodec.RESULT_CODE, "2001");
        Map<Integer, String> mar = Map.of(CxCodec.RESULT_CODE, "2001");
        Map<Integer, String> sar = Map.of(CxCodec.RESULT_CODE, "2001",
                CxCodec.USER_DATA, "<IMSSubscription><PrivateID>u@ims.lab</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>sip:u@ims.lab</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        final AtomicInteger uarCalls = new AtomicInteger();
        final AtomicInteger marCalls = new AtomicInteger();
        final AtomicInteger sarCalls = new AtomicInteger();
        final AtomicInteger lastSarType = new AtomicInteger(-1);
        boolean embedded = true;

        @Override public boolean embedded() {
            return embedded;
        }

        @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
            uarCalls.incrementAndGet();
            cb.onAnswer(CxAnswer.answer(uar));
        }

        @Override public void mar(String impi, String impu, String dedupeKey, CxCallback cb) {
            marCalls.incrementAndGet();
            lastMarImpi.set(impi);
            cb.onAnswer(CxAnswer.answer(mar));
        }

        @Override public void sar(String impi, String impu, int assignmentType, String dedupeKey,
                                  CxCallback cb) {
            sarCalls.incrementAndGet();
            lastSarImpi.set(impi);
            lastSarType.set(assignmentType);
            cb.onAnswer(CxAnswer.answer(sar));
        }
    }

    static class StubHss extends HssLiteService {
        Optional<HssLiteService.PendingAuth> pending = Optional.empty();

        @Override public Optional<PendingAuth> peekPending(String key) {
            return pending;
        }

        @Override public Optional<PendingAuth> takePending(String key) {
            return pending;
        }

        @Override public Optional<et.elisa.persist.ImsSubscriber> findByImpi(String impi) {
            return Optional.empty();
        }

        @Override public Optional<et.elisa.persist.ImsSubscriber> findByImpu(String impu) {
            return Optional.empty();
        }

        @Override public Optional<et.elisa.persist.ImsSubscriber> resolveIdentity(String raw) {
            return Optional.empty();
        }
    }

    static final class DigestHss extends StubHss {
        final ImsSubscriber sub = new ImsSubscriber();

        DigestHss() {
            sub.impi = "alice@ims.lab";
            sub.impu = "sip:alice@ims.lab";
            sub.fsA1Hash = SipDigestHasher.a1Hash("alice", "ims.lab", "alice");
            sub.enabled = true;
        }

        @Override
        public Optional<ImsSubscriber> findByImpi(String impi) {
            return Optional.of(sub);
        }

        @Override
        public Optional<ImsSubscriber> findByImpu(String impu) {
            return Optional.of(sub);
        }

        @Override
        public Optional<ImsSubscriber> resolveIdentity(String raw) {
            return Optional.of(sub);
        }
    }

    static final class StubBindings extends BindingStore {
        final AtomicInteger upserts = new AtomicInteger();
        final AtomicInteger deregisterContactCalls = new AtomicInteger();
        final AtomicInteger deregisterAllCalls = new AtomicInteger();
        final AtomicReference<String> lastContact = new AtomicReference<>();
        final AtomicReference<String> lastPath = new AtomicReference<>();
        final AtomicReference<String> lastReceivedHost = new AtomicReference<>();
        final AtomicReference<Integer> lastReceivedPort = new AtomicReference<>();
        /** One shared binding row, as the single database all CSCFs see. */
        final et.elisa.persist.ImsBinding row = new et.elisa.persist.ImsBinding();

        @Override
        public void upsert(String impu, String contact, String path, String callId, int expiresSec) {
            upsert(impu, contact, path, callId, expiresSec, null, null, null);
        }

        @Override
        public void upsert(String impu, String contact, String path, String callId, int expiresSec,
                           String receivedHost, Integer receivedPort, String receivedTransport) {
            upserts.incrementAndGet();
            lastContact.set(contact);
            lastPath.set(path);
            lastReceivedHost.set(receivedHost);
            lastReceivedPort.set(receivedPort);
            row.impu = impu;
            row.contact = contact;
            row.pathHeader = path;
            row.expiresAt = java.time.Instant.now().plusSeconds(Math.max(1, expiresSec));
            if (receivedHost != null && !receivedHost.isBlank()) {
                row.receivedHost = receivedHost;
                row.receivedPort = receivedPort;
                row.receivedTransport = receivedTransport;
            }
        }

        @Override
        public Optional<et.elisa.persist.ImsBinding> findLive(String impu) {
            return row.contact == null ? Optional.empty() : Optional.of(row);
        }

        @Override
        public boolean deregisterContact(String impu, String contact) {
            deregisterContactCalls.incrementAndGet();
            return row.contact != null && row.contact.equals(contact);
        }

        @Override
        public List<String> deregisterAll(String impu) {
            deregisterAllCalls.incrementAndGet();
            return row.contact == null ? List.of() : List.of(row.contact);
        }

        /** Unit test: no Postgres behind the flow mirror. */
        @Override
        protected void applyFlowToBindings(String contact, ReceivedFlow flow) {
        }
    }
}
