package et.epc.host.admin;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Guards every {@code /epc/**} path except {@code /epc/status}.
 *
 * <p>{@code X-EPC-Admin-Key} is compared in constant time with
 * {@code epc.admin.api-key} (env {@code EPC_ADMIN_API_KEY}). When no key is
 * configured the protected surface answers <b>503</b> (fail closed, never
 * open); a missing or wrong key answers <b>401</b>. The optional
 * {@code X-EPC-Actor} header is carried on {@link EpcAdminActor} for audit
 * attribution.</p>
 *
 * <p>{@code /epc/status} stays open because it reveals only up/down state.</p>
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
public class EpcAdminAuthFilter implements ContainerRequestFilter {

    private static final Logger LOG = LogManager.getLogger(EpcAdminAuthFilter.class);

    /** Header carrying the shared admin key (TASK W6). */
    public static final String KEY_HEADER = "X-EPC-Admin-Key";
    /** Optional header naming the operator/actor recorded in the audit log. */
    public static final String ACTOR_HEADER = "X-EPC-Actor";
    /** Longest accepted actor string (stored in a TEXT column, kept sane). */
    static final int MAX_ACTOR = 128;

    @ConfigProperty(name = "epc.admin.api-key")
    String adminApiKey;

    @Inject
    EpcAdminActor actor;

    @Override
    public void filter(ContainerRequestContext req) {
        String path = normalize(req.getUriInfo().getPath());
        String provided = req.getHeaderString(KEY_HEADER);
        Decision d = decide(path, adminApiKey, provided);
        switch (d) {
            case OPEN -> {
                return;
            }
            case NOT_CONFIGURED -> {
                // No key configured: the protected surface stays closed. Fail closed.
                LOG.warn("admin key not configured: refusing {}", path);
                req.abortWith(error(Response.Status.SERVICE_UNAVAILABLE,
                        "admin API not configured (epc.admin.api-key unset)"));
                return;
            }
            case UNAUTHORIZED -> {
                if (provided == null || provided.isEmpty()) {
                    req.abortWith(error(Response.Status.UNAUTHORIZED, "missing " + KEY_HEADER));
                } else {
                    LOG.warn("admin key mismatch for {}", path);
                    req.abortWith(error(Response.Status.UNAUTHORIZED, "invalid " + KEY_HEADER));
                }
                return;
            }
            case AUTHORIZED -> {
                // fall through to actor recording
            }
        }
        String hdr = req.getHeaderString(ACTOR_HEADER);
        if (actor != null) {
            actor.actor(clamp(hdr, MAX_ACTOR));
        }
    }

    /** What the filter must do for one request (pure, unit-testable). */
    enum Decision { OPEN, NOT_CONFIGURED, UNAUTHORIZED, AUTHORIZED }

    static Decision decide(String path, String configuredKey, String providedKey) {
        String p = normalize(path);
        // Closed by default: this filter sees JAX-RS resources only (health is a Vert.x route), and a path it
        // does not recognise, such as "epc;x/config", can still be one the router maps to a resource.
        if (isStatusPath(p)) {
            return Decision.OPEN;
        }
        if (configuredKey == null || configuredKey.isBlank()) {
            return Decision.NOT_CONFIGURED;
        }
        if (providedKey == null || providedKey.isEmpty()) {
            return Decision.UNAUTHORIZED;
        }
        return constantTimeEquals(providedKey, configuredKey)
                ? Decision.AUTHORIZED : Decision.UNAUTHORIZED;
    }

    /** {@code /epc/status} (and its trailing-slash form) is the only open path. */
    static boolean isStatusPath(String path) {
        return path.equals("epc/status") || path.equals("epc/status/");
    }

    /** JAX-RS hands out paths without the leading slash; normalize any form. */
    static String normalize(String path) {
        String p = path == null ? "" : path.trim();
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }

    /**
     * Constant-time comparison of the key bytes ({@link MessageDigest#isEqual}).
     * Length is not used as an early exit.
     */
    static boolean constantTimeEquals(String provided, String expected) {
        if (provided == null || expected == null) {
            return false;
        }
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    private static String clamp(String v, int max) {
        String s = v == null ? "" : v.trim();
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static Response error(Response.Status status, String message) {
        String json = "{\"error\":\"" + message.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\",\"status\":" + status.getStatusCode() + "}";
        return Response.status(status)
                .entity(json)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }
}
