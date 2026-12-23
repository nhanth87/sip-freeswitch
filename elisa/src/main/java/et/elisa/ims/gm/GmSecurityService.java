package et.elisa.ims.gm;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The P-CSCF's Gm security-mode set-up (TS 33.203 clause 7, RFC 3329, TS 24.229 §5.2.2.2):
 * negotiate the {@code ipsec-3gpp} mechanism from the UE's {@code Security-Client},
 * answer with {@code Security-Server} in the 401, check the {@code Security-Verify} and
 * the repeated {@code Security-Client} of the first protected REGISTER, and install the
 * two SA pairs through {@code gm-ipsecd}.
 *
 * <p>Policy is {@code sf.ims.gm.security}:
 * <ul>
 *   <li>{@code required} (product default) — an unprotected REGISTER is challenged
 *       ({@code 421}, RFC 3329 §2.3.2) or refused ({@code 494}, RFC 3329 §2.3.1), and a
 *       REGISTER whose SAs cannot be established is refused, never silently
 *       downgraded.</li>
 *   <li>{@code optional} — an unprotected REGISTER is forwarded with a WARN, except
 *       where RFC 3329 obliges an answer (the UE asked for {@code sec-agree}).</li>
 *   <li>{@code off} — no sec-agree at all (the P-CSCF's pre-Gm behaviour).</li>
 * </ul>
 *
 * <p><b>Missing RA inputs (fail closed, never faked).</b> The installed
 * {@code ra-sip-servlet} gives the P-CSCF neither CKIM/IKIM ({@code SipRegisterEvent} has
 * no accessor, see {@link GmKeySource#UNAVAILABLE_FROM_RA}) nor the protected port / SA a
 * REGISTER arrived on ({@code SipRegisterEvent} carries only the UE's received flow),
 * and {@code SendResponse}/{@code SendRegister} cannot select the P-CSCF's protected
 * port for sending. So no SA can be established in this tree: under {@code required} the
 * first protected REGISTER is refused with {@code 500} after the keys are found missing,
 * and a {@code 200} is never relayed as a successful security mode set-up. The decision
 * is counted and logged; no header or SA state is invented.
 */
public final class GmSecurityService {

    private static final Logger LOG = LogManager.getLogger(GmSecurityService.class);

    /** Port range for the P-CSCF's protected ports (TS 33.203 §7.1 TS_33.203.md:1644-1651). */
    private static final int PORT_MIN = 1024;
    private static final int PORT_MAX = 65535;
    private static final int PORT_SIP = 5060;
    private static final int PORT_SIPS = 5061;
    /**
     * Temporary SA lifetime while awaiting authentication: the reg-await-auth timer
     * (TS 24.229 §5.2.2.2 401 path step 4, TS_24.229.md:11744-11747).
     */
    static final long TEMPORARY_LIFETIME_MS = 60_000;
    /** Registration lifetime plus 30 s for an established SA (TS_24.229.md:11764-11771). */
    static final long REGISTRATION_MARGIN_MS = 30_000;

    private final GmSecurityMode mode;
    private final GmIpsecClient client; // null when mode is OFF
    private final GmKeySource keySource;
    private final SecureRandom random;
    private final LongSupplier clock;

    private final Map<String, Pending> pendingByCallId = new ConcurrentHashMap<>();
    private final Map<String, InstalledSa> installedByContact = new ConcurrentHashMap<>();
    private final AtomicLong nextPairId = new AtomicLong(1);
    private final AtomicLong refusedCount = new AtomicLong();
    private final AtomicLong installFailedCount = new AtomicLong();
    private final AtomicLong installedCount = new AtomicLong();
    private final AtomicLong deletedCount = new AtomicLong();

    public GmSecurityService(GmSecurityMode mode, GmIpsecClient client) {
        this(mode, client, GmKeySource.UNAVAILABLE_FROM_RA, new SecureRandom(), System::currentTimeMillis);
    }

    GmSecurityService(GmSecurityMode mode, GmIpsecClient client, GmKeySource keySource) {
        this(mode, client, keySource, new SecureRandom(), System::currentTimeMillis);
    }

    GmSecurityService(GmSecurityMode mode, GmIpsecClient client, GmKeySource keySource,
                      SecureRandom random, LongSupplier clock) {
        this.mode = mode;
        this.client = client;
        this.keySource = keySource;
        this.random = random;
        this.clock = clock;
    }

    public GmSecurityMode mode() {
        return mode;
    }

    public boolean enabled() {
        return mode != GmSecurityMode.OFF;
    }

    public long refusedCount() {
        return refusedCount.get();
    }

    public long installFailedCount() {
        return installFailedCount.get();
    }

    public long installedTotal() {
        return installedCount.get();
    }

    public long deletedCount() {
        return deletedCount.get();
    }

    /** In-flight registrations with their negotiated SA parameters (test/observability). */
    public int pendingCount() {
        return pendingByCallId.size();
    }

    /** Established SA pairs by contact (test/observability). */
    public int liveInstalledCount() {
        return installedByContact.size();
    }

    /**
     * One REGISTER's outcome: {@code refused} with the answer to send, or proceed.
     * {@code secAgreeActive} means the P-CSCF handled the sec-agree negotiation, so the
     * {@code sec-agree} option tag must be removed before the request is forwarded
     * (RFC 3329 §2.3.1 rfc3329.txt:425-427).
     */
    public record Decision(boolean refused, int status, String reason, Map<String, String> headers,
                           boolean secAgreeActive) {
        static Decision proceed(boolean secAgreeActive) {
            return new Decision(false, 0, null, Map.of(), secAgreeActive);
        }

        static Decision refuse(int status, String reason, Map<String, String> headers) {
            return new Decision(true, status, reason, headers, false);
        }
    }

    /**
     * Evaluates one REGISTER. Called only on a split P-CSCF: on a combined node the
     * S-CSCF owns REGISTER and this SBB never sees it.
     */
    public Decision onRegister(String callId, String impi, String contact, String ueIp,
                               int expiresSec,
                               List<String> securityClient, List<String> securityVerify,
                               List<String> requireTags, List<String> proxyRequireTags) {
        purgeExpired();
        if (mode == GmSecurityMode.OFF) {
            return Decision.proceed(false);
        }
        List<SecAgree.Mechanism> client = SecAgree.parse(securityClient);
        List<SecAgree.Mechanism> verify = SecAgree.parse(securityVerify);
        boolean secAgreeRequested = hasTag(requireTags, "sec-agree")
                || hasTag(proxyRequireTags, "sec-agree");

        if (!verify.isEmpty()) {
            // TS 24.229 §5.2.2.2 step 3a (TS_24.229.md:11680-11691) with Annex H
            // points 1-3 (TS_33.203.md:2451-2465): the client echoes the server list and
            // repeats its own Security-Client.
            Pending p = pendingByCallId.get(callId);
            if (p == null) {
                return refuse494("Security-Verify without a stored Security-Client", null);
            }
            GmSaNegotiation sa = p.sa;
            String storedServer = SecAgree.serverValue(sa.alg(), sa.ealg(), sa.spiPc(),
                    sa.spiPs(), sa.portPc(), sa.portPs());
            if (!SecAgree.verifyMirrors(verify, sa.alg(), sa.ealg(), sa.spiPc(), sa.spiPs(),
                    sa.portPc(), sa.portPs())) {
                // RFC 3329 §2.3.1 (rfc3329.txt:420-424): the answer carries the server's
                // unmodified list, i.e. the very Security-Server of the 401.
                return refuse494("Security-Verify does not mirror Security-Server", storedServer);
            }
            if (!SecAgree.sameClient(client, p.clientEcho)) {
                return refuse494("Security-Client changed in the protected REGISTER", storedServer);
            }
            if (impi != null && p.sa.impi() != null && !impi.equalsIgnoreCase(p.sa.impi())) {
                // TS 24.229 §5.2.2.2 step 3c (TS_24.229.md:11710-11713): a different
                // private user identity than the one challenged is forbidden.
                refusedCount.incrementAndGet();
                LOG.warn("[gm] REGISTER callId={} IMPI differs from the challenged one — 403", callId);
                return Decision.refuse(403, "Forbidden", Map.of());
            }
            GmKeyMaterial keys = keySource.forCallId(callId);
            if (keys == null) {
                installFailedCount.incrementAndGet();
                LOG.error("[gm] REGISTER callId={} cannot establish SAs: no CKIM/IKIM delivered"
                        + " to the P-CSCF (ra-sip-servlet SipRegisterEvent) — refusing", callId);
                return Decision.refuse(500, "Server Internal Error", Map.of());
            }
            if (!install(callId, null, keys.ckIm(), keys.ikIm())) {
                return Decision.refuse(500, "Server Internal Error", Map.of());
            }
            return Decision.proceed(true);
        }

        if (client.isEmpty()) {
            if (secAgreeRequested) {
                // RFC 3329 §2.3.1 (rfc3329.txt:359-366): an unprotected request carrying
                // sec-agree is answered 494 with the server's list.
                return refuse494("sec-agree without Security-Client");
            }
            if (mode == GmSecurityMode.REQUIRED) {
                // RFC 3329 §2.3.2 (rfc3329.txt:464-474): policy requires the extension and
                // the request has no sec-agree option tag -> 421 with our list.
                refusedCount.incrementAndGet();
                LOG.warn("[gm] REGISTER callId={} without Security-Client (gm.security=required) — 421", callId);
                return Decision.refuse(421, "Extension Required",
                        Map.of("Security-Server", SecAgree.capabilitiesValue(), "Require", "sec-agree"));
            }
            LOG.warn("[gm] REGISTER callId={} unprotected (gm.security=optional) — forwarding", callId);
            return Decision.proceed(false);
        }

        if (!secAgreeRequested) {
            // TS 24.229 §5.2.2.1 case 2 (TS_24.229.md:11280-11290): a Security-Client
            // without sec-agree in Require/Proxy-Require is no signalling-plane mechanism
            // agreement (RFC 3329 §2.3.1: the client MUST send both tags). The legacy
            // path continues; policy decides whether that is acceptable.
            if (mode == GmSecurityMode.REQUIRED) {
                refusedCount.incrementAndGet();
                LOG.warn("[gm] REGISTER callId={} Security-Client without sec-agree (gm.security=required) — 421", callId);
                return Decision.refuse(421, "Extension Required",
                        Map.of("Security-Server", SecAgree.capabilitiesValue(), "Require", "sec-agree"));
            }
            LOG.warn("[gm] REGISTER callId={} Security-Client without sec-agree (optional) — forwarding", callId);
            return Decision.proceed(false);
        }

        SecAgree.Mechanism chosen = SecAgree.negotiate(client);
        if (chosen == null) {
            return refuse494("no common ipsec-3gpp mechanism");
        }

        // TS 33.203 §7.2 (TS_33.203.md:1832-1833): unique P-CSCF SPIs, different from the
        // UE's; §7.1 (TS_33.203.md:1646-1651): protected ports different from 5060/5061.
        // §7.4 (TS_33.203.md:2013-2015): on authenticated re-registration the protected
        // server ports stay, the client ports change.
        String contactKey = key(contact);
        if (ueIp == null || ueIp.isBlank()) {
            // TS 33.203 §7.1 (TS_33.203.md:1628-1636): the SA selectors are the addresses
            // of the initial REGISTER's IP packet; without them no SA can be bound.
            installFailedCount.incrementAndGet();
            LOG.error("[gm] REGISTER callId={} without a source IP — cannot bind SA selectors", callId);
            return Decision.refuse(500, "Server Internal Error", Map.of());
        }
        InstalledSa established = installedByContact.get(contactKey);
        long pairId = established != null ? established.basePairId : nextPairId.getAndAdd(2);
        long portPs = established != null ? established.portPs : allocatePort();
        long spiPc = allocateSpi(chosen.spiC(), chosen.spiS());
        long spiPs = allocateSpi(chosen.spiC(), chosen.spiS(), spiPc);
        long portPc = allocatePort(portPs);
        GmSaNegotiation sa = new GmSaNegotiation(pairId, impi, contact, ueIp,
                chosen.portC(), chosen.portS(), chosen.spiC(), chosen.spiS(),
                portPc, portPs, spiPc, spiPs, chosen.ealgOrDefault(), chosen.alg());
        pendingByCallId.put(callId,
                new Pending(sa, List.copyOf(client), expiresAtForTemporary(), expiresSec));
        LOG.debug("[gm] REGISTER callId={} Security-Client stored pair={} portPs={} portPc={}",
                callId, pairId, portPs, portPc);
        return Decision.proceed(true);
    }

    /**
     * Headers the P-CSCF adds to a REGISTER response it relays. Only the 401 carries one:
     * {@code Security-Server} with the P-CSCF's SPIs/ports (TS 24.229 §5.2.2.2 401 path
     * step 3, TS_24.229.md:11732-11737; TS 33.203 §7.2 SM6, TS_33.203.md:1862-1870).
     * A 200 (SM12) carries no security parameters (TS_33.203.md:1908-1911), and
     * {@code Security-Verify} is a request header only (RFC 3329 Table 1,
     * rfc3329.txt:567-578).
     */
    public Map<String, String> responseHeaders(String callId, int statusCode) {
        if (mode == GmSecurityMode.OFF || statusCode != 401) {
            return Map.of();
        }
        Pending p = pendingByCallId.get(callId);
        if (p == null) {
            LOG.warn("[gm] 401 for callId={} without a stored Security-Client — no Security-Server", callId);
            return Map.of();
        }
        GmSaNegotiation sa = p.sa;
        p.expiresAtMs = expiresAtForTemporary(); // 401 path step 4: reg-await-auth timer
        return Map.of("Security-Server", SecAgree.serverValue(sa.alg(), sa.ealg(),
                sa.spiPc(), sa.spiPs(), sa.portPc(), sa.portPs()));
    }

    /**
     * The 200 of a REGISTER was relayed: an established SA lives for the registration
     * plus 30 s (TS_24.229.md:11764-11771); a de-registration ({@code expires=0}) deletes
     * it (TS 33.203 §7.4 TS_33.203.md:2162-2163).
     */
    public void onRegistrationSuccess(String callId) {
        Pending p = pendingByCallId.remove(callId);
        if (p == null) {
            return;
        }
        InstalledSa sa = installedByContact.get(key(p.sa.contact()));
        if (sa == null) {
            return;
        }
        if (p.requestedExpires == 0) {
            deleteInstalled(sa);
        } else {
            sa.expiresAtMs = clock.getAsLong() + p.requestedExpires * 1000L + REGISTRATION_MARGIN_MS;
        }
    }

    /** A final error answer to REGISTER: the new SAs of this procedure are deleted (TS 33.203 §7.3). */
    public void onRegistrationFailure(String callId) {
        Pending p = pendingByCallId.remove(callId);
        if (p == null) {
            return;
        }
        InstalledSa sa = installedByContact.get(key(p.sa.contact()));
        if (sa != null && callId.equals(sa.callId)) {
            deleteInstalled(sa);
        }
    }

    /**
     * Installs (or replaces) the two SA pairs of a negotiated registration through
     * {@code gm-ipsecd}. Keys are expanded per Annex I, handed to the daemon, and wiped
     * here; nothing is logged but the pair ids.
     *
     * @return true when both pairs were programmed
     */
    public boolean install(String callId, String localIp, byte[] ckIm, byte[] ikIm) {
        Pending p = pendingByCallId.get(callId);
        if (p == null) {
            throw new IllegalStateException("no Gm negotiation for callId=" + callId);
        }
        GmSaNegotiation sa = p.sa;
        if (client == null) {
            installFailedCount.incrementAndGet();
            LOG.error("[gm] SA install callId={} without gm-ipsecd client", callId);
            return false;
        }
        if (localIp == null || localIp.isBlank()) {
            // TS 33.203 §7.1 (TS_33.203.md:1628-1636): one selector is the P-CSCF's own
            // address. SipRegisterEvent delivers only the UE's source address, never the
            // local one, so the selector cannot be made explicit.
            installFailedCount.incrementAndGet();
            LOG.error("[gm] SA install callId={} without the P-CSCF local address"
                    + " (not delivered to the P-CSCF event) — refusing", callId);
            return false;
        }
        byte[] ck = null;
        byte[] ik = null;
        boolean installed = false;
        try {
            ck = GmKeys.espCk(sa.ealg(), ckIm, ikIm);
            ik = GmKeys.espIk(sa.alg(), ikIm, ckIm);
            InstalledSa old = installedByContact.get(key(sa.contact()));
            // Pair 1: P-CSCF protected server port <-> UE protected client port.
            // Pair 2: P-CSCF protected client port <-> UE protected server port.
            // Both pairs share CKESP/IKESP (TS_33.203.md:1468-1471, 1498-1501).
            if (old != null) {
                client.update(sa.basePairId(), localIp, sa.ueIp(), (int) sa.portPs(),
                        (int) sa.portUc(), sa.spiPs(), sa.spiUc(), sa.ealg(), sa.alg(), ck, ik);
                client.update(sa.basePairId() + 1, localIp, sa.ueIp(), (int) sa.portPc(),
                        (int) sa.portUs(), sa.spiPc(), sa.spiUs(), sa.ealg(), sa.alg(), ck, ik);
            } else {
                client.add(sa.basePairId(), localIp, sa.ueIp(), (int) sa.portPs(),
                        (int) sa.portUc(), sa.spiPs(), sa.spiUc(), sa.ealg(), sa.alg(), ck, ik);
                client.add(sa.basePairId() + 1, localIp, sa.ueIp(), (int) sa.portPc(),
                        (int) sa.portUs(), sa.spiPc(), sa.spiUs(), sa.ealg(), sa.alg(), ck, ik);
            }
            installedByContact.put(key(sa.contact()),
                    new InstalledSa(sa.basePairId(), callId, sa.contact(), sa.portPs(), p.expiresAtMs));
            p.installed = true;
            installedCount.incrementAndGet();
            installed = true;
        } catch (RuntimeException ex) {
            installFailedCount.incrementAndGet();
            // ex.toString() of a GmIpsecException carries no key bytes (client contract).
            LOG.error("[gm] SA install failed callId={} pair={}: {}", callId, sa.basePairId(), ex.toString());
            if (!installedByContact.containsKey(key(sa.contact()))) {
                // Nothing established before: roll back the half-installed new pairs.
                rollback(sa);
            }
        } finally {
            wipe(ck);
            wipe(ik);
        }
        return installed;
    }

    /** Deletes the SA pairs of a registration (de-registration / expiry paths Elisa owns). */
    public void delete(String callId) {
        Pending p = pendingByCallId.remove(callId);
        InstalledSa sa = p == null ? null : installedByContact.get(key(p.sa.contact()));
        if (sa == null) {
            for (InstalledSa candidate : installedByContact.values()) {
                if (callId.equals(candidate.callId)) {
                    sa = candidate;
                    break;
                }
            }
        }
        if (sa != null) {
            deleteInstalled(sa);
        }
    }

    private void deleteInstalled(InstalledSa sa) {
        installedByContact.remove(key(sa.contact), sa);
        if (client != null) {
            try {
                client.del(sa.basePairId);
                client.del(sa.basePairId + 1);
                deletedCount.incrementAndGet();
            } catch (RuntimeException ex) {
                LOG.error("[gm] SA delete failed pair={}: {}", sa.basePairId, ex.toString());
            }
        }
    }

    /** Best effort rollback of a half-installed pair (the daemon is all-or-nothing per pair). */
    private void rollback(GmSaNegotiation sa) {
        if (client == null) {
            return;
        }
        try {
            client.del(sa.basePairId());
        } catch (RuntimeException ignored) {
            // the first pair may not exist
        }
        try {
            client.del(sa.basePairId() + 1);
        } catch (RuntimeException ignored) {
            // the second pair may not exist
        }
    }

    private void purgeExpired() {
        long now = clock.getAsLong();
        pendingByCallId.entrySet().removeIf(en -> en.getValue().expiresAtMs <= now);
        List<InstalledSa> expired = new ArrayList<>();
        for (InstalledSa sa : installedByContact.values()) {
            if (sa.expiresAtMs <= now) {
                expired.add(sa);
            }
        }
        for (InstalledSa sa : expired) {
            deleteInstalled(sa);
        }
    }

    private long expiresAtForTemporary() {
        return clock.getAsLong() + TEMPORARY_LIFETIME_MS;
    }

    private Decision refuse494(String why) {
        return refuse494(why, null);
    }

    private Decision refuse494(String why, String securityServer) {
        refusedCount.incrementAndGet();
        LOG.warn("[gm] REGISTER refused 494: {}", why);
        return Decision.refuse(494, "Security Agreement Required",
                Map.of("Security-Server",
                        securityServer == null ? SecAgree.capabilitiesValue() : securityServer));
    }

    private long allocateSpi(long... exclude) {
        while (true) {
            long v = random.nextInt() & 0xFFFFFFFFL;
            if (v < SecAgree.SPI_MIN || v > SecAgree.SPI_MAX || contains(exclude, v)) {
                continue;
            }
            return v;
        }
    }

    private long allocatePort(long... exclude) {
        while (true) {
            long v = PORT_MIN + random.nextInt(PORT_MAX - PORT_MIN + 1);
            if (v == PORT_SIP || v == PORT_SIPS || contains(exclude, v)) {
                continue;
            }
            return v;
        }
    }

    private static boolean contains(long[] values, long v) {
        for (long e : values) {
            if (e == v) {
                return true;
            }
        }
        return false;
    }

    private static String key(String contact) {
        return contact == null ? "" : contact;
    }

    private static boolean hasTag(List<String> tags, String wanted) {
        if (tags == null) {
            return false;
        }
        for (String t : tags) {
            if (t != null && wanted.equalsIgnoreCase(t.trim())) {
                return true;
            }
        }
        return false;
    }

    private static void wipe(byte[] b) {
        if (b != null) {
            Arrays.fill(b, (byte) 0);
        }
    }

    /** A registration between the 401 and its answer. */
    private static final class Pending {
        final GmSaNegotiation sa;
        /** The Security-Client list received before the challenge (Annex H point 3). */
        final List<SecAgree.Mechanism> clientEcho;
        final int requestedExpires;
        boolean installed;
        long expiresAtMs;

        Pending(GmSaNegotiation sa, List<SecAgree.Mechanism> clientEcho, long expiresAtMs,
                int requestedExpires) {
            this.sa = sa;
            this.clientEcho = clientEcho;
            this.expiresAtMs = expiresAtMs;
            this.requestedExpires = requestedExpires;
        }
    }

    /** One established SA pair set of a contact. */
    private static final class InstalledSa {
        final long basePairId;
        final String callId;
        final String contact;
        final long portPs;
        long expiresAtMs;

        InstalledSa(long basePairId, String callId, String contact, long portPs, long expiresAtMs) {
            this.basePairId = basePairId;
            this.callId = callId;
            this.contact = contact;
            this.portPs = portPs;
            this.expiresAtMs = expiresAtMs;
        }
    }
}
