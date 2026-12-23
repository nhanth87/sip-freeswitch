package et.epc.hss;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import java.util.List;
import java.util.Optional;

/**
 * Subscriber + SQN store. Production is Postgres ({@link JdbcHssRepository});
 * heap is tests/lab only. SQN reservation must be atomic on the durable row.
 */
public interface HssRepository {

    void save(SubscriberRecord rec);

    Optional<SubscriberRecord> find(Imsi imsi);

    /** Atomically increment SQN and return the value used in AUTN. */
    long reserveSqn(Imsi imsi);

    void forceSqn(Imsi imsi, long next);

    void setServingMme(Imsi imsi, String host);

    void setPurged(Imsi imsi, boolean purged);

    /** Suspend/resume: flip the enabled flag on the subscriber row. */
    void setEnabled(Imsi imsi, boolean enabled);

    void setImsScscf(Imsi imsi, String uri);

    /**
     * The S-CSCF name stored for a subscriber (TS 29.228 §6.3.1 step 5) together with the
     * Diameter route of the S-CSCF that sent the request: Origin-Host (the Diameter client
     * address compared in §8.1.1) and Origin-Realm (Destination-Host/Realm of RTR/PPR,
     * RFC 6733 §6.1.3).
     */
    record ScscfRoute(String name, String originHost, String originRealm) {

        public ScscfRoute {
            name = blankToNull(name);
            originHost = blankToNull(originHost);
            originRealm = blankToNull(originRealm);
        }

        private static String blankToNull(String v) {
            return v == null || v.isBlank() ? null : v.trim();
        }

        /** Destination-Host for RTR/PPR: the Origin-Host used on the Cx dialogue. */
        public String destinationHost() {
            return originHost;
        }

        /** Destination-Realm for RTR/PPR: the Origin-Realm used on the Cx dialogue. */
        public String destinationRealm() {
            return originRealm;
        }
    }

    /**
     * Persist the S-CSCF name received in a MAR and the Origin-Host/Realm route of that
     * S-CSCF (TS 29.228 §6.3.1 step 5, §8.1.1). Implementations that can store the route
     * override this; the default keeps the name only.
     */
    default void setScscfRoute(Imsi imsi, ScscfRoute route) {
        if (route != null && route.name() != null) {
            setImsScscf(imsi, route.name());
        }
    }

    /** Stored S-CSCF name + Diameter route, or empty when no S-CSCF is assigned. */
    default java.util.Optional<ScscfRoute> scscfRoute(Imsi imsi) {
        String name = locateScscf(imsi);
        return name == null || name.isBlank() ? java.util.Optional.empty()
                : java.util.Optional.of(new ScscfRoute(name, null, null));
    }

    /**
     * TS 33.102 §6.3.5 step 5: after a verified AUTS the HE counter is set to SQN_MS
     * (an assignment, not a maximum). The default is the historical monotonic adoption;
     * durable repositories override it with the exact assignment.
     */
    default void resetSqn(Imsi imsi, long sqn) {
        forceSqn(imsi, sqn);
    }

    /** IMS identity lookup for Cx. Identity is normalized by the implementation. */
    Optional<SubscriberRecord> findByImpi(String impi);

    Optional<SubscriberRecord> findByImpu(String impu);

    /** Persist IMPI / IMPU list / iFC JSON on the subscriber row (no secrets). */
    void saveImsIdentity(Imsi imsi, String impi, List<String> impus, String serviceProfileJson);

    /**
     * Upsert one relational APN configuration profile row ({@code epc_apn_profile},
     * TS 23.008 §2.3). When an IMSI has rows, reads prefer them over the legacy
     * {@code apns_csv} profile on the subscriber row. Cache invalidation rides the
     * decorating repository's mutation path — Postgres stays the source of truth.
     */
    void upsertApnProfile(Imsi imsi, ApnConfig apn, int chargingCharacteristics, boolean defaultApn);

    /** Delete one APN configuration profile row; no-op when absent. */
    void deleteApnProfile(Imsi imsi, String apn);

    /**
     * Persist the IMPU registration state (TS 23.002 / TS 29.228 SAR state machine):
     * {@code NOT_REGISTERED} / {@code REGISTERED} / {@code UNREGISTERED}, together with
     * the S-CSCF URI stored alongside it ({@code null} clears the stored server, e.g.
     * deregistration / RTR). Durable write only — never derived from a cache entry.
     */
    void setImpuRegState(Imsi imsi, String state, String scscfUri);

    /**
     * Locate the stored S-CSCF URI for this subscriber, registration-state aware:
     * the S-CSCF set by SAR (or the legacy assignment column) when present, {@code null}
     * when the IMPU is not registered / no server stored.
     */
    String locateScscf(Imsi imsi);

    /** All durable subscriber rows — used only for a boot-time cache warm, never per request. */
    List<SubscriberRecord> findAll();

    int size();
}
