package et.epc.host;

import et.epc.host.admin.EpcAdminActor;
import et.epc.host.admin.EpcAdminAuditService;
import et.epc.pcrf.PccCache;
import et.epc.pcrf.PccRule;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * PCC rule provisioning on the EPC host (TS 29.212 §4.5.2, PCRF-initiated).
 *
 * <ul>
 *   <li>{@code GET    /epc/pcrf/rules[?apn=]}    - list</li>
 *   <li>{@code GET    /epc/pcrf/rules/{apn}/{name}} - get one (404 when absent)</li>
 *   <li>{@code PUT    /epc/pcrf/rules/{apn}/{name}} - create or replace + Gx RAR fan-out</li>
 *   <li>{@code DELETE /epc/pcrf/rules/{apn}/{name}} - delete + PCC cache invalidation</li>
 * </ul>
 *
 * <p>Guarded by the admin auth filter (epc.admin.api-key) and audited into
 * {@code epc_admin_audit}. The rule write itself stays on
 * {@link EpcBootstrap#updatePccRule} so the durable store and the Gx RAR push
 * never drift.</p>
 */
@Path("/epc/pcrf/rules")
public class EpcPcrfRuleResource {

    static final String SELECT_RULES = """
            SELECT name, apn, qci, arp_priority, preempt_cap, preempt_vuln,
                   mbr_ul_bps, mbr_dl_bps, gbr_ul_bps, gbr_dl_bps,
                   rating_group, service_id, flow_desc_json, gating_open
              FROM epc_pcc_rule
            """;

    @Inject
    EpcRuntime runtime;

    @Inject
    @io.quarkus.agroal.DataSource("epc")
    DataSource dataSource;

    @Inject
    EpcAdminAuditService audit;

    @Inject
    EpcAdminActor actor;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> list(@QueryParam("apn") String apn) {
        List<Map<String, Object>> rules;
        try (Connection c = ds().getConnection()) {
            rules = loadRules(c, apn);
        } catch (SQLException e) {
            throw new WebApplicationException("pcc rule list: " + e.getMessage(),
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", rules);
        return out;
    }

    @GET
    @Path("{apn}/{name}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> get(@PathParam("apn") String apn, @PathParam("name") String name) {
        try (Connection c = ds().getConnection()) {
            Map<String, Object> rule = loadRule(c, apn, name);
            if (rule == null) {
                throw notFound(apn, name);
            }
            return rule;
        } catch (SQLException e) {
            throw new WebApplicationException("pcc rule get: " + e.getMessage(),
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
    }

    @PUT
    @Path("{apn}/{name}")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> put(@PathParam("apn") String apn,
                                   @PathParam("name") String name,
                                   @FormParam("qci") @DefaultValue("9") int qci,
                                   @FormParam("arp") @DefaultValue("8") int arp,
                                   @FormParam("preemptCap") @DefaultValue("false") boolean preemptCap,
                                   @FormParam("preemptVuln") @DefaultValue("true") boolean preemptVuln,
                                   @FormParam("mbrUl") @DefaultValue("0") long mbrUl,
                                   @FormParam("mbrDl") @DefaultValue("0") long mbrDl,
                                   @FormParam("gbrUl") @DefaultValue("0") long gbrUl,
                                   @FormParam("gbrDl") @DefaultValue("0") long gbrDl,
                                   @FormParam("ratingGroup") Integer ratingGroup,
                                   @FormParam("serviceId") String serviceId,
                                   @FormParam("flowDescription") @DefaultValue("[]") String flowDescription,
                                   @FormParam("gatingOpen") @DefaultValue("true") boolean gatingOpen) {
        EpcBootstrap bootstrap = bootstrap();
        PccRule rule;
        try {
            rule = new PccRule(name, qci, arp, preemptCap, preemptVuln, mbrUl, mbrDl, gbrUl, gbrDl,
                    ratingGroup, serviceId, flowDescription, gatingOpen);
        } catch (IllegalArgumentException ex) {
            throw new WebApplicationException(ex.getMessage(), Response.Status.BAD_REQUEST);
        }
        int pushed;
        try {
            pushed = bootstrap.updatePccRule(apn, rule);
        } catch (IllegalStateException ex) {
            throw new WebApplicationException(ex.getMessage(), Response.Status.SERVICE_UNAVAILABLE);
        }
        auditWrite("pcc_rule_put", apn + "/" + name, Map.of(
                "qci", qci, "arpPriority", arp, "rarSessions", pushed));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apn", apn);
        out.put("rule", name);
        out.put("rarSessions", pushed);
        return out;
    }

    @DELETE
    @Path("{apn}/{name}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> delete(@PathParam("apn") String apn, @PathParam("name") String name) {
        try (Connection c = ds().getConnection()) {
            if (loadRule(c, apn, name) == null) {
                throw notFound(apn, name);
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM epc_pcc_rule WHERE apn = ? AND name = ?")) {
                ps.setString(1, apn);
                ps.setString(2, name);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new WebApplicationException("pcc rule delete: " + e.getMessage(),
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        int invalidated = invalidatePccCache(apn);
        auditWrite("pcc_rule_delete", apn + "/" + name, Map.of("cacheEntriesInvalidated", invalidated));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apn", apn);
        out.put("name", name);
        out.put("deleted", true);
        out.put("cacheEntriesInvalidated", invalidated);
        return out;
    }

    /**
     * Drop every cached (imsi, apn) decision input for this APN so the next
     * Gx decision re-reads the rule set. RAR push on delete is not wired.
     */
    private int invalidatePccCache(String apn) {
        EpcBootstrap b = runtime == null ? null : runtime.bootstrap();
        PccCache cache = b == null ? null : b.pcc();
        if (cache == null) {
            return 0;
        }
        int n = 0;
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT DISTINCT imsi FROM epc_ipcan_session WHERE apn = ?")) {
            ps.setString(1, apn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cache.invalidate(rs.getString(1), apn);
                    n++;
                }
            }
        } catch (SQLException e) {
            throw new WebApplicationException("pcc cache invalidation: " + e.getMessage(),
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        return n;
    }

    private void auditWrite(String action, String target, Map<String, Object> changed) {
        audit.write(actor == null ? "" : actor.actor(), action, target, "applied", changed);
    }

    private EpcBootstrap bootstrap() {
        EpcBootstrap b = runtime == null ? null : runtime.bootstrap();
        if (b == null) {
            throw new WebApplicationException("EPC not started", Response.Status.SERVICE_UNAVAILABLE);
        }
        return b;
    }

    private DataSource ds() {
        if (dataSource == null) {
            throw new WebApplicationException("EPC datastore not available",
                    Response.Status.SERVICE_UNAVAILABLE);
        }
        return dataSource;
    }

    private static WebApplicationException notFound(String apn, String name) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", "rule not found: " + apn + "/" + name);
        err.put("status", 404);
        return new WebApplicationException(Response.status(404).entity(err)
                .type(MediaType.APPLICATION_JSON_TYPE).build());
    }

    /* ---------------------------------------------------------------- *
     * JDBC reads                                                        *
     * ---------------------------------------------------------------- */

    private static List<Map<String, Object>> loadRules(Connection c, String apn) throws SQLException {
        String sql = apn == null || apn.isBlank()
                ? SELECT_RULES + " ORDER BY apn, name"
                : SELECT_RULES + " WHERE apn = ? ORDER BY name";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            if (apn != null && !apn.isBlank()) {
                ps.setString(1, apn);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(ruleMap(rs));
                }
            }
            return out;
        }
    }

    private static Map<String, Object> loadRule(Connection c, String apn, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SELECT_RULES + " WHERE apn = ? AND name = ?")) {
            ps.setString(1, apn);
            ps.setString(2, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? ruleMap(rs) : null;
            }
        }
    }

    private static Map<String, Object> ruleMap(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", rs.getString("name"));
        m.put("apn", rs.getString("apn"));
        m.put("qci", rs.getInt("qci"));
        m.put("arpPriority", rs.getInt("arp_priority"));
        m.put("preemptionCapable", rs.getBoolean("preempt_cap"));
        m.put("preemptionVulnerable", rs.getBoolean("preempt_vuln"));
        m.put("mbrUlBps", rs.getLong("mbr_ul_bps"));
        m.put("mbrDlBps", rs.getLong("mbr_dl_bps"));
        m.put("gbrUlBps", rs.getLong("gbr_ul_bps"));
        m.put("gbrDlBps", rs.getLong("gbr_dl_bps"));
        m.put("ratingGroup", (Integer) rs.getObject("rating_group"));
        m.put("serviceId", rs.getString("service_id"));
        m.put("flowDescription", flowDesc(rs.getString("flow_desc_json")));
        m.put("gatingOpen", rs.getBoolean("gating_open"));
        return m;
    }

    /** First string element of the stored JSON array (the pilot keeps one flow). */
    static String flowDesc(String json) {
        if (json == null || json.isBlank()) {
            return "";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1) : json.trim();
    }
}
