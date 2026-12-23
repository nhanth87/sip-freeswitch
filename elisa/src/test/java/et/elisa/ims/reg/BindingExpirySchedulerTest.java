package et.elisa.ims.reg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxClient.CxAnswer;
import et.elisa.ims.cx.CxClient.CxCallback;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.persist.ImsBinding;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Expired registration → Cx timeout deregistration (TS 29.228 §6.1.6) + profile cleanup. */
class BindingExpirySchedulerTest {

    static final class ExpiredBindings extends BindingStore {
        final List<ImsBinding> expired;

        ExpiredBindings(ImsBinding... rows) {
            this.expired = List.of(rows);
        }

        @Override public List<ImsBinding> takeExpired() {
            return expired;
        }
    }

    static final class RecordingCx extends CxClient {
        final AtomicReference<String> impi = new AtomicReference<>();
        final AtomicReference<String> impu = new AtomicReference<>();
        final AtomicInteger assignmentType = new AtomicInteger(-1);

        @Override public void sar(String impi, String impu, int assignmentType, String dedupeKey,
                                  CxCallback cb) {
            this.impi.set(impi);
            this.impu.set(impu);
            this.assignmentType.set(assignmentType);
            cb.onAnswer(CxAnswer.answer(CxCodec.saaOk()));
        }
    }

    @Test
    void expiredBindingSendsTimeoutSarAndDropsCachedProfile() {
        ImsBinding b = new ImsBinding();
        b.impu = "sip:alice@ims.lab";
        b.contact = "sip:alice@10.0.0.8:5060";
        b.homeScscfNode = "elisa-1";
        b.expiresAt = Instant.now().minusSeconds(5);
        RecordingCx cx = new RecordingCx();
        CxUserDataStore profiles = new CxUserDataStore()
                .shareMemory(new ConcurrentHashMap<>()).mode("remote");
        profiles.put(CxUserData.fromSubscriber("alice@ims.lab", "sip:alice@ims.lab",
                "123", "{\"skip\":true}"));
        BindingExpiryScheduler scheduler = new BindingExpiryScheduler();
        scheduler.bindings = new ExpiredBindings(b);
        scheduler.cx = cx;
        scheduler.userData = profiles;
        scheduler.hss = new HssLiteService();

        scheduler.safeSweep();

        assertEquals(1, scheduler.lastPurgedCount());
        assertEquals("alice@ims.lab", cx.impi.get());
        assertEquals("sip:alice@ims.lab", cx.impu.get());
        assertEquals(CxCodec.SAT_TIMEOUT_DEREGISTRATION, cx.assignmentType.get());
        assertTrue(profiles.find("sip:alice@ims.lab").isEmpty(),
                "the cached profile goes with the expired registration");
    }

    @Test
    void expiredBindingWithoutKnownImpiIsSkippedVisibly() {
        ImsBinding b = new ImsBinding();
        b.impu = "sip:ghost@ims.lab";
        b.contact = "sip:ghost@10.0.0.9:5060";
        b.homeScscfNode = "elisa-1";
        b.expiresAt = Instant.now().minusSeconds(5);
        RecordingCx cx = new RecordingCx();
        BindingExpiryScheduler scheduler = new BindingExpiryScheduler();
        scheduler.bindings = new ExpiredBindings(b);
        scheduler.cx = cx;
        scheduler.userData = new CxUserDataStore().shareMemory(new ConcurrentHashMap<>());
        scheduler.hss = new HssLiteService() {
            @Override public java.util.Optional<et.elisa.persist.ImsSubscriber> findByImpu(String impu) {
                return java.util.Optional.empty();
            }
        };

        scheduler.safeSweep();

        assertEquals(1, scheduler.lastPurgedCount());
        assertNull(cx.impi.get(), "no IMPI → no SAR is invented");
    }
}
