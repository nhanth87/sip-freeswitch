package et.epc.host;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 * Recording JDBC double for unit tests: every {@code prepareStatement} and
 * {@code executeUpdate} is captured with its bound parameters, commits and
 * rollbacks are flagged, and {@code executeQuery} can serve canned rows.
 * No database is opened.
 */
public final class FakeJdbc {

    /** One executed statement: connection number, SQL and bound parameters. */
    public record Call(int connection, String sql, List<Object> params) {
        public boolean is(String fragment) {
            return sql.toUpperCase(java.util.Locale.ROOT)
                    .contains(fragment.toUpperCase(java.util.Locale.ROOT));
        }
    }

    private final List<Call> calls = new ArrayList<>();
    private final List<String> failOn = new ArrayList<>();
    private final Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
    private int connections;
    private boolean committed;
    private boolean rolledBack;

    /** Make any statement whose SQL contains {@code fragment} throw an SQLException. */
    public FakeJdbc failOn(String fragment) {
        failOn.add(fragment);
        return this;
    }

    /** Canned result rows for queries whose SQL contains {@code fragment}. */
    public FakeJdbc rows(String fragment, List<Map<String, Object>> result) {
        rows.put(fragment, result);
        return this;
    }

    public List<Call> calls() {
        return calls;
    }

    public List<Call> calls(String fragment) {
        return calls.stream().filter(c -> c.is(fragment)).toList();
    }

    public boolean committed() {
        return committed;
    }

    public boolean rolledBack() {
        return rolledBack;
    }

    public DataSource dataSource() {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (ds, m, a) -> {
                    if (!m.getName().equals("getConnection")) {
                        return null;
                    }
                    int id = ++connections;
                    return connection(id);
                });
    }

    private Connection connection(int id) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (c, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> true;
                    case "setAutoCommit", "close" -> null;
                    case "commit" -> {
                        committed = true;
                        yield null;
                    }
                    case "rollback" -> {
                        rolledBack = true;
                        yield null;
                    }
                    case "prepareStatement" -> statement(id, (String) a[0]);
                    default -> null;
                });
    }

    private PreparedStatement statement(int connection, String sql) {
        List<Object> params = new ArrayList<>();
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class}, (p, m, a) -> {
                    String name = m.getName();
                    if (name.startsWith("set") && a != null && a.length >= 2 && a[0] instanceof Integer i) {
                        Object v = a[1];
                        while (params.size() < i) {
                            params.add(null);
                        }
                        params.set(i - 1, v);
                        return null;
                    }
                    if (name.equals("executeUpdate")) {
                        if (blocked(sql)) {
                            throw new SQLException("fake failure for " + sql);
                        }
                        calls.add(new Call(connection, sql,
                                java.util.Collections.unmodifiableList(new ArrayList<>(params))));
                        return 1;
                    }
                    if (name.equals("executeQuery")) {
                        calls.add(new Call(connection, sql,
                                java.util.Collections.unmodifiableList(new ArrayList<>(params))));
                        return resultSet(resultFor(sql));
                    }
                    if (name.equals("getGeneratedKeys")) {
                        return resultSet(List.of());
                    }
                    return null;
                });
    }

    private boolean blocked(String sql) {
        for (String f : failOn) {
            if (sql.toUpperCase(java.util.Locale.ROOT)
                    .contains(f.toUpperCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private List<Map<String, Object>> resultFor(String sql) {
        for (Map.Entry<String, List<Map<String, Object>>> e : rows.entrySet()) {
            if (sql.toUpperCase(java.util.Locale.ROOT)
                    .contains(e.getKey().toUpperCase(java.util.Locale.ROOT))) {
                return e.getValue();
            }
        }
        return List.of();
    }

    private static ResultSet resultSet(List<Map<String, Object>> data) {
        int[] index = {-1};
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[] {ResultSet.class}, (r, m, a) -> switch (m.getName()) {
                    case "next" -> ++index[0] < data.size();
                    case "close" -> null;
                    case "getString" -> value(data, index[0], a[0]) instanceof String s ? s
                            : value(data, index[0], a[0]) == null ? null
                            : String.valueOf(value(data, index[0], a[0]));
                    case "getInt" -> {
                        Object v = value(data, index[0], a[0]);
                        yield v == null ? 0 : ((Number) v).intValue();
                    }
                    case "getLong" -> {
                        Object v = value(data, index[0], a[0]);
                        yield v == null ? 0L : ((Number) v).longValue();
                    }
                    case "getBoolean" -> {
                        Object v = value(data, index[0], a[0]);
                        yield v != null && (Boolean) v;
                    }
                    case "getObject" -> value(data, index[0], a[0]);
                    case "getTimestamp" -> value(data, index[0], a[0]) instanceof Timestamp t ? t : null;
                    default -> null;
                });
    }

    private static Object value(List<Map<String, Object>> data, int row, Object key) {
        if (row < 0 || row >= data.size()) {
            return null;
        }
        return data.get(row).get(String.valueOf(key));
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
