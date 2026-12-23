package et.epc.host;

import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.diameter.DiameterRaConfig;
import com.microjainslee.cluster.ClusterManager;
import com.microjainslee.cluster.DistributedSbbEntityPool;
import com.microjainslee.ra.diameter.DiameterRaEndpoint;
import com.microjainslee.ra.diameter.DiameterResourceAdaptor;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.epc.api.PlmnId;
import et.epc.api.cluster.DualWriteSessionStore;
import et.epc.api.cluster.DurableSink;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.HeapSessionStore;
import et.epc.api.cluster.JdbcDurableSink;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.api.cluster.SessionStore;
import et.epc.api.link.PeerLink;
import com.microjainslee.ra.gtpv2c.Gtpv2RaEndpoint;
import com.microjainslee.ra.gtpv2c.event.GtpEchoEvent;
import com.microjainslee.ra.gtpv2c.event.GtpProcedureTimeoutEvent;
import com.microjainslee.ra.gtpv2c.event.Gtpv2MessageEvent;
import et.epc.host.sbb.DiameterGatewaySbb;
import et.epc.host.sbb.GtpGatewaySbb;
import et.epc.hss.CxService;
import et.epc.hss.HeapHssRepository;
import et.epc.hss.HeapSecretStore;
import et.epc.hss.HssRepository;
import et.epc.hss.HssService;
import et.epc.hss.JdbcHssRepository;
import et.epc.hss.JdbcSecretStore;
import et.epc.hss.MmeAllowlist;
import et.epc.hss.SecretStore;
import et.epc.pcef.JdbcCdrStore;
import et.epc.pcef.PcefService;
import com.microjainslee.ra.pfcp.PfcpRaEndpoint;
import com.microjainslee.ra.pfcp.event.PfcpAssociationEvent;
import com.microjainslee.ra.pfcp.event.PfcpHeartbeatEvent;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.pcrf.HeapPccCache;
import et.epc.pcrf.JdbcPolicyRepository;
import et.epc.pcrf.PccCache;
import et.epc.pcrf.PccRule;
import et.epc.pcrf.PcrfService;
import et.epc.pcrf.sbbs.PcrfSbb;
import et.epc.pcef.sbbs.PcefSbb;
import et.epc.pgwc.GxWireConfig;
import et.epc.pgwc.Ipam;
import et.epc.pgwc.PgwControl;
import et.epc.pgwc.WirePcrfClient;
import et.epc.profile.EpcProfiles;
import et.epc.sgwc.SgwControl;
import et.epc.up.linux.HeapUrrDatastore;
import et.epc.up.linux.LinuxUrrRegistry;
import et.epc.up.linux.PfcpReportSink;
import et.epc.up.linux.ReportSink;
import et.epc.up.linux.UpdClient;
import et.epc.up.linux.UpdStatsSampler;
import et.epc.up.linux.UpfN4Service;
import et.epc.up.linux.UpfSessionTable;
import et.epc.up.linux.UrrCounterSampler;
import et.epc.up.linux.UrrDatastore;
import et.epc.up.linux.UrrPoller;
import et.epc.up.linux.app.UpfApp;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.infinispan.Cache;

/**
 * Wires RAs by role flag. Connection stays on the RA; procedures on SBBs.
 * <ul>
 *   <li>Diameter S6a/Cx/Gx/Gy → vendor {@code diameter-ra} only</li>
 *   <li>SIP Gm/Mw/ISC → Elisa {@code sip-servlet-ra} only — never registered here</li>
 *   <li>GTP-C / PFCP → internal {@code gtpv2c-ra} / {@code pfcp-ra}</li>
 * </ul>
 */
public final class EpcBootstrap {

    public static final String SIP_SERVLET_RA = "sip-servlet-ra";
    public static final String DIAMETER_RA = "diameter-ra";

    private static final Logger LOG = LogManager.getLogger(EpcBootstrap.class);

    private final EpcRoles roles;
    private final EpcClusterConfig cluster;
    private final ReadinessGate readiness = new ReadinessGate();
    private final List<String> wired = new ArrayList<>();
    private Gtpv2RaEndpoint gtp;
    private PfcpRaEndpoint pfcp;
    private S6aPeerWatch s6a;
    private DiameterPeerPort diameter;
    private SessionStore sessions;
    private HssRepository hssRepo;
    private HssService hssService;
    private CxService cxService;
    private SgwControl sgw;
    private PgwControl pgw;
    private DataSource dataSource;
    private EpcInfinispanManager ispn;
    /** HSS/AuC secret KEK (32 hex chars) from EPC_KEK_HEX; no default (JdbcSecretStore refuses). */
    private String kekHex;
    private DiameterSeam diameterSeam = DiameterSeam.DEFAULT;
    private String scscfUri = CxService.DEFAULT_SCSCF;
    private ExecutorService durableExecutor;
    private PccCache pcc;
    private PcefService pcefService;
    private PcrfService pcrfService;
    private JdbcPolicyRepository policyRepo;
    private PcrfSbb pcrfSbb;
    /** Gx wire client (Phase C) — null unless EPC_PCRF_WIRE_MODE=wire. */
    private volatile WirePcrfClient gxWireClient;
    private volatile ClusterManager clusterManager;
    private volatile et.epc.host.sbb.PgwS5cProcedure pgwProcedure;
    /** MME peer-trust drawbridge (Open5GS #4337); disabled keeps pre-change behaviour. */
    private MmeAllowlist mmeAllowlist = MmeAllowlist.disabled();
    private MicroSleeContainer slee;
    private boolean s5cWire;
    private String s5cPgwcPeerHost = "127.0.0.1";
    private int s5cPgwcPeerPort = 2123;
    /** SGW-U / PGW-U addresses advertised in user-plane F-TEIDs; null = control address (combined only). */
    private InetAddress sgwuUserAddress;
    private InetAddress pgwuUserAddress;
    private long urrVolumeThresholdBytes = PgwControl.DEFAULT_URR_VOLUME_THRESHOLD_BYTES;
    private int urrTimeThresholdSeconds = PgwControl.DEFAULT_URR_TIME_THRESHOLD_SECONDS;
    private long pfcpTimeoutMs = PgwControl.DEFAULT_PFCP_TIMEOUT_MS;

    // UP role (epc-up-linux) wiring: epc-upd daemon link + URR charging loop. Defaults mirror
    // the product config (epc.up.*): URR poll on.
    private String upUrrMode = "off";
    private long upUrrPollMs = 60_000L;
    private long upUrrBaselinePersistMs = 300_000L;
    private String updSock = UpdClient.DEFAULT_SOCKET.toString();
    private InetAddress planeLocal;
    private InetSocketAddress upPeer = new InetSocketAddress("127.0.0.1", 8805);
    private UpfN4Service upN4;
    private UrrPoller urrPoller;

    public EpcBootstrap(EpcRoles roles, EpcClusterConfig cluster) {
        this.roles = roles;
        this.cluster = cluster;
    }

    /** Split S5-C wire seam: when true, SGW-C sends CREATE_SESSION_REQUEST to the PGW-C peer. */
    public EpcBootstrap withS5c(boolean wire, String pgwcPeerHost, int pgwcPeerPort) {
        this.s5cWire = wire;
        if (pgwcPeerHost != null && !pgwcPeerHost.isBlank()) {
            this.s5cPgwcPeerHost = pgwcPeerHost.trim();
        }
        if (pgwcPeerPort > 0 && pgwcPeerPort <= 65_535) {
            this.s5cPgwcPeerPort = pgwcPeerPort;
        }
        return this;
    }

    /**
     * UP role knobs (epc.up.*): URR mode {@code poll|off}, poll cadence and baseline persist
     * cadence.
     */
    public EpcBootstrap withUp(String urrMode, long pollMs, long persistMs) {
        if (urrMode != null && !urrMode.isBlank()) {
            this.upUrrMode = urrMode.trim();
        }
        if (pollMs > 0) {
            this.upUrrPollMs = pollMs;
        }
        if (persistMs >= 0) {
            this.upUrrBaselinePersistMs = persistMs;
        }
        return this;
    }

    /** epc.upd.sock: Unix socket of the epc-upd user-plane daemon. */
    public EpcBootstrap withUpdSock(String socket) {
        if (socket != null && !socket.isBlank()) {
            this.updSock = socket.trim();
        }
        return this;
    }

    /**
     * Control/user-plane addressing: {@code local} goes into every F-TEID this node allocates,
     * {@code up} is the PFCP peer (SGW-U for an SGW-C, PGW-U for a PGW-C).
     */
    public EpcBootstrap withPlane(InetAddress local, InetSocketAddress up) {
        if (local != null) {
            this.planeLocal = local;
        }
        if (up != null) {
            this.upPeer = up;
        }
        return this;
    }

    /**
     * User-plane addresses advertised in F-TEIDs (S1-U/S5-U SGW, S5-U PGW):
     * the SGW-U / PGW-U addresses, distinct from the control-plane address in
     * split deployments. Either may be null on a combined (non-split) node,
     * where the control address is used; a split SGW-C / PGW-C without its
     * value fails {@link #buildPlane()} fast instead of advertising itself.
     */
    public EpcBootstrap withUserAddresses(InetAddress sgwuUser, InetAddress pgwuUser) {
        this.sgwuUserAddress = sgwuUser;
        this.pgwuUserAddress = pgwuUser;
        return this;
    }

    /** PGW-U URR thresholds (TS 29.244 §5.2.4): volume threshold and periodic interval. */
    public EpcBootstrap withUrr(long volumeThresholdBytes, int timeThresholdSeconds) {
        if (volumeThresholdBytes >= 0) {
            this.urrVolumeThresholdBytes = volumeThresholdBytes;
        }
        if (timeThresholdSeconds >= 0) {
            this.urrTimeThresholdSeconds = timeThresholdSeconds;
        }
        return this;
    }

    /** PFCP response timer for the Sxa/Sxb establishment and modification phases. */
    public EpcBootstrap withPfcpTimeout(long timeoutMs) {
        if (timeoutMs > 0) {
            this.pfcpTimeoutMs = timeoutMs;
        }
        return this;
    }

    private static InetAddress loopback() {
        return InetAddress.getLoopbackAddress();
    }

    public EpcBootstrap withDataSource(DataSource ds) {
        this.dataSource = ds;
        return this;
    }

    /** Infinispan control-plane manager (nullable): disabled in the heap path. */
    public EpcBootstrap withInfinispan(EpcInfinispanManager manager) {
        this.ispn = manager;
        return this;
    }

    /** HSS/AuC secret KEK (32-hex-char); only used when a datasource is wired. */
    /** S-CSCF a UAR hands out when the subscriber has none assigned yet (epc.hss.scscf-uri). */
    public EpcBootstrap withScscfUri(String uri) {
        if (uri != null && !uri.isBlank()) {
            this.scscfUri = uri.trim();
        }
        return this;
    }

    public EpcBootstrap withSecretKek(String kek) {
        if (kek != null && !kek.isBlank()) {
            this.kekHex = kek;
        }
        return this;
    }

    /** MME peer-trust drawbridge (Open5GS #4337). Null keeps the disabled default. */
    public EpcBootstrap withMmeAllowlist(MmeAllowlist allowlist) {
        if (allowlist != null) {
            this.mmeAllowlist = allowlist;
        }
        return this;
    }

    /** Outbound Diameter peer seam (S6a→MME / Cx→Elisa / Gx/Gy). Null keeps the default. */
    public EpcBootstrap withDiameter(DiameterSeam seam) {
        if (seam != null) {
            this.diameterSeam = seam;
        }
        return this;
    }

    /** True when the production Postgres datastore is wired (not heap). */
    public boolean datastoreEnabled() {
        return dataSource != null;
    }

    /** Product HSS JDBC is PostgreSQL on {@code postgres-epc}/{@code epc} only. */
    public EpcBootstrap withJdbcUrl(String jdbcUrl) {
        EpcJdbc.requirePostgres(jdbcUrl);
        return this;
    }

    /**
     * Test / RA-only path: activate endpoints on the given bootstrap and do
     * <em>not</em> attach SBBs. Prefer {@link #attachTo(MicroSleeContainer)}
     * for the host.
     */
    public void start(RaBootstrapPort sleePort) {
        buildPlane();
        if (gtp != null) {
            gtp.activate(sleePort);
        }
        if (pfcp != null) {
            pfcp.activate(sleePort);
        }
        denySip();
        startUpPoller("ra-only");
        LOG.info("epc-host node={} mode={} wired={} (RA-only bootstrap)",
                cluster.nodeId(), cluster.mode(), wired);
    }

    /**
     * micro-jainslee clustering on {@code epc-cluster} (DIST_SYNC only), the same shape as
     * Elisa's {@code elisa-cluster}: one {@link ClusterManager} adopted from the EPC Infinispan
     * manager; {@link DistributedSbbEntityPool} for SBB entity state; session ownership in each
     * RA ({@code ra-gtpv2c-owner} by TEID, {@code ra-pfcp-owner} by SEID, {@code ra-diameter-owner}
     * by Session-Id) so a node that takes over a service address claims the departed node's
     * sessions. Session state itself (SessionCheckpoint) is in {@code epc-sessions} + Postgres.
     */
    private void joinCluster(MicroSleeContainer container) {
        if (ispn == null || !ispn.enabled() || !ispn.distSync() || ispn.manager() == null) {
            LOG.info("epc-host clustering off (epc.cluster.mode={})",
                    ispn == null ? "n/a" : ispn.modeLabel());
            return;
        }
        clusterManager = ClusterManager.adopt(ispn.manager(), ispn.nodeId(), true);
        container.bindDistributedSbbPool(new DistributedSbbEntityPool(16, 40_960, true, clusterManager));
        if (gtp != null) {
            gtp.setClusterManager(clusterManager);
            gtp.setMicroSleeContainer(container);
        }
        if (pfcp != null) {
            pfcp.setClusterManager(clusterManager);
            pfcp.setMicroSleeContainer(container);
        }
        wired.add("cluster");
        LOG.info("epc-host joined {} node={} (DistributedSbbEntityPool + RA ownership gtpv2c/pfcp/diameter)",
                ispn.clusterName(), ispn.nodeId());
    }

    /** Start the URR poller and the epc-upd service once (UP role); safe on both boot paths. */
    private void startUpPoller(String path) {
        if (urrPoller != null && !urrPoller.running()) {
            urrPoller.start();
            LOG.info("epc-host URR poller started mode={} interval={}ms path={}",
                    upUrrMode, upUrrPollMs, path);
        }
        UpfN4Service service = upN4;
        if (service != null && !service.started()) {
            service.start();
            LOG.info("epc-host UP/epc-upd service started sock={} path={}", updSock, path);
        }
    }

    /**
     * Host path: RAs register on the container (sockets + codec), SBBs own
     * procedures, Profiles hold provisioned rows, CMP holds in-flight TEID/SEID.
     */
    public void attachTo(MicroSleeContainer container) {
        this.slee = container;
        if (container.getState() != MicroSleeContainer.State.STARTED) {
            container.start();
        }
        buildPlane();
        joinCluster(container);
        ProfileFacility pf = container.getProfileFacility();
        EpcProfiles.provision(pf);
        try {
            EpcProfiles.upsertApn(pf, "internet", "IPV4V6", "10.64.0.0/16");
            EpcProfiles.upsertApn(pf, "ims", "IPV4V6", "10.65.0.0/16");
        } catch (RuntimeException e) {
            LOG.warn("APN Profile seed skipped: {}", e.toString());
        }
        if (roles.wireDiameter()) {
            PcrfSbb.$Concrete pcrfDelegate = null;
            if (roles.wirePcrf()) {
                PcrfService service = (pcrfService != null)
                        ? pcrfService
                        : PcrfService.withHeapPolicy();
                pcrfDelegate = new PcrfSbb.$Concrete(service);
                this.pcrfSbb = pcrfDelegate;
            }
            PcefSbb.$Concrete pcefDelegate = null;
            if (roles.wirePcef() || roles.wirePcefStandalone()) {
                pcefDelegate = new PcefSbb.$Concrete(pcefService);
            }
            // Gx RAR belongs to the PCEF on a PGW/PCEF role; Gx CCR and every Rx
            // request belong to the PCRF role (TS 29.212 §5.6.4, TS 29.214 §5.6).
            PcrfSbb pcrfRoute = pcrfDelegate;
            PcefSbb pcefRoute = pcefDelegate;
            et.epc.hss.PcrfPort diameterRoute = (pcrfRoute == null && pcefRoute == null)
                    ? null : req -> routeDiameterRequest(pcrfRoute, pcefRoute, req);
            container.registerSbbType(DiameterGatewaySbb.class,
                    () -> new DiameterGatewaySbb.$Concrete(hssService, cxService, diameterRoute)
                            .withAnswerSink(this::routeDiameterAnswer)
                            .withTimeoutSink(this::routeDiameterTimeout));
            container.mapEventToSbb(DiameterRequestEvent.class, "DiameterGatewaySbb");
            // Gx CCA completions / Tx timeouts of outbound CCRs (two-phase PGW-C procedure).
            container.mapEventToSbb(DiameterAnswerEvent.class, "DiameterGatewaySbb");
            container.mapEventToSbb(com.microjainslee.ra.diameter.events.DiameterTimeoutEvent.class,
                    "DiameterGatewaySbb");
        }
        if (roles.wireGtpS11() || roles.wireGtpS5()) {
            if (pgw != null && gtp != null) {
                pgwProcedure = new et.epc.host.sbb.PgwS5cProcedure(pgw, () -> gxWireClient, gtp);
            }
            container.registerSbbType(GtpGatewaySbb.class,
                    () -> new GtpGatewaySbb.$Concrete(sgw, pgw, pf).withPgwProcedure(pgwProcedure)
                            .withOutcomePort(gtp));
            container.mapEventToSbb(Gtpv2MessageEvent.class, "GtpGatewaySbb");
            container.mapEventToSbb(GtpEchoEvent.class, "GtpGatewaySbb");
            container.mapEventToSbb(GtpProcedureTimeoutEvent.class, "GtpGatewaySbb");
            container.mapEventToSbb(PfcpMessageEvent.class, "GtpGatewaySbb");
            container.mapEventToSbb(PfcpAssociationEvent.class, "GtpGatewaySbb");
            container.mapEventToSbb(PfcpHeartbeatEvent.class, "GtpGatewaySbb");
        }
        if (gtp != null) {
            container.registerRa(gtp, gtp);
        }
        if (pfcp != null) {
            container.registerRa(pfcp, pfcp);
        }
        if (roles.wireUp() && upN4 != null) {
            // NB: on a combined CP+UP node this maps PfcpMessageEvent to UpfPfcpSbb,
            // overriding the GtpGatewaySbb mapping — roles stay split in deploy.
            upN4.attachPfcp(container.getRaCommandPort("pfcp-ra"));
            new UpfApp().install(container, upN4);
            wired.add("up-app");
        }
        if (roles.wireDiameter()) {
            wireDiameterRaOn(container);
        }
        denySip();
        startUpPoller("slee");
        LOG.info("epc-host node={} mode={} wired={} slee=true",
                cluster.nodeId(), cluster.mode(), wired);
    }

    public void bindTransport(InetSocketAddress gtpBind, InetSocketAddress pfcpBind) {
        if (gtp != null && gtpBind != null) {
            gtp.bindUdp(gtpBind);
        }
        if (pfcp != null && pfcpBind != null) {
            pfcp.bindUdp(pfcpBind);
        }
        probePeers();
    }

    /**
     * Fire the boot-time peer probes once the Sockets are bound. PFCP association
     * and (wire mode) GTP Echo give the status board honest peer evidence instead
     * of a bare LISTEN.
     */
    public void probePeers() {
        if (sgw != null) {
            sgw.probePeers();
        }
        if (pgw != null) {
            pgw.probePeers();
        }
    }

    private void buildPlane() {
        boolean db = dataSource != null;
        boolean ispnOn = ispn != null && ispn.enabled();
        Cache<String, CachingHssRepository.CachedSubscriber> subscribers =
                ispnOn ? ispn.<String, CachingHssRepository.CachedSubscriber>cache(
                        EpcInfinispanManager.CACHE_SUBSCRIBERS) : null;
        Cache<String, SessionCheckpoint> sessionsCache =
                ispnOn ? ispn.cache(EpcInfinispanManager.CACHE_SESSIONS) : null;
        Cache<String, List<PccRule>> pccCache =
                ispnOn ? ispn.cache(EpcInfinispanManager.CACHE_PCC) : null;

        if (db) {
            durableExecutor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "epc-durable-sink");
                t.setDaemon(true);
                return t;
            });
            SessionStore hot = sessionsCache != null
                    ? new IspnSessionStore(sessionsCache, ispn.cache(EpcInfinispanManager.CACHE_SESSION_INDEX))
                    : new HeapSessionStore();
            DurableSink sink = new JdbcDurableSink(dataSource);
            sessions = new DualWriteSessionStore(hot, sink, durableExecutor);
            wired.add("sessions-durable");
            policyRepo = new JdbcPolicyRepository(dataSource);
            pcc = pccCache != null
                    ? new IspnPccCache(pccCache, policyRepo)
                    : new HeapPccCache(policyRepo);
            wired.add("pcc-postgres");
        } else {
            // No Postgres: the shared cache alone still lets another node answer (DIST_SYNC).
            sessions = sessionsCache != null
                    ? new IspnSessionStore(sessionsCache, ispn.cache(EpcInfinispanManager.CACHE_SESSION_INDEX))
                    : new HeapSessionStore();
        }
        // The durable repo is what writes epc_ipcan_session (persistDecision) and lists the
        // RAR targets; without it every policy push silently found zero sessions.
        pcrfService = pcc != null
                ? new PcrfService(pcc, policyRepo)
                : PcrfService.withHeapPolicy();
        wired.add("pcrf");

        if (db) {
            HssRepository durable = new JdbcHssRepository(dataSource);
            hssRepo = subscribers != null
                    ? new CachingHssRepository(durable, subscribers)
                    : durable;
            if (hssRepo instanceof CachingHssRepository caching) {
                caching.warm();
                wired.add("hss-cache-warm");
            }
            wired.add("hss-postgres");
        } else if (roles.wireS6a()) {
            hssRepo = new HeapHssRepository();
            wired.add("hss-heap");
        }
        if (hssRepo != null) {
            SecretStore secrets = db
                    ? new JdbcSecretStore(dataSource, kekHex)
                    : new HeapSecretStore();
            hssService = new HssService(hssRepo, secrets, new PlmnId("001", "01"),
                    mmeAllowlist, "mme.epc.lab");
            // Cx MAR needs the AuC secrets (Ki/OPc/AMF) — without them every MAA was
            // DIAMETER_AUTHORIZATION_REJECTED.
            cxService = new CxService(hssRepo, secrets, CxService.servingOr(scscfUri));
            wired.add(db ? "secrets-postgres" : "secrets-heap");
        }
        // Advertised in every F-TEID we hand out and the PFCP peer (SGW-U on Sxa,
        // PGW-U on Sxb). Control-plane F-TEIDs (S11, S5-C) carry `local`;
        // user-plane F-TEIDs (S1-U, S5-U) carry the UP's own address — in split
        // roles that value is mandatory (epc.sgwu/pgwu.user-address), otherwise
        // the eNB / PGW-U would send GTP-U to a node that has no user plane.
        InetAddress local = planeLocal != null ? planeLocal : loopback();
        InetSocketAddress up = upPeer;
        if (roles.sgwc() && !roles.pgwc() && sgwuUserAddress == null) {
            throw new IllegalStateException(
                    "epc.sgwu.user-address (EPC_SGWU_USER_ADDRESS) is required when SGW-C runs split"
                    + " from PGW-C: S1-U/S5-U F-TEIDs would advertise the control-plane address "
                    + local.getHostAddress() + " instead of the SGW-U");
        }
        if (roles.pgwc() && !roles.sgwc() && pgwuUserAddress == null) {
            throw new IllegalStateException(
                    "epc.pgwu.user-address (EPC_PGWU_USER_ADDRESS) is required when PGW-C runs split"
                    + " from SGW-C: the S5-U PGW F-TEID would advertise the control-plane address "
                    + local.getHostAddress() + " instead of the PGW-U");
        }
        InetAddress sgwUserAddr = sgwuUserAddress != null ? sgwuUserAddress : local;
        InetAddress pgwUserAddr = pgwuUserAddress != null ? pgwuUserAddress : local;
        if (roles.wireDiameter()) {
            s6a = new S6aPeerWatch();
            s6a.bound();
            if (!wired.contains(DIAMETER_RA)) {
                wired.add(DIAMETER_RA);
            }
        }
        if (roles.wireGtpS11() || roles.wireGtpS5()) {
            gtp = new Gtpv2RaEndpoint();
            // TS 23.007 §18: the restart counter belongs to the GTP-C service address, shared by
            // every node behind it; a new value makes the peer delete all PDN connections.
            gtp.setRecovery((byte) Integer.getInteger("epc.gtp.recovery",
                    parseIntOr(System.getenv("EPC_GTP_RECOVERY"), 1)).intValue());
            wired.add(Gtpv2RaEndpoint.RA_NAME);
        }
        if (roles.wirePfcpSxa() || roles.wirePfcpSxb() || roles.wireUp()) {
            pfcp = new PfcpRaEndpoint();
            // Node ID = the plane address: it is also the F-SEID address the peer answers to.
            pfcp.setNodeId(com.microjainslee.ra.pfcp.PfcpNodeId.of(local));
            if (roles.wireUp()) {
                // TS 29.244 §8.2.25 Table 8.2.25-1 :14166-14167: octet 6, bit 1 is EMPU.
                pfcp.setUpFunctionFeatures(upFunctionFeatures());
            }
            wired.add(PfcpRaEndpoint.RA_NAME);
        }
        if (roles.wirePcef() || roles.wirePcefStandalone() || roles.wireGtpS11()) {
            pcefService = db ? new PcefService(new JdbcCdrStore(dataSource)) : new PcefService();
        }
        if (roles.wirePcef() || roles.wirePcefStandalone()) {
            if (roles.wirePcef()) {
                // gtp lets a PGW-C role initiate S5-C Create/Delete Bearer (TS 29.274 §7.2.3 /
                // §7.2.9.2); null in a standalone PCEF that has no GTP-C plane.
                pgw = new PgwControl(cluster, new Ipam(), pcefService, sessions, pfcp, local, up,
                        pgwUserAddr, urrVolumeThresholdBytes, urrTimeThresholdSeconds, pfcpTimeoutMs, gtp);
            }
            wired.add("pcef");
        }
        if (roles.wireGtpS11()) {
            if (pgw == null) {
                pgw = new PgwControl(cluster, new Ipam(), pcefService, sessions, pfcp, local, up,
                        pgwUserAddr, urrVolumeThresholdBytes, urrTimeThresholdSeconds, pfcpTimeoutMs, gtp);
            }
            sgw = new SgwControl(cluster, sessions, pgw, pfcp, local, sgwUserAddr, up,
                    gtp, s5cWire, new InetSocketAddress(s5cPgwcPeerHost, s5cPgwcPeerPort), pfcpTimeoutMs);
            sgw.setEndMarkerSupport(() -> {
                com.microjainslee.ra.pfcp.PfcpFunctionFeatures features = pfcp.peerFeatures(up);
                return features != null && features.endMarkerSupported();
            });
        }
        if (roles.wireUp()) {
            // UP role hosted here: epc-upd daemon link + URR charging loop. GTP-U stays
            // non-JVM (the daemon); the poller samples its STATS counters off the hot path.
            UrrDatastore urrStore = db ? new JdbcUrrDatastore(dataSource) : new HeapUrrDatastore();
            LinuxUrrRegistry registry = new LinuxUrrRegistry(urrStore, upUrrBaselinePersistMs);
            UpdClient upd = new UpdClient(Path.of(updSock));
            upN4 = new UpfN4Service(upd, new UpfSessionTable(), registry);
            if ("poll".equalsIgnoreCase(upUrrMode)) {
                ReportSink sink = new PfcpReportSink(pfcp, upN4.sessions());
                UrrCounterSampler sampler = new UpdStatsSampler(upd);
                urrPoller = new UrrPoller(registry, sampler, upUrrPollMs, sink);
            }
            wired.add(db ? "up-urr-postgres" : "up-urr-heap");
            if (!wired.contains("up")) {
                wired.add("up");
            }
        }
    }

    private void denySip() {
        if (wired.contains(SIP_SERVLET_RA)) {
            throw new IllegalStateException("epc-host must not wire " + SIP_SERVLET_RA);
        }
    }

    /** UP Function Features bytes: octet 5 reserved here, octet 6 bit 1 = EMPU. */
    static byte[] upFunctionFeatures() {
        return new byte[] {0x00, 0x01};
    }

    /**
     * Vendor ra-diameter. SCTP preferred for S6a when the stack enables it;
     * peer live = {@link DiameterRaEndpoint#isPeerReady()} only.
     */
    public void wireDiameterRa(RaBootstrapPort sleePort) {
        DiameterRaEndpoint endpoint = newDiameterEndpoint();
        endpoint.activate(sleePort);
        bindDiameter(new DiameterPeerPort(endpoint));
    }

    private void wireDiameterRaOn(MicroSleeContainer container) {
        DiameterRaEndpoint endpoint = newDiameterEndpoint();
        PcrfSbb pcrf = pcrfSbb;
        if (pcrf != null) {
            pcrf.bindDiameter(endpoint);
        }
        container.registerRa(endpoint, endpoint);
        bindDiameter(new DiameterPeerPort(endpoint));
        // Phase C Gx wire seam: CCR-I from PCEF to the PCRF peer over Diameter.
        // In-process (default) stays as-is; wire mode requires EPC_PCRF_WIRE_MODE=wire
        // and only goes live when the peer CEA-completes (isPeerReady inside the client).
        if (roles.wirePcef() && pcefService != null) {
            GxWireConfig gxWire = GxWireConfig.fromEnv();
            if (gxWire.wire()) {
                gxWireClient = new WirePcrfClient(endpoint, endpoint::isPeerReady, gxWire,
                        cluster.nodeId() + ".epc.lab");
                pcefService.setPcrfClient(gxWireClient);
                pcefService.setPcrfLive(true);
                LOG.info("Gx wire seam configured peer={}:{} ccr-timeout={}ms",
                        gxWire.peerHost(), gxWire.peerPort(), gxWire.ccrTimeoutMs());
            }
        }
    }

    /** Role-correct Gx/Rx request ownership (TS 29.212 §5.6.4, TS 29.214 §5.6). */
    static com.microjainslee.ra.diameter.command.SendDiameterAnswer routeDiameterRequest(
            PcrfSbb pcrf, PcefSbb pcef, DiameterRequestEvent req) {
        if (req.applicationId() == PcrfSbb.GX && req.commandCode() == PcrfSbb.GX_RAR_CMD
                && pcef != null) {
            return pcef.handle(req);
        }
        if (pcrf != null) {
            return pcrf.handle(req);
        }
        return com.microjainslee.ra.diameter.command.SendDiameterAnswer.error(
                req.sessionId(), req.applicationId(), req.commandCode(),
                req.hopByHopId(), req.endToEndId(), 3007L);
    }

    /** PCRF RAA/ASA and PGW-C CCA completion routing by application and command. */
    private void routeDiameterAnswer(DiameterAnswerEvent ans) {
        PcrfSbb pcrf = pcrfSbb;
        if (pcrf != null && pcrf.onAnswer(ans)) {
            return;
        }
        et.epc.host.sbb.PgwS5cProcedure proc = pgwProcedure;
        if (proc != null && proc.onCca(ans)) {
            return;
        }
        if (WirePcrfClient.isCca(ans)) {
            LOG.debug("Gx CCA sid={} rc={} (no pending procedure: CCR-T or late)", ans.sessionId(), ans.resultCode());
        }
    }

    /** Diameter Tx timer expiry completes exactly the procedure that owns the request. */
    private void routeDiameterTimeout(com.microjainslee.ra.diameter.events.DiameterTimeoutEvent t) {
        PcrfSbb pcrf = pcrfSbb;
        if (pcrf != null && pcrf.onTimeout(t)) {
            return;
        }
        et.epc.host.sbb.PgwS5cProcedure proc = pgwProcedure;
        if (proc != null) {
            proc.onTimeout(t);
        }
    }

    private DiameterRaEndpoint newDiameterEndpoint() {
        DiameterRaConfig cfg = new DiameterRaConfig();
        cfg.setHost("0.0.0.0");
        cfg.setPort(3868);
        cfg.setOriginHost(diameterSeam.originHost() != null && !diameterSeam.originHost().isBlank()
                ? diameterSeam.originHost()
                : cluster.nodeId() + ".epc.lab");
        cfg.setRealm(diameterSeam.originRealm());
        cfg.setProductName("epc-diameter");
        // Tx timer for our own requests (Gx CCR): silence becomes a DiameterTimeoutEvent.
        GxWireConfig tx = GxWireConfig.fromEnv();
        if (roles.wirePcrf()) {
            cfg.setRequestTimeoutMs(Integer.getInteger("epc.pcrf.request-timeout-ms", 3000));
        } else if (tx.wire()) {
            cfg.setRequestTimeoutMs(tx.ccrTimeoutMs());
        }
        // Connection stays in diameter-ra (TCP today; SCTP/Corsac when that stack is live).
        cfg.setSctpEnabled(false);
        cfg.setTcpEnabled(true);
        // Outbound peer seam: initiate CER to a real Diameter peer (MME for S6a,
        // Elisa for Cx, AF for Rx, OCS for Gy) instead of listen-only 0.0.0.0:3868.
        // live() == isPeerReady() (CEA accepted) — never "socket bound".
        cfg.setPeerRole(diameterSeam.peerRole());
        if (diameterSeam.hasPeerList()) {
            cfg.setPeers(DiameterRaConfig.parsePeers(diameterSeam.peers()));
        }
        if (diameterSeam.hasPeer()) {
            cfg.setPeerHost(diameterSeam.peerHost().trim());
            cfg.setPeerPort(diameterSeam.peerPort());
        }
        if (diameterSeam.destinationHost() != null && !diameterSeam.destinationHost().isBlank()) {
            cfg.setDestinationHost(diameterSeam.destinationHost());
        }
        if (diameterSeam.destinationRealm() != null && !diameterSeam.destinationRealm().isBlank()) {
            cfg.setDestinationRealm(diameterSeam.destinationRealm());
        }
        DiameterResourceAdaptor ra = new DiameterResourceAdaptor();
        if (clusterManager != null) {
            ra.setClusterManager(clusterManager);
            if (slee != null) {
                ra.setMicroSleeContainer(slee);
            }
        }
        DiameterRaEndpoint endpoint = new DiameterRaEndpoint(ra);
        endpoint.setConfig(cfg);
        return endpoint;
    }

    /** Tests / CDI can inject an already-constructed vendor endpoint. */
    public void bindDiameter(DiameterPeerPort port) {
        this.diameter = port;
        // A configured Diameter peer must complete CER/CEA before this node is
        // called ready: /epc/status said UP while the association was still cold
        // and the first CCR timed out after 2000 ms (docs/agents/p1-cold-start.md).
        // isPeerReady() is the RA's peer truth; no timer lives here.
        readiness.require("diameter", port::live);
        // Route server-initiated S6a (CLR/PUR/IDR) and Cx (RTR/PPR) through the
        // Diameter RA command-port seam once the peer peer is bound.
        if (hssService != null) {
            hssService.withSender(diameter::send);
        }
        if (cxService != null) {
            cxService.withSender(diameter::send);
        }
        PcrfSbb pcrf = pcrfSbb;
        if (pcrf != null && slee != null) {
            // Manual PCRF delegates do not receive @InjectRa; bind before the first
            // Rx AAR can require a Gx RAR (TS 29.214 §4.4.1 / TS 29.212 §4.5.2).
            pcrf.bindDiameter(slee.getRaCommandPort(DIAMETER_RA));
        }
        s6a = new S6aPeerWatch();
        s6a.bound();
        s6a.track(port);
        if (port.live()) {
            s6a.ceaAccepted("isPeerReady");
        } else {
            s6a.refreshFrom(port);
        }
        if (!wired.contains(DIAMETER_RA)) {
            wired.add(DIAMETER_RA);
        }
    }

    public void stop() {
        if (sgw != null) {
            sgw.close();
        }
        if (pgw != null) {
            pgw.close();
        }
        if (urrPoller != null) {
            urrPoller.stop();
            urrPoller = null;
        }
        if (upN4 != null) {
            // Closes the epc-upd link and flushes the URR baselines (throttled persists may lag).
            upN4.close();
            upN4 = null;
        }
        if (diameter != null) {
            diameter.endpoint().deactivate();
        }
        if (gtp != null) {
            gtp.deactivate();
        }
        if (pfcp != null) {
            pfcp.deactivate();
        }
        if (durableExecutor != null) {
            durableExecutor.shutdown();
            durableExecutor = null;
        }
    }

    public List<String> wired() {
        return List.copyOf(wired);
    }

    public Gtpv2RaEndpoint gtp() {
        return gtp;
    }

    public PfcpRaEndpoint pfcp() {
        return pfcp;
    }

    public S6aPeerWatch s6a() {
        return s6a;
    }

    public DiameterPeerPort diameter() {
        return diameter;
    }

    /** Readiness of the links this node must have (Diameter CER/CEA); see {@link ReadinessGate}. */
    public ReadinessGate readiness() {
        return readiness;
    }

    public SessionStore sessions() {
        return sessions;
    }

    public PccCache pcc() {
        return pcc;
    }

    /**
     * Admin PCC rule write → Postgres → cache invalidation → Gx RAR to every live
     * session on the APN (TS 29.212 §4.5.2).
     *
     * @return number of Gx sessions a RAR was pushed to
     */
    public int updatePccRule(String apn, et.epc.pcrf.PccRule rule) {
        if (pcrfService == null) {
            throw new IllegalStateException("PCRF not wired");
        }
        java.util.List<String> imsis = pcrfService.updateRule(apn, rule);
        PcrfSbb sbb = this.pcrfSbb;
        if (sbb == null) {
            return 0;
        }
        if (slee != null) {
            sbb.bindDiameter(slee.getRaCommandPort(DIAMETER_RA));
        }
        return sbb.pushRarOnRuleChange("admin-" + System.currentTimeMillis(), apn, imsis);
    }

    public PcrfService pcrfService() {
        return pcrfService;
    }

    public PcefService pcefService() {
        return pcefService;
    }

    public HssRepository hssRepo() {
        return hssRepo;
    }

    public SgwControl sgw() {
        return sgw;
    }

    public PgwControl pgw() {
        return pgw;
    }

    /** UP N4 service (epc-upd link + sessions + URR), or {@code null} when the UP role is off. */
    public UpfN4Service upN4() {
        return upN4;
    }

    /** URR poller, or {@code null} unless mode=poll and the UP role is on. */
    public UrrPoller urrPoller() {
        return urrPoller;
    }

    /**
     * /epc/status UP link: live only while the epc-upd daemon answers PING, or {@code null}
     * when the UP role is off.
     */
    public PeerLink updLink() {
        UpfN4Service service = upN4;
        if (service == null) {
            return null;
        }
        return service.linkUp()
                ? PeerLink.up("up", service.linkEvidence())
                : PeerLink.down("up", false, service.linkEvidence());
    }

    public MicroSleeContainer slee() {
        return slee;
    }

    public EpcRoles roles() {
        return roles;
    }

    public DiameterSeam diameterSeam() {
        return diameterSeam;
    }

    public EpcClusterConfig cluster() {
        return cluster;
    }

    public static RaBootstrapPort loggingBootstrap() {
        return new RaBootstrapPort() {
            @Override
            public ActivityHandle createActivityHandle(String id) {
                return () -> id;
            }

            @Override
            public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
                LOG.debug("fire {} on {}", event.getClass().getSimpleName(), handle.getId());
            }
        };
    }

    private static int parseIntOr(String v, int def) {
        try {
            return v == null || v.isBlank() ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
