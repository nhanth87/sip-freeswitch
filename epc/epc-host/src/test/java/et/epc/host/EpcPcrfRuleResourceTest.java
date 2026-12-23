package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.host.admin.EpcAdminActor;
import et.epc.host.admin.EpcAdminAuditService;
import jakarta.ws.rs.WebApplicationException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** PCC rule admin read/delete paths over a recording JDBC double. */
class EpcPcrfRuleResourceTest {

    private FakeJdbc db;
    private EpcPcrfRuleResource res;

    @BeforeEach
    void setUp() {
        db = new FakeJdbc();
        res = new EpcPcrfRuleResource();
        res.dataSource = db.dataSource();
        res.audit = new EpcAdminAuditService(db.dataSource());
        res.actor = new EpcAdminActor();
    }

    @Test
    void listReturnsEveryStoredColumn() {
        db.rows("FROM epc_pcc_rule", List.of(Map.ofEntries(
                Map.entry("name", "ims-voice"),
                Map.entry("apn", "ims"),
                Map.entry("qci", 1),
                Map.entry("arp_priority", 1),
                Map.entry("preempt_cap", true),
                Map.entry("preempt_vuln", false),
                Map.entry("mbr_ul_bps", 512000L),
                Map.entry("mbr_dl_bps", 512000L),
                Map.entry("gbr_ul_bps", 512000L),
                Map.entry("gbr_dl_bps", 512000L),
                Map.entry("rating_group", 1),
                Map.entry("service_id", "ims-rtp"),
                Map.entry("flow_desc_json", "[\"permit out udp from any to any\"]"),
                Map.entry("gating_open", true))));
        Map<String, Object> out = res.list("ims");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) out.get("rules");
        assertEquals(1, rules.size());
        assertEquals("ims-voice", rules.get(0).get("name"));
        assertEquals("permit out udp from any to any", rules.get(0).get("flowDescription"));
        assertEquals(1, rules.get(0).get("ratingGroup"));
        assertEquals(true, rules.get(0).get("gatingOpen"));
    }

    @Test
    void listWithoutApnFilterHasNoWhereClause() {
        res.list(null);
        FakeJdbc.Call call = db.calls("FROM epc_pcc_rule").get(0);
        assertTrue(call.sql().contains("ORDER BY apn, name"));
        assertTrue(!call.sql().contains("WHERE"));
    }

    @Test
    void getUnknownIs404() {
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> res.get("internet", "nope"));
        assertEquals(404, e.getResponse().getStatus());
    }

    @Test
    void deleteUnknownIs404() {
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> res.delete("internet", "nope"));
        assertEquals(404, e.getResponse().getStatus());
    }

    @Test
    void putWithoutRuntimeIs503() {
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> res.put("internet", "r1", 9, 8, false, true, 0, 0, 0, 0,
                        null, null, "[]", true));
        assertEquals(503, e.getResponse().getStatus());
    }

    @Test
    void flowDescUnwrapsTheStoredJsonArray() {
        assertEquals("permit out ip from any to any",
                EpcPcrfRuleResource.flowDesc("[\"permit out ip from any to any\"]"));
        assertEquals("", EpcPcrfRuleResource.flowDesc(null));
        assertEquals("", EpcPcrfRuleResource.flowDesc("  "));
        assertEquals("plain", EpcPcrfRuleResource.flowDesc("plain"));
    }
}
