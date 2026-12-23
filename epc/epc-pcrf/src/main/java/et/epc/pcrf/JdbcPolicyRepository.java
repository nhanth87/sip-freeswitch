package et.epc.pcrf;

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
 * Postgres durable PCRF store. {@code epc_pcc_rule} is the rule catalog (APN
 * scoped); {@code epc_ipcan_session} holds the per-session decision snapshot.
 * {@code flow_desc_json} is a JSON array; the pilot reads the first element.
 */
public final class JdbcPolicyRepository implements PolicyRepository {

    // Package-private so tests can assert the SQL stays PostgreSQL.
    static final String SQL_LOAD_RULES = """
            SELECT name, qci, arp_priority, preempt_cap, preempt_vuln,
                   mbr_ul_bps, mbr_dl_bps, gbr_ul_bps, gbr_dl_bps,
                   rating_group, service_id, flow_desc_json, gating_open
              FROM epc_pcc_rule
             WHERE apn = ?
             ORDER BY name
            """;

    static final String SQL_UPSERT_SESSION = """
            INSERT INTO epc_ipcan_session (
              session_id, imsi, apn, ue_ipv4, charging_id, decision_json)
            VALUES (?,?,?,?,?,?)
            ON CONFLICT (session_id) DO UPDATE SET
              imsi = EXCLUDED.imsi,
              apn = EXCLUDED.apn,
              ue_ipv4 = EXCLUDED.ue_ipv4,
              charging_id = EXCLUDED.charging_id,
              decision_json = EXCLUDED.decision_json,
              updated_at = now()
            """;

    // Active Gx sessions for an admin policy change → RAR fan-out (Phase C3).
    static final String SQL_IPCAN_SESSION_IDS = """
            SELECT session_id
              FROM epc_ipcan_session
             WHERE imsi = ? AND apn = ?
             ORDER BY updated_at DESC
            """;

    static final String SQL_UPSERT_RULE = """
            INSERT INTO epc_pcc_rule (
              name, apn, qci, arp_priority, preempt_cap, preempt_vuln,
              mbr_ul_bps, mbr_dl_bps, gbr_ul_bps, gbr_dl_bps,
              rating_group, service_id, flow_desc_json, gating_open)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (apn, name) DO UPDATE SET
              qci = EXCLUDED.qci,
              arp_priority = EXCLUDED.arp_priority,
              preempt_cap = EXCLUDED.preempt_cap,
              preempt_vuln = EXCLUDED.preempt_vuln,
              mbr_ul_bps = EXCLUDED.mbr_ul_bps,
              mbr_dl_bps = EXCLUDED.mbr_dl_bps,
              gbr_ul_bps = EXCLUDED.gbr_ul_bps,
              gbr_dl_bps = EXCLUDED.gbr_dl_bps,
              rating_group = EXCLUDED.rating_group,
              service_id = EXCLUDED.service_id,
              flow_desc_json = EXCLUDED.flow_desc_json,
              gating_open = EXCLUDED.gating_open
            """;

    static final String SQL_IMSIS_ON_APN = """
            SELECT DISTINCT imsi FROM epc_ipcan_session WHERE apn = ?
            """;

    static final String SQL_DELETE_IPCAN = """
            DELETE FROM epc_ipcan_session WHERE session_id = ?
            """;

    // --- Rx / Gx push state shared by every PCRF node (TS 29.214, TS 29.212) ---

    static final String SQL_UPSERT_SESSION_FULL = """
            INSERT INTO epc_ipcan_session (
              session_id, imsi, apn, ue_ipv4, ue_ipv6_prefix, charging_id, decision_json,
              origin_host, origin_realm, ipcan_type, rat_type, an_charging_identifier)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (session_id) DO UPDATE SET
              imsi = EXCLUDED.imsi,
              apn = EXCLUDED.apn,
              ue_ipv4 = EXCLUDED.ue_ipv4,
              ue_ipv6_prefix = COALESCE(EXCLUDED.ue_ipv6_prefix, epc_ipcan_session.ue_ipv6_prefix),
              -- A CCR-U may omit the charging id; zero is the "none" sentinel, never a reason
              -- to forget the identifier already bound to the IP-CAN session.
              charging_id = CASE WHEN EXCLUDED.charging_id <> 0
                                 THEN EXCLUDED.charging_id ELSE epc_ipcan_session.charging_id END,
              decision_json = EXCLUDED.decision_json,
              origin_host = COALESCE(EXCLUDED.origin_host, epc_ipcan_session.origin_host),
              origin_realm = COALESCE(EXCLUDED.origin_realm, epc_ipcan_session.origin_realm),
              ipcan_type = COALESCE(EXCLUDED.ipcan_type, epc_ipcan_session.ipcan_type),
              rat_type = COALESCE(EXCLUDED.rat_type, epc_ipcan_session.rat_type),
              -- Same rule for the Access-Network-Charging-Identifier-Gx (TS 29.212 §5.3.22).
              an_charging_identifier = COALESCE(EXCLUDED.an_charging_identifier,
                                                epc_ipcan_session.an_charging_identifier),
              updated_at = now()
            """;

    static final String SQL_SELECT_IPCAN = """
            SELECT session_id, imsi, apn, ue_ipv4, ue_ipv6_prefix, charging_id, decision_json,
                   origin_host, origin_realm, ipcan_type, rat_type, an_charging_identifier
              FROM epc_ipcan_session
            """;

    static final String SQL_FIND_IPCAN_BY_IP = SQL_SELECT_IPCAN
            + " WHERE ue_ipv4 = ? ORDER BY updated_at DESC";
    static final String SQL_FIND_IPCAN_BY_IPV6 = SQL_SELECT_IPCAN
            + " WHERE ue_ipv6_prefix IS NOT NULL AND ? <> '' ORDER BY updated_at DESC";
    static final String SQL_FIND_IPCAN_BY_ID = SQL_SELECT_IPCAN + " WHERE session_id = ?";

    static final String SQL_UPSERT_AF_SESSION = """
            INSERT INTO epc_pcrf_af_session (
              af_session_id, ipcan_session_id, rule_name, state, ue_ipv4, ue_ipv6_prefix,
              af_origin_host, af_origin_realm, pcef_origin_host, pcef_origin_realm,
              ipcan_type, rat_type, specific_actions, remove_rule_names, operation_id,
              pending_hop_by_hop, pending_end_to_end, aaa_result)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (af_session_id) DO UPDATE SET
              ipcan_session_id = EXCLUDED.ipcan_session_id,
              rule_name = EXCLUDED.rule_name,
              state = EXCLUDED.state,
              ue_ipv4 = EXCLUDED.ue_ipv4,
              ue_ipv6_prefix = EXCLUDED.ue_ipv6_prefix,
              af_origin_host = EXCLUDED.af_origin_host,
              af_origin_realm = EXCLUDED.af_origin_realm,
              pcef_origin_host = EXCLUDED.pcef_origin_host,
              pcef_origin_realm = EXCLUDED.pcef_origin_realm,
              ipcan_type = EXCLUDED.ipcan_type,
              rat_type = EXCLUDED.rat_type,
              specific_actions = EXCLUDED.specific_actions,
              remove_rule_names = EXCLUDED.remove_rule_names,
              operation_id = EXCLUDED.operation_id,
              pending_hop_by_hop = EXCLUDED.pending_hop_by_hop,
              pending_end_to_end = EXCLUDED.pending_end_to_end,
              aaa_result = EXCLUDED.aaa_result,
              updated_at = now()
            """;

    static final String SQL_SELECT_AF_SESSION = """
            SELECT af_session_id, ipcan_session_id, ue_ipv4, ue_ipv6_prefix, af_origin_host, af_origin_realm,
                   pcef_origin_host, pcef_origin_realm, ipcan_type, rat_type, specific_actions,
                   remove_rule_names, state, operation_id, pending_hop_by_hop,
                   pending_end_to_end, aaa_result
              FROM epc_pcrf_af_session
            """;

    static final String SQL_FIND_AF_SESSION = SQL_SELECT_AF_SESSION + " WHERE af_session_id = ?";

    static final String SQL_FIND_AF_BY_IPCAN = SQL_SELECT_AF_SESSION
            + " WHERE ipcan_session_id = ? ORDER BY updated_at, af_session_id";

    static final String SQL_DELETE_AF_RULES = """
            DELETE FROM epc_pcrf_af_rule WHERE af_session_id = ?
            """;

    static final String SQL_INSERT_AF_RULE = """
            INSERT INTO epc_pcrf_af_rule (
              af_session_id, ordinal, media_component, flow_number, rtcp, name, qci,
              arp_priority, preempt_cap, preempt_vuln, mbr_ul_bps, mbr_dl_bps,
              gbr_ul_bps, gbr_dl_bps, flow_status, flows, content_version)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;

    static final String SQL_FIND_AF_RULES = """
            SELECT ordinal, media_component, flow_number, rtcp, name, qci, arp_priority,
                   preempt_cap, preempt_vuln, mbr_ul_bps, mbr_dl_bps, gbr_ul_bps,
                   gbr_dl_bps, flow_status, flows, content_version
              FROM epc_pcrf_af_rule
             WHERE af_session_id = ?
             ORDER BY ordinal
            """;

    static final String SQL_NEXT_RAR_CANDIDATE = """
            SELECT s.af_session_id
              FROM epc_pcrf_af_session s
             WHERE s.ipcan_session_id = ?
               AND s.state IN ('PENDING_INSTALL', 'PENDING_REMOVE')
               AND NOT EXISTS (SELECT 1 FROM epc_pcrf_gx_rar r
                                WHERE r.af_session_id = s.af_session_id)
             ORDER BY s.updated_at, s.af_session_id
             LIMIT 1
            """;

    static final String SQL_START_RAR = """
            INSERT INTO epc_pcrf_gx_rar (ipcan_session_id, af_session_id, operation_id, purpose)
            VALUES (?,?,?,?)
            ON CONFLICT (ipcan_session_id) DO NOTHING
            """;

    static final String SQL_FIND_RAR = """
            SELECT af_session_id, operation_id, purpose
              FROM epc_pcrf_gx_rar WHERE ipcan_session_id = ?
            """;

    static final String SQL_COMPLETE_RAR = """
            DELETE FROM epc_pcrf_gx_rar
             WHERE ipcan_session_id = ? AND operation_id = ?
            RETURNING af_session_id
            """;

    static final String SQL_UPDATE_AF_OUTCOME = """
            UPDATE epc_pcrf_af_session
               SET state = ?, aaa_result = ?, updated_at = now()
             WHERE af_session_id = ? AND operation_id = ?
            """;

    static final String SQL_MARK_AF_NOTIFIED = """
            UPDATE epc_pcrf_af_session
               SET state = 'FAILED', updated_at = now()
             WHERE af_session_id = ? AND operation_id = ? AND state = 'PENDING_NOTIFICATION'
            """;

    static final String SQL_DELETE_RAR = """
            DELETE FROM epc_pcrf_gx_rar WHERE ipcan_session_id = ?
            """;

    static final String SQL_DELETE_RX_RARS_BY_IPCAN = """
            DELETE FROM epc_pcrf_rx_rar
             WHERE af_session_id IN (
                   SELECT af_session_id FROM epc_pcrf_af_session WHERE ipcan_session_id = ?)
            """;

    static final String SQL_START_RX_RAR = """
            INSERT INTO epc_pcrf_rx_rar (af_session_id, operation_id)
            VALUES (?,?) ON CONFLICT (af_session_id) DO NOTHING
            """;

    static final String SQL_FIND_RX_RAR = """
            SELECT operation_id FROM epc_pcrf_rx_rar WHERE af_session_id = ?
            """;

    static final String SQL_CLAIM_RX_RAR = """
            DELETE FROM epc_pcrf_rx_rar WHERE af_session_id = ? AND operation_id = ?
            RETURNING af_session_id
            """;

    static final String SQL_DELETE_AF_RULES_BY_IPCAN = """
            DELETE FROM epc_pcrf_af_rule
             WHERE af_session_id IN (
                   SELECT af_session_id FROM epc_pcrf_af_session WHERE ipcan_session_id = ?)
            """;

    static final String SQL_DELETE_AF_BY_IPCAN = """
            DELETE FROM epc_pcrf_af_session WHERE ipcan_session_id = ?
            """;

    private final DataSource ds;

    public JdbcPolicyRepository(DataSource ds) {
        this.ds = Objects.requireNonNull(ds);
    }

    @Override
    public List<PccRule> loadRules(String imsi, String apn) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        List<PccRule> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_LOAD_RULES)) {
            ps.setString(1, apn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRule(rs));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf rule load", e);
        }
    }

    @Override
    public void upsertIpCanSession(String sessionId, String imsi, String apn,
                                   String ueIpv4, long chargingId, String decisionJson) {
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_UPSERT_SESSION)) {
            ps.setString(1, sessionId);
            ps.setString(2, imsi);
            ps.setString(3, apn);
            ps.setString(4, ueIpv4);
            ps.setLong(5, chargingId);
            ps.setString(6, decisionJson);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf ip-can session upsert", e);
        }
    }

    @Override
    public List<String> ipCanSessionIds(String imsi, String apn) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_IPCAN_SESSION_IDS)) {
            ps.setString(1, imsi);
            ps.setString(2, apn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString("session_id"));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf ip-can session lookup", e);
        }
    }

    @Override
    public void upsertRule(String apn, PccRule r) {
        Objects.requireNonNull(apn);
        Objects.requireNonNull(r);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_UPSERT_RULE)) {
            ps.setString(1, r.name());
            ps.setString(2, apn);
            ps.setInt(3, r.qci());
            ps.setInt(4, r.arpPriority());
            ps.setBoolean(5, r.preemptionCapable());
            ps.setBoolean(6, r.preemptionVulnerable());
            ps.setLong(7, r.mbrUlBps());
            ps.setLong(8, r.mbrDlBps());
            ps.setLong(9, r.gbrUlBps());
            ps.setLong(10, r.gbrDlBps());
            if (r.ratingGroup() == null) {
                ps.setNull(11, java.sql.Types.INTEGER);
            } else {
                ps.setInt(11, r.ratingGroup());
            }
            ps.setString(12, r.serviceId());
            ps.setString(13, r.flowDescription() == null ? "[]" : r.flowDescription());
            ps.setBoolean(14, r.gatingOpen());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf rule upsert", e);
        }
    }

    @Override
    public List<String> imsisWithSessions(String apn) {
        Objects.requireNonNull(apn);
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_IMSIS_ON_APN)) {
            ps.setString(1, apn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString("imsi"));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf imsi-on-apn lookup", e);
        }
    }

    private static PccRule mapRule(ResultSet rs) throws SQLException {
        return new PccRule(
                rs.getString("name"),
                rs.getInt("qci"),
                rs.getInt("arp_priority"),
                rs.getBoolean("preempt_cap"),
                rs.getBoolean("preempt_vuln"),
                rs.getLong("mbr_ul_bps"),
                rs.getLong("mbr_dl_bps"),
                rs.getLong("gbr_ul_bps"),
                rs.getLong("gbr_dl_bps"),
                nullableInt(rs, "rating_group"),
                rs.getString("service_id"),
                firstFlow(rs.getString("flow_desc_json")),
                rs.getBoolean("gating_open"));
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }

    // "[\"permit out ip from any to any\"]" -> first JSON string token.
    static String firstFlow(String json) {
        if (json == null) {
            return "";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        if (m.find()) {
            return m.group(1);
        }
        return json.trim().isEmpty() ? "" : json.trim();
    }

    @Override
    public void deleteIpCanSession(String sessionId) {
        try (java.sql.Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                update(c, SQL_DELETE_RAR, sessionId);
                update(c, SQL_DELETE_RX_RARS_BY_IPCAN, sessionId);
                update(c, SQL_DELETE_AF_RULES_BY_IPCAN, sessionId);
                update(c, SQL_DELETE_AF_BY_IPCAN, sessionId);
                update(c, SQL_DELETE_IPCAN, sessionId);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("epc ipcan session delete", e);
        }
    }

    // --- Rx and Gx push state (TS 29.214 §4.4, TS 29.212 §5.6.4) -----------

    @Override
    public void upsertIpCanSession(IpCanSession session) {
        Objects.requireNonNull(session);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_UPSERT_SESSION_FULL)) {
            ps.setString(1, session.sessionId());
            ps.setString(2, session.imsi());
            ps.setString(3, session.apn());
            ps.setString(4, session.ueIpv4());
            ps.setString(5, session.ueIpv6Prefix());
            ps.setLong(6, session.chargingId());
            ps.setString(7, session.decisionJson());
            ps.setString(8, session.originHost());
            ps.setString(9, session.originRealm());
            setNullableLong(ps, 10, session.ipCanType());
            setNullableLong(ps, 11, session.ratType());
            ps.setString(12, session.anChargingIdentifier());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf ip-can session upsert", e);
        }
    }

    @Override
    public Optional<IpCanSession> findIpCanSessionByUeIpv4(String ueIpv4) {
        if (ueIpv4 == null) {
            return Optional.empty();
        }
        List<IpCanSession> found = ipCanSessions(SQL_FIND_IPCAN_BY_IP, ueIpv4);
        // Exactly one canonical binding; ambiguous or absent is empty (TS 29.213 binding).
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    @Override
    public Optional<IpCanSession> findIpCanSessionByUeIpv6(String ueIpv6) {
        if (ueIpv6 == null) {
            return Optional.empty();
        }
        List<IpCanSession> found = ipCanSessions(SQL_FIND_IPCAN_BY_IPV6, ueIpv6).stream()
                .filter(s -> Ipv6Prefix.contains(s.ueIpv6Prefix(), ueIpv6))
                .toList();
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    @Override
    public Optional<IpCanSession> findIpCanSession(String sessionId) {
        List<IpCanSession> found = ipCanSessions(SQL_FIND_IPCAN_BY_ID, sessionId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.getFirst());
    }

    private List<IpCanSession> ipCanSessions(String sql, String key) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                List<IpCanSession> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new IpCanSession(rs.getString("session_id"), rs.getString("imsi"),
                            rs.getString("apn"), rs.getString("ue_ipv4"),
                            rs.getString("ue_ipv6_prefix"), rs.getLong("charging_id"),
                            rs.getString("decision_json"), rs.getString("origin_host"),
                            rs.getString("origin_realm"), nullableLong(rs, "ipcan_type"),
                            nullableLong(rs, "rat_type"),
                            rs.getString("an_charging_identifier")));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf ip-can session lookup", e);
        }
    }

    @Override
    public boolean supportsRxSessions() {
        return true;
    }

    @Override
    public void saveAfSession(RxAfSession session) {
        Objects.requireNonNull(session);
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement(SQL_UPSERT_AF_SESSION)) {
                    ps.setString(1, session.afSessionId());
                    ps.setString(2, session.ipCanSessionId());
                    ps.setString(3, session.rules().isEmpty() ? null : session.rules().getFirst().name());
                    ps.setString(4, session.state().name());
                    ps.setString(5, session.ueIpv4());
                    ps.setString(6, session.ueIpv6Prefix());
                    ps.setString(7, session.afOriginHost());
                    ps.setString(8, session.afOriginRealm());
                    ps.setString(9, session.pcefOriginHost());
                    ps.setString(10, session.pcefOriginRealm());
                    setNullableLong(ps, 11, session.ipCanType());
                    setNullableLong(ps, 12, session.ratType());
                    ps.setString(13, joinLongs(session.specificActions()));
                    ps.setString(14, String.join("\n", session.removeRuleNames()));
                    ps.setString(15, session.operationId());
                    setNullableLong(ps, 16, session.pendingHopByHopId());
                    setNullableLong(ps, 17, session.pendingEndToEndId());
                    setNullableLong(ps, 18, session.aaaResult());
                    ps.executeUpdate();
                }
                update(c, SQL_DELETE_AF_RULES, session.afSessionId());
                int ordinal = 0;
                for (RxPccRule rule : session.rules()) {
                    try (PreparedStatement ps = c.prepareStatement(SQL_INSERT_AF_RULE)) {
                        ps.setString(1, session.afSessionId());
                        ps.setInt(2, ordinal++);
                        ps.setLong(3, rule.mediaComponentNumber());
                        ps.setLong(4, rule.flowNumber());
                        ps.setBoolean(5, rule.rtcp());
                        ps.setString(6, rule.name());
                        ps.setInt(7, rule.qci());
                        ps.setInt(8, rule.arpPriority());
                        ps.setBoolean(9, rule.preemptionCapable());
                        ps.setBoolean(10, rule.preemptionVulnerable());
                        ps.setLong(11, rule.mbrUlBps());
                        ps.setLong(12, rule.mbrDlBps());
                        ps.setLong(13, rule.gbrUlBps());
                        ps.setLong(14, rule.gbrDlBps());
                        ps.setLong(15, rule.flowStatus());
                        ps.setString(16, encodeFlows(rule.flows()));
                        setNullableLong(ps, 17, rule.contentVersion());
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf AF session save", e);
        }
    }

    @Override
    public Optional<RxAfSession> findAfSession(String afSessionId) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_FIND_AF_SESSION)) {
            ps.setString(1, afSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                RxAfSession session = new RxAfSession(rs.getString("af_session_id"),
                        rs.getString("ipcan_session_id"), rs.getString("ue_ipv4"),
                        rs.getString("ue_ipv6_prefix"),
                        rs.getString("af_origin_host"), rs.getString("af_origin_realm"),
                        rs.getString("pcef_origin_host"), rs.getString("pcef_origin_realm"),
                        nullableLong(rs, "ipcan_type"), nullableLong(rs, "rat_type"),
                        splitLongs(rs.getString("specific_actions")),
                        List.of(),
                        splitLines(rs.getString("remove_rule_names")),
                        RxAfSession.State.valueOf(rs.getString("state")),
                        rs.getString("operation_id"),
                        nullableLong(rs, "pending_hop_by_hop"),
                        nullableLong(rs, "pending_end_to_end"),
                        nullableLong(rs, "aaa_result"));
                return Optional.of(withRules(c, session));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf AF session lookup", e);
        }
    }

    private RxAfSession withRules(Connection c, RxAfSession session) throws SQLException {
        List<RxPccRule> rules = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SQL_FIND_AF_RULES)) {
            ps.setString(1, session.afSessionId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rules.add(new RxPccRule(rs.getLong("media_component"),
                            rs.getLong("flow_number"), rs.getBoolean("rtcp"),
                            rs.getString("name"), rs.getInt("qci"), rs.getInt("arp_priority"),
                            rs.getBoolean("preempt_cap"), rs.getBoolean("preempt_vuln"),
                            rs.getLong("mbr_ul_bps"), rs.getLong("mbr_dl_bps"),
                            rs.getLong("gbr_ul_bps"), rs.getLong("gbr_dl_bps"),
                            rs.getLong("flow_status"), decodeFlows(rs.getString("flows")),
                            nullableLong(rs, "content_version")));
                }
            }
        }
        return new RxAfSession(session.afSessionId(), session.ipCanSessionId(),
                session.ueIpv4(), session.ueIpv6Prefix(),
                session.afOriginHost(), session.afOriginRealm(),
                session.pcefOriginHost(), session.pcefOriginRealm(), session.ipCanType(),
                session.ratType(), session.specificActions(), rules,
                session.removeRuleNames(), session.state(), session.operationId(),
                session.pendingHopByHopId(), session.pendingEndToEndId(), session.aaaResult());
    }

    @Override
    public boolean tryStartGxRar(GxRarOperation operation) {
        Objects.requireNonNull(operation);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_START_RAR)) {
            ps.setString(1, operation.ipCanSessionId());
            ps.setString(2, operation.afSessionId());
            ps.setString(3, operation.operationId());
            ps.setString(4, operation.purpose().name());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf Gx RAR claim", e);
        }
    }

    @Override
    public Optional<GxRarOperation> findGxRar(String ipCanSessionId) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_FIND_RAR)) {
            ps.setString(1, ipCanSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new GxRarOperation(ipCanSessionId, rs.getString("af_session_id"),
                        rs.getString("operation_id"),
                        GxRarOperation.Purpose.valueOf(rs.getString("purpose"))));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf Gx RAR lookup", e);
        }
    }

    @Override
    public boolean completeGxRar(GxRarOperation operation, RxAfSession.State outcome,
                                long aaaResult) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(outcome);
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                String afSessionId;
                try (PreparedStatement ps = c.prepareStatement(SQL_COMPLETE_RAR)) {
                    ps.setString(1, operation.ipCanSessionId());
                    ps.setString(2, operation.operationId());
                    try (ResultSet rs = ps.executeQuery()) {
                        afSessionId = rs.next() ? rs.getString(1) : null;
                    }
                }
                if (afSessionId == null) {
                    c.rollback();
                    return false;
                }
                try (PreparedStatement ps = c.prepareStatement(SQL_UPDATE_AF_OUTCOME)) {
                    ps.setString(1, outcome.name());
                    ps.setLong(2, aaaResult);
                    ps.setString(3, afSessionId);
                    ps.setString(4, operation.operationId());
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalStateException(
                                "durable AF procedure disappeared during RAR completion");
                    }
                }
                c.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf Gx RAR completion", e);
        }
    }

    @Override
    public boolean completeRxRar(String afSessionId, String operationId) {
        Objects.requireNonNull(afSessionId);
        Objects.requireNonNull(operationId);
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                boolean claimed;
                try (PreparedStatement ps = c.prepareStatement(SQL_CLAIM_RX_RAR)) {
                    ps.setString(1, afSessionId);
                    ps.setString(2, operationId);
                    try (ResultSet rs = ps.executeQuery()) {
                        claimed = rs.next();
                    }
                }
                if (!claimed) {
                    c.rollback();
                    return false;
                }
                try (PreparedStatement ps = c.prepareStatement(SQL_MARK_AF_NOTIFIED)) {
                    ps.setString(1, afSessionId);
                    ps.setString(2, operationId);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalStateException(
                                "durable AF notification disappeared during RAA completion");
                    }
                }
                c.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf Rx RAR completion", e);
        }
    }

    @Override
    public boolean tryStartRxRar(String afSessionId, String operationId) {
        Objects.requireNonNull(afSessionId);
        Objects.requireNonNull(operationId);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_START_RX_RAR)) {
            ps.setString(1, afSessionId);
            ps.setString(2, operationId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf Rx RAR claim", e);
        }
    }

    @Override
    public Optional<String> findRxRar(String afSessionId) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_FIND_RX_RAR)) {
            ps.setString(1, afSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString("operation_id")) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf Rx RAR lookup", e);
        }
    }

    @Override
    public Optional<RxAfSession> findNextGxRarCandidate(String ipCanSessionId) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_NEXT_RAR_CANDIDATE)) {
            ps.setString(1, ipCanSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return findAfSession(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf next Gx RAR candidate", e);
        }
    }

    @Override
    public List<RxAfSession> afSessionsForIpCanSession(String ipCanSessionId) {
        List<String> ids = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_FIND_AF_BY_IPCAN)) {
            ps.setString(1, ipCanSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!RxAfSession.State.TERMINATED.name().equals(rs.getString("state"))) {
                        ids.add(rs.getString("af_session_id"));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("pcrf AF sessions of an IP-CAN session", e);
        }
        List<RxAfSession> out = new ArrayList<>();
        for (String id : ids) {
            findAfSession(id).ifPresent(out::add);
        }
        return List.copyOf(out);
    }

    private static void update(Connection c, String sql, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, java.sql.Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    static String encodeFlows(List<RxFlow> flows) {
        StringBuilder b = new StringBuilder();
        for (RxFlow flow : flows) {
            b.append(flow.direction()).append('|').append(flow.description()).append('\n');
        }
        return b.toString();
    }

    static List<RxFlow> decodeFlows(String encoded) {
        List<RxFlow> out = new ArrayList<>();
        if (encoded == null || encoded.isBlank()) {
            return out;
        }
        for (String line : encoded.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            int sep = line.indexOf('|');
            if (sep <= 0) {
                throw new IllegalStateException("malformed stored Flow-Information: " + line);
            }
            out.add(new RxFlow(line.substring(sep + 1),
                    Integer.parseInt(line.substring(0, sep))));
        }
        return List.copyOf(out);
    }

    static String joinLongs(List<Long> values) {
        StringBuilder b = new StringBuilder();
        for (Long value : values) {
            if (b.length() > 0) {
                b.append(',');
            }
            b.append(value);
        }
        return b.toString();
    }

    static List<Long> splitLongs(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (String part : value.split(",")) {
            out.add(Long.parseLong(part.trim()));
        }
        return List.copyOf(out);
    }

    static List<String> splitLines(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return List.of(value.split("\n"));
    }
}
