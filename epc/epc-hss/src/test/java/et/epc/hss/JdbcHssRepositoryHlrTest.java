package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.Imsi;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * SQL shape of the HLR view of {@link JdbcHssRepository} (TS 29.002 §8.1.2,
 * §8.1.6, §8.1.7, §8.8.1). No Postgres is opened: parameterized statements are
 * pinned as text, as the other repository tests of this module do.
 */
class JdbcHssRepositoryHlrTest {

    @Test
    void locationSelectAndUpdatesUseThePerDomainColumns() {
        assertTrue(JdbcHssRepository.SELECT_HLR_LOCATION.contains("vlr_number"));
        assertTrue(JdbcHssRepository.SELECT_HLR_LOCATION.contains("msc_number"));
        assertTrue(JdbcHssRepository.SELECT_HLR_LOCATION.contains("sgsn_number"));
        assertTrue(JdbcHssRepository.SELECT_HLR_LOCATION.contains("sgsn_address"));
        assertTrue(JdbcHssRepository.SELECT_HLR_LOCATION.contains("WHERE imsi = ?"));

        assertTrue(JdbcHssRepository.SET_VLR_LOCATION.contains("SET vlr_number = ?, msc_number = ?"));
        assertTrue(JdbcHssRepository.SET_VLR_LOCATION.contains("WHERE imsi = ?"));
        assertTrue(JdbcHssRepository.SET_SGSN_LOCATION.contains("SET sgsn_number = ?, sgsn_address = ?"));
        assertTrue(JdbcHssRepository.SET_SGSN_LOCATION.contains("WHERE imsi = ?"));
        assertFalse(JdbcHssRepository.SET_VLR_LOCATION.contains("'"), "no value is concatenated");
        assertFalse(JdbcHssRepository.SET_SGSN_LOCATION.contains("'"), "no value is concatenated");
        assertTrue(JdbcHssRepository.SET_VLR_LOCATION.contains("purged = FALSE"),
                "a fresh location update clears the purge mark");
        assertTrue(JdbcHssRepository.SET_SGSN_LOCATION.contains("purged = FALSE"));
    }

    @Test
    void clearLocationOnlyClearsItsOwnDomain() {
        assertTrue(JdbcHssRepository.CLEAR_VLR_LOCATION.contains("vlr_number = NULL"));
        assertTrue(JdbcHssRepository.CLEAR_VLR_LOCATION.contains("msc_number = NULL"));
        assertFalse(JdbcHssRepository.CLEAR_VLR_LOCATION.contains("sgsn_number"));
        assertTrue(JdbcHssRepository.CLEAR_SGSN_LOCATION.contains("sgsn_number = NULL"));
        assertFalse(JdbcHssRepository.CLEAR_SGSN_LOCATION.contains("vlr_number"));
    }

    @Test
    void apnMapEncodingsAreParameterizedAndKeepUnsetValues() {
        String sql = JdbcHssRepository.SET_APN_MAP_ENCODINGS;
        assertTrue(sql.contains("map_pdp_type_hex = COALESCE(?, map_pdp_type_hex)"));
        assertTrue(sql.contains("map_qos_subscribed_hex = COALESCE(?, map_qos_subscribed_hex)"));
        assertTrue(sql.contains("WHERE imsi = ? AND apn = ?"));
        assertFalse(sql.contains("'"), "no value is concatenated");
    }

    @Test
    void apnMapSelectReadsTheMapColumns() {
        assertTrue(JdbcHssRepository.SELECT_APN_MAP_DATA.contains("map_pdp_type_hex"));
        assertTrue(JdbcHssRepository.SELECT_APN_MAP_DATA.contains("map_qos_subscribed_hex"));
        assertTrue(JdbcHssRepository.SELECT_APN_MAP_DATA.contains("charging_characteristics"));
        assertTrue(JdbcHssRepository.SELECT_APN_MAP_DATA.contains("ORDER BY apn"));
    }

    @Test
    void subscriptionSelectReadsTheHlrFlags() {
        assertTrue(JdbcHssRepository.SELECT_HLR_SUBSCRIPTION.contains("bearer_services_csv"));
        assertTrue(JdbcHssRepository.SELECT_HLR_SUBSCRIPTION.contains("teleservices_csv"));
        assertTrue(JdbcHssRepository.SELECT_HLR_SUBSCRIPTION.contains("roaming_allowed"));
    }

    /**
     * Repository path of the MAP encodings: the columns are read back verbatim into
     * {@link HlrRepository.ApnMapData} (TS 29.002 §7.6.3.47, TS 24.008 §10.5.6.5).
     */
    @Test
    void apnMapDataReadsTheProvisionedOctetsFromTheRow() {
        java.sql.ResultSet rs = resultSet(Map.of(
                "apn", "internet", "pdn_type", "IPV4", "charging_characteristics", 0x0800,
                "map_pdp_type_hex", "21", "map_qos_subscribed_hex", "0B921F"));
        javax.sql.DataSource ds = dataSource(rs);

        List<HlrRepository.ApnMapData> rows =
                new JdbcHssRepository(ds).apnMapData(new Imsi("001010000000001"));

        assertEquals(1, rows.size());
        assertEquals("internet", rows.get(0).apn());
        assertEquals("21", rows.get(0).pdpTypeHex());
        assertEquals("0B921F", rows.get(0).qosSubscribedHex());
        assertEquals(0x0800, rows.get(0).chargingCharacteristics());
    }

    /** Flyway path: the MAP encoding columns exist in V13 of both migration sets. */
    @Test
    void theHlrMigrationDeclaresTheMapEncodingColumns() throws Exception {
        String sql;
        try (java.io.InputStream in = getClass().getClassLoader()
                .getResourceAsStream("db/migration-hss/V13__epc_hlr_location.sql")) {
            assertTrue(in != null, "V13 is on the classpath");
            sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertTrue(sql.contains("map_pdp_type_hex"), "per-APN MAP PDP type");
        assertTrue(sql.contains("map_qos_subscribed_hex"), "per-APN MAP QoS-Subscribed");
        assertTrue(sql.contains("TS 29.002 §7.6.3.47"), "the column comment cites the parameter");
    }

    private static javax.sql.DataSource dataSource(java.sql.ResultSet rs) {
        return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                javax.sql.DataSource.class.getClassLoader(),
                new Class<?>[] {javax.sql.DataSource.class}, (ds, m, a) -> {
                    if (!m.getName().equals("getConnection")) {
                        return null;
                    }
                    java.sql.Connection c = (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                            java.sql.Connection.class.getClassLoader(),
                            new Class<?>[] {java.sql.Connection.class}, (cx, cm, ca) ->
                                    cm.getName().equals("prepareStatement") ? prepared(rs) : null);
                    return c;
                });
    }

    private static java.sql.PreparedStatement prepared(java.sql.ResultSet rs) {
        return (java.sql.PreparedStatement) java.lang.reflect.Proxy.newProxyInstance(
                java.sql.PreparedStatement.class.getClassLoader(),
                new Class<?>[] {java.sql.PreparedStatement.class}, (p, m, a) -> switch (m.getName()) {
                    case "setString", "setInt", "setLong", "setBoolean" -> null;
                    case "executeQuery" -> rs;
                    default -> null;
                });
    }

    private static java.sql.ResultSet resultSet(Map<String, Object> row) {
        boolean[] first = {true};
        return (java.sql.ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                java.sql.ResultSet.class.getClassLoader(),
                new Class<?>[] {java.sql.ResultSet.class}, (r, m, a) -> switch (m.getName()) {
                    case "next" -> {
                        boolean n = first[0];
                        first[0] = false;
                        yield n;
                    }
                    case "getString" -> (String) row.get((String) a[0]);
                    case "getInt" -> ((Number) row.getOrDefault((String) a[0], 0)).intValue();
                    case "getLong" -> ((Number) row.getOrDefault((String) a[0], 0L)).longValue();
                    case "getBoolean" -> Boolean.TRUE.equals(row.get((String) a[0]));
                    case "wasNull" -> false;
                    default -> null;
                });
    }
}
