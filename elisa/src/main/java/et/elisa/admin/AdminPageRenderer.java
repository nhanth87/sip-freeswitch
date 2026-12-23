package et.elisa.admin;

import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class AdminPageRenderer {
    @ConfigProperty(name = "sf.html-dir") java.util.Optional<String> configuredRoot = java.util.Optional.empty();

    private static final Pattern POST_FORM = Pattern.compile("(?i)(<form\\b[^>]*\\bmethod\\s*=\\s*\"post\"[^>]*>)");
    private static final Pattern TOKEN_LEFT = Pattern.compile("\\{\\{[A-Z0-9_]+}}");

    public String page(String name, Map<String, String> vars) { return injectCsrf(render("admin/" + name, vars), vars); }
    public String partial(String name, Map<String, String> vars) { return render("partials/" + name, vars); }
    public byte[] staticAsset(String name) {
        return read("static/" + name).orElseGet(() -> read("admin/static/" + name).orElse(null));
    }
    private String render(String relative, Map<String, String> vars) {
        String html = read(relative).map(bytes -> new String(bytes, StandardCharsets.UTF_8)).orElse("");
        for (var entry : vars.entrySet()) html = html.replace(entry.getKey(), entry.getValue() == null ? "" : entry.getValue());
        return TOKEN_LEFT.matcher(html).replaceAll("");
    }

    /**
     * Injects the CSRF meta tag (read by {@code sf-shell.js} for HTMX/fetch) and a hidden
     * field into every POST form when a token is present (S6). Forms that already carry a
     * {@code csrf} field (EPC console) are left alone; login has no token yet.
     */
    static String injectCsrf(String html, Map<String, String> vars) {
        if (html == null || html.isEmpty() || vars == null) {
            return html;
        }
        String token = vars.get("{{CSRF_TOKEN}}");
        if (token == null || token.isBlank()) {
            return html;
        }
        String meta = "<meta name=\"sf-csrf\" content=\"" + esc(token) + "\"/>";
        if (html.contains("</head>")) {
            html = html.replace("</head>", "  " + meta + "\n</head>");
        }
        String field = "<input type=\"hidden\" name=\"csrf\" value=\"" + esc(token) + "\"/>";
        Matcher m = POST_FORM.matcher(html);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(html, last, m.end());
            int close = html.indexOf("</form>", m.end());
            String inner = close < 0 ? "" : html.substring(m.end(), close);
            if (!inner.contains("name=\"csrf\"")) {
                out.append(field);
            }
            last = m.end();
        }
        out.append(html, last, html.length());
        return out.toString();
    }
    private java.util.Optional<byte[]> read(String relative) {
        if (relative == null || relative.contains("..")) return java.util.Optional.empty();
        try {
            Path root = root(); Path file = root.resolve(relative).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) return java.util.Optional.empty();
            // S16: the lexical check above does not see a symlink; compare real paths.
            Path realRoot = root.toRealPath();
            Path real = file.toRealPath();
            return real.startsWith(realRoot) ? java.util.Optional.of(Files.readAllBytes(real)) : java.util.Optional.empty();
        } catch (IOException ex) { return java.util.Optional.empty(); }
    }
    private Path root() {
        String configured = configuredRoot.orElse("");
        if (!configured.isBlank()) return Path.of(configured).toAbsolutePath().normalize();
        String appHome = System.getenv("APP_HOME");
        if (appHome != null && Files.isDirectory(Path.of(appHome, "app", "html"))) {
            return Path.of(appHome, "app", "html").toAbsolutePath().normalize();
        }
        // w11 finding 1: the fallback must be normalized too, or read()'s startsWith fails.
        Path local = Path.of("app/html");
        return (Files.isDirectory(local) ? local : Path.of("../app/html")).toAbsolutePath().normalize();
    }
    public static String esc(Object value) {
        return value == null ? "" : value.toString()
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
