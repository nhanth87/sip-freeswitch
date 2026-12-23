package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The IES and the removal bus on the <b>real</b> container: real dispatcher, real entity pool,
 * real removal bus. Proves that one dialog keeps one entity and that a finished dialog leaves
 * neither an entity nor a convergence entry behind.
 *
 * <p>The container auto-deploys the SBB types of the generated index at start, so the pool is
 * not empty at the beginning; every count here is a delta against that baseline.
 */
class SbbEntityLifecycleContainerTest {

    private MicroSleeContainer container;
    private InitialEventSelectorDispatcher ies;
    private int baseline;

    @BeforeEach
    void setUp() {
        container = new MicroSleeContainer();
        container.start();
        container.registerSbbType(ProxySbb.class, ProxySbb::new);
        container.mapEventToSbb(SipInviteEvent.class, "ProxySbb");
        container.mapEventToSbb(SipAckEvent.class, "ProxySbb");
        container.mapEventToSbb(SipByeEvent.class, "ProxySbb");
        ies = container.createIesDispatcher();
        baseline = container.getSbbEntityPool().size();
    }

    @AfterEach
    void tearDown() {
        if (container != null && container.getState() == MicroSleeContainer.State.STARTED) {
            container.stop();
        }
    }

    private static SipInviteEvent invite(String callId) {
        return new SipInviteEvent(callId, "sip:alice@ims.lab", "sip:bob@ims.lab", null,
                List.of(), List.of(), List.of(), null, null);
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    @Timeout(60)
    void oneDialogKeepsOneEntityAndByeFreesIt() {
        ActivityContextInterface aci = container.getNullActivityFactory().createNullActivity("dialog-1");
        container.routeEvent(invite("call-1"), aci);
        await(() -> container.getSbbEntityPool().size() == baseline + 1,
                "INVITE must create one entity");
        assertEquals(1, ies.activeConvergenceCount());

        container.routeEvent(new SipAckEvent("call-1"), aci);
        container.routeEvent(invite("call-1"), aci);
        assertEquals(baseline + 1, container.getSbbEntityPool().size(),
                "ACK and a re-INVITE stay on the dialog entity");

        container.routeEvent(new SipByeEvent("call-1"), aci);
        await(() -> container.getSbbEntityPool().size() == baseline, "BYE must remove the entity");
        await(() -> ies.activeConvergenceCount() == 0, "BYE must free the convergence entry");
        assertTrue(container.getEntityRemovalCount() >= 1);
    }

    @Test
    @Timeout(60)
    void aSecondActivityOfTheSameDialogConvergesOnTheSameEntity() {
        ActivityContextInterface first = container.getNullActivityFactory().createNullActivity("act-1");
        container.routeEvent(invite("call-3"), first);
        await(() -> container.getSbbEntityPool().size() == baseline + 1,
                "INVITE must create one entity");

        // A different activity (the RA creates one per activity handle) carrying the
        // same Call-ID: without IES this would allocate a second entity.
        ActivityContextInterface second = container.getNullActivityFactory().createNullActivity("act-2");
        container.routeEvent(new SipAckEvent("call-3"), second);
        assertEquals(baseline + 1, container.getSbbEntityPool().size(),
                "the convergence key must route the second activity to the same entity");
        assertEquals(1, ies.activeConvergenceCount());

        container.routeEvent(new SipByeEvent("call-3"), second);
        await(() -> container.getSbbEntityPool().size() == baseline, "BYE must remove the entity");
        await(() -> ies.activeConvergenceCount() == 0, "BYE must free the convergence entry");
    }

    @Test
    @Timeout(60)
    void aDeadEntityIsNotFoundUnderItsOldKey() {
        ActivityContextInterface aci = container.getNullActivityFactory().createNullActivity("dialog-2");
        container.routeEvent(invite("call-2"), aci);
        await(() -> container.getSbbEntityPool().size() == baseline + 1,
                "INVITE must create one entity");
        container.routeEvent(new SipByeEvent("call-2"), aci);
        await(() -> container.getSbbEntityPool().size() == baseline, "BYE must remove the entity");

        // A late in-dialog event is non-initial and the entity is gone: §7.5.5 drops it.
        container.routeEvent(new SipAckEvent("call-2"), aci);
        assertEquals(baseline, container.getSbbEntityPool().size(),
                "no entity may be resurrected for it");
        assertEquals(0, ies.activeConvergenceCount());
    }
}
