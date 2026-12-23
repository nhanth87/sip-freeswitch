package et.elisa.ims.hss;

import et.elisa.ims.aka.AkaMd5;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.CxUserData;
import et.elisa.persist.ImsBinding;
import et.elisa.persist.ImsSubscriber;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class HssLiteService {

    @Inject ImsRoleFlags roles;
    @Inject et.elisa.security.ImsSecretStore secrets;
    @Inject ScscfRouteStore scscfRoutes;

    @ConfigProperty(name = "sf.cluster.node-id", defaultValue = "elisa-1")
    String nodeId;

    /** Pending AKA vectors keyed by callId / session. */
    private final ConcurrentHashMap<String, PendingAuth> pending = new ConcurrentHashMap<>();
    /** Pending SIP Digest (dashboard Linphone/Zoiper) keyed by callId / IMPI. */
    private final ConcurrentHashMap<String, PendingDigest> digestPending = new ConcurrentHashMap<>();

    /**
     * resolveIdentity is called ~5× per S-CSCF INVITE (+CDR, xml_curl) and an unknown
     * identity costs up to 8 SELECTs — dozens of PG round trips per call on the SIP
     * thread. Short TTL (positive + negative) instead of write-path invalidation:
     * admin edits show up within one TTL. 0 disables.
     */
    @ConfigProperty(name = "sf.ims.hss.identity-cache-ms", defaultValue = "2000")
    long identityCacheMs = 2000L;

    private record CachedIdentity(Optional<ImsSubscriber> value, long expiresAtNanos) {}

    private static final int IDENTITY_CACHE_MAX = 100_000;
    private final ConcurrentHashMap<String, CachedIdentity> identityCache = new ConcurrentHashMap<>();

    /** S-CSCF side of an AKA challenge: XRES from the MAA + the nonce sent in the 401. */
    public record PendingAuth(String impi, String impu, byte[] xres, String nonce) {}

    public record PendingDigest(String impi, String impu, String nonce, String ha1) {}

    @Transactional
    public Optional<ImsSubscriber> findByImpi(String impi) {
        return Optional.ofNullable(ImsSubscriber.find("impi", impi).firstResult());
    }

    @Transactional
    public Optional<ImsSubscriber> findByImpu(String impu) {
        return Optional.ofNullable(ImsSubscriber.find("impu", impu).firstResult());
    }

    @Transactional
    public Optional<ImsSubscriber> findByMsisdn(String msisdn) {
        if (msisdn == null || msisdn.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(ImsSubscriber.find("msisdn", msisdn.trim()).firstResult());
    }

    /** Resolve profile from SIP URI, bare user, or MSISDN. */
    @Transactional
    public Optional<ImsSubscriber> resolveIdentity(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String s = raw.trim();
        if (identityCacheMs <= 0) {
            return resolveIdentityUncached(s);
        }
        long now = System.nanoTime();
        CachedIdentity hit = identityCache.get(s);
        if (hit != null && now - hit.expiresAtNanos() < 0) {
            return hit.value();
        }
        Optional<ImsSubscriber> resolved = resolveIdentityUncached(s);
        if (identityCache.size() >= IDENTITY_CACHE_MAX) {
            identityCache.clear();
        }
        identityCache.put(s, new CachedIdentity(resolved, now + identityCacheMs * 1_000_000L));
        return resolved;
    }

    /** Drop cached identity lookups (subscriber provisioning writes). */
    public void invalidateIdentityCache() {
        identityCache.clear();
    }

    private Optional<ImsSubscriber> resolveIdentityUncached(String s) {
        Optional<ImsSubscriber> byMsisdn = findByMsisdn(s);
        if (byMsisdn.isPresent()) {
            return byMsisdn;
        }
        Optional<ImsSubscriber> byImpu = findByImpu(s);
        if (byImpu.isPresent()) {
            return byImpu;
        }
        String noSip = s.replaceFirst("(?i)^sip:", "");
        byImpu = findByImpu("sip:" + noSip);
        if (byImpu.isPresent()) {
            return byImpu;
        }
        int at = noSip.indexOf('@');
        String user = at > 0 ? noSip.substring(0, at) : noSip;
        byMsisdn = findByMsisdn(user);
        if (byMsisdn.isPresent()) {
            return byMsisdn;
        }
        Optional<ImsSubscriber> byImpi = findByImpi(noSip).or(() -> findByImpi(user));
        if (byImpi.isPresent()) {
            return byImpi;
        }
        // FS cid_num / xml_curl user-part: "alice" → sip:alice@<realm>
        String realm = ImsIdentityKeys.realmOrDefault(roles != null ? roles.realm() : null);
        String impu = ImsIdentityKeys.impu(user, realm);
        if (impu != null) {
            byImpu = findByImpu(impu);
            if (byImpu.isPresent()) {
                return byImpu;
            }
        }
        String impi = ImsIdentityKeys.impi(user, realm);
        return impi == null ? Optional.empty() : findByImpi(impi);
    }

    /**
     * Cx MAR → MAA (TS 29.228 §6.3.1, TS 29.229). One fresh authentication vector per request:
     * the SQN is reserved atomically in Postgres by TS 33.102 Annex C rules (SEQ + 1, cyclic
     * IND) before the vector is built, so concurrent MARs never share an SQN and an unused
     * vector still advances SEQ_HE.
     *
     * <p>The caller supplies the Server-Name and the Origin-Host/Realm of the Diameter
     * dialogue: step 5 stores them, step 4 compares the S-CSCF name on a synchronisation
     * failure. With {@code randAutsHex} the HSS processes AUTS exactly as TS 33.102 §6.3.5
     * says: first the range check, and only when that fails the MAC-S verification and
     * {@code SQN_HE := SQN_MS}.</p>
     */
    @Transactional
    public Map<Integer, String> handleMar(String impi, String impu, String callId, String randAutsHex) {
        return handleMar(impi, impu, null, null, null, callId, randAutsHex);
    }

    @Transactional
    public Map<Integer, String> handleMar(String impi, String impu, String serverName,
                                          String originHost, String originRealm,
                                          String callId, String randAutsHex) {
        IdentityCheck check = checkIdentities(impi, impu);
        if (check == IdentityCheck.USER_UNKNOWN) {
            return Map.of(CxCodec.RESULT_CODE, "5001");
        }
        if (check == IdentityCheck.IDENTITIES_DONT_MATCH) {
            return Map.of(CxCodec.RESULT_CODE, "5002");
        }
        ImsSubscriber sub = findByImpi(impi).or(() -> findByImpu(impu)).orElse(null);
        if (sub == null || !sub.enabled) {
            return Map.of(CxCodec.RESULT_CODE, "5001");
        }
        // W2-a fail-closed: auth material only from AES-wrapped ims_secret.
        et.elisa.security.ImsSecretStore.StoredSecret material =
                secrets.find(sub.impi).orElse(null);
        if (material == null) {
            return Map.of(CxCodec.RESULT_CODE, "5001");
        }
        byte[] ki = material.ki();
        byte[] opc = material.opc();
        if (randAutsHex != null && !randAutsHex.isBlank()) {
            // TS 29.228 §6.3.1 step 4: received S-CSCF name must equal the stored one.
            // Steps 4-5 speak of the name stored for the IMS subscription, so another IMPU
            // of the same implicit set still finds the route of the last MAR.
            ScscfRoute stored = scscfRoutes == null ? null
                    : scscfRoutes.find(impi, impu).or(() -> scscfRoutes.findByImpi(impi)).orElse(null);
            if (serverName == null || serverName.isBlank() || stored == null
                    || !CxCodec.sameSipUri(serverName, stored.scscfName())) {
                return Map.of(CxCodec.RESULT_CODE, "5012"); // DIAMETER_UNABLE_TO_COMPLY
            }
            byte[] randAuts = AkaMd5.parseHex(randAutsHex);
            if (randAuts.length != 30) {
                // TS 29.228 §6.3.1 (last paragraph): exceptions to the listed cases are
                // DIAMETER_UNABLE_TO_COMPLY; TS 29.229 §6.3.11 fixes the length at 30 octets.
                return Map.of(CxCodec.RESULT_CODE, "5012");
            }
            byte[] rand = java.util.Arrays.copyOfRange(randAuts, 0, 16);
            byte[] auts = java.util.Arrays.copyOfRange(randAuts, 16, 30);
            long sqnMs = concealedSqnMs(ki, opc, rand, auts);
            // TS 33.102 §6.3.5 step 2/3: in range → step 6, no verification, no reset.
            if (!usimWouldAccept(et.epc.crypto.Sqn.next(sub.sqn), sqnMs)) {
                long verified;
                try {
                    verified = et.epc.crypto.Auts.recoverSqnMs(ki, opc, rand, auts);
                } catch (IllegalArgumentException badAuts) {
                    // TS 29.228 §6.3.1 (last paragraph): UNABLE_TO_COMPLY, not AUTHENTICATION_REJECTED.
                    return Map.of(CxCodec.RESULT_CODE, "5012");
                }
                resetSqnTo(impi, verified);
            }
        }
        // TS 29.228 §6.3.1 step 5: store the S-CSCF name, and the Origin-Host route of the
        // dialogue (§8.1.1) that a later RTR/PPR must be addressed to.
        if (serverName != null && !serverName.isBlank() && scscfRoutes != null) {
            scscfRoutes.save(impi, impu, new ScscfRoute(serverName, originHost, originRealm));
        }
        byte[] amf = AkaMd5.parseHex(sub.amf == null ? "8000" : sub.amf);
        AkaMd5.Vector v = AkaMd5.generate(ki, opc, amf, reserveSqn(impi));
        String randAutn = AkaMd5.toHex(v.rand()) + AkaMd5.toHex(v.autn());
        return CxCodec.maaAvps(impi, randAutn, AkaMd5.toHex(v.xres()),
                AkaMd5.toHex(v.ck()), AkaMd5.toHex(v.ik()));
    }

    /** TS 33.102 Annex C — atomic SQN reservation (two MARs never share a vector SQN). */
    long reserveSqn(String impi) {
        Object sqn = ImsSubscriber.getEntityManager()
                .createNativeQuery("UPDATE ims_subscriber SET sqn = " + et.epc.crypto.Sqn.nextSql("sqn")
                        + ", updated_at = now() WHERE impi = ?1 RETURNING sqn")
                .setParameter(1, impi)
                .getSingleResult();
        return ((Number) sqn).longValue();
    }

    /**
     * TS 33.102 §6.3.5 step 5: after a verified AUTS, {@code SQN_HE := SQN_MS}. This is an
     * assignment, not {@code GREATEST}: the USIM only failed because the next SQN_HE was
     * outside the range it accepts (Annex C.2), so a larger HE value would keep failing.
     */
    static final String RESET_SQN_SQL =
            "UPDATE ims_subscriber SET sqn = ?1, updated_at = now() WHERE impi = ?2";

    void resetSqnTo(String impi, long sqnMs) {
        ImsSubscriber.getEntityManager()
                .createNativeQuery(RESET_SQN_SQL)
                .setParameter(1, sqnMs)
                .setParameter(2, impi)
                .executeUpdate();
    }

    /** Δ of TS 33.102 Annex C.2.1; the Annex C.3 profiles use {@code Δ = 2^28}. */
    static final long DELTA = 1L << 28;

    /**
     * TS 33.102 §6.3.5 step 1: SQN_MS from Conc(SQN_MS) = AUTS[0..5] XOR f5*(RAND), before
     * any MAC-S check.
     */
    static long concealedSqnMs(byte[] ki, byte[] opc, byte[] rand, byte[] auts) {
        if (auts == null || auts.length != 14 || rand == null || rand.length != 16) {
            throw new IllegalArgumentException("AUTS must be 14 octets over a 16-octet RAND");
        }
        et.epc.crypto.Milenage.Result f5 = et.epc.crypto.Milenage.compute(
                ki, opc, rand, new byte[6], new byte[] {0x00, 0x00});
        return et.epc.crypto.Bytes.bytesToSqn(
                et.epc.crypto.Bytes.xor(et.epc.crypto.Bytes.copy(auts, 0, 6), f5.aks()));
    }

    /** TS 33.102 §6.3.5 step 2 with Annex C.2.1 ({@code Δ}) and C.2.2 (a) ({@code SEQ > SEQ_MS}). */
    static boolean usimWouldAccept(long sqn, long sqnMs) {
        long seq = et.epc.crypto.Sqn.seq(sqn);
        long seqMs = et.epc.crypto.Sqn.seq(sqnMs);
        return seq > seqMs && seq - seqMs <= DELTA;
    }

    /** Outcome of the TS 29.228 identity association checks. */
    enum IdentityCheck { ASSOCIATED, USER_UNKNOWN, IDENTITIES_DONT_MATCH }

    /**
     * TS 29.228 §6.3.1 steps 1-3 (also §6.1.1.1 steps 1-3 for UAR and §6.1.2.1 steps 1-2 for
     * SAR): both identities exist, the public one is distinct, and it belongs to the private
     * one's subscription. Never "IMPI OR IMPU, first hit wins".
     */
    IdentityCheck checkIdentities(String impi, String impu) {
        // Exact identity kind only: an IMPI lookup must never be satisfied by an IMPU row
        // (or an MSISDN) that happens to share the user part, and vice versa.
        ImsSubscriber byImpi = impi == null || impi.isBlank()
                ? null : findByImpi(impi.trim()).orElse(null);
        if (impu == null || impu.isBlank()) {
            return byImpi == null ? IdentityCheck.USER_UNKNOWN : IdentityCheck.ASSOCIATED;
        }
        ImsSubscriber byImpu = findByImpu(impu.trim())
                .or(() -> impu.trim().regionMatches(true, 0, "sip:", 0, 4)
                        ? Optional.empty() : findByImpu("sip:" + impu.trim()))
                .orElse(null);
        if (byImpi == null || byImpu == null) {
            return IdentityCheck.USER_UNKNOWN;
        }
        if (byImpi != byImpu && (byImpi.id == null || !byImpi.id.equals(byImpu.id))) {
            return IdentityCheck.IDENTITIES_DONT_MATCH;
        }
        return associated(byImpi, impu)
                ? IdentityCheck.ASSOCIATED : IdentityCheck.IDENTITIES_DONT_MATCH;
    }

    /**
     * S-CSCF face of the same association check (TS 29.228 §6.3.1 steps 1-3): true when the
     * public identity belongs to the private identity's subscription. Used where the SAA
     * profile cannot list every alias of the subscription.
     */
    @Transactional
    public boolean identitiesAssociated(String impi, String impu) {
        return checkIdentities(impi, impu) == IdentityCheck.ASSOCIATED;
    }

    /** True when {@code impu} is an identity of {@code sub}'s subscription (implicit set). */
    static boolean associated(ImsSubscriber sub, String impu) {
        String target = CxCodec.normalizeIdentity(impu);
        if (target == null) {
            return true;
        }
        if (target.equals(CxCodec.normalizeIdentity(sub.impu))
                || target.equals(CxCodec.normalizeIdentity(sub.impi))) {
            return true;
        }
        String user = CxCodec.identityUserPart(target);
        return sub.msisdn != null && user.equals(sub.msisdn.trim());
    }

    public Optional<PendingAuth> takePending(String key) {
        Optional<PendingAuth> a = Optional.ofNullable(pending.remove(key));
        a.ifPresent(p -> {
            pending.remove(p.impi());
            if (key != null) {
                pending.remove(key);
            }
        });
        return a;
    }

    public Optional<PendingAuth> peekPending(String callId) {
        return Optional.ofNullable(pending.get(callId));
    }

    public void rememberDigest(String callId, String impi, String impu, String nonce, String ha1) {
        if (nonce == null || ha1 == null || ha1.isBlank() || impi == null || impi.isBlank()) {
            return;
        }
        PendingDigest d = new PendingDigest(impi, impu, nonce, ha1);
        if (callId != null && !callId.isBlank()) {
            digestPending.put(callId, d);
        }
        digestPending.put(impi, d);
    }

    public Optional<PendingDigest> peekDigest(String key) {
        if (key == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(digestPending.get(key));
    }

    public Optional<PendingDigest> takeDigest(String key) {
        Optional<PendingDigest> d = Optional.ofNullable(digestPending.remove(key));
        d.ifPresent(p -> {
            digestPending.remove(p.impi());
            if (key != null) {
                digestPending.remove(key);
            }
        });
        return d;
    }

    /**
     * Admin upsert by IMPI (then IMPU). Dashboard SIP password → {@code fsA1Hash}.
     * Ki/OPc (hex) go to the AES-wrapped {@code ims_secret} store, never the row.
     */
    @Transactional
    public ImsSubscriber upsert(ImsSubscriber incoming) {
        return upsert(incoming, null, null);
    }

    @Transactional
    public ImsSubscriber upsert(ImsSubscriber incoming, String kiHex, String opcHex) {
        if (incoming == null || incoming.impi == null || incoming.impi.isBlank()) {
            throw new IllegalArgumentException("impi required");
        }
        invalidateIdentityCache();
        if (kiHex != null && !kiHex.isBlank() && opcHex != null && !opcHex.isBlank()) {
            secrets.putHex(incoming.impi.trim(), kiHex.trim(), opcHex.trim());
        }
        ImsSubscriber existing = findByImpi(incoming.impi.trim())
                .or(() -> incoming.impu == null ? Optional.empty() : findByImpu(incoming.impu.trim()))
                .orElse(null);
        Instant now = Instant.now();
        if (existing == null) {
            incoming.impi = incoming.impi.trim();
            if (incoming.impu != null) {
                incoming.impu = incoming.impu.trim();
            }
            incoming.enabled = true;
            incoming.createdAt = now;
            incoming.updatedAt = now;
            incoming.persist();
            return incoming;
        }
        if (incoming.impu != null && !incoming.impu.isBlank()) {
            existing.impu = incoming.impu.trim();
        }
        if (incoming.msisdn != null) {
            existing.msisdn = incoming.msisdn.isBlank() ? null : incoming.msisdn.trim();
        }
        if (incoming.displayName != null) {
            existing.displayName = incoming.displayName.isBlank() ? null : incoming.displayName.trim();
        }
        if (incoming.tenantId != null) {
            existing.tenantId = incoming.tenantId.isBlank() ? null : incoming.tenantId.trim();
        }
        if (incoming.amf != null && !incoming.amf.isBlank()) {
            existing.amf = incoming.amf.trim();
        }
        if (incoming.fsA1Hash != null && !incoming.fsA1Hash.isBlank()) {
            existing.fsA1Hash = incoming.fsA1Hash.trim();
        }
        if (incoming.ifcJson != null) {
            existing.ifcJson = incoming.ifcJson;
        }
        existing.enabled = incoming.enabled;
        existing.updatedAt = now;
        existing.persist();
        return existing;
    }

    /**
     * S-CSCF: remember XRES from the MAA (TS 29.229 SIP-Authorization) and the nonce of the
     * 401 it sent, to verify the UE's RFC 3310 digest on the next REGISTER.
     */
    public void rememberChallenge(String callId, String impi, String impu, byte[] xres, String nonce) {
        if (xres == null || xres.length == 0 || impi == null || impi.isBlank()) {
            return;
        }
        PendingAuth p = new PendingAuth(impi, impu, xres, nonce);
        if (callId != null && !callId.isBlank()) {
            pending.put(callId, p);
        }
        pending.put(impi, p);
    }

    @Transactional
    public Map<Integer, String> handleUar(String impi, String impu) {
        IdentityCheck check = checkIdentities(impi, impu);
        if (check == IdentityCheck.USER_UNKNOWN) {
            return Map.of(CxCodec.RESULT_CODE, "5001");
        }
        if (check == IdentityCheck.IDENTITIES_DONT_MATCH) {
            return Map.of(CxCodec.RESULT_CODE, "5002");
        }
        return CxCodec.uaaAvps(roles.scscfUri());
    }

    @Transactional
    public Map<Integer, String> handleLir(String impu) {
        ImsBinding b = ImsBinding.find("impu", impu).firstResult();
        if (b != null && b.expiresAt.isAfter(Instant.now())) {
            return CxCodec.liaAvps(roles.scscfUri());
        }
        if (findByImpu(impu).isPresent() || resolveIdentity(impu).isPresent()) {
            return CxCodec.liaAvps(roles.scscfUri());
        }
        return Map.of(CxCodec.RESULT_CODE, "5001");
    }

    @Transactional
    public Map<Integer, String> handleSar(String impi, String impu) {
        return handleSar(impi, impu, CxCodec.SAT_REGISTRATION);
    }

    /**
     * SAR → SAA (TS 29.228 §6.1.6, TS 29.229 §6.1.6): the S-CSCF is assigned (or
     * deregistered, types 4/5) and, while registered, receives the subscription
     * User-Data XML built from the subscriber row (TS 29.228 Annex B).
     */
    @Transactional
    public Map<Integer, String> handleSar(String impi, String impu, int assignmentType) {
        IdentityCheck check = checkIdentities(impi, impu);
        if (check == IdentityCheck.USER_UNKNOWN) {
            return Map.of(CxCodec.RESULT_CODE, "5001");
        }
        if (check == IdentityCheck.IDENTITIES_DONT_MATCH) {
            return Map.of(CxCodec.RESULT_CODE, "5002");
        }
        ImsSubscriber sub = findByImpi(impi).or(() -> findByImpu(impu)).orElse(null);
        if (sub == null) {
            return Map.of(CxCodec.RESULT_CODE, "5001");
        }
        Map<Integer, String> m = new java.util.LinkedHashMap<>(CxCodec.saaOk());
        if (assignmentType == CxCodec.SAT_REGISTRATION
                || assignmentType == CxCodec.SAT_RE_REGISTRATION) {
            m.put(CxCodec.USER_DATA, CxUserData.fromSubscriber(
                    sub.impi, sub.impu, sub.msisdn, sub.ifcJson).toXml());
            if (roles != null && roles.scscfUri() != null) {
                m.put(CxCodec.SERVER_NAME, roles.scscfUri());
            }
        } else if (deregistersRoute(assignmentType) && scscfRoutes != null) {
            // TS 29.228 §6.3.1 step 5 / §6.5.1.2: a full deregistration ends the stored
            // S-CSCF name; the *_STORE_SERVER_NAME types keep it on purpose.
            scscfRoutes.clear(impi, impu);
        }
        return m;
    }

    /** Server-Assignment-Type values that end the registration (TS 29.229 §6.3.15). */
    static boolean deregistersRoute(int assignmentType) {
        return assignmentType == CxCodec.SAT_TIMEOUT_DEREGISTRATION
                || assignmentType == CxCodec.SAT_USER_DEREGISTRATION
                || assignmentType == CxCodec.SAT_ADMINISTRATIVE_DEREGISTRATION
                || assignmentType == CxCodec.SAT_AUTHENTICATION_FAILURE
                || assignmentType == CxCodec.SAT_AUTHENTICATION_TIMEOUT
                || assignmentType == CxCodec.SAT_DEREGISTRATION_TOO_MUCH_DATA;
    }

    public String nodeId() {
        return nodeId;
    }

    @Transactional
    public List<ImsSubscriber> listSubscribers() {
        return ImsSubscriber.listAll();
    }
}
