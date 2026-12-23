package et.elisa.admin;

import et.elisa.acl.SipIngressAclService;
import et.elisa.esl.EslClient;
import et.elisa.esl.FsLinkStatusService;
import et.elisa.metrics.SipCpsMetrics;
import et.elisa.tenant.TenantService;
import et.elisa.persist.*;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;
import java.net.URI;
import java.util.*;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Path("/admin")
public class AdminRoutes {

    @Inject AdminPageRenderer pages;
    @Inject AdminNavRenderer nav;
    @Inject PortalAuthService auth;
    @Inject SipCpsMetrics metrics;
    @Inject FsLinkStatusService fs;
    @Inject EslClient esl;
    @Inject SipIngressAclService sipAcl;
    @Inject et.elisa.media.MediaIceTurnPolicy mediaPolicy;
    @Inject et.elisa.tenant.TenantService tenantService;

    @ConfigProperty(name = "sf.admin.api-key")
    String apiKey;

    @ConfigProperty(name = "sip.trunk.domain", defaultValue = "freeswitch.lab")
    String sipRealm;

    /** This node's identity, shown where a single-node view could be mistaken for the fleet. */
    @ConfigProperty(name = "sf.cluster.node-id", defaultValue = "elisa-1")
    String nodeId;

    @GET
    @Produces(MediaType.TEXT_HTML)
    public Response dashboard(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ) {
        return page("index.html", cookie, key, keyQ, true, "/admin");
    }

    @GET
    @Path("/portal")
    @Produces(MediaType.TEXT_HTML)
    public Response portal(@HeaderParam("Cookie") String cookie,
                           @HeaderParam("X-SF-Admin-Key") String key,
                           @QueryParam("key") String keyQ) {
        return page("portal.html", cookie, key, keyQ, true, "/admin/portal");
    }

    @GET
    @Path("/login")
    @Produces(MediaType.TEXT_HTML)
    public Response loginPage(@HeaderParam("Cookie") String cookie,
                              @QueryParam("error") String error) {
        return page("login.html", cookie, null, null, false, "/admin/login", error, null, null);
    }

    @POST
    @Path("/login")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response login(@FormParam("username") String username, @FormParam("password") String password,
                          @HeaderParam("X-Forwarded-Proto") String forwardedProto,
                          @Context UriInfo uriInfo) {
        Optional<PortalAuthService.Session> session = auth.login(username, password);
        if (session.isPresent()) {
            PortalAuthService.Session s = session.get();
            // W15: a session still on the bootstrap credential goes straight to the
            // one page it may use; every other console route also refuses it.
            String dest = s.mustChangePassword() ? "/admin/account"
                    : s.isGd() || s.isUser() ? "/admin/mvno" : "/admin";
            String scheme = uriInfo == null ? null : uriInfo.getRequestUri().getScheme();
            return Response.seeOther(URI.create(dest))
                    .header("Set-Cookie", PortalAuthService.setCookieHeader(s.token(),
                            PortalAuthService.cookieSecure(forwardedProto, scheme)))
                    .build();
        }
        String error = auth.retryAfterSeconds(username) > 0 ? "throttled" : "invalid";
        return Response.seeOther(URI.create("/admin/login?error=" + error)).build();
    }

    /** S6: logout is a state change, so it is POST-only (the rail renders a form). */
    @POST
    @Path("/logout")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response logout(@HeaderParam("Cookie") String cookie,
                           @FormParam("csrf") String csrf,
                           @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, null, null);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        return Response.seeOther(URI.create("/admin/login"))
                .header("Set-Cookie", PortalAuthService.clearCookieHeader())
                .build();
    }

    @GET
    @Path("/{page: sofia|gateways|directory|dialplan|acl|calls|cdr|system|conferences|ivr|callcenter|recordings|esl|codecs|ice|tenants|users}")
    @Produces(MediaType.TEXT_HTML)
    public Response namedPage(@PathParam("page") String page,
                              @HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ,
                              @HeaderParam("HX-Request") String hx,
                              @QueryParam("error") String error,
                              @QueryParam("created") String created,
                              @QueryParam("saved") String saved) {
        if ("codecs".equals(page)) {
            return Response.seeOther(URI.create("/admin/ice")).build();
        }
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        if ("ice".equals(page) && !p.authenticated()) {
            return hx != null && "true".equalsIgnoreCase(hx)
                    ? Response.status(401).header("HX-Redirect", "/admin/login").build()
                    : Response.seeOther(URI.create("/admin/login")).build();
        }
        if (isRestrictedAdminPage(page) && !p.operator()) {
            if (hx != null && "true".equalsIgnoreCase(hx)) {
                return Response.status(p.authenticated() ? 403 : 401).header("HX-Redirect", "/admin/login").build();
            }
            return p.authenticated()
                    ? Response.status(403).entity("operator access required").build()
                    : Response.seeOther(URI.create("/admin/login")).build();
        }
        if (isAdminOnlyPage(page) && !p.admin()) {
            return Response.status(403).entity("ADMIN only").build();
        }
        String template = "ice".equals(page) ? "ice.html" : page + ".html";
        return page(template, cookie, key, keyQ, true,
                "/admin/" + ("ice".equals(page) ? "ice" : page), error, created, saved);
    }

    @GET
    @Path("/static/{asset}")
    public Response staticAsset(@PathParam("asset") String asset) {
        byte[] body = pages.staticAsset(asset);
        if (body == null) {
            return Response.status(404).build();
        }
        String type = asset.endsWith(".css") ? "text/css"
                : asset.endsWith(".js") ? "application/javascript" : "application/octet-stream";
        return Response.ok(body, type).build();
    }

    /** S1: rates are operational data — any authenticated principal, never anonymous. */
    @GET
    @Path("/rates")
    @Produces(MediaType.TEXT_HTML)
    public String rates(@HeaderParam("Cookie") String cookie,
                        @HeaderParam("X-SF-Admin-Key") String key,
                        @QueryParam("key") String keyQ) {
        AdminAccess.requireAuthenticated(principal(cookie, key, keyQ));
        return renderRates();
    }

    /** S1: ESL link/channel state is operator data. */
    @GET
    @Path("/links/fs")
    @Produces(MediaType.TEXT_HTML)
    public String linksFsHtml(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ) {
        AdminAccess.requireOperator(principal(cookie, key, keyQ));
        return renderFsStatus();
    }

    @GET
    @Path("/partial/{name: fs-status|calls-rows|cdr-rows|gateway-rows|extension-rows|dialplan-rows|acl-rows|conference-rows|recording-rows|queue-rows}")
    @Produces(MediaType.TEXT_HTML)
    public String partial(@PathParam("name") String name,
                          @HeaderParam("Cookie") String cookie,
                          @HeaderParam("X-SF-Admin-Key") String key,
                          @QueryParam("key") String keyQ) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        if ("cdr-rows".equals(name)) {
            return cdrRowsHtml(p);
        }
        if ("extension-rows".equals(name)) {
            return extensionRowsHtml(p);
        }
        // S1: every other fragment exposes operational or call data.
        AdminAccess.requireOperator(p);
        return switch (name) {
            case "fs-status" -> renderFsStatus();
            case "gateway-rows" -> rows(SfGateway.<SfGateway>listAll().stream()
                    .map(g -> "<tr><td>" + esc(g.name) + "</td><td>" + esc(g.profile) + "</td><td>"
                            + g.enabled + "</td></tr>")
                    .collect(Collectors.joining()), "name|profile|enabled");
            case "dialplan-rows" -> dialplanRowsHtml(p);
            case "acl-rows" -> aclRowsHtml(p);
            case "conference-rows" -> rows(SfConferenceProfile.<SfConferenceProfile>listAll().stream()
                    .map(c -> "<tr><td>" + esc(c.name) + "</td></tr>")
                    .collect(Collectors.joining()), "name");
            case "recording-rows" -> rows(SfRecording.<SfRecording>listAll().stream()
                    .map(AdminRoutes::recordingRow)
                    .collect(Collectors.joining()), "call uuid");
            case "queue-rows" -> rows(SfQueue.<SfQueue>listAll().stream()
                    .map(q -> "<tr><td>" + esc(q.name) + "</td><td>" + esc(q.strategy) + "</td></tr>")
                    .collect(Collectors.joining()), "name|strategy");
            case "calls-rows" -> callsRowsHtml();
            default -> throw AdminAccess.forbidden("unknown fragment");
        };
    }

    private String renderRates() {
        Map<String, Object> st = fs.status();
        boolean live = eslLive(st);
        return pages.partial("rates.html", Map.of(
                "{{INVITES}}", Long.toString(metrics.inviteCount()),
                "{{REJECTS}}", Long.toString(metrics.rejectCount()),
                "{{DIALOGS}}", Long.toString(metrics.activeDialogs()),
                "{{ESL_BADGE_CLASS}}", live ? "badge-live" : "badge-down",
                "{{ESL_LABEL}}", live ? "LIVE" : "DOWN",
                "{{CHANNELS}}", String.valueOf(st.getOrDefault("channels", 0))));
    }

    private String renderFsStatus() {
        Map<String, Object> st = fs.status();
        boolean live = eslLive(st);
        Object sofia = st.get("sofia");
        return pages.partial("fs-status.html", Map.of(
                "{{ESL_BADGE_CLASS}}", live ? "badge-live" : "badge-down",
                "{{ESL_LABEL}}", live ? "LIVE" : "DOWN",
                "{{CHANNELS}}", String.valueOf(st.getOrDefault("channels", 0)),
                "{{NODE_SCOPE}}", esc(nodeId == null ? "elisa-1" : nodeId),
                "{{SOFIA_STATUS}}", esc(sofia == null || String.valueOf(sofia).isBlank()
                        ? (live ? "(empty answer)" : "(ESL down)") : String.valueOf(sofia))));
    }

    private static boolean eslLive(Map<String, Object> st) {
        return Boolean.TRUE.equals(st.get("eslLive"))
                || "true".equalsIgnoreCase(String.valueOf(st.get("eslLive")));
    }

    private String aclRowsHtml(AdminAccess.Principal p) {
        String csrf = AdminAccess.csrfToken(p, apiKey);
        String body = SfAclEntry.<SfAclEntry>list("listName", SipIngressAclService.LIST_SIP_INGRESS).stream()
                .map(a -> "<tr><td>" + a.id + "</td><td>" + esc(a.cidr) + "</td><td>"
                        + esc(a.action) + "</td><td>" + a.enabled
                        + "</td><td><form method=\"post\" action=\"/admin/acl/delete\" style=\"display:inline\">"
                        + "<input type=\"hidden\" name=\"id\" value=\"" + a.id + "\"/>"
                        + "<input type=\"hidden\" name=\"csrf\" value=\"" + esc(csrf) + "\"/>"
                        + "<button type=\"submit\">Remove</button></form></td></tr>")
                .collect(Collectors.joining());
        String policy = "ACL enabled=" + sipAcl.isEnabled()
                + " default=" + sipAcl.defaultAction()
                + " loadedRules=" + sipAcl.ruleCount()
                + " — only <b>allow</b> CIDRs may send SIP; others get 403.";
        if (body.isBlank()) {
            return "<p class=\"hint\">" + policy + "</p><p class=\"mono\">No sip-ingress rules — "
                    + ("deny".equalsIgnoreCase(sipAcl.defaultAction())
                    ? "all SIP peers blocked until you approve an IP."
                    : "default allow.")
                    + "</p>";
        }
        return "<p class=\"hint\">" + policy + "</p>" + rows(body, "id|cidr|action|enabled|");
    }

    /**
     * S11: dialplan rules are real routing control (the park path evaluates them in
     * {@code FsCallControl}, 2 s cache), so the page gets CRUD instead of a list that
     * implied control it did not have.
     *
     * <p>Tenant scoping (review 20261222-0511 finding 3): a non-admin session sees
     * only its accessible tenants' rules - a global rule (no tenant) affects every
     * call, so it is ADMIN-only, like the IVR pages. An API-key caller keeps ADMIN
     * reach.</p>
     */
    private String dialplanRowsHtml(AdminAccess.Principal p) {
        String csrf = AdminAccess.csrfToken(p, apiKey);
        String body = dialplanVisibleRules(SfDialplanRule.listAll(), p, tenantService)
                .stream()
                .sorted(Comparator.comparingInt((SfDialplanRule r) -> r.priority)
                        .thenComparingLong(r -> r.id == null ? 0L : r.id))
                .map(r -> "<tr><td>" + r.id + "</td><td class=\"mono\">" + esc(r.tenantId)
                        + "</td><td>" + esc(r.name) + "</td><td class=\"mono\">" + esc(r.destination)
                        + "</td><td class=\"mono\">" + esc(r.action) + "</td><td>" + r.priority
                        + "</td><td>" + r.enabled
                        + "</td><td><form method=\"post\" action=\"/admin/dialplan/delete\" style=\"display:inline\">"
                        + "<input type=\"hidden\" name=\"id\" value=\"" + r.id + "\"/>"
                        + "<input type=\"hidden\" name=\"csrf\" value=\"" + esc(csrf) + "\"/>"
                        + "<button type=\"submit\">Remove</button></form></td></tr>")
                .collect(Collectors.joining());
        return rows(body, "id|tenant|name|destination|action|priority|enabled|");
    }

    /**
     * One rule for list, create and delete (review 20261222-0511 finding 3): an ADMIN
     * or API-key caller may manage every rule; a session may manage a rule of a
     * tenant it can access, and never a global rule (tenant {@code null}), which
     * applies to every call.
     */
    static boolean mayManageDialplanRule(AdminAccess.Principal p, String ruleTenantId,
                                         TenantService tenants) {
        if (p == null) {
            return false;
        }
        if (p.admin()) {
            return true;
        }
        return ruleTenantId != null && tenants != null
                && tenants.canAccess(p.session(), ruleTenantId);
    }

    /**
     * The list filter of the dialplan page, as a unit so the scoping is testable
     * without the database: a non-admin sees only rules of its accessible
     * tenants - a global rule (no tenant) applies to every call.
     */
    static List<SfDialplanRule> dialplanVisibleRules(List<SfDialplanRule> rules,
                                                      AdminAccess.Principal p,
                                                      TenantService tenants) {
        return rules.stream()
                .filter(r -> mayManageDialplanRule(p, r.tenantId, tenants))
                .collect(Collectors.toList());
    }

    /**
     * The create/delete tenant check (same rule as the list filter): a global
     * rule (no tenant) is admin-only; a tenant rule needs access to its tenant.
     */
    static void requireDialplanRuleManagedBy(AdminAccess.Principal p, String ruleTenantId,
                                             TenantService tenants) {
        if (!mayManageDialplanRule(p, ruleTenantId, tenants)) {
            throw AdminAccess.forbidden(ruleTenantId == null
                    ? "a global dialplan rule is admin-only"
                    : "tenant not accessible");
        }
    }

    /**
     * The delete path check for one rule: the same rule as the list filter and
     * the create path.
     */
    static void requireDialplanRuleManagedBy(AdminAccess.Principal p, SfDialplanRule rule,
                                             TenantService tenants) {
        requireDialplanRuleManagedBy(p, rule.tenantId, tenants);
    }

    /**
     * Range checks for a dialplan rule: the destination is a Java regex the park path
     * compiles, the action becomes a bridge target (so no CR/LF may reach an ESL
     * command), and the priority orders first-match-wins.
     *
     * @return an error code for the {@code ?error=} banner, or {@code null} when valid
     */
    static String dialplanError(String name, String destination, String action, String priority) {
        if (name == null || name.isBlank() || name.trim().length() > 64) {
            return "name";
        }
        if (destination == null || destination.isBlank() || destination.trim().length() > 255) {
            return "destination";
        }
        try {
            java.util.regex.Pattern.compile(destination.trim());
        } catch (java.util.regex.PatternSyntaxException e) {
            return "destination";
        }
        if (action == null || action.isBlank() || action.trim().length() > 255
                || action.indexOf('\r') >= 0 || action.indexOf('\n') >= 0) {
            return "rule-action";
        }
        try {
            int pr = Integer.parseInt(priority == null ? "" : priority.trim());
            if (pr < 1 || pr > 9999) {
                return "priority";
            }
        } catch (NumberFormatException e) {
            return "priority";
        }
        return null;
    }

    @POST
    @Path("/dialplan")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response createDialplanRule(@FormParam("name") String name,
                                       @FormParam("destination") String destination,
                                       @FormParam("action") String action,
                                       @FormParam("priority") String priority,
                                       @FormParam("tenantId") String tenantId,
                                       @HeaderParam("Cookie") String cookie,
                                       @HeaderParam("X-SF-Admin-Key") String key,
                                       @QueryParam("key") String keyQ,
                                       @FormParam("csrf") String csrf,
                                       @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        String error = dialplanError(name, destination, action, priority);
        if (error != null) {
            return Response.seeOther(URI.create("/admin/dialplan?error=" + error)).build();
        }
        String ruleTenant = tenantId == null || tenantId.isBlank() ? null : tenantId.trim();
        requireDialplanRuleManagedBy(p, ruleTenant, tenantService);
        SfDialplanRule rule = new SfDialplanRule();
        rule.tenantId = ruleTenant;
        rule.name = name.trim();
        rule.destination = destination.trim();
        rule.action = action.trim();
        rule.priority = Integer.parseInt(priority.trim());
        rule.enabled = true;
        rule.persist();
        return Response.seeOther(URI.create("/admin/dialplan?saved=rule")).build();
    }

    @POST
    @Path("/dialplan/delete")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response deleteDialplanRule(@FormParam("id") Long id,
                                       @HeaderParam("Cookie") String cookie,
                                       @HeaderParam("X-SF-Admin-Key") String key,
                                       @QueryParam("key") String keyQ,
                                       @FormParam("csrf") String csrf,
                                       @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        if (id != null) {
            SfDialplanRule rule = SfDialplanRule.findById(id);
            if (rule == null) {
                return Response.seeOther(URI.create("/admin/dialplan")).build();
            }
            // Review 20261222-0511 finding 3: the create path checks the tenant, so must
            // the delete (same rule as IvrAdminRoutes' menu publish). A global rule
            // (no tenant) is admin-only. An OPS session may only remove its own
            // tenants' rules. See mayManageDialplanRule.
            requireDialplanRuleManagedBy(p, rule, tenantService);
            SfDialplanRule.deleteById(id);
        }
        return Response.seeOther(URI.create("/admin/dialplan")).build();
    }

    /**
     * S11: a recording row carries the call UUID only. The console cannot play,
     * download or delete the file, so printing its filesystem path leaks host layout
     * for no usable action.
     */
    static String recordingRow(SfRecording r) {
        return "<tr><td class=\"mono\">" + esc(r.callUuid) + "</td></tr>";
    }

    private String callsRowsHtml() {
        String raw = esl.api("show channels as delim |");
        var channels = CallChannelParser.parse(raw);
        if (channels.isEmpty()) {
            return "<p class=\"hint\">" + AdminPageRenderer.esc(
                    raw.isBlank() || raw.startsWith("-ERR")
                            ? "No active channels / ESL down"
                            : "No channels") + "</p>";
        }
        StringBuilder rows = new StringBuilder();
        for (var c : channels) {
            rows.append("<tr><td class=\"mono\">").append(esc(c.uuid())).append("</td>")
                    .append("<td>").append(esc(c.caller())).append("</td>")
                    .append("<td>").append(esc(c.callee())).append("</td>")
                    .append("<td>").append(esc(c.state())).append("</td>")
                    .append("<td>").append(esc(c.callstate())).append("</td>")
                    .append("<td class=\"mono\">").append(esc(c.created())).append("</td>")
                    .append("<td class=\"hangup-cell\" data-uuid=\"").append(esc(c.uuid()))
                    .append("\"></td></tr>");
        }
        return pages.partial("calls-rows.html", Map.of(
                "{{ROWS}}", rows.toString(),
                "{{EMPTY}}", ""));
    }

    /** S1/S4b: CDR is scoped by role, never whole-tenant for a USER login. */
    private String cdrRowsHtml(AdminAccess.Principal p) {
        if (!p.authenticated()) {
            throw AdminAccess.unauthorized();
        }
        String userMsisdn = null;
        if (p.session() != null && p.session().isUser()) {
            SfPortalUser u = SfPortalUser.findById(p.session().username());
            userMsisdn = u == null ? null : u.msisdn;
        }
        CdrFilter filter = cdrFilter(p.session(), p.apiKey(), userMsisdn);
        List<SfCdr> list = switch (filter.scope()) {
            case ALL -> SfCdr.find("order by startTime desc, id desc").page(0, CDR_PAGE).list();
            case RESELLER -> SfCdr.find("resellerId = ?1 order by startTime desc, id desc", filter.value())
                    .page(0, CDR_PAGE).list();
            case TENANT -> SfCdr.find("tenantId = ?1 order by startTime desc, id desc", filter.value())
                    .page(0, CDR_PAGE).list();
            case MSISDN -> filter.tenantId() == null
                    ? SfCdr.find("msisdn = ?1 order by startTime desc, id desc", filter.value())
                            .page(0, CDR_PAGE).list()
                    : SfCdr.find("msisdn = ?1 and tenantId = ?2 order by startTime desc, id desc",
                            filter.value(), filter.tenantId()).page(0, CDR_PAGE).list();
            case DENY -> throw AdminAccess.forbidden("CDR requires a tenant or MSISDN scope");
        };
        String body = list.stream()
                .map(c -> "<tr><td class=\"mono\">" + esc(String.valueOf(c.startTime != null ? c.startTime : c.createdAt))
                        + "</td><td class=\"mono\">" + esc(c.callUuid) + "</td><td>" + esc(c.sender)
                        + "</td><td>" + esc(c.recipient) + "</td><td>" + esc(String.valueOf(c.duration))
                        + "</td><td>" + esc(c.hangupCause != null ? c.hangupCause : c.status)
                        + "</td><td class=\"mono\">" + esc(c.sipCallId)
                        + "</td><td class=\"mono\">" + esc(c.icid)
                        + "</td><td class=\"mono\">" + esc(c.msisdn)
                        + "</td><td class=\"mono\">" + esc(c.tenantId) + "</td></tr>")
                .collect(Collectors.joining());
        if (body.isBlank()) {
            return "<p class=\"hint\">No CDR rows</p>";
        }
        return rows(body, "time|uuid|caller|callee|duration|hangup|sip_call_id|icid|msisdn|tenant");
    }

    private static final int CDR_PAGE = 100;

    enum CdrScope { ALL, RESELLER, TENANT, MSISDN, DENY }

    record CdrFilter(CdrScope scope, String value, String tenantId) {
        CdrFilter(CdrScope scope, String value) {
            this(scope, value, null);
        }

        static final CdrFilter DENY = new CdrFilter(CdrScope.DENY, null);
    }

    /**
     * Pure scope decision for CDR reads: ADMIN/key see everything, OPS its reseller
     * rows, GD/TENANT their tenant, USER only its own MSISDN inside its tenant.
     */
    static CdrFilter cdrFilter(PortalAuthService.Session s, boolean keyOk, String userMsisdn) {
        if (keyOk || (s != null && s.isAdmin())) {
            return new CdrFilter(CdrScope.ALL, null);
        }
        if (s == null) {
            return CdrFilter.DENY;
        }
        if (s.isOps()) {
            return new CdrFilter(CdrScope.RESELLER, s.username());
        }
        if (s.isGd()) {
            return s.tenantId() == null || s.tenantId().isBlank()
                    ? CdrFilter.DENY : new CdrFilter(CdrScope.TENANT, s.tenantId());
        }
        if (s.isUser()) {
            return userMsisdn == null || userMsisdn.isBlank()
                    ? CdrFilter.DENY : new CdrFilter(CdrScope.MSISDN, userMsisdn, s.tenantId());
        }
        return CdrFilter.DENY;
    }

    /** S1: extension inventory is operator-wide, tenant-scoped for GD/TENANT, closed for USER. */
    private String extensionRowsHtml(AdminAccess.Principal p) {
        AdminAccess.requireAuthenticated(p);
        List<SfExtension> rows;
        if (p.operator()) {
            rows = SfExtension.listAll();
        } else if (p.session() != null && (p.session().isGd()) && p.session().tenantId() != null) {
            rows = SfExtension.list("tenantId", p.session().tenantId());
        } else {
            throw AdminAccess.forbidden("extension inventory is tenant-scoped");
        }
        return rows(rows.stream()
                .map(e -> "<tr><td class=\"mono\">" + esc(e.tenantId) + "</td><td>" + esc(e.extension)
                        + "</td><td>" + e.enabled + "</td></tr>")
                .collect(Collectors.joining()), "tenant|extension|enabled");
    }

    @GET
    @Path("/media/policy")
    @Produces(MediaType.TEXT_HTML)
    public String mediaPolicyPartial(@HeaderParam("Cookie") String cookie,
                                     @HeaderParam("X-SF-Admin-Key") String key,
                                     @QueryParam("key") String keyQ) {
        AdminAccess.requireAuthenticated(principal(cookie, key, keyQ));
        return renderMediaPolicy();
    }

    private String renderMediaPolicy() {
        return """
                <dl class="metrics">
                  <dt>rtp_redirect (firewall)</dt><dd>%s</dd>
                  <dt>ICE required</dt><dd>%s</dd>
                  <dt>TURN relay required</dt><dd>%s</dd>
                  <dt>STUN</dt><dd class="mono">%s</dd>
                  <dt>TURN</dt><dd class="mono">%s (user=%s)</dd>
                </dl>
                """.formatted(
                mediaPolicy.rtpRedirect(),
                mediaPolicy.iceRequired() || mediaPolicy.rtpRedirect(),
                mediaPolicy.requireTurn(),
                AdminPageRenderer.esc(mediaPolicy.stunUri()),
                AdminPageRenderer.esc(mediaPolicy.turnUri()),
                AdminPageRenderer.esc(mediaPolicy.turnUsername()));
    }

    @GET
    @Path("/status")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> status(@HeaderParam("Cookie") String cookie,
                                      @HeaderParam("X-SF-Admin-Key") String key,
                                      @QueryParam("key") String keyQ) {
        AdminAccess.requireOperator(principal(cookie, key, keyQ));
        Map<String, Object> s = new LinkedHashMap<>(fs.status());
        s.put("invites", metrics.inviteCount());
        s.put("rejects", metrics.rejectCount());
        s.put("sipMessages", metrics.messageCount());
        s.put("dialogs", metrics.activeDialogs());
        s.put("iceRequired", mediaPolicy.iceRequired() || mediaPolicy.rtpRedirect());
        s.put("requireTurn", mediaPolicy.requireTurn());
        s.put("rtpRedirect", mediaPolicy.rtpRedirect());
        return s;
    }

    @POST
    @Path("/calls/hangup")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response hangup(Map<String, String> body,
                           @HeaderParam("Cookie") String cookie,
                           @HeaderParam("X-SF-Admin-Key") String key,
                           @QueryParam("key") String keyQ,
                           @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireAdmin(p);
        AdminAccess.requireCsrf(p, null, csrfHeader);
        String uuid = body == null ? null : body.get("uuid");
        if (uuid == null || uuid.isBlank() || !uuid.matches("[0-9a-fA-F\\-]{16,64}")) {
            return Response.status(400).entity(Map.of("ok", false, "message", "invalid uuid")).build();
        }
        String out = esl.api("uuid_kill " + uuid.trim());
        boolean ok = !out.startsWith("-ERR");
        return Response.ok(Map.of("ok", ok, "message", out)).build();
    }

    @POST
    @Path("/{action:apply|start|stop}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response action(@PathParam("action") String action,
                           @HeaderParam("Cookie") String cookie,
                           @HeaderParam("X-SF-Admin-Key") String key,
                           @QueryParam("key") String keyQ,
                           @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, null, csrfHeader);
        String result = switch (action) {
            case "apply" -> esl.api("reloadxml");
            case "start" -> esl.api("sofia profile external start");
            default -> esl.api("sofia profile external stop");
        };
        boolean ok = !result.startsWith("-ERR");
        return Response.ok(Map.of("ok", ok, "message", result, "apply", action)).build();
    }

    @POST
    @Path("/esl")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public Response eslConsole(@FormParam("command") String command,
                               @HeaderParam("Cookie") String cookie,
                               @HeaderParam("X-SF-Admin-Key") String key,
                               @QueryParam("key") String keyQ,
                               @FormParam("csrf") String csrf,
                               @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        String cmd = command == null ? "" : command.trim();
        if (cmd.isEmpty()) {
            return Response.ok("<pre class=\"mono\">empty command</pre>").build();
        }
        String out = esl.api(cmd);
        return Response.ok("<pre class=\"mono\">" + AdminPageRenderer.esc(out) + "</pre>").build();
    }

    /**
     * S9: the old handler wrote an {@code sf_gateway} row that nothing in Elisa or
     * FreeSWITCH ever reads, then redirected as if a gateway existed. The table has no
     * consumer, so the write path is refused instead of pretending.
     */
    @POST
    @Path("/gateways")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response createGateway(@HeaderParam("Cookie") String cookie,
                                  @HeaderParam("X-SF-Admin-Key") String key,
                                  @QueryParam("key") String keyQ,
                                  @FormParam("csrf") String csrf,
                                  @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        return Response.status(Response.Status.NOT_IMPLEMENTED)
                .entity("Gateway provisioning is not wired to FreeSWITCH. Edit the sip_profiles"
                        + " XML under /admin/fs-control and run sofia rescan; sf_gateway is inventory only.")
                .build();
    }

    @POST
    @Path("/directory")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response createExtension(@FormParam("tenantId") String tenantId,
                                    @FormParam("extension") String extension,
                                    @FormParam("password") String password,
                                    @HeaderParam("Cookie") String cookie,
                                    @HeaderParam("X-SF-Admin-Key") String key,
                                    @QueryParam("key") String keyQ,
                                    @FormParam("csrf") String csrf,
                                    @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        if (tenantId == null || tenantId.isBlank() || extension == null || extension.isBlank()) {
            return Response.seeOther(URI.create("/admin/directory?error=fields")).build();
        }
        // S10.6: a blank password used to become the extension number (guessable).
        if (password == null || password.isBlank() || password.trim().length() < 8
                || password.trim().equals(extension.trim())) {
            return Response.seeOther(URI.create("/admin/directory?error=password")).build();
        }
        if (p.session() != null && !tenantService.canAccess(p.session(), tenantId)) {
            throw AdminAccess.forbidden("tenant not accessible");
        }
        SfExtension e = new SfExtension();
        e.tenantId = tenantId.trim();
        e.extension = extension.trim();
        e.passwordHash = et.elisa.security.SipDigestHasher.a1Hash(e.extension, sipRealm, password);
        e.enabled = true;
        e.persist();
        return Response.seeOther(URI.create("/admin/directory")).build();
    }

    @POST
    @Path("/acl")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response createAcl(@FormParam("cidr") String cidr,
                              @FormParam("action") String action,
                              @HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ,
                              @FormParam("csrf") String csrf,
                              @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        String act = action == null ? "allow" : action.trim().toLowerCase();
        if (!"allow".equals(act) && !"deny".equals(act)) {
            return Response.seeOther(URI.create("/admin/acl?error=action")).build();
        }
        if (cidr == null || cidr.isBlank()) {
            return Response.seeOther(URI.create("/admin/acl?error=cidr")).build();
        }
        // S10.3: the ACL service skips unparseable CIDRs at reload; reject them here.
        if (!validCidr(act, cidr)) {
            return Response.seeOther(URI.create("/admin/acl?error=cidr-invalid")).build();
        }
        SfAclEntry row = new SfAclEntry();
        row.listName = SipIngressAclService.LIST_SIP_INGRESS;
        row.cidr = cidr.trim();
        row.action = act;
        row.enabled = true;
        row.persist();
        sipAcl.reload();
        return Response.seeOther(URI.create("/admin/acl")).build();
    }

    /** True when the ACL service can actually load this rule. */
    static boolean validCidr(String action, String cidr) {
        if (cidr == null) {
            return false;
        }
        String spec = cidr.trim();
        int slash = spec.indexOf('/');
        String host = slash >= 0 ? spec.substring(0, slash) : spec;
        // A literal address only: Rule.parse would otherwise resolve a hostname via DNS.
        boolean literal = !host.isBlank()
                && (host.contains(":") || host.matches("[0-9]+(\\.[0-9]+){3}"));
        if (!literal) {
            return false;
        }
        try {
            SipIngressAclService.Rule.parse(action, cidr);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @POST
    @Path("/acl/delete")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response deleteAcl(@FormParam("id") Long id,
                              @HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ,
                              @FormParam("csrf") String csrf,
                              @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        if (id != null) {
            SfAclEntry.deleteById(id);
            sipAcl.reload();
        }
        return Response.seeOther(URI.create("/admin/acl")).build();
    }

    @POST
    @Path("/acl/reload")
    @Produces(MediaType.APPLICATION_JSON)
    public Response reloadAcl(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ,
                              @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        AdminAccess.requireOperator(p);
        AdminAccess.requireCsrf(p, null, csrfHeader);
        sipAcl.reload();
        return Response.ok(Map.of("ok", true, "rules", sipAcl.ruleCount())).build();
    }

    private AdminAccess.Principal principal(String cookie, String key, String keyQ) {
        return AdminAccess.resolve(auth, apiKey, cookie, key, keyQ);
    }

    private Response page(String template, String cookie, String key, String keyQ, boolean requireAuth) {
        return page(template, cookie, key, keyQ, requireAuth, "/admin", null, null, null);
    }

    private Response page(String template, String cookie, String key, String keyQ, boolean requireAuth,
                          String activePath) {
        return page(template, cookie, key, keyQ, requireAuth, activePath, null, null, null);
    }

    private Response page(String template, String cookie, String key, String keyQ, boolean requireAuth,
                          String activePath, String error, String created, String saved) {
        AdminAccess.Principal p = principal(cookie, key, keyQ);
        PortalAuthService.Session session = p.session();
        if (requireAuth && !p.authenticated() && !"login.html".equals(template)) {
            return Response.seeOther(URI.create("/admin/login")).build();
        }
        if (session != null && PortalAuthService.ROLE_TENANT.equals(session.role())
                && !"portal.html".equals(template) && !"ice.html".equals(template)
                && !"login.html".equals(template)) {
            return Response.seeOther(URI.create("/admin/portal")).build();
        }
        if (session != null && session.mustChangePassword() && !"login.html".equals(template)) {
            // W15: the first login may only set a new password (/admin/account).
            return Response.seeOther(URI.create("/admin/account")).build();
        }
        Map<String, String> vars = nav.vars(session, activePath, p.apiKey());
        vars.put("{{CSRF_TOKEN}}", AdminAccess.csrfToken(p, apiKey));
        String success = created != null && !created.isBlank() ? created : saved;
        AdminNotices.fill(vars, error, success);
        vars.put("{{HANGUP_UI}}", p.admin() ? "1" : "0");
        return Response.ok(pages.page(template, vars), MediaType.TEXT_HTML)
                .header("Cache-Control", "no-store")
                .header("Vary", "HX-Request")
                .build();
    }

    private static boolean isRestrictedAdminPage(String page) {
        return Set.of("esl", "acl", "tenants", "users", "sofia", "system", "codecs")
                .contains(page);
    }

    private static boolean isAdminOnlyPage(String page) {
        return "users".equals(page);
    }

    private String rows(String body, String headers) {
        if (body == null || body.isBlank()) {
            return pages.partial("gateway-rows.html", Map.of("{{EMPTY}}", "No records configured"));
        }
        String[] cols = headers.split("\\|");
        StringBuilder th = new StringBuilder("<table class=\"table-wrap\"><thead><tr>");
        for (String c : cols) {
            th.append("<th>").append(esc(c)).append("</th>");
        }
        th.append("</tr></thead><tbody>").append(body).append("</tbody></table>");
        return th.toString();
    }

    private static String esc(String s) {
        return AdminPageRenderer.esc(s == null ? "" : s);
    }
}
