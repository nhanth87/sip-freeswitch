package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.cluster.EpcClusterConfig;
import com.microjainslee.ra.gtpv2c.Gtpv2RaEndpoint;
import com.microjainslee.ra.pfcp.PfcpRaEndpoint;
import com.microjainslee.ra.pfcp.PfcpFunctionFeatures;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

class EpcBootstrapTest {

    @Test
    void hssWiresVendorDiameterNeverSipServlet() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(true, false, false, false, false, false), EpcClusterConfig.local("epc-hss-1"));
        b.start(EpcBootstrap.loggingBootstrap());
        assertTrue(b.wired().contains(EpcBootstrap.DIAMETER_RA));
        assertFalse(b.wired().contains(EpcBootstrap.SIP_SERVLET_RA));
        assertFalse(b.wired().contains(Gtpv2RaEndpoint.RA_NAME));
        assertFalse(b.s6a().snapshot().live());
        assertTrue(b.s6a().snapshot().localListen());
        b.s6a().ceaAccepted("mme.host.mno");
        assertTrue(b.s6a().snapshot().live());
        assertTrue(b.wired().contains("pcrf"));
        assertNotNull(b.pcrfService());
        b.stop();
    }

    @Test
    void sgwcWiresGtpAndSxaNotSip() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, true, false, false, false, false), EpcClusterConfig.local("epc-sgwc-1"));
        b.withUserAddresses(InetAddress.getLoopbackAddress(), null);
        b.start(EpcBootstrap.loggingBootstrap());
        assertTrue(b.wired().contains(Gtpv2RaEndpoint.RA_NAME));
        assertTrue(b.wired().contains(PfcpRaEndpoint.RA_NAME));
        assertFalse(b.wired().contains("pcef"));
        assertFalse(b.wired().contains(EpcBootstrap.SIP_SERVLET_RA));
        assertTrue(b.gtp().listening());
        assertFalse(b.gtp().peer(new InetSocketAddress("127.0.0.1", 2123)).live());
        b.stop();
    }

    @Test
    void pgwcWiresDiameterForGxAndPcef() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, false, true, false, false, false), EpcClusterConfig.local("epc-pgwc-1"));
        b.withUserAddresses(null, InetAddress.getLoopbackAddress());
        b.start(EpcBootstrap.loggingBootstrap());
        assertTrue(b.wired().contains("pcef"));
        assertTrue(b.wired().contains(PfcpRaEndpoint.RA_NAME));
        assertTrue(b.wired().contains(EpcBootstrap.DIAMETER_RA));
        assertFalse(b.wired().contains(EpcBootstrap.SIP_SERVLET_RA));
        b.stop();
    }

    @Test
    void postgresPcrfKeepsRepositoryWhenInfinispanIsOff() {
        javax.sql.DataSource ds = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    throw new AssertionError("no SQL is expected while wiring the repository");
                });
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, false, false, true, false, false), EpcClusterConfig.local("epc-pcrf-1"));
        // W15: a DataSource now requires an explicit non-public KEK (JdbcSecretStore refuses blank).
        b.withDataSource(ds).withSecretKek("00112233445566778899aabbccddeeff")
                .start(EpcBootstrap.loggingBootstrap());

        assertNotNull(b.pcc(), "the JDBC repository must not be discarded without an ISPN cache");
        assertNotNull(b.pcrfService());
        b.stop();
    }

    @Test
    void atLeastOneRoleRequired() {
        assertThrows(IllegalArgumentException.class, () -> new EpcRoles(false, false, false, false, false, false));
    }

    @Test
    void splitSgwcWithoutUserAddressFailsFast() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, true, false, false, false, false), EpcClusterConfig.local("epc-sgwc-1"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> b.start(EpcBootstrap.loggingBootstrap()));
        assertTrue(e.getMessage().contains("EPC_SGWU_USER_ADDRESS"), e.getMessage());
        b.stop();
    }

    @Test
    void splitPgwcWithoutUserAddressFailsFast() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, false, true, false, false, false), EpcClusterConfig.local("epc-pgwc-1"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> b.start(EpcBootstrap.loggingBootstrap()));
        assertTrue(e.getMessage().contains("EPC_PGWU_USER_ADDRESS"), e.getMessage());
        b.stop();
    }

    @Test
    void combinedNodeFallsBackToItsControlAddress() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, true, true, false, false, false), EpcClusterConfig.local("epc-cp-1"));
        b.start(EpcBootstrap.loggingBootstrap());
        assertTrue(b.wired().contains(PfcpRaEndpoint.RA_NAME));
        b.stop();
    }

    @Test
    void clusterNameIsEpcNotElisa() {
        assertEquals("epc-cluster", EpcClusterConfig.local("n").clusterName());
    }

    @Test
    void jdbcUrlMustBePostgresEpcNotH2() {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, true, false, false, false, false), EpcClusterConfig.local("epc-sgwc-1"));
        b.withJdbcUrl(EpcJdbc.DEFAULT_URL);
        assertThrows(IllegalStateException.class, () -> b.withJdbcUrl("jdbc:h2:mem:epc"));
    }

    @Test
    void upRoleWiresDaemonServiceUrrPollerAndPfcpRa() throws Exception {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, false, false, false, false, true), EpcClusterConfig.local("epc-up-1"));
        java.nio.file.Path sock = java.nio.file.Files.createTempDirectory("epc-up").resolve("upd.sock");
        b.withUp("poll", 1000, 5000).withUpdSock(sock.toString());
        b.start(EpcBootstrap.loggingBootstrap());
        assertTrue(b.wired().contains("up"));
        assertTrue(b.wired().contains("up-urr-heap"), "no datasource -> heap URR baseline store");
        assertTrue(b.wired().contains(PfcpRaEndpoint.RA_NAME), "UP speaks N4 via pfcp-ra");
        assertTrue(new PfcpFunctionFeatures(EpcBootstrap.upFunctionFeatures()).endMarkerSupported(),
                "the UP advertises EMPU in octet 6, bit 1");
        assertNotNull(b.upN4());
        assertEquals(sock, b.upN4().upd().socket(), "epc.upd.sock is the daemon socket");
        assertNotNull(b.urrPoller());
        assertTrue(b.urrPoller().running());
        assertFalse(b.updLink().live(), "no daemon on the socket -> UP link down");
        assertTrue(b.updLink().evidence().contains("PING failed"), b.updLink().evidence());
        b.stop();
        assertNull(b.urrPoller(), "poller stopped on shutdown");
        assertNull(b.upN4(), "epc-upd service closed on shutdown");
    }

    @Test
    void upRoleModeOffSkipsPoller() throws Exception {
        EpcBootstrap b = new EpcBootstrap(
                new EpcRoles(false, false, false, false, false, true), EpcClusterConfig.local("epc-up-2"));
        java.nio.file.Path sock = java.nio.file.Files.createTempDirectory("epc-up").resolve("upd.sock");
        b.withUp("off", 1000, 5000).withUpdSock(sock.toString());
        b.start(EpcBootstrap.loggingBootstrap());
        assertNotNull(b.upN4());
        assertNull(b.urrPoller(), "mode=off -> no charging loop");
        b.stop();
    }
}
