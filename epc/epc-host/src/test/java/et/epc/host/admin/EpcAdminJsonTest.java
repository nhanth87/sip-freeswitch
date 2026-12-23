package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EpcAdminJsonTest {

    @Test
    void emptyBodyIsAnEmptyObject() {
        assertTrue(EpcAdminJson.parseObject(null).isEmpty());
        assertTrue(EpcAdminJson.parseObject("  ").isEmpty());
        assertTrue(EpcAdminJson.parseObject("{}").isEmpty());
    }

    @Test
    void parsesScalarsNestedObjectsAndArrays() {
        Map<String, Object> m = EpcAdminJson.parseObject("""
                {"imsi":"001010000000001","enabled":true,"qci":9,
                 "apns":[{"apn":"internet","arpPriority":8},{"apn":"ims","ims":true}],
                 "nothing":null,"ratio":1.5}
                """);
        assertEquals("001010000000001", m.get("imsi"));
        assertEquals(Boolean.TRUE, m.get("enabled"));
        assertEquals(9L, m.get("qci"));
        assertEquals(1.5, m.get("ratio"));
        assertTrue(m.containsKey("nothing"));
        assertNull(m.get("nothing"));
        @SuppressWarnings("unchecked")
        List<Object> apns = (List<Object>) m.get("apns");
        assertEquals(2, apns.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) apns.get(0);
        assertEquals("internet", first.get("apn"));
        assertEquals(8L, first.get("arpPriority"));
    }

    @Test
    void parsesEscapesAndUnicode() {
        Map<String, Object> m = EpcAdminJson.parseObject(
                "{\"s\":\"a\\\"b\\\\c\\n\\u0041\"}");
        assertEquals("a\"b\\c\nA", m.get("s"));
    }

    @Test
    void rejectsMalformedBodies() {
        assertThrows(IllegalArgumentException.class, () -> EpcAdminJson.parseObject("[]"));
        assertThrows(IllegalArgumentException.class, () -> EpcAdminJson.parseObject("{"));
        assertThrows(IllegalArgumentException.class, () -> EpcAdminJson.parseObject("{\"a\":1,}"));
        assertThrows(IllegalArgumentException.class, () -> EpcAdminJson.parseObject("{\"a\" 1}"));
        assertThrows(IllegalArgumentException.class, () -> EpcAdminJson.parseObject("{\"a\":1} trailing"));
        assertThrows(IllegalArgumentException.class, () -> EpcAdminJson.parseObject("{\"a\":\"unterminated}"));
    }

    @Test
    void writesMapsListsAndEscapes() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("a", 1L);
        m.put("b", List.of("x\"y", true));
        m.put("c", null);
        assertEquals("{\"a\":1,\"b\":[\"x\\\"y\",true],\"c\":null}", EpcAdminJson.write(m));
    }

    @Test
    void roundTripsThroughWriteAndParse() {
        Map<String, Object> m = EpcAdminJson.parseObject("{\"a\":[1,2],\"b\":{\"c\":\"d\"}}");
        assertEquals(m, EpcAdminJson.parseObject(EpcAdminJson.write(m)));
    }
}
