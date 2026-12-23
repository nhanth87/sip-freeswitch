package et.epc.hss;

import et.epc.api.Imsi;
import java.util.List;

/**
 * MAP HLR view of the subscriber database (TS 29.002 §8.1.2, §8.1.3, §8.1.6,
 * §8.1.7, §8.8.1). Same tables as the HSS ({@code epc_subscriber},
 * {@code epc_apn_profile}); this interface only adds the per-domain serving
 * node and the MAP-only encodings the HSS model has no field for.
 *
 * <p>Separate from {@link HssRepository} so the S6a/Cx faces and the caching
 * decorator in {@code epc-host} keep their contract. {@link JdbcHssRepository}
 * and {@link HeapHssRepository} implement both.</p>
 */
public interface HlrRepository {

    /** Serving nodes per domain; {@code null} fields = none stored. */
    record Location(String vlrNumber, String mscNumber, String sgsnNumber, String sgsnAddress) {

        public static final Location NONE = new Location(null, null, null, null);
    }

    /** HLR subscription flags not carried by {@link SubscriberRecord}. */
    record Subscription(String bearerServicesCsv, String teleservicesCsv, boolean roamingAllowed) {

        public static final Subscription DEFAULT = new Subscription(null, null, true);
    }

    /** One APN row with the MAP encodings needed by InsertSubscriberData (TS 29.002 §8.8.1). */
    record ApnMapData(String apn, String pdnType, int chargingCharacteristics,
                      String pdpTypeHex, String qosSubscribedHex) {}

    Location location(Imsi imsi);

    Subscription subscription(Imsi imsi);

    List<ApnMapData> apnMapData(Imsi imsi);

    /** Store the CS serving node (TS 29.002 §8.1.2: VLR number + MSC address). */
    void setVlrLocation(Imsi imsi, String vlrNumber, String mscNumber);

    /** Store the PS serving node (TS 29.002 §8.1.7: SGSN number + SGSN address). */
    void setSgsnLocation(Imsi imsi, String sgsnNumber, String sgsnAddress);

    void clearVlrLocation(Imsi imsi);

    void clearSgsnLocation(Imsi imsi);

    /** MAP encodings of one APN row; {@code null} leaves the stored value unchanged. */
    void setApnMapEncodings(Imsi imsi, String apn, String pdpTypeHex, String qosSubscribedHex);
}
