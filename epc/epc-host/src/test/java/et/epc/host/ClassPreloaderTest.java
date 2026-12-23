package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.runtime.Startup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** W30 / P1-24: the previous run's classes are loaded at start, without initialisation. */
class ClassPreloaderTest {

    /** Set by the static initialiser of {@link Probe}: must stay false after a preload. */
    static final AtomicBoolean PROBE_INITIALISED = new AtomicBoolean();

    static final class Probe {
        static {
            PROBE_INITIALISED.set(true);
        }
    }

    @Test
    void namesAreTakenFromClassLoadLinesAndHiddenClassesAreSkipped() {
        assertEquals("java.lang.Object", ClassPreloader.className("java.lang.Object source: shared objects file"));
        assertEquals("a.b.C$D", ClassPreloader.className("a.b.C$D source: jar:file:/work/lib/main/x.jar!/"));
        assertNull(ClassPreloader.className(
                "java.lang.invoke.LambdaForm$MH/0x00007f0001234 source: __JVM_LookupDefineClass__"));
        assertNull(ClassPreloader.className("a.b.C$$Lambda source: a.b.C"));
        assertNull(ClassPreloader.className(""));
        assertNull(ClassPreloader.className("[0.012s][info][class,load] a.b.C source: x"));
        assertNull(ClassPreloader.className("noSourceField here"));
    }

    @Test
    void preloadLoadsWithoutInitialisingAndCountsWhatIsGone(@TempDir Path dir) throws Exception {
        Path list = dir.resolve("role.classes.prev");
        Files.write(list, List.of(
                Probe.class.getName() + " source: file:/work/app/",
                "java.util.concurrent.ConcurrentSkipListMap source: jrt:/java.base",
                "et.epc.NoSuchClassAnyMore source: jar:file:/work/lib/main/old.jar!/",
                "java.lang.invoke.LambdaForm$DMH/0x0000000001 source: __JVM_LookupDefineClass__"));

        ClassPreloader.Result r = ClassPreloader.preload(list, getClass().getClassLoader());

        assertEquals(2, r.loaded());
        assertEquals(1, r.failed());
        assertEquals(1, r.skipped());
        assertFalse(PROBE_INITIALISED.get(), "a preloaded class must not run its static initialiser");
    }

    @Test
    void aMissingListIsNotFatal(@TempDir Path dir) {
        ClassPreloader.Result r = ClassPreloader.preload(dir.resolve("absent"), getClass().getClassLoader());
        assertEquals(0, r.loaded());
    }

    @Test
    void preloadRunsBeforeEpcRuntimeBindsTheEndpoints() throws Exception {
        Startup s = ClassPreloader.class.getAnnotation(Startup.class);
        assertNotNull(s);
        assertTrue(s.value() < jakarta.enterprise.inject.spi.ObserverMethod.DEFAULT_PRIORITY);
        assertNull(EpcRuntime.class.getDeclaredMethod("onStart", io.quarkus.runtime.StartupEvent.class)
                .getAnnotation(jakarta.annotation.Priority.class), "EpcRuntime observes at the default priority");
    }
}
