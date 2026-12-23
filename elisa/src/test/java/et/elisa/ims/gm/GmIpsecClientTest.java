package et.elisa.ims.gm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.ims.gm.GmIpsecClient.GmIpsecException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link GmIpsecClient} against a real unix socket served by {@link FakeGmIpsecd}. The
 * protocol is this project's internal design (gm-ipsecd/README.md §Protocol), so these
 * tests pin the daemon contract, not a 3GPP clause: HELLO first, one checked reply per
 * command, and no key bytes outside the wire.
 */
class GmIpsecClientTest {

    private static final byte[] CK = HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f");
    private static final byte[] IK = HexFormat.of().parseHex("101112131415161718191a1b1c1d1e1f");
    private static final String CK_HEX = HexFormat.of().formatHex(CK);
    private static final String IK_HEX = HexFormat.of().formatHex(IK);

    @TempDir
    Path dir;

    private Path socket() {
        return dir.resolve("gm-ipsecd.sock");
    }

    @Test
    void connectSendsHelloFirst() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(socket(), FakeGmIpsecd.healthy());
             GmIpsecClient client = new GmIpsecClient(socket().toString())) {
            client.connect();
            assertEquals("HELLO 1", daemon.received().getFirst(),
                    "the daemon refuses a client that does not open with the version handshake");
        }
    }

    @Test
    void helloVersionMismatchFailsVisibly() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(socket(),
                command -> command.startsWith("HELLO") ? "ERR VERSION want=1 got=2" : null);
             GmIpsecClient client = new GmIpsecClient(socket().toString())) {
            GmIpsecException e = assertThrows(GmIpsecException.class, client::connect);
            assertTrue(e.getMessage().contains("handshake refused"), e.getMessage());
            assertEquals(1, daemon.received().size());
        }
    }

    @Test
    void addCarriesThePairFieldsAndKeysOnTheWire() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(socket(), FakeGmIpsecd.healthy());
             GmIpsecClient client = new GmIpsecClient(socket().toString())) {
            client.add(7, "192.0.2.10", "192.0.2.80", 4000, 4001, 300, 301,
                    "aes-cbc", "hmac-sha-1-96", CK, IK);

            String cmd = daemon.received().get(1);
            assertEquals("ADD pair=7 src=192.0.2.10 dst=192.0.2.80 lport=4000 rport=4001"
                    + " spi_in=300 spi_out=301 ealg=aes-cbc ialg=hmac-sha-1-96"
                    + " ck=" + CK_HEX + " ik=" + IK_HEX, cmd);
        }
    }

    @Test
    void updateUsesUpdAndDelUsesDel() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(socket(), FakeGmIpsecd.healthy());
             GmIpsecClient client = new GmIpsecClient(socket().toString())) {
            client.update(3, "192.0.2.10", "192.0.2.80", 4000, 4001, 300, 301,
                    "null", "hmac-sha-1-96", null, IK);
            client.del(3);
            assertTrue(daemon.received().get(1).startsWith("UPD pair=3 "));
            assertFalse(daemon.received().get(1).contains("ck="), "ealg=null needs no ck");
            assertEquals("DEL pair=3", daemon.received().get(2));
        }
    }

    @Test
    void daemonRefusalIsVisibleAndCarriesNoKeyBytes() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(socket(), command ->
                command.startsWith("HELLO") ? "OK version=1"
                        : command.startsWith("ADD") ? "ERR CONFLICT spi already in use" : "OK");
             GmIpsecClient client = new GmIpsecClient(socket().toString())) {
            GmIpsecException e = assertThrows(GmIpsecException.class,
                    () -> client.add(1, "192.0.2.10", "192.0.2.80", 4000, 4001, 300, 301,
                            "aes-cbc", "hmac-sha-1-96", CK, IK));
            assertTrue(e.getMessage().contains("ERR CONFLICT"), e.getMessage());
            assertFalse(e.getMessage().contains(CK_HEX), "no key bytes in an error");
            assertFalse(e.getMessage().contains(IK_HEX), "no key bytes in an error");
        }
    }

    @Test
    void unexpectedReplyIsVisible() throws IOException {
        try (FakeGmIpsecd daemon = new FakeGmIpsecd(socket(), command ->
                command.startsWith("HELLO") ? "OK version=1" : "OK pair=999");
             GmIpsecClient client = new GmIpsecClient(socket().toString())) {
            GmIpsecException e = assertThrows(GmIpsecException.class,
                    () -> client.add(1, "192.0.2.10", "192.0.2.80", 4000, 4001, 300, 301,
                            "aes-cbc", "hmac-sha-1-96", CK, IK));
            assertTrue(e.getMessage().contains("unexpected reply"), e.getMessage());
        }
    }

    @Test
    void unreachableDaemonFailsVisiblyWithoutKeys() {
        GmIpsecClient client = new GmIpsecClient(dir.resolve("absent.sock").toString());
        GmIpsecException e = assertThrows(GmIpsecException.class,
                () -> client.add(1, "192.0.2.10", "192.0.2.80", 4000, 4001, 300, 301,
                        "aes-cbc", "hmac-sha-1-96", CK, IK));
        assertTrue(e.getMessage().contains("connect failed"), e.getMessage());
        assertFalse(e.getMessage().contains(CK_HEX));
        assertFalse(e.getMessage().contains(IK_HEX));
    }

    @Test
    void noSocketPathIsRefusedNotDefaulted() {
        GmIpsecClient client = new GmIpsecClient(" ");
        GmIpsecException e = assertThrows(GmIpsecException.class, client::connect);
        assertTrue(e.getMessage().contains("socket path"), e.getMessage());
    }
}
