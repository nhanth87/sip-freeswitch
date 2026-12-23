package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityContextNamingFacility;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SbbID;
import com.microjainslee.api.SbbLocalObject;
import com.microjainslee.api.ServiceID;
import com.microjainslee.api.TimerPort;
import com.microjainslee.api.TracePort;
import com.microjainslee.api.UsagePort;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.freeswitch.events.FsChannelEvent;
import com.microjainslee.ra.sipservlet.events.IceCandidateEvent;
import com.microjainslee.ra.sipservlet.events.IceFailedEvent;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipSubscribeEvent;
import et.elisa.acl.SipIngressAclService;
import et.elisa.ims.cx.DiameterCxSbb;
import et.elisa.ims.icscf.IcscfRoutingSbb;
import et.elisa.ims.pcscf.PcscfProxySbb;
import et.elisa.ims.scscf.ScscfInviteSbb;
import et.elisa.ims.scscf.ScscfRegisterSbb;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.session.CallSessionSbb;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Terminal events free the entity through its local object (JAIN SLEE 1.1 §6.3):
 * {@code SbbLocalObject.remove()} runs {@code sbbRemove} and publishes the removal the IES
 * cleanup listens to (refs/VirtualThreadSbbEntityPool.java:753-775).
 */
class SbbEntityRemovalTest {

    /** Container local object: records the removal request. */
    static final class RecordingLocalObject implements SbbLocalObject {
        boolean removed;

        @Override public Sbb getSbb() { return null; }
        @Override public SbbID getSbbID() { return null; }
        @Override public int getPriority() { return 0; }
        @Override public void setPriority(int priority) { }
        @Override public void remove() { removed = true; }
        @Override public boolean isRemoved() { return removed; }
    }

    /** Minimal SbbContext; only getSbbLocalObject() is used by the lifecycle helper. */
    static final class RecordingContext implements SbbContext {
        final RecordingLocalObject local = new RecordingLocalObject();

        @Override public ServiceID getService() { return null; }
        @Override public SbbLocalObject getSbbLocalObject() { return local; }
        @Override public TimerPort getTimerFacility() { return null; }
        @Override public ActivityContextNamingFacility getActivityContextNamingFacility() { return null; }
        @Override public TracePort getTracer(String name) { return null; }
        @Override public UsagePort getUsageFacility() { return null; }
    }

    private static RecordingContext bind(Sbb sbb) {
        RecordingContext ctx = new RecordingContext();
        sbb.setSbbContext(ctx);
        return ctx;
    }

    @Test
    void proxyRemovesTheDialogOnByeButNotOnAck() {
        ProxySbb bye = new ProxySbb();
        RecordingContext ctx = bind(bye);
        bye.onEvent(new SipByeEvent("call-bye"), null);
        assertTrue(ctx.local.removed, "BYE ends the dialog");

        ProxySbb ack = new ProxySbb();
        RecordingContext ackCtx = bind(ack);
        ack.onEvent(new SipAckEvent("call-ack"), null);
        assertFalse(ackCtx.local.removed, "ACK continues the dialog");
    }

    @Test
    void registrationRemovesTheEntityOfARejectedRegister() {
        SipIngressAclService denyAll = new SipIngressAclService() {
            @Override public boolean isAllowed(String peerIp) { return false; }
        };
        RegistrationSbb sbb = new RegistrationSbb(denyAll);
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new SipRegisterEvent("reg-1", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:ue@10.0.0.1", 3600), null);
        assertTrue(ctx.local.removed, "a failed REGISTER leaves no entity");
    }

    @Test
    void iceRemovesTheEntityWhenTheSessionFails() {
        IceNegotiationSbb failed = new IceNegotiationSbb();
        RecordingContext ctx = bind(failed);
        failed.onEvent(new IceFailedEvent("ice-1", "no pair"), null);
        assertTrue(ctx.local.removed);

        IceNegotiationSbb candidates = new IceNegotiationSbb();
        RecordingContext candidateCtx = bind(candidates);
        candidates.onEvent(new IceCandidateEvent("ice-1", List.of()), null);
        assertFalse(candidateCtx.local.removed, "candidates continue the ICE session");
    }

    @Test
    void fsMonitorRemovesTheChannelEntityOnHangup() {
        FreeSwitchMonitorSbb sbb = new FreeSwitchMonitorSbb();
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new FsChannelEvent("CHANNEL_HANGUP", "uuid-1", Map.of()), null);
        assertTrue(ctx.local.removed);
    }

    @Test
    void callSessionRemovesTheChannelEntityOnHangup() {
        CallSessionSbb sbb = new CallSessionSbb.$Concrete();
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new FsChannelEvent("CHANNEL_HANGUP", "uuid-1", Map.of()), null);
        assertTrue(ctx.local.removed);
    }

    @Test
    void diameterCxKeepsTheRequestEntityUntilTheAnswer() {
        DiameterCxSbb sbb = new DiameterCxSbb.$Concrete();
        RecordingContext ctx = bind(sbb);
        // The UAR request is asynchronous: its UAA answer still has to converge on the
        // entity, so the request must not free it.
        sbb.onEvent(new DiameterRequestEvent("sess-1", 16777216L, 318, 1L, 2L, "hss.ims.lab",
                "ims.lab", "elisa.ims.lab", "ims.lab", Map.of()), null);
        assertFalse(ctx.local.removed, "a request does not complete the Diameter transaction");

        // The answer completes it: the entity is freed.
        sbb.onEvent(new DiameterAnswerEvent("sess-1", 16777216L, 318, 2001L, 1L, 2L,
                "hss.ims.lab", "ims.lab", Map.of()), null);
        assertTrue(ctx.local.removed, "the answer completes the Diameter transaction");
    }

    @Test
    void scscfInviteRemovesTheDialogOnTheFinalByeResponse() {
        ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete();
        sbb.setSipCallId("call-1");
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new SipResponseEvent("call-1", 200, "OK", null, null, "BYE",
                List.of(), Map.of()), null);
        assertTrue(ctx.local.removed, "the final answer to BYE ends the dialog");
    }

    @Test
    void scscfRegisterRemovesTheSubscriptionEntityWhenItCannotBeServed() {
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(
                ImsTestSupport.roles(false, false, true, false), null, null, null, null);
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new SipSubscribeEvent("sub-1", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "reg", 3600, List.of()), null);
        assertTrue(ctx.local.removed, "a SUBSCRIBE with no reg event service leaves nothing behind");
    }

    @Test
    void scscfRegisterRemovesTheEntityWhenTheRegisterIsAnswered() {
        ScscfRegisterSbb sbb = new ScscfRegisterSbb(
                ImsTestSupport.roles(false, false, true, false), null, null, null, null);
        RecordingContext ctx = bind(sbb);
        // An unknown Require option-tag is answered 420 (RFC 3261 §8.2.2.3): the
        // REGISTER transaction ends there, so the entity is freed.
        sbb.onEvent(new SipRegisterEvent("reg-420", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:ue@10.0.0.1", 3600, null, null, "10.0.0.1", 5060, "UDP",
                List.of("unknown-tag"), List.of(), List.of(), List.of(), null, null,
                null, null, null), null);
        assertTrue(ctx.local.removed, "the 420 answer ends the REGISTER transaction");
    }

    @Test
    void pcscfKeepsTheDialogUntilTheFinalResponseToBye() {
        PcscfProxySbb sbb = new PcscfProxySbb();
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new SipByeEvent("call-bye"), null);
        assertFalse(ctx.local.removed, "the 200 to the BYE still has to be relayed through this entity");
        sbb.onEvent(new SipResponseEvent("call-bye", 200, "OK", null, null, "BYE", List.of(), Map.of()), null);
        assertTrue(ctx.local.removed, "RFC 3261 §15.1.1: the final response to the BYE ends the session");
    }

    @Test
    void icscfRemovesTheRegistrationEntityAfterTheUar() {
        IcscfRoutingSbb sbb = new IcscfRoutingSbb();
        RecordingContext ctx = bind(sbb);
        sbb.onEvent(new SipRegisterEvent("reg-1", "sip:alice@ims.lab", "sip:alice@ims.lab",
                "sip:ue@10.0.0.1", 3600), null);
        assertTrue(ctx.local.removed, "the UAR continuation keeps no SBB state");
    }

    @Test
    void removalWithoutAContextFailsVisiblyAndIsIdempotent() {
        SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();
        assertFalse(lifecycle.remove(), "no context -> not removed (logged), never a silent success");
        RecordingContext ctx = new RecordingContext();
        lifecycle.bind(ctx);
        assertTrue(lifecycle.remove());
        assertTrue(lifecycle.remove(), "second removal is a no-op success");
    }
}
