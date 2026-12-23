package et.elisa.admin;

import et.elisa.epc.EpcAdminClient;
import et.elisa.epc.EpcAdminPort;
import et.elisa.epc.EpcInput;
import et.elisa.epc.EpcJson;
import et.elisa.epc.EpcNode;
import et.elisa.epc.EpcNodeHistory;
import et.elisa.epc.EpcResponse;
import et.elisa.epc.EpcValidationException;
import et.elisa.esl.FreeSwitchRaBridge;
import et.elisa.ims.cx.DiameterRaBridge;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * EPC console: topology, subscribers, PCC policy, node configuration and the
 * audit log, driven through the EPC admin API ({@code docs/epc/admin-api.md}).
 *
 * <p>Authorization is enforced on every route: ADMIN (or the admin API key)
 * only. The GD / tenant role gets no access because the EPC API has no tenant
 * scope on subscribers (reported in {@code docs/agents/admin-epc.md}); USER has
 * no access. Writes additionally require the {@link AdminCsrf} token of the
 * caller's session. The EPC admin key never leaves the server: it is sent as
 * {@code X-EPC-Admin-Key} by {@link EpcAdminClient} and never rendered.</p>
 */
@Path("/admin/epc")
public class EpcAdminRoutes {

    static final String NODE_HSS = "hss";
    static final String NODE_PCRF = "pcrf";

    @Inject PortalAuthService auth;
    @Inject AdminPageRenderer pages;
    @Inject AdminNavRenderer nav;
    @Inject EpcAdminPort epc;
    @Inject EpcNodeHistory history;
    @Inject DiameterRaBridge cx;
    @Inject FreeSwitchRaBridge fs;

    @ConfigProperty(name = "sf.admin.api-key", defaultValue = "")
    String apiKey;

    @ConfigProperty(name = "sf.epc.page.max", defaultValue = "50")
    int pageMax = 50;

    @ConfigProperty(name = "sf.cluster.node-id", defaultValue = "elisa-1")
    String nodeId = "elisa-1";

    /* ================================================================== *
     * Topology                                                            *
     * ================================================================== */

    @GET
    @Produces(MediaType.TEXT_HTML)
    public Response topologyPage(@HeaderParam("Cookie") String cookie,
                                 @HeaderParam("X-SF-Admin-Key") String key,
                                 @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc.html", "/admin/epc", cookie, key, keyQ, Map.of());
    }

    @GET
    @Path("/partial/topology")
    @Produces(MediaType.TEXT_HTML)
    public String topologyPartial(@HeaderParam("Cookie") String cookie,
                                  @HeaderParam("X-SF-Admin-Key") String key,
                                  @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        StringBuilder nodes = new StringBuilder();
        for (EpcNode node : epcClient().nodes()) {
            EpcResponse r = epcClient().getAnonymous(node, "/epc/status");
            touch(r);
            nodes.append(r.ok()
                    ? EpcAdminRenderer.nodeUp(node.name(), node.baseUrl(), r, history.lastAnswer(node.name()))
                    : EpcAdminRenderer.nodeError(node.name(), node.baseUrl(), r, history.lastAnswer(node.name())));
        }
        if (epcClient().nodes().isEmpty()) {
            nodes.append("<p class=\"hint\">No EPC node configured. Set <code>sf.epc.nodes</code> "
                    + "(name=base URL, comma separated).</p>");
        }
        String configErrors = epcClient().configErrors().isEmpty() ? ""
                : "<div class=\"panel\"><h2>Configuration warnings</h2><ul class=\"hint\">"
                        + epcClient().configErrors().stream()
                                .map(e -> "<li>" + EpcAdminRenderer.esc(e) + "</li>")
                                .reduce("", String::concat)
                        + "</ul></div>";
        String ims = EpcAdminRenderer.imsLinks(nodeId,
                cx == null ? null : cx.peerReady(),
                cx == null ? null : cx.peerConnected(),
                cx == null ? null : cx.bound(),
                fs == null ? null : fs.live());
        return pages.partial("epc-topology.html", Map.of(
                "{{NODES}}", nodes.toString(),
                "{{IMS_LINKS}}", ims,
                "{{CONFIG_ERRORS}}", configErrors,
                "{{RENDERED}}", EpcAdminRenderer.clock(Instant.now())));
    }

    /* ================================================================== *
     * Subscribers                                                         *
     * ================================================================== */

    @GET
    @Path("/subscribers")
    @Produces(MediaType.TEXT_HTML)
    public Response subscribersPage(@HeaderParam("Cookie") String cookie,
                                    @HeaderParam("X-SF-Admin-Key") String key,
                                    @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc-subscribers.html", "/admin/epc/subscribers", cookie, key, keyQ, Map.of());
    }

    @GET
    @Path("/subscribers/{imsi}")
    @Produces(MediaType.TEXT_HTML)
    public Response subscriberPage(@PathParam("imsi") String imsi,
                                   @HeaderParam("Cookie") String cookie,
                                   @HeaderParam("X-SF-Admin-Key") String key,
                                   @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc-subscriber.html", "/admin/epc/subscribers", cookie, key, keyQ, Map.of(
                "{{IMSI}}", EpcAdminRenderer.esc(imsi),
                "{{IMSI_ENC}}", enc(imsi)));
    }

    @GET
    @Path("/partial/subscribers")
    @Produces(MediaType.TEXT_HTML)
    public String subscribersPartial(@QueryParam("q") String q,
                                     @QueryParam("limit") Integer limit,
                                     @QueryParam("offset") Integer offset,
                                     @HeaderParam("Cookie") String cookie,
                                     @HeaderParam("X-SF-Admin-Key") String key,
                                     @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        int l = limit == null || limit < 1 ? 20 : Math.min(limit, Math.max(1, pageMax));
        int o = offset == null || offset < 0 ? 0 : offset;
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        String search = q == null ? "" : q.trim();
        String path = "/epc/admin/subscribers?limit=" + l + "&offset=" + o
                + (search.isEmpty() ? "" : "&q=" + enc(search));
        EpcResponse r = epcClient().get(node, path, actor(cookie));
        touch(r);
        if (!r.ok()) {
            return EpcAdminRenderer.nodeError(node.name(), node.baseUrl(), r, history.lastAnswer(node.name()));
        }
        long total = number(r.object().get("total"));
        StringBuilder rows = new StringBuilder();
        for (Map<String, Object> s : EpcAdminRenderer.objects(r.object().get("items"))) {
            String imsi = String.valueOf(s.get("imsi"));
            rows.append("<tr><td class=\"mono\"><a href=\"/admin/epc/subscribers/")
                    .append(enc(imsi)).append("\">").append(EpcAdminRenderer.esc(imsi)).append("</a></td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("msisdn"))).append("</td>")
                    .append("<td>").append(EpcAdminRenderer.bool(s.get("enabled"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("defaultApn"))).append("</td>")
                    .append("<td>").append(EpcAdminRenderer.bool(s.get("purged"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("servingMmeHost"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("impuRegState"))).append("</td>")
                    .append("</tr>");
        }
        String base = "/admin/epc/partial/subscribers?q=" + enc(search) + "&limit=" + l;
        String prev = o > 0
                ? pagerLink("← prev", base + "&offset=" + Math.max(0, o - l), "#epc-sub-list") : "";
        String next = o + l < total
                ? pagerLink("next →", base + "&offset=" + (o + l), "#epc-sub-list") : "";
        return pages.partial("epc-subscriber-rows.html", Map.of(
                "{{NODE}}", EpcAdminRenderer.esc(node.name()),
                "{{ROWS}}", rows.toString(),
                "{{TOTAL}}", Long.toString(total),
                "{{LIMIT}}", Integer.toString(l),
                "{{OFFSET}}", Integer.toString(o),
                "{{PREV}}", prev,
                "{{NEXT}}", next,
                "{{Q}}", EpcAdminRenderer.esc(search),
                "{{EMPTY}}", rows.isEmpty()
                        ? "<p class=\"hint\">No subscriber" + (search.isEmpty() ? "" : " matches " + EpcAdminRenderer.esc(search)) + ".</p>"
                        : ""));
    }

    @GET
    @Path("/partial/subscriber/{imsi}")
    @Produces(MediaType.TEXT_HTML)
    public String subscriberDetail(@PathParam("imsi") String imsi,
                                   @HeaderParam("Cookie") String cookie,
                                   @HeaderParam("X-SF-Admin-Key") String key,
                                   @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        String valid;
        try {
            valid = EpcInput.imsi(imsi);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        String seg = enc(valid);
        EpcResponse sub = epcClient().get(node, "/epc/admin/subscribers/" + seg, actor(cookie));
        touch(sub);
        if (!sub.ok()) {
            return EpcAdminRenderer.nodeError("subscriber " + valid, node.baseUrl(), sub,
                    history.lastAnswer(node.name()));
        }
        EpcResponse reg = epcClient().get(node, "/epc/admin/subscribers/" + seg + "/registration",
                actor(cookie));
        touch(reg);
        return pages.partial("epc-subscriber-detail.html", Map.ofEntries(
                Map.entry("{{IMSI}}", EpcAdminRenderer.esc(valid)),
                Map.entry("{{IMSI_ENC}}", enc(valid)),
                Map.entry("{{CSRF}}", csrf(cookie, key, keyQ)),
                Map.entry("{{NODE}}", EpcAdminRenderer.esc(node.name())),
                Map.entry("{{SUMMARY}}", EpcAdminRenderer.kvTable(sub.object(), List.of(
                        "imsi", "msisdn", "enabled", "mcc", "mnc", "defaultApn", "purged",
                        "servingMmeHost", "imsScscfUri", "impuRegState", "scscfUri", "impi", "impus",
                        "chargingCharacteristics", "ueAmbrUlBps", "ueAmbrDlBps"))),
                Map.entry("{{REGISTRATION}}", reg.ok()
                        ? EpcAdminRenderer.kvTable(reg.object(), List.of(
                                "servingMmeHost", "impuRegState", "scscfUri", "imsScscfUri",
                                "locatedScscf", "purged", "enabled"))
                        : "<p class=\"epc-state\"><strong>[" + EpcAdminRenderer.esc(reg.state())
                                + "]</strong> " + EpcAdminRenderer.errorText(reg) + "</p>"
                                + EpcAdminRenderer.answerLine(reg, history.lastAnswer(node.name()))),
                Map.entry("{{REG_STATE}}", EpcAdminRenderer.esc(reg.state())),
                Map.entry("{{APN_ROWS}}", apnRows(sub.object(), csrf(cookie, key, keyQ))),
                Map.entry("{{MSISDN}}", EpcAdminRenderer.esc(sub.object().get("msisdn"))),
                Map.entry("{{MCC}}", EpcAdminRenderer.esc(sub.object().get("mcc"))),
                Map.entry("{{MNC}}", EpcAdminRenderer.esc(sub.object().get("mnc"))),
                Map.entry("{{DEFAULT_APN}}", EpcAdminRenderer.esc(sub.object().get("defaultApn"))),
                Map.entry("{{UE_UL}}", EpcAdminRenderer.esc(sub.object().get("ueAmbrUlBps"))),
                Map.entry("{{UE_DL}}", EpcAdminRenderer.esc(sub.object().get("ueAmbrDlBps"))),
                Map.entry("{{CHARGING}}", EpcAdminRenderer.esc(sub.object().get("chargingCharacteristics"))),
                Map.entry("{{ENABLED_OPTIONS}}", enabledOptions(sub.object().get("enabled"))),
                Map.entry("{{IMPI}}", EpcAdminRenderer.esc(sub.object().get("impi"))),
                Map.entry("{{IMPUS}}", EpcAdminRenderer.esc(lines(sub.object().get("impus")))),
                Map.entry("{{SERVICE_PROFILE}}", EpcAdminRenderer.esc(
                        sub.object().get("serviceProfileJson")))));
    }

    private String apnRows(Map<String, Object> subscriber, String csrf) {
        List<Map<String, Object>> apns = EpcAdminRenderer.objects(subscriber.get("apns"));
        if (apns.isEmpty()) {
            return "<p class=\"hint\">No APN profile.</p>";
        }
        StringBuilder b = new StringBuilder("<div class=\"table-wrap\"><table><thead><tr>"
                + "<th>APN</th><th>PDN</th><th>QCI</th><th>ARP</th><th>Cap</th><th>Vuln</th>"
                + "<th>APN-AMBR UL/DL</th><th>IMS</th><th></th></tr></thead><tbody>");
        for (Map<String, Object> a : apns) {
            String apn = String.valueOf(a.get("apn"));
            b.append("<tr><td class=\"mono\">").append(EpcAdminRenderer.esc(apn)).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(a.get("pdnType"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(a.get("qci"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(a.get("arpPriority"))).append("</td>")
                    .append("<td>").append(EpcAdminRenderer.bool(a.get("preemptionCapability"))).append("</td>")
                    .append("<td>").append(EpcAdminRenderer.bool(a.get("preemptionVulnerability"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(a.get("apnAmbrUlBps")))
                    .append(" / ").append(EpcAdminRenderer.esc(a.get("apnAmbrDlBps"))).append("</td>")
                    .append("<td>").append(EpcAdminRenderer.bool(a.get("ims"))).append("</td>")
                    .append("<td><details><summary class=\"btn btn-danger\">Delete…</summary>")
                    .append("<form hx-post=\"/admin/epc/subscribers/").append(enc(String.valueOf(subscriber.get("imsi"))))
                    .append("/apn/delete\" hx-target=\"#res-apn\" hx-swap=\"innerHTML\">")
                    .append(EpcAdminRenderer.hidden("apn", apn))
                    .append(EpcAdminRenderer.hidden("csrf", csrf))
                    .append("<label style=\"font-size:.75rem\"><input type=\"checkbox\" name=\"confirm\" value=\"delete\" required/> confirm</label>")
                    .append("<button class=\"btn btn-danger\" type=\"submit\">Delete APN</button></form></details></td></tr>");
        }
        return b.append("</tbody></table></div>").toString();
    }

    /* ------------------------------ writes ------------------------------ */

    @POST
    @Path("/subscribers")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String createSubscriber(@HeaderParam("Cookie") String cookie,
                                   @HeaderParam("X-SF-Admin-Key") String key,
                                   @QueryParam("key") String keyQ,
                                   @FormParam("csrf") String csrf,
                                   @FormParam("imsi") String imsi,
                                   @FormParam("msisdn") String msisdn,
                                   @FormParam("mcc") String mcc,
                                   @FormParam("mnc") String mnc,
                                   @FormParam("enabled") String enabled,
                                   @FormParam("defaultApn") String defaultApn,
                                   @FormParam("qci") String qci,
                                   @FormParam("arpPriority") String arp,
                                   @FormParam("preemptionCapability") String preCap,
                                   @FormParam("preemptionVulnerability") String preVuln,
                                   @FormParam("ueAmbrUlBps") String ueUl,
                                   @FormParam("ueAmbrDlBps") String ueDl,
                                   @FormParam("chargingCharacteristics") String charging,
                                   @FormParam("ki") String ki,
                                   @FormParam("opc") String opc,
                                   @FormParam("amf") String amf,
                                   @FormParam("apn") String apn,
                                   @FormParam("apnQci") String apnQci,
                                   @FormParam("apnArpPriority") String apnArp,
                                   @FormParam("apnAmbrUlBps") String apnUl,
                                   @FormParam("apnAmbrDlBps") String apnDl,
                                   @FormParam("impi") String impi,
                                   @FormParam("impus") String impus,
                                   @FormParam("serviceProfileJson") String serviceProfile) {
        requireWrite(cookie, key, keyQ, csrf);
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("imsi", EpcInput.imsi(imsi));
            body.put("msisdn", EpcInput.msisdn(msisdn));
            if (notBlank(mcc) || notBlank(mnc)) {
                body.put("mcc", EpcInput.mcc(mcc));
                body.put("mnc", EpcInput.mnc(mnc));
            }
            body.put("enabled", yes(enabled));
            if (notBlank(defaultApn)) {
                body.put("defaultApn", EpcInput.apn(defaultApn));
            }
            body.put("qci", EpcInput.qci(qci, 9));
            body.put("arpPriority", EpcInput.arp(arp, 8));
            body.put("preemptionCapability", yes(preCap));
            body.put("preemptionVulnerability", notBlank(preVuln) && yes(preVuln));
            body.put("ueAmbrUlBps", EpcInput.bitRate("ueAmbrUlBps", ueUl, 1_000_000_000L));
            body.put("ueAmbrDlBps", EpcInput.bitRate("ueAmbrDlBps", ueDl, 1_000_000_000L));
            body.put("chargingCharacteristics", chargingValue(charging));
            if (notBlank(ki) || notBlank(opc)) {
                body.put("ki", EpcInput.hexKey("ki", ki));
                body.put("opc", EpcInput.hexKey("opc", opc));
            }
            if (notBlank(amf)) {
                body.put("amf", EpcInput.amf(amf));
            }
            if (notBlank(apn)) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("apn", EpcInput.apn(apn));
                a.put("qci", EpcInput.qci(apnQci, 9));
                a.put("arpPriority", EpcInput.arp(apnArp, 8));
                a.put("apnAmbrUlBps", EpcInput.bitRate("apnAmbrUlBps", apnUl, 1_000_000_000L));
                a.put("apnAmbrDlBps", EpcInput.bitRate("apnAmbrDlBps", apnDl, 1_000_000_000L));
                body.put("apns", List.of(a));
            }
            if (notBlank(impi)) {
                body.put("impi", EpcInput.imsIdentity("impi", impi));
            }
            if (notBlank(impus)) {
                body.put("impus", identities(impus));
            }
            if (notBlank(serviceProfile)) {
                body.put("serviceProfileJson", serviceProfile.trim());
            }
            EpcResponse r = epcClient().send(node, "POST", "/epc/admin/subscribers",
                    EpcAdminClient.json(body), MediaType.APPLICATION_JSON, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("create subscriber", r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    @POST
    @Path("/subscribers/{imsi}/update")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String updateSubscriber(@PathParam("imsi") String imsi,
                                   @HeaderParam("Cookie") String cookie,
                                   @HeaderParam("X-SF-Admin-Key") String key,
                                   @QueryParam("key") String keyQ,
                                   @FormParam("csrf") String csrf,
                                   @FormParam("msisdn") String msisdn,
                                   @FormParam("mcc") String mcc,
                                   @FormParam("mnc") String mnc,
                                   @FormParam("enabled") String enabled,
                                   @FormParam("defaultApn") String defaultApn,
                                   @FormParam("qci") String qci,
                                   @FormParam("arpPriority") String arp,
                                   @FormParam("preemptionCapability") String preCap,
                                   @FormParam("preemptionVulnerability") String preVuln,
                                   @FormParam("ueAmbrUlBps") String ueUl,
                                   @FormParam("ueAmbrDlBps") String ueDl,
                                   @FormParam("chargingCharacteristics") String charging,
                                   @FormParam("ki") String ki,
                                   @FormParam("opc") String opc,
                                   @FormParam("amf") String amf) {
        requireWrite(cookie, key, keyQ, csrf);
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        try {
            String valid = EpcInput.imsi(imsi);
            Map<String, Object> body = new LinkedHashMap<>();
            if (notBlank(msisdn)) {
                body.put("msisdn", EpcInput.msisdn(msisdn));
            }
            if (notBlank(mcc)) {
                body.put("mcc", EpcInput.mcc(mcc));
            }
            if (notBlank(mnc)) {
                body.put("mnc", EpcInput.mnc(mnc));
            }
            body.put("enabled", yes(enabled));
            if (notBlank(defaultApn)) {
                body.put("defaultApn", EpcInput.apn(defaultApn));
            }
            if (notBlank(qci)) {
                body.put("qci", EpcInput.qci(qci, 9));
            }
            if (notBlank(arp)) {
                body.put("arpPriority", EpcInput.arp(arp, 8));
            }
            if (notBlank(preCap)) {
                body.put("preemptionCapability", yes(preCap));
            }
            if (notBlank(preVuln)) {
                body.put("preemptionVulnerability", yes(preVuln));
            }
            if (notBlank(ueUl)) {
                body.put("ueAmbrUlBps", EpcInput.bitRate("ueAmbrUlBps", ueUl, 0));
            }
            if (notBlank(ueDl)) {
                body.put("ueAmbrDlBps", EpcInput.bitRate("ueAmbrDlBps", ueDl, 0));
            }
            if (notBlank(charging)) {
                body.put("chargingCharacteristics", chargingValue(charging));
            }
            if (notBlank(ki) || notBlank(opc)) {
                body.put("ki", EpcInput.hexKey("ki", ki));
                body.put("opc", EpcInput.hexKey("opc", opc));
            }
            if (notBlank(amf)) {
                body.put("amf", EpcInput.amf(amf));
            }
            EpcResponse r = epcClient().send(node, "PUT",
                    "/epc/admin/subscribers/" + enc(valid), EpcAdminClient.json(body),
                    MediaType.APPLICATION_JSON, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("update " + valid, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    @POST
    @Path("/subscribers/{imsi}/suspend")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String suspendSubscriber(@PathParam("imsi") String imsi,
                                    @HeaderParam("Cookie") String cookie,
                                    @HeaderParam("X-SF-Admin-Key") String key,
                                    @QueryParam("key") String keyQ,
                                    @FormParam("csrf") String csrf,
                                    @FormParam("confirm") String confirm) {
        requireWrite(cookie, key, keyQ, csrf);
        if (!"detach".equals(confirm)) {
            return EpcAdminRenderer.fieldError("confirm", "must acknowledge that the UE is detached");
        }
        return simpleAction(NODE_HSS, imsi, "POST", "/suspend", "suspend", cookie);
    }

    @POST
    @Path("/subscribers/{imsi}/resume")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String resumeSubscriber(@PathParam("imsi") String imsi,
                                   @HeaderParam("Cookie") String cookie,
                                   @HeaderParam("X-SF-Admin-Key") String key,
                                   @QueryParam("key") String keyQ,
                                   @FormParam("csrf") String csrf) {
        requireWrite(cookie, key, keyQ, csrf);
        return simpleAction(NODE_HSS, imsi, "POST", "/resume", "resume", cookie);
    }

    @POST
    @Path("/subscribers/{imsi}/delete")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String deleteSubscriber(@PathParam("imsi") String imsi,
                                   @HeaderParam("Cookie") String cookie,
                                   @HeaderParam("X-SF-Admin-Key") String key,
                                   @QueryParam("key") String keyQ,
                                   @FormParam("csrf") String csrf,
                                   @FormParam("confirm") String confirm) {
        requireWrite(cookie, key, keyQ, csrf);
        if (!"delete".equals(confirm)) {
            return EpcAdminRenderer.fieldError("confirm", "must acknowledge the permanent delete");
        }
        return simpleAction(NODE_HSS, imsi, "DELETE", "", "delete", cookie);
    }

    @POST
    @Path("/subscribers/{imsi}/sim")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String changeSim(@PathParam("imsi") String imsi,
                            @HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ,
                            @FormParam("csrf") String csrf,
                            @FormParam("confirm") String confirm,
                            @FormParam("newImsi") String newImsi,
                            @FormParam("ki") String ki,
                            @FormParam("opc") String opc,
                            @FormParam("amf") String amf,
                            @FormParam("resetSqn") String resetSqn) {
        requireWrite(cookie, key, keyQ, csrf);
        if (!"detach".equals(confirm)) {
            return EpcAdminRenderer.fieldError("confirm", "must acknowledge that the UE is detached");
        }
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        try {
            String valid = EpcInput.imsi(imsi);
            Map<String, Object> body = new LinkedHashMap<>();
            if (notBlank(newImsi)) {
                body.put("newImsi", EpcInput.imsi(newImsi));
            }
            if (notBlank(ki) || notBlank(opc)) {
                body.put("ki", EpcInput.hexKey("ki", ki));
                body.put("opc", EpcInput.hexKey("opc", opc));
            }
            if (notBlank(amf)) {
                body.put("amf", EpcInput.amf(amf));
            }
            body.put("resetSqn", yes(resetSqn));
            EpcResponse r = epcClient().send(node, "POST",
                    "/epc/admin/subscribers/" + enc(valid) + "/sim", EpcAdminClient.json(body),
                    MediaType.APPLICATION_JSON, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("change SIM " + valid, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    @POST
    @Path("/subscribers/{imsi}/apn")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String upsertApn(@PathParam("imsi") String imsi,
                            @HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ,
                            @FormParam("csrf") String csrf,
                            @FormParam("apn") String apn,
                            @FormParam("pdnType") String pdnType,
                            @FormParam("qci") String qci,
                            @FormParam("arpPriority") String arp,
                            @FormParam("preemptionCapability") String preCap,
                            @FormParam("preemptionVulnerability") String preVuln,
                            @FormParam("apnAmbrUlBps") String ul,
                            @FormParam("apnAmbrDlBps") String dl,
                            @FormParam("defaultApn") String defaultApn,
                            @FormParam("chargingCharacteristics") String charging) {
        requireWrite(cookie, key, keyQ, csrf);
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        try {
            String valid = EpcInput.imsi(imsi);
            String validApn = EpcInput.apn(apn);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("pdnType", EpcInput.pdnType(pdnType, "IPV4V6"));
            body.put("qci", EpcInput.qci(qci, 9));
            body.put("arpPriority", EpcInput.arp(arp, 8));
            body.put("preemptionCapability", yes(preCap));
            body.put("preemptionVulnerability", yes(preVuln));
            body.put("apnAmbrUlBps", EpcInput.bitRate("apnAmbrUlBps", ul, 0));
            body.put("apnAmbrDlBps", EpcInput.bitRate("apnAmbrDlBps", dl, 0));
            body.put("defaultApn", yes(defaultApn));
            body.put("chargingCharacteristics", chargingValue(charging));
            EpcResponse r = epcClient().send(node, "PUT",
                    "/epc/admin/subscribers/" + enc(valid) + "/apn/" + enc(validApn),
                    EpcAdminClient.json(body), MediaType.APPLICATION_JSON, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("APN " + validApn + " on " + valid, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    @POST
    @Path("/subscribers/{imsi}/apn/delete")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String deleteApn(@PathParam("imsi") String imsi,
                            @HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ,
                            @FormParam("csrf") String csrf,
                            @FormParam("apn") String apn,
                            @FormParam("confirm") String confirm) {
        requireWrite(cookie, key, keyQ, csrf);
        if (!"delete".equals(confirm)) {
            return EpcAdminRenderer.fieldError("confirm", "must acknowledge the APN delete");
        }
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        try {
            String valid = EpcInput.imsi(imsi);
            String validApn = EpcInput.apn(apn);
            EpcResponse r = epcClient().send(node, "DELETE",
                    "/epc/admin/subscribers/" + enc(valid) + "/apn/" + enc(validApn), null, null,
                    actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("delete APN " + validApn + " on " + valid, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    @POST
    @Path("/subscribers/{imsi}/ims")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String setImsIdentity(@PathParam("imsi") String imsi,
                                 @HeaderParam("Cookie") String cookie,
                                 @HeaderParam("X-SF-Admin-Key") String key,
                                 @QueryParam("key") String keyQ,
                                 @FormParam("csrf") String csrf,
                                 @FormParam("impi") String impi,
                                 @FormParam("impus") String impus,
                                 @FormParam("serviceProfileJson") String serviceProfile) {
        requireWrite(cookie, key, keyQ, csrf);
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        try {
            String valid = EpcInput.imsi(imsi);
            Map<String, Object> body = new LinkedHashMap<>();
            if (notBlank(impi)) {
                body.put("impi", EpcInput.imsIdentity("impi", impi));
            }
            if (notBlank(impus)) {
                body.put("impus", identities(impus));
            }
            if (notBlank(serviceProfile)) {
                body.put("serviceProfileJson", serviceProfile.trim());
            }
            EpcResponse r = epcClient().send(node, "PUT",
                    "/epc/admin/subscribers/" + enc(valid) + "/ims", EpcAdminClient.json(body),
                    MediaType.APPLICATION_JSON, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("IMS identity " + valid, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    private String simpleAction(String nodeName, String imsi, String method, String suffix,
                                String title, String cookie) {
        EpcNode node = epcClient().node(nodeName);
        if (node == null) {
            return notConfigured(nodeName);
        }
        try {
            String valid = EpcInput.imsi(imsi);
            EpcResponse r = epcClient().send(node, method,
                    "/epc/admin/subscribers/" + enc(valid) + suffix, null, null, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult(title + " " + valid, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    /* ================================================================== *
     * Live sessions                                                       *
     * ================================================================== */

    @GET
    @Path("/sessions")
    @Produces(MediaType.TEXT_HTML)
    public Response sessionsPage(@HeaderParam("Cookie") String cookie,
                                 @HeaderParam("X-SF-Admin-Key") String key,
                                 @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc-sessions.html", "/admin/epc/sessions", cookie, key, keyQ, Map.of());
    }

    @GET
    @Path("/partial/sessions")
    @Produces(MediaType.TEXT_HTML)
    public String sessionsPartial(@HeaderParam("Cookie") String cookie,
                                  @HeaderParam("X-SF-Admin-Key") String key,
                                  @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        String csrf = csrf(cookie, key, keyQ);
        StringBuilder nodes = new StringBuilder();
        for (EpcNode node : epcClient().nodes()) {
            EpcResponse r = epcClient().get(node, "/epc/admin/sessions?limit=" + Math.max(1, pageMax),
                    actor(cookie));
            touch(r);
            nodes.append(sessionPanel(node, r, csrf));
        }
        if (epcClient().nodes().isEmpty()) {
            nodes.append("<p class=\"hint\">No EPC node configured. Set <code>sf.epc.nodes</code>.</p>");
        }
        return pages.partial("epc-session-rows.html", Map.of(
                "{{NODES}}", nodes.toString(),
                "{{RENDERED}}", EpcAdminRenderer.clock(Instant.now())));
    }

    /** One node's session table: every row is a rendered field of the API answer. */
    private String sessionPanel(EpcNode node, EpcResponse r, String csrf) {
        if (!r.ok()) {
            return EpcAdminRenderer.nodeError("Live sessions", node.baseUrl(), r,
                    history.lastAnswer(node.name()));
        }
        long total = number(r.object().get("total"));
        StringBuilder rows = new StringBuilder();
        int index = 0;
        for (Map<String, Object> s : EpcAdminRenderer.objects(r.object().get("items"))) {
            int row = index++;
            String sessionId = String.valueOf(s.get("sessionId") == null ? "" : s.get("sessionId"));
            String target = "#res-disc-" + enc(node.name()) + "-" + row;
            rows.append("<tr><td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("role")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("imsi")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("apn")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(bearers(s.get("bearers"))))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("ueIpv4")))
                    .append("</td><td class=\"mono\">S11 ").append(EpcAdminRenderer.esc(s.get("s11cTeid")))
                    .append("<br/>S5-C ").append(EpcAdminRenderer.esc(s.get("s5cTeid")))
                    .append("</td><td>").append(EpcAdminRenderer.esc(s.get("state")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(s.get("ownerNodeId")))
                    .append("</td><td><div class=\"epc-danger\" x-data=\"epcConfirm()\">")
                    .append("<button type=\"button\" class=\"btn btn-danger\" @click=\"toggle()\"")
                    .append(" x-text=\"open ? 'Cancel' : 'Disconnect…'\">Disconnect…</button>")
                    .append("<div x-show=\"open\" style=\"margin-top:.5rem;max-width:28rem\">")
                    .append("<form hx-post=\"/admin/epc/sessions/").append(enc(node.name()))
                    .append("/disconnect\" hx-target=\"").append(target).append("\" hx-swap=\"innerHTML\">")
                    .append(EpcAdminRenderer.hidden("csrf", csrf))
                    .append(EpcAdminRenderer.hidden("sessionId", sessionId))
                    .append("<p class=\"hint\">Delete Bearer Request (LBI) for ")
                    .append(EpcAdminRenderer.esc(s.get("imsi"))).append(" EBI ")
                    .append(EpcAdminRenderer.esc(s.get("ebi")))
                    .append("; the row goes only when the SGW-C answers.</p>")
                    .append("<label><input type=\"checkbox\" name=\"confirm\" value=\"disconnect\"")
                    .append(" x-model=\"ack\"/> I understand the PDN connection is released.</label>")
                    .append("<button class=\"btn btn-danger\" type=\"submit\" :disabled=\"!ack\">Disconnect</button>")
                    .append("</form><div id=\"res-disc-").append(enc(node.name())).append('-')
                    .append(row).append("\"></div></div></div></td></tr>");
        }
        return "<section class=\"panel epc-node\"><header class=\"epc-node-head\"><h2>"
                + EpcAdminRenderer.esc(node.name()) + "</h2>" + EpcAdminRenderer.badge(r) + "</header>"
                + "<p class=\"hint mono\">" + EpcAdminRenderer.esc(node.baseUrl()) + " · total " + total + "</p>"
                + EpcAdminRenderer.answerLine(r, history.lastAnswer(node.name()))
                + (rows.isEmpty()
                        ? "<p class=\"hint\">No live session on this node.</p>"
                        : "<div class=\"table-wrap\"><table><thead><tr><th>Role</th><th>IMSI</th><th>APN</th>"
                                + "<th>Bearers (EBI)</th><th>UE IP</th><th>TEIDs</th><th>State</th>"
                                + "<th>Owner</th><th>Action</th></tr></thead><tbody>" + rows
                                + "</tbody></table></div>")
                + "</section>";
    }

    /** {@code [{ebi, kind}]} as {@code 5(default), 6(dedicated)}. */
    private static String bearers(Object value) {
        StringBuilder b = new StringBuilder();
        for (Map<String, Object> bearer : EpcAdminRenderer.objects(value)) {
            if (!b.isEmpty()) {
                b.append(", ");
            }
            b.append(bearer.get("ebi"));
            if (bearer.get("kind") != null) {
                b.append('(').append(bearer.get("kind")).append(')');
            }
        }
        return b.toString();
    }

    @POST
    @Path("/sessions/{node}/disconnect")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String disconnectSession(@PathParam("node") String nodeName,
                                    @HeaderParam("Cookie") String cookie,
                                    @HeaderParam("X-SF-Admin-Key") String key,
                                    @QueryParam("key") String keyQ,
                                    @FormParam("csrf") String csrf,
                                    @FormParam("sessionId") String sessionId,
                                    @FormParam("confirm") String confirm) {
        requireWrite(cookie, key, keyQ, csrf);
        if (!"disconnect".equals(confirm)) {
            return EpcAdminRenderer.fieldError("confirm",
                    "must acknowledge that the PDN connection is released");
        }
        EpcNode node = epcClient().node(nodeName);
        if (node == null) {
            return notConfigured(nodeName);
        }
        try {
            String valid = EpcInput.sessionId(sessionId);
            EpcResponse r = epcClient().send(node, "POST", "/epc/admin/sessions/disconnect",
                    EpcAdminClient.json(Map.of("sessionId", valid)), MediaType.APPLICATION_JSON,
                    actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("disconnect " + valid + " on " + node.name(), r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    /* ================================================================== *
     * PCC policy                                                          *
     * ================================================================== */

    @GET
    @Path("/policy")
    @Produces(MediaType.TEXT_HTML)
    public Response policyPage(@HeaderParam("Cookie") String cookie,
                               @HeaderParam("X-SF-Admin-Key") String key,
                               @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc-policy.html", "/admin/epc/policy", cookie, key, keyQ, Map.of());
    }

    @GET
    @Path("/partial/policy")
    @Produces(MediaType.TEXT_HTML)
    public String policyPartial(@QueryParam("apn") String apn,
                                @HeaderParam("Cookie") String cookie,
                                @HeaderParam("X-SF-Admin-Key") String key,
                                @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        EpcNode node = epcClient().node(NODE_PCRF);
        if (node == null) {
            return notConfigured(NODE_PCRF);
        }
        String filter = apn == null ? "" : apn.trim();
        EpcResponse r = epcClient().get(node, "/epc/pcrf/rules"
                + (filter.isEmpty() ? "" : "?apn=" + enc(filter)), actor(cookie));
        touch(r);
        if (!r.ok()) {
            return EpcAdminRenderer.nodeError("PCC rules", node.baseUrl(), r, history.lastAnswer(node.name()));
        }
        StringBuilder rows = new StringBuilder();
        for (Map<String, Object> rule : EpcAdminRenderer.objects(r.object().get("rules"))) {
            rows.append("<tr><td class=\"mono\">").append(EpcAdminRenderer.esc(rule.get("apn")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(rule.get("name")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(rule.get("qci")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(rule.get("arpPriority")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(rule.get("mbrUlBps")))
                    .append(" / ").append(EpcAdminRenderer.esc(rule.get("mbrDlBps")))
                    .append("</td><td class=\"mono\">").append(EpcAdminRenderer.esc(rule.get("ratingGroup")))
                    .append("</td><td>").append(EpcAdminRenderer.bool(rule.get("gatingOpen")))
                    .append("</td></tr>");
        }
        return pages.partial("epc-policy-rows.html", Map.of(
                "{{NODE}}", EpcAdminRenderer.esc(node.name()),
                "{{APN_FILTER}}", EpcAdminRenderer.esc(filter),
                "{{ROWS}}", rows.toString(),
                "{{EMPTY}}", rows.isEmpty()
                        ? "<p class=\"hint\">No PCC rule" + (filter.isEmpty() ? "" : " for " + EpcAdminRenderer.esc(filter)) + ".</p>"
                        : ""));
    }

    @POST
    @Path("/policy")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String putPolicy(@HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ,
                            @FormParam("csrf") String csrf,
                            @FormParam("apn") String apn,
                            @FormParam("name") String name,
                            @FormParam("qci") String qci,
                            @FormParam("arp") String arp,
                            @FormParam("preemptCap") String preemptCap,
                            @FormParam("preemptVuln") String preemptVuln,
                            @FormParam("mbrUl") String mbrUl,
                            @FormParam("mbrDl") String mbrDl,
                            @FormParam("gbrUl") String gbrUl,
                            @FormParam("gbrDl") String gbrDl,
                            @FormParam("ratingGroup") String ratingGroup,
                            @FormParam("serviceId") String serviceId,
                            @FormParam("flowDescription") String flowDescription,
                            @FormParam("gatingOpen") String gatingOpen) {
        requireWrite(cookie, key, keyQ, csrf);
        EpcNode node = epcClient().node(NODE_PCRF);
        if (node == null) {
            return notConfigured(NODE_PCRF);
        }
        try {
            String validApn = EpcInput.apn(apn);
            String validName = ruleName(name);
            Map<String, String> form = new LinkedHashMap<>();
            form.put("qci", Integer.toString(EpcInput.qci(qci, 9)));
            form.put("arp", Integer.toString(EpcInput.arp(arp, 8)));
            form.put("preemptCap", Boolean.toString(yes(preemptCap)));
            form.put("preemptVuln", Boolean.toString(!notBlank(preemptVuln) || yes(preemptVuln)));
            form.put("mbrUl", Long.toString(EpcInput.bitRate("mbrUl", mbrUl, 0)));
            form.put("mbrDl", Long.toString(EpcInput.bitRate("mbrDl", mbrDl, 0)));
            form.put("gbrUl", Long.toString(EpcInput.bitRate("gbrUl", gbrUl, 0)));
            form.put("gbrDl", Long.toString(EpcInput.bitRate("gbrDl", gbrDl, 0)));
            if (notBlank(ratingGroup)) {
                form.put("ratingGroup", Long.toString(EpcInput.bitRate("ratingGroup", ratingGroup, 0)));
            }
            if (notBlank(serviceId)) {
                form.put("serviceId", serviceId.trim());
            }
            form.put("flowDescription", flowDescription == null ? "[]" : flowDescription.trim());
            form.put("gatingOpen", Boolean.toString(!notBlank(gatingOpen) || yes(gatingOpen)));
            EpcResponse r = epcClient().send(node, "PUT",
                    "/epc/pcrf/rules/" + enc(validApn) + "/" + enc(validName), form(form),
                    MediaType.APPLICATION_FORM_URLENCODED, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("PCC rule " + validApn + "/" + validName, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    @POST
    @Path("/policy/delete")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String deletePolicy(@HeaderParam("Cookie") String cookie,
                               @HeaderParam("X-SF-Admin-Key") String key,
                               @QueryParam("key") String keyQ,
                               @FormParam("csrf") String csrf,
                               @FormParam("apn") String apn,
                               @FormParam("name") String name,
                               @FormParam("confirm") String confirm) {
        requireWrite(cookie, key, keyQ, csrf);
        if (!"delete".equals(confirm)) {
            return EpcAdminRenderer.fieldError("confirm", "must acknowledge the delete");
        }
        EpcNode node = epcClient().node(NODE_PCRF);
        if (node == null) {
            return notConfigured(NODE_PCRF);
        }
        try {
            EpcResponse r = epcClient().send(node, "DELETE",
                    "/epc/pcrf/rules/" + enc(EpcInput.apn(apn)) + "/" + enc(ruleName(name)),
                    null, null, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("delete PCC rule " + apn + "/" + name, r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    /* ================================================================== *
     * Configuration                                                       *
     * ================================================================== */

    @GET
    @Path("/config")
    @Produces(MediaType.TEXT_HTML)
    public Response configPage(@HeaderParam("Cookie") String cookie,
                               @HeaderParam("X-SF-Admin-Key") String key,
                               @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc-config.html", "/admin/epc/config", cookie, key, keyQ, Map.of());
    }

    @GET
    @Path("/partial/config")
    @Produces(MediaType.TEXT_HTML)
    public String configPartial(@HeaderParam("Cookie") String cookie,
                                @HeaderParam("X-SF-Admin-Key") String key,
                                @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        StringBuilder panels = new StringBuilder();
        for (EpcNode node : epcClient().nodes()) {
            EpcResponse r = epcClient().get(node, "/epc/config", actor(cookie));
            touch(r);
            panels.append(configPanel(node, r, cookie, key, keyQ));
        }
        if (epcClient().nodes().isEmpty()) {
            panels.append("<p class=\"hint\">No EPC node configured. Set <code>sf.epc.nodes</code>.</p>");
        }
        return pages.partial("epc-config-rows.html", Map.of("{{NODES}}", panels.toString()));
    }

    private String configPanel(EpcNode node, EpcResponse r, String cookie, String key, String keyQ) {
        if (!r.ok()) {
            return EpcAdminRenderer.nodeError(node.name(), node.baseUrl(), r, history.lastAnswer(node.name()));
        }
        StringBuilder rows = new StringBuilder();
        for (Map.Entry<String, Object> e : r.object().entrySet()) {
            String name = e.getKey();
            Map<String, Object> entry = EpcAdminRenderer.map(e.getValue());
            boolean isEntry = entry.containsKey("value") || entry.containsKey("writable");
            Object value = isEntry ? entry.get("value") : e.getValue();
            boolean writable = Boolean.TRUE.equals(entry.get("writable"));
            String doc = entry.get("doc") == null ? "" : String.valueOf(entry.get("doc"));
            String shown = secretName(name) && value != null && !"***redacted***".equals(String.valueOf(value))
                    ? "***redacted***" : EpcAdminRenderer.value(value);
            rows.append("<tr><td class=\"mono\">").append(EpcAdminRenderer.esc(name)).append("</td><td>")
                    .append(shown).append("</td><td>")
                    .append(writable ? "<span class=\"badge badge-line\">RUNTIME</span>"
                            : "<span class=\"badge\">BOOT</span>")
                    .append("</td><td class=\"hint\">").append(EpcAdminRenderer.esc(doc)).append("</td>");
            if (writable) {
                rows.append("<td><form hx-post=\"/admin/epc/config/").append(enc(node.name()))
                        .append('/').append(enc(name))
                        .append("\" hx-target=\"#res-cfg-").append(enc(node.name())).append('-').append(enc(name))
                        .append("\" hx-swap=\"innerHTML\" style=\"display:flex;gap:.35rem;align-items:end\">")
                        .append(EpcAdminRenderer.hidden("csrf", csrf(cookie, key, keyQ)))
                        .append("<input name=\"value\" class=\"mono\" required value=\"")
                        .append(EpcAdminRenderer.esc(value)).append("\"/>")
                        .append("<button class=\"btn btn-line\" type=\"submit\">Apply</button></form>")
                        .append("<div id=\"res-cfg-").append(enc(node.name())).append('-').append(enc(name))
                        .append("\"></div></td>");
            } else {
                rows.append("<td></td>");
            }
            rows.append("</tr>");
        }
        return "<section class=\"panel epc-node\"><header class=\"epc-node-head\"><h2>"
                + EpcAdminRenderer.esc(node.name()) + "</h2>"
                + EpcAdminRenderer.badge(r) + "</header>"
                + "<p class=\"hint mono\">" + EpcAdminRenderer.esc(node.baseUrl()) + "</p>"
                + EpcAdminRenderer.answerLine(r, history.lastAnswer(node.name()))
                + "<div class=\"table-wrap\"><table><thead><tr><th>Key</th><th>Value</th><th>Scope</th>"
                + "<th>Doc</th><th>Change</th></tr></thead><tbody>" + rows + "</tbody></table></div></section>";
    }

    @POST
    @Path("/config/{node}/{key}")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public String putConfig(@PathParam("node") String nodeName,
                            @PathParam("key") String configKey,
                            @HeaderParam("Cookie") String cookie,
                            @HeaderParam("X-SF-Admin-Key") String key,
                            @QueryParam("key") String keyQ,
                            @FormParam("csrf") String csrf,
                            @FormParam("value") String value) {
        requireWrite(cookie, key, keyQ, csrf);
        EpcNode node = epcClient().node(nodeName);
        if (node == null) {
            return notConfigured(nodeName);
        }
        if (configKey == null || !configKey.matches("[A-Za-z0-9._-]{1,100}")) {
            return EpcAdminRenderer.fieldError("key", "invalid configuration key");
        }
        try {
            String validValue = EpcInput.configValue(value);
            EpcResponse r = epcClient().send(node, "PUT",
                    "/epc/config/" + enc(configKey), validValue, MediaType.TEXT_PLAIN, actor(cookie));
            touch(r);
            return EpcAdminRenderer.writeResult("config " + configKey + " on " + node.name(), r);
        } catch (EpcValidationException e) {
            return EpcAdminRenderer.fieldError(e.field(), e.getMessage());
        }
    }

    /* ================================================================== *
     * Audit                                                               *
     * ================================================================== */

    @GET
    @Path("/audit")
    @Produces(MediaType.TEXT_HTML)
    public Response auditPage(@HeaderParam("Cookie") String cookie,
                              @HeaderParam("X-SF-Admin-Key") String key,
                              @QueryParam("key") String keyQ) {
        Response denied = pageDenied(cookie, key, keyQ);
        if (denied != null) {
            return denied;
        }
        return page("epc-audit.html", "/admin/epc/audit", cookie, key, keyQ, Map.of());
    }

    @GET
    @Path("/partial/audit")
    @Produces(MediaType.TEXT_HTML)
    public String auditPartial(@QueryParam("limit") Integer limit,
                               @QueryParam("offset") Integer offset,
                               @HeaderParam("Cookie") String cookie,
                               @HeaderParam("X-SF-Admin-Key") String key,
                               @QueryParam("key") String keyQ) {
        requireAdmin(cookie, key, keyQ);
        int l = limit == null || limit < 1 ? 20 : Math.min(limit, Math.max(1, pageMax));
        int o = offset == null || offset < 0 ? 0 : offset;
        EpcNode node = epcClient().node(NODE_HSS);
        if (node == null) {
            return notConfigured(NODE_HSS);
        }
        EpcResponse r = epcClient().get(node, "/epc/admin/audit?limit=" + l + "&offset=" + o,
                actor(cookie));
        touch(r);
        if (!r.ok()) {
            return EpcAdminRenderer.nodeError("EPC audit", node.baseUrl(), r, history.lastAnswer(node.name()));
        }
        long total = number(r.object().get("total"));
        StringBuilder rows = new StringBuilder();
        for (Map<String, Object> item : EpcAdminRenderer.objects(r.object().get("items"))) {
            rows.append("<tr><td class=\"mono\">").append(EpcAdminRenderer.esc(item.get("id"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(item.get("time"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(item.get("actor"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(item.get("action"))).append("</td>")
                    .append("<td class=\"mono\">").append(EpcAdminRenderer.esc(item.get("target"))).append("</td>")
                    .append("<td>").append(EpcAdminRenderer.esc(item.get("result"))).append("</td>")
                    .append("<td class=\"mono epc-json-inline\">")
                    .append(EpcAdminRenderer.esc(item.get("changedFields"))).append("</td></tr>");
        }
        String base = "/admin/epc/partial/audit?limit=" + l;
        return pages.partial("epc-audit-rows.html", Map.of(
                "{{NODE}}", EpcAdminRenderer.esc(node.name()),
                "{{ROWS}}", rows.toString(),
                "{{TOTAL}}", Long.toString(total),
                "{{LIMIT}}", Integer.toString(l),
                "{{OFFSET}}", Integer.toString(o),
                "{{PREV}}", o > 0
                        ? pagerLink("← prev", base + "&offset=" + Math.max(0, o - l), "#epc-audit-list") : "",
                "{{NEXT}}", o + l < total
                        ? pagerLink("next →", base + "&offset=" + (o + l), "#epc-audit-list") : "",
                "{{EMPTY}}", rows.isEmpty() ? "<p class=\"hint\">No audit row.</p>" : ""));
    }

    /* ================================================================== *
     * Auth, CSRF, helpers                                                 *
     * ================================================================== */

    private PortalAuthService.Session session(String cookie) {
        return auth == null ? null : auth.resolve(cookie).orElse(null);
    }

    private boolean keyOk(String key, String keyQ) {
        return AdminCredentials.keyOk(apiKey, key, keyQ);
    }

    private boolean isAdmin(String cookie, String key, String keyQ) {
        PortalAuthService.Session s = session(cookie);
        return keyOk(key, keyQ) || (s != null && s.isAdmin());
    }

    private void requireAdmin(String cookie, String key, String keyQ) {
        if (!isAdmin(cookie, key, keyQ)) {
            throw new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                    .entity("EPC console: ADMIN only").type(MediaType.TEXT_HTML).build());
        }
    }

    private Response pageDenied(String cookie, String key, String keyQ) {
        PortalAuthService.Session s = session(cookie);
        if (isAdmin(cookie, key, keyQ)) {
            return null;
        }
        if (s == null && !keyOk(key, keyQ)) {
            return Response.seeOther(URI.create("/admin/login")).build();
        }
        return Response.status(Response.Status.FORBIDDEN)
                .entity("EPC console: ADMIN only").type(MediaType.TEXT_HTML).build();
    }

    static String csrfMaterial(String sessionToken, String configuredApiKey, boolean keyOk) {
        return AdminCsrf.material(sessionToken, keyOk ? configuredApiKey : null);
    }

    private String csrf(String cookie, String key, String keyQ) {
        String sessionToken = PortalAuthService.parseCookie(cookie, PortalAuthService.COOKIE);
        return AdminCsrf.token(csrfMaterial(sessionToken, apiKey, keyOk(key, keyQ)));
    }

    private void requireWrite(String cookie, String key, String keyQ, String presented) {
        requireAdmin(cookie, key, keyQ);
        String sessionToken = PortalAuthService.parseCookie(cookie, PortalAuthService.COOKIE);
        String material = csrfMaterial(sessionToken, apiKey, keyOk(key, keyQ));
        if (!AdminCsrf.valid(material, presented)) {
            throw new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                    .entity("CSRF token missing or invalid").type(MediaType.TEXT_HTML).build());
        }
    }

    private String actor(String cookie) {
        PortalAuthService.Session s = session(cookie);
        return s == null ? "admin-key" : s.username();
    }

    private EpcAdminPort epcClient() {
        if (epc == null) {
            throw new IllegalStateException("EPC client not wired");
        }
        return epc;
    }

    private void touch(EpcResponse r) {
        if (r != null && r.ok()) {
            history.recordAnswer(r.node(), r.at());
        }
    }

    private String notConfigured(String node) {
        return EpcAdminRenderer.nodeNotConfigured(node);
    }

    private Response page(String template, String activePath, String cookie, String key, String keyQ,
                          Map<String, String> extra) {
        PortalAuthService.Session s = session(cookie);
        Map<String, String> vars = nav.vars(s, activePath, keyOk(key, keyQ));
        vars.put("{{CSRF}}", csrf(cookie, key, keyQ));
        // Also the generic token: AdminPageRenderer injects it into POST forms that do
        // not already carry a csrf field (e.g. the rail logout form).
        vars.put("{{CSRF_TOKEN}}", csrf(cookie, key, keyQ));
        vars.putAll(extra);
        return Response.ok(pages.page(template, vars), MediaType.TEXT_HTML)
                .header("Cache-Control", "no-store")
                .header("Vary", "HX-Request")
                .build();
    }

    /** Selected state of the enabled select, escaped literals only. */
    private static String enabledOptions(Object enabled) {
        boolean on = Boolean.TRUE.equals(enabled) || "true".equalsIgnoreCase(String.valueOf(enabled));
        return "<option value=\"true\"" + (on ? " selected" : "") + ">enabled</option>"
                + "<option value=\"false\"" + (on ? "" : " selected") + ">disabled</option>";
    }

    private static boolean yes(String v) {
        return "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v)
                || "1".equals(v);
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }

    private static List<String> identities(String raw) {
        List<String> out = new ArrayList<>();
        for (String line : raw.split("[,\\n]")) {
            String v = line.trim();
            if (!v.isEmpty()) {
                out.add(EpcInput.imsIdentity("impus", v));
            }
        }
        if (out.isEmpty()) {
            throw new EpcValidationException("impus", "must contain at least one identity");
        }
        return out;
    }

    private static String ruleName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw new EpcValidationException("name", "must not be blank");
        }
        if (n.length() > 64) {
            throw new EpcValidationException("name", "must be at most 64 characters");
        }
        if (n.contains("/") || n.contains("\\")) {
            throw new EpcValidationException("name", "must not contain a path separator");
        }
        return n;
    }

    private static boolean secretName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return n.contains("secret") || n.contains("password") || n.contains("kek")
                || n.equals("ki") || n.equals("opc");
    }

    private static int chargingValue(String v) {
        long n = EpcInput.bitRate("chargingCharacteristics", v, 0);
        if (n > 0xFFFF) {
            throw new EpcValidationException("chargingCharacteristics", "must be 0-65535");
        }
        return (int) n;
    }

    /** Pager link that swaps only the list fragment, keeping the current filter. */
    private static String pagerLink(String label, String url, String target) {
        String safe = EpcAdminRenderer.esc(url);
        return "<a class=\"btn btn-ghost\" href=\"" + safe + "\" hx-get=\"" + safe
                + "\" hx-target=\"" + target + "\" hx-swap=\"innerHTML\">" + label + "</a>";
    }

    private static String form(Map<String, String> fields) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (!b.isEmpty()) {
                b.append('&');
            }
            b.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return b.toString();
    }

    private static long number(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static String lines(Object listValue) {
        if (!(listValue instanceof List<?> l)) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        for (Object o : l) {
            if (o == null) {
                continue;
            }
            if (!b.isEmpty()) {
                b.append('\n');
            }
            b.append(o);
        }
        return b.toString();
    }

    static String enc(String v) {
        return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
