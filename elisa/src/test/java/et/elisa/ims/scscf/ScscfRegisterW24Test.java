package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import et.elisa.ims.aka.AkaMd5;
import et.elisa.ims.charging.PChargingVectors;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.UeAka;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import et.elisa.persist.ImsBinding;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * W24 registrar behaviours: F7 (reg-await-auth), F8 (deregistration), F12 (P-Charging-Vector on
 * responses), F14 (Path echo / per-registration Service-Route), F15 (420 for an unsupported
 * Require), F16 (423/Min-Expires).
 */
class ScscfRegisterW24Test {

    private static final String IMPU = "sip:u@ims.lab";
    private static final String IMPI = "u@ims.lab";
    private static final String CONTACT = "sip:u@10.0.0.1:5060";
    private static final String NONCE = AkaMd5.nonce(new byte[16], new byte[16]);
    private static final byte[] XRES = AkaMd5.parseHex("1122334455667788");

    // ── F16: 423 / Min-Expires ──────────────────────────────────────────

    @Test
    void shortExpiry_423WithMinExpires() {
        CapturingRa ra = new CapturingRa();
        ScscfRegisterSbb sbb = sbb(ra, 600, 60);
        sbb.withMinExpires(600);

        sbb.onRegister(new SipRegisterEvent("c-min", "sip:" + IMPI, IMPU, CONTACT, 300));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(423, r.statusCode(), "RFC 3261 §10.3 step 7 / TS 24.229 §5.4.1.2.3");
        assertEquals("600", r.headers().get("Min-Expires"));
    }

    // ── F15: 420 / Unsupported ─────────────────────────────────────────

    @Test
    void unsupportedRequire_420WithUnsupported() {
        CapturingRa ra = new CapturingRa();
        ScscfRegisterSbb sbb = sbb(ra, 0, 60);

        sbb.onRegister(new SipRegisterEvent("c-req", "sip:" + IMPI, IMPU, CONTACT, 3600,
                null, null, null, null, null, List.of("foo"), List.of(), List.of(), List.of(),
                null, null, null, null, null));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(420, r.statusCode(), "RFC 3261 §8.2.2.3: unknown Require option-tag");
        assertEquals("foo", r.headers().get("Unsupported"));
    }

    @Test
    void supportedRequireTags_areAccepted() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new MapHss(), new MapBindings(), null).withAwaitAuthSeconds(0);
        ImsTestSupport.injectRa(sbb, ra);

        // "path" and "outbound" are implemented (§5.2.2.1 step 2, RFC 5626): no 420, the
        // S-CSCF challenges instead.
        sbb.onRegister(new SipRegisterEvent("c-ok-tags", "sip:" + IMPI, IMPU, CONTACT, 3600,
                null, null, null, null, null, List.of("path", "outbound"), List.of(),
                List.of(), List.of(), null, null, null, null, null));

        assertEquals(401, ra.ofType(SendResponse.class).getFirst().statusCode());
    }

    // ── F12: P-Charging-Vector on responses ─────────────────────────────

    @Test
    void errorResponse_carriesPChargingVector() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        cx.uar = Map.of(CxCodec.RESULT_CODE, "5001");
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, new MapHss(), new MapBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-err", "sip:" + IMPI, IMPU, CONTACT, 3600));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(403, r.statusCode());
        String vector = r.headers().get(PChargingVectors.HEADER);
        assertTrue(vector.contains("icid-value=" + PChargingVectors.synthesizeIcid("c-err")),
                "the icid-value of this transaction (§5.4.1.2.3)");
        assertTrue(vector.contains("term-ioi=ims.lab"), "a type 1 term-ioi of the sending network");
    }

    @Test
    void ok200_carriesPChargingVector() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        MapHss hss = new MapHss();
        hss.seed("c-ok", IMPI, IMPU, XRES, NONCE);
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new MapBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-ok", "sip:" + IMPI, IMPU, CONTACT, 3600,
                akaAuth(NONCE, XRES), "<sip:pcscf;lr>"));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().get(PChargingVectors.HEADER).contains("icid-value="),
                "§5.4.1.2.2F e): the 200 carries a P-Charging-Vector");
    }

    /**
     * The per-registration Service-Route user part must not look like an ODi token: a UE
     * copies the Service-Route into its next request's Route, and the S-CSCF answers 404
     * for an own Route whose 32-hex user part matches no ODi record. Fails on the bare
     * 32-hex user part.
     */
    @Test
    void serviceRouteUserIsNotAnOdiToken() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        MapHss hss = new MapHss();
        hss.seed("c-sr", IMPI, IMPU, XRES, NONCE);
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new MapBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-sr", "sip:" + IMPI, IMPU, CONTACT, 3600,
                akaAuth(NONCE, XRES), "<sip:pcscf;lr>"));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(200, r.statusCode());
        String route = r.headers().get("Service-Route");
        assertTrue(route != null && route.endsWith(";lr;orig>"), "orig marking: " + route);
        assertFalse(AsDialogRegistry.isToken(AsDialogRegistry.userOf(route)),
                "Service-Route user part must not be in the ODi token namespace: " + route);
    }

    // ── F14: Path echo / per-registration Service-Route ─────────────────

    @Test
    void ok_doesNotSynthesiseAPathWhenNoneReceived() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        MapHss hss = new MapHss();
        hss.seed("c-nopath", IMPI, IMPU, XRES, NONCE);
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new MapBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-nopath", "sip:" + IMPI, IMPU, CONTACT, 3600,
                akaAuth(NONCE, XRES), null));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(200, r.statusCode());
        assertFalse(r.headers().containsKey("Path"),
                "§5.4.1.2.2F a): no Path is echoed when the REGISTER carried none (no synthesis)");
    }

    // ── F8: deregistration ─────────────────────────────────────────────

    @Test
    void wildcardDeregistration_removesAllAndListsContacts() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        MapHss hss = new MapHss();
        hss.seed("c-star", IMPI, IMPU, XRES, NONCE);
        MapBindings bindings = new MapBindings();
        bindings.upsert(IMPU, CONTACT, "<sip:pcscf;lr>", "c-star", 3600);
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-star", "sip:" + IMPI, IMPU, "*", 0,
                akaAuth(NONCE, XRES), null));

        SendResponse r = ra.ofType(SendResponse.class).getFirst();
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().get("Contact").contains(CONTACT),
                "§5.4.1.4.1 step 10: the 200 lists the deregistered contact");
        assertTrue(r.headers().get("Contact").contains("expires=0"));
        assertEquals(1, bindings.deregisterAllCalls.get(), "Contact * removes every binding");
    }

    @Test
    void unknownNamedContact_481() {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        MapHss hss = new MapHss();
        hss.seed("c-unknown", IMPI, IMPU, XRES, NONCE);
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, new MapBindings(), null);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-unknown", "sip:" + IMPI, IMPU,
                "sip:u@10.0.0.2:5060", 0, akaAuth(NONCE, XRES), null));

        assertEquals(481, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "§5.4.1.4.1 step 1: a deregistration for a contact that is not registered is 481");
    }

    // ── F7: reg-await-auth ──────────────────────────────────────────────

    @Test
    void awaitAuthExpiry_clearsChallengeAndReportsTimeout() throws Exception {
        CapturingRa ra = new CapturingRa();
        MapCx cx = new MapCx();
        MapHss hss = new MapHss();
        MapBindings bindings = new MapBindings();
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                cx, hss, bindings, null).withAwaitAuthSeconds(1);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onRegister(new SipRegisterEvent("c-await", "sip:" + IMPI, IMPU, CONTACT, 3600));
        assertEquals(401, ra.ofType(SendResponse.class).getFirst().statusCode());

        // Wait for reg-await-auth to fire; the pending challenge is dropped and the failure is
        // reported to the HSS as AUTHENTICATION_TIMEOUT (TS 33.203 §6.1.2.3, TS 29.228 §6.1.6).
        long deadline = System.currentTimeMillis() + 5000;
        while (cx.lastSarType.get() != CxCodec.SAT_AUTHENTICATION_TIMEOUT
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(CxCodec.SAT_AUTHENTICATION_TIMEOUT, cx.lastSarType.get(),
                "reg-await-auth expiry reports AUTHENTICATION_TIMEOUT");
        assertTrue(hss.peekPending("c-await").isEmpty(), "the pending challenge is not kept forever");
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private static ScscfRegisterSbb sbb(CapturingRa ra, int minExpires, long awaitAuth) {
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(ImsTestSupport.roles(true, true, true, true),
                new MapCx(), new MapHss(), new MapBindings(), null)
                .withMinExpires(minExpires).withAwaitAuthSeconds(awaitAuth);
        ImsTestSupport.injectRa(sbb, ra);
        return sbb;
    }

    private static String akaAuth(String nonce, byte[] res) {
        return UeAka.withIntegrity(UeAka.authorization(IMPI, "ims.lab", "sip:ims.lab", nonce, res), "yes");
    }

    static final class MapCx extends CxClient {
        Map<Integer, String> uar = CxCodec.uaaAvps("sip:scscf.ims.lab:5060");
        Map<Integer, String> mar = CxCodec.maaAvps(IMPI, "ab".repeat(32), "cd".repeat(8),
                "ef".repeat(16), "01".repeat(16));
        Map<Integer, String> sar = Map.of(CxCodec.RESULT_CODE, "2001", CxCodec.USER_DATA,
                "<IMSSubscription><PrivateID>" + IMPI + "</PrivateID><ServiceProfile>"
                        + "<PublicIdentity><Identity>" + IMPU + "</Identity></PublicIdentity>"
                        + "</ServiceProfile></IMSSubscription>");
        final AtomicInteger sarCalls = new AtomicInteger();
        final AtomicInteger lastSarType = new AtomicInteger(-1);

        @Override public boolean embedded() { return true; }

        @Override public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
            cb.onAnswer(CxAnswer.answer(uar));
        }

        @Override public void mar(String impi, String impu, String dedupeKey, CxCallback cb) {
            cb.onAnswer(CxAnswer.answer(mar));
        }

        @Override public void sar(String impi, String impu, int assignmentType, String dedupeKey,
                                  CxCallback cb) {
            sarCalls.incrementAndGet();
            lastSarType.set(assignmentType);
            cb.onAnswer(CxAnswer.answer(sar));
        }
    }

    static final class MapHss extends HssLiteService {
        final ConcurrentHashMap<String, PendingAuth> map = new ConcurrentHashMap<>();

        void seed(String callId, String impi, String impu, byte[] xres, String nonce) {
            PendingAuth p = new PendingAuth(impi, impu, xres, nonce);
            map.put(callId, p);
            map.put(impi, p);
        }

        @Override public Optional<PendingAuth> peekPending(String key) {
            return Optional.ofNullable(map.get(key));
        }

        @Override public Optional<PendingAuth> takePending(String key) {
            PendingAuth p = map.remove(key);
            if (p != null) {
                map.remove(p.impi());
            }
            return Optional.ofNullable(p);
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

    static final class MapBindings extends BindingStore {
        final ConcurrentHashMap<String, ImsBinding> map = new ConcurrentHashMap<>();
        final AtomicInteger deregisterAllCalls = new AtomicInteger();

        @Override
        public void upsert(String impu, String contact, String path, String callId, int expiresSec) {
            ImsBinding b = new ImsBinding();
            b.impu = impu;
            b.contact = contact;
            b.pathHeader = path;
            b.expiresAt = java.time.Instant.now().plusSeconds(Math.max(1, expiresSec));
            map.put(impu, b);
        }

        @Override
        public Optional<ImsBinding> findLive(String impu) {
            ImsBinding b = map.get(impu);
            return b == null || b.contact == null ? Optional.empty() : Optional.of(b);
        }

        @Override
        public boolean deregisterContact(String impu, String contact) {
            ImsBinding b = map.get(impu);
            if (b == null || b.contact == null || !b.contact.equals(contact)) {
                return false;
            }
            map.remove(impu);
            return true;
        }

        @Override
        public List<String> deregisterAll(String impu) {
            deregisterAllCalls.incrementAndGet();
            ImsBinding b = map.remove(impu);
            return b == null || b.contact == null ? List.of() : List.of(b.contact);
        }
    }
}
