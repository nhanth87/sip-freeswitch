package et.elisa.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.cluster.CallSession;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.ims.scscf.AsDialogRecord;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.ims.support.ImsTestSupport;
import com.microjainslee.ra.freeswitch.command.FsBgapi;
import com.microjainslee.ra.freeswitch.events.FsApiResponseEvent;
import com.microjainslee.ra.freeswitch.events.FsChannelEvent;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CallSessionSbbTest {

    private static final String UUID = "8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d";
    private static final String TOKEN = "0123456789abcdef0123456789abcdef";
    private static final String ROUTE = "sip:" + TOKEN + "@scscf.ims.lab:5060";

    @Test
    void createExtractsSipAndCaller() {
        AtomicReference<CallSession> captured = new AtomicReference<>();
        CallSessionService stub = new CallSessionService() {
            @Override
            public CallSession upsertFromFs(String fsUuid, String sipCallId, String caller, String callee,
                                            String direction, String state, String fsNodeId) {
                CallSession s = new CallSession(fsUuid, sipCallId, null, caller, null,
                        "elisa-1", fsNodeId, direction, state, java.time.Instant.now(), java.time.Instant.now());
                captured.set(s);
                return s;
            }
        };
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(stub, "fs-1");
        sbb.onChannel(new FsChannelEvent("CHANNEL_CREATE", "uuid-1", Map.of(
                "variable_sip_call_id", "call-abc",
                "Caller-Caller-ID-Number", "251911",
                "Caller-Destination-Number", "1000",
                "Call-Direction", "inbound")));
        assertEquals("uuid-1", captured.get().fsUuid());
        assertEquals("call-abc", captured.get().sipCallId());
        assertEquals("CREATED", captured.get().state());
    }

    @Test
    void hangupEndsSession() {
        AtomicReference<String> ended = new AtomicReference<>();
        CallSessionService stub = new CallSessionService() {
            @Override
            public void endByFsUuid(String fsUuid, String hangupState) {
                ended.set(fsUuid);
            }
        };
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(stub, "fs-1");
        sbb.onChannel(new FsChannelEvent("CHANNEL_HANGUP", "uuid-9", Map.of()));
        assertEquals("uuid-9", ended.get());
    }

    @Test
    void nullService_noThrow() {
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null, "fs-1");
        sbb.onChannel(new FsChannelEvent("CHANNEL_CREATE", "u", Map.of()));
        assertTrue(true);
    }

    @Test
    void channelParkSendsTheCoreCommandsAsBgapi() throws Exception {
        AsDialogRegistry reg = registryWithRecord();
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null, new FsCallControl(reg, List::of), "fs-1");
        injectFsRa(sbb, ra);

        sbb.onChannel(new FsChannelEvent("CHANNEL_PARK", UUID, Map.of(
                "variable_sip_call_id", "call-1",
                "Caller-Destination-Number", "bob")));

        FsBgapi sent = (FsBgapi) ra.commands.getFirst();
        assertTrue(sent.command().startsWith("uuid_transfer " + UUID), sent.command());
        assertEquals(UUID, FsCallControl.channelOfRequest(sent.requestId()));
    }

    @Test
    void channelParkForAnUnknownCallKillsIt() throws Exception {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null,
                new FsCallControl(newRegistry(), List::of), "fs-1");
        injectFsRa(sbb, ra);

        sbb.onChannel(new FsChannelEvent("CHANNEL_PARK", UUID, Map.of(
                "variable_sip_call_id", "nobody")));

        assertEquals("uuid_kill " + UUID + " NO_ROUTE_DESTINATION",
                ((FsBgapi) ra.commands.getFirst()).command());
    }

    @Test
    void eslErrorOnOurCommandEndsTheCall() throws Exception {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null,
                new FsCallControl(newRegistry(), List::of), "fs-1");
        injectFsRa(sbb, ra);

        sbb.onApiResponse(new FsApiResponseEvent(FsCallControl.requestId(UUID, 1),
                "uuid_transfer " + UUID + " ...", "-ERR no such channel", false, true));

        assertEquals("uuid_kill " + UUID + " NORMAL_TEMPORARY_FAILURE",
                ((FsBgapi) ra.commands.getFirst()).command());
    }

    @Test
    void failedUuidKillIsNotRetried() throws Exception {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null,
                new FsCallControl(newRegistry(), List::of), "fs-1");
        injectFsRa(sbb, ra);

        // The kill itself failed (channel already gone): sending uuid_kill again
        // would loop forever, one -ERR response per kill.
        sbb.onApiResponse(new FsApiResponseEvent(FsCallControl.requestId(UUID, 2),
                "uuid_kill " + UUID + " NORMAL_TEMPORARY_FAILURE", "-ERR no such channel", false, true));

        assertTrue(ra.commands.isEmpty(), "kill once only: a failed kill is not retried");
    }

    @Test
    void foreignApiResponseIsIgnored() throws Exception {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null,
                new FsCallControl(newRegistry(), List::of), "fs-1");
        injectFsRa(sbb, ra);

        sbb.onApiResponse(new FsApiResponseEvent("admin-1", "status", "-ERR", false, true));

        assertTrue(ra.commands.isEmpty());
    }

    @Test
    void successfulApiResponseForOurCommandDoesNotKill() throws Exception {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null,
                new FsCallControl(newRegistry(), List::of), "fs-1");
        injectFsRa(sbb, ra);

        sbb.onApiResponse(new FsApiResponseEvent(FsCallControl.requestId(UUID, 1),
                "uuid_answer " + UUID, "+OK", true, true));

        assertTrue(ra.commands.isEmpty());
    }

    @Test
    void hangupWithoutCallIdInTheEventUsesTheStoredSession() {
        AsDialogRegistry reg = registryWithRecord();
        CallSessionService stub = new CallSessionService() {
            @Override
            public java.util.Optional<CallSession> findByFsUuid(String fsUuid) {
                return java.util.Optional.of(new CallSession(fsUuid, "call-1", null, null, null,
                        "elisa-1", "fs-1", "inbound", "ANSWERED",
                        java.time.Instant.now(), java.time.Instant.now()));
            }

            @Override
            public void endByFsUuid(String fsUuid, String hangupState) {
                // no store in this unit test
            }
        };
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(stub,
                new FsCallControl(reg, List::of), "fs-1");

        sbb.onChannel(new FsChannelEvent("CHANNEL_HANGUP", UUID, Map.of()));

        assertTrue(reg.byToken(TOKEN).isEmpty(), "the CMP sipCallId is the fallback key");
    }

    @Test
    void channelUnparkIsNotAControlTrigger() throws Exception {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null,
                new FsCallControl(registryWithRecord(), List::of), "fs-1");
        injectFsRa(sbb, ra);

        sbb.onChannel(new FsChannelEvent("CHANNEL_UNPARK", UUID,
                Map.of("variable_sip_call_id", "call-1")));

        assertTrue(ra.commands.isEmpty(), "only CHANNEL_PARK starts core control");
    }

    @Test
    void hangupRemovesTheOriginalDialogRecord() {
        AsDialogRegistry reg = registryWithRecord();
        CallSessionSbb sbb = new CallSessionSbb.$Concrete(null, new FsCallControl(reg, List::of), "fs-1");

        sbb.onChannel(new FsChannelEvent("CHANNEL_HANGUP", UUID,
                Map.of("variable_sip_call_id", "call-1")));

        assertTrue(reg.byToken(TOKEN).isEmpty());
        assertTrue(reg.byCallId("call-1").isEmpty());
    }

    private static AsDialogRegistry newRegistry() {
        return new AsDialogRegistry(new DialogCheckpointStore().memoryBackend(), 300,
                System::currentTimeMillis);
    }

    private static AsDialogRegistry registryWithRecord() {
        AsDialogRegistry reg = newRegistry();
        reg.put(new AsDialogRecord(TOKEN, "call-1", "sip:bob@ims.lab", "sip:alice@ims.lab",
                "sip:alice@ims.lab", "icid-1", ROUTE, System.currentTimeMillis()));
        return reg;
    }

    private static void injectFsRa(CallSessionSbb sbb,
                                   com.microjainslee.api.RaCommandPort port) throws Exception {
        var field = CallSessionSbb.class.getDeclaredField("fsRa");
        field.setAccessible(true);
        field.set(sbb, port);
    }
}
