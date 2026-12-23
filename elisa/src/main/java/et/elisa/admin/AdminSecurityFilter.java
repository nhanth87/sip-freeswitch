package et.elisa.admin;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.util.Set;

/**
 * S7: reject API keys carried in the query string (they leak to logs/history/referrers).
 * Admin auth uses the session cookie or the {@code X-SF-Admin-Key} header only.
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
public class AdminSecurityFilter implements ContainerRequestFilter {

    private static final Set<String> EXEMPT_PREFIXES = Set.of(
            // /admin/static is public assets; no secrets expected
            "/admin/static/"
    );

    @Override
    public void filter(ContainerRequestContext ctx) {
        String path = ctx.getUriInfo().getPath();
        if (path == null) {
            path = "";
        }
        String normalized = path.startsWith("/") ? path : "/" + path;
        if (!normalized.startsWith("/admin")) {
            return;
        }
        for (String ex : EXEMPT_PREFIXES) {
            if (normalized.startsWith(ex)) {
                return;
            }
        }
        // S7: never accept credentials in the URL.
        String key = ctx.getUriInfo().getQueryParameters().getFirst("key");
        if (key != null && !key.isBlank()) {
            ctx.abortWith(Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"ok\":false,\"message\":\"API key in query string is not accepted; use X-SF-Admin-Key header or session login\"}")
                    .type("application/json")
                    .build());
        }
    }
}
