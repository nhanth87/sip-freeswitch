package et.elisa.ims.reg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendNotify;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipSubscribeEvent;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import et.elisa.persist.ImsBinding;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * TS 24.229 §5.4.2.1.1 (reg event package): SUBSCRIBE is answered 480 (no binding), 403
 * (unauthorised) or 200 + an initial NOTIFY; a network-initiated deregistration sends a
 * terminating NOTIFY (RFC 3680 body) to every subscriber.
 */
class RegEventServiceTest {

    private static RegEventService service(CapturingRa ra, ImsBinding binding) {
        try {
            RegEventService s = new RegEventService();
            ImsTestSupport.set(s, "roles", ImsTestSupport.roles(true, true, true, true));
            ImsTestSupport.set(s, "bindings", new StubBindings(binding));
            ImsTestSupport.set(s, "userData", new CxUserDataStore().shareMemory(
                    new java.util.concurrent.ConcurrentHashMap<>()));
            s.bindSip(ra);
            return s;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SipSubscribeEvent subscribe(String callId, String from, String to) {
        return new SipSubscribeEvent(callId, from, to, "reg", 3600, List.of());
    }

    @Test
    void subscribeWithNoBinding_480() {
        CapturingRa ra = new CapturingRa();
        RegEventService s = service(ra, null);

        s.handleSubscribe(subscribe("c1", "sip:alice@ims.lab", "sip:bob@ims.lab"));

        assertEquals(480, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "step 0: no binding for the Request-URI → 480");
        assertTrue(ra.ofType(SendNotify.class).isEmpty());
    }

    @Test
    void subscribeUnauthorised_403() {
        CapturingRa ra = new CapturingRa();
        RegEventService s = service(ra, binding("sip:bob@ims.lab"));

        // A stranger subscribes to bob's reg state.
        s.handleSubscribe(subscribe("c2", "sip:stranger@ims.lab", "sip:bob@ims.lab"));

        assertEquals(403, ra.ofType(SendResponse.class).getFirst().statusCode(),
                "step 1: an unauthorised subscriber is 403");
        assertTrue(ra.ofType(SendNotify.class).isEmpty());
    }

    @Test
    void subscribeAuthorised_200ThenInitialNotify() {
        CapturingRa ra = new CapturingRa();
        RegEventService s = service(ra, binding("sip:alice@ims.lab"));

        s.handleSubscribe(subscribe("c3", "sip:alice@ims.lab", "sip:alice@ims.lab"));

        assertEquals(200, ra.ofType(SendResponse.class).getFirst().statusCode());
        SendNotify notify = ra.ofType(SendNotify.class).getFirst();
        assertEquals("reg", notify.eventType());
        assertEquals("active", notify.subscriptionState());
        assertEquals(RegEventService.REGINFO_CONTENT_TYPE, notify.contentType());
        assertTrue(notify.body().contains("urn:ietf:params:xml:ns:reginfo"));
        assertTrue(notify.body().contains("sip:alice@ims.lab"));
    }

    @Test
    void networkDeregistration_notifiesSubscriberTerminated() {
        CapturingRa ra = new CapturingRa();
        RegEventService s = service(ra, binding("sip:alice@ims.lab"));

        s.handleSubscribe(subscribe("c4", "sip:alice@ims.lab", "sip:alice@ims.lab"));
        ra.commands.clear();

        s.notifyDeregistered("sip:alice@ims.lab", "sip:alice@10.0.0.8:5060");

        SendNotify notify = ra.ofType(SendNotify.class).getFirst();
        assertEquals("terminated", notify.subscriptionState(),
                "a full deregistration terminates the subscription (§5.4.1.5)");
        assertTrue(notify.body().contains("state=\"terminated\""));
        assertTrue(notify.body().contains("event=\"unregistered\""));
        assertTrue(s.subscribers("sip:alice@ims.lab").isEmpty(), "the subscription is removed");
    }

    private static ImsBinding binding(String impu) {
        ImsBinding b = new ImsBinding();
        b.impu = impu;
        b.contact = "sip:alice@10.0.0.8:5060";
        b.expiresAt = Instant.now().plusSeconds(600);
        return b;
    }

    static final class StubBindings extends BindingStore {
        final ImsBinding binding;

        StubBindings(ImsBinding binding) {
            this.binding = binding;
        }

        @Override
        public Optional<ImsBinding> findLive(String impu) {
            if (binding == null || binding.impu == null) {
                return Optional.empty();
            }
            return binding.impu.equals(impu) ? Optional.of(binding) : Optional.empty();
        }
    }
}
