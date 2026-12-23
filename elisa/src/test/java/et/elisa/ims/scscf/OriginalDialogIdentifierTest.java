package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.cmp.DialogCmpPersistence;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.mmtel.MmtelService;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import et.elisa.persist.ImsBinding;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * TS 24.229 §5.4.3.4 (original dialog identifier) and §5.4.3.3 (terminating part):
 * the Route order, the token, the Request-URI and P-Called-Party-ID on the wire.
 */
class OriginalDialogIdentifierTest {

    private static final String AS = "sip:as@127.0.0.1:5062";
    private static final String ALICE = "sip:alice@ims.lab";
    private static final String BOB = "sip:bob@ims.lab";

    @Test
    void routeIsAsThenOwnScscfUriWithToken_andTheRecordIsKept() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), reg);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(invite("c1", ALICE, BOB), null);

        SendInvite inv = ra.ofType(SendInvite.class).getFirst();
        assertEquals(BOB, inv.toUri(), "§5.4.3.2 step 5a: Request-URI stays the callee");
        assertEquals(AS, inv.nextHopUri());
        List<String> routes = inv.extensionHeaders().get("Route");
        assertEquals(2, routes.size());
        assertEquals("<" + AS + ";lr>", routes.get(0), "AS is topmost");
        assertTrue(routes.get(1).startsWith("<sip:"));
        String token = AsDialogRegistry.userOf(routes.get(1));
        assertTrue(AsDialogRegistry.isToken(token), "128-bit token in the user part");
        assertEquals("<sip:" + token + "@scscf.ims.lab:5060;lr>", routes.get(1));

        AsDialogRecord rec = reg.byToken(token).orElseThrow();
        assertEquals("c1", rec.firstLegCallId());
        assertEquals(BOB, rec.savedRequestUri());
        assertEquals(ALICE, rec.servedUser());
        assertEquals(ALICE, rec.callerIdentity());
        assertNotNull(rec.icid());
        assertEquals("sip:" + token + "@scscf.ims.lab:5060", rec.scscfRouteUri());
        assertEquals(token, reg.byCallId("c1").orElseThrow().token());
    }

    @Test
    void everyInviteGetsItsOwnUnguessableToken() {
        CapturingRa ra = new CapturingRa();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), registry());
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(invite("c1", ALICE, BOB), null);
        sbb.onEvent(invite("c2", ALICE, BOB), null);

        String first = AsDialogRegistry.userOf(
                ra.ofType(SendInvite.class).get(0).extensionHeaders().get("Route").get(1));
        String second = AsDialogRegistry.userOf(
                ra.ofType(SendInvite.class).get(1).extensionHeaders().get("Route").get(1));
        assertEquals(32, first.length());
        assertNotEquals(first, second);
    }

    @Test
    void returnFromAsTerminatesThroughPath_andNeverVisitsTheAsAgain() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        ImsBinding bob = binding(BOB, "sip:bob@10.0.0.9:5060", "<sip:pcscf.ims.lab:5060;lr;ob>");
        ScscfInviteSbb sbb = sbb(router(), new LiveBindings(bob), reg);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(invite("c1", ALICE, BOB), null);
        String token = AsDialogRegistry.userOf(
                ra.ofType(SendInvite.class).getFirst().extensionHeaders().get("Route").get(1));
        String odi = "<sip:" + token + "@scscf.ims.lab:5060;lr>";

        // The AS is a B2BUA: new Call-ID, same original dialog identifier.
        sbb.onEvent(returned("b-leg-1", ALICE, BOB, odi), null);

        List<SendInvite> invites = ra.ofType(SendInvite.class);
        assertEquals(2, invites.size(), "one AS leg, one terminating leg");
        SendInvite term = invites.get(1);
        assertEquals("sip:bob@10.0.0.9:5060", term.toUri(), "§5.4.3.3 step 10 b");
        assertEquals(List.of("<sip:pcscf.ims.lab:5060;lr;ob>"), term.extensionHeaders().get("Route"),
                "step 10 d: Route = Path");
        assertEquals("sip:pcscf.ims.lab:5060;lr;ob", term.nextHopUri(), "next hop = topmost Path");
        assertEquals("<" + BOB + ">", term.extensionHeaders().get("P-Called-Party-ID").getFirst(),
                "step 10 c");
        assertFalse(ra.ofType(SendInvite.class).stream()
                .skip(1).anyMatch(i -> AS.equals(i.nextHopUri())), "loop protection: no second AS visit");
    }

    @Test
    void returnFromAsDoesNotRequireTheCallerToBeRegisteredHere() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        String token = reg.newToken();
        reg.put(record(token, "first-leg", ALICE));
        CxUserDataStore noProfiles = new CxUserDataStore()
                .shareMemory(new ConcurrentHashMap<>());
        ScscfInviteSbb sbb = sbb(router(),
                new LiveBindings(binding(BOB, "sip:bob@10.0.0.9:5060", null)), reg)
                .withUserDataStore(noProfiles);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(returned("b-leg-1", ALICE, BOB, "<sip:" + token + "@scscf.ims.lab:5060;lr>"), null);

        assertTrue(ra.ofType(SendResponse.class).isEmpty(),
                "an empty Cx profile would 403 an originating request, but this one comes from the AS");
        assertEquals(1, ra.ofType(SendInvite.class).size());
    }

    @Test
    void unknownTokenIs404() {
        CapturingRa ra = new CapturingRa();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), registry());
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(returned("b", ALICE, BOB,
                "<sip:ffffffffffffffffffffffffffffffff@scscf.ims.lab:5060;lr>"), null);

        assertEquals(404, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "RFC 3261 §21.4.5: the user named by the token does not exist");
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
    }

    @Test
    void expiredTokenIs404() {
        AtomicLong clock = new AtomicLong(1_000);
        AsDialogRegistry reg = new AsDialogRegistry(
                new DialogCheckpointStore().memoryBackend(), 5, clock::get);
        String token = reg.newToken();
        reg.put(new AsDialogRecord(token, "first-leg", BOB, ALICE, ALICE, "icid",
                "sip:" + token + "@scscf.ims.lab:5060", clock.get()));
        clock.addAndGet(10_000);
        CapturingRa ra = new CapturingRa();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), reg);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(returned("b", ALICE, BOB, "<sip:" + token + "@scscf.ims.lab:5060;lr>"), null);

        assertEquals(404, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
    }

    @Test
    void ownRouteWithoutTokenIsAFirstVisit() {
        CapturingRa ra = new CapturingRa();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), registry());
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(new SipInviteEvent("c1", ALICE, BOB, ALICE, List.of(), List.of(),
                List.of("<sip:scscf.ims.lab:5060;lr>"), "v=0", "application/sdp", Map.of()), null);

        assertTrue(ra.ofType(SendResponse.class).isEmpty());
        assertEquals(1, ra.ofType(SendInvite.class).size());
        assertEquals(AS, ra.ofType(SendInvite.class).getFirst().nextHopUri());
    }

    @Test
    void asAndOdiAreTopmostAboveTheReceivedRoutes() {
        CapturingRa ra = new CapturingRa();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), registry());
        ImsTestSupport.injectRa(sbb, ra);
        String serviceRoute = "<sip:pcscf.ims.lab:5060;lr>";

        sbb.onEvent(new SipInviteEvent("c1", ALICE, BOB, ALICE, List.of(), List.of(),
                List.of(serviceRoute), "v=0", "application/sdp", Map.of()), null);

        List<String> routes = ra.ofType(SendInvite.class).getFirst().extensionHeaders().get("Route");
        assertEquals(3, routes.size());
        assertEquals("<" + AS + ";lr>", routes.get(0), "TS 24.229 §5.4.3.2 step 5a: AS topmost");
        assertTrue(routes.get(1).contains("scscf.ims.lab"), "own URI with the ODi second");
        assertEquals(serviceRoute, routes.get(2), "received routes stay below, in order");
    }

    @Test
    void retargetedReturnRoutesOnTheReceivedRequestUri() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        String token = reg.newToken();
        reg.put(record(token, "first-leg", ALICE));
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), reg);
        ImsTestSupport.injectRa(sbb, ra);

        // The AS retargeted: Request-URI does not match the saved one (§5.4.3.3 step 3).
        sbb.onEvent(returned("b-leg-1", ALICE, "sip:carol@ims.lab",
                "<sip:" + token + "@scscf.ims.lab:5060;lr>"), null);

        assertEquals("sip:carol@ims.lab",
                ra.ofType(SendInvite.class).getFirst().toUri());
    }

    @Test
    void mmtelBarredCalleeKeepsItsOwn603InTheTerminatingPart() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        String token = reg.newToken();
        reg.put(record(token, "first-leg", ALICE));
        MmtelService barred = new MmtelService() {
            @Override
            public Decision evaluate(String fromUri, String toUri, boolean terminating) {
                return terminating ? Decision.barred() : Decision.cont();
            }
        };
        DialogCmpPersistence cmp = new DialogCmpPersistence().withoutPg();
        ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(ImsTestSupport.roles(false, false, true, false),
                router(), new LiveBindings(binding(BOB, "sip:bob@10.0.0.9:5060", null)), cmp,
                null, null, null, barred, null, "elisa-1", "fs-1").withAsDialogs(reg);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(returned("b", ALICE, BOB, "<sip:" + token + "@scscf.ims.lab:5060;lr>"), null);

        assertEquals(603, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "MMTel barring keeps its own 603; 404 is only for a barred public identity (§5.4.3.3 step 1)");
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
    }

    @Test
    void returnFromAsWithTheSameCallIdIsNotTreatedAsReInvite() {
        CapturingRa ra = new CapturingRa();
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), registry());
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(invite("same", ALICE, BOB), null);
        String odi = ra.ofType(SendInvite.class).getFirst().extensionHeaders().get("Route").get(1);
        // The AS sent 183 on the first leg: the dialog is EARLY when the request comes back.
        sbb.onEvent(new com.microjainslee.ra.sipservlet.events.SipResponseEvent(
                "same", 183, "Session Progress", "v=0", "application/sdp", "INVITE", List.of(), Map.of()), null);
        sbb.onEvent(returned("same", ALICE, BOB, odi), null);

        SendInvite last = ra.ofType(SendInvite.class).getLast();
        assertEquals(BOB, last.toUri(), "the terminating part runs, not a re-INVITE to the AS");
        assertNotEquals(AS, last.nextHopUri(), "loop protection: never back to the AS");
    }

    @Test
    void barredProfileCalleeIs404InTheTerminatingPart() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        String token = reg.newToken();
        reg.put(record(token, "first-leg", ALICE));
        CxUserDataStore profiles = new CxUserDataStore()
                .shareMemory(new ConcurrentHashMap<>());
        profiles.put(new CxUserData("bob@ims.lab",
                List.of(new CxUserData.PublicId(BOB, true)), List.of(), null, 1L));
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), reg).withUserDataStore(profiles);
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(returned("b", ALICE, BOB, "<sip:" + token + "@scscf.ims.lab:5060;lr>"), null);

        assertEquals(404, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "§5.4.3.3 step 1: barred public user identity → 404");
        assertTrue(ra.ofType(SendInvite.class).isEmpty());
    }

    @Test
    void returnMatchesTheSavedRequestUriAfterUnescaping() {
        CapturingRa ra = new CapturingRa();
        AsDialogRegistry reg = registry();
        String token = reg.newToken();
        reg.put(record(token, "first-leg", ALICE));
        ScscfInviteSbb sbb = sbb(router(), new EmptyBindings(), reg);
        ImsTestSupport.injectRa(sbb, ra);

        // §5.4.3.3 step 3: canonical form unescapes; the saved URI is restored.
        sbb.onEvent(returned("b-leg-1", ALICE, "sip:bob%40ims.lab",
                "<sip:" + token + "@scscf.ims.lab:5060;lr>"), null);

        assertEquals(BOB, ra.ofType(SendInvite.class).getFirst().toUri());
    }

    // ── fixtures ────────────────────────────────────────────────────────

    private static AsDialogRegistry registry() {
        return new AsDialogRegistry(new DialogCheckpointStore().memoryBackend(), 300,
                System::currentTimeMillis);
    }

    private static AsDialogRecord record(String token, String callId, String servedUser) {
        return new AsDialogRecord(token, callId, BOB, servedUser, servedUser, "icid-1",
                "sip:" + token + "@scscf.ims.lab:5060", System.currentTimeMillis());
    }

    private static ImsBinding binding(String impu, String contact, String path) {
        ImsBinding b = new ImsBinding();
        b.impu = impu;
        b.contact = contact;
        b.pathHeader = path;
        b.expiresAt = Instant.now().plusSeconds(600);
        return b;
    }

    private static SipInviteEvent invite(String callId, String from, String to) {
        return new SipInviteEvent(callId, from, to, from, List.of(), List.of(), List.of(),
                "v=0\r\no=- 0 0 IN IP4 10.0.0.1", "application/sdp", Map.of());
    }

    private static SipInviteEvent returned(String callId, String from, String to, String route) {
        return new SipInviteEvent(callId, from, to, from, List.of(), List.of(), List.of(route),
                "v=0", "application/sdp", Map.of());
    }

    private static IscAsRouter router() {
        try {
            ImsRoleFlags roles = ImsTestSupport.roles(false, false, true, false);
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

    private static ScscfInviteSbb sbb(IscAsRouter isc, BindingStore bindings, AsDialogRegistry reg) {
        return new ScscfInviteSbb.$Concrete(ImsTestSupport.roles(false, false, true, false),
                isc, bindings, new DialogCmpPersistence().withoutPg(),
                null, null, "elisa-1", "fs-1").withAsDialogs(reg);
    }

    static final class EmptyBindings extends BindingStore {
        @Override public Optional<ImsBinding> findLive(String impu) { return Optional.empty(); }
    }

    static final class LiveBindings extends BindingStore {
        final ImsBinding binding;

        LiveBindings(ImsBinding binding) {
            this.binding = binding;
        }

        @Override
        public Optional<ImsBinding> findLive(String impu) {
            return Optional.ofNullable(binding);
        }
    }
}
