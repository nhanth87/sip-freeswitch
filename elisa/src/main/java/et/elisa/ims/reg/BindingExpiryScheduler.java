package et.elisa.ims.reg;

import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.persist.ImsBinding;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Chronos-equivalent lab sweeper: purge expired IMS registration bindings on a timer
 * and tell the HSS (SAR, Server-Assignment-Type = TIMEOUT_DEREGISTRATION, TS 29.228
 * §6.1.6) so the registration does not stay assigned after it expired here.
 */
@ApplicationScoped
public class BindingExpiryScheduler {

    private static final Logger LOG = LogManager.getLogger(BindingExpiryScheduler.class);

    @Inject BindingStore bindings;
    @Inject CxClient cx;
    @Inject CxUserDataStore userData;
    @Inject HssLiteService hss;
    @Inject RegEventService regEvent;

    @ConfigProperty(name = "sf.ims.reg.expiry-sweep-seconds", defaultValue = "30")
    int sweepSeconds;

    private ScheduledExecutorService exec;
    private final AtomicInteger lastPurged = new AtomicInteger();

    void onStart(@Observes StartupEvent ev) {
        int period = Math.max(5, sweepSeconds);
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ims-binding-expiry");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(this::safeSweep, period, period, TimeUnit.SECONDS);
        LOG.info("[IMS] BindingExpiryScheduler every {}s", period);
    }

    void onStop(@Observes ShutdownEvent ev) {
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    void safeSweep() {
        try {
            List<ImsBinding> expired = bindings.takeExpired();
            lastPurged.set(expired.size());
            if (!expired.isEmpty()) {
                LOG.info("[IMS] purged {} expired registration binding(s)", expired.size());
            }
            for (ImsBinding b : expired) {
                onExpired(b);
            }
        } catch (Throwable t) {
            LOG.warn("[IMS] binding expiry sweep soft-fail: {}", t.toString());
        }
    }

    /** Cx timeout deregistration for an expired binding (never blocks: SAR is async). */
    private void onExpired(ImsBinding b) {
        String impu = b.impu;
        String impi = userData == null ? null : userData.privateId(impu).orElse(null);
        if (impi == null && hss != null && cx != null && cx.embedded()) {
            impi = hss.findByImpu(impu).map(s -> s.impi).orElse(null);
        }
        if (userData != null) {
            userData.removeSubscription(impu);
        }
        // TS 24.229 §5.4.1.5: binding expiry is a network-initiated deregistration; one NOTIFY
        // to every subscriber of the reg event package.
        if (regEvent != null) {
            regEvent.notifyDeregistered(impu, b.contact);
        }
        if (impi == null || cx == null) {
            LOG.warn("[IMS] expired binding {} has no known IMPI — no Cx timeout deregistration", impu);
            return;
        }
        cx.sar(impi, impu, CxCodec.SAT_TIMEOUT_DEREGISTRATION, null, a -> {
            if (!a.available() || a.resultCode() == null) {
                LOG.warn("[IMS] timeout SAR failed impu={} outcome={}", impu, a.outcome());
            }
        });
    }

    /** Test / admin hook. */
    public int lastPurgedCount() {
        return lastPurged.get();
    }
}
