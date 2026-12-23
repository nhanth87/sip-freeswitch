package et.elisa.epc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Rules from {@code docs/epc/admin-api.md}. Clause check (local spec set):
 * TS 29.212 §5.3.17 defines the QCI AVP (standard values TS 23.203 Table 6.1.7)
 * and §5.3.45 says ARP priority "Values 1 to 15 are defined". TS 23.003
 * v16.12.0 is in {@code specs/} (§2.2 IMSI, §9.1/§9.1.1 APN); TS 33.102
 * Annex B is not, so the Ki/OPc rule is tested as the API document states it.
 */
class EpcInputTest {

    @Test
    void imsiIsAtMost15DigitsWithMccMncAndMsin() {
        // TS 23.003 §2.2 figure 1: MCC 3 + MNC 2/3 + MSIN, not more than 15 digits.
        assertEquals("001010000000001", EpcInput.imsi(" 001010000000001 "));
        assertEquals("00101000000001", EpcInput.imsi("00101000000001"));
        assertEquals("001010", EpcInput.imsi("001010"), "3-digit MCC + 2-digit MNC + 1 MSIN digit");
        for (String bad : new String[] {null, "", "12345", "1234567890123456", "00101000000a001"}) {
            EpcValidationException e = assertThrows(EpcValidationException.class, () -> EpcInput.imsi(bad));
            assertEquals("imsi", e.field());
        }
    }

    @Test
    void msisdnIsE164() {
        assertEquals("+251911000001", EpcInput.msisdn("+251911000001"));
        assertEquals("251911000001", EpcInput.msisdn("251911000001"));
        for (String bad : new String[] {null, "", "+", "0911000001", "1234567890123456", "2519a1000001"}) {
            assertThrows(EpcValidationException.class, () -> EpcInput.msisdn(bad), "must refuse " + bad);
        }
    }

    @Test
    void keysAre32HexCharacters() {
        assertEquals("465b5ce8b199b49faa5f0a2ee238a6bc",
                EpcInput.hexKey("ki", "465B5CE8B199B49FAA5F0A2EE238A6BC"));
        for (String bad : new String[] {null, "", "abc", "zz5b5ce8b199b49faa5f0a2ee238a6bc",
                "465b5ce8b199b49faa5f0a2ee238a6b"}) {
            EpcValidationException e = assertThrows(EpcValidationException.class,
                    () -> EpcInput.hexKey("opc", bad));
            assertEquals("opc", e.field());
        }
    }

    @Test
    void amfIs4HexCharacters() {
        assertEquals("8000", EpcInput.amf("8000"));
        assertThrows(EpcValidationException.class, () -> EpcInput.amf("80"));
        assertThrows(EpcValidationException.class, () -> EpcInput.amf("zzzz"));
    }

    @Test
    void qciAndArpUseTheirSpecifiedRanges() {
        assertEquals(9, EpcInput.qci("9", 0));
        assertEquals(1, EpcInput.qci("1", 0));
        assertEquals(255, EpcInput.qci("255", 0));
        assertThrows(EpcValidationException.class, () -> EpcInput.qci("0", 0));
        assertThrows(EpcValidationException.class, () -> EpcInput.qci("256", 0));
        assertEquals(8, EpcInput.arp("8", 0));
        assertThrows(EpcValidationException.class, () -> EpcInput.arp("0", 0));
        assertThrows(EpcValidationException.class, () -> EpcInput.arp("16", 0));
    }

    @Test
    void bitRatesAreNotNegative() {
        assertEquals(0, EpcInput.bitRate("mbrUl", "0", -1));
        assertEquals(1000, EpcInput.bitRate("mbrUl", "1000", 0));
        assertThrows(EpcValidationException.class, () -> EpcInput.bitRate("mbrUl", "-1", 0));
        assertThrows(EpcValidationException.class, () -> EpcInput.bitRate("mbrUl", "x", 0));
    }

    @Test
    void apnSyntax() {
        // TS 23.003 §9.1: labels of letters/digits/'-', starting and ending alphanumeric.
        assertEquals("internet", EpcInput.apn(" internet "));
        assertEquals("ims.mnc001.mcc001.gprs", EpcInput.apn("ims.mnc001.mcc001.gprs"));
        assertEquals("a-b.c1", EpcInput.apn("a-b.c1"));
        // §9.1.1/§9.1 limit the ENCODED length (length octet + label per label):
        // 31 + 31 = 62 octets for the network identifier is accepted ...
        String ni62 = "a".repeat(30) + "." + "a".repeat(30);
        assertEquals(ni62, EpcInput.apn(ni62));
        for (String bad : new String[] {null, "", "*", "a b", "a/b", "x".repeat(101),
                "-lead", "trail-", "double..dot", ".lead", "trail.", "under_score",
                "x".repeat(64), // one label longer than 63
                "x".repeat(63), // one 63-octet label encodes to 64 octets (> 63, §9.1.1)
                "a".repeat(30) + "." + "a".repeat(30) + "." + "b".repeat(63) + ".gprs", // 131 encoded octets (§9.1)
                "rac.net", "lac.net", "sgsn.net", "rnc.net", // §9.1.1 reserved prefixes
                "net.gprs", // network identifier ending in .gprs
                "a." + "b".repeat(64) + ".mnc001.mcc001.gprs"}) {
            assertThrows(EpcValidationException.class, () -> EpcInput.apn(bad), "must refuse " + bad);
        }
    }

    @Test
    void plmnDigits() {
        assertEquals("001", EpcInput.mcc("001"));
        assertEquals("01", EpcInput.mnc("01"));
        assertEquals("001", EpcInput.mnc("001"));
        assertThrows(EpcValidationException.class, () -> EpcInput.mcc("01"));
        assertThrows(EpcValidationException.class, () -> EpcInput.mnc("1"));
        assertThrows(EpcValidationException.class, () -> EpcInput.mnc("0001"));
    }

    @Test
    void pdnTypeIsOneOfTheThree() {
        assertEquals("IPV4V6", EpcInput.pdnType("", "IPV4V6"));
        assertEquals("IPV4", EpcInput.pdnType("ipv4", "IPV4V6"));
        assertThrows(EpcValidationException.class, () -> EpcInput.pdnType("PPP", "IPV4V6"));
    }

    /**
     * Session id shape of the EPC session store: {@code <role>|<IMSI>/<default EBI>}
     * ({@code SessionCheckpoint.sgwId/pgwId} over {@code SessionKeys.id}). A hand-made value
     * must never reach a Delete Bearer procedure.
     */
    @Test
    void sessionIdIsRoleImsiAndEbi() {
        assertEquals("pgw|001010000000001/5", EpcInput.sessionId(" pgw|001010000000001/5 "));
        assertEquals("sgw|001010000000001/15", EpcInput.sessionId("sgw|001010000000001/15"));
        for (String bad : new String[] {null, "", "pgw", "mme|001010000000001/5",
                "pgw|001010000000001", "pgw|12345/5", "pgw|001010000000001/5/x",
                "pgw|001010000000001/5;rm", "pgw|001010000000001/123"}) {
            EpcValidationException e = assertThrows(EpcValidationException.class,
                    () -> EpcInput.sessionId(bad), "must refuse " + bad);
            assertEquals("sessionId", e.field());
        }
    }
}
