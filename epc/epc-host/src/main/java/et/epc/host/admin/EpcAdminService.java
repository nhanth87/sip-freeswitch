package et.epc.host.admin;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PdnType;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.hss.HeapSecretStore;
import et.epc.hss.HssRepository;
import et.epc.hss.JdbcSecretStore;
import et.epc.hss.SecretStore;
import et.epc.hss.SubscriberRecord;
import et.epc.host.CachingHssRepository;
import et.epc.host.EpcBootstrap;
import et.epc.host.EpcRuntime;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Admin write service for EPC subscribers, APN profiles and IMS identities.
 *
 * <p>Every write runs in one JDBC transaction over {@code epc_subscriber},
 * {@code epc_secret} (through the secret store), {@code epc_apn_profile} /
 * {@code epc_ims_ifc} and {@code epc_admin_audit}: if the audit row cannot be
 * written the action is refused (rollback). {@link CachingHssRepository} is
 * invalidated after every write.</p>
 *
 * <p>Network effect: suspend/delete push S6a CLR (TS 29.272 §7.2.7) and Cx RTR
 * (TS 29.229 §6.1.9); a profile change pushes S6a IDR (TS 29.272 §7.2.9) and Cx
 * PPR (TS 29.229 §6.1.11). The response lists each message and whether it was
 * sent; Ki/OPc are write-only and never appear in a response, log or audit row.</p>
 */
@ApplicationScoped
public class EpcAdminService {

    /** Default PLMN of the lab when the body does not name one. */
    static final String DEFAULT_MCC = "001";
    static final String DEFAULT_MNC = "01";
    static final String DEFAULT_APN = "internet";

    /** Deregistration-Reason Reason-Code PERMANENT_TERMINATION (TS 29.229 §6.3.17). */
    static final int RTR_PERMANENT_TERMINATION = 0;

    @Inject
    EpcRuntime runtime;

    @Inject
    @io.quarkus.agroal.DataSource("epc")
    DataSource dataSource;

    @Inject
    EpcAdminAuditService audit;

    @Inject
    EpcAdminActor actor;

    /** W15: no default KEK in the tree (JdbcSecretStore refuses a missing/public one). */
    @ConfigProperty(name = "epc.hss.secret.kek-hex")
    String kekHex;

    @ConfigProperty(name = "epc.admin.page.max", defaultValue = "200")
    int pageCap;

    @ConfigProperty(name = "epc.hss.scscf-uri", defaultValue = "sip:scscf.ims.lab:5060")
    String scscfUri;

    /** Test seam: repository without an {@link EpcRuntime}. */
    HssRepository repoOverride;
    /** Test seam: Diameter pushes without a live peer. */
    DiameterPushPort pushOverride;

    /* ------------------------------------------------------------------ *
     * Reads                                                               *
     * ------------------------------------------------------------------ */

    /** Paged subscriber list, optionally searched by IMSI / MSISDN / IMPU. */
    public Map<String, Object> listSubscribers(Integer limit, Integer offset, String q) {
        int l = limit == null ? 20 : limit;
        int o = offset == null ? 0 : offset;
        int cap = pageCap < 1 ? 200 : pageCap;
        if (l < 1) {
            l = 20;
        }
        if (l > cap) {
            l = cap;
        }
        if (o < 0) {
            o = 0;
        }
        String search = q == null || q.isBlank() ? null : q.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (SubscriberRecord rec : repo().findAll()) {
            if (matches(rec, search)) {
                matched.add(subscriberView(rec));
            }
        }
        matched.sort((a, b) -> ((String) a.get("imsi")).compareTo((String) b.get("imsi")));
        int from = Math.min(o, matched.size());
        int to = Math.min(from + l, matched.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", matched.subList(from, to));
        out.put("limit", l);
        out.put("offset", o);
        out.put("total", (long) matched.size());
        return out;
    }

    static boolean matches(SubscriberRecord rec, String search) {
        if (search == null) {
            return true;
        }
        if (rec.imsi().digits().contains(search)) {
            return true;
        }
        String msisdn = rec.profile().msisdn();
        if (msisdn != null && msisdn.toLowerCase(Locale.ROOT).contains(search)) {
            return true;
        }
        String impi = rec.impi();
        if (impi != null && impi.toLowerCase(Locale.ROOT).contains(search)) {
            return true;
        }
        for (String impu : rec.impus()) {
            if (impu != null && impu.toLowerCase(Locale.ROOT).contains(search)) {
                return true;
            }
        }
        return false;
    }

    public Map<String, Object> getSubscriber(String imsiDigits) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        SubscriberRecord rec = repo().find(imsi).orElseThrow(
                () -> EpcAdminErrors.notFound("subscriber", imsiDigits));
        return subscriberView(rec);
    }

    /** Serving MME and S-CSCF registration state, readable per subscriber. */
    public Map<String, Object> registrationState(String imsiDigits) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        HssRepository repo = repo();
        SubscriberRecord rec = repo.find(imsi).orElseThrow(
                () -> EpcAdminErrors.notFound("subscriber", imsiDigits));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("imsi", imsi.digits());
        out.put("servingMmeHost", rec.servingMmeHost());
        out.put("impuRegState", rec.impuRegState());
        out.put("scscfUri", rec.scscfUri());
        out.put("imsScscfUri", rec.imsScscfUri());
        out.put("locatedScscf", repo.locateScscf(imsi));
        out.put("purged", rec.purged());
        out.put("enabled", rec.profile().enabled());
        return out;
    }

    /* ------------------------------------------------------------------ *
     * Create / update                                                     *
     * ------------------------------------------------------------------ */

    /** Create a subscriber; duplicate IMSI answers 409. */
    public Map<String, Object> create(String body) {
        Map<String, Object> f = body(body);
        Imsi imsi = EpcAdminValidation.imsi("imsi", str(f, "imsi"));
        if (repo().find(imsi).isPresent()) {
            throw EpadminDuplicate(imsi);
        }
        SubscriberProfile profile = profile(f, imsi, null);
        KeyMaterial keys = keyMaterial(f, imsi);
        SubscriberRecord rec = new SubscriberRecord(profile, 0L);
        applyIms(f, rec, false);
        withTx(c -> {
            insertSubscriber(c, rec);
            writeKeys(c, imsi, keys);
            audit.write(c, actorName(), "subscriber_create", imsi.digits(), "applied",
                    changedFields(profile, keys, false));
        });
        invalidate(imsi);
        SubscriberRecord after = repo().find(imsi).orElse(rec);
        Map<String, Object> out = subscriberView(after);
        out.put("created", true);
        return out;
    }

    private static RuntimeException EpadminDuplicate(Imsi imsi) {
        return EpcAdminErrors.conflict("subscriber", imsi.digits(), null);
    }

    /** Update the EPS profile of an existing subscriber; unknown answers 404. */
    public Map<String, Object> update(String imsiDigits, String body) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        SubscriberRecord existing = requireSubscriber(imsi);
        Map<String, Object> f = body(body);
        SubscriberProfile profile = profile(f, imsi, existing.profile());
        KeyMaterial keys = keyMaterial(f, imsi);
        SubscriberRecord changed = copy(existing, profile);
        applyIms(f, changed, true);
        withTx(c -> {
            updateSubscriberProfile(c, profile);
            if (f.containsKey("impi") || f.containsKey("impus") || f.containsKey("serviceProfileJson")) {
                updateImsIdentity(c, changed);
            }
            writeKeys(c, imsi, keys);
            audit.write(c, actorName(), "subscriber_update", imsi.digits(), "applied",
                    changedFields(profile, keys, true));
        });
        invalidate(imsi);
        SubscriberRecord after = repo().find(imsi).orElse(changed);
        Map<String, Object> out = subscriberView(after);
        out.put("updated", true);
        return withDiameter(out, List.of(push().idr(imsi), push().ppr(after)));
    }

    /* ------------------------------------------------------------------ *
     * Suspend / resume / delete                                           *
     * ------------------------------------------------------------------ */

    public Map<String, Object> suspend(String imsiDigits) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        SubscriberRecord rec = requireSubscriber(imsi);
        DiameterPushPort push = push();
        List<DiameterPushPort.PushOutcome> sent = List.of(
                push.clr(imsi), push.rtr(rec, RTR_PERMANENT_TERMINATION));
        withTx(c -> {
            try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.SUSPEND_SUBSCRIBER)) {
                ps.setString(1, imsi.digits());
                ps.executeUpdate();
            }
            audit.write(c, actorName(), "subscriber_suspend", imsi.digits(), "applied",
                    Map.of("enabled", false, "purged", true));
        });
        invalidate(imsi);
        Map<String, Object> out = base(imsi.digits());
        out.put("suspended", true);
        return withDiameter(out, sent);
    }

    public Map<String, Object> resume(String imsiDigits) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        requireSubscriber(imsi);
        withTx(c -> {
            try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.RESUME_SUBSCRIBER)) {
                ps.setString(1, imsi.digits());
                ps.executeUpdate();
            }
            audit.write(c, actorName(), "subscriber_resume", imsi.digits(), "applied",
                    Map.of("enabled", true, "purged", false));
        });
        invalidate(imsi);
        SubscriberRecord after = requireSubscriber(imsi);
        Map<String, Object> out = base(imsi.digits());
        out.put("resumed", true);
        return withDiameter(out, List.of(push().idr(imsi), push().ppr(after)));
    }

    public Map<String, Object> delete(String imsiDigits) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        SubscriberRecord rec = requireSubscriber(imsi);
        DiameterPushPort push = push();
        List<DiameterPushPort.PushOutcome> sent = List.of(
                push.clr(imsi), push.rtr(rec, RTR_PERMANENT_TERMINATION));
        withTx(c -> {
            try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.DELETE_IMS_IFC)) {
                ps.setString(1, rec.impi() == null ? "" : rec.impi());
                ps.executeUpdate();
            }
            update(c, EpcAdminSql.DELETE_APN_PROFILES, imsi.digits());
            update(c, EpcAdminSql.DELETE_SECRET, imsi.digits());
            update(c, EpcAdminSql.DELETE_SUBSCRIBER, imsi.digits());
            audit.write(c, actorName(), "subscriber_delete", imsi.digits(), "applied",
                    Map.of("impi", rec.impi() == null ? "" : rec.impi()));
        });
        invalidate(imsi);
        Map<String, Object> out = base(imsi.digits());
        out.put("deleted", true);
        return withDiameter(out, sent);
    }

    /* ------------------------------------------------------------------ *
     * Change SIM: new IMSI, new Ki/OPc, SQN reset                         *
     * ------------------------------------------------------------------ */

    public Map<String, Object> changeSim(String imsiDigits, String body) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        SubscriberRecord rec = requireSubscriber(imsi);
        Map<String, Object> f = body(body);
        String newImsiRaw = str(f, "newImsi");
        Imsi newImsi = newImsiRaw == null || newImsiRaw.isBlank()
                ? null : EpcAdminValidation.imsi("newImsi", newImsiRaw);
        if (newImsi != null && repo().find(newImsi).isPresent()) {
            throw EpcAdminErrors.conflict("subscriber", newImsi.digits(), null);
        }
        KeyMaterial keys = keyMaterial(f, imsi);
        boolean resetSqn = bool(f, "resetSqn", false);
        Imsi target = newImsi == null ? imsi : newImsi;
        withTx(c -> {
            if (newImsi != null) {
                rename(c, imsi, newImsi);
            }
            writeKeys(c, target, keys);
            if (resetSqn) {
                update(c, EpcAdminSql.RESET_SQN, target.digits());
            }
            audit.write(c, actorName(), "subscriber_change_sim",
                    imsi.digits() + (newImsi == null ? "" : "->" + newImsi.digits()), "applied",
                    Map.of("newImsi", target.digits(), "keyChanged", keys.present(),
                            "resetSqn", resetSqn));
        });
        invalidate(imsi);
        invalidate(target);
        Map<String, Object> out = base(target.digits());
        out.put("keyChanged", keys.present());
        out.put("resetSqn", resetSqn);
        out.put("applied", true);
        return out;
    }

    private void rename(Connection c, Imsi from, Imsi to) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.RENAME_SUBSCRIBER)) {
            ps.setString(1, to.digits());
            ps.setString(2, to.digits());
            ps.setString(3, from.digits());
            ps.executeUpdate();
        }
        update(c, EpcAdminSql.RENAME_APN_PROFILES, to.digits(), from.digits());
        update(c, EpcAdminSql.RENAME_SECRET, to.digits(), from.digits());
    }

    /* ------------------------------------------------------------------ *
     * APN profiles (QCI / ARP / AMBR)                                     *
     * ------------------------------------------------------------------ */

    public Map<String, Object> upsertApnProfile(String imsiDigits, String apnName, String body) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        String apn = EpcAdminValidation.apn(apnName);
        requireSubscriber(imsi);
        Map<String, Object> f = body(body);
        ApnConfig cfg = apnConfig(apn, f);
        int chargingCharacteristics = intField(f, "chargingCharacteristics", 0, 0xFFFF);
        boolean defaultApn = bool(f, "defaultApn", false);
        withTx(c -> {
            try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.UPSERT_APN_PROFILE)) {
                ps.setString(1, imsi.digits());
                ps.setString(2, apn);
                ps.setString(3, cfg.pdnType().name());
                ps.setInt(4, cfg.qos().qci());
                ps.setInt(5, cfg.qos().arpPriority());
                ps.setBoolean(6, cfg.qos().preemptionCapability());
                ps.setBoolean(7, cfg.qos().preemptionVulnerability());
                ps.setLong(8, cfg.qos().apnAmbrUlBps());
                ps.setLong(9, cfg.qos().apnAmbrDlBps());
                ps.setInt(10, chargingCharacteristics);
                ps.setBoolean(11, defaultApn);
                ps.executeUpdate();
            }
            if (defaultApn) {
                update(c, "UPDATE epc_subscriber SET default_apn = ?, updated_at = now() WHERE imsi = ?",
                        apn, imsi.digits());
            }
            audit.write(c, actorName(), "apn_profile_upsert", imsi.digits() + "/" + apn, "applied",
                    Map.of("qci", cfg.qos().qci(), "arpPriority", cfg.qos().arpPriority(),
                            "apnAmbrUlBps", cfg.qos().apnAmbrUlBps(),
                            "apnAmbrDlBps", cfg.qos().apnAmbrDlBps(),
                            "defaultApn", defaultApn));
        });
        invalidate(imsi);
        Map<String, Object> out = base(imsi.digits());
        out.put("apn", apn);
        out.put("applied", true);
        return withDiameter(out, List.of(push().idr(imsi)));
    }

    public Map<String, Object> deleteApnProfile(String imsiDigits, String apnName) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        String apn = EpcAdminValidation.apn(apnName);
        requireSubscriber(imsi);
        withTx(c -> {
            int n;
            try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.DELETE_APN_PROFILE)) {
                ps.setString(1, imsi.digits());
                ps.setString(2, apn);
                n = ps.executeUpdate();
            }
            if (n == 0) {
                throw EpcAdminErrors.notFound("apn profile", imsi.digits() + "/" + apn);
            }
            audit.write(c, actorName(), "apn_profile_delete", imsi.digits() + "/" + apn,
                    "applied", Map.of());
        });
        invalidate(imsi);
        Map<String, Object> out = base(imsi.digits());
        out.put("apn", apn);
        out.put("deleted", true);
        return withDiameter(out, List.of(push().idr(imsi)));
    }

    /* ------------------------------------------------------------------ *
     * IMS identities (IMPI / IMPUs / iFC)                                 *
     * ------------------------------------------------------------------ */

    public Map<String, Object> setImsIdentity(String imsiDigits, String body) {
        Imsi imsi = EpcAdminValidation.imsi("imsi", imsiDigits);
        SubscriberRecord rec = requireSubscriber(imsi);
        Map<String, Object> f = body(body);
        SubscriberRecord changed = copy(rec, rec.profile());
        applyIms(f, changed, true);
        withTx(c -> {
            updateImsIdentity(c, changed);
            if (changed.impi() != null && changed.serviceProfileJson() != null) {
                try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.UPSERT_IMS_IFC)) {
                    ps.setString(1, changed.impi());
                    ps.setString(2, changed.serviceProfileJson());
                    ps.executeUpdate();
                }
            }
            audit.write(c, actorName(), "ims_identity_set", imsi.digits(), "applied",
                    Map.of("impi", changed.impi() == null ? "" : changed.impi(),
                            "impus", changed.impus(),
                            "serviceProfileChanged", changed.serviceProfileJson() != null));
        });
        invalidate(imsi);
        Map<String, Object> out = base(imsi.digits());
        out.put("impi", changed.impi());
        out.put("impus", changed.impus());
        out.put("applied", true);
        return withDiameter(out, List.of(push().ppr(changed)));
    }

    /* ------------------------------------------------------------------ *
     * Profile / body parsing                                              *
     * ------------------------------------------------------------------ */

    private SubscriberProfile profile(Map<String, Object> f, Imsi imsi, SubscriberProfile base) {
        String msisdn = f.containsKey("msisdn")
                ? EpcAdminValidation.msisdn("msisdn", str(f, "msisdn"))
                : base == null ? null : base.msisdn();
        if (msisdn == null) {
            throw EpcAdminErrors.badRequest("msisdn", "is required");
        }
        String mcc = f.containsKey("mcc")
                ? EpcAdminValidation.mcc(str(f, "mcc"))
                : base == null ? DEFAULT_MCC : base.homePlmn().mcc();
        String mnc = f.containsKey("mnc")
                ? EpcAdminValidation.mnc(str(f, "mnc"))
                : base == null ? DEFAULT_MNC : base.homePlmn().mnc();
        boolean enabled = bool(f, "enabled", base == null || base.enabled());

        QosProfile bq = base == null ? QosProfile.pilotDefault() : base.subscribedQos();
        int qci = EpcAdminValidation.qci("qci",
                longField(f, "qci", bq.qci()));
        int arp = EpcAdminValidation.arp("arpPriority",
                longField(f, "arpPriority", bq.arpPriority()));
        boolean preCap = bool(f, "preemptionCapability", bq.preemptionCapability());
        boolean preVuln = bool(f, "preemptionVulnerability", bq.preemptionVulnerability());
        long ueUl = EpcAdminValidation.bitRate("ueAmbrUlBps",
                longField(f, "ueAmbrUlBps", bq.ueAmbrUlBps()));
        long ueDl = EpcAdminValidation.bitRate("ueAmbrDlBps",
                longField(f, "ueAmbrDlBps", bq.ueAmbrDlBps()));
        QosProfile qos = new QosProfile(qci, arp, preCap, preVuln,
                bq.apnAmbrUlBps(), bq.apnAmbrDlBps(), ueUl, ueDl);

        List<ApnConfig> apns;
        if (f.containsKey("apns")) {
            apns = apnList(f.get("apns"));
        } else if (base != null && !base.apns().isEmpty()) {
            apns = base.apns();
        } else {
            apns = List.of(ApnConfig.internet());
        }

        String defaultApn = f.containsKey("defaultApn")
                ? EpcAdminValidation.apn(str(f, "defaultApn"))
                : base == null ? null : base.defaultApn();
        if (defaultApn == null) {
            defaultApn = apns.get(0).apn();
        }
        final String dapn = defaultApn;
        if (apns.stream().noneMatch(a -> a.apn().equalsIgnoreCase(dapn))) {
            throw EpcAdminErrors.badRequest("defaultApn",
                    "must name one of the configured APNs (" + dapn + " not found)");
        }
        int charging = intField(f, "chargingCharacteristics",
                base == null ? 0 : base.chargingCharacteristics(), 0xFFFF);
        return new SubscriberProfile(imsi, msisdn, enabled, new PlmnId(mcc, mnc),
                apns, defaultApn, qos, charging);
    }

    private List<ApnConfig> apnList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            throw EpcAdminErrors.badRequest("apns", "must be an array");
        }
        if (list.isEmpty()) {
            throw EpcAdminErrors.badRequest("apns", "must not be empty");
        }
        List<ApnConfig> out = new ArrayList<>();
        for (Object x : list) {
            if (!(x instanceof Map<?, ?> m)) {
                throw EpcAdminErrors.badRequest("apns", "each entry must be an object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> a = (Map<String, Object>) m;
            String name = EpcAdminValidation.apn(str(a, "apn"));
            out.add(apnConfig(name, a));
        }
        return out;
    }

    private ApnConfig apnConfig(String apn, Map<String, Object> f) {
        int qci = EpcAdminValidation.qci("qci", longField(f, "qci", 9));
        int arp = EpcAdminValidation.arp("arpPriority", longField(f, "arpPriority", 8));
        boolean preCap = bool(f, "preemptionCapability", false);
        boolean preVuln = bool(f, "preemptionVulnerability", true);
        long ul = EpcAdminValidation.bitRate("apnAmbrUlBps", longField(f, "apnAmbrUlBps", 1_000_000_000L));
        long dl = EpcAdminValidation.bitRate("apnAmbrDlBps", longField(f, "apnAmbrDlBps", 1_000_000_000L));
        boolean ims = bool(f, "ims", "ims".equalsIgnoreCase(apn));
        PdnType pdn = pdnType(str(f, "pdnType"), PdnType.IPV4V6);
        String pcscf = str(f, "pcscfIpv4");
        String dns = str(f, "dnsIpv4");
        QosProfile qos = new QosProfile(qci, arp, preCap, preVuln, ul, dl, ul, dl);
        return new ApnConfig(apn, pdn, qos, ims, pcscf, dns);
    }

    private static PdnType pdnType(String v, PdnType def) {
        if (v == null || v.isBlank()) {
            return def;
        }
        try {
            return PdnType.valueOf(v.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw EpcAdminErrors.badRequest("pdnType", "must be IPV4, IPV6 or IPV4V6");
        }
    }

    /** Ki/OPc/AMF from the body; never echoed back. */
    private record KeyMaterial(byte[] ki, byte[] opc, byte[] amf) {
        boolean present() {
            return ki != null || opc != null;
        }
    }

    private KeyMaterial keyMaterial(Map<String, Object> f, Imsi imsi) {
        String kiRaw = str(f, "ki");
        String opcRaw = str(f, "opc");
        if (kiRaw == null && opcRaw == null) {
            if (f.containsKey("amf")) {
                throw EpcAdminErrors.badRequest("amf", "requires ki/opc");
            }
            return new KeyMaterial(null, null, null);
        }
        // Validate what was given before touching the stored secret.
        String kiHex = kiRaw == null ? null : EpcAdminValidation.hexKey("ki", kiRaw);
        String opcHex = opcRaw == null ? null : EpcAdminValidation.hexKey("opc", opcRaw);
        if (kiHex == null || opcHex == null) {
            // Only one half given: the other must already exist for this IMSI.
            byte[] missing;
            try {
                missing = kiHex == null ? secrets().ki(imsi) : secrets().opc(imsi);
            } catch (IllegalArgumentException e) {
                missing = null;
            }
            if (missing == null) {
                throw EpcAdminErrors.badRequest("ki/opc", "must be given together for a new SIM");
            }
            if (kiHex == null) {
                kiHex = HexFormat.of().formatHex(missing);
            } else {
                opcHex = HexFormat.of().formatHex(missing);
            }
        }
        String amfHex = str(f, "amf");
        byte[] amf;
        if (amfHex != null) {
            if (amfHex.length() != 4 || !amfHex.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
                throw EpcAdminErrors.badRequest("amf", "must be 4 hex characters (2 bytes)");
            }
            amf = HexFormat.of().parseHex(amfHex);
        } else {
            try {
                amf = secrets().amf(imsi);
            } catch (IllegalArgumentException e) {
                amf = HexFormat.of().parseHex("8000");
            }
        }
        return new KeyMaterial(HexFormat.of().parseHex(kiHex), HexFormat.of().parseHex(opcHex), amf);
    }

    private void writeKeys(Connection c, Imsi imsi, KeyMaterial keys) throws SQLException {
        if (!keys.present()) {
            return;
        }
        if (dataSource == null) {
            throw EpcAdminErrors.unavailable("EPC datastore not available");
        }
        new JdbcSecretStore(dataSource, kekHex).put(c, imsi, keys.ki(), keys.opc(), keys.amf());
    }

    private void applyIms(Map<String, Object> f, SubscriberRecord rec, boolean keepExisting) {
        if (f.containsKey("impi")) {
            rec.setImpi(EpcAdminValidation.imsIdentity("impi", str(f, "impi")));
        } else if (!keepExisting) {
            rec.setImpi(null);
        }
        if (f.containsKey("impus")) {
            Object raw = f.get("impus");
            if (!(raw instanceof List<?> list)) {
                throw EpcAdminErrors.badRequest("impus", "must be an array of strings");
            }
            List<String> impus = new ArrayList<>();
            for (Object x : list) {
                impus.add(EpcAdminValidation.imsIdentity("impus", x == null ? null : String.valueOf(x)));
            }
            rec.setImpus(impus);
        } else if (!keepExisting) {
            rec.setImpus(List.of());
        }
        if (f.containsKey("serviceProfileJson")) {
            Object raw = f.get("serviceProfileJson");
            rec.setServiceProfileJson(raw == null ? null : String.valueOf(raw));
        } else if (!keepExisting) {
            rec.setServiceProfileJson(null);
        }
    }

    /* ------------------------------------------------------------------ *
     * SQL writers                                                         *
     * ------------------------------------------------------------------ */

    private void insertSubscriber(Connection c, SubscriberRecord rec) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.INSERT_SUBSCRIBER)) {
            SubscriberProfile p = rec.profile();
            ps.setString(1, p.imsi().digits());
            ps.setString(2, p.msisdn());
            ps.setBoolean(3, p.enabled());
            ps.setString(4, p.homePlmn().mcc());
            ps.setString(5, p.homePlmn().mnc());
            ps.setString(6, p.defaultApn());
            ps.setString(7, apnCsv(p));
            ps.setInt(8, p.subscribedQos().qci());
            ps.setInt(9, p.chargingCharacteristics());
            ps.setLong(10, rec.sqn());
            ps.setString(11, null);
            ps.setBoolean(12, false);
            ps.setString(13, null);
            ps.setString(14, rec.impi());
            ps.setString(15, csv(rec.impus()));
            ps.setString(16, rec.serviceProfileJson());
            ps.setLong(17, p.subscribedQos().ueAmbrUlBps());
            ps.setLong(18, p.subscribedQos().ueAmbrDlBps());
            ps.setString(19, p.imsi().digits());
            ps.executeUpdate();
        }
    }

    private void updateSubscriberProfile(Connection c, SubscriberProfile p) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.UPDATE_SUBSCRIBER_PROFILE)) {
            ps.setString(1, p.msisdn());
            ps.setBoolean(2, p.enabled());
            ps.setString(3, p.homePlmn().mcc());
            ps.setString(4, p.homePlmn().mnc());
            ps.setString(5, p.defaultApn());
            ps.setString(6, apnCsv(p));
            ps.setInt(7, p.subscribedQos().qci());
            ps.setInt(8, p.chargingCharacteristics());
            ps.setLong(9, p.subscribedQos().ueAmbrUlBps());
            ps.setLong(10, p.subscribedQos().ueAmbrDlBps());
            ps.setString(11, p.imsi().digits());
            ps.executeUpdate();
        }
    }

    private void updateImsIdentity(Connection c, SubscriberRecord rec) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(EpcAdminSql.UPDATE_IMS_IDENTITY)) {
            ps.setString(1, rec.impi());
            ps.setString(2, csv(rec.impus()));
            ps.setString(3, rec.serviceProfileJson());
            ps.setString(4, rec.imsi().digits());
            ps.executeUpdate();
        }
    }

    private static void update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    /* ------------------------------------------------------------------ *
     * Transaction                                                         *
     * ------------------------------------------------------------------ */

    @FunctionalInterface
    interface SqlWork {
        void run(Connection c) throws SQLException;
    }

    private void withTx(SqlWork work) {
        DataSource ds = dataSource;
        if (ds == null) {
            throw EpcAdminErrors.unavailable("EPC datastore not available");
        }
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                work.run(c);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                try {
                    c.rollback();
                } catch (SQLException re) {
                    e.addSuppressed(re);
                }
                throw e;
            } finally {
                // Restore the pooled connection state; the connection is closing.
                try {
                    c.setAutoCommit(auto);
                } catch (SQLException ignored) {
                    // best effort on a connection that is about to be closed
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("admin transaction failed: " + e.getMessage(), e);
        }
    }

    /* ------------------------------------------------------------------ *
     * Wiring / helpers                                                    *
     * ------------------------------------------------------------------ */

    HssRepository repo() {
        if (repoOverride != null) {
            return repoOverride;
        }
        EpcBootstrap b = runtime == null ? null : runtime.bootstrap();
        if (b == null || b.hssRepo() == null) {
            throw EpcAdminErrors.unavailable("HSS repository not wired");
        }
        return b.hssRepo();
    }

    DiameterPushPort push() {
        if (pushOverride != null) {
            return pushOverride;
        }
        EpcBootstrap b = runtime == null ? null : runtime.bootstrap();
        if (b == null || b.diameter() == null) {
            return DiameterPushPort.NONE;
        }
        return new EpcDiameterPeerPush(repo(), secrets(), b.diameter(), scscfUri);
    }

    private SecretStore secrets() {
        if (dataSource != null) {
            return new JdbcSecretStore(dataSource, kekHex);
        }
        // No datastore: key reads are only used to complete a half-given Ki/OPc,
        // which then fails as "must be given together" instead of pretending.
        return new HeapSecretStore();
    }

    private SubscriberRecord requireSubscriber(Imsi imsi) {
        return repo().find(imsi).orElseThrow(
                () -> EpcAdminErrors.notFound("subscriber", imsi.digits()));
    }

    private void invalidate(Imsi imsi) {
        HssRepository repo = repo();
        if (repo instanceof CachingHssRepository caching) {
            caching.invalidateSubscriber(imsi);
        }
    }

    private String actorName() {
        return actor == null || actor.actor() == null ? "" : actor.actor();
    }

    private Map<String, Object> base(String imsi) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("imsi", imsi);
        return out;
    }

    private Map<String, Object> withDiameter(Map<String, Object> out,
                                             List<DiameterPushPort.PushOutcome> outcomes) {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (DiameterPushPort.PushOutcome o : outcomes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("command", o.command());
            m.put("sent", o.sent());
            if (!o.sent()) {
                m.put("reason", o.reason());
            }
            messages.add(m);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("linkUp", push().linkUp());
        d.put("messages", messages);
        out.put("diameter", d);
        return out;
    }

    private Map<String, Object> subscriberView(SubscriberRecord rec) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("imsi", rec.imsi().digits());
        out.put("msisdn", rec.profile().msisdn());
        out.put("enabled", rec.profile().enabled());
        out.put("mcc", rec.profile().homePlmn().mcc());
        out.put("mnc", rec.profile().homePlmn().mnc());
        out.put("defaultApn", rec.profile().defaultApn());
        out.put("purged", rec.purged());
        out.put("servingMmeHost", rec.servingMmeHost());
        out.put("imsScscfUri", rec.imsScscfUri());
        out.put("impuRegState", rec.impuRegState());
        out.put("scscfUri", rec.scscfUri());
        out.put("impi", rec.impi());
        out.put("impus", rec.impus());
        out.put("serviceProfileJson", rec.serviceProfileJson());
        out.put("chargingCharacteristics", rec.profile().chargingCharacteristics());
        out.put("ueAmbrUlBps", rec.profile().subscribedQos().ueAmbrUlBps());
        out.put("ueAmbrDlBps", rec.profile().subscribedQos().ueAmbrDlBps());
        List<Map<String, Object>> apns = new ArrayList<>();
        for (ApnConfig a : rec.profile().apns()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("apn", a.apn());
            o.put("pdnType", a.pdnType().name());
            o.put("ims", a.ims());
            o.put("qci", a.qos().qci());
            o.put("arpPriority", a.qos().arpPriority());
            o.put("preemptionCapability", a.qos().preemptionCapability());
            o.put("preemptionVulnerability", a.qos().preemptionVulnerability());
            o.put("apnAmbrUlBps", a.qos().apnAmbrUlBps());
            o.put("apnAmbrDlBps", a.qos().apnAmbrDlBps());
            apns.add(o);
        }
        out.put("apns", apns);
        return out;
    }

    private static Map<String, Object> changedFields(SubscriberProfile p, KeyMaterial keys,
                                                     boolean existed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("msisdn", p.msisdn());
        m.put("enabled", p.enabled());
        m.put("defaultApn", p.defaultApn());
        m.put("qci", p.subscribedQos().qci());
        m.put("arpPriority", p.subscribedQos().arpPriority());
        m.put("ueAmbrUlBps", p.subscribedQos().ueAmbrUlBps());
        m.put("ueAmbrDlBps", p.subscribedQos().ueAmbrDlBps());
        m.put("apns", p.apns().stream().map(ApnConfig::apn).toList());
        m.put("keyChanged", keys.present());
        m.put("created", !existed);
        return m;
    }

    private static SubscriberRecord copy(SubscriberRecord src, SubscriberProfile profile) {
        SubscriberRecord out = new SubscriberRecord(profile, src.sqn());
        out.setServingMmeHost(src.servingMmeHost());
        out.setPurged(src.purged());
        out.setImsScscfUri(src.imsScscfUri());
        out.setImpi(src.impi());
        out.setImpus(src.impus());
        out.setServiceProfileJson(src.serviceProfileJson());
        out.setImpuRegState(src.impuRegState());
        out.setScscfUri(src.scscfUri());
        return out;
    }

    private static String apnCsv(SubscriberProfile p) {
        StringBuilder b = new StringBuilder();
        for (ApnConfig a : p.apns()) {
            if (!b.isEmpty()) {
                b.append(',');
            }
            b.append(a.apn());
            if (a.ims()) {
                b.append(":ims");
            }
        }
        return b.toString();
    }

    private static String csv(List<String> values) {
        return values == null || values.isEmpty() ? "" : String.join(",", values);
    }

    /* ---------------------------- body helpers ---------------------------- */

    /** Parse a JSON object body, mapping malformed JSON to 400 with field {@code body}. */
    private static Map<String, Object> body(String body) {
        try {
            return EpcAdminJson.parseObject(body);
        } catch (IllegalArgumentException e) {
            throw EpcAdminErrors.badRequest("body", e.getMessage());
        }
    }

    private static String str(Map<String, Object> f, String key) {
        Object v = f.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof String s) {
            return s;
        }
        throw EpcAdminErrors.badRequest(key, "must be a string");
    }

    private static boolean bool(Map<String, Object> f, String key, boolean def) {
        Object v = f.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            if (s.equalsIgnoreCase("true")) {
                return true;
            }
            if (s.equalsIgnoreCase("false")) {
                return false;
            }
        }
        throw EpcAdminErrors.badRequest(key, "must be a boolean");
    }

    private static long longField(Map<String, Object> f, String key, long def) {
        Object v = f.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                throw EpcAdminErrors.badRequest(key, "must be a number");
            }
        }
        throw EpcAdminErrors.badRequest(key, "must be a number");
    }

    private static int intField(Map<String, Object> f, String key, int def, int max) {
        long v = longField(f, key, def);
        if (v < 0 || v > max) {
            throw EpcAdminErrors.badRequest(key, "must be 0-" + max);
        }
        return (int) v;
    }
}
