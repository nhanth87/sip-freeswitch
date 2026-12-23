package et.epc.pgwc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.Imsi;
import et.epc.api.PdnType;
import org.junit.jupiter.api.Test;

class IpamTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    @Test
    void allocatesDistinctIpv4PerImsi() throws Exception {
        Ipam ipam = new Ipam();
        var a = ipam.allocate(new Imsi("001010000000001"), 5, PdnType.IPV4);
        var b = ipam.allocate(new Imsi("001010000000002"), 5, PdnType.IPV4);
        assertNotNull(a.ipv4());
        assertNotNull(b.ipv4());
        assertTrue(!a.ipv4().getHostAddress().equals(b.ipv4().getHostAddress()));
        assertNull(a.ipv6Prefix());
        assertEquals(2, ipam.size());
    }

    /** W9: one address per PDN connection, so two connections of one UE differ. */
    @Test
    void twoPdnConnectionsOfOneImsiGetTwoAddresses() {
        Ipam ipam = new Ipam();
        var internet = ipam.allocate(IMSI, 5, PdnType.IPV4);
        var ims = ipam.allocate(IMSI, 6, PdnType.IPV4);
        assertTrue(!internet.ipv4().getHostAddress().equals(ims.ipv4().getHostAddress()));
        assertEquals(2, ipam.size());
        // Releasing one connection keeps the other's address.
        ipam.release(IMSI, 5);
        assertEquals(1, ipam.size());
        assertEquals(ims, ipam.allocate(IMSI, 6, PdnType.IPV4));
    }

    @Test
    void sameConnectionIsStable() {
        Ipam ipam = new Ipam();
        var a = ipam.allocate(IMSI, 5, PdnType.IPV4);
        var b = ipam.allocate(IMSI, 5, PdnType.IPV4);
        assertEquals(a, b);
        assertEquals(1, ipam.size());
    }

    @Test
    void ipv6OnlyYieldsNoIpv4() {
        Ipam ipam = new Ipam();
        var a = ipam.allocate(IMSI, 5, PdnType.IPV6);
        assertNull(a.ipv4());
        assertNotNull(a.ipv6Prefix());
    }

    @Test
    void dualStackYieldsBothFamilies() {
        Ipam ipam = new Ipam();
        var a = ipam.allocate(IMSI, 5, PdnType.IPV4V6);
        assertNotNull(a.ipv4());
        assertNotNull(a.ipv6Prefix());
    }

    @Test
    void releaseFreesSlot() {
        Ipam ipam = new Ipam();
        ipam.allocate(IMSI, 5, PdnType.IPV4);
        assertEquals(1, ipam.size());
        ipam.release(IMSI, 5);
        assertEquals(0, ipam.size());
    }

    @Test
    void firstIpv4IsDotTwo() throws Exception {
        Ipam ipam = new Ipam();
        var a = ipam.allocate(IMSI, 5, PdnType.IPV4);
        assertEquals("10.64.0.2", a.ipv4().getHostAddress());
    }
}
