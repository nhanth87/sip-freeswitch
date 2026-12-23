package et.elisa.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.Sbb;
import com.microjainslee.api.annotations.InitialEventSelect;
import com.microjainslee.core.ies.InitialEventSelectCondition;
import com.microjainslee.core.ies.InitialEventSelectResult;
import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import et.elisa.ims.cx.DiameterCxSbb;
import et.elisa.ims.icscf.IcscfRoutingSbb;
import et.elisa.ims.pcscf.PcscfProxySbb;
import et.elisa.ims.scscf.ScscfInviteSbb;
import et.elisa.ims.scscf.ScscfRegisterSbb;
import et.elisa.session.CallSessionSbb;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P1-27 regression: every SBB type Elisa registers must declare an
 * {@code @InitialEventSelect}, or the dispatcher logs
 * "SBB X has no @InitialEventSelect: every event creates a new entity that is never removed"
 * and allocates a fresh entity per event (refs/IES/InitialEventSelectorDispatcher.java:86-92).
 */
class SbbIesContractTest {

    /** The ten types {@code ElisaBootstrap.registerSbbTypes} registers (for CMP SBBs: their concrete class). */
    static final List<Class<?>> REGISTERED = List.of(
            ProxySbb.class,
            RegistrationSbb.class,
            IceNegotiationSbb.class,
            FreeSwitchMonitorSbb.class,
            CallSessionSbb.$Concrete.class,
            ScscfRegisterSbb.class,
            ScscfInviteSbb.$Concrete.class,
            PcscfProxySbb.class,
            IcscfRoutingSbb.class,
            DiameterCxSbb.$Concrete.class);

    private final InitialEventSelectorDispatcher dispatcher =
            new InitialEventSelectorDispatcher(new RecordingIesPool());

    @Test
    void everyRegisteredSbbTypeDeclaresAnIes() {
        for (Class<?> type : REGISTERED) {
            assertTrue(dispatcher.hasInitialEventSelector(type),
                    type.getSimpleName() + " has no @InitialEventSelect -> one entity per event");
        }
    }

    @Test
    void iesMethodHasTheSignatureTheDispatcherInvokes() {
        for (Class<?> type : REGISTERED) {
            List<Method> methods = List.of(type.getDeclaredMethods()).stream()
                    .filter(m -> m.isAnnotationPresent(InitialEventSelect.class))
                    .toList();
            assertEquals(1, methods.size(), type.getSimpleName() + ": exactly one IES method");
            Method m = methods.getFirst();
            assertEquals(1, m.getParameterCount(), type.getSimpleName() + ": one parameter");
            assertEquals(InitialEventSelectCondition.class, m.getParameterTypes()[0],
                    type.getSimpleName() + ": parameter is InitialEventSelectCondition");
            assertEquals(InitialEventSelectResult.class, m.getReturnType(),
                    type.getSimpleName() + ": returns InitialEventSelectResult");
            assertTrue(Modifier.isPublic(m.getModifiers()), type.getSimpleName() + ": public");
        }
    }

    /**
     * The dispatcher builds the selector's temporary instance with
     * {@code sbbClass.getDeclaredConstructor().newInstance()}
     * (refs/IES/InitialEventSelectorDispatcher.java:409): an abstract registered type would
     * throw InstantiationException, the IES would be treated as null and every event dropped.
     */
    @Test
    void everyRegisteredSbbTypeIsInstantiableByTheDispatcher() throws Exception {
        for (Class<?> type : REGISTERED) {
            assertFalse(Modifier.isAbstract(type.getModifiers()),
                    type.getSimpleName() + " is abstract: the IES temp instance cannot be created");
            assertNotNull(type.getDeclaredConstructor(), type.getSimpleName() + ": no-arg constructor");
            Object temp = type.getDeclaredConstructor().newInstance();
            assertTrue(temp instanceof Sbb, type.getSimpleName() + ": is an Sbb");
        }
    }
}
