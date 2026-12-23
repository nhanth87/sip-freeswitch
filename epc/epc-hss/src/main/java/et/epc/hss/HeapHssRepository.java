package et.epc.hss;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.SubscriberProfile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Test/lab only. Production HSS uses {@link JdbcHssRepository}. */
public final class HeapHssRepository implements HssRepository, HlrRepository {
    private final ConcurrentHashMap<String, SubscriberRecord> rows = new ConcurrentHashMap<>();
    /** Relational APN profile overlay — heap mirror of {@code epc_apn_profile}. */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, ApnProfileRow>> apnProfiles =
            new ConcurrentHashMap<>();
    /** HLR serving nodes per domain — heap mirror of the V12 location columns. */
    private final ConcurrentHashMap<String, Location> hlrLocations = new ConcurrentHashMap<>();
    /** HLR subscription flags (bearer/teleservice lists, roaming permission). */
    private final ConcurrentHashMap<String, Subscription> hlrSubscriptions = new ConcurrentHashMap<>();
    /** MAP encodings per APN (mirror of map_pdp_type_hex / map_qos_subscribed_hex). */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String[]>> apnMapEncodings =
            new ConcurrentHashMap<>();

    /** One heap APN configuration profile row (mirrors {@code epc_apn_profile}). */
    private record ApnProfileRow(ApnConfig apn, int chargingCharacteristics, boolean defaultApn) {}

    @Override
    public void save(SubscriberRecord rec) {
        rows.put(rec.imsi().digits(), rec);
    }

    @Override
    public Optional<SubscriberRecord> find(Imsi imsi) {
        SubscriberRecord rec = rows.get(imsi.digits());
        return rec == null ? Optional.empty() : Optional.of(withApnProfiles(rec));
    }

    @Override
    public long reserveSqn(Imsi imsi) {
        return row(imsi).reserveSqn();
    }

    @Override
    public void forceSqn(Imsi imsi, long next) {
        row(imsi).forceSqn(next);
    }

    @Override
    public void setServingMme(Imsi imsi, String host) {
        // Mutate the stored row, not find()'s APN-overlay copy (which is discarded).
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec != null) {
            rec.setServingMmeHost(host);
        }
    }

    @Override
    public void setPurged(Imsi imsi, boolean purged) {
        // Mutate the stored row, not find()'s APN-overlay copy (which is discarded).
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec != null) {
            rec.setPurged(purged);
        }
    }

    @Override
    public void setEnabled(Imsi imsi, boolean enabled) {
        find(imsi).ifPresent(r -> {
            SubscriberProfile p = r.profile();
            SubscriberProfile np = new SubscriberProfile(
                    p.imsi(), p.msisdn(), enabled, p.homePlmn(), p.apns(),
                    p.defaultApn(), p.subscribedQos(), p.chargingCharacteristics());
            SubscriberRecord nr = new SubscriberRecord(np, r.sqn());
            copyVolatileState(r, nr);
            rows.put(r.imsi().digits(), nr);
        });
    }

    @Override
    public void setImsScscf(Imsi imsi, String uri) {
        // Mutate the stored row, not find()'s APN-overlay copy (which is discarded).
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec != null) {
            rec.setImsScscfUri(uri);
        }
    }

    @Override
    public void setScscfRoute(Imsi imsi, ScscfRoute route) {
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec == null || route == null) {
            return;
        }
        rec.setImsScscfUri(route.name());
        rec.setScscfOriginHost(route.originHost());
        rec.setScscfOriginRealm(route.originRealm());
    }

    @Override
    public Optional<ScscfRoute> scscfRoute(Imsi imsi) {
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec == null) {
            return Optional.empty();
        }
        String name = rec.imsScscfUri() != null ? rec.imsScscfUri() : rec.scscfUri();
        return name == null ? Optional.empty()
                : Optional.of(new ScscfRoute(name, rec.scscfOriginHost(), rec.scscfOriginRealm()));
    }

    @Override
    public void resetSqn(Imsi imsi, long sqn) {
        row(imsi).resetSqn(sqn);
    }

    @Override
    public Optional<SubscriberRecord> findByImpi(String impi) {
        String norm = norm(impi);
        if (norm.isBlank()) {
            return Optional.empty();
        }
        String user = userPart(norm);
        return rows.values().stream().filter(r -> {
            String rimp = r.impi();
            return (rimp != null && norm.equalsIgnoreCase(rimp))
                    || r.imsi().digits().equals(user);
        }).findFirst();
    }

    @Override
    public Optional<SubscriberRecord> findByImpu(String impu) {
        String norm = stripSip(impu);
        if (norm.isBlank()) {
            return Optional.empty();
        }
        String user = userPart(norm);
        return rows.values().stream().filter(r -> {
            for (String v : r.impus()) {
                if (stripSip(v).equalsIgnoreCase(norm)) {
                    return true;
                }
            }
            String rimp = r.impi();
            if (rimp != null && stripSip(rimp).equalsIgnoreCase(norm)) {
                return true;
            }
            String msisdn = r.profile().msisdn();
            return r.imsi().digits().equals(user)
                    || (msisdn != null && msisdn.equals(user));
        }).findFirst();
    }

    @Override
    public void saveImsIdentity(Imsi imsi, String impi, List<String> impus, String serviceProfileJson) {
        // Mutate the stored row, not find()'s APN-overlay copy (which is discarded).
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec == null) {
            return;
        }
        rec.setImpi(impi);
        rec.setImpus(impus);
        rec.setServiceProfileJson(serviceProfileJson);
    }

    @Override
    public void setImpuRegState(Imsi imsi, String state, String scscfUri) {
        // Mutate the stored row, not find()'s APN-overlay copy (which is discarded).
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec == null) {
            return;
        }
        rec.setImpuRegState(state);
        rec.setScscfUri(scscfUri);
    }

    @Override
    public String locateScscf(Imsi imsi) {
        return find(imsi).map(r -> {
            String uri = r.scscfUri();
            if (uri != null && !uri.isBlank()) {
                return uri;
            }
            return r.imsScscfUri();
        }).orElse(null);
    }

    @Override
    public int size() {
        return rows.size();
    }

    @Override
    public List<SubscriberRecord> findAll() {
        List<SubscriberRecord> out = new ArrayList<>(rows.size());
        for (SubscriberRecord rec : rows.values()) {
            out.add(withApnProfiles(rec));
        }
        return out;
    }

    @Override
    public void upsertApnProfile(Imsi imsi, ApnConfig apn, int chargingCharacteristics, boolean defaultApn) {
        apnProfiles.computeIfAbsent(imsi.digits(), k -> new ConcurrentHashMap<>())
                .put(apn.apn(), new ApnProfileRow(apn, chargingCharacteristics, defaultApn));
    }

    @Override
    public void deleteApnProfile(Imsi imsi, String apn) {
        ConcurrentHashMap<String, ApnProfileRow> m = apnProfiles.get(imsi.digits());
        if (m != null) {
            m.remove(apn);
        }
    }

    // ------------------------------------------------------------------ HLR (MAP)

    @Override
    public Location location(Imsi imsi) {
        return hlrLocations.getOrDefault(imsi.digits(), Location.NONE);
    }

    @Override
    public Subscription subscription(Imsi imsi) {
        return hlrSubscriptions.getOrDefault(imsi.digits(), Subscription.DEFAULT);
    }

    @Override
    public List<ApnMapData> apnMapData(Imsi imsi) {
        ConcurrentHashMap<String, String[]> encodings = apnMapEncodings.get(imsi.digits());
        List<ApnMapData> out = new ArrayList<>();
        ConcurrentHashMap<String, ApnProfileRow> profiles = apnProfiles.get(imsi.digits());
        if (profiles == null) {
            return out;
        }
        List<ApnProfileRow> ordered = new ArrayList<>(profiles.values());
        ordered.sort(Comparator.comparing(r -> r.apn().apn()));
        for (ApnProfileRow r : ordered) {
            String[] enc = encodings == null ? null : encodings.get(r.apn().apn());
            out.add(new ApnMapData(r.apn().apn(), r.apn().pdnType().name(),
                    r.chargingCharacteristics(), enc == null ? null : enc[0],
                    enc == null ? null : enc[1]));
        }
        return out;
    }

    @Override
    public void setVlrLocation(Imsi imsi, String vlrNumber, String mscNumber) {
        hlrLocations.compute(imsi.digits(), (k, old) -> new Location(vlrNumber, mscNumber,
                old == null ? null : old.sgsnNumber(), old == null ? null : old.sgsnAddress()));
        clearPurged(imsi);
    }

    @Override
    public void setSgsnLocation(Imsi imsi, String sgsnNumber, String sgsnAddress) {
        hlrLocations.compute(imsi.digits(), (k, old) -> new Location(
                old == null ? null : old.vlrNumber(), old == null ? null : old.mscNumber(),
                sgsnNumber, sgsnAddress));
        clearPurged(imsi);
    }

    /** A fresh location update clears the purge mark, as the JDBC statement does. */
    private void clearPurged(Imsi imsi) {
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec != null) {
            rec.setPurged(false);
        }
    }

    @Override
    public void clearVlrLocation(Imsi imsi) {
        hlrLocations.computeIfPresent(imsi.digits(), (k, old) -> new Location(null, null,
                old.sgsnNumber(), old.sgsnAddress()));
    }

    @Override
    public void clearSgsnLocation(Imsi imsi) {
        hlrLocations.computeIfPresent(imsi.digits(), (k, old) -> new Location(
                old.vlrNumber(), old.mscNumber(), null, null));
    }

    @Override
    public void setApnMapEncodings(Imsi imsi, String apn, String pdpTypeHex, String qosSubscribedHex) {
        apnMapEncodings.computeIfAbsent(imsi.digits(), k -> new ConcurrentHashMap<>())
                .compute(apn, (k, old) -> new String[] {
                        pdpTypeHex == null && old != null ? old[0] : pdpTypeHex,
                        qosSubscribedHex == null && old != null ? old[1] : qosSubscribedHex});
    }

    /** Test/lab provisioning of the HLR-only subscription flags (no admin field yet). */
    public void setHlrSubscription(Imsi imsi, String bearerServicesCsv, String teleservicesCsv,
                                   boolean roamingAllowed) {
        hlrSubscriptions.put(imsi.digits(),
                new Subscription(bearerServicesCsv, teleservicesCsv, roamingAllowed));
    }

    /**
     * Overlay relational APN profile rows onto the record when present; with no rows the
     * saved profile stays untouched (back-compat with the {@code apns_csv} era).
     */
    private SubscriberRecord withApnProfiles(SubscriberRecord rec) {
        ConcurrentHashMap<String, ApnProfileRow> m = apnProfiles.get(rec.imsi().digits());
        if (m == null || m.isEmpty()) {
            return rec;
        }
        List<ApnProfileRow> ordered = new ArrayList<>(m.values());
        ordered.sort(Comparator.comparing(r -> r.apn().apn()));
        SubscriberProfile p = rec.profile();
        List<ApnConfig> apns = new ArrayList<>(ordered.size());
        String defaultApn = null;
        for (ApnProfileRow r : ordered) {
            apns.add(r.apn());
            if (r.defaultApn() && defaultApn == null) {
                defaultApn = r.apn().apn();
            }
        }
        if (defaultApn == null) {
            defaultApn = p.defaultApn();
        }
        SubscriberProfile np = new SubscriberProfile(p.imsi(), p.msisdn(), p.enabled(), p.homePlmn(),
                apns, defaultApn, p.subscribedQos(), p.chargingCharacteristics());
        SubscriberRecord out = new SubscriberRecord(np, rec.sqn());
        copyVolatileState(rec, out);
        return out;
    }

    /**
     * Copy every field that lives outside the immutable {@link SubscriberProfile}. An
     * overlay copy (APN rows) or a flag rebuild must keep all of them: losing one is a
     * silent write loss on the next read.
     */
    private static void copyVolatileState(SubscriberRecord from, SubscriberRecord to) {
        to.setServingMmeHost(from.servingMmeHost());
        to.setPurged(from.purged());
        to.setImsScscfUri(from.imsScscfUri());
        to.setImpi(from.impi());
        to.setImpus(from.impus());
        to.setServiceProfileJson(from.serviceProfileJson());
        to.setImpuRegState(from.impuRegState());
        to.setScscfUri(from.scscfUri());
        to.setScscfOriginHost(from.scscfOriginHost());
        to.setScscfOriginRealm(from.scscfOriginRealm());
    }

    private SubscriberRecord row(Imsi imsi) {
        SubscriberRecord rec = rows.get(imsi.digits());
        if (rec == null) {
            throw new IllegalArgumentException("unknown IMSI");
        }
        return rec;
    }

    private static String norm(String v) {
        return v == null ? "" : v.trim();
    }

    private static String stripSip(String v) {
        String s = norm(v);
        if (s.regionMatches(true, 0, "sip:", 0, 4)) {
            return s.substring(4);
        }
        return s;
    }

    private static String userPart(String v) {
        String s = stripSip(v);
        int at = s.indexOf('@');
        return at > 0 ? s.substring(0, at) : s;
    }
}
