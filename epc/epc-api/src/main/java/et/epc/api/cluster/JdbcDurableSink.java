package et.epc.api.cluster;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Postgres durable session checkpoint sink. Off-hot-path only — GTP receive
 * loops must never call this synchronously. The table columns mirror
 * {@link SessionCheckpoint} one-to-one; {@code session_id} is role-namespaced
 * ({@code sgw|imsi/ebi}, one row per PDN connection, TS 29.274 §7.2.1).
 */
public final class JdbcDurableSink implements DurableSink {

    // Package-private so cluster tests can assert the SQL stays PostgreSQL.
    static final String SQL_UPSERT = """
            INSERT INTO epc_session_checkpoint (
              session_id, role, imsi, apn, ebi, owner_node_id, generation,
              ue_ipv4, sgw_s1u_key, sgw_s5u_key, pgw_s5u_key, charging_id,
              pfcp_seid_hex, s11c_teid, pfcp_seid,
              mme_s11_key, sgw_s5c_key, pgw_s5c_key, pgwc_peer, s5c_teid, arp)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (session_id) DO UPDATE SET
              role = EXCLUDED.role,
              imsi = EXCLUDED.imsi,
              apn = EXCLUDED.apn,
              ebi = EXCLUDED.ebi,
              owner_node_id = EXCLUDED.owner_node_id,
              generation = EXCLUDED.generation,
              ue_ipv4 = EXCLUDED.ue_ipv4,
              sgw_s1u_key = EXCLUDED.sgw_s1u_key,
              sgw_s5u_key = EXCLUDED.sgw_s5u_key,
              pgw_s5u_key = EXCLUDED.pgw_s5u_key,
              charging_id = EXCLUDED.charging_id,
              pfcp_seid_hex = EXCLUDED.pfcp_seid_hex,
              s11c_teid = EXCLUDED.s11c_teid,
              pfcp_seid = EXCLUDED.pfcp_seid,
              mme_s11_key = EXCLUDED.mme_s11_key,
              sgw_s5c_key = EXCLUDED.sgw_s5c_key,
              pgw_s5c_key = EXCLUDED.pgw_s5c_key,
              pgwc_peer = EXCLUDED.pgwc_peer,
              s5c_teid = EXCLUDED.s5c_teid,
              arp = EXCLUDED.arp
            """;

    static final String SQL_DELETE = """
            DELETE FROM epc_session_checkpoint WHERE session_id = ?
            """;

    private final DataSource ds;

    public JdbcDurableSink(DataSource ds) {
        this.ds = Objects.requireNonNull(ds);
    }

    private static final String COLUMNS = """
            session_id, role, imsi, apn, ebi, owner_node_id, generation,
                   ue_ipv4, sgw_s1u_key, sgw_s5u_key, pgw_s5u_key, charging_id,
                   pfcp_seid_hex, s11c_teid, pfcp_seid,
                   mme_s11_key, sgw_s5c_key, pgw_s5c_key, pgwc_peer, s5c_teid, arp
            """;

    // NB: plain concatenation, not a text block ending in "SELECT """ — the text block
    // strips the trailing space, producing "SELECTsession_id" (Postgres syntax error,
    // found on the wire 2026-12-19; the stub-DataSource unit test cannot see it).
    static final String SQL_LOAD =
            "SELECT " + COLUMNS + " FROM epc_session_checkpoint WHERE session_id = ?";

    static final String SQL_LOAD_BY_OWNER =
            "SELECT " + COLUMNS + " FROM epc_session_checkpoint WHERE owner_node_id = ? ORDER BY session_id";

    static final String SQL_FIND_BY_S11C_TEID =
            "SELECT " + COLUMNS + " FROM epc_session_checkpoint WHERE s11c_teid = ? AND role = 'sgw' ORDER BY session_id";

    static final String SQL_FIND_BY_S5C_TEID =
            "SELECT " + COLUMNS + " FROM epc_session_checkpoint WHERE s5c_teid = ? AND role = 'pgw' LIMIT 1";

    static final String SQL_FIND_BY_IMSI =
            "SELECT " + COLUMNS + " FROM epc_session_checkpoint WHERE imsi = ? AND role = ? ORDER BY session_id LIMIT 1";

    static final String SQL_FIND_BY_PFCP_SEID =
            "SELECT " + COLUMNS + " FROM epc_session_checkpoint WHERE pfcp_seid = ? AND role = ? LIMIT 1";

    @Override
    public void checkpoint(SessionCheckpoint session) {
        Objects.requireNonNull(session);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(SQL_UPSERT)) {
            ps.setString(1, session.sessionId());
            ps.setString(2, session.role());
            ps.setString(3, session.imsiDigits());
            ps.setString(4, session.apn());
            ps.setInt(5, session.ebi());
            ps.setString(6, session.ownerNodeId());
            ps.setLong(7, session.generation());
            ps.setString(8, session.ueIpv4());
            ps.setString(9, session.sgwS1uKey());
            ps.setString(10, session.sgwS5uKey());
            ps.setString(11, session.pgwS5uKey());
            ps.setLong(12, session.chargingId());
            ps.setString(13, session.pfcpSeidHex());
            ps.setInt(14, session.s11cTeid());
            ps.setLong(15, session.pfcpSeid());
            ps.setString(16, session.mmeS11Key());
            ps.setString(17, session.sgwS5cKey());
            ps.setString(18, session.pgwS5cKey());
            ps.setString(19, session.pgwcPeer());
            ps.setInt(20, session.s5cTeid());
            ps.setInt(21, session.arp());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("epc session checkpoint upsert", e);
        }
    }

    @Override
    public void forget(String sessionId) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(SQL_DELETE)) {
            ps.setString(1, sessionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("epc session checkpoint forget", e);
        }
    }

    @Override
    public Optional<SessionCheckpoint> load(String sessionId) {
        return one(SQL_LOAD, sessionId);
    }

    @Override
    public List<SessionCheckpoint> loadByOwner(String nodeId) {
        return many(SQL_LOAD_BY_OWNER, nodeId);
    }

    @Override
    public List<SessionCheckpoint> findAllByS11cTeid(int s11cTeid) {
        return many(SQL_FIND_BY_S11C_TEID, s11cTeid);
    }

    @Override
    public Optional<SessionCheckpoint> findByS11cTeid(int s11cTeid) {
        List<SessionCheckpoint> all = findAllByS11cTeid(s11cTeid);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    @Override
    public Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        return one(SQL_FIND_BY_S5C_TEID, s5cTeid);
    }

    @Override
    public Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        List<SessionCheckpoint> rows = many(SQL_FIND_BY_IMSI, imsiDigits, role);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        List<SessionCheckpoint> rows = many(SQL_FIND_BY_PFCP_SEID, pfcpSeid, role);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private Optional<SessionCheckpoint> one(String sql, Object param) {
        List<SessionCheckpoint> rows = many(sql, param);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private List<SessionCheckpoint> many(String sql, Object... params) {
        List<SessionCheckpoint> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("epc session checkpoint query", e);
        }
    }

    private static SessionCheckpoint map(ResultSet rs) throws SQLException {
        return new SessionCheckpoint(
                rs.getString("session_id"),
                rs.getString("role"),
                rs.getString("imsi"),
                rs.getString("apn"),
                rs.getInt("ebi"),
                rs.getString("owner_node_id"),
                rs.getLong("generation"),
                rs.getString("ue_ipv4"),
                rs.getString("sgw_s1u_key"),
                rs.getString("sgw_s5u_key"),
                rs.getString("pgw_s5u_key"),
                rs.getLong("charging_id"),
                rs.getString("pfcp_seid_hex"),
                rs.getInt("s11c_teid"),
                rs.getLong("pfcp_seid"),
                rs.getString("mme_s11_key"),
                rs.getString("sgw_s5c_key"),
                rs.getString("pgw_s5c_key"),
                rs.getString("pgwc_peer"),
                rs.getInt("s5c_teid"),
                // Rows written before the ARP column existed read 0 = not known; the
                // DDN then leaves the conditional ARP IE out instead of failing.
                rs.getInt("arp"));
    }
}
