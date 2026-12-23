package et.epc.pcrf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcPolicyRepositoryTest {

    @Test
    void sqlIsValidPostgresAndUsesKnownTables() {
        String sql = JdbcPolicyRepository.SQL_LOAD_RULES
                + JdbcPolicyRepository.SQL_UPSERT_SESSION
                + JdbcPolicyRepository.SQL_IPCAN_SESSION_IDS;
        assertFalse(sql.contains("`"), "no MySQL backticks");
        assertFalse(sql.contains("AUTOINCREMENT"), "no SQLite");
        assertFalse(sql.contains("AUTO_INCREMENT"), "no MySQL");
        assertFalse(sql.contains("MERGE INTO"), "no MERGE");

        assertTrue(JdbcPolicyRepository.SQL_LOAD_RULES.contains("FROM epc_pcc_rule"));
        assertTrue(JdbcPolicyRepository.SQL_LOAD_RULES.contains("WHERE apn = ?"));
        assertTrue(JdbcPolicyRepository.SQL_UPSERT_SESSION.contains("INSERT INTO epc_ipcan_session"));
        assertTrue(JdbcPolicyRepository.SQL_UPSERT_SESSION.contains("ON CONFLICT (session_id) DO UPDATE"));
        assertTrue(JdbcPolicyRepository.SQL_IPCAN_SESSION_IDS.contains("FROM epc_ipcan_session"));
        assertTrue(JdbcPolicyRepository.SQL_IPCAN_SESSION_IDS.contains("WHERE imsi = ? AND apn = ?"));
        assertTrue(JdbcPolicyRepository.SQL_IPCAN_SESSION_IDS.contains("SELECT session_id"));
        for (String col : new String[] {"name", "qci", "arp_priority", "preempt_cap", "preempt_vuln",
                "mbr_ul_bps", "mbr_dl_bps", "gbr_ul_bps", "gbr_dl_bps",
                "rating_group", "service_id", "flow_desc_json", "gating_open"}) {
            assertTrue(JdbcPolicyRepository.SQL_LOAD_RULES.contains(col), col);
        }
    }

    @Test
    void firstFlowParsesJsonArray() {
        assertEquals("permit out ip from any to any",
                JdbcPolicyRepository.firstFlow("[\"permit out ip from any to any\"]"));
        assertEquals("", JdbcPolicyRepository.firstFlow(null));
        assertEquals("", JdbcPolicyRepository.firstFlow(""));
        assertEquals("plain", JdbcPolicyRepository.firstFlow("plain"));
    }

    @Test
    void roundTripsLoadAndUpsertThroughStub() {
        State state = new State();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", "ims-signal-qci5");
        row.put("qci", 5);
        row.put("arp_priority", 1);
        row.put("preempt_cap", true);
        row.put("preempt_vuln", false);
        row.put("mbr_ul_bps", 1_000_000_000L);
        row.put("mbr_dl_bps", 1_000_000_000L);
        row.put("gbr_ul_bps", 0L);
        row.put("gbr_dl_bps", 0L);
        row.put("rating_group", 7);
        row.put("service_id", "ims-sip");
        row.put("flow_desc_json", "[\"permit out ip from any to any\"]");
        row.put("gating_open", true);
        state.ruleRows.put("ims", List.of(row));

        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        List<PccRule> rules = repo.loadRules("001010000000001", "ims");
        assertEquals(1, rules.size());
        PccRule r = rules.get(0);
        assertEquals("ims-signal-qci5", r.name());
        assertEquals(5, r.qci());
        assertEquals(7, r.ratingGroup());
        assertEquals("permit out ip from any to any", r.flowDescription());
        assertTrue(r.gatingOpen());

        repo.upsertIpCanSession("gx-1", "001010000000001", "ims", "10.65.0.2", 42L, "{}");
        assertEquals(1, state.upserts.size());
        assertEquals("gx-1", state.upserts.get(0)[1]);
        assertEquals(42L, state.upserts.get(0)[5]);
    }

    @Test
    void ipCanSessionIdsRoundTripsThroughStub() {
        State state = new State();
        state.ipcanRows.put("001010000000001/ims", List.of(
                Map.of("session_id", "gx-b"),
                Map.of("session_id", "gx-a")));
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        List<String> ids = repo.ipCanSessionIds("001010000000001", "ims");
        assertEquals(List.of("gx-b", "gx-a"), ids);
        assertTrue(repo.ipCanSessionIds("001010000000001", "internet").isEmpty());
    }

    @Test
    void rxStateIsReadFromTheSharedStore() {
        State state = new State();
        state.ipcanByIp.put("10.65.0.2", List.of(ipcanRow("gx-1", "10.65.0.2")));
        state.ipcanById.put("gx-1", List.of(ipcanRow("gx-1", "10.65.0.2")));
        state.afRows.put("af-1", List.of(afRow("af-1", "gx-1", "PENDING_INSTALL", "op-1")));
        state.afRuleRows.put("af-1", List.of(ruleRow()));
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        assertTrue(repo.supportsRxSessions());
        IpCanSession ipcan = repo.findIpCanSessionByUeIpv4("10.65.0.2").orElseThrow();
        assertEquals("gx-1", ipcan.sessionId());
        assertEquals("pgw.epc.lab", ipcan.originHost());
        assertEquals(3L, ipcan.ipCanType());
        assertEquals(42L, ipcan.chargingId());
        assertEquals("gx-1", repo.findIpCanSession("gx-1").orElseThrow().sessionId());
        assertTrue(repo.findIpCanSessionByUeIpv4("10.0.0.9").isEmpty());

        RxAfSession af = repo.findAfSession("af-1").orElseThrow();
        assertEquals(RxAfSession.State.PENDING_INSTALL, af.state());
        assertEquals(List.of(8L, 9L), af.specificActions());
        assertEquals(List.of("rx-old"), af.removeRuleNames());
        assertEquals(77L, af.pendingHopByHopId());
        assertEquals(1, af.rules().size());
        RxPccRule rule = af.rules().getFirst();
        assertEquals("rx-m1-f1-rtp", rule.name());
        assertEquals(1, rule.qci());
        assertEquals(64_000L, rule.mbrUlBps());
        assertEquals(2, rule.flows().getFirst().direction());
        assertEquals("permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000",
                rule.flows().getFirst().description());
    }

    @Test
    void ipv6BindingAndAfStateSurviveJdbcRehydration() {
        State state = new State();
        Map<String, Object> row = ipcanRow("gx-v6", null);
        row.put("ue_ipv6_prefix", "2001:db8:0:1:0:0:0:0/64");
        state.ipcanByIpv6.put("2001:db8:0:1:0:0:0:42", List.of(row));
        Map<String, Object> af = afRow("af-v6", "gx-v6", "BOUND", "op-v6");
        af.put("ue_ipv4", null);
        af.put("ue_ipv6_prefix", "2001:db8:0:1:0:0:0:42/128");
        state.afRows.put("af-v6", List.of(af));
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        assertEquals("gx-v6", repo.findIpCanSessionByUeIpv6("2001:db8:0:1:0:0:0:42")
                .orElseThrow().sessionId());
        assertEquals("2001:db8:0:1:0:0:0:42/128",
                repo.findAfSession("af-v6").orElseThrow().ueIpv6Prefix());
        assertTrue(repo.findIpCanSessionByUeIpv6("2001:db8:0:2::42").isEmpty());
    }

    /**
     * TS 29.212 §5.3.22: the access network charging identifier is its own column and is
     * read back for the deferred Rx AAA; a CCR-U without it must not clear it.
     */
    @Test
    void accessNetworkChargingIdentifierSurvivesJdbcRehydration() {
        State state = new State();
        Map<String, Object> row = ipcanRow("gx-1", "10.65.0.2");
        row.put("an_charging_identifier", "dead01#rx-m1-f1-rtp");
        state.ipcanByIp.put("10.65.0.2", List.of(row));
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        IpCanSession stored = repo.findIpCanSessionByUeIpv4("10.65.0.2").orElseThrow();
        assertEquals("dead01#rx-m1-f1-rtp", stored.anChargingIdentifier());
        assertEquals(42L, stored.chargingId(), "the 3GPP-Charging-Id stays a separate field");

        repo.upsertIpCanSession(new IpCanSession("gx-1", "001010000000001", "ims",
                "10.65.0.2", null, 42L, "{}", "pgw.epc.lab", "epc.lab", 3L, 1004L,
                "dead01#rx-m1-f1-rtp"));
        Object[] saved = state.upserts.stream().filter(p -> "gx-1".equals(p[1]))
                .findFirst().orElseThrow();
        assertEquals("dead01#rx-m1-f1-rtp", saved[12]);
        assertTrue(JdbcPolicyRepository.SQL_UPSERT_SESSION_FULL.contains(
                "an_charging_identifier = COALESCE(EXCLUDED.an_charging_identifier"));
    }

    @Test
    void rxSessionSaveWritesParentAndRulesAndCommits() {
        State state = new State();
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));
        RxPccRule rule = new RxPccRule(1, 1, false, "rx-m1-f1-rtp", 1, 1, true, false,
                64_000, 64_000, 64_000, 64_000, 2, List.of(
                        new RxFlow("permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000", 2),
                        new RxFlow("permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000", 1)));
        RxAfSession session = new RxAfSession("af-1", "gx-1", "10.65.0.2", "pcscf.ims.lab",
                "ims.lab", "pgw.epc.lab", "epc.lab", 3L, 1004L, List.of(8L), List.of(rule),
                List.of(), RxAfSession.State.PENDING_INSTALL, "op-1", 77L, 78L, null);

        repo.saveAfSession(session);

        assertTrue(state.committed);
        Object[] parent = state.upserts.stream()
                .filter(p -> "af-1".equals(p[1]) && "PENDING_INSTALL".equals(p[4]))
                .findFirst().orElseThrow();
        assertEquals("gx-1", parent[2]);
        assertEquals("8", parent[13]);
        Object[] saved = state.upserts.stream().filter(p -> "rx-m1-f1-rtp".equals(p[6]))
                .findFirst().orElseThrow();
        assertEquals(2, JdbcPolicyRepository.decodeFlows((String) saved[16]).size());
    }

    @Test
    void gxRarSlotIsClaimedOnceAndCompletedAtomically() {
        State state = new State();
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));
        GxRarOperation operation = new GxRarOperation("gx-1", "af-1", "op-1",
                GxRarOperation.Purpose.INSTALL);

        assertTrue(repo.tryStartGxRar(operation));
        assertFalse(repo.tryStartGxRar(operation), "one outstanding RAR per IP-CAN session");
        assertEquals("af-1", repo.findGxRar("gx-1").orElseThrow().afSessionId());

        assertTrue(repo.completeGxRar(operation, RxAfSession.State.BOUND, 2001L));
        assertFalse(repo.completeGxRar(operation, RxAfSession.State.BOUND, 2001L));
        assertTrue(repo.findGxRar("gx-1").isEmpty());
        assertTrue(JdbcPolicyRepository.SQL_START_RAR.contains("ON CONFLICT (ipcan_session_id) DO NOTHING"));
    }

    @Test
    void nextGxRarCandidateIsAPendingAfSession() {
        State state = new State();
        state.afRows.put("af-1", List.of(afRow("af-1", "gx-1", "PENDING_REMOVE", "op-2")));
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        assertEquals("af-1", repo.findNextGxRarCandidate("gx-1").orElseThrow().afSessionId());
        assertTrue(repo.findNextGxRarCandidate("gx-other").isEmpty());
    }

    @Test
    void flowAndIdListEncodingRoundTrips() {
        List<RxFlow> flows = List.of(new RxFlow("permit out udp from a 1 to b 2", 1),
                new RxFlow("permit in udp from b 2 to a 1", 2));
        assertEquals(flows, JdbcPolicyRepository.decodeFlows(
                JdbcPolicyRepository.encodeFlows(flows)));
        assertEquals(List.of(8L, 9L), JdbcPolicyRepository.splitLongs(
                JdbcPolicyRepository.joinLongs(List.of(8L, 9L))));
        assertTrue(JdbcPolicyRepository.splitLongs("").isEmpty());
        assertTrue(JdbcPolicyRepository.decodeFlows(null).isEmpty());
    }

    @Test
    void afSessionsOfAnIpCanSessionSkipTerminatedOnes() {
        State state = new State();
        state.afRows.put("af-1", List.of(afRow("af-1", "gx-1", "BOUND", "op-1")));
        state.afRows.put("af-2", List.of(afRow("af-2", "gx-1", "TERMINATED", "op-2")));
        state.afRows.put("af-3", List.of(afRow("af-3", "gx-2", "BOUND", "op-3")));
        JdbcPolicyRepository repo = new JdbcPolicyRepository(dataSource(state));

        List<RxAfSession> sessions = repo.afSessionsForIpCanSession("gx-1");

        assertEquals(1, sessions.size());
        assertEquals("af-1", sessions.getFirst().afSessionId());
    }

    private static Map<String, Object> ipcanRow(String sessionId, String ueIp) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("session_id", sessionId);
        row.put("imsi", "001010000000001");
        row.put("apn", "ims");
        row.put("ue_ipv4", ueIp);
        row.put("ue_ipv6_prefix", null);
        row.put("charging_id", 42L);
        row.put("decision_json", "{}");
        row.put("origin_host", "pgw.epc.lab");
        row.put("origin_realm", "epc.lab");
        row.put("ipcan_type", 3L);
        row.put("rat_type", 1004L);
        row.put("an_charging_identifier", null);
        return row;
    }

    private static Map<String, Object> afRow(String afId, String ipcanId, String state, String op) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("af_session_id", afId);
        row.put("ipcan_session_id", ipcanId);
        row.put("ue_ipv4", "10.65.0.2");
        row.put("ue_ipv6_prefix", null);
        row.put("af_origin_host", "pcscf.ims.lab");
        row.put("af_origin_realm", "ims.lab");
        row.put("pcef_origin_host", "pgw.epc.lab");
        row.put("pcef_origin_realm", "epc.lab");
        row.put("ipcan_type", 3L);
        row.put("rat_type", 1004L);
        row.put("specific_actions", "8,9");
        row.put("remove_rule_names", "rx-old");
        row.put("state", state);
        row.put("operation_id", op);
        row.put("pending_hop_by_hop", 77L);
        row.put("pending_end_to_end", 78L);
        row.put("aaa_result", 0L);
        return row;
    }

    private static Map<String, Object> ruleRow() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ordinal", 0);
        row.put("media_component", 1L);
        row.put("flow_number", 1L);
        row.put("rtcp", false);
        row.put("name", "rx-m1-f1-rtp");
        row.put("qci", 1);
        row.put("arp_priority", 1);
        row.put("preempt_cap", true);
        row.put("preempt_vuln", false);
        row.put("mbr_ul_bps", 64_000L);
        row.put("mbr_dl_bps", 64_000L);
        row.put("gbr_ul_bps", 64_000L);
        row.put("gbr_dl_bps", 64_000L);
        row.put("flow_status", 2L);
        row.put("content_version", 0L);
        row.put("flows", JdbcPolicyRepository.encodeFlows(List.of(
                new RxFlow("permit in udp from 10.65.0.2 5000 to 10.66.0.5 6000", 2),
                new RxFlow("permit out udp from 10.66.0.5 6000 to 10.65.0.2 5000", 1))));
        return row;
    }

    private static final class State {
        final List<String> sqls = new CopyOnWriteArrayList<>();
        final Map<String, List<Map<String, Object>>> ruleRows = new LinkedHashMap<>();
        final Map<String, List<Map<String, Object>>> ipcanRows = new LinkedHashMap<>();
        final Map<String, List<Map<String, Object>>> ipcanById = new LinkedHashMap<>();
        final Map<String, List<Map<String, Object>>> ipcanByIp = new LinkedHashMap<>();
        final Map<String, List<Map<String, Object>>> ipcanByIpv6 = new LinkedHashMap<>();
        final Map<String, List<Map<String, Object>>> afRows = new LinkedHashMap<>();
        final Map<String, List<Map<String, Object>>> afRuleRows = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> rarRows = new LinkedHashMap<>();
        final List<Object[]> upserts = new CopyOnWriteArrayList<>();
        boolean committed;
    }

    private static DataSource dataSource(State state) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConnection" -> connection(state);
                    case "toString" -> "StubDataSource";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Connection connection(State state) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareStatement" -> {
                        String sql = (String) args[0];
                        state.sqls.add(sql);
                        yield preparedStatement(state, sql);
                    }
                    case "getAutoCommit" -> true;
                    case "setAutoCommit" -> null;
                    case "commit" -> {
                        state.committed = true;
                        yield null;
                    }
                    case "rollback", "close" -> null;
                    case "toString" -> "StubConnection";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static PreparedStatement preparedStatement(State state, String sql) {
        Object[] params = new Object[32];
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setString", "setInt", "setLong", "setBoolean" -> {
                        params[(Integer) args[0]] = args[1];
                        yield null;
                    }
                    case "setNull" -> {
                        params[(Integer) args[0]] = null;
                        yield null;
                    }
                    case "executeUpdate" -> {
                        state.upserts.add(params.clone());
                        if (sql.contains("INSERT INTO epc_pcrf_gx_rar")) {
                            String key = (String) params[1];
                            if (state.rarRows.containsKey(key)) {
                                yield 0;
                            }
                            state.rarRows.put(key, Map.of("af_session_id", params[2],
                                    "operation_id", params[3], "purpose", params[4]));
                        }
                        yield 1;
                    }
                    case "executeQuery" -> resultSet(rowsFor(state, sql, params));
                    case "close" -> null;
                    case "toString" -> "StubPreparedStatement";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static List<Map<String, Object>> rowsFor(State state, String sql, Object[] params) {
        if (sql.contains("epc_pcc_rule")) {
            String apn = params[1] == null ? "" : (String) params[1];
            return state.ruleRows.getOrDefault(apn, List.of());
        }
        if (sql.contains("FROM epc_ipcan_session") && sql.contains("ue_ipv4 = ?")) {
            return state.ipcanByIp.getOrDefault(params[1], List.of());
        }
        if (sql.contains("FROM epc_ipcan_session") && sql.contains("ue_ipv6_prefix IS NOT NULL")) {
            return state.ipcanByIpv6.getOrDefault(params[1], List.of());
        }
        if (sql.contains("FROM epc_ipcan_session") && sql.contains("session_id = ?")) {
            return state.ipcanById.getOrDefault(params[1], List.of());
        }
        if (sql.contains("FROM epc_ipcan_session") && sql.contains("SELECT session_id")) {
            String key = params[1] + "/" + params[2];
            return state.ipcanRows.getOrDefault(key, List.of());
        }
        if (sql.contains("SELECT s.af_session_id")) {
            return state.afRows.values().stream().flatMap(List::stream)
                    .filter(r -> params[1].equals(r.get("ipcan_session_id")))
                    .filter(r -> r.get("state").equals("PENDING_INSTALL")
                            || r.get("state").equals("PENDING_REMOVE"))
                    .limit(1).map(r -> Map.of("af_session_id", r.get("af_session_id"))).toList();
        }
        if (sql.contains("FROM epc_pcrf_af_session") && sql.contains("ipcan_session_id = ?")) {
            return state.afRows.values().stream().flatMap(List::stream)
                    .filter(r -> params[1].equals(r.get("ipcan_session_id"))).toList();
        }
        if (sql.contains("FROM epc_pcrf_af_session")) {
            return state.afRows.getOrDefault(params[1], List.of());
        }
        if (sql.contains("FROM epc_pcrf_af_rule")) {
            return state.afRuleRows.getOrDefault(params[1], List.of());
        }
        if (sql.contains("DELETE FROM epc_pcrf_gx_rar") && sql.contains("RETURNING")) {
            Map<String, Object> row = state.rarRows.get(params[1]);
            if (row == null || !row.get("operation_id").equals(params[2])) {
                return List.of();
            }
            state.rarRows.remove(params[1]);
            return List.of(Map.of("af_session_id", row.get("af_session_id")));
        }
        if (sql.contains("FROM epc_pcrf_gx_rar")) {
            Map<String, Object> row = state.rarRows.get(params[1]);
            return row == null ? List.of() : List.of(row);
        }
        return List.of();
    }

    private static ResultSet resultSet(List<Map<String, Object>> rows) {
        int[] cursor = {-1};
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> {
                        cursor[0]++;
                        yield cursor[0] < rows.size();
                    }
                    case "getString", "getInt", "getLong", "getBoolean" -> {
                        Map<String, Object> row = rows.get(cursor[0]);
                        Object column = args[0];
                        yield column instanceof Integer index
                                ? row.values().stream().skip(index - 1L).findFirst().orElse(null)
                                : row.get((String) column);
                    }
                    case "wasNull" -> false;
                    case "close" -> null;
                    case "toString" -> "StubResultSet";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
