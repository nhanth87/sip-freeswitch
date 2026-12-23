package et.elisa.ims.gm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * RFC 3329 / TS 33.203 Annex H mechanism negotiation. Expected values are written out by
 * hand from the BNF (TS_33.203.md:2400-2435), the parameter semantics
 * (TS_33.203.md:2448-2497) and the selection rule (TS_33.203.md:1837-1841), never
 * round-tripped through the code under test.
 */
class SecAgreeTest {

    /** A full ipsec-3gpp mechanism with valid (RFC 4303 §2.1) SPI and port values. */
    static final String FULL = "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=esp;mod=trans"
            + ";spi-c=287454020;spi-s=382349941;port-c=37624;port-s=37625";

    @Test
    void parsesOneIpsecMechanism() {
        SecAgree.Mechanism m = SecAgree.parseOne(FULL);
        assertEquals("ipsec-3gpp", m.name());
        assertEquals("hmac-sha-1-96", m.alg());
        assertEquals("aes-cbc", m.ealg());
        assertEquals("esp", m.prot());
        assertEquals("trans", m.mod());
        assertEquals(287454020L, m.spiC());
        assertEquals(382349941L, m.spiS());
        assertEquals(37624L, m.portC());
        assertEquals(37625L, m.portS());
    }

    @Test
    void parsesAListAcrossHeaderLinesAndCommas() {
        List<SecAgree.Mechanism> list = SecAgree.parse(List.of(
                FULL + ", ipsec-3gpp;alg=null;ealg=aes-gcm;spi-c=256;spi-s=257;port-c=4000;port-s=4001",
                "tls;q=0.2"));
        assertEquals(3, list.size());
        assertEquals("tls", list.get(2).name());
        assertEquals(0.2, list.get(2).q(), 0.0001);
    }

    @Test
    void blankEntriesAreSkippedNeverThrown() {
        List<SecAgree.Mechanism> list = SecAgree.parse(List.of("", "  ", FULL));
        assertEquals(1, list.size());
        assertNull(SecAgree.parseOne(null));
        assertNull(SecAgree.parseOne(""));
    }

    /** TS 33.203 §7.2: the first combo on the P-CSCF's priority list also offered by the UE. */
    @Test
    void selectsTheFirstServerPriorityComboTheClientOffers() {
        SecAgree.Mechanism chosen = SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=null;ealg=aes-gcm;spi-c=256;spi-s=257;port-c=4000;port-s=4001, "
                        + "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=300;spi-s=301;port-c=4002;port-s=4003")));
        assertNotNull(chosen);
        assertEquals("hmac-sha-1-96", chosen.alg());
        assertEquals("aes-cbc", chosen.ealg());
        assertEquals(300L, chosen.spiC());
    }

    @Test
    void selectsALowerPriorityComboWhenTheFirstIsAbsent() {
        SecAgree.Mechanism chosen = SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=aes-gmac;ealg=null;spi-c=256;spi-s=257;port-c=4000;port-s=4001")));
        assertNotNull(chosen);
        assertEquals("aes-gmac", chosen.alg());
        assertEquals("null", chosen.ealg());
    }

    /** Annex H defaults: ealg absent = null, prot absent = esp, mod absent = trans. */
    @Test
    void absentOptionalParametersTakeTheAnnexHDefaults() {
        SecAgree.Mechanism chosen = SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;spi-c=256;spi-s=257;port-c=4000;port-s=4001")));
        assertNotNull(chosen);
        assertEquals("null", chosen.ealgOrDefault());
        assertEquals("esp", chosen.protOrDefault());
        assertEquals("trans", chosen.modOrDefault());
    }

    @Test
    void noCommonMechanismReturnsNull() {
        // Only tls offered: no ipsec-3gpp.
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of("tls;q=0.1"))));
        // prot=ah is not allowed by clause 6 (TS_33.203.md:2479).
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=ah;spi-c=256;spi-s=257;port-c=4000;port-s=4001"))));
        // mod=UDP-enc-tun (NAT traversal) is not implemented in this slice.
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;mod=UDP-enc-tun;spi-c=256;spi-s=257;port-c=4000;port-s=4001"))));
        // alg is mandatory (TS_33.203.md:2472).
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;ealg=aes-cbc;spi-c=256;spi-s=257;port-c=4000;port-s=4001"))));
        // Missing spi/port: no selector (§7.2 SPI_U/Port_U).
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc"))));
        // Reserved SPI (RFC 4303 §2.1: 1..255 reserved).
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=16;spi-s=257;port-c=4000;port-s=4001"))));
        // Protected port 5060 is not allowed (TS 33.203 §7.1).
        assertNull(SecAgree.negotiate(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=256;spi-s=257;port-c=5060;port-s=4001"))));
    }

    @Test
    void serverValueCarriesThePcscfSpiAndPorts() {
        String v = SecAgree.serverValue("hmac-sha-1-96", "aes-cbc", 1000, 1001, 5000, 5001);
        assertEquals("ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=esp;mod=trans"
                + ";spi-c=1000;spi-s=1001;port-c=5000;port-s=5001", v);
    }

    @Test
    void verifyMirrorsRequiresTheExactServerList() {
        List<SecAgree.Mechanism> good = SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;prot=esp;mod=trans"
                        + ";spi-c=1000;spi-s=1001;port-c=5000;port-s=5001"));
        assertTrue(SecAgree.verifyMirrors(good, "hmac-sha-1-96", "aes-cbc", 1000, 1001, 5000, 5001));
        // Parameter order and case are not significant (RFC 3261 header comparison).
        List<SecAgree.Mechanism> reordered = SecAgree.parse(List.of(
                "ipsec-3gpp;port-s=5001;mod=trans;spi-s=1001;ealg=AES-CBC;prot=esp"
                        + ";port-c=5000;spi-c=1000;alg=HMAC-SHA-1-96"));
        assertTrue(SecAgree.verifyMirrors(reordered, "hmac-sha-1-96", "aes-cbc", 1000, 1001, 5000, 5001));
        // A modified value is a potential MITM (RFC 3329 §2.3.1).
        assertFalse(SecAgree.verifyMirrors(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=9999;spi-s=1001;port-c=5000;port-s=5001")),
                "hmac-sha-1-96", "aes-cbc", 1000, 1001, 5000, 5001));
        // Same list, same order required: a second mechanism is not the server's list.
        assertFalse(SecAgree.verifyMirrors(SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=1000;spi-s=1001;port-c=5000;port-s=5001, tls")),
                "hmac-sha-1-96", "aes-cbc", 1000, 1001, 5000, 5001));
        assertFalse(SecAgree.verifyMirrors(List.of(), "hmac-sha-1-96", "aes-cbc", 1000, 1001, 5000, 5001));
    }

    /** Annex H point 3: the protected REGISTER repeats the first Security-Client. */
    @Test
    void sameClientComparesMechanismListsInOrder() {
        List<SecAgree.Mechanism> a = SecAgree.parse(List.of(FULL));
        assertTrue(SecAgree.sameClient(a, SecAgree.parse(List.of(
                "ipsec-3gpp;mod=trans;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=287454020"
                        + ";spi-s=382349941;port-c=37624;port-s=37625"))));
        assertFalse(SecAgree.sameClient(a, SecAgree.parse(List.of(
                "ipsec-3gpp;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=287454021;spi-s=382349941"
                        + ";port-c=37624;port-s=37625"))));
        assertFalse(SecAgree.sameClient(a, List.of()));
        assertFalse(SecAgree.sameClient(List.of(), a));
    }

    @Test
    void capabilitiesListsTheFourIpsecCombos() {
        String caps = SecAgree.capabilitiesValue();
        assertTrue(caps.contains("alg=hmac-sha-1-96;ealg=aes-cbc"));
        assertTrue(caps.contains("alg=null;ealg=aes-gcm"));
        assertTrue(caps.contains("alg=hmac-sha-1-96;ealg=null"));
        assertTrue(caps.contains("alg=aes-gmac;ealg=null"));
    }
}
