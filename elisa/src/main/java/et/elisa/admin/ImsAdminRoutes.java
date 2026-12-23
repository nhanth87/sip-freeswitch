package et.elisa.admin;

import et.elisa.cluster.ElisaInfinispanManager;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.DiameterRaBridge;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.scscf.IscAsRouter;
import et.elisa.ims.trunk.SipTrunkService;
import et.elisa.persist.ImsBinding;
import et.elisa.persist.ImsSubscriber;
import et.elisa.persist.SipTrunkEntity;
import et.elisa.profile.ElisaProfileService;
import et.elisa.security.SipDigestHasher;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Path("/admin")
public class ImsAdminRoutes {

    private static final Logger LOG = LogManager.getLogger(ImsAdminRoutes.class);

    @Inject PortalAuthService auth;
    @Inject AdminPageRenderer pages;
    @Inject AdminNavRenderer nav;
    @Inject ImsRoleFlags roles;
    @Inject DiameterRaBridge diameter;
    @Inject et.elisa.ims.cx.CxClient cxClient;
    @Inject HssLiteService hss;
    @Inject BindingStore bindings;
    @Inject ElisaProfileService sleeProfiles;
    @Inject SipTrunkService trunks;
    @Inject IscAsRouter isc;
    @Inject ElisaInfinispanManager ispn;
    @Inject et.elisa.esl.FreeSwitchRaBridge fsBridge;
    @Inject et.elisa.ims.charging.CgratesConfig cgratesConfig;

    @ConfigProperty(name = "sf.admin.api-key")
    String apiKey;

    /** W15: the one explicit lab switch — off by default, WARN at every start (StartupSecrets). */
    @ConfigProperty(name = "sf.lab", defaultValue = "false")
    boolean lab;

    /**
     * Lab-only AKA material: TS 35.208 §4.3.1 test set 1 (K and OPC as printed in the
     * spec text). A node may never silently invent subscriber keys; outside the lab
     * switch the form must carry explicit ki/opc.
     */
    static final String LAB_KI = "465b5ce8b199b49faa5f0a2ee238a6bc";
    static final String LAB_OPC = "cd63cb71954a9f4e48a5994e37a02baf";

    @ConfigProperty(name = "sf.cluster.node-id", defaultValue = "elisa-1")
    String nodeId;

    @GET
    @Path("/{page: ims|subscribers|bindings|trunks}")
    @Produces(MediaType.TEXT_HTML)
    public Response pages(@PathParam("page") String page,
                          @HeaderParam("Cookie") String cookie,
                          @HeaderParam("X-SF-Admin-Key") String key,
                          @QueryParam("key") String keyQ) {
        AdminAccess.Principal p = requireAdmin(cookie, key, keyQ);
        Map<String, String> vars = nav.vars(p.session(), "/admin/" + page, p.apiKey());
        vars.put("{{TOKEN}}", "");
        vars.put("{{CSRF_TOKEN}}", AdminAccess.csrfToken(p, apiKey));
        AdminNotices.fill(vars, null, null);
        return Response.ok(pages.page(page + ".html", vars)).build();
    }

    @GET
    @Path("/partial/ims-status")
    @Produces(MediaType.TEXT_HTML)
    public String imsStatus(@HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        boolean cxReady = diameter.peerReady();
        boolean cxBound = diameter.bound();
        boolean cxConnected = diameter.peerConnected();
        String hssMode = cxClient == null ? "remote" : cxClient.mode();
        boolean embedded = "embedded".equals(hssMode);
        String cxTruth;
        if (embedded) {
            cxTruth = "n/a <span class=\"badge warn\">EMBEDDED HSS-LITE</span> (lab mode, no Diameter link)";
        } else if (cxReady) {
            cxTruth = "true <span class=\"badge ok\">UP</span> (CER/CEA)";
        } else {
            cxTruth = "<span class=\"badge err\">Cx link DOWN</span> peerReady=false"
                    + (cxBound ? " bound+LISTEN≠ready" : " unbound")
                    + (cxConnected ? " tcp=up" : " tcp=down")
                    + " — REGISTER/INVITE answered 504";
        }
        String ispnMode = ispn == null || !ispn.enabled() ? "off" : ispn.modeLabel();
        String ispnCluster = ispn == null ? "-" : ispn.clusterName();
        String resolvedIsc = "(n/a)";
        try {
            resolvedIsc = isc != null ? isc.asUri() : trunks.resolveIscOrMrfUri();
        } catch (RuntimeException ignored) {
            // ignore
        }
        boolean eslLive = fsBridge != null && fsBridge.live();
        String eslTruth = eslLive
                ? "true <span class=\"badge ok\">UP</span> (ESL heartbeat)"
                : "false <span class=\"badge mute\">DOWN</span> (LISTEN≠ready)";
        return "<table><tbody>"
                + row("nodeId", AdminPageRenderer.esc(nodeId))
                + row("roles", AdminPageRenderer.esc(roles.summary()))
                + row("features", AdminPageRenderer.esc(roles.featureSummary()))
                + row("realm", AdminPageRenderer.esc(roles.realm()))
                + row("pcscfUri", AdminPageRenderer.esc(roles.pcscfUri()))
                + row("icscfUri", AdminPageRenderer.esc(roles.icscfUri()))
                + row("scscfUri", AdminPageRenderer.esc(roles.scscfUri()))
                + row("iscAsUri", AdminPageRenderer.esc(roles.iscAsUri() == null || roles.iscAsUri().isBlank()
                        ? "(prop blank — trunk table/props)" : roles.iscAsUri()))
                + row("iscResolved", AdminPageRenderer.esc(resolvedIsc))
                + row("ispnMode", AdminPageRenderer.esc(ispnMode)
                        + (ispn != null && ispn.distSync()
                        ? " <span class=\"badge ok\">N–N</span>" : " <span class=\"badge mute\">lab</span>"))
                + row("ispnCluster", AdminPageRenderer.esc(ispnCluster))
                + row("cxRaBound", Boolean.toString(cxBound))
                + row("cxPeerConnected", Boolean.toString(cxConnected))
                + row("cxPeerReady", cxTruth)
                + row("hssMode", AdminPageRenderer.esc(hssMode)
                        + (embedded ? " <span class=\"badge warn\">lab</span>" : ""))
                + row("cxPending", cxClient == null ? "0" : Integer.toString(cxClient.pendingCount()))
                + row("eslLive", eslTruth)
                + row("hssLite", Boolean.toString(roles.hss() && embedded)
                        + (embedded ? " (embedded mode)" : " off in remote mode — Cx via ra-diameter"))
                + row("chargingMaster", Boolean.toString(roles.featureCharging())
                        + (cgratesConfig == null ? ""
                        : " dualWrite=" + cgratesConfig.dualWrite()
                        + " rf=" + cgratesConfig.rfEnabled()
                        + " sessionS=" + cgratesConfig.sessionSEnabled()
                        + " ocs=" + cgratesConfig.ocsMode()))
                + "</tbody></table>";
    }

    @GET
    @Path("/partial/trunk-rows")
    @Produces(MediaType.TEXT_HTML)
    public String trunkRows(@HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        List<SipTrunkEntity> list = trunks.listAll();
        if (list.isEmpty()) {
            return "<p class=\"hint\">No trunks — Flyway seed or form below. Fallback props: "
                    + AdminPageRenderer.esc(trunks.fallbackUri()) + "</p>";
        }
        StringBuilder sb = new StringBuilder(
                "<table><thead><tr><th>id</th><th>kind</th><th>prio</th><th>peer</th>"
                        + "<th>sip_uri</th><th>enabled</th><th>tenant</th></tr></thead><tbody>");
        for (SipTrunkEntity t : list) {
            sb.append("<tr><td class=\"mono\">").append(AdminPageRenderer.esc(t.id)).append("</td>")
                    .append("<td>").append(AdminPageRenderer.esc(t.kind)).append("</td>")
                    .append("<td>").append(t.priority).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(t.peerHost))
                    .append(':').append(t.peerPort).append('/').append(AdminPageRenderer.esc(t.transport))
                    .append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(t.sipUri)).append("</td>")
                    .append("<td>").append(t.enabled).append("</td>")
                    .append("<td class=\"mono\">")
                    .append(AdminPageRenderer.esc(t.tenantId == null ? "" : t.tenantId))
                    .append("</td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    @POST
    @Path("/trunks")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response upsertTrunk(@FormParam("id") String id,
                                @FormParam("name") String name,
                                @FormParam("peerHost") String peerHost,
                                @FormParam("peerPort") String peerPort,
                                @FormParam("transport") String transport,
                                @FormParam("sipUri") String sipUri,
                                @FormParam("kind") String kind,
                                @FormParam("priority") String priority,
                                @FormParam("tenantId") String tenantId,
                                @FormParam("enabled") String enabled,
                                @HeaderParam("Cookie") String cookie,
                                @HeaderParam("X-SF-Admin-Key") String key,
                                @QueryParam("key") String keyQ,
                                @FormParam("csrf") String csrf,
                                @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = requireAdmin(cookie, key, keyQ);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        // S10.4: the service rewrites bad numbers/kinds silently; reject at the boundary.
        TrunkForm form = parseTrunkForm(peerPort, priority, kind, transport);
        if (form.error() != null) {
            return Response.seeOther(URI.create("/admin/trunks?error=" + form.error())).build();
        }
        boolean on = enabled == null || "true".equalsIgnoreCase(enabled) || "on".equalsIgnoreCase(enabled);
        trunks.upsert(id, name, peerHost, form.port(), form.transport(), sipUri, on, tenantId,
                form.kind(), form.priority());
        return Response.seeOther(URI.create("/admin/trunks")).build();
    }

    /** Validated trunk form; {@code error} is the redirect code, never a silent default. */
    record TrunkForm(int port, int priority, String kind, String transport, String error) {
    }

    static TrunkForm parseTrunkForm(String peerPort, String priority, String kind, String transport) {
        int port = 5060;
        if (peerPort != null && !peerPort.isBlank()) {
            try {
                port = Integer.parseInt(peerPort.trim());
            } catch (NumberFormatException e) {
                return new TrunkForm(5060, 100, SipTrunkEntity.KIND_ISC, "UDP", "port");
            }
            if (port < 1 || port > 65535) {
                return new TrunkForm(5060, 100, SipTrunkEntity.KIND_ISC, "UDP", "port");
            }
        }
        int prio = 100;
        if (priority != null && !priority.isBlank()) {
            try {
                prio = Integer.parseInt(priority.trim());
            } catch (NumberFormatException e) {
                return new TrunkForm(port, 100, SipTrunkEntity.KIND_ISC, "UDP", "priority");
            }
            if (prio < 1 || prio > 1000) {
                return new TrunkForm(port, 100, SipTrunkEntity.KIND_ISC, "UDP", "priority");
            }
        }
        String k = SipTrunkEntity.KIND_ISC;
        if (kind != null && !kind.isBlank()) {
            k = kind.trim().toUpperCase(java.util.Locale.ROOT);
            if (!SipTrunkEntity.KIND_ISC.equals(k) && !SipTrunkEntity.KIND_MRF.equals(k)
                    && !SipTrunkEntity.KIND_PSTN.equals(k)) {
                return new TrunkForm(port, prio, SipTrunkEntity.KIND_ISC, "UDP", "kind");
            }
        }
        String tr = "UDP";
        if (transport != null && !transport.isBlank()) {
            tr = transport.trim().toUpperCase(java.util.Locale.ROOT);
            if (!"UDP".equals(tr) && !"TCP".equals(tr) && !"TLS".equals(tr)) {
                return new TrunkForm(port, prio, k, "UDP", "transport");
            }
        }
        return new TrunkForm(port, prio, k, tr, null);
    }

    @GET
    @Path("/partial/subscriber-rows")
    @Produces(MediaType.TEXT_HTML)
    public String subscriberRows(@HeaderParam("Cookie") String cookie,
                                 @HeaderParam("X-SF-Admin-Key") String key,
                                 @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        List<ImsSubscriber> list = hss.listSubscribers();
        if (list.isEmpty()) {
            return "<p class=\"hint\">No SIP users yet — create User A and User B above, then register two SIP clients.</p>";
        }
        java.util.HashSet<String> liveImpu = new java.util.HashSet<>();
        Instant now = Instant.now();
        for (ImsBinding b : bindings.listAll()) {
            if (b.impu != null && b.expiresAt != null && b.expiresAt.isAfter(now)) {
                liveImpu.add(b.impu);
            }
        }
        StringBuilder sb = new StringBuilder(
                "<table><thead><tr><th>SIP user</th><th>IMPU</th><th>digest</th><th>registered</th><th>enabled</th></tr></thead><tbody>");
        String realm = roles.realm();
        for (ImsSubscriber s : list) {
            String user = s.directoryUserId();
            boolean digest = s.fsA1Hash != null && !s.fsA1Hash.isBlank();
            boolean live = (s.impu != null && liveImpu.contains(s.impu))
                    || (user != null && liveImpu.contains(ImsIdentityKeys.impu(user, realm)));
            sb.append("<tr><td class=\"mono\">").append(AdminPageRenderer.esc(user)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(s.impu)).append("</td>")
                    .append("<td>").append(digest ? "MD5" : "AKA").append("</td>")
                    .append("<td>").append(live ? "<span class=\"badge ok\">yes</span>" : "<span class=\"badge mute\">no</span>").append("</td>")
                    .append("<td>").append(s.enabled).append("</td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    @POST
    @Path("/subscribers")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response createSubscriber(@FormParam("sipUser") String sipUser,
                                     @FormParam("sipPassword") String sipPassword,
                                     @FormParam("displayName") String displayName,
                                     @FormParam("msisdn") String msisdn,
                                     @FormParam("impi") String impi,
                                     @FormParam("impu") String impu,
                                     @FormParam("ki") String ki,
                                     @FormParam("opc") String opc,
                                     @FormParam("amf") String amf,
                                     @FormParam("ifcJson") String ifcJson,
                                     @HeaderParam("Cookie") String cookie,
                                     @HeaderParam("X-SF-Admin-Key") String key,
                                     @QueryParam("key") String keyQ,
                                     @FormParam("csrf") String csrf,
                                     @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = requireAdmin(cookie, key, keyQ);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        saveSipUser(sipUser, sipPassword, displayName, msisdn, impi, impu, ki, opc, amf, ifcJson);
        return Response.seeOther(URI.create("/admin/subscribers")).build();
    }

    @POST
    @Path("/subscribers/lab-pair")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Transactional
    public Response createLabPair(@HeaderParam("Cookie") String cookie,
                                  @HeaderParam("X-SF-Admin-Key") String key,
                                  @QueryParam("key") String keyQ,
                                  @FormParam("csrf") String csrf,
                                  @HeaderParam("X-SF-CSRF") String csrfHeader) {
        AdminAccess.Principal p = requireAdmin(cookie, key, keyQ);
        AdminAccess.requireCsrf(p, csrf, csrfHeader);
        if (!lab) {
            throw new WebApplicationException("lab pair is a lab-only helper (sf.lab=false)",
                    Response.Status.FORBIDDEN);
        }
        saveSipUser("alice", "alice", "User A", null, null, null, null, null, null, "{\"skip\":true}");
        saveSipUser("bob", "bob", "User B", null, null, null, null, null, null, "{\"skip\":true}");
        return Response.seeOther(URI.create("/admin/subscribers")).build();
    }

    private void saveSipUser(String sipUser, String sipPassword, String displayName, String msisdn,
                             String impi, String impu, String ki, String opc, String amf, String ifcJson) {
        String realm = roles.realm() != null ? roles.realm() : "ims.lab";
        String user = sipUser != null && !sipUser.isBlank()
                ? sipUser.trim()
                : ImsIdentityKeys.userPart(impu != null && !impu.isBlank() ? impu : impi);
        if (user == null || user.isBlank()) {
            throw new WebApplicationException("SIP user required", Response.Status.BAD_REQUEST);
        }
        // W2-a/W15: no silent default Ki — explicit material required outside the lab switch.
        Keys keys = resolveKeyMaterial(ki, opc, lab);
        String kiHex = keys.kiHex();
        String opcHex = keys.opcHex();
        ImsSubscriber s = new ImsSubscriber();
        s.impi = impi != null && !impi.isBlank() ? impi.trim() : ImsIdentityKeys.impi(user, realm);
        s.impu = impu != null && !impu.isBlank() ? impu.trim() : ImsIdentityKeys.impu(user, realm);
        s.displayName = displayName == null || displayName.isBlank() ? user : displayName.trim();
        s.msisdn = msisdn == null || msisdn.isBlank() ? null : msisdn.trim();
        s.amf = amf == null || amf.isBlank() ? "8000" : amf.trim();
        s.ifcJson = ifcJson == null || ifcJson.isBlank() ? "{\"skip\":true}" : ifcJson;
        s.enabled = true;
        if (sipPassword != null && !sipPassword.isBlank()) {
            s.fsA1Hash = SipDigestHasher.a1Hash(user, realm, sipPassword);
        }
        ImsSubscriber saved = hss.upsert(s, kiHex, opcHex);
        if (sleeProfiles != null) {
            sleeProfiles.upsertSubscriber(saved);
        }
    }

    /**
     * Explicit ki/opc outside the lab switch ({@code sf.lab}); inside it the public
     * TS 35.208 test pair — never with real subscriber data (WARN on every use).
     */
    static Keys resolveKeyMaterial(String ki, String opc, boolean lab) {
        String kiHex = blankToNull(ki);
        String opcHex = blankToNull(opc);
        if (kiHex != null && opcHex != null) {
            return new Keys(kiHex, opcHex, false);
        }
        if (!lab) {
            throw new WebApplicationException(
                    "ki and opc required (no default keys outside the sf.lab lab switch)",
                    Response.Status.BAD_REQUEST);
        }
        LOG.warn("LAB MODE (sf.lab=true): subscriber provisioned with the public TS 35.208 test"
                + " ki/opc — never with real subscriber data");
        return new Keys(LAB_KI, LAB_OPC, true);
    }

    record Keys(String kiHex, String opcHex, boolean labFallback) {}

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @GET
    @Path("/partial/binding-rows")
    @Produces(MediaType.TEXT_HTML)
    public String bindingRows(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        List<ImsBinding> list = bindings.listAll();
        if (list.isEmpty()) {
            return "<p class=\"hint\">No registration bindings.</p>";
        }
        StringBuilder sb = new StringBuilder(
                "<table><thead><tr><th>IMPU</th><th>Contact</th><th>home S-CSCF</th><th>expires</th></tr></thead><tbody>");
        for (ImsBinding b : list) {
            sb.append("<tr><td class=\"mono\">").append(AdminPageRenderer.esc(b.impu)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(b.contact)).append("</td>")
                    .append("<td class=\"mono\">").append(AdminPageRenderer.esc(b.homeScscfNode)).append("</td>")
                    .append("<td class=\"mono\">").append(b.expiresAt).append("</td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    private AdminAccess.Principal requireAdmin(String cookie, String key, String keyQ) {
        return AdminAccess.requireAdmin(
                AdminAccess.resolve(auth, apiKey, cookie, key, keyQ));
    }

    private static String row(String k, String v) {
        return "<tr><th class=\"mono\">" + k + "</th><td>" + v + "</td></tr>";
    }
}
