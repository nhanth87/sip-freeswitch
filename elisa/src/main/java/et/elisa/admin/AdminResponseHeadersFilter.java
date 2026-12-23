package et.elisa.admin;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;

/**
 * S14: one place for the security headers of every admin answer.
 *
 * <p>{@code Cache-Control: no-store} + {@code Vary: HX-Request} on every admin
 * response except the public static assets (HTMX fragments and full pages alike),
 * a Content-Security-Policy that allows only same-origin resources plus the inline
 * bootstrap the templates already carry, {@code frame-ancestors 'none'} against
 * clickjacking and {@code X-Content-Type-Options: nosniff}.</p>
 */
@Provider
public class AdminResponseHeadersFilter implements ContainerResponseFilter {

    /**
     * No third-party origin is allowed: the console's fonts are a local stack and
     * its scripts are vendored under {@code /admin/static/}. {@code 'unsafe-inline'}
     * and {@code 'unsafe-eval'} are needed by the existing inline theme bootstrap and
     * by Alpine's expression evaluation.
     */
    public static final String CSP = "default-src 'self'; "
            + "script-src 'self' 'unsafe-inline' 'unsafe-eval'; "
            + "style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self'; connect-src 'self'; "
            + "object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'";

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        String path = request.getUriInfo() == null ? null : request.getUriInfo().getPath();
        apply(path, response.getHeaders());
    }

    /** Pure header decision so it can be tested without a JAX-RS runtime. */
    static void apply(String path, MultivaluedMap<String, Object> headers) {
        if (headers == null) {
            return;
        }
        String normalized = path == null ? "" : (path.startsWith("/") ? path : "/" + path);
        if (!normalized.equals("/admin") && !normalized.startsWith("/admin/")) {
            return;
        }
        headers.putSingle("Content-Security-Policy", CSP);
        headers.putSingle("X-Content-Type-Options", "nosniff");
        headers.putSingle("X-Frame-Options", "DENY");
        headers.putSingle("Referrer-Policy", "no-referrer");
        if (normalized.startsWith("/admin/static/")) {
            return;
        }
        headers.putSingle("Cache-Control", "no-store");
        headers.putSingle("Vary", "HX-Request");
    }
}
