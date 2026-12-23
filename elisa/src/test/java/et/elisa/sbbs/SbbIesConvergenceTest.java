package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.freeswitch.events.FsApiResponseEvent;
import com.microjainslee.ra.freeswitch.events.FsChannelEvent;
import com.microjainslee.ra.freeswitch.events.FsHeartbeatEvent;
import com.microjainslee.ra.sipservlet.events.IceCandidateEvent;
import com.microjainslee.ra.sipservlet.events.IceFailedEvent;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipOptionsEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import et.elisa.ims.cx.DiameterCxSbb;
import et.elisa.ims.icscf.IcscfRoutingSbb;
import et.elisa.ims.pcscf.PcscfProxySbb;
import et.elisa.ims.scscf.ScscfInviteSbb;
import et.elisa.ims.scscf.ScscfRegisterSbb;
import et.elisa.session.CallSessionSbb;
import et.elisa.session.FsCallControl;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Convergence keys of the Elisa SBBs, driven through the real
 * {@link InitialEventSelectorDispatcher} and the real {@code SbbEntityPool} contract.
 *
 * <p>The dispatcher semantics under test (refs/IES/InitialEventSelectorDispatcher.java):
 * a live entity under the key wins (181-193), {@code initial=true} allocates when there is
 * none (212-263), {@code initial=false} without an entity is dropped (§7.5.5, 196-210), and
 * removal of the entity frees the key (255-260).
 */
class SbbIesConvergenceTest {

    private RecordingIesPool pool;
    private InitialEventSelectorDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        pool = new RecordingIesPool();
        dispatcher = new InitialEventSelectorDispatcher(pool);
    }

    private String resolve(Class<? extends Sbb> type, SleeEvent event) {
        return dispatcher.resolveTarget(event, null, type);
    }

    private static SipInviteEvent invite(String callId) {
        return new SipInviteEvent(callId, "sip:alice@ims.lab", "sip:bob@ims.lab", null,
                List.of(), List.of(), List.of(), null, null);
    }

    private static SipRegisterEvent register(String callId, String impu) {
        return new SipRegisterEvent(callId, impu, impu, "sip:ue@10.0.0.1", 3600);
    }

    @Test
    void dialogEventsOfOneCallIdConvergeOnOneEntity() {
        String first = resolve(ProxySbb.class, invite("call-1"));
        assertNotNull(first);
        assertEquals(first, resolve(ProxySbb.class, new SipAckEvent("call-1")),
                "ACK of the same dialog must reuse the entity");
        assertEquals(first, resolve(ProxySbb.class, new SipByeEvent("call-1")),
                "BYE of the same dialog must reuse the entity");
        assertEquals(1, dispatcher.activeConvergenceCount());
        assertEquals(1, pool.live());
    }

    @Test
    void differentCallIdsGetDifferentEntities() {
        String a = resolve(ProxySbb.class, invite("call-a"));
        String b = resolve(ProxySbb.class, invite("call-b"));
        assertNotEquals(a, b);
        assertEquals(2, pool.live());
    }

    /**
     * The dispatcher has ONE convergence index for the whole container
     * (refs/IES/InitialEventSelectorDispatcher.java:95): a bare Call-ID key would make two
     * SBB types share an entity. Keys are SBB-prefixed, so each type gets its own.
     */
    @Test
    void theSameCallIdDoesNotShareAnEntityAcrossSbbTypes() {
        String proxy = resolve(ProxySbb.class, invite("shared-call"));
        String scscf = resolve(ScscfInviteSbb.$Concrete.class, invite("shared-call"));
        String pcscf = resolve(PcscfProxySbb.class, invite("shared-call"));
        assertNotEquals(proxy, scscf);
        assertNotEquals(proxy, pcscf);
        assertNotEquals(scscf, pcscf);
        assertEquals(3, pool.live());
    }

    @Test
    void nonInitialEventWithoutEntityIsDropped() {
        assertNull(resolve(ProxySbb.class, new SipAckEvent("never-seen")),
                "§7.5.5: a continue event with no entity is dropped, never a new entity");
        assertEquals(0, pool.live());
    }

    @Test
    void entityRemovalFreesTheConvergenceKey() {
        String id = resolve(ProxySbb.class, invite("call-x"));
        assertEquals(1, dispatcher.activeConvergenceCount());
        pool.remove(id);
        assertEquals(0, dispatcher.activeConvergenceCount(),
                "the removal callback must drop the convergence entry");
        assertNull(resolve(ProxySbb.class, new SipAckEvent("call-x")),
                "a dead entity must not be found under its old key");
        String again = resolve(ProxySbb.class, invite("call-x"));
        assertNotNull(again);
        assertNotEquals(id, again);
    }

    @Test
    void optionsIsAOneShotRequestKeyedApartFromTheDialog() {
        String dialog = resolve(ProxySbb.class, invite("call-opt"));
        String options = resolve(ProxySbb.class, new SipOptionsEvent("call-opt"));
        assertNotEquals(dialog, options, "OPTIONS is not part of the INVITE dialog (RFC 3261 §11)");
        assertEquals(options, resolve(ProxySbb.class, new SipOptionsEvent("call-opt")),
                "a retransmitted OPTIONS stays on its request entity");
    }

    @Test
    void registerConvergesOnTheAddressOfRecord() {
        String alice = resolve(ScscfRegisterSbb.class, register("reg-1", "sip:alice@ims.lab"));
        assertEquals(alice, resolve(ScscfRegisterSbb.class, register("reg-2", "sip:alice@ims.lab")),
                "RFC 3261 §10.2: the registrar identity is the address-of-record");
        String bob = resolve(ScscfRegisterSbb.class, register("reg-3", "sip:bob@ims.lab"));
        assertNotEquals(alice, bob);
    }

    @Test
    void pcscfRegisterAndItsResponseStayOnOneEntity() {
        String reg = resolve(PcscfProxySbb.class, register("reg-call", "sip:alice@ims.lab"));
        String response = resolve(PcscfProxySbb.class,
                new SipResponseEvent("reg-call", 200, "OK", null, null, "REGISTER", List.of(), Map.of()));
        assertEquals(reg, response,
                "the REGISTER response carries only the Call-ID and must reach the REGISTER entity");
    }

    @Test
    void diameterEventsConvergeOnTheSessionId() {
        String answer = resolve(DiameterCxSbb.$Concrete.class, new DiameterAnswerEvent(
                "sess-1", 16777216L, 318, 2001L, 1L, 2L, "hss.ims.lab", "ims.lab", Map.of()));
        assertEquals(answer, resolve(DiameterCxSbb.$Concrete.class, new DiameterRequestEvent(
                "sess-1", 16777216L, 318, 1L, 2L, "hss.ims.lab", "ims.lab", "elisa.ims.lab",
                "ims.lab", Map.of())), "request and answer of one Diameter session converge");
        String other = resolve(DiameterCxSbb.$Concrete.class, new DiameterAnswerEvent(
                "sess-2", 16777216L, 318, 2001L, 3L, 4L, "hss.ims.lab", "ims.lab", Map.of()));
        assertNotEquals(answer, other);
    }

    @Test
    void callSessionConvergesOnTheChannelUuid() {
        String uuid = "8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d";
        String create = resolve(CallSessionSbb.$Concrete.class,
                new FsChannelEvent("CHANNEL_CREATE", uuid, Map.of()));
        assertEquals(create, resolve(CallSessionSbb.$Concrete.class,
                new FsChannelEvent("CHANNEL_HANGUP", uuid, Map.of())),
                "every event of one channel belongs to the same entity");
        assertEquals(create, resolve(CallSessionSbb.$Concrete.class,
                new FsApiResponseEvent(FsCallControl.requestId(uuid, 7), "uuid_transfer " + uuid + " x", "+OK", true, true)),
                "an ESL response continues the channel that issued the command");
        String other = resolve(CallSessionSbb.$Concrete.class,
                new FsChannelEvent("CHANNEL_CREATE", "11111111-2222-3333-4444-555555555555", Map.of()));
        assertNotEquals(create, other);
    }

    @Test
    void callSessionHeartbeatIsOneEntityPerFsNode() {
        String hb = resolve(CallSessionSbb.$Concrete.class,
                new FsHeartbeatEvent("HEARTBEAT", Map.of("FreeSWITCH-Hostname", "fs-a")));
        assertEquals(hb, resolve(CallSessionSbb.$Concrete.class,
                new FsHeartbeatEvent("HEARTBEAT", Map.of("FreeSWITCH-Hostname", "fs-a"))));
        assertNotEquals(hb, resolve(CallSessionSbb.$Concrete.class,
                new FsHeartbeatEvent("HEARTBEAT", Map.of("FreeSWITCH-Hostname", "fs-b"))));
    }

    @Test
    void iceSessionConvergesOnTheCallId() {
        String candidate = resolve(IceNegotiationSbb.class,
                new IceCandidateEvent("ice-1", List.of()));
        assertEquals(candidate, resolve(IceNegotiationSbb.class,
                new IceFailedEvent("ice-1", "timeout")));
        assertNotEquals(candidate, resolve(IceNegotiationSbb.class,
                new IceCandidateEvent("ice-2", List.of())));
    }

    @Test
    void icscfRelaysTheRegisterResponseAfterTheRegisterEntityIsGone() {
        String reg = resolve(IcscfRoutingSbb.class, register("i-reg", "sip:alice@ims.lab"));
        pool.remove(reg); // the I-CSCF REGISTER entity is terminal after the REGISTER (forwarded, Cx done)
        String response = resolve(IcscfRoutingSbb.class,
                new SipResponseEvent("i-reg", 401, "Unauthorized", null, null, "REGISTER", List.of(), Map.of()));
        assertNotNull(response, "RFC 3261 §16.7: a response with no matching transaction is still forwarded");
    }

    @Test
    void pcscfRelaysAResponseWithNoEntity() {
        assertNotNull(resolve(PcscfProxySbb.class,
                new SipResponseEvent("p-late", 200, "OK", null, null, "BYE", List.of(), Map.of())),
                "RFC 3261 §16.7: a response with no matching transaction is still forwarded");
    }

    @Test
    void icscfResponseJoinsItsInviteDialog() {
        String dialog = resolve(IcscfRoutingSbb.class, invite("i-call"));
        assertEquals(dialog, resolve(IcscfRoutingSbb.class,
                new SipResponseEvent("i-call", 180, "Ringing", null, null, "INVITE", List.of(), Map.of())));
    }

    @Test
    void icscfRegisterConvergesOnTheAddressOfRecord() {
        String a = resolve(IcscfRoutingSbb.class, register("i-1", "sip:alice@ims.lab"));
        assertEquals(a, resolve(IcscfRoutingSbb.class, register("i-2", "sip:alice@ims.lab")));
    }
}
