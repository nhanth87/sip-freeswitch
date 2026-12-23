package et.elisa.epc;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * HTTP client for the EPC admin API ({@code docs/epc/admin-api.md}).
 *
 * <p>The shared key travels only in {@code X-EPC-Admin-Key} and the logged-in
 * operator in {@code X-EPC-Actor}; neither is ever put in a URL, a page, a log
 * line or an error. Responses are parsed as JSON and every text that leaves
 * this class is redacted of the key. Calls are bounded by a request timeout and
 * belong on a worker thread (the admin routes are blocking JAX-RS methods),
 * never on an SBB event thread.</p>
 */
@ApplicationScoped
public class EpcAdminClient implements EpcAdminPort {

    private static final Logger LOG = LogManager.getLogger(EpcAdminClient.class);
    private static final String KEY_HEADER = "X-EPC-Admin-Key";
    private static final String ACTOR_HEADER = "X-EPC-Actor";
    private static final int MAX_ACTOR = 128;
    private static final String REDACTED = "***redacted***";

    private final List<EpcNode> nodes;
    private final List<String> configErrors;
    private final String adminKey;
    private final long timeoutMs;
    private final HttpClient http;

    @Inject
    public EpcAdminClient(
            @ConfigProperty(name = "sf.epc.nodes", defaultValue = "") String nodesRaw,
            @ConfigProperty(name = "sf.epc.admin-key", defaultValue = "") String adminKey,
            @ConfigProperty(name = "sf.epc.timeout-ms", defaultValue = "4000") long timeoutMs,
            @ConfigProperty(name = "sf.epc.connect-timeout-ms", defaultValue = "2000") long connectTimeoutMs) {
        this(EpcNodes.parse(nodesRaw), adminKey, timeoutMs, connectTimeoutMs);
    }

    private EpcAdminClient(EpcNodes.Parsed parsed, String adminKey, long timeoutMs, long connectTimeoutMs) {
        this.nodes = parsed.nodes();
        this.configErrors = parsed.errors();
        this.adminKey = adminKey == null || "none".equalsIgnoreCase(adminKey.trim()) ? "" : adminKey;
        this.timeoutMs = timeoutMs <= 0 ? 4000 : timeoutMs;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs <= 0 ? 2000 : connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Explicit constructor for tests and tooling. */
    public EpcAdminClient(List<EpcNode> nodes, String adminKey, long timeoutMs, long connectTimeoutMs) {
        this(new EpcNodes.Parsed(nodes == null ? List.of() : List.copyOf(nodes), List.of()),
                adminKey, timeoutMs, connectTimeoutMs);
    }

    /** Entries of {@code sf.epc.nodes} that were ignored, with the reason. */
    public List<String> configErrors() {
        return configErrors;
    }

    /** Configured nodes in configuration order. */
    public List<EpcNode> nodes() {
        return nodes;
    }

    public boolean configured() {
        return !nodes.isEmpty();
    }

    /** Node by name, case-insensitive; {@code null} when not configured. */
    public EpcNode node(String name) {
        if (name == null) {
            return null;
        }
        for (EpcNode n : nodes) {
            if (n.named(name)) {
                return n;
            }
        }
        return null;
    }

    public boolean hasKey() {
        return !adminKey.isBlank();
    }

    @Override
    public EpcResponse get(EpcNode node, String path, String actor) {
        return exchange(node, "GET", path, null, null, actor, true);
    }

    @Override
    public EpcResponse getAnonymous(EpcNode node, String path) {
        return exchange(node, "GET", path, null, null, null, false);
    }

    @Override
    public EpcResponse send(EpcNode node, String method, String path, String body,
                            String contentType, String actor) {
        return exchange(node, method, path, body, contentType, actor, true);
    }

    private EpcResponse exchange(EpcNode node, String method, String path, String body,
                                 String contentType, String actor, boolean withKey) {
        Instant started = Instant.now();
        long start = System.nanoTime();
        if (node == null) {
            return new EpcResponse("", method, path, 0, "", null, "node not configured", 0, started);
        }
        String target = path == null || path.isBlank()
                ? "/" : (path.startsWith("/") ? path : "/" + path);
        URI uri;
        try {
            uri = URI.create(node.baseUrl() + target);
        } catch (IllegalArgumentException e) {
            return done(node, method, target, 0, "", null, "invalid target URI", start);
        }
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Accept", "application/json");
        if (withKey && !adminKey.isBlank()) {
            req.header(KEY_HEADER, adminKey);
        }
        String safeActor = actor(actor);
        if (!safeActor.isEmpty()) {
            req.header(ACTOR_HEADER, safeActor);
        }
        if (contentType != null && !contentType.isBlank()) {
            req.header("Content-Type", contentType);
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        req.method(method, publisher);
        try {
            HttpResponse<String> r = http.send(req.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Object json = EpcJson.parse(r.body());
            return done(node, method, target, r.statusCode(), r.body(), json, null, start);
        } catch (HttpTimeoutException e) {
            return done(node, method, target, 0, "", null,
                    "timeout after " + timeoutMs + " ms", start);
        } catch (ConnectException e) {
            return done(node, method, target, 0, "", null, "connection refused", start);
        } catch (IOException e) {
            return done(node, method, target, 0, "", null,
                    "unreachable: " + e.getClass().getSimpleName(), start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return done(node, method, target, 0, "", null, "interrupted", start);
        }
    }

    private EpcResponse done(EpcNode node, String method, String path, int status, String body,
                             Object json, String error, long startNanos) {
        long elapsed = (System.nanoTime() - startNanos) / 1_000_000L;
        String safeBody = redact(body);
        String safeError = redact(error);
        if (error != null) {
            LOG.warn("EPC admin {} {} on {} failed: {}", method, path, node.name(), safeError);
        }
        return new EpcResponse(node.name(), method, path, status, safeBody, json,
                safeError, elapsed, Instant.now());
    }

    /** Replace the admin key wherever a node echoes it. Never render it. */
    String redact(String text) {
        if (text == null || text.isEmpty() || adminKey.isBlank()) {
            return text;
        }
        return text.replace(adminKey, REDACTED);
    }

    private static String actor(String actor) {
        String a = actor == null ? "" : actor.trim().replace('\r', ' ').replace('\n', ' ');
        return a.length() <= MAX_ACTOR ? a : a.substring(0, MAX_ACTOR);
    }

    /** Encode one path segment (IMSI, APN, rule name) without changing its data. */
    public static String segment(String value) {
        if (value == null) {
            return "";
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** JSON object body from a map. */
    public static String json(Map<String, ?> body) {
        return EpcJson.write(body == null ? Map.of() : body);
    }
}
