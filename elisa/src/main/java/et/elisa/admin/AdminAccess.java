package et.elisa.admin;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

/**
 * One place for "who is calling" on the admin console: the HMAC session cookie
 * ({@link PortalAuthService}) or the {@code X-SF-Admin-Key} header (S1/S6/S7).
 *
 * <p>An API-key caller keeps the console's full ADMIN reach (W11 semantics). A
 * session is an <em>operator</em> only for ADMIN/OPS; tenant-scoped roles
 * (TENANT/GD/USER) are merely authenticated and may only use the scoped
 * portal/profile/session/CDR views. Missing credentials answer 401, a known
 * principal without the role answers 403.</p>
 */
public final class AdminAccess {

    private AdminAccess() {
    }

    /** The resolved caller of one admin request. */
    public record Principal(PortalAuthService.Session session, boolean apiKey) {

        public boolean authenticated() {
            return apiKey || session != null;
        }

        public boolean operator() {
            return apiKey || (session != null && PortalAuthService.mayOperate(session, false));
        }

        public boolean admin() {
            return apiKey || (session != null && session.isAdmin());
        }

        public String role() {
            return apiKey ? PortalAuthService.ROLE_ADMIN : session == null ? "" : session.role();
        }

        public String tenantId() {
            return session == null ? null : session.tenantId();
        }

        /**
         * Session stand-in for API-key callers (ADMIN, no tenant): W11 routes passed such
         * a session to services that expect an actor. Never a real cookie session.
         */
        public PortalAuthService.Session adminSession() {
            return session != null ? session
                    : new PortalAuthService.Session("", "api-key", PortalAuthService.ROLE_ADMIN,
                            null, java.time.Instant.now(), false);
        }
    }

    /** Resolve the cookie session (re-validated) and the API key of one request. */
    public static Principal resolve(PortalAuthService auth, String configuredKey,
                                    String cookie, String key, String keyQ) {
        PortalAuthService.Session session = auth == null ? null : auth.resolve(cookie).orElse(null);
        boolean apiKey = AdminCredentials.keyOk(configuredKey, key, keyQ);
        return new Principal(session, apiKey);
    }

    public static Principal requireAuthenticated(Principal p) {
        if (p == null || !p.authenticated()) {
            throw unauthorized();
        }
        return p;
    }

    public static Principal requireOperator(Principal p) {
        requireAuthenticated(p);
        if (!p.operator()) {
            throw forbidden("operator access required");
        }
        return p;
    }

    public static Principal requireAdmin(Principal p) {
        requireAuthenticated(p);
        if (!p.admin()) {
            throw forbidden("ADMIN only");
        }
        return p;
    }

    /**
     * S6: a cookie session is an <em>ambient</em> credential, so every state-changing
     * request made with one must carry the CSRF token of that session (header for
     * HTMX/JSON, hidden form field for plain posts). An explicit API-key header is not
     * ambient and needs no token.
     */
    public static void requireCsrf(Principal p, String formToken, String headerToken) {
        if (p == null || p.session() == null || p.apiKey()) {
            return;
        }
        String presented = headerToken != null && !headerToken.isBlank() ? headerToken : formToken;
        if (!AdminCsrf.valid(AdminCsrf.material(p.session().token(), null), presented)) {
            throw forbidden("CSRF token missing or invalid");
        }
    }

    /** Token to embed in the forms/meta of a page rendered for this principal. */
    public static String csrfToken(Principal p, String configuredKey) {
        if (p == null) {
            return "";
        }
        if (p.session() != null) {
            return AdminCsrf.token(AdminCsrf.material(p.session().token(), null));
        }
        if (p.apiKey()) {
            return AdminCsrf.token(AdminCsrf.material(null, configuredKey));
        }
        return "";
    }

    public static WebApplicationException unauthorized() {
        return new WebApplicationException(Response.status(Response.Status.UNAUTHORIZED)
                .entity("authentication required")
                .build());
    }

    public static WebApplicationException forbidden(String message) {
        return new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                .entity(message)
                .build());
    }
}
