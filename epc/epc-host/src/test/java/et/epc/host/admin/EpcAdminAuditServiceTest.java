package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.host.FakeJdbc;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Audit rows: redaction, pagination and fail-closed writes (TASK W6 item 2). */
class EpcAdminAuditServiceTest {

    @Test
    void redactsSecretsAndKeepsNormalFields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("ki", "465b5ce8b199b49faa5f0a2ee238a6bc");
        fields.put("opc", "cd63cb71954a9f4e48a5994e37a02baf");
        fields.put("amf", "8000");
        fields.put("secretBlob", "x");
        fields.put("password", "p");
        fields.put("qci", 9);
        fields.put("keyChanged", true);
        String json = EpcAdminAuditService.redact(fields);
        assertFalse(json.contains("465b5ce8"), json);
        assertFalse(json.contains("cd63cb71"), json);
        assertTrue(json.contains("\"ki\":\"***redacted***\""), json);
        assertTrue(json.contains("\"qci\":9"), json);
        assertTrue(json.contains("\"keyChanged\":true"), json);
        assertEquals("{}", EpcAdminAuditService.redact(null));
        assertEquals("{}", EpcAdminAuditService.redact(Map.of()));
    }

    @Test
    void writeInsertsTheRedactedRow() throws Exception {
        FakeJdbc db = new FakeJdbc();
        EpcAdminAuditService audit = new EpcAdminAuditService(db.dataSource());
        try (Connection c = db.dataSource().getConnection()) {
            audit.write(c, "alice", "subscriber_suspend", "001010000000001", "applied",
                    Map.of("ki", "465b5ce8b199b49faa5f0a2ee238a6bc", "enabled", false));
        }
        FakeJdbc.Call call = db.calls("epc_admin_audit").get(0);
        assertEquals("alice", call.params().get(0));
        assertEquals("subscriber_suspend", call.params().get(1));
        assertEquals("001010000000001", call.params().get(2));
        assertEquals("applied", call.params().get(3));
        assertTrue(String.valueOf(call.params().get(4)).contains("***redacted***"));
        assertFalse(String.valueOf(call.params().get(4)).contains("465b5ce8"));
    }

    @Test
    void unwritableAuditRowIsRefused() {
        FakeJdbc db = new FakeJdbc().failOn("epc_admin_audit");
        EpcAdminAuditService audit = new EpcAdminAuditService(db.dataSource());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> audit.write("a", "act", "t", "applied", Map.of()));
        assertTrue(e.getMessage().contains("audit row cannot be written"), e.getMessage());
    }

    @Test
    void listIsPagedNewestFirst() {
        FakeJdbc db = new FakeJdbc()
                .rows("count(*)", List.of(Map.of("1", 1L)))
                .rows("FROM epc_admin_audit", List.of(Map.of(
                        "id", 7L,
                        "time", Timestamp.from(Instant.parse("2026-12-18T10:00:00Z")),
                        "actor", "bob",
                        "action", "apn_profile_upsert",
                        "target", "001010000000001/internet",
                        "result", "applied",
                        "changed_fields", "{\"qci\":9}")));
        EpcAdminAuditService audit = new EpcAdminAuditService(db.dataSource());
        Map<String, Object> page = audit.list(10, 0);
        assertEquals(1L, page.get("total"));
        assertEquals(10, page.get("limit"));
        assertEquals(0, page.get("offset"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertEquals(1, items.size());
        assertEquals("bob", items.get(0).get("actor"));
        assertEquals("2026-12-18T10:00:00Z", items.get(0).get("time"));
        FakeJdbc.Call select = db.calls("ORDER BY time DESC").get(0);
        assertTrue(select.sql().contains("ORDER BY time DESC"));
        assertEquals(10, select.params().get(0));
        assertEquals(0, select.params().get(1));
    }

    @Test
    void listCapsThePageSize() {
        FakeJdbc db = new FakeJdbc();
        EpcAdminAuditService audit = new EpcAdminAuditService(db.dataSource(), 5);
        Map<String, Object> page = audit.list(500, -3);
        assertEquals(5, page.get("limit"));
        assertEquals(0, page.get("offset"));
    }
}
