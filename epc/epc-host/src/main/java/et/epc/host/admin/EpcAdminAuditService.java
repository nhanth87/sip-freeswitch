package et.epc.host.admin;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Append-only audit of every EPC admin write ({@code epc_admin_audit}).
 *
 * <p>Rows carry time, actor, action, target, result and the changed fields as
 * JSON with secrets redacted (Ki / OPc / AMF never leave the secret store).
 * A write that cannot append its audit row is refused: the insert runs on the
 * caller's transaction ({@link #write(Connection, String, String, String, String, Map)})
 * and a failure propagates as {@link SQLException} so the action rolls back.</p>
 */
@ApplicationScoped
public class EpcAdminAuditService {

    private static final Logger LOG = LogManager.getLogger(EpcAdminAuditService.class);

    static final String INSERT_AUDIT = """
            INSERT INTO epc_admin_audit (actor, action, target, result, changed_fields)
            VALUES (?,?,?,?,?)
            """;

    static final String SELECT_AUDIT = """
            SELECT id, time, actor, action, target, result, changed_fields
              FROM epc_admin_audit
             ORDER BY time DESC, id DESC
             LIMIT ? OFFSET ?
            """;

    static final String COUNT_AUDIT = "SELECT count(*) FROM epc_admin_audit";

    private final javax.sql.DataSource ds;
    private final int pageCap;

    @Inject
    public EpcAdminAuditService(
            @io.quarkus.agroal.DataSource("epc") javax.sql.DataSource ds,
            @ConfigProperty(name = "epc.admin.page.max", defaultValue = "200") int pageCap) {
        this.ds = Objects.requireNonNull(ds);
        this.pageCap = pageCap < 1 ? 200 : pageCap;
    }

    /** Test seam: a DataSource directly, default page cap. */
    public EpcAdminAuditService(javax.sql.DataSource ds) {
        this(ds, 200);
    }

    /**
     * Append one audit row on the caller's connection/transaction. Any failure
     * is rethrown so the caller refuses (rolls back) the action.
     */
    public void write(Connection c, String actor, String action, String target, String result,
                      Map<String, Object> changedFields) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(INSERT_AUDIT)) {
            ps.setString(1, actor == null ? "" : actor);
            ps.setString(2, action);
            ps.setString(3, target);
            ps.setString(4, result);
            ps.setString(5, redact(changedFields));
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.error("audit row refused: action={} target={} reason={}", action, target, e.toString());
            throw new SQLException("audit row cannot be written: " + e.getMessage(), e);
        }
    }

    /** Append one audit row on its own connection; throws when it cannot be written. */
    public void write(String actor, String action, String target, String result,
                      Map<String, Object> changedFields) {
        try (Connection c = ds.getConnection()) {
            write(c, actor, action, target, result, changedFields);
        } catch (SQLException e) {
            throw new IllegalStateException("audit row cannot be written: " + e.getMessage(), e);
        }
    }

    /** Paged audit list, newest first: {@code {items, limit, offset, total}}. */
    public Map<String, Object> list(Integer requestedLimit, Integer requestedOffset) {
        int limit = requestedLimit == null ? 20 : requestedLimit;
        int offset = requestedOffset == null ? 0 : requestedOffset;
        if (limit < 1) {
            limit = 20;
        }
        if (limit > pageCap) {
            limit = pageCap;
        }
        if (offset < 0) {
            offset = 0;
        }
        long total;
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(COUNT_AUDIT);
             ResultSet rs = ps.executeQuery()) {
            total = rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new IllegalStateException("audit count", e);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SELECT_AUDIT)) {
            ps.setInt(1, limit);
            ps.setInt(2, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getLong("id"));
                    Timestamp t = rs.getTimestamp("time");
                    row.put("time", t == null ? null : t.toInstant().toString());
                    row.put("actor", rs.getString("actor"));
                    row.put("action", rs.getString("action"));
                    row.put("target", rs.getString("target"));
                    row.put("result", rs.getString("result"));
                    row.put("changedFields", rs.getString("changed_fields"));
                    items.add(row);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("audit list", e);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("limit", limit);
        out.put("offset", offset);
        out.put("total", total);
        return out;
    }

    /**
     * JSON of the changed fields with secret-looking keys replaced by
     * {@code ***redacted***}. Ki / OPc / AMF are never persisted or logged.
     */
    static String redact(Map<String, Object> changedFields) {
        if (changedFields == null || changedFields.isEmpty()) {
            return "{}";
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : changedFields.entrySet()) {
            String k = e.getKey();
            String lower = k == null ? "" : k.toLowerCase(Locale.ROOT);
            boolean secret = lower.equals("ki") || lower.equals("opc") || lower.equals("amf")
                    || lower.equals("key_ref") || lower.equals("password")
                    || lower.contains("secret");
            safe.put(k, secret ? "***redacted***" : e.getValue());
        }
        return EpcAdminJson.write(safe);
    }
}
