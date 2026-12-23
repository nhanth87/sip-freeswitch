package et.epc.up.linux.sbbs;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpRules;
import com.microjainslee.ra.pfcp.PfcpSessionState;
import com.microjainslee.ra.pfcp.PfcpUrr;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.PfcpSmReqFlags;
import com.microjainslee.ra.pfcp.command.PfcpSessionAnswer;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.up.linux.LinuxUrrUsage;
import et.epc.up.linux.UpdError;
import et.epc.up.linux.UpdException;
import et.epc.up.linux.UpdStatsEntry;
import et.epc.up.linux.UpfN4Service;
import et.epc.up.linux.UpfSessionCodec;
import et.epc.up.linux.UrrKey;
import et.epc.up.linux.UrrSample;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Inbound N4 / PFCP session-rule handler. Consumes {@link PfcpMessageEvent} emitted by
 * {@code pfcp-ra} when a remote control plane (SGW-C/PGW-C) sends a Session
 * Establishment/Modification/Deletion Request, keeps the session's PDR/FAR/URR state
 * ({@link PfcpSessionState}), programs it into the epc-upd user-plane daemon through
 * {@link UpfN4Service} (one atomic PUT per session) and answers the matching PFCP response
 * through {@code pfcp-ra}. The daemon exchange runs on the per-SEID ordered queue, never on the
 * SBB event thread; cause 1 is answered only after the daemon said OK (TS 29.244 §8.2.1).
 */
@SbbAnnotation(name = "UpfPfcpSbb", vendor = "et.epc", version = "1.0")
public abstract class UpfPfcpSbb extends CmpBackedSbb implements SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(UpfPfcpSbb.class);

    /** TS 29.244 §8.2.1 causes. */
    static final int CAUSE_SESSION_CONTEXT_NOT_FOUND = 65, CAUSE_RULE_FAILURE = 73;
    static final int CAUSE_SYSTEM_FAILURE = 77;

    private final UpfN4Service n4;

    @InjectRa(name = "pfcp-ra")
    private volatile RaCommandPort pfcpRa;

    public UpfPfcpSbb() {
        this(null);
    }

    public UpfPfcpSbb(UpfN4Service n4) {
        this.n4 = n4;
    }

    @CmpField("pfcpSeid")
    public abstract Long getPfcpSeid();

    @CmpField("pfcpSeid")
    public abstract void setPfcpSeid(Long seid);

    /** Forwarding rules currently installed for a session (tests / status). */
    public List<com.microjainslee.ra.pfcp.PfcpRule> tunnels(long seid) {
        PfcpSessionState st = n4 == null ? null : n4.sessions().get(seid);
        return st == null ? List.of() : st.tunnels(seid);
    }

    @Override public void sbbCreate() {}
    @Override public void sbbActivate() {}
    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (!(event instanceof PfcpMessageEvent pfcp)) {
            return;
        }
        PfcpMessage msg = pfcp.message();
        long seid = msg.sessionSeid();
        setPfcpSeid(seid);
        UpfN4Service svc = n4;
        if (svc == null) {
            LOG.warn("UpfPfcpSbb has no N4 service; {} seid={} rejected", msg.type(), seid);
            if (msg.type().isRequest()) {
                answer(msg, CAUSE_SYSTEM_FAILURE, pfcp.peer());
            }
            return;
        }
        switch (msg.type()) {
            case SESSION_ESTABLISHMENT_REQUEST ->
                    svc.enqueue(seid, () -> establish(msg, seid, pfcp.peer()));
            case SESSION_MODIFICATION_REQUEST -> {
                if (PfcpCodec.hasQueryUrr(msg.payload())) {
                    svc.enqueue(seid, () -> queryUrr(msg, seid, pfcp.peer()));
                } else {
                    svc.enqueue(seid, () -> modify(msg, seid, pfcp.peer()));
                }
            }
            case SESSION_DELETION_REQUEST ->
                    svc.enqueue(seid, () -> delete(msg, seid, pfcp.peer()));
            default -> LOG.debug("UpfPfcpSbb ignoring {}", msg.type());
        }
    }

    /**
     * Session Establishment (TS 29.244 §7.5.2): the rule IEs become this session's state and one
     * atomic PUT. An Establishment for a SEID we already hold replaces it (the CP re-established
     * after a failure); the daemon PUT is idempotent and keeps the counters of URRs present
     * before and after, so a retransmission neither duplicates rules nor resets charging.
     */
    private void establish(PfcpMessage req, long seid, InetSocketAddress peer) {
        UpfN4Service svc = n4;
        PfcpSessionState next;
        Map<Integer, PfcpUrr> urrDefs;
        Map<Integer, String> sdfFlows;
        try {
            List<PfcpIe> ies = ruleIes(req);
            next = PfcpSessionState.empty().apply(ies);
            urrDefs = UpfSessionCodec.applyUrrDefinitions(Map.of(), ies);
            sdfFlows = UpfSessionCodec.applySdfFilters(Map.of(), ies);
        } catch (RuntimeException e) {
            LOG.warn("UpfPfcpSbb establishment seid={} rejected: {}", seid, e.toString());
            answer(req, CAUSE_RULE_FAILURE, peer);
            return;
        }
        PfcpSessionState before = svc.sessions().get(seid);
        if (!put(req, seid, next, sdfFlows, Set.of(), peer)) {
            return;
        }
        svc.commitSession(seid, before, next, peer, urrDefs, sdfFlows);
        answer(req, PfcpIe.CAUSE_REQUEST_ACCEPTED, peer);
    }

    /**
     * Session Modification (TS 29.244 §7.5.4): Create / Update / Remove on the existing
     * session. Unknown SEID → Cause 65; an Update / Remove of a rule not installed → Cause 73.
     */
    private void modify(PfcpMessage req, long seid, InetSocketAddress peer) {
        UpfN4Service svc = n4;
        PfcpSessionState current = svc.sessions().get(seid);
        if (current == null) {
            answer(req, CAUSE_SESSION_CONTEXT_NOT_FOUND, peer);
            return;
        }
        PfcpSessionState next;
        Map<Integer, PfcpUrr> urrDefs;
        Map<Integer, String> sdfFlows;
        try {
            List<PfcpIe> ies = ruleIes(req);
            next = current.apply(ies);
            urrDefs = UpfSessionCodec.applyUrrDefinitions(svc.urrDefinitions(seid), ies);
            sdfFlows = UpfSessionCodec.applySdfFilters(svc.sdfFlows(seid), ies);
        } catch (RuntimeException e) {
            LOG.warn("UpfPfcpSbb modification seid={} rejected: {}", seid, e.toString());
            answer(req, CAUSE_RULE_FAILURE, peer);
            return;
        }
        PfcpSmReqFlags flags = req.pfcpSmReqFlags();
        Set<Integer> sendEndMarkers = flags != null && flags.sendEndMarker()
                ? UpfSessionCodec.changedFarIds(current, next) : Set.of();
        if (!put(req, seid, next, sdfFlows, sendEndMarkers, peer)) {
            return;
        }
        svc.commitSession(seid, current, next, peer, urrDefs, sdfFlows);
        answer(req, PfcpIe.CAUSE_REQUEST_ACCEPTED, peer);
    }

    /**
     * Programs the whole session state with one PUT. Returns true only when the daemon said OK;
     * otherwise answers cause 73 (daemon rejected the rules) or 77 (daemon unreachable) and the
     * caller leaves the session state unchanged.
     */
    private boolean put(PfcpMessage req, long seid, PfcpSessionState state,
                        Map<Integer, String> sdfFlows, Set<Integer> sendEndMarkers,
                        InetSocketAddress peer) {
        UpfN4Service svc = n4;
        List<String> rules;
        try {
            rules = UpfSessionCodec.rules(seid, state, sdfFlows, sendEndMarkers);
        } catch (RuntimeException e) {
            LOG.warn("UpfPfcpSbb seid={} rules not encodable: {}", seid, e.toString());
            answer(req, CAUSE_RULE_FAILURE, peer);
            return false;
        }
        try {
            svc.upd().put(seid, rules);
            return true;
        } catch (UpdError e) {
            LOG.warn("UpfPfcpSbb seid={} rejected by epc-upd: {}", seid, e.getMessage());
            answer(req, CAUSE_RULE_FAILURE, peer);
            return false;
        } catch (UpdException e) {
            LOG.warn("UpfPfcpSbb seid={} failed, epc-upd unreachable: {}", seid, e.getMessage());
            answer(req, CAUSE_SYSTEM_FAILURE, peer);
            return false;
        }
    }

    /** Session Deletion (TS 29.244 §7.5.6): tear the session down; unknown SEID → Cause 65. */
    private void delete(PfcpMessage req, long seid, InetSocketAddress peer) {
        UpfN4Service svc = n4;
        if (svc.sessions().get(seid) == null) {
            answer(req, CAUSE_SESSION_CONTEXT_NOT_FOUND, peer);
            return;
        }
        try {
            svc.upd().delete(seid);
        } catch (UpdError e) {
            if ("NOTFOUND".equals(e.code())) {
                // The daemon already lost it (restart): the CP's delete is still satisfied.
                svc.forget(seid);
                answer(req, PfcpIe.CAUSE_REQUEST_ACCEPTED, peer);
                return;
            }
            LOG.warn("UpfPfcpSbb deletion seid={} rejected by epc-upd: {}", seid, e.getMessage());
            answer(req, CAUSE_RULE_FAILURE, peer);
            return;
        } catch (UpdException e) {
            LOG.warn("UpfPfcpSbb deletion seid={} failed, epc-upd unreachable: {}", seid, e.getMessage());
            answer(req, CAUSE_SYSTEM_FAILURE, peer);
            return;
        }
        svc.forget(seid);
        answer(req, PfcpIe.CAUSE_REQUEST_ACCEPTED, peer);
    }

    /**
     * Query-URR (TS 29.244 §7.5.4.10): on-demand counter snapshot for this session's URRs,
     * answered as Usage Report IEs in the Session Modification Response. Reads the daemon STATS
     * directly and is read-only: the report baseline does not advance.
     */
    private void queryUrr(PfcpMessage req, long seid, InetSocketAddress peer) {
        UpfN4Service svc = n4;
        PfcpSessionState state = svc.sessions().get(seid);
        if (state == null) {
            answer(req, CAUSE_SESSION_CONTEXT_NOT_FOUND, peer);
            return;
        }
        Map<UrrKey, UrrSample> stats = new LinkedHashMap<>();
        try {
            for (UpdStatsEntry entry : svc.upd().stats()) {
                stats.put(entry.key(), new UrrSample(entry.uplinkBytes(), entry.downlinkBytes()));
            }
        } catch (UpdError e) {
            LOG.warn("UpfPfcpSbb Query URR seid={} rejected by epc-upd: {}", seid, e.getMessage());
            answer(req, CAUSE_RULE_FAILURE, peer);
            return;
        } catch (UpdException e) {
            LOG.warn("UpfPfcpSbb Query URR seid={} failed, epc-upd unreachable: {}", seid, e.getMessage());
            answer(req, CAUSE_SYSTEM_FAILURE, peer);
            return;
        }
        List<PfcpUsageReport> reports = new ArrayList<>();
        for (int urrId : UpfSessionCodec.urrIds(state)) {
            UrrKey key = new UrrKey(seid, urrId);
            UrrSample sample = stats.get(key);
            long uplink = 0;
            long downlink = 0;
            if (sample != null) {
                LinuxUrrUsage known = svc.urr().readCounter(key).orElse(null);
                long baseUl = known == null ? 0 : known.uplinkBaselineBytes();
                long baseDl = known == null ? 0 : known.downlinkBaselineBytes();
                uplink = sample.uplinkBytes() >= baseUl ? sample.uplinkBytes() - baseUl : sample.uplinkBytes();
                downlink = sample.downlinkBytes() >= baseDl
                        ? sample.downlinkBytes() - baseDl : sample.downlinkBytes();
            }
            // Query snapshot: no immediate-report bit, report as PERIO.
            reports.add(new PfcpUsageReport(urrId, PfcpIe.UT_PERIO, uplink, downlink, 0));
        }
        List<PfcpIe> ies = new ArrayList<>(reports.size());
        for (PfcpUsageReport report : reports) {
            ies.add(PfcpIes.usageReport(PfcpIe.USAGE_REPORT_SMR, report));
        }
        RaCommandPort port = pfcpRa;
        if (port == null) {
            LOG.debug("UpfPfcpSbb pfcp-ra not injected; no Query-URR response sent");
            return;
        }
        // §7.5.5.1: Cause + Usage Report (Session Modification Response) IEs.
        port.sendCommand(new PfcpSessionAnswer(peer, req, PfcpIe.CAUSE_REQUEST_ACCEPTED, ies));
    }

    /**
     * The request's rule IEs. A legacy private rule payload (first octet 1 or 2, from peers that
     * predate the TS 29.244 encoding) is mapped onto the same Create PDR / FAR IEs.
     */
    private static List<PfcpIe> ruleIes(PfcpMessage req) {
        byte[] p = req.payload();
        if (p.length > 0 && p[0] != 0) {
            PfcpRules legacy = PfcpCodec.decodeRules(req.seid(), p);
            return PfcpIes.fromRules(legacy.rules(), legacy.ueIpv4());
        }
        return req.ies();
    }

    /** Response with Cause (+ Node ID / UP F-SEID on an Establishment) built by pfcp-ra. */
    private void answer(PfcpMessage req, int cause, InetSocketAddress peer) {
        RaCommandPort port = pfcpRa;
        if (port == null) {
            LOG.debug("UpfPfcpSbb pfcp-ra not injected; no response sent");
            return;
        }
        port.sendCommand(new PfcpSessionAnswer(peer, req, cause));
    }

    public static final class $Concrete extends UpfPfcpSbb {

        private final Map<String, Object> local = new ConcurrentHashMap<>();

        public $Concrete() {
            super();
        }

        public $Concrete(UpfN4Service n4) {
            super(n4);
        }

        @Override public Long getPfcpSeid() { return lng("pfcpSeid"); }
        @Override public void setPfcpSeid(Long v) { put("pfcpSeid", v); write("setPfcpSeid", Long.class, v); }

        private Long lng(String key) {
            Object v = local.get(key);
            return v instanceof Long l ? l : null;
        }

        private void put(String key, Object value) {
            if (value == null) {
                local.remove(key);
            } else {
                local.put(key, value);
            }
        }

        private void write(String setter, Class<?> type, Object value) {
            try {
                cmpWrite(method(setter, type), value);
            } catch (IllegalStateException ignored) {
                // local map when the container CMP store is unbound
            }
        }

        private static Method method(String name, Class<?>... params) {
            try {
                return UpfPfcpSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
