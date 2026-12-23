package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.ws.rs.WebApplicationException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
/** Input validation of the admin API (TASK W6 item 3). */
class EpcAdminValidationTest {

    @Test
    void imsiIs14To15Digits() {
        assertEquals("001010000000001", EpcAdminValidation.imsi("imsi", "001010000000001").digits());
        assertEquals("00101000000001", EpcAdminValidation.imsi("imsi", "00101000000001").digits());
        assertBad("imsi", () -> EpcAdminValidation.imsi("imsi", "0010100000000"));   // 13
        assertBad("imsi", () -> EpcAdminValidation.imsi("imsi", "0010100000000011")); // 16
        assertBad("imsi", () -> EpcAdminValidation.imsi("imsi", "00101000000000A"));
        assertBad("imsi", () -> EpcAdminValidation.imsi("imsi", " "));
        assertBad("imsi", () -> EpcAdminValidation.imsi("imsi", null));
    }

    @Test
    void msisdnIsE164() {
        assertEquals("+251911000001", EpcAdminValidation.msisdn("msisdn", "+251911000001"));
        assertEquals("251911000001", EpcAdminValidation.msisdn("msisdn", "251911000001"));
        assertBad("msisdn", () -> EpcAdminValidation.msisdn("msisdn", ""));
        assertBad("msisdn", () -> EpcAdminValidation.msisdn("msisdn", "+0123"));
        assertBad("msisdn", () -> EpcAdminValidation.msisdn("msisdn", "12ab"));
        assertBad("msisdn", () -> EpcAdminValidation.msisdn("msisdn", "1234567890123456"));
    }

    @Test
    void keysAre32HexChars() {
        assertEquals("465b5ce8b199b49faa5f0a2ee238a6bc",
                EpcAdminValidation.hexKey("ki", "465B5CE8B199B49FAA5F0A2EE238A6BC"));
        assertBad("ki", () -> EpcAdminValidation.hexKey("ki", "465b5ce8"));
        assertBad("ki", () -> EpcAdminValidation.hexKey("ki",
                "465b5ce8b199b49faa5f0a2ee238a6bcz"));
        assertBad("ki", () -> EpcAdminValidation.hexKey("ki", "zz5b5ce8b199b49faa5f0a2ee238a6bc"));
    }

    @Test
    void qciAndArpRanges() {
        assertEquals(9, EpcAdminValidation.qci("qci", 9));
        assertEquals(255, EpcAdminValidation.qci("qci", 255));
        assertBad("qci", () -> EpcAdminValidation.qci("qci", 0));
        assertBad("qci", () -> EpcAdminValidation.qci("qci", 256));

        assertEquals(1, EpcAdminValidation.arp("arpPriority", 1));
        assertEquals(15, EpcAdminValidation.arp("arpPriority", 15));
        assertBad("arpPriority", () -> EpcAdminValidation.arp("arpPriority", 0));
        assertBad("arpPriority", () -> EpcAdminValidation.arp("arpPriority", 16));
    }

    @Test
    void apnNameIsValidated() {
        assertEquals("internet", EpcAdminValidation.apn("internet"));
        assertEquals("ims.mnc001.mcc001.gprs", EpcAdminValidation.apn(" ims.mnc001.mcc001.gprs "));
        assertBad("apn", () -> EpcAdminValidation.apn(null));
        assertBad("apn", () -> EpcAdminValidation.apn("*"));
        assertBad("apn", () -> EpcAdminValidation.apn("bad apn"));
        assertBad("apn", () -> EpcAdminValidation.apn("a".repeat(101)));
    }

    @Test
    void plmnDigits() {
        assertEquals("001", EpcAdminValidation.mcc("001"));
        assertBad("mcc", () -> EpcAdminValidation.mcc("01"));
        assertBad("mcc", () -> EpcAdminValidation.mcc("00a"));
        assertEquals("01", EpcAdminValidation.mnc("01"));
        assertEquals("001", EpcAdminValidation.mnc("001"));
        assertBad("mnc", () -> EpcAdminValidation.mnc("1"));
        assertBad("mnc", () -> EpcAdminValidation.mnc("0001"));
    }

    private static void assertBad(String field, Executable ex) {
        WebApplicationException e = assertThrows(WebApplicationException.class, ex);
        assertEquals(400, e.getResponse().getStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) e.getResponse().getEntity();
        assertEquals(field, body.get("field"));
    }
}
