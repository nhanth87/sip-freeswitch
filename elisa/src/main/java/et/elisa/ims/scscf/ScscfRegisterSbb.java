package et.elisa.ims.scscf;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InitialEventSelect;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.core.ies.InitialEventSelectCondition;
import com.microjainslee.core.ies.InitialEventSelectResult;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipSubscribeEvent;
import et.elisa.ims.aka.AkaMd5;
import et.elisa.ims.charging.PChargingVectors;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.digest.SipDigestAuth;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.reg.RegEventService;
import et.elisa.persist.ImsSubscriber;
import et.elisa.profile.ElisaProfileService;
import et.elisa.sbbs.SbbConvergence;
import et.elisa.sbbs.SbbEntityLifecycle;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * S-CSCF registrar — IMS AKA via Cx MAR + BindingStore.
 *
 * <p>Every Cx round trip is asynchronous: the SIP transaction state lives in the
 * {@link CxClient} pending map keyed by Diameter Session-Id and the answer event
 * continues the flow. A retransmitted REGISTER while a Cx request is pending is
 * suppressed by the client's dedupe key. With {@code sf.ims.hss.mode=remote} a
 * missing Cx link or a Diameter timeout answers 504 (RFC 3261 §21.5.5; TS 24.229 §5.4.1.2.3 names no code
 * for it); there is no HSS-lite fallback.</p>
 */
public final class ScscfRegisterSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(ScscfRegisterSbb.class);

    /** Source of the per-registration Service-Route user part (TS 24.229 §5.4.1.2.2F c) A). */
    private static final SecureRandom SERVICE_ROUTE_RANDOM = new SecureRandom();

    private final ImsRoleFlags roles;
    private final CxClient cx;
    private final HssLiteService hss;
    private final BindingStore bindings;
    private final IscThirdPartyRegister thirdParty;
    private final ElisaProfileService sleeProfiles;
    private final CxUserDataStore userData;

    /**
     * Registrar minimum Expires (RFC 3261 §10.3 step 7, TS 24.229 §5.4.1.2.3): a REGISTER whose
     * requested interval is below it is rejected with 423 + Min-Expires. {@code 0} disables.
     */
    private volatile int minExpires;

    /** reg-await-auth lifetime (TS 24.229 §5.4.1.2.1 step 7, §5.4.1.2.3 NOTE 2), seconds. */
    private volatile long awaitAuthSeconds = 60L;

    /** reg event package subscriptions + NOTIFY (RFC 3680 / RFC 6665, TS 24.229 §5.4.2.1.1). */
    private volatile RegEventService regEvent;

    private volatile ScheduledExecutorService timer;
    private final ConcurrentHashMap<String, ScheduledFuture<?>> awaitAuthTimers = new ConcurrentHashMap<>();

    @InjectRa(name = "sip-servlet-ra")
    private volatile RaCommandPort sipRa;

    /** Frees the registration entity when the REGISTER transaction is over (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    public ScscfRegisterSbb() {
        this(null, null, null, null, null, null, null);
    }

    public ScscfRegisterSbb(ImsRoleFlags roles, CxClient cx, HssLiteService hss,
                            BindingStore bindings, IscThirdPartyRegister thirdParty) {
        this(roles, cx, hss, bindings, thirdParty, null, null);
    }

    public ScscfRegisterSbb(ImsRoleFlags roles, CxClient cx, HssLiteService hss,
                            BindingStore bindings, IscThirdPartyRegister thirdParty,
                            ElisaProfileService sleeProfiles) {
        this(roles, cx, hss, bindings, thirdParty, sleeProfiles, null);
    }

    public ScscfRegisterSbb(ImsRoleFlags roles, CxClient cx, HssLiteService hss,
                            BindingStore bindings, IscThirdPartyRegister thirdParty,
                            ElisaProfileService sleeProfiles, CxUserDataStore userData) {
        this.roles = roles;
        this.cx = cx;
        this.hss = hss;
        this.bindings = bindings;
        this.thirdParty = thirdParty;
        this.sleeProfiles = sleeProfiles;
        this.userData = userData;
    }

    /** Registrar minimum Expires (RFC 3261 §10.3 step 7); 0 disables the 423 path. */
    public ScscfRegisterSbb withMinExpires(int minExpires) {
        this.minExpires = minExpires;
        return this;
    }

    /** reg-await-auth lifetime (TS 24.229 §5.4.1.2.1 step 7); 0 disables the timer. */
    public ScscfRegisterSbb withAwaitAuthSeconds(long seconds) {
        this.awaitAuthSeconds = seconds;
        return this;
    }

    /** reg event package store (RFC 3680 / RFC 6665); null disables SUBSCRIBE/NOTIFY. */
    public ScscfRegisterSbb withRegEvent(RegEventService regEvent) {
        this.regEvent = regEvent;
        return this;
    }

    @Override public void sbbCreate() {}
    @Override public void sbbActivate() {}
    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void setSbbContext(SbbContext ctx) {
        lifecycle.bind(ctx);
    }

    @Override
    public void unsetSbbContext() {
        lifecycle.unbind();
    }

    /**
     * Convergence on the registration identity: the address-of-record in the To header field
     * (RFC 3261 §10.2, registrar) for REGISTER, the Call-ID of the subscription dialog for
     * SUBSCRIBE (RFC 3265 §3.1.2: SUBSCRIBE creates a dialog identified by Call-ID and tags).
     * Both are initial: each starts its own protocol transaction, and the entity is freed when
     * that transaction is answered.
     */
    @InitialEventSelect(name = "scscf-register")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        return switch (c.getEvent()) {
            case SipRegisterEvent e -> SbbConvergence.initial(SbbConvergence.key(
                    "ScscfRegisterSbb", SbbConvergence.REGISTRATION, e.toUri()));
            case SipSubscribeEvent e -> SbbConvergence.initial(SbbConvergence.key(
                    "ScscfRegisterSbb", "subscribe", e.callId()));
            default -> SbbConvergence.drop();
        };
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (event instanceof SipRegisterEvent reg) {
            onRegister(reg);
        } else if (event instanceof SipSubscribeEvent sub) {
            onSubscribe(sub);
        }
    }

    void onRegister(SipRegisterEvent e) {
        if (roles == null || !roles.scscf()) {
            // No registrar role on this node: the entity has nothing to serve.
            lifecycle.remove();
            return;
        }
        // TS 24.229 §5.4.1.2.1 step 1: the public user identity is the To header field, the
        // private one the "username" Authorization parameter (else derived from To, §5.3.1.2).
        String impu = ImsIdentityKeys.publicIdentity(e.toUri());
        String impi = ImsIdentityKeys.privateIdentity(e.authorization(), e.toUri());
        // The continuation holds only this immutable state + the shared beans:
        // never the pooled SBB object itself.
        new Flow(roles, cx, hss, bindings, thirdParty, sleeProfiles, userData, sipRa,
                e, impi, impu, e.contactUri(), e.expires(), minExpires, awaitAuthSeconds,
                regEvent, timer(), awaitAuthTimers, lifecycle::remove).start();
    }

    /**
     * SUBSCRIBE for the {@code reg} event package (TS 24.229 §5.4.2.1.1, RFC 3680 / RFC 6665).
     * 480 when the Request-URI has no binding (step 0), 403 when the subscriber is not
     * authorised (step 1), else 200 + the initial full-state NOTIFY (step 3).
     */
    void onSubscribe(SipSubscribeEvent e) {
        if (roles == null || !roles.scscf() || regEvent == null) {
            // Nothing serves this subscription here: do not leave its entity behind.
            lifecycle.remove();
            return;
        }
        if (sipRa == null) {
            LOG.warn("[S-CSCF] sipRa not injected — dropped SUBSCRIBE {}", e.callId());
            lifecycle.remove();
            return;
        }
        regEvent.handleSubscribe(e);
        // The SUBSCRIBE is answered (200 + NOTIFY) inside handleSubscribe: nothing is left.
        lifecycle.remove();
    }

    /** Lazily-created reg-await-auth executor (daemon, one thread; never on an SBB event thread). */
    private ScheduledExecutorService timer() {
        ScheduledExecutorService t = timer;
        if (t == null) {
            synchronized (this) {
                if (timer == null) {
                    timer = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread th = new Thread(r, "ims-reg-await-auth");
                        th.setDaemon(true);
                        return th;
                    });
                }
                t = timer;
            }
        }
        return t;
    }

    /** One REGISTER transaction and its Cx continuation. */
    private static final class Flow {

        private final ImsRoleFlags roles;
        private final CxClient cx;
        private final HssLiteService hss;
        private final BindingStore bindings;
        private final IscThirdPartyRegister thirdParty;
        private final ElisaProfileService sleeProfiles;
        private final CxUserDataStore userData;
        private final RaCommandPort sipRa;
        private final SipRegisterEvent e;
        private final String impi;
        private final String impu;
        private final String contact;
        private final int expires;
        private final int minExpires;
        private final long awaitAuthSeconds;
        private final RegEventService regEvent;
        private final ScheduledExecutorService timer;
        private final ConcurrentHashMap<String, ScheduledFuture<?>> awaitAuthTimers;
        /** Frees the entity once this REGISTER transaction is answered (never on the 401 challenge). */
        private final Runnable onFinal;

        /** Per-registration Service-Route user part (TS 24.229 §5.4.1.2.2F c) A: distinct per registration). */
        private final String serviceRouteUser;

        Flow(ImsRoleFlags roles, CxClient cx, HssLiteService hss, BindingStore bindings,
             IscThirdPartyRegister thirdParty, ElisaProfileService sleeProfiles,
             CxUserDataStore userData, RaCommandPort sipRa, SipRegisterEvent e,
             String impi, String impu, String contact, int expires, int minExpires,
             long awaitAuthSeconds, RegEventService regEvent, ScheduledExecutorService timer,
             ConcurrentHashMap<String, ScheduledFuture<?>> awaitAuthTimers, Runnable onFinal) {
            this.roles = roles;
            this.cx = cx;
            this.hss = hss;
            this.bindings = bindings;
            this.thirdParty = thirdParty;
            this.sleeProfiles = sleeProfiles;
            this.userData = userData;
            this.sipRa = sipRa;
            this.e = e;
            this.impi = impi;
            this.impu = impu;
            this.contact = contact;
            this.expires = expires;
            this.minExpires = minExpires;
            this.awaitAuthSeconds = awaitAuthSeconds;
            this.regEvent = regEvent;
            this.timer = timer;
            this.awaitAuthTimers = awaitAuthTimers;
            this.onFinal = onFinal;
            this.serviceRouteUser = newServiceRouteUser();
        }

        void start() {
            // RFC 3261 §8.2.2.3: an option-tag in Require the UAS does not understand is 420.
            List<String> unsupported = unsupportedRequire(e.requireOptionTags());
            if (!unsupported.isEmpty()) {
                send(420, "Bad Extension", Map.of("Unsupported", String.join(", ", unsupported)));
                return;
            }
            // TS 24.229 §5.4.1.2.3 + RFC 3261 §10.3 step 7: an interval below the registrar
            // minimum is 423 with Min-Expires (never for a deregistration, expires == 0).
            if (minExpires > 0 && expires > 0 && expires < minExpires) {
                send(423, "Interval Too Brief", Map.of("Min-Expires", Integer.toString(minExpires)));
                return;
            }
            if (!protectedRegister()) {
                // TS 24.229 §5.4.1.2.1: a REGISTER without the "integrity-protected" parameter,
                // with it set to "no", or without Authorization is an initial registration, and
                // the S-CSCF ignores the "response" parameter of a "no" REGISTER.
                initialRegistration();
                return;
            }
            if (!pairKnown()) {
                // TS 24.229 §5.4.1.2.3A last paragraph: the To IMPU and the Authorization
                // username IMPI match no user here (NOTE 5: not raised when one of them matches).
                // Option taken: this S-CSCF implements no §5.4.1.2.2 restoration, so the
                // clause's "otherwise" branch (500) applies; §5.4.1.2.3B has the same conditional.
                LOG.debug("[S-CSCF] REGISTER callId={} protected but neither {} nor {} is known",
                        e.callId(), impi, impu);
                send(500, "Server Internal Error");
                return;
            }
            if (!hasUsableAuthorization(e.authorization())) {
                // Protected REGISTER without a challenge response: it does not match the
                // expected REGISTER request (§5.4.1.2.3A first paragraph).
                forbidden();
                return;
            }
            if (tryDigestRegister()) {
                return;
            }
            authorize();
        }

        /**
         * Option-tags this registrar does not implement (RFC 3261 §8.2.2.3). {@code path}
         * (inserted by the P-CSCF, §5.2.2.1 step 2) and {@code outbound} (RFC 5626) are the two
         * this S-CSCF supports; everything else gets 420 with the Unsupported list.
         */
        static List<String> unsupportedRequire(List<String> requireTags) {
            if (requireTags == null || requireTags.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (String tag : requireTags) {
                if (tag == null) {
                    continue;
                }
                String t = tag.trim();
                if (t.isEmpty() || "path".equalsIgnoreCase(t) || "outbound".equalsIgnoreCase(t)) {
                    continue;
                }
                out.add(t);
            }
            return out;
        }

        /**
         * Per-registration Service-Route user part (TS 24.229 §5.4.1.2.2F c) A, NOTE 2: a
         * character string in the user part). The {@code reg-} prefix keeps it out of the
         * 32-hex ODi token namespace ({@link AsDialogRegistry#isToken}), so an originating
         * INVITE carrying this Service-Route is not mistaken for an AS return (404).
         */
        private static String newServiceRouteUser() {
            byte[] bytes = new byte[16];
            SERVICE_ROUTE_RANDOM.nextBytes(bytes);
            return "reg-" + java.util.HexFormat.of().formatHex(bytes);
        }

        /** TS 24.229 §5.4.1.2.1 step 7: start reg-await-auth; a later challenge replaces it. */
        private void scheduleAwaitAuth() {
            long secs = awaitAuthSeconds;
            if (secs <= 0 || timer == null) {
                return;
            }
            ScheduledFuture<?> f = timer.schedule(
                    () -> onAwaitAuthExpiry(e.callId(), impi, impu, cx, hss, bindings),
                    secs, TimeUnit.SECONDS);
            ScheduledFuture<?> prev = awaitAuthTimers.put(e.callId(), f);
            if (prev != null) {
                prev.cancel(false);
            }
        }

        /** Stop reg-await-auth when the authentication response is accepted. */
        private void cancelAwaitAuth() {
            ScheduledFuture<?> f = awaitAuthTimers.remove(e.callId());
            if (f != null) {
                f.cancel(false);
            }
        }

        /**
         * TS 24.229 §5.4.1.2.3 NOTE 2 + TS 33.203 §6.1.2.3 (CM3): when reg-await-auth expires the
         * authentication is considered failed; the pending challenge is dropped (never kept
         * forever) and the failure is reported to the HSS as AUTHENTICATION_TIMEOUT (TS 29.228
         * §6.1.6), leaving an already-registered public identity registered.
         */
        static void onAwaitAuthExpiry(String callId, String impi, String impu, CxClient cx,
                                      HssLiteService hss, BindingStore bindings) {
            if (hss != null) {
                hss.takePending(callId);
                hss.takePending(impi);
                hss.takeDigest(callId);
                hss.takeDigest(impi);
            }
            if (cx == null) {
                return;
            }
            boolean alreadyRegistered = bindings != null && impu != null && bindings.findLive(impu).isPresent();
            if (alreadyRegistered) {
                LOG.debug("[S-CSCF] reg-await-auth expired for registered impu={} — left registered", impu);
                return;
            }
            LOG.debug("[S-CSCF] reg-await-auth expired callId={} impu={} — reporting AUTHENTICATION_TIMEOUT",
                    callId, impu);
            cx.sar(impi, impu, CxCodec.SAT_AUTHENTICATION_TIMEOUT, null, a -> {
                if (!a.available()) {
                    LOG.warn("[S-CSCF] auth-timeout SAR failed impu={} outcome={}", impu, a.outcome());
                }
            });
        }

        /**
         * {@code integrity-protected} of the Authorization header field (TS 24.229 §7.2A.2).
         * The P-CSCF inserts it and removes the UE's value first (§5.2.2.1 step 4B). The
         * installed RA event carries no parsed field for it, so the header text is read.
         */
        private String integrityProtected() {
            return SipDigestAuth.param(e.authorization(), "integrity-protected");
        }

        /** TS 24.229 §5.4.1.2.1: "no" or absent means the S-CSCF treats it as initial. */
        private boolean protectedRegister() {
            String v = integrityProtected();
            return v != null && !"no".equalsIgnoreCase(v.trim());
        }

        /** UAR (I-CSCF role present) then a challenge; TS 24.229 §5.4.1.2.1 steps 3-7. */
        private void initialRegistration() {
            // UAR is the I-CSCF's (TS 29.229 §6.1.1): a split S-CSCF goes straight to MAR.
            if (roles.icscf()) {
                cx.uar(impi, impu, key("UAR"), a -> {
                    if (!a.available()) {
                        timeout();
                        return;
                    }
                    if (!CxCodec.uaaSuccess(a.avps())) {
                        forbidden();
                        return;
                    }
                    challenge();
                });
                return;
            }
            challenge();
        }

        /**
         * TS 24.229 §5.4.1.2.3A: is the To IMPU or the username IMPI a user this S-CSCF knows
         * as a pending challenge or a registered subscriber? NOTE 5: matching only one of the
         * two does not raise the 500. The 500 itself is the "otherwise" branch for an S-CSCF
         * without §5.4.1.2.2 restoration procedures (TS_24.229.md:17153-17159; same in §5.4.1.2.3B).
         */
        private boolean pairKnown() {
            if (hss == null) {
                return true;
            }
            HssLiteService.PendingAuth p = hss.peekPending(e.callId())
                    .or(() -> hss.peekPending(impi)).orElse(null);
            if (p != null && (samePrivateIdentity(p.impi(), impi) || sameIdentity(p.impu(), impu))) {
                return true;
            }
            HssLiteService.PendingDigest d = hss.peekDigest(e.callId())
                    .or(() -> hss.peekDigest(impi)).orElse(null);
            if (d != null && (samePrivateIdentity(d.impi(), impi) || sameIdentity(d.impu(), impu))) {
                return true;
            }
            // A registered user at this S-CSCF (§5.4.1.2.3A/B: "registered ... user at
            // this S-CSCF"). In remote Cx mode the HssLite table above is not the
            // registration source — the binding store is; without this check a
            // legitimately registered user's protected re-REGISTER would take the 500.
            if (bindings != null && impu != null && bindings.findLive(impu).isPresent()) {
                return true;
            }
            return hss.findByImpi(impi).isPresent() || hss.findByImpu(impu).isPresent();
        }

        /** 401 with an AKA challenge, or the lab dashboard SIP-Digest challenge. */
        private void challenge() {
            if (embedded() && hss != null) {
                ImsSubscriber sub = hss.findByImpi(impi)
                        .or(() -> hss.findByImpu(impu))
                        .or(() -> hss.resolveIdentity(impu))
                        .orElse(null);
                if (sub != null && sub.fsA1Hash != null && !sub.fsA1Hash.isBlank()) {
                    String nonce = SipDigestAuth.newNonce();
                    hss.rememberDigest(e.callId(), impi, impu, nonce, sub.fsA1Hash);
                    send(401, "Unauthorized",
                            Map.of("WWW-Authenticate",
                                    SipDigestAuth.wwwAuthenticate(realm(), nonce)));
                    scheduleAwaitAuth();
                    LOG.debug("[S-CSCF] Digest challenge callId={} impi={}", e.callId(), impi);
                    return;
                }
            }
            cx.mar(impi, impu, key("MAR"), a -> {
                if (!a.available()) {
                    timeout();
                    return;
                }
                challengeAka(a.avps());
            });
        }

        /** 401 with an RFC 3310 AKAv1-MD5 challenge built from a Cx MAA. */
        private void challengeAka(Map<Integer, String> maa) {
            if (!"2001".equals(maa.get(CxCodec.RESULT_CODE))) {
                forbidden();
                return;
            }
            String randAutn = maa.get(CxCodec.SIP_AUTHENTICATE);
            if (randAutn == null || randAutn.length() < 64) {
                send(500, "Server Internal Error");
                return;
            }
            String xresHex = maa.get(CxCodec.SIP_AUTHORIZATION);
            if (xresHex == null || xresHex.isBlank()) {
                send(500, "Server Internal Error");
                return;
            }
            byte[] rand = AkaMd5.parseHex(randAutn.substring(0, 32));
            byte[] autn = AkaMd5.parseHex(randAutn.substring(32, 64));
            // TS 29.229: the S-CSCF keeps XRES from the MAA to verify the UE's response.
            if (hss != null) {
                hss.rememberChallenge(e.callId(), impi, impu,
                        AkaMd5.parseHex(xresHex), AkaMd5.nonce(rand, autn));
            }
            send(401, "Unauthorized",
                    Map.of("WWW-Authenticate", AkaMd5.wwwAuthenticate(realm(), rand, autn)));
            scheduleAwaitAuth();
            LOG.debug("[S-CSCF] AKA challenge callId={} impi={}", e.callId(), impi);
        }

        /** Dashboard SIP Digest: HA1 comes from the local subscriber table (embedded only). */
        private boolean tryDigestRegister() {
            if (hss == null || !embedded() || SipDigestAuth.isAka(e.authorization())
                    || !SipDigestAuth.isMd5Digest(e.authorization())) {
                return false;
            }
            // §5.4.1.2.3B: the expected REGISTER request is the one the challenge was sent
            // for, i.e. the same Call-ID (a challenge of another Call-ID is a mismatch).
            var pending = hss.peekDigest(e.callId());
            if (pending.isEmpty()) {
                return false;
            }
            HssLiteService.PendingDigest d = pending.get();
            // TS 24.229 §5.4.1.2.3B: a challenge response that does not match the expected
            // REGISTER request is a failed authentication (403).
            if (!samePrivateIdentity(d.impi(), impi)
                    || !SipDigestAuth.verify(e.authorization(), d.ha1(), "REGISTER", d.nonce())) {
                forbidden();
                return true;
            }
            hss.takeDigest(e.callId());
            hss.takeDigest(impi);
            cancelAwaitAuth();
            sendSar();
            return true;
        }

        private void authorize() {
            // §5.4.1.2.3A: the expected REGISTER request is the one the challenge was sent
            // for - same Call-ID. A response under another Call-ID is a mismatch (403 below).
            var pending = hss.peekPending(e.callId());
            byte[] auts = AkaMd5.auts(e.authorization());
            if (auts != null) {
                // TS 24.229 §5.4.1.2.3A: the S-CSCF sends "the value of the auts header field
                // parameter received from the UE and the stored RAND" (TS 33.203 §6.1.3,
                // TS 29.229 §6.3.11: SIP-Authorization = RAND ‖ AUTS). The RAND of the UE's
                // nonce is never used: the UE's nonce is not the S-CSCF's stored challenge.
                byte[] storedRand = pending.isEmpty() || !samePrivateIdentity(pending.get().impi(), impi)
                        ? null : AkaMd5.randFromNonce(pending.get().nonce());
                if (storedRand == null) {
                    forbidden();
                    return;
                }
                hss.takePending(e.callId());
                hss.takePending(impi);
                cx.marResync(impi, impu, key("MAR-RESYNC"),
                        AkaMd5.toHex(storedRand) + AkaMd5.toHex(auts), a -> {
                            if (!a.available()) {
                                timeout();
                                return;
                            }
                            challengeAka(a.avps());
                        });
                return;
            }
            // TS 24.229 §5.4.1.2.3A first paragraph: the challenge response must match the
            // expected REGISTER request (same private identity, same nonce, same XRES).
            if (pending.isEmpty() || !samePrivateIdentity(pending.get().impi(), impi)
                    || !AkaMd5.verifyResponse(e.authorization(), pending.get().xres(),
                            "REGISTER", pending.get().nonce())) {
                forbidden();
                return;
            }
            hss.takePending(e.callId());
            hss.takePending(impi);
            cancelAwaitAuth();
            sendSar();
        }

        private void sendSar() {
            // TS 29.229 §6.3.15: REGISTRATION only for the first registration of the identity.
            boolean registered = userData != null && userData.find(impu).isPresent();
            int assignmentType = expires == 0 ? CxCodec.SAT_USER_DEREGISTRATION
                    : registered ? CxCodec.SAT_RE_REGISTRATION : CxCodec.SAT_REGISTRATION;
            cx.sar(impi, impu, assignmentType, key("SAR"), a -> {
                if (!a.available()) {
                    timeout();
                    return;
                }
                if (!CxCodec.saaSuccess(a.avps())) {
                    forbidden();
                    return;
                }
                registered(a.avps());
            });
        }

        /** SAA handled: cache the User-Data profile, store the implicit set, answer 200. */
        private void registered(Map<Integer, String> saa) {
            CxUserData profile = null;
            String xml = saa.get(CxCodec.USER_DATA);
            if (xml != null && !xml.isBlank()) {
                try {
                    profile = CxUserData.parse(xml);
                } catch (RuntimeException ex) {
                    LOG.error("[S-CSCF] SAA User-Data invalid callId={} impu={}: {}",
                            e.callId(), impu, ex.toString());
                    send(500, "Server Internal Error");
                    return;
                }
            } else if (expires > 0) {
                LOG.error("[S-CSCF] SAA without User-Data callId={} impu={} "
                        + "(remote mode needs a TS 29.228 profile)", e.callId(), impu);
                send(500, "Server Internal Error");
                return;
            }
            if (expires > 0 && !identityBelongsToAuthenticatedUser(profile)) {
                // RFC 3261 §10.3 step 4: the authenticated user may not modify this
                // address-of-record. The HSS association check (TS 29.228 §6.1.2.1 step 2)
                // is the first line; this is the S-CSCF's own check when the answer slips through.
                LOG.warn("[S-CSCF] REGISTER callId={} impi={} not authorized for impu={}",
                        e.callId(), impi, impu);
                forbidden();
                return;
            }
            if (profile != null && userData != null) {
                userData.put(profile, expires);
            }
            List<String> implicit = profile == null ? List.of() : profile.implicitSet(impu);
            if (implicit.isEmpty() && expires == 0 && userData != null) {
                // A deregistration SAA has no User-Data: the implicit set comes from the
                // cached profile, so every alias is deregistered, not just the REGISTER one.
                implicit = userData.find(impu).map(d -> d.implicitSet(impu)).orElse(List.of());
            }
            if (implicit.isEmpty()) {
                implicit = List.of(impu);
            }
            if (expires == 0) {
                deregister(profile, implicit);
                return;
            }
            for (String identity : implicit) {
                // Contact and Path only: the received flow is the edge proxy's state,
                // and this REGISTER may come from the I-CSCF (RFC 5626; TS 24.229
                // §5.4.3.3 step 10 d). Writing it here sent terminating INVITEs to the
                // I-CSCF instead of the UE.
                bindings.upsert(identity, contact, e.pathHeader(), e.callId(), expires);
            }
            if (expires > 0) {
                mirrorSubscriberProfile();
            }
            send(200, "OK", okHeaders(profile, implicit));
            LOG.debug("[S-CSCF] REGISTER ok impu={} expires={}", impu, expires);
            // TS 24.229 §5.4.1.2.2 / §5.4.1.7: third-party REGISTER to the AS(es) of the iFC,
            // after the UE has its 200 OK.
            if (thirdParty != null) {
                thirdParty.notifyAs(impu, profile == null ? null : profile.ifcJson(impu), expires);
            }
        }

        /**
         * TS 24.229 §5.4.1.4.1: user-initiated deregistration. Step 1 verifies an existing
         * contact (481 when a named contact is not registered), step 6/7 removes the binding(s),
         * step 10 answers 200 listing every deregistered contact with expires=0, and §5.4.1.7 f)
         * sends the third-party REGISTER with expires 0. Step 5 (release of INVITE dialogs) is
         * not reachable from this registrar (it owns no dialog state) — see REPORT.
         */
        private void deregister(CxUserData profile, List<String> implicit) {
            // §5.4.1.4.1 step 8: the third-party REGISTER goes to the ASes of the processed
            // service profile. A deregistration SAA carries no User-Data, so fall back to the
            // cached profile (read before removeSubscription below drops it).
            String ifcJson = profile != null ? profile.ifcJson(impu)
                    : userData == null ? null
                    : userData.find(impu).map(p -> p.ifcJson(impu)).orElse(null);
            boolean wildcard = "*".equals(contact);
            List<String> removed = new ArrayList<>();
            if (wildcard) {
                // §5.4.1.4.1 step 7: Contact "*" + Expires 0 removes all bound contacts.
                for (String identity : implicit) {
                    for (String c : bindings.deregisterAll(identity)) {
                        if (c != null && !removed.contains(c)) {
                            removed.add(c);
                        }
                    }
                }
            } else {
                boolean found = false;
                for (String identity : implicit) {
                    if (bindings.deregisterContact(identity, contact)) {
                        found = true;
                        if (contact != null && !removed.contains(contact)) {
                            removed.add(contact);
                        }
                    }
                }
                if (!found) {
                    // §5.4.1.4.1 step 1: no associated contact or flow exists.
                    LOG.debug("[S-CSCF] REGISTER dereg callId={} unknown contact={} — 481",
                            e.callId(), contact);
                    send(481, "Call Leg/Transaction Does Not Exist");
                    return;
                }
            }
            if (userData != null) {
                userData.removeSubscription(impu);
            }
            Map<String, String> h = new LinkedHashMap<>();
            if (!removed.isEmpty()) {
                h.put("Contact", removed.stream()
                        .map(c -> (c.startsWith("<") ? c : "<" + c + ">") + ";expires=0")
                        .collect(java.util.stream.Collectors.joining(", ")));
            }
            send(200, "OK", h);
            LOG.debug("[S-CSCF] REGISTER dereg ok impu={} wildcard={} removed={}", impu, wildcard, removed);
            if (thirdParty != null) {
                thirdParty.notifyAs(impu, ifcJson, 0);
            }
        }

        /**
         * Contents of the 200 (OK), TS 24.229 §5.4.1.2.2F: a) the list of received Path header fields,
         * b) P-Associated-URI, c) a per-registration Service-Route URI marking the UE-originating case,
         * f) Contact with the expires parameter (RFC 3261 §10.3 step 8). The P-Charging-Vector of e) is
         * added by {@link #send(int, String, Map)}. Not sent: d) P-Charging-Function-Addresses, g) GRUUs,
         * j) to l) Feature-Caps.
         */
        private Map<String, String> okHeaders(CxUserData profile, List<String> implicit) {
            Map<String, String> h = new LinkedHashMap<>();
            // §5.4.1.2.2F a): echo exactly the received Path list; a REGISTER that carried no
            // Path gets no synthesised value (the P-CSCF is the node that inserts Path, §5.2.2.1).
            if (e.pathHeader() != null && !e.pathHeader().isBlank()) {
                h.put("Path", e.pathHeader());
            }
            // §5.4.1.2.2F c) A): the S-CSCF URI with a per-registration user part and the "orig"
            // parameter — the UE-originating indication of §5.4.3.1.
            String route = AsDialogRegistry.withUserPart(roles.scscfUri(), serviceRouteUser) + ";lr;orig";
            h.put("Service-Route", "<" + route + ">");
            List<String> associated = implicit.stream()
                    .filter(id -> profile == null || !profile.barred(id))
                    .map(id -> "<" + (id.contains(":") ? id : "sip:" + id) + ">").toList();
            if (!associated.isEmpty()) {
                h.put("P-Associated-URI", String.join(", ", associated));
            }
            if (expires > 0 && contact != null && !contact.isBlank()) {
                h.put("Contact", (contact.startsWith("<") ? contact : "<" + contact + ">") + ";expires=" + expires);
            }
            return h;
        }

        /** SLEE profile mirror of the local subscriber row (embedded mode only). */
        private void mirrorSubscriberProfile() {
            if (!embedded() || sleeProfiles == null || hss == null) {
                return;
            }
            ImsSubscriber row = hss.findByImpi(impi)
                    .or(() -> hss.findByImpu(impu))
                    .orElse(null);
            if (row != null) {
                sleeProfiles.upsertSubscriber(row);
            }
        }

        private boolean embedded() {
            return cx != null && cx.embedded();
        }

        /**
         * Does the authenticated private identity belong to the public identity being
         * registered? The SAA profile (TS 29.228 Annex B) names the PrivateID and its
         * PublicIdentities; the HSS-lite of embedded mode answers a single-identity profile,
         * so an alias of the same subscription is left to the subscriber association check
         * (TS 29.228 §6.5, implicit registration set).
         */
        private boolean identityBelongsToAuthenticatedUser(CxUserData profile) {
            if (profile != null) {
                if (profile.privateId() != null && !samePrivateIdentity(profile.privateId(), impi)) {
                    return false;
                }
                if (profile.knows(impu) || !profile.implicitSet(impu).isEmpty()) {
                    return true;
                }
            }
            return embedded() && hss != null && hss.identitiesAssociated(impi, impu);
        }

        private String realm() {
            return roles.realm() != null ? roles.realm() : "ims.lab";
        }

        private String key(String cmd) {
            return e.callId() + ":" + cmd;
        }

        private void timeout() {
            send(504, "Server Time-out");
        }

        private void forbidden() {
            send(403, "Forbidden");
        }

        private void send(int status, String reason) {
            send(status, reason, Map.of());
        }

        /**
         * Every REGISTER response carries the P-Charging-Vector of this transaction
         * (TS 24.229 §5.4.1.2.2F e) for the 200, §5.4.1.2.3 for error responses): a type 1
         * term-ioi and the icid-value. The orig-ioi is added only when received, and the RA
         * delivers no received P-Charging-Vector on REGISTER, so it is omitted here.
         */
        private void send(int status, String reason, Map<String, String> headers) {
            RaCommandPort p = sipRa;
            if (p == null) {
                LOG.warn("[S-CSCF] sipRa not injected — dropped {} {}", status, reason);
            } else {
                Map<String, String> withVector = new LinkedHashMap<>(headers == null ? Map.of() : headers);
                withVector.putIfAbsent(PChargingVectors.HEADER, chargingVector());
                p.sendCommand(withVector.isEmpty()
                        ? SendResponse.of(e.callId(), status, reason)
                        : SendResponse.withHeaders(e.callId(), status, reason, withVector));
            }
            // 401 is the challenge of a registration that continues under the same key; every
            // other answer ends it, so the entity and its convergence entry are freed.
            if (status != 401) {
                cancelAwaitAuth();
                if (onFinal != null) {
                    onFinal.run();
                }
            }
        }

        /** {@code icid-value=<icid>;term-ioi=<realm>} for this REGISTER transaction. */
        private String chargingVector() {
            return "icid-value=" + PChargingVectors.synthesizeIcid(e.callId())
                    + ";term-ioi=" + realm();
        }
    }

    /** Same public identity: {@code CxUserData.normalize} removes brackets, parameters and case. */
    static boolean sameIdentity(String a, String b) {
        String x = CxUserData.normalize(a);
        String y = CxUserData.normalize(b);
        return x != null && x.equals(y);
    }

    /**
     * Same private identity. A SIP digest client sends the user part only
     * ({@code username="alice"}) while the subscription's IMPI carries the realm
     * ({@code alice@ims.lab}): the user parts are compared in that case.
     */
    static boolean samePrivateIdentity(String a, String b) {
        String x = ImsIdentityKeys.normalizePrivateIdentity(a);
        String y = ImsIdentityKeys.normalizePrivateIdentity(b);
        if (x == null || y == null) {
            return x == null && y == null;
        }
        if (x.equalsIgnoreCase(y)) {
            return true;
        }
        int atX = x.indexOf('@');
        int atY = y.indexOf('@');
        String userX = atX < 0 ? x : x.substring(0, atX);
        String userY = atY < 0 ? y : y.substring(0, atY);
        return (atX < 0 || atY < 0) && userX.equalsIgnoreCase(userY);
    }

    /**
     * True when Authorization carries a non-empty Digest response (second REGISTER).
     * Lab SIPp often sends {@code Authorization: … response=""} on the first hop —
     * treat that as unauthenticated so we issue 401, not 403.
     */
    static boolean hasUsableAuthorization(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return false;
        }
        // A resync REGISTER (RFC 3310 §3.4) carries auts, typically with an empty response.
        return AkaMd5.hasResponse(authorization) || AkaMd5.auts(authorization) != null;
    }
}
