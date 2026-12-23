package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import et.elisa.ims.icscf.IcscfRoutingSbb;
import et.elisa.ims.pcscf.PcscfProxySbb;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The I-CSCF and P-CSCF on the <b>real</b> container: after the SIP traffic one node sees for a registration and a
 * call, its entity count must be back at the baseline. Each event is routed on its own activity, as the SIP RA does
 * (one activity per transaction).
 *
 * <p>The I-CSCF does not Record-Route (it is not in the path of the BYE, RFC 3261 §16.6 step 4), so the final
 * response to the INVITE is the last event of a call it will see.
 */
class CscfEntityLeakContainerTest {

    private MicroSleeContainer container;
    private int baseline;
    private int activity;

    @BeforeEach
    void setUp() {
        container = new MicroSleeContainer();
        container.start();
        container.registerSbbType(IcscfRoutingSbb.class, IcscfRoutingSbb::new);
        container.registerSbbType(PcscfProxySbb.class, PcscfProxySbb::new);
        container.createIesDispatcher();
        baseline = container.getSbbEntityPool().size();
    }

    @AfterEach
    void tearDown() {
        if (container != null && container.getState() == MicroSleeContainer.State.STARTED) {
            container.stop();
        }
    }

    private void map(String sbb) {
        for (Class<? extends SleeEvent> t : List.of(SipRegisterEvent.class, SipInviteEvent.class,
                SipByeEvent.class, SipResponseEvent.class)) {
            container.mapEventToSbb(t, sbb);
        }
    }

    private void route(SleeEvent e) {
        ActivityContextInterface aci = container.getNullActivityFactory().createNullActivity("tx-" + (++activity));
        container.routeEvent(e, aci);
    }

    private static SipRegisterEvent register(String callId) {
        return new SipRegisterEvent(callId, "sip:alice@ims.lab", "sip:alice@ims.lab", "sip:ue@10.0.0.1", 3600);
    }

    private static SipResponseEvent response(String callId, int code, String method) {
        return new SipResponseEvent(callId, code, "x", null, null, method, List.of(), Map.of());
    }

    private static SipInviteEvent invite(String callId) {
        return new SipInviteEvent(callId, "sip:alice@ims.lab", "sip:bob@ims.lab", null,
                List.of(), List.of(), List.of(), null, null);
    }

    private void settle(BooleanSupplier condition, String what) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertTrue(condition.getAsBoolean(), what + ": entities=" + container.getSbbEntityPool().size()
                + " baseline=" + baseline);
    }

    @Test
    @Timeout(60)
    void icscfRegistrationLeavesNoEntity() {
        map("IcscfRoutingSbb");
        route(register("reg-1"));
        route(response("reg-1", 401, "REGISTER"));
        route(register("reg-1"));
        route(response("reg-1", 200, "REGISTER"));
        settle(() -> container.getSbbEntityPool().size() == baseline, "I-CSCF REGISTER/401/REGISTER/200");
    }

    @Test
    @Timeout(60)
    void icscfAnsweredCallLeavesNoEntity() {
        map("IcscfRoutingSbb");
        route(invite("call-1"));
        route(response("call-1", 100, "INVITE"));
        route(response("call-1", 180, "INVITE"));
        route(response("call-1", 200, "INVITE"));
        settle(() -> container.getSbbEntityPool().size() == baseline,
                "I-CSCF INVITE/100/180/200 (no BYE: not record-routed)");
    }

    @Test
    @Timeout(60)
    void pcscfCallWithByeLeavesNoEntity() {
        map("PcscfProxySbb");
        route(register("p-reg"));
        route(response("p-reg", 401, "REGISTER"));
        route(register("p-reg"));
        route(response("p-reg", 200, "REGISTER"));
        route(invite("p-call"));
        route(response("p-call", 180, "INVITE"));
        route(response("p-call", 200, "INVITE"));
        route(new SipByeEvent("p-call"));
        route(response("p-call", 200, "BYE"));
        settle(() -> container.getSbbEntityPool().size() == baseline, "P-CSCF registration + call + BYE/200");
        assertEquals(baseline, container.getSbbEntityPool().size());
    }

    /** The I-CSCF's SIP events of P1 run 2026-12-23 00:25, in wire order (REGISTER retransmitted, then a call). */
    @Test
    @Timeout(60)
    void icscfReplayOfRun002505LeavesNoEntity() {
        map("IcscfRoutingSbb");
        String c = "1-1@10.64.0.2";
        for (int i = 0; i < 4; i++) {
            route(register(c));
        }
        route(response(c, 401, "REGISTER"));
        route(register(c));
        route(register(c));
        route(response(c, 200, "REGISTER"));
        settle(() -> container.getSbbEntityPool().size() == baseline, "after the registration");
        route(invite(c));
        route(response(c, 100, "INVITE"));
        route(response(c, 200, "INVITE"));
        settle(() -> container.getSbbEntityPool().size() == baseline, "after the call to 1000");
    }
}
