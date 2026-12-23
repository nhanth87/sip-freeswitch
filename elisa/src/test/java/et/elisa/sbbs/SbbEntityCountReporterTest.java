package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@code SBB_ENTITIES} line the soak samples: every surface comes from the real container
 * (pool size, idle slots, lifecycle tracked count, IES convergence index), and the line format
 * is the one {@code tools/p1_stats.py} parses.
 */
class SbbEntityCountReporterTest {

    private MicroSleeContainer container;
    private InitialEventSelectorDispatcher ies;
    private SbbEntityCountReporter reporter;

    @BeforeEach
    void setUp() {
        container = new MicroSleeContainer();
        container.start();
        ies = container.createIesDispatcher();
        reporter = new SbbEntityCountReporter(container, ies, "scscf-1", 60);
    }

    @AfterEach
    void tearDown() {
        if (reporter != null) {
            reporter.close();
        }
        if (container != null && container.getState() == MicroSleeContainer.State.STARTED) {
            container.stop();
        }
    }

    @Test
    void lineHasEverySurfaceInTheParsedFormat() {
        SbbEntityCountReporter.Counts c = new SbbEntityCountReporter.Counts("scscf-1", 7, 3, 8, 2);
        assertEquals("SBB_ENTITIES node=scscf-1 entities=7 idle_slots=3 tracked=8 convergence=2", c.line());
    }

    @Test
    @Timeout(30)
    void sampleReadsTheLiveContainer() throws Exception {
        SbbEntityCountReporter.Counts before = reporter.sample();
        assertEquals("scscf-1", before.node());
        assertTrue(before.entities() >= 0, "pool size is a real count");
        assertTrue(before.idleSlots() >= 0);
        assertTrue(before.tracked() >= 0);
        assertEquals(0, before.convergence(), "nothing converged yet");

        container.registerSbbType(ProxySbb.class, ProxySbb::new);
        container.mapEventToSbb(SipInviteEvent.class, "ProxySbb");
        ActivityContextInterface aci = container.getNullActivityFactory().createNullActivity("counts-1");
        container.routeEvent(new SipInviteEvent("call-counts", "sip:a@ims.lab", "sip:b@ims.lab",
                null, List.of(), List.of(), List.of(), null, null), aci);

        long deadline = System.currentTimeMillis() + 10_000;
        SbbEntityCountReporter.Counts during = reporter.sample();
        // The convergence entry is added at dispatch, the lifecycle state on the SBB
        // worker thread (MicroSleeContainer$3.run: create/postCreate/activate), so both
        // are awaited here - reading tracked at the first convergence sample raced it.
        while ((during.convergence() == 0 || during.tracked() <= before.tracked())
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
            during = reporter.sample();
        }
        assertEquals(1, during.convergence(), "the INVITE convergence entry is visible");
        assertTrue(during.entities() > before.entities(), "the new entity is visible");
        assertTrue(during.tracked() > before.tracked(), "the lifecycle manager tracks it");
    }

    @Test
    void startIsDisabledByANonPositiveIntervalAndCloseIsIdempotent() {
        SbbEntityCountReporter off = new SbbEntityCountReporter(container, ies, "n1", 0);
        off.start();
        off.close();
        off.close();
        reporter.start();
        reporter.start();
        reporter.close();
        reporter.close();
    }
}
