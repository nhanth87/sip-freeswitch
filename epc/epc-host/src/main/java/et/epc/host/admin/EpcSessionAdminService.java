package et.epc.host.admin;

import et.epc.api.BearerId;
import et.epc.api.Imsi;
import et.epc.api.SessionKeys;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.api.cluster.SessionStore;
import et.epc.host.EpcBootstrap;
import et.epc.host.EpcRuntime;
import et.epc.pgwc.PgwControl;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Admin view of the live EPC sessions plus the one write on them: disconnect.
 *
 * <p>A session row is a {@link SessionCheckpoint} of a PDN connection (one per role: {@code sgw} and
 * {@code pgw}) as the node's {@link SessionStore} holds it. Disconnect is not a store delete: it
 * normalizes the row to its PDN connection [IMSI, default EBI] and drives the PGW-initiated bearer
 * deactivation of TS 23.401 §5.4.4.1 step 2 through {@link PgwControl#beginPdnDisconnect}: a Delete
 * Bearer Request (TS 29.274 §7.2.9.2, LBI) on the S5/S8 wire. The checkpoint is removed only when
 * the SGW-C's Delete Bearer Response completes the procedure, so a failed attempt leaves the
 * session list unchanged instead of a half-deleted record.</p>
 *
 * <p>No MME role exists in this stack (the host operator owns the MME), so the S11 leg of that
 * procedure is the peer's: the console can start it and report it, not complete it.</p>
 */
@ApplicationScoped
public class EpcSessionAdminService {

    @Inject
    EpcRuntime runtime;

    @Inject
    EpcAdminAuditService audit;

    @Inject
    EpcAdminActor actor;

    /** Test seam: the session store without an {@link EpcRuntime}. */
    SessionStore sessionsOverride;
    /** Test seam: the PGW-C control without an {@link EpcRuntime}. */
    PgwControl pgwOverride;

    @ConfigProperty(name = "epc.admin.page.max", defaultValue = "200")
    int pageCap = 200;

    /**
     * Paged live-session list, ordered by session id: {@code {items, limit, offset, total}}.
     *
     * @param q    optional search over IMSI, APN and session id
     * @param role optional {@code sgw} / {@code pgw} filter
     */
    public Map<String, Object> list(Integer limit, Integer offset, String q, String role) {
        int l = limit == null || limit < 1 ? 20 : limit;
        int cap = pageCap < 1 ? 200 : pageCap;
        if (l > cap) {
            l = cap;
        }
        int o = offset == null || offset < 0 ? 0 : offset;
        String search = q == null || q.isBlank() ? null : q.trim().toLowerCase(Locale.ROOT);
        String roleFilter = role == null || role.isBlank() ? null : role.trim().toLowerCase(Locale.ROOT);
        if (roleFilter != null && !roleFilter.equals("sgw") && !roleFilter.equals("pgw")) {
            throw EpcAdminErrors.badRequest("role", "must be sgw or pgw");
        }
        List<SessionCheckpoint> all = new ArrayList<>(sessions().list());
        all.sort(Comparator.comparing(SessionCheckpoint::sessionId));
        List<Map<String, Object>> matched = new ArrayList<>();
        for (SessionCheckpoint cp : all) {
            if (roleFilter != null && !roleFilter.equals(cp.role())) {
                continue;
            }
            if (search != null && !matches(cp, search)) {
                continue;
            }
            matched.add(view(cp));
        }
        int from = Math.min(o, matched.size());
        int to = Math.min(from + l, matched.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", matched.subList(from, to));
        out.put("limit", l);
        out.put("offset", o);
        out.put("total", (long) matched.size());
        return out;
    }

    static boolean matches(SessionCheckpoint cp, String search) {
        return cp.sessionId().toLowerCase(Locale.ROOT).contains(search)
                || cp.imsiDigits().contains(search)
                || cp.apn().toLowerCase(Locale.ROOT).contains(search);
    }

    /**
     * One session's public view: identity (IMSI), PDN (APN, UE address), bearers (default EBI plus
     * the dedicated ones this node knows), state and the control-plane identifiers an operator needs
     * to correlate it with a capture. Never a secret: the checkpoint holds none.
     */
    Map<String, Object> view(SessionCheckpoint cp) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", cp.sessionId());
        out.put("role", cp.role());
        out.put("imsi", cp.imsiDigits());
        out.put("apn", cp.apn());
        out.put("ebi", cp.ebi());
        out.put("ueIpv4", cp.ueIpv4() == null ? "" : cp.ueIpv4());
        out.put("state", state(cp));
        out.put("ownerNodeId", cp.ownerNodeId());
        out.put("generation", cp.generation());
        out.put("chargingId", cp.chargingId());
        out.put("pfcpSeid", Long.toUnsignedString(cp.pfcpSeid()));
        out.put("s11cTeid", hex(cp.s11cTeid()));
        out.put("s5cTeid", hex(cp.s5cTeid()));
        out.put("mmeS11", cp.mmeS11() == null ? "" : cp.mmeS11().key());
        out.put("sgwS5c", cp.sgwS5c() == null ? "" : cp.sgwS5c().key());
        out.put("pgwS5c", cp.pgwS5c() == null ? "" : cp.pgwS5c().key());
        out.put("pgwcPeer", cp.pgwcPeer() == null ? "" : cp.pgwcPeer());
        out.put("arp", cp.arp());
        List<Map<String, Object>> bearers = new ArrayList<>();
        bearers.add(Map.of("ebi", cp.ebi(), "kind", "default"));
        PgwControl pgw = pgwOrNull();
        if (pgw != null && "pgw".equals(cp.role())) {
            for (PgwControl.DedicatedBearer d : pgw.dedicatedBearers(cp.imsi())) {
                bearers.add(Map.of("ebi", d.ebi(), "kind", "dedicated"));
            }
        }
        out.put("bearers", bearers);
        return out;
    }

    private static String hex(int teid) {
        return teid == 0 ? "" : "0x" + Integer.toHexString(teid);
    }

    String state(SessionCheckpoint cp) {
        PgwControl pgw = pgwOrNull();
        if (pgw == null || !"pgw".equals(cp.role())) {
            return "ACTIVE";
        }
        if (pgw.isDisconnecting(cp.imsi(), cp.ebi())) {
            return "DISCONNECTING";
        }
        if (pgw.isReleasing(cp.pfcpSeid())) {
            return "RELEASING";
        }
        return "ACTIVE";
    }

    /**
     * Disconnect one session: find the row, normalize it to its PDN connection (the PGW-C context
     * of the same IMSI and default EBI) and send the Delete Bearer Request. The response reports the
     * procedure and its sequence; completion arrives with the SGW-C's Delete Bearer Response.
     *
     * @throws jakarta.ws.rs.WebApplicationException 404 unknown session, 409 when this node cannot
     *         run the procedure (no PGW-C role/context/peer, already in progress)
     */
    public Map<String, Object> disconnect(String sessionId) {
        String id = sessionId == null ? "" : sessionId.trim();
        if (id.isEmpty()) {
            throw EpcAdminErrors.badRequest("sessionId", "must not be blank");
        }
        SessionCheckpoint cp = sessions().get(id).orElseThrow(
                () -> EpcAdminErrors.notFound("session", id));
        PgwControl pgw = pgwOrNull();
        if (pgw == null) {
            throw EpcAdminErrors.conflict("session", id, "this node has no PGW-C role");
        }
        Imsi imsi = cp.imsi();
        int lbi = cp.ebi();
        Optional<SessionCheckpoint> pgwCp = sessions().get(
                SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(lbi))));
        if (pgwCp.isEmpty()) {
            throw EpcAdminErrors.conflict("session", id,
                    "no PGW-C context for IMSI " + imsi.digits() + " EBI " + lbi);
        }
        PgwControl.DisconnectOutcome outcome = pgw.beginPdnDisconnect(imsi, lbi);
        if (!outcome.sent()) {
            throw EpcAdminErrors.conflict("session", id, outcome.reason());
        }
        Map<String, Object> procedure = new LinkedHashMap<>();
        procedure.put("message", "Delete Bearer Request");
        procedure.put("sent", true);
        procedure.put("sequence", outcome.sequence());
        procedure.put("spec", "TS 23.401 §5.4.4.1 step 2; TS 29.274 §7.2.9.2 (LBI)");
        if (audit != null) {
            Map<String, Object> changed = new LinkedHashMap<>();
            changed.put("imsi", imsi.digits());
            changed.put("ebi", lbi);
            changed.put("apn", cp.apn());
            changed.put("sequence", outcome.sequence());
            audit.write(actorName(), "session_disconnect", id, "requested", changed);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", id);
        out.put("imsi", imsi.digits());
        out.put("ebi", lbi);
        out.put("procedure", procedure);
        return out;
    }

    private String actorName() {
        return actor == null || actor.actor() == null ? "" : actor.actor();
    }

    SessionStore sessions() {
        if (sessionsOverride != null) {
            return sessionsOverride;
        }
        EpcBootstrap b = runtime == null ? null : runtime.bootstrap();
        if (b == null || b.sessions() == null) {
            throw EpcAdminErrors.unavailable("EPC session store not wired");
        }
        return b.sessions();
    }

    PgwControl pgwOrNull() {
        if (pgwOverride != null) {
            return pgwOverride;
        }
        EpcBootstrap b = runtime == null ? null : runtime.bootstrap();
        return b == null ? null : b.pgw();
    }
}
