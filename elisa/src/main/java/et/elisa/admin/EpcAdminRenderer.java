package et.elisa.admin;

import et.elisa.epc.EpcJson;
import et.elisa.epc.EpcResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * HTML fragments of the EPC console.
 *
 * <p>Every value that comes from a node is escaped. A failed call renders the
 * state of that node (UP / DOWN / UNREACHABLE / UNAUTHORIZED / UNAVAILABLE) and
 * never a table of old or empty data; up, down and unreachable differ by text
 * and marker, not only by colour.</p>
 */
public final class EpcAdminRenderer {

    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private EpcAdminRenderer() {
    }

    public static String esc(Object value) {
        return AdminPageRenderer.esc(value);
    }

    public static String clock(Instant at) {
        return at == null ? "never" : CLOCK.format(at);
    }

    /* ------------------------------------------------------------------ *
     * Node state                                                          *
     * ------------------------------------------------------------------ */

    /** Text + shape marker + colour class; never colour alone. */
    public static String badge(EpcResponse r) {
        if (r.ok()) {
            return "<span class=\"badge badge-live\">● UP</span>";
        }
        String marker = r.hasHttpAnswer() ? "✕" : "?";
        return "<span class=\"badge badge-down\">" + marker + " " + esc(r.state()) + "</span>";
    }

    public static String notConfiguredBadge() {
        return "<span class=\"badge badge-line\">– NOT CONFIGURED</span>";
    }

    /** One-line timing; a failed call shows the last answer explicitly as stale. */
    public static String answerLine(EpcResponse r, Instant lastAnswer) {
        StringBuilder b = new StringBuilder("<p class=\"hint mono epc-answer\">");
        if (r.ok()) {
            b.append("answered ").append(clock(r.at()));
        } else {
            b.append("attempt ").append(clock(r.at()));
        }
        b.append(" · ").append(r.elapsedMs()).append(" ms");
        if (r.hasHttpAnswer()) {
            b.append(" · HTTP ").append(r.status());
        }
        if (!r.ok()) {
            if (lastAnswer != null) {
                b.append(" · last answer ").append(clock(lastAnswer)).append(" (STALE)");
            } else {
                b.append(" · no answer yet");
            }
        }
        return b.append("</p>").toString();
    }

    /** The API's error text (field first) or the transport reason. */
    public static String errorText(EpcResponse r) {
        if (r.error() != null) {
            return esc(r.error());
        }
        Map<String, Object> o = r.object();
        Object field = o.get("field");
        Object error = o.get("error");
        if (error != null) {
            return (field == null ? "" : "<span class=\"mono\">" + esc(field) + "</span>: ")
                    + esc(error);
        }
        String body = r.body() == null ? "" : r.body().trim();
        if (!body.isEmpty()) {
            return "<span class=\"mono\">" + esc(shorten(body, 300)) + "</span>";
        }
        return "HTTP " + r.status();
    }

    /** Panel for a node that did not answer usefully: state only, no data table. */
    public static String nodeError(String title, String subtitle, EpcResponse r, Instant lastAnswer) {
        return "<section class=\"panel epc-node\">"
                + "<header class=\"epc-node-head\"><h2>" + esc(title) + "</h2>" + badge(r) + "</header>"
                + (subtitle == null || subtitle.isBlank() ? ""
                        : "<p class=\"hint mono\">" + esc(subtitle) + "</p>")
                + "<p class=\"epc-state\"><strong>[" + esc(r.state()) + "]</strong> " + errorText(r) + "</p>"
                + answerLine(r, lastAnswer)
                + "</section>";
    }

    /* ------------------------------------------------------------------ *
     * Topology                                                            *
     * ------------------------------------------------------------------ */

    /** A reachable node: its peer-evidence links from {@code GET /epc/status}. */
    public static String nodeUp(String name, String baseUrl, EpcResponse r, Instant lastAnswer) {
        Map<String, Object> links = map(r.object().get("links"));
        StringBuilder b = new StringBuilder();
        b.append("<section class=\"panel epc-node\">")
                .append("<header class=\"epc-node-head\"><h2>").append(esc(name)).append("</h2>")
                .append(badge(r)).append("</header>")
                .append("<p class=\"hint mono\">").append(esc(baseUrl)).append("</p>")
                .append(answerLine(r, lastAnswer))
                .append("<p class=\"hint\">status: <span class=\"mono\">")
                .append(esc(r.text("status").isEmpty() ? "UP" : r.text("status")))
                .append("</span> · <code>live</code> is peer evidence (CEA / Echo / Association), never LISTEN.</p>");
        if (links.isEmpty()) {
            b.append("<p class=\"hint\">No link reported by this node.</p>");
        } else {
            b.append("<div class=\"table-wrap\"><table><thead><tr><th>Link</th><th>State</th>")
                    .append("<th>Evidence</th></tr></thead><tbody>");
            for (Map.Entry<String, Object> e : links.entrySet()) {
                Map<String, Object> link = map(e.getValue());
                boolean live = Boolean.TRUE.equals(link.get("live"));
                b.append("<tr><td class=\"mono\">").append(esc(linkLabel(e.getKey()))).append("</td>")
                        .append("<td>").append(live
                                ? "<span class=\"badge badge-live\">● UP</span>"
                                : "<span class=\"badge badge-down\">○ DOWN</span>")
                        .append("</td><td class=\"mono\">")
                        .append(esc(link.get("evidence") == null
                                ? (live ? "peer evidence" : "no peer evidence") : link.get("evidence")))
                        .append("</td></tr>");
            }
            b.append("</tbody></table></div>");
        }
        return b.append("</section>").toString();
    }

    public static String nodeNotConfigured(String name) {
        return "<section class=\"panel epc-node\"><header class=\"epc-node-head\"><h2>"
                + esc(name) + "</h2>" + notConfiguredBadge() + "</header>"
                + "<p class=\"hint\">No base URL configured for this node in <code>sf.epc.nodes</code>.</p></section>";
    }

    /** The IMS links Elisa itself knows: Diameter Cx peer state and ESL. */
    public static String imsLinks(String nodeId, Boolean cxReady, Boolean cxConnected, Boolean cxBound,
                                  Boolean eslLive) {
        StringBuilder b = new StringBuilder();
        b.append("<section class=\"panel epc-node\"><header class=\"epc-node-head\">")
                .append("<h2>IMS node</h2><span class=\"badge badge-line\">ELISA</span></header>")
                .append("<p class=\"hint mono\">").append(esc(nodeId == null ? "elisa" : nodeId)).append("</p>")
                .append("<div class=\"table-wrap\"><table><thead><tr><th>Link</th><th>State</th>")
                .append("<th>Detail</th></tr></thead><tbody>");
        b.append("<tr><td class=\"mono\">Cx peer (HSS)</td><td>").append(live(cxReady)).append("</td>")
                .append("<td class=\"mono\">").append(cxReady == null ? "not wired in this deployment"
                        : "peerReady=" + cxReady + " connected=" + cxConnected + " bound=" + cxBound)
                .append("</td></tr>");
        b.append("<tr><td class=\"mono\">ESL (FreeSWITCH)</td><td>").append(live(eslLive)).append("</td>")
                .append("<td class=\"mono\">").append(eslLive == null ? "not wired in this deployment"
                        : "eslLive=" + eslLive + " (heartbeat, not LISTEN)")
                .append("</td></tr>");
        return b.append("</tbody></table></div></section>").toString();
    }

    private static String live(Boolean value) {
        if (value == null) {
            return "<span class=\"badge badge-line\">? UNKNOWN</span>";
        }
        return value
                ? "<span class=\"badge badge-live\">● UP</span>"
                : "<span class=\"badge badge-down\">○ DOWN</span>";
    }

    static String linkLabel(String name) {
        if (name == null) {
            return "";
        }
        return switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "s6a" -> "S6a";
            case "cx" -> "Cx";
            case "s11" -> "S11";
            case "s5" -> "S5-C";
            case "sxa" -> "Sxa";
            case "sxb" -> "Sxb";
            case "gx" -> "Gx";
            case "gy" -> "Gy";
            case "rx" -> "Rx";
            case "gtp" -> "GTP-C";
            case "pfcp" -> "PFCP";
            case "up" -> "User plane";
            default -> name;
        };
    }

    /* ------------------------------------------------------------------ *
     * Generic tables                                                      *
     * ------------------------------------------------------------------ */

    public static String kvTable(Map<String, Object> row, List<String> fields) {
        StringBuilder b = new StringBuilder("<div class=\"table-wrap\"><table><tbody>");
        for (String f : fields) {
            b.append("<tr><th class=\"mono\">").append(esc(f)).append("</th><td>")
                    .append(value(row.get(f))).append("</td></tr>");
        }
        return b.append("</tbody></table></div>").toString();
    }

    /** Scalar escaped; object/array as compact escaped JSON. */
    public static String value(Object v) {
        if (v == null) {
            return "<span class=\"hint\">null</span>";
        }
        if (v instanceof Map<?, ?> || v instanceof List<?>) {
            return "<code class=\"mono epc-json-inline\">" + esc(EpcJson.write(v)) + "</code>";
        }
        return esc(v);
    }

    public static String jsonBlock(Object v) {
        return "<pre class=\"mono epc-json\">" + esc(EpcJson.pretty(v)) + "</pre>";
    }

    /* ------------------------------------------------------------------ *
     * Write result                                                        *
     * ------------------------------------------------------------------ */

    /**
     * Answer of one write: state, the node's error or the changed fields, and
     * every Diameter message the API reports (sent, or not sent and why).
     */
    public static String writeResult(String title, EpcResponse r) {
        StringBuilder b = new StringBuilder("<div class=\"panel epc-result\">");
        b.append("<h3>").append(esc(title)).append("</h3>");
        b.append("<p>").append(badge(r)).append(" <span class=\"hint mono\">node ")
                .append(esc(r.node())).append(" · ").append(r.elapsedMs()).append(" ms · ")
                .append(clock(r.at())).append("</span></p>");
        if (!r.ok()) {
            b.append("<p class=\"epc-state\"><strong>[").append(esc(r.state())).append("]</strong> ")
                    .append(errorText(r)).append("</p></div>");
            return b.toString();
        }
        Map<String, Object> answer = r.object();
        if (!answer.isEmpty()) {
            b.append("<div class=\"table-wrap\"><table><tbody>");
            for (Map.Entry<String, Object> e : answer.entrySet()) {
                if ("diameter".equals(e.getKey())) {
                    continue;
                }
                if (isSecretName(e.getKey())) {
                    continue;
                }
                b.append("<tr><th class=\"mono\">").append(esc(e.getKey())).append("</th><td>")
                        .append(value(e.getValue())).append("</td></tr>");
            }
            b.append("</tbody></table></div>");
        }
        b.append(diameterBlock(map(answer.get("diameter"))));
        return b.append("</div>").toString();
    }

    private static String diameterBlock(Map<String, Object> diameter) {
        if (diameter.isEmpty()) {
            return "";
        }
        StringBuilder b = new StringBuilder("<h4>Network effect</h4>");
        boolean linkUp = Boolean.TRUE.equals(diameter.get("linkUp"));
        b.append("<p class=\"mono\">Diameter link: ").append(linkUp
                        ? "<span class=\"badge badge-live\">● UP</span>"
                        : "<span class=\"badge badge-down\">○ DOWN</span>")
                .append("</p>");
        List<Map<String, Object>> messages = EpcJson.objects(diameter.get("messages"));
        if (messages.isEmpty()) {
            b.append("<p class=\"hint\">No Diameter message reported.</p>");
        } else {
            b.append("<div class=\"table-wrap\"><table><thead><tr><th>Message</th><th>Result</th>")
                    .append("<th>Reason</th></tr></thead><tbody>");
            for (Map<String, Object> m : messages) {
                boolean sent = Boolean.TRUE.equals(m.get("sent"));
                b.append("<tr><td class=\"mono\">").append(esc(m.get("command"))).append("</td><td>")
                        .append(sent ? "<span class=\"badge badge-live\">[SENT]</span>"
                                : "<span class=\"badge badge-down\">[NOT SENT]</span>")
                        .append("</td><td class=\"mono\">")
                        .append(sent ? "" : esc(m.get("reason"))).append("</td></tr>");
            }
            b.append("</tbody></table></div>");
        }
        return b.toString();
    }

    private static boolean isSecretName(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        return n.equals("ki") || n.equals("opc") || n.equals("amf") || n.equals("password")
                || n.contains("secret");
    }

    /** Escaped message for a form-level validation error. */
    public static String fieldError(String field, String message) {
        return "<p class=\"epc-field-error\"><span class=\"mono\">" + esc(field) + "</span>: "
                + esc(message) + "</p>";
    }

    /* ------------------------------------------------------------------ *
     * Helpers                                                             *
     * ------------------------------------------------------------------ */

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    public static List<Map<String, Object>> objects(Object v) {
        return EpcJson.objects(v);
    }

    public static String bool(Object v) {
        if (v == null) {
            return "—";
        }
        boolean b = Boolean.parseBoolean(String.valueOf(v));
        return b ? "yes" : "no";
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** Key-value form hidden input, escaped. */
    public static String hidden(String name, Object value) {
        return "<input type=\"hidden\" name=\"" + esc(name) + "\" value=\"" + esc(value) + "\"/>";
    }
}
