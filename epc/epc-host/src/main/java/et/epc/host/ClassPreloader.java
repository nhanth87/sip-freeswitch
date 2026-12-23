package et.epc.host;

import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.ObserverMethod;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Loads, at start, the classes this node's role loaded in its previous run (W30 / P1-24).
 *
 * <p>The JVM writes the classes it loads to {@code $JVM_AOT_DIR/<role>.classes}
 * ({@code -Xlog:class+load}, see {@code jvm-aot.sh}); the next start passes the previous
 * list as {@code -Djvm.preload.list}. Without it the first transaction loads its classes:
 * JFR of run {@code logs-20261223-103608} shows the first Gx CCR at the PCRF (1.65 s) and the
 * first S6a AIR at the HSS (4.1 s, 2.1 s of it in 62 jar reads) waiting on class reads from
 * the jars while the JVM used 1 to 5 percent CPU, and the PGW-C's 2000 ms Gx timer expired
 * first. Classes are loaded, not initialised ({@code Class.forName(name, false, loader)}):
 * no static initialiser runs early, nothing protocol-visible changes. A name that is gone in
 * the new image is counted and skipped. Hidden classes (lambda forms, run-time proxies)
 * cannot be looked up by name and are skipped.
 */
@Startup(ClassPreloader.PRIORITY)
@ApplicationScoped
public class ClassPreloader {

    /**
     * Before {@link EpcRuntime#onStart} (default observer priority 2500), which binds the
     * Diameter, GTPv2-C and PFCP endpoints. CDI notifies the smaller priority value first.
     */
    public static final int PRIORITY = ObserverMethod.DEFAULT_PRIORITY - 1;

    private static final Logger LOG = LogManager.getLogger(ClassPreloader.class);

    /** System property naming the previous run's class list. */
    public static final String LIST_PROPERTY = "jvm.preload.list";

    /** Counts of one preload pass. */
    public record Result(int loaded, int skipped, int failed, long millis) {}

    @PostConstruct
    void start() {
        String list = System.getProperty(LIST_PROPERTY);
        if (list == null || list.isBlank()) {
            LOG.info("class preload off: no previous class list ({} unset)", LIST_PROPERTY);
            return;
        }
        Result r = preload(Path.of(list), Thread.currentThread().getContextClassLoader());
        LOG.info("class preload list={} loaded={} skipped={} failed={} in {} ms",
                list, r.loaded(), r.skipped(), r.failed(), r.millis());
    }

    /** Load every class named in {@code list} through {@code loader}, without initialising it. */
    public static Result preload(Path list, ClassLoader loader) {
        long t0 = System.nanoTime();
        int loaded = 0;
        int skipped = 0;
        int failed = 0;
        try (BufferedReader in = Files.newBufferedReader(list, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                String name = className(line);
                if (name == null) {
                    skipped++;
                    continue;
                }
                try {
                    Class.forName(name, false, loader);
                    loaded++;
                } catch (ClassNotFoundException | LinkageError e) {
                    failed++;
                }
            }
        } catch (IOException | UncheckedIOException e) {
            LOG.warn("class preload stopped reading {}: {}", list, e.toString());
        }
        return new Result(loaded, skipped, failed, (System.nanoTime() - t0) / 1_000_000L);
    }

    /**
     * The class name of one {@code -Xlog:class+load=info:...:none} line
     * ({@code "a.b.C source: jar:file:/work/lib/main/x.jar!/"}); {@code null} for a hidden
     * class ({@code ".../0x..."}, {@code $$Lambda}) or a line that names no class.
     */
    public static String className(String line) {
        int sp = line.indexOf(' ');
        if (sp <= 0 || !line.startsWith(" source: ", sp)) {
            return null;
        }
        String name = line.substring(0, sp);
        if (name.indexOf('/') >= 0 || name.contains("$$Lambda") || name.startsWith("[")) {
            return null;
        }
        return name;
    }
}
