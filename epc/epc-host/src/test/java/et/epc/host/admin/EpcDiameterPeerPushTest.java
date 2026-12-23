package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.hss.HeapHssRepository;
import et.epc.hss.HeapSecretStore;
import et.epc.hss.SubscriberRecord;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Honest reporting when no Diameter peer is wired (never a fake success). */
class EpcDiameterPeerPushTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    private static EpcDiameterPeerPush withoutPeer(HeapHssRepository repo) {
        return new EpcDiameterPeerPush(repo, new HeapSecretStore(), null,
                "sip:scscf.ims.lab:5060");
    }

    @Test
    void everyPushReportsNotSentWhenDiameterIsNotWired() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1234567890", true,
                new PlmnId("001", "01"), List.of(ApnConfig.internet()), "internet",
                QosProfile.pilotDefault(), 0), 0L));
        SubscriberRecord rec = repo.find(IMSI).orElseThrow();
        EpcDiameterPeerPush push = withoutPeer(repo);

        for (DiameterPushPort.PushOutcome o : List.of(
                push.clr(IMSI), push.idr(IMSI), push.rtr(rec, 0), push.ppr(rec))) {
            assertFalse(o.sent(), o.command());
            assertEquals("Diameter not wired", o.reason(), o.command());
        }
        assertFalse(push.linkUp());
    }

    /**
     * Coordinator regression (w36 merge): {@code CxService.rtrRequest/pprRequest} now fail
     * visibly when no Cx dialogue Origin-Host/Realm is stored instead of fabricating a
     * destination from the SIP Server-Name. The admin push port must turn that into an
     * honest {@code notSent}, not let it escape to the admin caller.
     */
    @Test
    void rtrAndPprReportNotSentWhenNoCxDialogueRouteIsStored() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1234567890", true,
                new PlmnId("001", "01"), List.of(ApnConfig.internet()), "internet",
                QosProfile.pilotDefault(), 0), 0L));
        repo.saveImsIdentity(IMSI, "impi@ims.lab", List.of("sip:user@ims.lab"),
                "<IMSSubscription/>");
        SubscriberRecord rec = repo.find(IMSI).orElseThrow();
        var endpoint = new com.microjainslee.ra.diameter.DiameterRaEndpoint(
                new com.microjainslee.ra.diameter.DiameterResourceAdaptor());
        EpcDiameterPeerPush push = new EpcDiameterPeerPush(repo, new HeapSecretStore(),
                new et.epc.host.DiameterPeerPort(endpoint), "sip:scscf.ims.lab:5060");

        DiameterPushPort.PushOutcome rtr = push.rtr(rec, 0);
        assertFalse(rtr.sent(), "RTR");
        assertTrue(rtr.reason().contains("Origin-Host"), rtr.reason());

        DiameterPushPort.PushOutcome ppr = push.ppr(rec);
        assertFalse(ppr.sent(), "PPR");
        assertTrue(ppr.reason().contains("Origin-Host"), ppr.reason());
    }
}
