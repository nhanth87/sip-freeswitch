package et.elisa.epc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Client behaviour against a real local HTTP server (JDK {@link HttpServer})
 * that answers as {@code docs/epc/admin-api.md} describes. No EPC node is used.
 */
class EpcAdminClientTest {

    private static final String KEY = "epc-secret-key-42";

    private HttpServer server;
    private int port;
    private EpcAdminClient client;
    private EpcNode node;
    private final AtomicReference<Headers> lastHeaders = new AtomicReference<>();
    private final AtomicReference<URI> lastUri = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile Consumer<HttpExchange> responder = EpcAdminClientTest::replyOk;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        port = server.getAddress().getPort();
        server.createContext("/", ex -> {
            lastHeaders.set(ex.getRequestHeaders());
            lastUri.set(ex.getRequestURI());
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            responder.accept(ex);
        });
        server.start();
        node = new EpcNode("hss", "http://127.0.0.1:" + port);
        client = new EpcAdminClient(List.of(node), KEY, 2000, 1000);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private static void replyOk(HttpExchange ex) {
        reply(ex, 200, "{\"status\":\"UP\",\"links\":{\"s6a\":{\"live\":true}}}");
    }

    private static void reply(HttpExchange ex, int status, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void sendsKeyAndActorAsHeadersAndNeverInTheUrl() {
        EpcResponse r = client.get(node, "/epc/admin/subscribers?limit=5", "alice");
        assertTrue(r.ok());
        assertEquals(KEY, lastHeaders.get().getFirst("X-EPC-Admin-Key"));
        assertEquals("alice", lastHeaders.get().getFirst("X-EPC-Actor"));
        assertFalse(lastUri.get().toString().contains(KEY), "key must not be in the URL");
        assertEquals("UP", r.text("status"));
        assertTrue(r.elapsedMs() >= 0);
    }

    @Test
    void anonymousStatusSendsNoKey() {
        client.getAnonymous(node, "/epc/status");
        assertNull(lastHeaders.get().getFirst("X-EPC-Admin-Key"));
        assertNull(lastHeaders.get().getFirst("X-EPC-Actor"));
    }

    @Test
    void noConfiguredKeyMeansNoHeader() {
        EpcAdminClient keyless = new EpcAdminClient(List.of(node), "", 2000, 1000);
        keyless.get(node, "/epc/admin/subscribers", "alice");
        assertNull(lastHeaders.get().getFirst("X-EPC-Admin-Key"));
    }

    @Test
    void sentinelNoneKeyMeansNoHeader() {
        // application.properties uses the :none sentinel for an unset env var (an empty
        // String config value fails to load); the client must treat it as unset.
        EpcAdminClient sentinel = new EpcAdminClient(List.of(node), "none", 2000, 1000);
        sentinel.get(node, "/epc/admin/subscribers", "alice");
        assertNull(lastHeaders.get().getFirst("X-EPC-Admin-Key"));
    }

    @Test
    void actorHeaderCannotInjectAnotherHeader() {
        client.get(node, "/epc/status", "a\r\nX-Evil: 1");
        String actor = lastHeaders.get().getFirst("X-EPC-Actor");
        assertFalse(actor.contains("\r"));
        assertFalse(actor.contains("\n"));
        assertNull(lastHeaders.get().getFirst("X-Evil"));
    }

    @Test
    void keepsTheHttpErrorStatus() {
        for (int status : new int[] {400, 401, 404, 409, 503}) {
            responder = ex -> reply(ex, status, "{\"error\":\"nope\",\"status\":" + status + "}");
            EpcResponse r = client.get(node, "/epc/admin/subscribers/1", "alice");
            assertFalse(r.ok());
            assertEquals(status, r.status());
            assertEquals("nope", r.text("error"));
            assertEquals(status == 401 ? "UNAUTHORIZED" : status == 503 ? "UNAVAILABLE"
                    : status == 404 ? "NOT FOUND" : status == 409 ? "CONFLICT"
                    : status == 400 ? "BAD REQUEST" : "HTTP " + status, r.state());
        }
    }

    @Test
    void slowNodeTimesOut() {
        responder = ex -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        };
        EpcAdminClient shortTimeout = new EpcAdminClient(List.of(node), KEY, 120, 1000);
        EpcResponse r = shortTimeout.get(node, "/epc/admin/subscribers", "alice");
        assertEquals(0, r.status());
        assertEquals("TIMEOUT", r.state());
        assertTrue(r.error().contains("120 ms"));
    }

    @Test
    void downNodeIsUnreachableNotEmpty() {
        server.stop(0);
        server = null;
        EpcResponse r = client.get(node, "/epc/admin/subscribers", "alice");
        assertEquals(0, r.status());
        assertEquals("UNREACHABLE", r.state());
        assertTrue(r.error().contains("refused") || r.error().contains("unreachable"));
        assertTrue(r.body().isEmpty());
        assertTrue(r.object().isEmpty());
    }

    @Test
    void keyIsRedactedWhenTheNodeEchoesIt() {
        responder = ex -> reply(ex, 401, "{\"error\":\"invalid X-EPC-Admin-Key: " + KEY + "\"}");
        EpcResponse r = client.get(node, "/epc/admin/subscribers", "alice");
        assertFalse(r.body().contains(KEY), "the key must never leave the client");
        assertTrue(r.body().contains("***redacted***"));
        assertEquals("UNAUTHORIZED", r.state());
    }

    @Test
    void invalidJsonKeepsTheRawBody() {
        responder = ex -> reply(ex, 200, "not json at all");
        EpcResponse r = client.get(node, "/epc/status", null);
        assertTrue(r.ok());
        assertNull(r.json());
        assertEquals("not json at all", r.body());
        assertTrue(r.object().isEmpty());
    }

    @Test
    void writesSendBodyAndContentType() {
        responder = ex -> reply(ex, 200, "{\"applied\":true}");
        EpcResponse r = client.send(node, "PUT", "/epc/config/epc.up.urr.mode", "poll",
                "text/plain", "alice");
        assertTrue(r.ok());
        assertEquals("poll", lastBody.get());
        assertTrue(lastHeaders.get().getFirst("Content-Type").startsWith("text/plain"));
    }

    @Test
    void segmentEncodesWithoutChangingData() {
        assertEquals("001010000000001", EpcAdminClient.segment("001010000000001"));
        assertEquals("a%20b%2Fc", EpcAdminClient.segment("a b/c"));
        assertEquals("", EpcAdminClient.segment(null));
    }

    @Test
    void nodeLookupIsCaseInsensitiveAndMissingIsNull() {
        assertEquals(node, client.node("HSS"));
        assertNull(client.node("pcrf"));
        assertTrue(client.configured());
        assertFalse(new EpcAdminClient(List.of(), "", 1, 1).configured());
    }
}
