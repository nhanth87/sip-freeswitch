package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.Imsi;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Durable epc-hss path of the Cx S-CSCF name + route model (P1-26) and of the exact
 * SQN reset (TS 33.102 §6.3.5 step 5). Not just an in-memory map: {@code find()} reads the
 * stored row back through JDBC, and the two writes are pinned as parameterized statements.
 */
class JdbcHssRepositoryCxRouteTest {

    static final Imsi IMSI = new Imsi("001010000000001");
    static final Imsi IMSI_B = new Imsi("001010000000002");

    /** Minimal Postgres stand-in: subscriber rows, no APN rows, captured writes. */
    static final class FakeDb {
        final Map<String, Map<String, Object>> subscribers = new HashMap<>();
        String routeName;
        String routeHost;
        String routeRealm;
        String routeImsi;
        Long resetSqn;
        String resetImsi;

        FakeDb() {
            subscribers.put(IMSI.digits(), row(IMSI.digits(), "alice@ims.lab", "sip:alice@ims.lab"));
            subscribers.put(IMSI_B.digits(), row(IMSI_B.digits(), "bob@ims.lab", "sip:bob@ims.lab"));
        }

        static Map<String, Object> row(String imsi, String impi, String impu) {
            Map<String, Object> row = new HashMap<>();
            row.put("imsi", imsi);
            row.put("msisdn", "1234567890");
            row.put("enabled", true);
            row.put("mcc", "001");
            row.put("mnc", "01");
            row.put("default_apn", "internet");
            row.put("apns_csv", "internet");
            row.put("qos_qci", 9);
            row.put("charging_char", 0);
            row.put("sqn", 1234L);
            row.put("serving_mme_host", "mme.epc.lab");
            row.put("purged", false);
            row.put("ims_scscf_uri", "sip:scscf.ims.lab:5060");
            row.put("impi", impi);
            row.put("impu_csv", impu);
            row.put("service_profile_json", "{}");
            row.put("ue_ambr_ul_bps", 1000L);
            row.put("ue_ambr_dl_bps", 2000L);
            row.put("scscf_origin_host", "scscf-peer.ims.lab");
            row.put("scscf_origin_realm", "ims.lab");
            row.put("impu_reg_state", "REGISTERED");
            row.put("scscf_uri", "sip:scscf.ims.lab:5060");
            return row;
        }

        DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class}, (ds, m, a) -> {
                        if (!m.getName().equals("getConnection")) {
                            return null;
                        }
                        return connection();
                    });
        }

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (c, m, a) -> {
                        if (!m.getName().equals("prepareStatement")) {
                            return null;
                        }
                        return statement((String) a[0]);
                    });
        }

        private PreparedStatement statement(String sql) {
            Map<Integer, Object> params = new HashMap<>();
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (p, m, a) -> switch (m.getName()) {
                        case "setString" -> {
                            params.put((Integer) a[0], a[1]);
                            yield null;
                        }
                        case "setLong" -> {
                            params.put((Integer) a[0], a[1]);
                            yield null;
                        }
                        case "setBoolean" -> {
                            params.put((Integer) a[0], a[1]);
                            yield null;
                        }
                        case "setInt" -> {
                            params.put((Integer) a[0], a[1]);
                            yield null;
                        }
                        case "executeUpdate" -> {
                            if (sql.contains("scscf_origin_host = ?")) {
                                Map<String, Object> row = subscribers.get((String) params.get(4));
                                if (row != null) {
                                    routeName = (String) params.get(1);
                                    routeHost = (String) params.get(2);
                                    routeRealm = (String) params.get(3);
                                    routeImsi = (String) params.get(4);
                                    row.put("ims_scscf_uri", routeName);
                                    row.put("scscf_origin_host", routeHost);
                                    row.put("scscf_origin_realm", routeRealm);
                                }
                            } else if (sql.contains("SET sqn = ?")) {
                                resetSqn = (Long) params.get(1);
                                resetImsi = (String) params.get(2);
                                Map<String, Object> row = subscribers.get(resetImsi);
                                if (row != null) {
                                    row.put("sqn", resetSqn);
                                }
                            }
                            yield 1;
                        }
                        case "executeQuery" -> switch (kind(sql)) {
                            case "apn" -> resultSet(Map.of(), false);
                            case "route" -> {
                                Map<String, Object> row = subscribers.get((String) params.get(1));
                                Map<String, Object> data = new HashMap<>();
                                if (row != null) {
                                    data.put("scscf_name", row.get("ims_scscf_uri"));
                                    data.put("scscf_origin_host", row.get("scscf_origin_host"));
                                    data.put("scscf_origin_realm", row.get("scscf_origin_realm"));
                                }
                                yield resultSet(data, row != null && (row.get("ims_scscf_uri") != null
                                        || row.get("scscf_origin_host") != null));
                            }
                            default -> resultSet(subscribers.getOrDefault((String) params.get(1), Map.of()),
                                    subscribers.containsKey((String) params.get(1)));
                        };
                        case "close" -> null;
                        default -> null;
                    });
        }

        private static String kind(String sql) {
            if (sql.contains("FROM epc_apn_profile WHERE imsi")) {
                return "apn";
            }
            if (sql.contains("COALESCE(ims_scscf_uri")) {
                return "route";
            }
            return "subscriber";
        }

        private static ResultSet resultSet(Map<String, Object> row, boolean one) {
            boolean[] first = {one};
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class}, (r, m, a) -> switch (m.getName()) {
                        case "next" -> {
                            boolean n = first[0];
                            first[0] = false;
                            yield n;
                        }
                        case "getString" -> (String) row.get((String) a[0]);
                        case "getInt" -> row.get((String) a[0]) == null ? 0 : ((Number) row.get((String) a[0])).intValue();
                        case "getLong" -> row.get((String) a[0]) == null ? 0L : ((Number) row.get((String) a[0])).longValue();
                        case "getBoolean" -> Boolean.TRUE.equals(row.get((String) a[0]));
                        case "wasNull" -> false;
                        default -> null;
                    });
        }
    }

    @Test
    void findReadsTheStoredRouteBackFromTheRow() {
        FakeDb db = new FakeDb();
        SubscriberRecord rec = new JdbcHssRepository(db.dataSource()).find(IMSI).orElseThrow();
        assertEquals("sip:scscf.ims.lab:5060", rec.imsScscfUri());
        assertEquals("scscf-peer.ims.lab", rec.scscfOriginHost());
        assertEquals("ims.lab", rec.scscfOriginRealm());
        assertEquals("REGISTERED", rec.impuRegState(), "the registration state survives a reload");
        assertEquals("sip:scscf.ims.lab:5060", rec.scscfUri());
    }

    /** A restarted repository (new instance, same table) still finds name and route. */
    @Test
    void aRestartedRepositoryReadsTheRouteBack() {
        FakeDb db = new FakeDb();
        new JdbcHssRepository(db.dataSource()).setScscfRoute(IMSI,
                new HssRepository.ScscfRoute("sip:scscf-b.ims.lab:5060", "scscf-b-peer.ims.lab", "realm-b"));

        HssRepository.ScscfRoute reloaded = new JdbcHssRepository(db.dataSource())
                .scscfRoute(IMSI).orElseThrow();
        assertEquals("sip:scscf-b.ims.lab:5060", reloaded.name());
        assertEquals("scscf-b-peer.ims.lab", reloaded.destinationHost());
        assertEquals("realm-b", reloaded.destinationRealm());
    }

    @Test
    void twoScscfNamesStayPerSubscriberAndAChangeOverwrites() {
        FakeDb db = new FakeDb();
        JdbcHssRepository repo = new JdbcHssRepository(db.dataSource());
        repo.setScscfRoute(IMSI, new HssRepository.ScscfRoute("sip:scscf-a.ims.lab:5060", "peer-a", "realm-a"));
        repo.setScscfRoute(IMSI_B, new HssRepository.ScscfRoute("sip:scscf-b.ims.lab:5060", "peer-b", "realm-b"));

        assertEquals("peer-a", repo.scscfRoute(IMSI).orElseThrow().destinationHost());
        assertEquals("peer-b", repo.scscfRoute(IMSI_B).orElseThrow().destinationHost());

        repo.setScscfRoute(IMSI, new HssRepository.ScscfRoute("sip:scscf-c.ims.lab:5060", "peer-c", "realm-c"));
        assertEquals("sip:scscf-c.ims.lab:5060", repo.scscfRoute(IMSI).orElseThrow().name());
        assertEquals("peer-c", repo.scscfRoute(IMSI).orElseThrow().destinationHost());
    }

    @Test
    void unknownIdentityHasNoRoute() {
        FakeDb db = new FakeDb();
        assertTrue(new JdbcHssRepository(db.dataSource())
                .scscfRoute(new Imsi("001019999999999")).isEmpty());
    }

    @Test
    void scscfRouteIsTheDurableDestinationNotTheServerNameHost() {
        FakeDb db = new FakeDb();
        HssRepository.ScscfRoute route = new JdbcHssRepository(db.dataSource())
                .scscfRoute(IMSI).orElseThrow();
        assertEquals("sip:scscf.ims.lab:5060", route.name());
        assertEquals("scscf-peer.ims.lab", route.destinationHost(),
                "Origin-Host of the dialogue, not the host inside Server-Name");
        assertEquals("ims.lab", route.destinationRealm());
    }

    @Test
    void setScscfRouteWritesNameOriginHostOriginRealmForTheImsi() {
        FakeDb db = new FakeDb();
        new JdbcHssRepository(db.dataSource()).setScscfRoute(IMSI,
                new HssRepository.ScscfRoute("sip:scscf-b.ims.lab:5060", "scscf-b-peer.ims.lab", "ims.lab"));
        assertEquals("sip:scscf-b.ims.lab:5060", db.routeName);
        assertEquals("scscf-b-peer.ims.lab", db.routeHost);
        assertEquals("ims.lab", db.routeRealm);
        assertEquals(IMSI.digits(), db.routeImsi);
    }

    @Test
    void resetSqnIsAnAssignmentNotAGreatestExpression() {
        assertTrue(JdbcHssRepository.RESET_SQN.contains("SET sqn = ?"));
        assertFalse(JdbcHssRepository.RESET_SQN.contains("GREATEST"),
                "TS 33.102 §6.3.5 step 5 resets SQN_HE to SQN_MS even when it is lower");
        FakeDb db = new FakeDb();
        new JdbcHssRepository(db.dataSource()).resetSqn(IMSI, 5L);
        assertEquals(5L, db.resetSqn);
        assertEquals(IMSI.digits(), db.resetImsi);
    }

    @Test
    void routeStatementsAreParameterized() {
        assertFalse(JdbcHssRepository.SET_SCSCF_ROUTE.contains("'"), "no value is concatenated");
        assertTrue(JdbcHssRepository.SET_SCSCF_ROUTE.contains("WHERE imsi = ?"));
        assertTrue(JdbcHssRepository.SELECT_SCSCF_ROUTE.contains("WHERE imsi = ?"));
        assertTrue(JdbcHssRepository.SELECT_FIELDS.contains("scscf_origin_host"));
        assertTrue(JdbcHssRepository.SELECT_FIELDS.contains("scscf_origin_realm"));
        assertTrue(JdbcHssRepository.UPSERT_SUBSCRIBER.contains("scscf_origin_host"));
        assertTrue(JdbcHssRepository.UPSERT_SUBSCRIBER.contains("scscf_origin_realm"));
    }
}
