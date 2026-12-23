package et.elisa.ims.hss;

import jakarta.annotation.PostConstruct;
import et.elisa.bootstrap.StartupOrder;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import javax.sql.DataSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Postgres store of {@link ScscfRoute} (table {@code ims_cx_scscf_route}, V12).
 * Durable on purpose: a restarted S-CSCF or HSS node must still know the
 * S-CSCF name stored at the last MAR (TS 29.228 §6.3.1 step 5) and its
 * Origin-Host route (§8.1.1).
 */
@Startup(StartupOrder.BEFORE_BOOTSTRAP)
@ApplicationScoped
public class JdbcScscfRouteStore implements ScscfRouteStore {

    private static final Logger LOG = LogManager.getLogger(JdbcScscfRouteStore.class);

    /** Upsert one route: a changed registration replaces name and route. */
    static final String UPSERT = """
            INSERT INTO ims_cx_scscf_route (impi, impu, scscf_name, origin_host, origin_realm, updated_at)
            VALUES (?, ?, ?, ?, ?, now())
            ON CONFLICT (impi, impu) DO UPDATE SET
              scscf_name = EXCLUDED.scscf_name,
              origin_host = EXCLUDED.origin_host,
              origin_realm = EXCLUDED.origin_realm,
              updated_at = now()
            """;

    static final String SELECT = """
            SELECT scscf_name, origin_host, origin_realm
              FROM ims_cx_scscf_route WHERE impi = ? AND impu = ?
            """;

    /** Most recent route of the private identity (any IMPU of its implicit set). */
    static final String SELECT_BY_IMPI = """
            SELECT scscf_name, origin_host, origin_realm
              FROM ims_cx_scscf_route WHERE impi = ? ORDER BY updated_at DESC LIMIT 1
            """;

    static final String DELETE = "DELETE FROM ims_cx_scscf_route WHERE impi = ? AND impu = ?";

    private final DataSource ds;

    @Inject
    public JdbcScscfRouteStore(DataSource ds) {
        this.ds = ds;
    }

    @PostConstruct
    void start() {
        LOG.info("ScscfRouteStore ready (durable, ims_cx_scscf_route)");
    }

    @Override
    public void save(String impi, String impu, ScscfRoute route) {
        if (impi == null || impi.isBlank() || route == null || route.scscfName() == null) {
            return;
        }
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(UPSERT)) {
            ps.setString(1, key(impi));
            ps.setString(2, key(impu));
            ps.setString(3, route.scscfName());
            ps.setString(4, route.originHost());
            ps.setString(5, route.originRealm());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("scscf route save", e);
        }
    }

    @Override
    public Optional<ScscfRoute> find(String impi, String impu) {
        if (impi == null || impi.isBlank()) {
            return Optional.empty();
        }
        return query(SELECT, key(impi), key(impu));
    }

    @Override
    public Optional<ScscfRoute> findByImpi(String impi) {
        if (impi == null || impi.isBlank()) {
            return Optional.empty();
        }
        return query(SELECT_BY_IMPI, key(impi));
    }

    private Optional<ScscfRoute> query(String sql, String... params) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new ScscfRoute(rs.getString("scscf_name"),
                        rs.getString("origin_host"), rs.getString("origin_realm")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("scscf route find", e);
        }
    }

    @Override
    public void clear(String impi, String impu) {
        if (impi == null || impi.isBlank()) {
            return;
        }
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(DELETE)) {
            ps.setString(1, key(impi));
            ps.setString(2, key(impu));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("scscf route clear", e);
        }
    }

    /** Identity key: trimmed, no {@code sip:} prefix, lower case; a missing IMPU is the empty key. */
    static String key(String identity) {
        if (identity == null) {
            return "";
        }
        String s = identity.trim();
        if (s.regionMatches(true, 0, "sip:", 0, 4)) {
            s = s.substring(4);
        }
        return s.toLowerCase(java.util.Locale.ROOT);
    }
}
