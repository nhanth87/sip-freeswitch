package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PdnType;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Heap mirror of the HLR view of the subscriber database (TS 29.002 §8.1.2,
 * §8.1.7, §8.1.6): per-domain serving node, MAP-only subscription flags and
 * APN encodings. Same contract as {@link JdbcHssRepository}.
 */
class HeapHssRepositoryHlrTest {

    static final Imsi IMSI = new Imsi("001010000000001");
    static final PlmnId HOME = new PlmnId("001", "01");

    static HeapHssRepository repo() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1234567890", true, HOME,
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0), 0));
        return repo;
    }

    @Test
    void perDomainLocationIsStoredAndClearedIndependently() {
        HeapHssRepository repo = repo();
        assertEquals(HlrRepository.Location.NONE, repo.location(IMSI));

        repo.setVlrLocation(IMSI, "0010100004", "0010100003");
        repo.setSgsnLocation(IMSI, "0010100006", "C0010100");
        assertEquals(new HlrRepository.Location("0010100004", "0010100003", "0010100006", "C0010100"),
                repo.location(IMSI));

        repo.clearVlrLocation(IMSI);
        assertEquals(new HlrRepository.Location(null, null, "0010100006", "C0010100"), repo.location(IMSI),
                "clearing CS keeps the PS location (separate per domain)");

        repo.clearSgsnLocation(IMSI);
        assertEquals(HlrRepository.Location.NONE, repo.location(IMSI));
    }

    @Test
    void subscriptionDefaultsToRoamingAllowed() {
        HeapHssRepository repo = repo();
        assertEquals(HlrRepository.Subscription.DEFAULT, repo.subscription(IMSI));
        assertTrue(repo.subscription(IMSI).roamingAllowed());
        repo.setHlrSubscription(IMSI, "telephony", "telephony", false);
        assertEquals(new HlrRepository.Subscription("telephony", "telephony", false), repo.subscription(IMSI));
    }

    @Test
    void apnMapEncodingsAreReadWithTheApnProfileAndNullKeepsTheOldValue() {
        HeapHssRepository repo = repo();
        repo.upsertApnProfile(IMSI, new ApnConfig("internet", PdnType.IPV4, QosProfile.pilotDefault(),
                false, null), 0x0800, true);
        repo.upsertApnProfile(IMSI, new ApnConfig("ims", PdnType.IPV4V6, QosProfile.pilotDefault(),
                true, null), 0, false);
        repo.setApnMapEncodings(IMSI, "internet", "21", "0B921F");
        repo.setApnMapEncodings(IMSI, "internet", null, "2B921F");

        List<HlrRepository.ApnMapData> rows = repo.apnMapData(IMSI);
        assertEquals(2, rows.size());
        assertEquals("ims", rows.get(0).apn(), "ordered by APN");
        assertEquals(null, rows.get(0).pdpTypeHex());
        assertEquals(new HlrRepository.ApnMapData("internet", "IPV4", 0x0800, "21", "2B921F"), rows.get(1),
                "a null PDP type keeps the stored value, the QoS is replaced");
    }
}
