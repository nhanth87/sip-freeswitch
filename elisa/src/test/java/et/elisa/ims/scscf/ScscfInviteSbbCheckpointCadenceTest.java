package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendCancel;
import com.microjainslee.ra.sipservlet.command.SendInfo;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendPrack;
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendUpdate;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInfoEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import et.elisa.cluster.DialogCheckpoint;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.cmp.DialogCmpPersistence;
import et.elisa.cmp.InviteCmpSnapshot;
import et.elisa.ims.support.ImsTestSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * W1-a — ACK / re-INVITE checkpoint cadence on a live CONFIRMED dialog:
 * state never downgrades; HA/cseq stay fresh for N–N failover.
 */
class ScscfInviteSbbCheckpointCadenceTest {

    private static final long NOW = Instant.now().toEpochMilli();

    private record Fixture(DialogCmpPersistence cmp, ScscfInviteSbb.$Concrete sbb) {
        static Fixture confirmed(String callId) {
            ConcurrentHashMap<String, DialogCheckpoint> shared = new ConcurrentHashMap<>();
            DialogCmpPersistence cmp = new DialogCmpPersistence(
                    new DialogCheckpointStore().shareMemory(shared)).withoutPg();
            cmp.save(new InviteCmpSnapshot(
                    callId, "fs-1", "251911",
                    "sip:alice@ims.lab", "sip:bob@ims.lab", "sip:1000@127.0.0.1:5062",
                    "10.0.0.9:5060", "fs-1", "elisa-1",
                    DialogCheckpoint.STATE_CONFIRMED, NOW, NOW));
            ScscfInviteSbb.$Concrete sbb = new ScscfInviteSbb.$Concrete(
                    ImsTestSupport.roles(false, false, true, false),
                    null, null, cmp, null, null, "elisa-1", "fs-1");
            assertTrue(sbb.recoverAfterFailure(callId));
            return new Fixture(cmp, sbb);
        }
    }

    @Test
    void ackKeepsConfirmedStateAndRefreshesCheckpoint() {
        Fixture f = Fixture.confirmed("cid-ack");
        long before = f.sbb().getUpdatedAtEpochMs();

        f.sbb().onAck(new SipAckEvent("cid-ack"));

        assertEquals(DialogCheckpoint.STATE_CONFIRMED, f.sbb().getDialogState(),
                "ACK must not change dialog state");
        assertTrue(f.sbb().getUpdatedAtEpochMs() >= before);
        assertEquals(DialogCheckpoint.STATE_CONFIRMED,
                f.cmp().load("cid-ack").orElseThrow().dialogState());
    }

    @Test
    void ackForUnknownCallIdDoesNotTouchCheckpoint() {
        Fixture f = Fixture.confirmed("cid-ack2");
        long before = f.sbb().getUpdatedAtEpochMs();

        f.sbb().onAck(new SipAckEvent("cid-other"));

        assertEquals(before, f.sbb().getUpdatedAtEpochMs());
    }

    /**
     * RFC 3261 §12.2.1.1/§14: a re-INVITE continues the dialog. Before the fix it was
     * re-sent as a new SendInvite (second far transaction).
     */
    @Test
    void reInviteUsesTheExistingDialogAndDoesNotDowngradeConfirmedState() {
        Fixture f = Fixture.confirmed("cid-reinv");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);
        long startedAt = f.sbb().getStartedAtEpochMs();
        long durationAnchor = startedAt;

        SipInviteEvent reInvite = new SipInviteEvent(
                "cid-reinv", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(),
                "v=0", "application/sdp", Map.of());
        f.sbb().onInvite(reInvite);

        assertEquals(1, ra.ofType(SendReinvite.class).size(), "same dialog, SendReinvite");
        assertTrue(ra.ofType(SendInvite.class).isEmpty(), "never a second initial INVITE");
        assertEquals("sip:1000@127.0.0.1:5062", f.sbb().getTrunkUri(),
                "re-INVITE forwards to stored trunk, no re-routing");
        assertEquals(DialogCheckpoint.STATE_CONFIRMED, f.sbb().getDialogState(),
                "re-INVITE must not downgrade CONFIRMED → INVITE (recovery policy)");
        assertEquals(durationAnchor, f.sbb().getStartedAtEpochMs(),
                "CDR duration anchor preserved");
        assertEquals(DialogCheckpoint.STATE_CONFIRMED,
                f.cmp().load("cid-reinv").orElseThrow().dialogState());
    }

    /** RFC 4028 §7.4: the session-timer headers of the re-INVITE are kept. */
    @Test
    void reInviteKeepsSessionTimerHeaders() {
        Fixture f = Fixture.confirmed("cid-se");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);

        f.sbb().onInvite(new SipInviteEvent("cid-se", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(),
                "v=0", "application/sdp",
                Map.of("Session-Expires", List.of("1800;refresher=uac"), "Min-SE", List.of("90"))));

        SendReinvite cmd = ra.ofType(SendReinvite.class).getFirst();
        assertEquals("1800;refresher=uac", cmd.headers().get("Session-Expires"));
        assertEquals("90", cmd.headers().get("Min-SE"));
    }

    /**
     * RFC 3261 §14.2 (rfc3261.txt:4905-4909): an in-dialog INVITE arriving while the far
     * initial INVITE is still unanswered (dialogState==INVITE) gets 500 + Retry-After, not a
     * SendReinvite (which the RA drops when no far dialog response exists yet).
     */
    @Test
    void inDialogInviteRacingTheUnansweredFarInviteIsAnsweredNotRelayed() {
        Fixture f = Fixture.confirmed("cid-race");
        f.sbb().setDialogState(DialogCheckpoint.STATE_INVITE); // far initial INVITE unanswered
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);

        f.sbb().onInvite(new SipInviteEvent("cid-race", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(), "v=0", "application/sdp",
                Map.of(), "near-to-tag"));

        assertTrue(ra.ofType(SendReinvite.class).isEmpty(), "never relayed into the RA drop");
        assertEquals(1, ra.ofType(SendResponse.class).size());
        SendResponse answer = ra.ofType(SendResponse.class).getFirst();
        assertEquals(500, answer.statusCode());
        String retryAfter = answer.headers().get("Retry-After");
        assertNotNull(retryAfter, "RFC 3261 §14.2 requires Retry-After");
        int seconds = Integer.parseInt(retryAfter);
        assertTrue(seconds >= 0 && seconds <= 10, "Retry-After must be 0-10 s, got " + seconds);
        assertEquals(DialogCheckpoint.STATE_INVITE, f.sbb().getDialogState(),
                "the refused re-INVITE must not touch the pending initial INVITE");
    }

    /** An in-dialog INVITE with no checkpoint still uses the dialog, never a fresh route. */
    @Test
    void inDialogInviteWithoutCheckpointIsNotOpenedAsANewDialog() {
        ConcurrentHashMap<String, DialogCheckpoint> shared = new ConcurrentHashMap<>();
        DialogCmpPersistence cmp = new DialogCmpPersistence(
                new DialogCheckpointStore().shareMemory(shared)).withoutPg();
        ScscfInviteSbb.$Concrete sbb = new ScscfInviteSbb.$Concrete(
                ImsTestSupport.roles(false, false, true, false), null, null, cmp, null, null, "elisa-1", "fs-1");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("cid-orphan", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(), "v=0", "application/sdp",
                Map.of(), "near-to-tag"));

        assertEquals(1, ra.ofType(SendReinvite.class).size(), "e.inDialog() → SendReinvite");
        assertTrue(ra.ofType(SendInvite.class).isEmpty(), "no second dialog from an in-dialog INVITE");
        assertTrue(shared.isEmpty(), "no checkpoint invented for an unknown dialog");
    }

    /** RFC 3262 §3/§4: 183 keeps SDP, RSeq and Require; the PRACK 200 is not the INVITE 200. */
    @Test
    void reliable183KeepsSdpAndThePrack200DoesNotConfirmTheInvite() {
        Fixture f = Fixture.confirmed("cid-183");
        f.sbb().setDialogState(DialogCheckpoint.STATE_INVITE);
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);
        String sdp = "v=0\r\nm=audio 4000 RTP/AVP 8\r\n";

        f.sbb().onResponse(new SipResponseEvent("cid-183", 183, "Session Progress", sdp,
                "application/sdp", "INVITE", List.of(), Map.of("RSeq", "7", "Require", "100rel")));

        SendResponse early = ra.ofType(SendResponse.class).getFirst();
        assertEquals(sdp, early.sdp(), "no empty 183 when the far end supplied SDP");
        assertEquals("7", early.headers().get("RSeq"));
        assertEquals("100rel", early.headers().get("Require"));
        assertEquals("INVITE", early.cseqMethod());
        assertEquals(DialogCheckpoint.STATE_EARLY, f.sbb().getDialogState());

        f.sbb().onResponse(new SipResponseEvent("cid-183", 200, "OK", null, null, "PRACK",
                List.of(), Map.of()));
        assertEquals("PRACK", ra.ofType(SendResponse.class).get(1).cseqMethod());
        assertEquals(DialogCheckpoint.STATE_EARLY, f.sbb().getDialogState(),
                "the 200 to PRACK must not be taken for the 200 to INVITE");
    }

    /** RFC 3261 §9: CANCEL is relayed as the same transaction; this node answers nothing. */
    @Test
    void cancelIsRelayedAndNotAnsweredByTheCscf() {
        Fixture f = Fixture.confirmed("cid-cancel");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);

        f.sbb().onEvent(new SipCancelEvent("cid-cancel"), null);

        assertEquals(1, ra.ofType(SendCancel.class).size());
        assertTrue(ra.ofType(SendResponse.class).isEmpty(), "the RA answers 200 to CANCEL (§9.2)");
    }

    @Test
    void freshInviteStillInitializesNewDialog() {
        ConcurrentHashMap<String, DialogCheckpoint> shared = new ConcurrentHashMap<>();
        DialogCheckpointStore hot = new DialogCheckpointStore().shareMemory(shared);
        DialogCmpPersistence cmp = new DialogCmpPersistence(hot).withoutPg();
        ScscfInviteSbb.$Concrete sbb = new ScscfInviteSbb.$Concrete(
                ImsTestSupport.roles(false, false, true, false),
                null, null, cmp, null, null, "elisa-1", "fs-1");

        sbb.onInvite(new SipInviteEvent(
                "cid-new", "sip:alice@ims.lab", "sip:+251900000001@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(),
                "v=0", "application/sdp", Map.of()));

        assertEquals("cid-new", sbb.getSipCallId());
        assertEquals(DialogCheckpoint.STATE_INVITE,
                cmp.load("cid-new").orElseThrow().dialogState());
        assertTrue(sbb.getTrunkUri() != null);
    }

    /** RFC 3261 §17.2.1: a retransmitted initial INVITE is the same transaction, never a second dialog. */
    @Test
    void retransmittedInitialInviteIsAbsorbed() {
        ConcurrentHashMap<String, DialogCheckpoint> shared = new ConcurrentHashMap<>();
        DialogCmpPersistence cmp = new DialogCmpPersistence(
                new DialogCheckpointStore().shareMemory(shared)).withoutPg();
        ScscfInviteSbb.$Concrete sbb = new ScscfInviteSbb.$Concrete(
                ImsTestSupport.roles(false, false, true, false), null, null, cmp, null, null, "elisa-1", "fs-1");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(sbb, ra);
        SipInviteEvent invite = new SipInviteEvent("cid-retx-inv", "sip:alice@ims.lab",
                "sip:1000@ims.lab", "sip:alice@10.0.0.9:5060", List.of(), List.of(), List.of(),
                "v=0", "application/sdp", Map.of());

        sbb.onInvite(invite);
        sbb.onInvite(invite);

        assertEquals(1, ra.ofType(SendInvite.class).size(), "one far INVITE per transaction");
    }

    /** TS 24.229 §5.4.5.2: the dialog is deleted on the 2xx to the BYE, which is the far end's. */
    @Test
    void dialogEndsWithTheFarEndsAnswerToTheBye() {
        Fixture f = Fixture.confirmed("cid-bye");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);

        f.sbb().onBye(new SipByeEvent("cid-bye"));
        assertTrue(ra.ofType(SendResponse.class).isEmpty(), "not answered here");
        assertTrue(f.cmp().load("cid-bye").isPresent(), "a peer can still take the dialog over");
        f.sbb().onResponse(bye("cid-bye", 100));
        assertTrue(ra.ofType(SendResponse.class).isEmpty(), "RFC 3261 §16.7: a 100 is not forwarded");
        f.sbb().onResponse(bye("cid-bye", 200));
        assertEquals(List.of(200), ra.ofType(SendResponse.class).stream().map(SendResponse::statusCode).toList());
        assertTrue(f.cmp().load("cid-bye").isEmpty());
    }

    @Test
    void refusedReInviteKeepsTheDialog() {
        Fixture f = Fixture.confirmed("cid-488");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);
        f.sbb().onResponse(new SipResponseEvent("cid-488", 488, "Not Acceptable Here", null, null, List.of()));
        assertEquals(488, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertEquals(DialogCheckpoint.STATE_CONFIRMED, f.cmp().load("cid-488").orElseThrow().dialogState());
    }

    private static SipResponseEvent bye(String callId, int status) {
        return new SipResponseEvent(callId, status, "", null, null, "BYE", List.of(), Map.of());
    }

    /** Seen on the N–N wire: a BYE outside any dialog got 200 plus a BYE back to the UA, re-sent forever. */
    @Test
    void strayByeGets481AndNoByeIsSent() {
        Fixture f = Fixture.confirmed("cid-live");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);

        f.sbb().onBye(new SipByeEvent("cid-nosuchdialog"));

        assertEquals(481, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertTrue(ra.ofType(com.microjainslee.ra.sipservlet.command.SendBye.class).isEmpty(),
                "no BYE toward anyone for a dialog we do not have");
    }

    @Test
    void retransmittedByeIsAnsweredWithoutASecondBye() {
        Fixture f = Fixture.confirmed("cid-rtx");
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(f.sbb(), ra);

        f.sbb().onBye(new SipByeEvent("cid-rtx"));
        f.sbb().onBye(new SipByeEvent("cid-rtx"));   // before the far end answered
        f.sbb().onResponse(bye("cid-rtx", 200));
        f.sbb().onBye(new SipByeEvent("cid-rtx"));   // the UA did not see the 200

        assertEquals(1, ra.ofType(com.microjainslee.ra.sipservlet.command.SendBye.class).size(),
                "one BYE toward FreeSWITCH per dialog");
        assertEquals(List.of(200, 200), ra.ofType(SendResponse.class).stream().map(SendResponse::statusCode).toList());
    }

    @Test
    void disabledTenantCallerGets403AndNothingIsForwarded() {
        ConcurrentHashMap<String, DialogCheckpoint> shared = new ConcurrentHashMap<>();
        DialogCmpPersistence cmp = new DialogCmpPersistence(
                new DialogCheckpointStore().shareMemory(shared)).withoutPg();
        et.elisa.ims.hss.HssLiteService hss = new et.elisa.ims.hss.HssLiteService() {
            @Override
            public java.util.Optional<et.elisa.persist.ImsSubscriber> resolveIdentity(String raw) {
                et.elisa.persist.ImsSubscriber sub = new et.elisa.persist.ImsSubscriber();
                sub.tenantId = raw.contains("bob") ? "mvno-off" : "mvno-on";
                sub.impi = raw;
                return java.util.Optional.of(sub);
            }
        };
        ScscfInviteSbb.$Concrete sbb = new ScscfInviteSbb.$Concrete(
                ImsTestSupport.roles(false, false, true, false), null, null, cmp, null, hss, "elisa-1", "fs-1");
        sbb.withTenantGate(tenant -> !"mvno-off".equals(tenant));
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onInvite(new SipInviteEvent("cid-off", "sip:bob@ims.lab", "sip:1000@ims.lab",
                "sip:bob@10.0.0.9:5060", List.of(), List.of(), List.of(), "v=0", "application/sdp", Map.of()));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode());
        assertTrue(ra.ofType(com.microjainslee.ra.sipservlet.command.SendInvite.class).isEmpty());
    }
}
