package et.elisa.admin;

import et.elisa.bootstrap.StartupSecrets;
import et.elisa.persist.SfPortalUser;
import et.elisa.security.PasswordHasher;
import et.elisa.tenant.PortalUserService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;


/**
 * Portal auth (W15: no default credentials). The bootstrap ADMIN account exists only with
 * an operator-supplied {@code sf.admin.bootstrap-password}; its first login yields a
 * session that may do nothing but set a new password here ({@code /admin/account}) — no
 * admin/admin anywhere. The value of any credential is never logged.
 */
@ApplicationScoped
@Path("/admin/account")
public class PortalAuthService {
    public static final String COOKIE = "sf_session";
    public static final String ROLE_ADMIN = "ADMIN", ROLE_OPS = "OPS", ROLE_TENANT = "TENANT";
    /** MVNO hierarchy (jainslee-authz tenant-admin / user); legacy TENANT logins act as GD. */
    public static final String ROLE_GD = "GD", ROLE_USER = "USER";

    private static final Logger LOG = LogManager.getLogger(PortalAuthService.class);

    private final String secret;
    private final String bootstrapPassword;
    private final boolean lab;

    /** S8: in-memory per-username failure backoff (documented: a restart forgets it). */
    private final LoginThrottle throttle = new LoginThrottle();

    /** BCrypt of a random value: an unknown username still pays one verify (timing). */
    private volatile String dummyHash;

    /** BCrypt of the bootstrap password, computed at this start for the initial ADMIN insert. */
    private volatile String bootstrapHash;

    @Inject PortalUserService users;
    @Inject PasswordHasher hasher;
    @Inject DataSource ds;

    public PortalAuthService(
            @ConfigProperty(name = "sf.admin.session-hmac-secret") String secret,
            @ConfigProperty(name = "sf.admin.bootstrap-password") String bootstrapPassword,
            @ConfigProperty(name = "sf.lab", defaultValue = "false") boolean lab) {
        this.secret = secret;
        this.bootstrapPassword = bootstrapPassword;
        this.lab = lab;
    }

    void onStart(@Observes StartupEvent ev) {
        String password = requireBootstrapPassword(bootstrapPassword, lab);
        bootstrapHash = hasher.hash(password);
        dummyHash = hasher.hash("timing-equalizer-" + java.util.UUID.randomUUID());
        bootstrapAdminIfEmpty();
    }

    /**
     * W15: the first console credential must come from the environment — blank is a
     * start refusal, and the public lab value is allowed only under the lab switch
     * (WARN). Names the setting, never the value.
     */
    static String requireBootstrapPassword(String raw, boolean lab) {
        String password = raw == null ? "" : raw.trim();
        if (password.isBlank()) {
            throw new IllegalStateException("refusing to start: sf.admin.bootstrap-password"
                    + " (SF_ADMIN_BOOTSTRAP_PASSWORD) is unset — the admin console would have no"
                    + " first-credential. " + StartupSecrets.GEN_HINT + ".");
        }
        if (StartupSecrets.LAB_BOOTSTRAP_PASSWORD.equals(password) && !lab) {
            throw new IllegalStateException("refusing to start: sf.admin.bootstrap-password"
                    + " (SF_ADMIN_BOOTSTRAP_PASSWORD) is the public lab value — no admin/admin"
                    + " account may exist. Set it from the environment, or set SF_LAB=true (WARN).");
        }
        if (StartupSecrets.LAB_BOOTSTRAP_PASSWORD.equals(password)) {
            LOG.warn("LAB MODE (sf.lab=true): sf.admin.bootstrap-password is the public lab value —"
                    + " first login still forces a new password");
        }
        return password;
    }

    void bootstrapAdminIfEmpty() {
        // Several nodes can boot at once on one empty database: the first INSERT wins, the
        // others must not fail their own start on the duplicate key. Plain JDBC on the
        // injected DataSource: at StartupEvent there is no request context for Panache, and
        // a @Transactional self-call from onStart would bypass the interceptor.
        String count = "SELECT count(*) FROM sf_portal_user";
        String sql = """
                INSERT INTO sf_portal_user (username, password_hash, role, enabled, display_name, created_at, updated_at)
                VALUES ('admin', ?, ?, TRUE, 'Bootstrap ADMIN', now(), now())
                ON CONFLICT (username) DO NOTHING""";
        int created = 0;
        try (Connection c = ds.getConnection()) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(count)) {
                if (rs.next() && rs.getLong(1) > 0) {
                    return;
                }
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, bootstrapHash);
                ps.setString(2, ROLE_ADMIN);
                created = ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("bootstrap admin insert failed", e);
        }
        if (created == 1) {
            LOG.warn("Bootstrapped ADMIN user 'admin' from sf.admin.bootstrap-password — its first"
                    + " login may only set a new password (/admin/account)");
        }
    }

    /**
     * True while the stored hash still verifies the operator bootstrap password: the account
     * runs on the value the operator typed into an environment file, so the first login must
     * replace it. BCrypt salts every hash, so this must verify the password — comparing the
     * stored hash with a freshly computed one lost the first-login limit after a restart.
     */
    static boolean onBootstrapCredential(PasswordHasher hasher, String bootstrapPassword, String storedHash) {
        return hasher != null && storedHash != null && !storedHash.isBlank()
                && bootstrapPassword != null && !bootstrapPassword.isBlank()
                && hasher.verify(bootstrapPassword, storedHash);
    }

    private boolean onBootstrapCredential(SfPortalUser u) {
        return u != null && onBootstrapCredential(hasher, bootstrapPassword, u.passwordHash);
    }

    public Optional<Session> login(String username, String password) {
        if (username == null || password == null) {
            return Optional.empty();
        }
        String name = username.trim();
        if (throttle.retryAfterSeconds(name) > 0) {
            LOG.warn("admin login throttled user='{}'", name);
            return Optional.empty();
        }
        SfPortalUser u = users.find(name);
        // Always one bcrypt verify: an unknown user must not answer faster than a known one.
        String hash = u == null ? dummyHash : u.passwordHash;
        boolean passwordOk = hash != null && hasher.verify(password, hash);
        if (u == null || !u.enabled || !passwordOk) {
            throttle.failure(name);
            return Optional.empty();
        }
        throttle.success(name);
        boolean mustChange = onBootstrapCredential(u);
        Instant expiresAt = Instant.now().plusSeconds(8 * 3600);
        String token = SignedSessionCookie.issue(secret, u.username, u.role, u.tenantId,
                expiresAt, credentialTag(u.passwordHash));
        if (mustChange) {
            LOG.warn("first login of '{}' still on the bootstrap password — session is limited to"
                    + " setting a new password until it is changed", u.username);
        }
        return Optional.of(new Session(token, u.username, u.role, u.tenantId, expiresAt, mustChange));
    }

    /** S8: seconds the caller has to wait after repeated failures (0 = may try). */
    public long retryAfterSeconds(String username) {
        return throttle.retryAfterSeconds(username == null ? "" : username.trim());
    }

    /**
     * S8: a cookie is verified once, then re-checked against the current user row on
     * every use: a disabled or deleted login loses access, and role/tenant come from
     * the row (a demoted user cannot keep the old token's reach).
     */
    public Optional<Session> resolve(String cookieHeader) {
        String token = parseCookie(cookieHeader, COOKIE);
        return SignedSessionCookie.verify(secret, token)
                .flatMap(c -> {
                    if (users == null) {
                        // Manually constructed instance (unit tests): no user store to check.
                        return Optional.of(new Session(token, c.username(), c.role(),
                                c.tenantId(), c.expiresAt(), false));
                    }
                    SfPortalUser u = users.find(c.username());
                    // Only the bootstrap ADMIN account can be on the first-login credential;
                    // the bcrypt check is skipped for every other role.
                    boolean mustChange = u != null && ROLE_ADMIN.equals(u.role)
                            && onBootstrapCredential(u);
                    return revalidate(c, token, u, mustChange);
                });
    }

    /** Current row truth for one verified cookie; empty when the login is gone, disabled or re-keyed. */
    static Optional<Session> revalidate(SignedSessionCookie.Claims claims, String token,
                                        SfPortalUser u, boolean mustChange) {
        if (u == null || !u.enabled) {
            return Optional.empty();
        }
        // S8: a tagged cookie is bound to the password hash it was issued with, so a
        // rotated password ends the old session (legacy untagged cookies keep expiry).
        if (claims.credentialTag() != null
                && !claims.credentialTag().equals(credentialTag(u.passwordHash))) {
            return Optional.empty();
        }
        return Optional.of(new Session(token, u.username, u.role, u.tenantId,
                claims.expiresAt(), mustChange));
    }

    /** Short, signed fingerprint of the stored bcrypt hash (never the hash itself). */
    static String credentialTag(String passwordHash) {
        if (passwordHash == null || passwordHash.isBlank()) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(passwordHash.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---------------------------------------------------------------- account endpoints

    /** First-login (and any-time) own-password page — reachable with a must-change session. */
    @GET
    @Produces(MediaType.TEXT_HTML)
    public Response accountPage(@HeaderParam("Cookie") String cookie,
                                @QueryParam("error") String error) {
        Session session = resolve(cookie).orElse(null);
        if (session == null) {
            return Response.seeOther(URI.create("/admin/login")).build();
        }
        String banner = session.mustChangePassword()
                ? "<p class=\"hint\">First login: the bootstrap password is still in use. Set a new"
                        + " password — every console operation stays refused until it is changed.</p>"
                : "<p class=\"hint\">Signed in as " + esc(session.username())
                        + " — set a new password below.</p>";
        if (error != null && !error.isBlank()) {
            banner += "<p class=\"hint\">Current password or new password rejected — new password"
                    + " must differ from the current one and from the public lab value.</p>";
        }
        String csrf = AdminCsrf.token(AdminCsrf.material(session.token(), null));
        String body = "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"/>"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"/>"
                + "<title>ELISA account</title>"
                + "<meta name=\"sf-csrf\" content=\"" + esc(csrf) + "\"/>"
                + "<link rel=\"stylesheet\" href=\"/admin/static/admin.css\"/></head>"
                + "<body class=\"sf-login\"><div class=\"login-card\">"
                + "<h1 class=\"signal\">ELISA</h1><p class=\"hint\">SIP edge administration</p>"
                + banner
                + "<form method=\"post\" action=\"/admin/account/password\" style=\"margin-top:1.25rem\">"
                + "<input type=\"hidden\" name=\"csrf\" value=\"" + esc(csrf) + "\"/>"
                + "<label>Current password <input type=\"password\" name=\"currentPassword\""
                + " autocomplete=\"current-password\" required/></label>"
                + "<label>New password <input type=\"password\" name=\"newPassword\""
                + " autocomplete=\"new-password\" required minlength=\"8\"/></label>"
                + "<label>Repeat new password <input type=\"password\" name=\"confirm\""
                + " autocomplete=\"new-password\" required minlength=\"8\"/></label>"
                + "<button class=\"btn btn-primary\" type=\"submit\" style=\"width:100%;margin-top:.5rem\">"
                + "Set new password</button></form>"
                + "<p class=\"hint\" style=\"margin-top:1rem\"><a href=\"/admin\">Back to the console</a></p>"
                + "</div></body></html>";
        return Response.ok(body, MediaType.TEXT_HTML)
                .header("Cache-Control", "no-store")
                .build();
    }

    @POST
    @Path("/password")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response changeOwnPassword(@FormParam("currentPassword") String currentPassword,
                                      @FormParam("newPassword") String newPassword,
                                      @FormParam("confirm") String confirm,
                                      @FormParam("csrf") String csrf,
                                      @HeaderParam("X-SF-CSRF") String csrfHeader,
                                      @HeaderParam("X-Forwarded-Proto") String forwardedProto,
                                      @Context UriInfo uriInfo,
                                      @HeaderParam("Cookie") String cookie) {
        Session session = resolve(cookie).orElse(null);
        if (session == null) {
            return Response.seeOther(URI.create("/admin/login")).build();
        }
        AdminAccess.requireCsrf(new AdminAccess.Principal(session, false), csrf, csrfHeader);
        String current = currentPassword == null ? "" : currentPassword;
        String next = newPassword == null ? "" : newPassword.trim();
        SfPortalUser u = users.find(session.username());
        if (u == null || !hasher.verify(current, u.passwordHash)
                || next.length() < 8 || !next.equals(confirm == null ? "" : confirm.trim())
                || StartupSecrets.LAB_BOOTSTRAP_PASSWORD.equals(next)
                || hasher.verify(next, u.passwordHash)) {
            LOG.warn("password change rejected for '{}' (current password or policy)", session.username());
            return Response.seeOther(URI.create("/admin/account?error=1")).build();
        }
        u.passwordHash = hasher.hash(next);
        u.updatedAt = Instant.now();
        u.persist();
        LOG.info("admin console password changed for '{}' (bootstrap credential cleared if it was in use)",
                u.username);
        Instant expiresAt = Instant.now().plusSeconds(8 * 3600);
        String token = SignedSessionCookie.issue(secret, u.username, u.role, u.tenantId,
                expiresAt, credentialTag(u.passwordHash));
        String scheme = uriInfo == null ? null : uriInfo.getRequestUri().getScheme();
        return Response.seeOther(URI.create("/admin"))
                .header("Set-Cookie", setCookieHeader(token, cookieSecure(forwardedProto, scheme)))
                .build();
    }

    // ---------------------------------------------------------------- authorisation truth

    /**
     * Operator truth for every route: a must-change session (still on the bootstrap
     * credential) can do nothing but {@link #changeOwnPassword}.
     */
    public static boolean mayOperate(Session session, boolean apiKeyOk) {
        if (apiKeyOk) {
            return true;
        }
        return session != null && !session.mustChangePassword()
                && (ROLE_ADMIN.equals(session.role()) || ROLE_OPS.equals(session.role()));
    }

    public record Session(String token, String username, String role, String tenantId,
                          Instant expiresAt, boolean mustChangePassword) {
        public Session {
            expiresAt = expiresAt == null ? Instant.now() : expiresAt;
        }

        /** Convenience for callers with no first-login state (not on the bootstrap credential). */
        public Session(String token, String username, String role, String tenantId, Instant expiresAt) {
            this(token, username, role, tenantId, expiresAt, false);
        }

        public boolean isAdmin() {
            return !mustChangePassword && ROLE_ADMIN.equals(role());
        }

        public boolean isOps() {
            return !mustChangePassword && ROLE_OPS.equals(role());
        }

        /** GD (or legacy TENANT): director of one MVNO tenant. */
        public boolean isGd() {
            return !mustChangePassword && (ROLE_GD.equals(role()) || ROLE_TENANT.equals(role()));
        }

        public boolean isUser() {
            return !mustChangePassword && ROLE_USER.equals(role());
        }

        /** Any login bound to one tenant (GD, legacy TENANT, USER) — portal rail. */
        public boolean isTenantScoped() {
            return isGd() || isUser();
        }
    }

    public static String parseCookie(String cookieHeader, String name) {
        if (cookieHeader == null) {
            return null;
        }
        for (String part : cookieHeader.split(";")) {
            String item = part.trim();
            int eq = item.indexOf('=');
            if (eq > 0 && name.equals(item.substring(0, eq).trim())) {
                return item.substring(eq + 1).trim();
            }
        }
        return null;
    }

    public static String setCookieHeader(String token) {
        return setCookieHeader(token, false);
    }

    /**
     * S6: {@code Secure} whenever the browser reached us over HTTPS (direct TLS or the
     * TLS-terminating nginx ingress setting {@code X-Forwarded-Proto}). {@code SameSite=Lax}
     * is the strictest value that still lets an external link open the console signed in;
     * {@code Strict} would drop the cookie on every cross-site navigation.
     */
    public static String setCookieHeader(String token, boolean secure) {
        return COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=28800"
                + (secure ? "; Secure" : "");
    }

    /** True when the request arrived over HTTPS (direct or via a TLS proxy header). */
    public static boolean cookieSecure(String forwardedProto, String requestScheme) {
        return isHttps(requestScheme) || isHttps(forwardedProto);
    }

    private static boolean isHttps(String scheme) {
        return scheme != null && "https".equalsIgnoreCase(scheme.trim());
    }

    public static String clearCookieHeader() {
        return COOKIE + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0";
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
