package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.elisa.ims.cx.DiameterCxSbb;
import et.elisa.ims.scscf.ScscfInviteSbb;
import et.elisa.session.CallSessionSbb;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The CMP SBBs on the <b>real</b> container, wired in ElisaBootstrap's order: container start (auto-deploy of the
 * classpath index), SBB types, event mapping, then the RA with its three ports ({@link RaEndpointPort},
 * {@link RaCommandPort}, {@link RaBootstrapPort}). The inbound event goes through {@link RaBootstrapPort#fireEvent}
 * as the Diameter RA sends it.
 *
 * <p>Regression of the P1 runs of 2026-12-22 06:29 to 21:52: w31 made these SBB classes concrete, auto-deploy then
 * created one bare instance per class before the RAs existed ("Unresolved @InjectRa"), the event mapped by name went
 * to that instance, and every Cx answer was lost. The SBB class must stay abstract (JAIN SLEE component shape), and
 * the event must reach an entity built by the registered factory, holding the RA command port.
 */
class SbbComponentWiringContainerTest {

    private static final String DIAMETER_RA = "diameter-ra";

    private MicroSleeContainer container;
    private final List<DiameterCxSbb.$Concrete> created = new CopyOnWriteArrayList<>();
    private final RecordingRa ra = new RecordingRa();

    @BeforeEach
    void setUp() {
        container = new MicroSleeContainer();
        container.start();
        container.registerSbbType(DiameterCxSbb.$Concrete.class, () -> {
            DiameterCxSbb.$Concrete sbb = new DiameterCxSbb.$Concrete(null, null);
            created.add(sbb);
            return sbb;
        });
        container.mapEventToSbb(DiameterRequestEvent.class, DiameterCxSbb.$Concrete.class.getName());
        container.registerRa(ra, ra);
    }

    @AfterEach
    void tearDown() {
        if (container != null && container.getState() == MicroSleeContainer.State.STARTED) {
            container.stop();
        }
    }

    @Test
    void cmpSbbClassesAreAbstractComponentsWithAConcreteClass() {
        for (Class<?> c : List.of(DiameterCxSbb.class, ScscfInviteSbb.class, CallSessionSbb.class)) {
            assertTrue(Modifier.isAbstract(c.getModifiers()), c.getSimpleName() + " must stay abstract");
        }
        for (Class<?> c : List.of(DiameterCxSbb.$Concrete.class, ScscfInviteSbb.$Concrete.class,
                CallSessionSbb.$Concrete.class)) {
            assertTrue(!Modifier.isAbstract(c.getModifiers()) && Sbb.class.isAssignableFrom(c),
                    c.getName() + " must be the instantiable SBB class");
        }
    }

    @Test
    void autoDeployCreatesNoBareSharedInstance() {
        for (String name : List.of("DiameterCxSbb", "ScscfInviteSbb", "CallSessionSbb")) {
            assertNull(container.getSbbLocalObject(name),
                    name + " was auto-deployed as one shared instance without RA ports or collaborators");
        }
    }

    @Test
    @Timeout(60)
    void anEventFiredByTheRaReachesAPooledEntityHoldingTheRaCommandPort() throws Exception {
        RaBootstrapPort port = ra.bootstrap;
        assertTrue(port != null, "the container activates the RA endpoint with its bootstrap port");
        ActivityHandle handle = port.createActivityHandle("cx-sess-1");
        port.fireEvent(new DiameterRequestEvent("cx-sess-1", 16777216L, 300, 1L, 2L, "icscf.ims.lab", "ims.lab",
                "hss.ims.lab", "ims.lab", Map.of()), handle, null);

        await(() -> created.stream().anyMatch(s -> "cx-sess-1".equals(s.getSessionId())),
                "the request must be handled by an entity of the registered factory");
        DiameterCxSbb.$Concrete handler = created.stream()
                .filter(s -> "cx-sess-1".equals(s.getSessionId())).findFirst().orElseThrow();
        Field f = DiameterCxSbb.class.getDeclaredField("diameterRa");
        f.setAccessible(true);
        Object injected = f.get(handler);
        assertTrue(injected != null, "@InjectRa(diameter-ra) left null on the handling entity");
        // The container wraps the command port (ObservingRaCommandPort); a command must reach our RA.
        ((RaCommandPort) injected).sendCommand(new Probe());
        await(() -> ra.commands.stream().anyMatch(c -> c instanceof Probe),
                "a command through the injected port must reach the RA's command port");
        assertSame(Probe.class, ra.commands.getLast().getClass());
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    private record Probe() implements OutboundCommand {
    }

    /** A test RA with the three ports of the micro-jainslee RA contract. */
    private static final class RecordingRa implements RaEndpointPort, RaCommandPort {
        volatile RaBootstrapPort bootstrap;
        final List<OutboundCommand> commands = new CopyOnWriteArrayList<>();

        @Override public void activate(RaBootstrapPort bootstrap) { this.bootstrap = bootstrap; }
        @Override public void deactivate() { this.bootstrap = null; }
        @Override public String getRaName() { return DIAMETER_RA; }
        @Override public void sendCommand(OutboundCommand command) { commands.add(command); }
    }
}
