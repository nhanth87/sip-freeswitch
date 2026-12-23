package et.elisa.admin;

import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.persist.ImsSubscriber;
import et.elisa.persist.SfCallSession;
import et.elisa.persist.SfPortalUser;
import et.elisa.persist.SfTenant;
import et.elisa.profile.ElisaProfileService;
import et.elisa.security.SipDigestHasher;
import et.elisa.session.CallSessionService;
import et.elisa.cluster.CallSession;
import et.elisa.tenant.TenantService;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Path("/admin")
public class ProfileAdminRoutes {

    private static final Logger LOG = LogManager.getLogger(ProfileAdminRoutes.class);

    @Inject PortalAuthService auth;
    @Inject AdminPageRenderer pages;
    @Inject AdminNavRenderer nav;
    @Inject HssLiteService hss;
    @Inject CallSessionService callSessions;
    @Inject ElisaProfileService sleeProfiles;
    @Inject TenantService tenants;

    @ConfigProperty(name = "sf.admin.api-key")
    String apiKey;

    /** W15: the one explicit lab switch — off by default, WARN at every start (StartupSecrets). */
    @ConfigProperty(name = "sf.lab", defaultValue = "false")
    boolean lab;

    /**
     * Lab-only AKA material: TS 35.208 §4.3.1 test set 1 (K and OPC as printed in the
     * spec text); explicit ki/opc required outside the lab switch (W2-a/W15).
     */
    static final String LAB_KI = "465b5ce8b199b49faa5f0a2ee238a6bc";
    static final String LAB_OPC = "cd63cb71954a9f4e48a5994e37a02baf";

    @ConfigProperty(name = "sf.ims.realm", defaultValue = "ims.lab")
    String realm;

    @GET
    @Path("/{page: profiles|sessions}")
    @Produces(MediaType.TEXT_HTML)
    public Response pages(@PathParam("page") String page,
                          @HeaderParam("Cookie") String cookie,
                          @HeaderParam("X-SF-Admin-Key") String key,
                          @QueryParam("key") String keyQ,
                          @QueryParam("error") String error) {
        AdminAccess.Principal p = requireSession(cookie, key, keyQ);
        Map<String, String> vars = nav.vars(p.session(), "/admin/" + page, p.apiKey());
        vars.put("{{TOKEN}}", "");
        vars.put("{{CSRF_TOKEN}}", AdminAccess.csrfToken(p, apiKey));
        // USER is read-only (own MSISDN); the write form is hidden, not a 403 trap.
        vars.put("{{PROFILE_WRITE}}",
                p.apiKey() || (p.session() != null && !p.session().isUser()) ? "" : "hidden");
        AdminNotices.fill(vars, error, null);
        return Response.ok(pages.page(page + ".html", vars)).build();
    }

    @GET
    @Path("/partial/profile-rows")
    @Produces(MediaType.TEXT_HTML)
    public String profileRows(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ) {
        PortalAuthService.Session session = requireSession(cookie, key, keyQ).session();
        List<ImsSubscriber> list = scopedProfiles(session);
        if (list.isEmpty()) {
            return "<p class=\"hint\">No profiles in your scope.</p>";
        }
        StringBuilder sb = new StringBuilder(
                "<table><thead><tr><th>MSISDN</th><th>IMPI</th><th>IMPU</th><th>tenant</th><th>enabled</th></tr></thead><tbody>");
        for (ImsSubscriber s : list) {
            sb.append("<tr><td class=\"mono\">").append(AdminPageRenderer.esc(s.msisdn)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(s.impi)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(s.impu)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(s.tenantId)).append("</td>")
                    .append("<td>").append(s.enabled).append("</td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    @POST
    @Path("/profiles")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response createProfile(@FormParam("tenantId") String tenantId,
                                  @FormParam("sipUser") String sipUser,
                                  @FormParam("sipPassword") String sipPassword,
                                  @FormParam("msisdn") String msisdn,
                                  @FormParam("impi") String impi,
                                  @FormParam("impu") String impu,
                                  @FormParam("displayName") String displayName,
                                  @FormParam("ki") String ki,
                                  @FormParam("opc") String opc,
                                  @FormParam("amf") String amf,
                                  @FormParam("fsA1Hash") String fsA1Hash,
                                  @FormParam("ifcJson") String ifcJson,
                                  @HeaderParam("Cookie") String cookie,
                                  @HeaderParam("X-SF-Admin-Key") String key,
                                  @QueryParam("key") String keyQ,
                                  @FormParam("csrf") String csrf,
                                  @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = requireSession(cookie, key, keyQ);
        PortalAuthService.Session session = p.session();
        boolean keyOk = p.apiKey();
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        String user = sipUser != null && !sipUser.isBlank()
                ? sipUser.trim()
                : ImsIdentityKeys.userPart(impu != null && !impu.isBlank() ? impu : impi);
        String resolvedImpi = impi != null && !impi.isBlank()
                ? impi.trim()
                : (user == null ? null : ImsIdentityKeys.impi(user, realm));
        String resolvedImpu = impu != null && !impu.isBlank()
                ? impu.trim()
                : (user == null ? null : ImsIdentityKeys.impu(user, realm));
        if (resolvedImpi == null || resolvedImpu == null) {
            return Response.seeOther(URI.create("/admin/profiles?error=fields")).build();
        }
        String tid = resolveTenantId(session, tenantId);
        if (tid != null && SfTenant.findById(tid) == null && (keyOk || session == null || session.isAdmin())) {
            return Response.seeOther(URI.create("/admin/profiles?error=tenant")).build();
        }
        // S4a: a reseller OPS may only write its own tenants; USER may not write at all.
        if (!canWriteTenant(session, keyOk, tenants, tid)) {
            throw AdminAccess.forbidden("tenant not writable by this login");
        }
        // S4a: HssLiteService.upsert matches by IMPI/IMPU and would re-key another
        // tenant's subscriber; refuse a takeover across the tenant boundary.
        ImsSubscriber existing = ImsSubscriber
                .find("impi = ?1 or impu = ?2", resolvedImpi, resolvedImpu).firstResult();
        if (existing != null && !mayOverwriteTenant(session, keyOk, tenants, existing.tenantId)) {
            throw AdminAccess.forbidden("subscriber belongs to another tenant");
        }
        // W2-a/W15: no silent default Ki outside the lab switch.
        Keys keys = resolveKeyMaterial(ki, opc, lab);
        if (keys == null) {
            return Response.seeOther(URI.create("/admin/profiles?error=keys")).build();
        }
        String kiHex = keys.kiHex();
        String opcHex = keys.opcHex();
        ImsSubscriber s = new ImsSubscriber();
        s.impi = resolvedImpi;
        s.impu = resolvedImpu;
        s.msisdn = blankToNull(msisdn);
        s.tenantId = blankToNull(tid);
        s.displayName = blankToNull(displayName);
        s.amf = amf == null || amf.isBlank() ? "8000" : amf.trim();
        if (sipPassword != null && !sipPassword.isBlank() && user != null) {
            s.fsA1Hash = SipDigestHasher.a1Hash(user, realm, sipPassword);
        } else {
            s.fsA1Hash = blankToNull(fsA1Hash);
        }
        s.ifcJson = ifcJson == null || ifcJson.isBlank() ? "{\"skip\":true}" : ifcJson;
        s.enabled = true;
        ImsSubscriber saved = hss.upsert(s, kiHex, opcHex);
        if (sleeProfiles != null) {
            sleeProfiles.upsertSubscriber(saved);
        }
        return Response.seeOther(URI.create("/admin/profiles")).build();
    }

    @GET
    @Path("/partial/session-rows")
    @Produces(MediaType.TEXT_HTML)
    public String sessionRows(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ) {
        PortalAuthService.Session session = requireSession(cookie, key, keyQ).session();
        SessionScope scope = scopeOf(session);
        // Push the tenant filter into the query for every tenant-bound role; the
        // remaining MSISDN/owned-tenant narrowing happens on the returned rows.
        String tenantFilter = session != null && (session.isGd() || session.isUser())
                ? session.tenantId() : null;
        List<SfCallSession> pg = callSessions.listLivePg(tenantFilter).stream()
                .filter(c -> visible(c.tenantId, c.msisdn, scope)).toList();
        if (pg.isEmpty()) {
            List<CallSession> hot = callSessions.listLive().stream()
                    .filter(c -> visible(c.tenantId(), c.msisdn(), scope)).toList();
            if (hot.isEmpty()) {
                return "<p class=\"hint\">No live call sessions.</p>";
            }
            StringBuilder sb = new StringBuilder(
                    "<table><thead><tr><th>MSISDN</th><th>sip Call-ID</th><th>fs UUID</th><th>state</th><th>nodes</th></tr></thead><tbody>");
            for (CallSession c : hot) {
                sb.append("<tr><td class=\"mono\">").append(AdminPageRenderer.esc(c.msisdn())).append("</td>")
                        .append("<td class=\"mono\">").append(AdminPageRenderer.esc(c.sipCallId())).append("</td>")
                        .append("<td class=\"mono\">").append(AdminPageRenderer.esc(c.fsUuid())).append("</td>")
                        .append("<td>").append(AdminPageRenderer.esc(c.state())).append("</td>")
                        .append("<td class=\"mono\">").append(AdminPageRenderer.esc(c.elisaNodeId()))
                        .append("→").append(AdminPageRenderer.esc(c.fsNodeId())).append("</td></tr>");
            }
            return sb.append("</tbody></table>").toString();
        }
        StringBuilder sb = new StringBuilder(
                "<table><thead><tr><th>MSISDN</th><th>sip Call-ID</th><th>fs UUID</th><th>state</th><th>tenant</th><th>started</th></tr></thead><tbody>");
        for (SfCallSession c : pg) {
            sb.append("<tr><td class=\"mono\">").append(AdminPageRenderer.esc(c.msisdn)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(c.sipCallId)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(c.fsUuid)).append("</td>")
                    .append("<td>").append(AdminPageRenderer.esc(c.state)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(c.tenantId)).append("</td>")
                    .append("<td class=\"mono\">").append(c.startedAt).append("</td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    private List<ImsSubscriber> scopedProfiles(PortalAuthService.Session session) {
        Set<String> opsTenants = session != null && session.isOps()
                ? SfTenant.<SfTenant>list("resellerId", session.username()).stream()
                        .map(t -> t.id).collect(Collectors.toSet())
                : Set.of();
        String userMsisdn = session != null && session.isUser()
                ? ownMsisdn(session) : null;
        return scopeProfiles(hss.listSubscribers(), session, opsTenants, userMsisdn);
    }

    /** S5: GD sees its tenant, USER only its own MSISDN, OPS its reseller tenants. */
    static List<ImsSubscriber> scopeProfiles(List<ImsSubscriber> all,
                                            PortalAuthService.Session s,
                                            Set<String> opsTenants,
                                            String userMsisdn) {
        if (s == null || s.isAdmin()) {
            return all;
        }
        if (s.isOps()) {
            Set<String> owned = opsTenants == null ? Set.of() : opsTenants;
            return all.stream().filter(x -> x.tenantId != null && owned.contains(x.tenantId))
                    .toList();
        }
        if (s.isGd()) {
            String tid = s.tenantId();
            return tid == null ? List.of()
                    : all.stream().filter(x -> tid.equals(x.tenantId)).toList();
        }
        if (s.isUser()) {
            return userMsisdn == null ? List.of()
                    : all.stream().filter(x -> userMsisdn.equals(x.msisdn)).toList();
        }
        return List.of();
    }

    /** Tenant/MSISDN window applied to live call sessions (S5). */
    record SessionScope(Set<String> tenants, String msisdn) {
    }

    static SessionScope sessionScope(PortalAuthService.Session s, Set<String> opsTenants,
                                     String userMsisdn) {
        if (s == null || s.isAdmin()) {
            return new SessionScope(null, null);
        }
        if (s.isOps()) {
            return new SessionScope(opsTenants == null ? Set.of() : opsTenants, null);
        }
        if (s.isGd()) {
            return new SessionScope(s.tenantId() == null ? Set.of() : Set.of(s.tenantId()), null);
        }
        if (s.isUser()) {
            return userMsisdn == null
                    ? new SessionScope(Set.of(), null)
                    : new SessionScope(null, userMsisdn);
        }
        return new SessionScope(Set.of(), null);
    }

    static boolean visible(String tenantId, String msisdn, SessionScope scope) {
        if (scope.tenants() != null && (tenantId == null || !scope.tenants().contains(tenantId))) {
            return false;
        }
        return scope.msisdn() == null || scope.msisdn().equals(msisdn);
    }

    private SessionScope scopeOf(PortalAuthService.Session session) {
        Set<String> opsTenants = session != null && session.isOps()
                ? SfTenant.<SfTenant>list("resellerId", session.username()).stream()
                        .map(t -> t.id).collect(Collectors.toSet())
                : Set.of();
        return sessionScope(session, opsTenants,
                session != null && session.isUser() ? ownMsisdn(session) : null);
    }

    private static String ownMsisdn(PortalAuthService.Session s) {
        SfPortalUser u = SfPortalUser.findById(s.username());
        return u == null ? null : u.msisdn;
    }

    private String resolveTenantId(PortalAuthService.Session session, String formTenant) {
        if (session != null && session.isGd()) {
            return session.tenantId();
        }
        return formTenant;
    }

    /** ADMIN/key write anywhere; OPS only its tenants; GD only its tenant; USER never. */
    static boolean canWriteTenant(PortalAuthService.Session session, boolean keyOk,
                                  TenantService tenants, String tenantId) {
        if (keyOk || (session != null && session.isAdmin())) {
            return true;
        }
        if (session == null || session.isUser() || tenantId == null || tenantId.isBlank()) {
            return false;
        }
        return tenants != null && tenants.canAccess(session, tenantId);
    }

    /** An existing IMPI/IMPU may only be re-keyed by a login that can write its tenant. */
    static boolean mayOverwriteTenant(PortalAuthService.Session session, boolean keyOk,
                                      TenantService tenants, String existingTenantId) {
        if (existingTenantId == null || existingTenantId.isBlank()) {
            return keyOk || (session != null && session.isAdmin());
        }
        return canWriteTenant(session, keyOk, tenants, existingTenantId);
    }

    private AdminAccess.Principal requireSession(String cookie, String key, String keyQ) {
        AdminAccess.Principal p = AdminAccess.resolve(auth, apiKey, cookie, key, keyQ);
        if (p.apiKey()) {
            return p;
        }
        PortalAuthService.Session session = p.session();
        if (session == null) {
            throw AdminAccess.unauthorized();
        }
        if (session.mustChangePassword()) {
            // W15: a session still on the bootstrap password may only change it.
            throw new WebApplicationException(
                    Response.seeOther(URI.create("/admin/account")).build());
        }
        if (session.isAdmin() || PortalAuthService.ROLE_OPS.equals(session.role())
                || session.isTenantScoped()) {
            return p;
        }
        throw AdminAccess.forbidden("profiles require an operator or tenant login");
    }

    /**
     * Explicit ki/opc outside the lab switch; inside it the public TS 35.208 test pair
     * (WARN on every use). {@code null} = the caller must reject the form.
     */
    static Keys resolveKeyMaterial(String ki, String opc, boolean lab) {
        String kiHex = blankToNull(ki);
        String opcHex = blankToNull(opc);
        if (kiHex != null && opcHex != null) {
            return new Keys(kiHex, opcHex, false);
        }
        if (!lab) {
            return null;
        }
        LOG.warn("LAB MODE (sf.lab=true): profile provisioned with the public TS 35.208 test"
                + " ki/opc — never with real subscriber data");
        return new Keys(LAB_KI, LAB_OPC, true);
    }

    record Keys(String kiHex, String opcHex, boolean labFallback) {}

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
