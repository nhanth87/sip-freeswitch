package et.elisa.bootstrap;

import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.DistributedSbbEntityPool;
import com.microjainslee.cluster.RaHaSupport;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.ra.diameter.DiameterRaEndpoint;
import com.microjainslee.ra.diameter.DiameterResourceAdaptor;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.prometheus.PrometheusRaEndpoint;
import com.microjainslee.ra.prometheus.PrometheusResourceAdaptor;
import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.SipServletRaEndpoint;
import com.microjainslee.ra.sipservlet.SipServletResourceAdaptor;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInfoEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import com.microjainslee.ra.sipservlet.events.IceCandidateEvent;
import com.microjainslee.ra.sipservlet.events.IceCompletedEvent;
import com.microjainslee.ra.sipservlet.events.IceFailedEvent;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipSubscribeEvent;
import com.microjainslee.telemetry.MicrometerTelemetryPort;
import com.microjainslee.telemetry.TelemetryDispatchObserver;
import com.microjainslee.telemetry.TelemetryPort;
import com.microjainslee.telemetry.TelemetryRaObserver;
import et.elisa.acl.SipIngressAclService;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.cluster.ElisaClusterViewBridge;
import et.elisa.cluster.ElisaInfinispanManager;
import et.elisa.cluster.FsPairRegistry;
import et.elisa.cmp.DialogCmpPersistence;
import et.elisa.esl.FreeSwitchRaBridge;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.gm.GmIpsecClient;
import et.elisa.ims.gm.GmSecurityMode;
import et.elisa.ims.gm.GmSecurityService;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxServer;
import et.elisa.ims.cx.DiameterCxSbb;
import et.elisa.ims.cx.DiameterRaBridge;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.icscf.IcscfRoutingSbb;
import et.elisa.ims.pcscf.PcscfProxySbb;
import et.elisa.ims.reg.InboundSipText;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.reg.RegEventService;
import et.elisa.ims.rx.RxCallCoordinator;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.ims.scscf.IscAsRouter;
import et.elisa.ims.scscf.IscThirdPartyRegister;
import et.elisa.ims.scscf.ScscfInviteSbb;
import et.elisa.ims.mmtel.MmtelService;
import et.elisa.cdr.CdrIngestService;
import et.elisa.ims.scscf.ScscfRegisterSbb;
import et.elisa.media.MediaIceTurnPolicy;
import et.elisa.metrics.SipCpsMetrics;
import com.microjainslee.ra.freeswitch.FreeSwitchRaConfig;
import com.microjainslee.ra.freeswitch.FreeSwitchRaEndpoint;
import com.microjainslee.ra.freeswitch.FreeSwitchResourceAdaptor;
import com.microjainslee.ra.freeswitch.events.FsApiResponseEvent;
import com.microjainslee.ra.freeswitch.events.FsChannelEvent;
import com.microjainslee.ra.freeswitch.events.FsHeartbeatEvent;
import et.elisa.sbbs.FreeSwitchMonitorSbb;
import et.elisa.sbbs.IceNegotiationSbb;
import et.elisa.sbbs.ProxySbb;
import et.elisa.sbbs.RegistrationSbb;
import et.elisa.sbbs.SbbEntityCountReporter;
import et.elisa.profile.ElisaProfileService;
import et.elisa.session.CallSessionService;
import et.elisa.session.CallSessionSbb;
import et.elisa.session.FsCallControl;
import et.elisa.recovery.SbbRecoveryManagerImpl;
import com.microjainslee.core.recovery.SessionRecoveryService;
import com.microjainslee.core.recovery.SessionRecoveryServiceImpl;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
final class ElisaBootstrap {

    private static final Logger LOG = LogManager.getLogger(ElisaBootstrap.class);

    @Inject MicroSleeContainer container;
    @Inject SipCpsMetrics cpsMetrics;
    @Inject SipIngressAclService sipAcl;
    @Inject MediaIceTurnPolicy mediaPolicy;
    @Inject FreeSwitchRaBridge freeSwitchRaBridge;
    @Inject FsPairRegistry fsPairRegistry;
    @Inject DialogCheckpointStore dialogCheckpoints;
    @Inject DialogCmpPersistence dialogCmp;
    @Inject ImsRoleFlags imsRoles;
    @Inject CxClient cxClient;
    @Inject CxServer cxServer;
    @Inject et.elisa.ims.cx.CxUserDataStore cxUserData;
    @Inject HssLiteService hssLite;
    @Inject BindingStore bindingStore;
    @Inject IscAsRouter iscAsRouter;
    @Inject et.elisa.ims.trunk.SipTrunkService sipTrunks;
    @Inject IscThirdPartyRegister thirdParty;
    @Inject RegEventService regEventService;
    @Inject DiameterRaBridge diameterRaBridge;
    @Inject PeerReadiness peerReadiness;
    @Inject CallSessionService callSessionService;
    @Inject FsCallControl fsCallControl;
    @Inject AsDialogRegistry asDialogRegistry;
    @Inject ElisaProfileService elisaProfiles;
    @Inject et.elisa.tenant.TenantService tenantService;
    @Inject SbbRecoveryManagerImpl sbbRecovery;
    @Inject ElisaInfinispanManager elisaIspn;
    @Inject ElisaClusterViewBridge clusterViewBridge;
    @Inject et.elisa.ims.charging.OnlineChargingService onlineCharging;
    @Inject et.elisa.ims.charging.DiameterRfAcrEmitter rfAcrEmitter;
    @Inject MmtelService mmtelService;
    @Inject CdrIngestService cdrIngest;

    @ConfigProperty(name = "sip.ra.host", defaultValue = "0.0.0.0") String sipHost;
    @ConfigProperty(name = "sip.ra.udp-port", defaultValue = "5060") int udpPort;
    @ConfigProperty(name = "sip.ra.tcp-port", defaultValue = "5060") int tcpPort;
    @ConfigProperty(name = "sip.ra.ice-enabled", defaultValue = "true") boolean iceEnabled;
    @ConfigProperty(name = "sip.ra.stun-server", defaultValue = "stun.l.google.com") String stunServer;
    @ConfigProperty(name = "sip.ra.stun-port", defaultValue = "3478") int stunPort;
    @ConfigProperty(name = "sip.ra.ice-keep-alive-secs", defaultValue = "30") long iceKeepAliveSecs;
    /**
     * Peers inside the I-CSCF trust domain (TS 24.229 §5.3.1.2 NOTE 1, §5.3.2.1A, §5.3.5):
     * comma separated host names, domain suffixes or IPv4 prefixes.
     */
    @ConfigProperty(name = "sf.ims.trusted-peers", defaultValue = "ims.lab") String trustedPeers;
    @ConfigProperty(name = "sip.trunk.freeswitch-uri", defaultValue = "sip:1000@127.0.0.1:5062") String freeswitchTrunkUri;
    @ConfigProperty(name = "sip.trunk.domain", defaultValue = "freeswitch.lab") String trunkDomain;
    @ConfigProperty(name = "sf.esl.host", defaultValue = "localhost") String eslHost;
    @ConfigProperty(name = "sf.esl.port", defaultValue = "8021") int eslPort;
    /** W15: no code default — SF_ESL_PASSWORD is checked at start (StartupSecrets). */
    @ConfigProperty(name = "sf.esl.password", defaultValue = "") String eslPassword;
    /** CHANNEL_PARK is required: the core controls every parked channel (ra-freeswitch default omits it). */
    @ConfigProperty(name = "sf.esl.subscribe-events",
            defaultValue = "HEARTBEAT CHANNEL_CREATE CHANNEL_ANSWER CHANNEL_HANGUP CHANNEL_DESTROY CHANNEL_PARK")
    String eslSubscribeEvents;
    @ConfigProperty(name = "sf.ims.cx.listen-host", defaultValue = "0.0.0.0") String cxHost;
    @ConfigProperty(name = "sf.ims.cx.listen-port", defaultValue = "3868") int cxPort;
    @ConfigProperty(name = "sf.ims.cx.origin-host", defaultValue = "elisa.ims.lab") String cxOriginHost;
    @ConfigProperty(name = "sf.ims.cx.origin-realm", defaultValue = "ims.lab") String cxOriginRealm;
    @ConfigProperty(name = "sf.ims.cx.peer-host", defaultValue = "") String cxPeerHost;
    @ConfigProperty(name = "sf.ims.cx.peer-port", defaultValue = "3868") int cxPeerPort;
    @ConfigProperty(name = "sf.ims.cx.destination-host", defaultValue = "hss.ims.lab") String cxDestHost;
    @ConfigProperty(name = "sf.ims.cx.destination-realm", defaultValue = "ims.lab") String cxDestRealm;
    @ConfigProperty(name = "sf.ims.cx.transport", defaultValue = "tcp") String cxTransport;
    @ConfigProperty(name = "sf.ims.cx.peer-role", defaultValue = "client") String cxPeerRole;
    @ConfigProperty(name = "microjainslee.container.sbb-pool-min", defaultValue = "16") int sbbPoolMin;
    @ConfigProperty(name = "microjainslee.container.sbb-pool-max", defaultValue = "40960") int sbbPoolMax;
    @ConfigProperty(name = "sf.ims.cx.enabled", defaultValue = "true") boolean cxEnabled;
    @ConfigProperty(name = "sf.ims.rx.enabled", defaultValue = "false") boolean rxEnabled;
    @ConfigProperty(name = "sf.ims.rx.destination-host", defaultValue = "pcrf.ims.lab") String rxDestHost;
    @ConfigProperty(name = "sf.ims.rx.destination-realm", defaultValue = "ims.lab") String rxDestRealm;
    @ConfigProperty(name = "sf.ims.rx.peer-host", defaultValue = "") String rxPeerHost;
    @ConfigProperty(name = "sf.ims.rx.peer-port", defaultValue = "3868") int rxPeerPort;
    @ConfigProperty(name = "sf.ims.rx.request-timeout-ms", defaultValue = "3000") long rxRequestTimeoutMs;
    @ConfigProperty(name = "sf.ims.rx.no-answer", defaultValue = "RELEASE") String rxNoAnswer;
    @ConfigProperty(name = "sf.ims.rx.ts29213.default-rtcp-bitrate-bps") java.util.Optional<Long> rxRtcpBitrateBps;
    /** Registrar minimum Expires (RFC 3261 §10.3 step 7, TS 24.229 §5.4.1.2.3); 0 disables 423. */
    @ConfigProperty(name = "sf.ims.reg.min-expires", defaultValue = "0") int regMinExpires;
    /** reg-await-auth lifetime (TS 24.229 §5.4.1.2.1 step 7); 0 disables the timer. */
    @ConfigProperty(name = "sf.ims.reg.await-auth-seconds", defaultValue = "60") long regAwaitAuthSeconds;
    /**
     * Gm IPsec sec-agree policy (TS 33.203 clause 7 / RFC 3329): {@code required} is the
     * product default; an invalid value stops the node at start (never defaults silently).
     */
    @ConfigProperty(name = "sf.ims.gm.security", defaultValue = "required") String gmSecurity;
    /** Unix socket of the {@code gm-ipsecd} daemon (slice A). */
    @ConfigProperty(name = "sf.ims.gm.socket-path", defaultValue = "/run/gm-ipsecd.sock") String gmSocketPath;
    /** Period of the {@code SBB_ENTITIES} log line the soak samples; 0 disables it. */
    @ConfigProperty(name = "sf.sbb.counts.interval-seconds", defaultValue = "60") long sbbCountsIntervalSeconds;

    private volatile SipServletRaEndpoint sipEndpoint;
    private volatile FreeSwitchRaEndpoint freeSwitchEndpoint;
    private volatile DiameterRaEndpoint diameterEndpoint;
    private volatile RxCallCoordinator rxCoordinator;
    private volatile TelemetryPort telemetryPort;
    private volatile GmSecurityService gmSecurityService;
    private volatile InitialEventSelectorDispatcher iesDispatcher;
    private volatile SbbEntityCountReporter sbbCounts;
    private volatile boolean started;

    void onStart(@Observes StartupEvent ev) {
        if (started) {
            return;
        }
        started = true;
        LOG.info("Elisa IMS Core bootstrap roles={}", imsRoles.summary());
        // Gm IPsec sec-agree policy: parse first, so an invalid value refuses the node at
        // start (RULES §6 fail-closed, never silently default).
        GmSecurityMode gmMode = GmSecurityMode.parse(gmSecurity);
        gmSecurityService = new GmSecurityService(gmMode,
                gmMode == GmSecurityMode.OFF ? null : new GmIpsecClient(gmSocketPath));
        if (gmMode == GmSecurityMode.OFF) {
            LOG.warn("Gm IPsec sec-agree OFF — legacy REGISTER behaviour, no Security-Client/Server/Verify");
        } else if (gmMode == GmSecurityMode.OPTIONAL) {
            LOG.warn("Gm IPsec sec-agree OPTIONAL — unprotected REGISTERs proceed with a WARN");
        }
        if (container.getState() != MicroSleeContainer.State.STARTED) {
            container.start();
        }
        bindDistributedSbbPool();
        elisaProfiles.provisionTables();
        try {
            int warmed = elisaProfiles.warmSubscribers(hssLite.listSubscribers());
            LOG.info("SLEE Profile warm ImsSubscriber count={}", warmed);
            int tenantsWarmed = elisaProfiles.warmTenants(tenantService.listAll());
            LOG.info("SLEE Profile warm MvnoTenant count={}", tenantsWarmed);
        } catch (RuntimeException ex) {
            LOG.warn("SLEE Profile warm skipped (DB not ready?): {}", ex.toString());
        }
        try {
            sipTrunks.ensureDefaultIfEmpty();
        } catch (RuntimeException ex) {
            LOG.warn("SIP trunk seed skipped (DB not ready?): {}", ex.toString());
        }
        wireTelemetry();
        if (rxEnabled) {
            // The current router has one SIP SBB per event class. Refuse a
            // combined role explicitly instead of enabling Rx on a P-CSCF that
            // would never receive the SIP events.
            if (!imsRoles.pcscf() || imsRoles.icscf() || imsRoles.scscf() || imsRoles.hss()) {
                throw new IllegalStateException("sf.ims.rx.enabled requires a split P-CSCF-only role");
            }
            rxCoordinator = new RxCallCoordinator(new RxCallCoordinator.Config(
                    cxOriginHost, rxDestHost, rxDestRealm, rxRequestTimeoutMs, rxNoAnswer,
                    rxRtcpBitrateBps.orElse(null)));
        }
        registerSbbTypes();
        bindInitialEventSelector();
        startSbbCounts();
        if (needsSipPlane()) {
            wireSipRa();
        } else {
            LOG.info("SIP RA skipped (role plane has no CSCF — HSS-only / Cx service)");
        }
        if (needsFsPlane()) {
            wireFreeSwitchRa();
        } else {
            LOG.info("FreeSWITCH RA skipped (not S-CSCF / non-IMS edge)");
        }
        wireDiameterRa();
        wirePrometheusRa();
        mapEventToSbb();
        wireSbbRecovery();
        FsPairRegistry.EslTarget primary = fsPairRegistry.primary().orElse(null);
        String waiting = peerReadiness.waitingOn();
        if (waiting == null) {
            // No Diameter RA wired (e.g. P-CSCF) means no peer to report, not a cold one.
            Object cxPeerReady = diameterRaBridge.bound() ? diameterRaBridge.peerReady() : "n/a";
            LOG.info("=== Elisa Ready — SIP {}:{} IMS[{}] esl={}:{} node={} cxPeerReady={} ===",
                    needsSipPlane() ? udpPort : 0, needsSipPlane() ? tcpPort : 0, imsRoles.summary(),
                    needsFsPlane() ? (primary != null ? primary.host() : eslHost) : "-",
                    needsFsPlane() ? (primary != null ? primary.port() : eslPort) : 0,
                    fsPairRegistry.nodeId(),
                    cxPeerReady);
        } else {
            LOG.warn("=== Elisa started, NOT ready: waiting for Diameter {} (CER/CEA not complete) — "
                            + "/q/health/ready answers 503, /q/health stays UP ===",
                    waiting);
        }
    }

    /** A peer host that names a real peer; blank or {@code none} means "no remote peer". */
    private static boolean peerHostConfigured(String host) {
        return host != null && !host.isBlank() && !"none".equalsIgnoreCase(host.trim());
    }

    /**
     * Gate A: {@code checkpointSbbEntity} is a no-op until this pool is bound.
     * Snapshot cache is {@code REPL_ASYNC} (best-effort); Postgres dual-write remains SoT.
     */
    private void bindDistributedSbbPool() {
        if (elisaIspn == null || !elisaIspn.enabled() || elisaIspn.manager() == null) {
            LOG.info("DistributedSbbEntityPool skipped (Infinispan off)");
            return;
        }
        if (!elisaIspn.distSync()) {
            LOG.info("DistributedSbbEntityPool skipped (ISPN LOCAL — clustered sbb-entity-state needs DIST_SYNC)");
            return;
        }
        ClusterManager cm = ClusterManager.adopt(
                elisaIspn.manager(), fsPairRegistry.nodeId(), elisaIspn.distSync());
        DistributedSbbEntityPool pool = new DistributedSbbEntityPool(
                Math.max(0, sbbPoolMin), Math.max(1, sbbPoolMax), true, cm);
        container.bindDistributedSbbPool(pool);
        LOG.info("Bound DistributedSbbEntityPool node={} sbb-entity-state=REPL_ASYNC (best-effort; PG is SoT)",
                fsPairRegistry.nodeId());
    }

    /** Gm/Mw/ISC SIP plane — any CSCF, or legacy non-IMS edge. */
    private boolean needsSipPlane() {
        return !imsRoles.enabled() || imsRoles.anyCscf();
    }

    /** ESL / CallSession — S-CSCF (ISC↔FS) or legacy non-IMS edge. */
    private boolean needsFsPlane() {
        return !imsRoles.enabled() || imsRoles.scscf();
    }

    @PreDestroy
    void shutdown() {
        SbbEntityCountReporter counts = sbbCounts;
        if (counts != null) {
            counts.close();
        }
        RxCallCoordinator rx = rxCoordinator;
        if (rx != null) {
            rx.close();
        }
        if (telemetryPort instanceof MicrometerTelemetryPort mtp) {
            mtp.stop();
        }
        if (diameterEndpoint != null) {
            diameterEndpoint.deactivate();
        }
        if (freeSwitchEndpoint != null) {
            freeSwitchEndpoint.deactivate();
        }
        if (sipEndpoint != null) {
            sipEndpoint.deactivate();
        }
        if (container.getState() == MicroSleeContainer.State.STARTED) {
            container.stop();
        }
    }

    private void wireSipRa() {
        SipRaConfig config = new SipRaConfig();
        config.setHost(sipHost);
        config.setUdpPort(udpPort);
        config.setTcpPort(tcpPort);
        config.setSctpPort(0);
        config.setNettyBossThreads(1L);
        config.setNettyWorkerThreads(2L);
        config.setNettySoBacklog(1024L);
        config.setNettyTcpNoDelay(true);
        config.setNettySoKeepAlive(true);
        config.setNettySoRcvBuf(262144);
        config.setNettySoSndBuf(262144);
        config.setDnsEnabled(true);
        config.setDnsCacheTtlSecs(300);
        config.setIceEnabled(iceEnabled);
        if (iceEnabled) {
            config.setStunServer(stunServer);
            config.setStunPort(stunPort);
            config.setIceKeepAliveSecs(iceKeepAliveSecs);
        }
        config.setPreferRelayCandidate(mediaPolicy.rtpRedirect() || mediaPolicy.requireTurn());
        String turnHost = turnHost(mediaPolicy.turnUri());
        if (turnHost != null) {
            config.setTurnServer(turnHost);
            config.setTurnPort(turnPort(mediaPolicy.turnUri(), 3478));
            config.setTurnUsername(mediaPolicy.turnUsername());
            config.setTurnCredential(mediaPolicy.turnCredential());
        }
        SipServletResourceAdaptor ra = new SipServletResourceAdaptor();
        if (elisaIspn != null && elisaIspn.enabled() && elisaIspn.distSync() && elisaIspn.manager() != null) {
            System.setProperty(RaHaSupport.PROP_STICKY_FORWARD, "true");
            ClusterManager cm = ClusterManager.adopt(
                    elisaIspn.manager(), fsPairRegistry.nodeId(), true);
            ra.setClusterManager(cm);
            LOG.info("SIP RA ClusterManager adopted node={} cluster={}",
                    fsPairRegistry.nodeId(), elisaIspn.clusterName());
        }
        sipEndpoint = new SipServletRaEndpoint(ra);
        sipEndpoint.setConfig(config);
        container.registerRa(sipEndpoint, sipEndpoint);
        if (rxCoordinator != null) {
            rxCoordinator.bindSip(container.getRaCommandPort("sip-servlet-ra"));
        }
        thirdParty.bindSip(container.getRaCommandPort("sip-servlet-ra"));
        regEventService.bindSip(container.getRaCommandPort("sip-servlet-ra"));
        sbbRecovery.bindSipRa(ra);
        if (dialogCmp != null) {
            dialogCmp.setSipHaEnricher(callId -> ra.dialogRegistry().exportPortable(callId));
        }
        LOG.info("SIP RA UDP:{} TCP:{} ice={}", udpPort, tcpPort, iceEnabled);
    }

    /**
     * Wire SbbRecoveryManager: EntityRemovalBus (async) + Gap-SR-1 SessionRecoveryService
     * so MISSING_ENTITY rehydrates via CMP restore when JVM snapshots are absent.
     */
    private void wireSbbRecovery() {
        SessionRecoveryService recovery = new SessionRecoveryServiceImpl(snapshot -> {
            if (snapshot == null || snapshot.entityId() == null) {
                return false;
            }
            String callId = snapshot.convergenceKey();
            if (callId == null || callId.isBlank()) {
                Object cid = snapshot.cmpFields().get("sipCallId");
                callId = cid != null ? cid.toString() : null;
            }
            if (callId == null || callId.isBlank()) {
                String id = snapshot.entityId();
                int slash = id.lastIndexOf('/');
                callId = slash >= 0 ? id.substring(slash + 1) : id;
            }
            return sbbRecovery.respawnLocal(
                    et.elisa.recovery.RecoveryKey.sipCallId(callId),
                    et.elisa.recovery.RecoveryCause.MISSING_ENTITY);
        });
        sbbRecovery.bindSessionRecovery(recovery);
        container.getEventRouter().bindSessionRecoveryService(recovery);
        sbbRecovery.attachToContainer();
        if (clusterViewBridge != null) {
            clusterViewBridge.attach();
        }
        LOG.info("SbbRecoveryManager wired (EntityRemovalBus + SessionRecovery Gap-SR-1 + view-change)");
    }

    private void wireFreeSwitchRa() {
        FsPairRegistry.EslTarget target = fsPairRegistry.primary()
                .orElseGet(() -> new FsPairRegistry.EslTarget("fallback", eslHost, eslPort, StartupSecrets.clean(eslPassword), 0));
        FreeSwitchRaConfig cfg = fsPairRegistry.toConfig(target);
        // The RA's default event list has no CHANNEL_PARK; the core needs it to control calls.
        cfg.setSubscribeEvents(eslSubscribeEvents);
        FreeSwitchResourceAdaptor ra = new FreeSwitchResourceAdaptor();
        freeSwitchEndpoint = new FreeSwitchRaEndpoint(ra);
        freeSwitchEndpoint.setConfig(cfg);
        container.registerRa(freeSwitchEndpoint, freeSwitchEndpoint);
        freeSwitchRaBridge.bind(ra);
        freeSwitchRaBridge.setActiveFsNodeId(target.fsNodeId());
        LOG.info("FreeSWITCH RA ESL {}:{} fsNode={}", target.host(), target.port(), target.fsNodeId());
    }

    private void wireDiameterRa() {
        boolean cxWanted = cxEnabled && (imsRoles.icscf() || imsRoles.scscf() || imsRoles.hss());
        boolean rxWanted = rxCoordinator != null;
        if (!cxWanted && !rxWanted) {
            LOG.info("Diameter RA skipped (cx.enabled={} rx.enabled={} roles={})",
                    cxEnabled, rxEnabled, imsRoles.summary());
            return;
        }
        DiameterRaConfig cfg = new DiameterRaConfig();
        cfg.setHost(cxHost);
        cfg.setPort(cxPort);
        cfg.setOriginHost(cxOriginHost);
        cfg.setRealm(cxOriginRealm);
        cfg.setProductName(rxWanted ? "elisa-ims-rx" : "elisa-ims-cx");
        boolean sctp = "sctp".equalsIgnoreCase(cxTransport == null ? "tcp" : cxTransport.trim());
        cfg.setSctpEnabled(sctp);
        cfg.setTcpEnabled(!sctp);
        diameterConfigSet(cfg, "setPeerRole", String.class, cxPeerRole == null || cxPeerRole.isBlank() ? "client" : cxPeerRole.trim());
        diameterConfigSet(cfg, "setDestinationHost", String.class, cxDestHost);
        diameterConfigSet(cfg, "setDestinationRealm", String.class, cxDestRealm);
        if (cxPeerHost != null && !cxPeerHost.isBlank() && !"none".equalsIgnoreCase(cxPeerHost.trim())) {
            diameterConfigSet(cfg, "setPeerHost", String.class, cxPeerHost.trim());
            diameterConfigSet(cfg, "setPeerPort", int.class, cxPeerPort);
        }
        if (rxWanted) {
            diameterConfigSet(cfg, "setDestinationHost", String.class, rxDestHost);
            diameterConfigSet(cfg, "setDestinationRealm", String.class, rxDestRealm);
            if (rxPeerHost != null && !rxPeerHost.isBlank()
                    && !"none".equalsIgnoreCase(rxPeerHost.trim())) {
                diameterConfigSet(cfg, "setPeerHost", String.class, rxPeerHost.trim());
                diameterConfigSet(cfg, "setPeerPort", int.class, rxPeerPort);
            }
            cfg.setRequestTimeoutMs(rxRequestTimeoutMs);
        }
        DiameterResourceAdaptor ra = new DiameterResourceAdaptor();
        if (elisaIspn != null && elisaIspn.enabled() && elisaIspn.distSync() && elisaIspn.manager() != null) {
            // Cx sessions (UAR/LIR/MAR/SAR) owned per node on elisa-cluster, like the SIP RA (ADR 0002).
            ra.setClusterManager(ClusterManager.adopt(elisaIspn.manager(), fsPairRegistry.nodeId(), true));
            ra.setMicroSleeContainer(container);
        }
        diameterEndpoint = new DiameterRaEndpoint(ra);
        diameterEndpoint.setConfig(cfg);
        container.registerRa(diameterEndpoint, diameterEndpoint);
        diameterRaBridge.bind(diameterEndpoint);
        // A configured peer must complete CER/CEA before this node is called ready:
        // /q/health answered 200 while the association was still cold and the first
        // Cx/Gx request waited on it (docs/agents/p1-cold-start.md). No timer here.
        boolean peerConfigured = peerHostConfigured(rxWanted ? rxPeerHost : cxPeerHost);
        if (peerConfigured) {
            peerReadiness.require(rxWanted ? "rx" : "cx", diameterEndpoint::isPeerReady);
        }
        cxClient.bindDiameter(diameterEndpoint);
        cxServer.bindDiameter(diameterEndpoint);
        if (rxCoordinator != null) {
            rxCoordinator.bindDiameter(diameterEndpoint, diameterEndpoint::isPeerReady);
        }
        if (rfAcrEmitter != null) {
            rfAcrEmitter.bindDiameter(diameterEndpoint);
        }
        String peer = rxWanted ? rxPeerHost : cxPeerHost;
        int peerPort = rxWanted ? rxPeerPort : cxPeerPort;
        LOG.info("Diameter RA {} {}:{} originHost={} peer={}:{} destHost={} peerReady={}",
                rxWanted ? "Rx" : "Cx", cxHost, cxPort, cxOriginHost,
                peer == null || peer.isBlank() || "none".equalsIgnoreCase(peer.trim())
                        ? "-" : peer.trim(),
                peerPort, rxWanted ? rxDestHost : cxDestHost, diameterEndpoint.isPeerReady());
    }

    /** ra-diameter 1.2 SNAPSHOT gained peer/dest setters after some lab jars; skip if absent. */
    private static void diameterConfigSet(DiameterRaConfig cfg, String method, Class<?> type, Object value) {
        try {
            cfg.getClass().getMethod(method, type).invoke(cfg, value);
        } catch (ReflectiveOperationException e) {
            LOG.debug("DiameterRaConfig.{} not in this ra-diameter — {}", method, e.toString());
        }
    }

    private void wireTelemetry() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerTelemetryPort micrometer = new MicrometerTelemetryPort(registry, container);
        micrometer.start();
        telemetryPort = micrometer;
        cpsMetrics.bind(registry);
        container.getEventRouter().setDispatchObserver(new TelemetryDispatchObserver(micrometer));
        container.setRaObserver(new TelemetryRaObserver(micrometer));
    }

    private void wirePrometheusRa() {
        var prometheusRa = new PrometheusResourceAdaptor();
        prometheusRa.setPort(9090);
        container.registerRa(new PrometheusRaEndpoint(prometheusRa));
    }

    /**
     * Registers the SBB types. {@code CallSessionSbb}, {@code ScscfInviteSbb} and {@code DiameterCxSbb} are abstract
     * SBB classes with CMP fields; their {@code $Concrete} class (the role of the SLEE-generated concrete class) is
     * what the container gets, and the events are mapped to its name. Mapping to the abstract name would hand the
     * events to nothing usable: micro-jainslee's auto-deploy cannot instantiate the abstract class, and before the
     * classes were abstract again it created a bare shared instance with no RA ports and no collaborators.
     */
    private void registerSbbTypes() {
        final String trunkUri;
        try {
            trunkUri = sipTrunks != null ? sipTrunks.resolveIscOrMrfUri() : freeswitchTrunkUri;
        } catch (RuntimeException ex) {
            LOG.debug("trunk resolve fell back to props: {}", ex.toString());
            // fall through with props below
            registerSbbTypesWithTrunk(freeswitchTrunkUri);
            return;
        }
        registerSbbTypesWithTrunk(trunkUri);
    }

    private void registerSbbTypesWithTrunk(String trunk) {
        String domain = trunkDomain;
        SipCpsMetrics metrics = cpsMetrics;
        SipIngressAclService acl = sipAcl;
        MediaIceTurnPolicy media = mediaPolicy;
        DialogCheckpointStore cps = dialogCheckpoints;
        String nodeId = fsPairRegistry.nodeId();
        boolean preferRelay = media.requireTurn();

        if (needsSipPlane() && !imsRoles.anyCscf()) {
            container.registerSbbType(ProxySbb.class,
                    () -> new ProxySbb(trunk, domain, metrics, acl, media, cps, nodeId,
                            freeSwitchRaBridge.activeFsNodeId() != null
                                    ? freeSwitchRaBridge.activeFsNodeId() : "fallback"));
            container.registerSbbType(RegistrationSbb.class, () -> new RegistrationSbb(acl));
        }
        if (needsSipPlane()) {
            container.registerSbbType(IceNegotiationSbb.class, () -> new IceNegotiationSbb(preferRelay));
        }
        if (needsFsPlane()) {
            container.registerSbbType(FreeSwitchMonitorSbb.class, FreeSwitchMonitorSbb::new);
            container.registerSbbType(CallSessionSbb.$Concrete.class,
                    () -> new CallSessionSbb.$Concrete(callSessionService, fsCallControl,
                            freeSwitchRaBridge.activeFsNodeId() != null
                                    ? freeSwitchRaBridge.activeFsNodeId() : "fallback"));
        }

        if (imsRoles.scscf()) {
            container.registerSbbType(ScscfRegisterSbb.class,
                    () -> new ScscfRegisterSbb(imsRoles, cxClient, hssLite, bindingStore, thirdParty,
                            elisaProfiles, cxUserData)
                            .withMinExpires(regMinExpires)
                            .withAwaitAuthSeconds(regAwaitAuthSeconds)
                            .withRegEvent(regEventService));
            DialogCmpPersistence cmp = dialogCmp;
            container.registerSbbType(ScscfInviteSbb.$Concrete.class,
                    () -> new ScscfInviteSbb.$Concrete(imsRoles, iscAsRouter, bindingStore, cmp, metrics, hssLite,
                            onlineCharging, mmtelService, cdrIngest,
                            nodeId,
                            freeSwitchRaBridge.activeFsNodeId() != null
                                    ? freeSwitchRaBridge.activeFsNodeId() : "fallback")
                            .withUserDataStore(cxUserData)
                            .withAsDialogs(asDialogRegistry)
                            .withTenantGate(tenantId -> elisaProfiles.getTenant(tenantId)
                                    .map(et.elisa.profile.MvnoTenantProfile::isEnabled).orElse(true)));
        }
        if (imsRoles.pcscf()) {
            container.registerSbbType(PcscfProxySbb.class,
                    () -> new PcscfProxySbb(imsRoles, cpsMetrics, bindingStore, rxCoordinator, gmSecurityService)
                            .withInboundText(inboundSipText()));
        }
        if (imsRoles.icscf()) {
            container.registerSbbType(IcscfRoutingSbb.class,
                    () -> new IcscfRoutingSbb(imsRoles, cxClient)
                            .withTrustedPeers(trustedPeers)
                            .withInboundText(inboundSipText()));
        }
        if (cxEnabled && (imsRoles.hss() || imsRoles.icscf() || imsRoles.scscf())) {
            container.registerSbbType(DiameterCxSbb.$Concrete.class, () -> new DiameterCxSbb.$Concrete(cxServer, cxClient));
        }
        LOG.info("SBB types registered IMS={}", imsRoles.summary());
    }

    /**
     * Text of a received SIP request for the proxy path: RFC 3261 §16.6 item 1 forwards the
     * received request, and the RA keeps it per call in its {@code DialogRegistry}
     * ({@code Dialog.lastRequest()} / {@code requestToAnswer(method)}). Returns {@code null}
     * when the RA no longer holds a request of that method; the SBB then answers with a
     * visible error, never with an invented request.
     */
    private InboundSipText inboundSipText() {
        return (callId, method) -> {
            SipServletRaEndpoint endpoint = sipEndpoint;
            if (endpoint == null || callId == null || method == null) {
                return null;
            }
            var dialog = endpoint.delegate().dialogRegistry().find(callId);
            if (dialog == null) {
                return null;
            }
            var inbound = dialog.requestToAnswer(method);
            var request = inbound != null ? inbound.request() : dialog.lastRequest();
            if (request == null || !method.equalsIgnoreCase(request.getMethod())) {
                return null;
            }
            return request.toString();
        };
    }

    private void mapEventToSbb() {
        if (imsRoles.scscf()) {
            container.mapEventToSbb(SipRegisterEvent.class, "ScscfRegisterSbb");
            container.mapEventToSbb(SipSubscribeEvent.class, "ScscfRegisterSbb");
            container.mapEventToSbb(SipInviteEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipAckEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipByeEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipResponseEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipCancelEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipPrackEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipUpdateEvent.class, ScscfInviteSbb.$Concrete.class.getName());
            container.mapEventToSbb(SipInfoEvent.class, ScscfInviteSbb.$Concrete.class.getName());
        } else if (imsRoles.pcscf()) {
            container.mapEventToSbb(SipRegisterEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipInviteEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipAckEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipByeEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipResponseEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipCancelEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipPrackEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipUpdateEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(SipInfoEvent.class, "PcscfProxySbb");
        } else if (imsRoles.icscf()) {
            container.mapEventToSbb(SipRegisterEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipInviteEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipAckEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipByeEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipResponseEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipCancelEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipPrackEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipUpdateEvent.class, "IcscfRoutingSbb");
            container.mapEventToSbb(SipInfoEvent.class, "IcscfRoutingSbb");
        } else if (needsSipPlane()) {
            container.mapEventToSbb(SipInviteEvent.class, "ProxySbb");
            container.mapEventToSbb(SipResponseEvent.class, "ProxySbb");
            container.mapEventToSbb(SipRegisterEvent.class, "RegistrationSbb");
        }
        if (needsSipPlane()) {
            container.mapEventToSbb(IceCandidateEvent.class, "IceNegotiationSbb");
            container.mapEventToSbb(IceCompletedEvent.class, "IceNegotiationSbb");
            container.mapEventToSbb(IceFailedEvent.class, "IceNegotiationSbb");
        }
        if (needsFsPlane()) {
            container.mapEventToSbb(FsHeartbeatEvent.class, CallSessionSbb.$Concrete.class.getName());
            container.mapEventToSbb(FsChannelEvent.class, CallSessionSbb.$Concrete.class.getName());
            container.mapEventToSbb(FsApiResponseEvent.class, CallSessionSbb.$Concrete.class.getName());
        }
        if (cxEnabled && (imsRoles.hss() || imsRoles.icscf() || imsRoles.scscf())) {
            container.mapEventToSbb(DiameterRequestEvent.class, DiameterCxSbb.$Concrete.class.getName());
            container.mapEventToSbb(DiameterAnswerEvent.class, DiameterCxSbb.$Concrete.class.getName());
        }
        if (rxCoordinator != null) {
            container.mapEventToSbb(DiameterRequestEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(DiameterAnswerEvent.class, "PcscfProxySbb");
            container.mapEventToSbb(com.microjainslee.ra.diameter.events.DiameterTimeoutEvent.class,
                    "PcscfProxySbb");
        }
    }

    private void bindInitialEventSelector() {
        iesDispatcher = container.createIesDispatcher();
    }

    /**
     * The soak's SBB entity samples: one {@code SBB_ENTITIES} log line per period. The admin
     * routes are another work package's files, so the counts are logged from here instead.
     */
    private void startSbbCounts() {
        SbbEntityCountReporter counts = new SbbEntityCountReporter(
                container, iesDispatcher, fsPairRegistry.nodeId(), sbbCountsIntervalSeconds);
        counts.start();
        sbbCounts = counts;
    }

    private static String turnHost(String turnUri) {
        if (turnUri == null || turnUri.isBlank()) {
            return null;
        }
        String s = turnUri.trim();
        if (s.regionMatches(true, 0, "turn:", 0, 5)) {
            s = s.substring(5);
        } else if (s.regionMatches(true, 0, "turns:", 0, 6)) {
            s = s.substring(6);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int colon = s.lastIndexOf(':');
        if (colon > 0 && s.indexOf(']') < 0) {
            s = s.substring(0, colon);
        }
        return s.isBlank() ? null : s;
    }

    private static int turnPort(String turnUri, int defaultPort) {
        if (turnUri == null) {
            return defaultPort;
        }
        String s = turnUri.trim();
        if (s.regionMatches(true, 0, "turn:", 0, 5)) {
            s = s.substring(5);
        } else if (s.regionMatches(true, 0, "turns:", 0, 6)) {
            s = s.substring(6);
        }
        int colon = s.lastIndexOf(':');
        if (colon > 0 && colon < s.length() - 1 && s.indexOf(']') < 0) {
            try {
                return Integer.parseInt(s.substring(colon + 1).replaceAll("[^0-9].*", ""));
            } catch (NumberFormatException ignored) {
                return defaultPort;
            }
        }
        return defaultPort;
    }
}
