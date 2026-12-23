package et.elisa.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.cluster.CallSessionStore;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.cluster.RegistrationHomeStore;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.hss.JdbcScscfRouteStore;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.ObserverMethod;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * W30 / P1-24: no {@code @ApplicationScoped} bean may do its start-up work inside the first
 * call of a run. Run {@code logs-20261223-002505}: the S-CSCF built its Cx user-data,
 * dialog-checkpoint and registration-home stores while the first REGISTER waited, and the
 * call-session store inside the first INVITE.
 */
class StartupOrderTest {

    /**
     * Beans with a {@code @PostConstruct} that are allowed to stay lazy, and why. A new lazy
     * bean fails {@link #everyBeanWithStartWorkIsBuiltAtBoot()} until it is either
     * {@code @Startup} or listed here with its reason.
     */
    private static final Map<String, String> LAZY_ON_PURPOSE = Map.of(
            "et.elisa.cluster.ElisaInfinispanManager",
            "built at boot by the BEFORE_BOOTSTRAP stores and by ElisaBootstrap (log: [main] ... ready)",
            "et.elisa.recovery.DialogOwnerStore", "built at boot by ElisaBootstrap (log: [main] ... ready)",
            "et.elisa.recovery.SbbRecoveryManagerImpl", "built at boot by ElisaBootstrap (log: [main] ... started)",
            "et.elisa.acl.SipIngressAclService", "used by the SIP ingress from boot (periodic reload in every log)",
            "et.elisa.ims.charging.CgratesClient", "builds an HttpClient only; charging is off in P1",
            "et.elisa.ims.charging.SessionSClient", "builds an HttpClient only; charging is off in P1",
            "et.elisa.ims.charging.PendingChargeSweeper",
            "P1-76: never started today; starting it changes behaviour, decided separately",
            "et.elisa.recovery.SoftHangWatchdog",
            "P1-76: never started today; starting it would flag long stable calls, decided separately");

    @Test
    void storesOpenedInsideTheFirstCallAreBuiltBeforeBootstrap() {
        for (Class<?> c : List.of(DialogCheckpointStore.class, CallSessionStore.class,
                RegistrationHomeStore.class, CxUserDataStore.class, JdbcScscfRouteStore.class)) {
            Startup s = c.getAnnotation(Startup.class);
            assertNotNull(s, c.getSimpleName() + " must be @Startup");
            assertEquals(StartupOrder.BEFORE_BOOTSTRAP, s.value(), c.getSimpleName());
        }
    }

    @Test
    void beforeBootstrapRunsBeforeTheDefaultPriorityBootstrapObserver() throws Exception {
        assertTrue(StartupOrder.BEFORE_BOOTSTRAP < ObserverMethod.DEFAULT_PRIORITY);
        assertEquals(ObserverMethod.DEFAULT_PRIORITY,
                Startup.class.getMethod("value").getDefaultValue(), "Quarkus @Startup default");
        assertTrue(ElisaBootstrap.class.getDeclaredMethod("onStart", io.quarkus.runtime.StartupEvent.class)
                .getParameters()[0].getAnnotation(jakarta.enterprise.event.Observes.class) != null);
        assertTrue(ElisaBootstrap.class.getDeclaredMethod("onStart", io.quarkus.runtime.StartupEvent.class)
                .getAnnotation(jakarta.annotation.Priority.class) == null,
                "ElisaBootstrap observes at the default priority");
    }

    @Test
    void everyBeanWithStartWorkIsBuiltAtBoot() throws Exception {
        Path root = Path.of(ElisaBootstrap.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> lazy = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root.resolve("et/elisa"))) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
                String name = root.relativize(p).toString().replace('/', '.').replaceAll("\\.class$", "");
                if (name.contains("$")) {
                    continue;
                }
                Class<?> c = Class.forName(name, false, getClass().getClassLoader());
                if (!c.isAnnotationPresent(ApplicationScoped.class) || c.isAnnotationPresent(Startup.class)) {
                    continue;
                }
                boolean startWork = false;
                for (Method m : c.getDeclaredMethods()) {
                    startWork |= m.isAnnotationPresent(PostConstruct.class);
                }
                if (startWork && !LAZY_ON_PURPOSE.containsKey(name)) {
                    lazy.add(name);
                }
            }
        }
        assertTrue(lazy.isEmpty(), "lazy @ApplicationScoped beans with @PostConstruct: " + lazy);
    }
}
