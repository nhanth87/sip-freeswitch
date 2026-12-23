package et.elisa.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Concurrent-boot race (REVIEW-20261219-0727 finding 3, OPEN-ISSUES P1-35;
 * path-level pins added turn 10 per REVIEW-20261219-0832 finding 2):
 * a peer node's DROP COLUMN between this node's columnExists check and its
 * SELECT surfaces as PostgreSQL 42703 (undefined_column), which migrate()
 * tolerates only after re-checking that the column really is gone.
 */
class ImsSecretMigratorTest {

    @Test
    void undefinedColumnIsPostgres42703() {
        assertTrue(ImsSecretMigrator.isUndefinedColumn(
                new SQLException("column \"ki\" does not exist", "42703")));
    }

    @Test
    void otherSqlStatesAreNotTheVanishedColumn() {
        assertFalse(ImsSecretMigrator.isUndefinedColumn(
                new SQLException("deadlock detected", "40P01")));
        assertFalse(ImsSecretMigrator.isUndefinedColumn(new SQLException("boom")));
        assertFalse(ImsSecretMigrator.isUndefinedColumn(null));
    }

    @Test
    void vanishedColumnReturnsZeroAfterRecheck() {
        // columnExists: true (our check), then false (re-check after 42703).
        assertEquals(0, ImsSecretMigrator.runOnce(fakeDataSource(true, false), null));
    }

    @Test
    void undefinedColumnWithColumnStillPresentRethrows() {
        // columnExists stays true at the re-check: the 42703 is not the peer
        // DROP path, so migrate() must refuse the boot, not swallow it.
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ImsSecretMigrator.runOnce(fakeDataSource(true, true), null));
        assertTrue(e.getCause() instanceof SQLException, "cause: " + e.getCause());
        assertEquals("42703", ((SQLException) e.getCause()).getSQLState());
    }

    // --- fake JDBC (dynamic proxies; no mockito on this classpath) ---

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(
                ImsSecretMigratorTest.class.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    private static InvocationHandler handler(java.util.function.Function<String, Object> byName) {
        return (p, method, args) -> switch (method.getName()) {
            case "toString" -> "fake-" + method.getDeclaringClass().getSimpleName();
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == args[0];
            default -> {
                Object v = byName.apply(method.getName());
                yield v != null ? v : defaultValue(method.getReturnType());
            }
        };
    }

    private static DataSource fakeDataSource(boolean... columnExistsSeq) {
        AtomicInteger seq = new AtomicInteger();
        ResultSet columns = proxy(ResultSet.class, handler(name -> switch (name) {
            case "next" -> seq.get() < columnExistsSeq.length && columnExistsSeq[seq.getAndIncrement()];
            default -> null;
        }));
        PreparedStatement ps = proxy(PreparedStatement.class, handler(name -> switch (name) {
            case "executeQuery" -> columns;
            default -> null;
        }));
        Statement st = proxy(Statement.class, (p, method, args) -> {
            if ("executeQuery".equals(method.getName())) {
                throw new SQLException("column \"ki\" does not exist", "42703");
            }
            return handler(name -> null).invoke(p, method, args);
        });
        Connection conn = proxy(Connection.class, handler(name -> switch (name) {
            case "prepareStatement" -> ps;
            case "createStatement" -> st;
            default -> null;
        }));
        return proxy(DataSource.class, handler(name -> switch (name) {
            case "getConnection" -> conn;
            default -> null;
        }));
    }
}
