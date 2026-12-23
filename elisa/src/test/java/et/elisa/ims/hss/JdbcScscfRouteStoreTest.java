package et.elisa.ims.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Durable shape of the S-CSCF route store (TS 29.228 §6.3.1 step 5, §8.1.1): the upsert is
 * parameterized and the read goes back to the row, so a restarted node loses nothing.
 */
class JdbcScscfRouteStoreTest {

    /** epc/elisa row stand-in: one route, captured upsert parameters. */
    static final class FakeDb {
        final Map<String, String> route = new HashMap<>();
        String rowImpi;
        String rowImpu;
        Map<Integer, Object> lastUpsert = Map.of();
        String lastSql;
        Map<Integer, Object> lastParams = Map.of();

        DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class}, (ds, m, a) -> m.getName().equals("getConnection")
                            ? connection() : null);
        }

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (c, m, a) -> m.getName().equals("prepareStatement")
                            ? statement((String) a[0]) : null);
        }

        private PreparedStatement statement(String sql) {
            Map<Integer, Object> params = new HashMap<>();
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (p, m, a) -> switch (m.getName()) {
                        case "setString" -> {
                            params.put((Integer) a[0], a[1]);
                            yield null;
                        }
                        case "executeUpdate" -> {
                            if (sql.startsWith("DELETE")) {
                                route.clear();
                                rowImpi = null;
                                rowImpu = null;
                            } else {
                                lastUpsert = Map.copyOf(params);
                                rowImpi = (String) params.get(1);
                                rowImpu = (String) params.get(2);
                                route.put("scscf_name", (String) params.get(3));
                                route.put("origin_host", (String) params.get(4));
                                route.put("origin_realm", (String) params.get(5));
                            }
                            yield 1;
                        }
                        case "executeQuery" -> {
                            lastSql = sql;
                            lastParams = Map.copyOf(params);
                            boolean match = rowImpi != null && rowImpi.equals(params.get(1))
                                    && (sql.contains("ORDER BY updated_at")
                                            || java.util.Objects.equals(rowImpu, params.get(2)));
                            boolean[] first = {match};
                            yield Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                                    new Class<?>[] {ResultSet.class}, (r, rm, ra) -> switch (rm.getName()) {
                                        case "next" -> {
                                            boolean n = first[0];
                                            first[0] = false;
                                            yield n;
                                        }
                                        case "getString" -> route.get((String) ra[0]);
                                        default -> null;
                                    });
                        }
                        default -> null;
                    });
        }
    }

    @Test
    void saveThenFindReadsTheSameRow() {
        FakeDb db = new FakeDb();
        JdbcScscfRouteStore store = new JdbcScscfRouteStore(db.dataSource());

        store.save("alice@ims.lab", "sip:alice@ims.lab",
                new ScscfRoute("sip:scscf.ims.lab:5060", "scscf-peer.ims.lab", "ims.lab"));
        Optional<ScscfRoute> read = store.find("alice@ims.lab", "sip:alice@ims.lab");

        assertEquals("sip:scscf.ims.lab:5060", read.orElseThrow().scscfName());
        assertEquals("scscf-peer.ims.lab", read.orElseThrow().originHost());
        assertEquals("ims.lab", read.orElseThrow().originRealm());
        assertEquals("alice@ims.lab", db.lastUpsert.get(1));
    }

    @Test
    void keysNormalizeSipPrefixAndCase() {
        assertEquals("alice@ims.lab", JdbcScscfRouteStore.key(" SIP:Alice@IMS.LAB "));
        assertEquals("", JdbcScscfRouteStore.key(null));
    }

    @Test
    void statementsAreParameterizedAndConflictOnTheIdentityPair() {
        assertTrue(JdbcScscfRouteStore.UPSERT.contains("ON CONFLICT (impi, impu)"));
        assertTrue(JdbcScscfRouteStore.UPSERT.contains("origin_host = EXCLUDED.origin_host"));
        assertTrue(JdbcScscfRouteStore.SELECT.contains("WHERE impi = ? AND impu = ?"));
        assertTrue(JdbcScscfRouteStore.DELETE.contains("WHERE impi = ? AND impu = ?"));
        assertTrue(JdbcScscfRouteStore.SELECT_BY_IMPI.contains("WHERE impi = ?"),
                "TS 29.228 §6.3.1 steps 4-5: the name is stored for the IMS subscription");
        assertFalse(JdbcScscfRouteStore.UPSERT.contains("'"), "no value is concatenated");
    }

    /** A restarted node (new store instance, same durable table) reads the last MAR's route. */
    @Test
    void aRestartedStoreReadsTheStoredRoute() {
        FakeDb db = new FakeDb();
        new JdbcScscfRouteStore(db.dataSource()).save("alice@ims.lab", "sip:alice@ims.lab",
                new ScscfRoute("sip:scscf-a.ims.lab:5060", "scscf-a-peer.ims.lab", "ims.lab"));

        ScscfRoute reloaded = new JdbcScscfRouteStore(db.dataSource())
                .find("alice@ims.lab", "sip:alice@ims.lab").orElseThrow();
        assertEquals("sip:scscf-a.ims.lab:5060", reloaded.scscfName());
        assertEquals("scscf-a-peer.ims.lab", reloaded.destinationHost(),
                "the route is the peer Origin-Host, not the Server-Name host");
    }

    @Test
    void aChangedRegistrationReplacesTheRowAndAnUnknownIdentityIsEmpty() {
        FakeDb db = new FakeDb();
        JdbcScscfRouteStore store = new JdbcScscfRouteStore(db.dataSource());
        store.save("alice@ims.lab", "sip:alice@ims.lab",
                new ScscfRoute("sip:scscf-a.ims.lab:5060", "scscf-a-peer.ims.lab", "ims.lab"));
        store.save("alice@ims.lab", "sip:alice@ims.lab",
                new ScscfRoute("sip:scscf-b.ims.lab:5060", "scscf-b-peer.ims.lab", "ims.lab"));
        assertEquals("sip:scscf-b.ims.lab:5060",
                store.find("alice@ims.lab", "sip:alice@ims.lab").orElseThrow().scscfName());

        assertTrue(store.find("ghost@ims.lab", "sip:ghost@ims.lab").isEmpty());
    }

    @Test
    void findByImpiUsesOnlyThePrivateIdentity() {
        FakeDb db = new FakeDb();
        JdbcScscfRouteStore store = new JdbcScscfRouteStore(db.dataSource());
        store.save("alice@ims.lab", "sip:alice@ims.lab",
                new ScscfRoute("sip:scscf-a.ims.lab:5060", "scscf-a-peer.ims.lab", "ims.lab"));

        assertEquals("sip:scscf-a.ims.lab:5060", store.findByImpi("alice@ims.lab").orElseThrow().scscfName());
        assertEquals(JdbcScscfRouteStore.SELECT_BY_IMPI, db.lastSql);
        assertEquals("alice@ims.lab", db.lastParams.get(1));
    }
}
