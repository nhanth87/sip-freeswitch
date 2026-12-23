package et.elisa.ims.reg;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Header operations of a proxy core on a received SIP request.
 *
 * <p>The request stays text and only the header fields a clause names are changed, so every
 * other byte (header order, unknown headers, body) survives forwarding: RFC 3261 §16.6 item 1
 * (rfc3261.txt:5561-5570) "The copy MUST initially contain all of the header fields from the
 * received request. Fields not detailed in the processing described below MUST NOT be removed.
 * ... The proxy MUST NOT add to, modify, or remove the message body."</p>
 *
 * <p>The RA's {@code SendProxyRequest} takes the received request text and performs the §16.3
 * validation, the §16.6 Via/Max-Forwards additions, the §16.7 response Via-strip and the §16.10
 * CANCEL match. The route preprocessing of §16.4 and the target handling of §16.5/§16.6 item 6
 * are the proxy core's, i.e. these methods.</p>
 *
 * <p>All methods return the input unchanged when there is nothing to do and never throw on a
 * malformed message; the caller checks {@link #method(String)} and {@link #requestUri(String)}
 * for {@code null} and fails visibly.</p>
 */
public final class SipProxyText {

    /**
     * Parameter of the Route value that carries the original Request-URI when the request is
     * formatted for a strict router (RFC 3261 §16.6 item 6, rfc3261.txt:5775-5788).
     */
    public static final String ORIGINAL_REQUEST_URI_PARAM = "elisa-ruri";

    /**
     * Parameter of our own Record-Route value: the dialog was created by a request this node
     * forwarded as a proxy, so its in-dialog requests are forwarded as a proxy too
     * (RFC 3261 §16.6 item 4, rfc3261.txt:5689-5693: parameters in the Record-Route value are
     * echoed back in the Route header field of later requests).
     */
    public static final String PROXY_ROUTE_PARAM = "elisa-proxy";

    private static final String DEFAULT_PORT = "5060";

    private SipProxyText() {}

    // ── message shape ───────────────────────────────────────────────────

    /** @return the method of the request line, or {@code null} when the text is not a request */
    public static String method(String raw) {
        String line = startLine(raw);
        if (line == null) {
            return null;
        }
        int space = line.indexOf(' ');
        return space > 0 ? line.substring(0, space) : null;
    }

    /** @return the Request-URI (RFC 3261 §7.1), or {@code null} */
    public static String requestUri(String raw) {
        String line = startLine(raw);
        if (line == null) {
            return null;
        }
        int first = line.indexOf(' ');
        if (first < 0) {
            return null;
        }
        int second = line.indexOf(' ', first + 1);
        String uri = second < 0 ? line.substring(first + 1) : line.substring(first + 1, second);
        return uri.isBlank() ? null : uri.trim();
    }

    private static String startLine(String raw) {
        if (raw == null) {
            return null;
        }
        int end = raw.indexOf('\n');
        String line = end < 0 ? raw : raw.substring(0, end);
        if (line.endsWith("\r")) {
            line = line.substring(0, line.length() - 1);
        }
        return line.isBlank() ? null : line;
    }

    // ── header fields ──────────────────────────────────────────────────

    /** @return the first value of {@code name}, or {@code null} */
    public static String header(String raw, String name) {
        List<String> values = headers(raw, name);
        return values.isEmpty() ? null : values.getFirst();
    }

    /** @return every value of {@code name}, in message order */
    public static List<String> headers(String raw, String name) {
        if (raw == null || name == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Field f : parse(raw).fields) {
            if (f.name.equalsIgnoreCase(name)) {
                out.add(f.value);
            }
        }
        return out;
    }

    public static boolean hasHeader(String raw, String name) {
        return header(raw, name) != null;
    }

    public static String removeHeader(String raw, String name) {
        if (raw == null || name == null) {
            return raw;
        }
        Msg m = parse(raw);
        m.fields.removeIf(f -> f.name.equalsIgnoreCase(name));
        return m.render();
    }

    /** Replaces every value of {@code name} with {@code values}; adds it when absent. */
    public static String setHeader(String raw, String name, List<String> values) {
        if (raw == null || name == null || values == null || values.isEmpty()) {
            return raw;
        }
        Msg m = parse(raw);
        int at = -1;
        for (int i = 0; i < m.fields.size(); i++) {
            if (m.fields.get(i).name.equalsIgnoreCase(name)) {
                at = i;
                break;
            }
        }
        m.fields.removeIf(f -> f.name.equalsIgnoreCase(name));
        int insert = at < 0 ? m.fields.size() : Math.min(at, m.fields.size());
        for (int i = values.size() - 1; i >= 0; i--) {
            m.fields.add(insert, Field.of(name, values.get(i)));
        }
        return m.render();
    }

    /**
     * Inserts {@code name: value} before any existing value of {@code name} (RFC 3261
     * §16.6 item 4: "before any existing Record-Route header field values").
     */
    public static String pushHeader(String raw, String name, String value) {
        if (raw == null || name == null || value == null) {
            return raw;
        }
        Msg m = parse(raw);
        int at = m.fields.size();
        for (int i = 0; i < m.fields.size(); i++) {
            if (m.fields.get(i).name.equalsIgnoreCase(name)) {
                at = i;
                break;
            }
        }
        m.fields.add(at, Field.of(name, value));
        return m.render();
    }

    // ── Route header field (RFC 3261 §16.4, §16.6 item 6) ──────────────

    /** @return the first Route value without angle brackets, or {@code null} */
    public static String topRoute(String raw) {
        List<String> values = routeValues(raw);
        return values.isEmpty() ? null : values.getFirst();
    }

    /** Removes the first Route value (§16.4 last paragraph, rfc3261.txt:5388-5389). */
    public static String removeTopRoute(String raw) {
        return removeRouteAt(raw, 0);
    }

    /** Removes the last Route value (the strict-router form of §16.6 item 6). */
    public static String removeLastRoute(String raw) {
        return removeRouteAt(raw, routeValues(raw).size() - 1);
    }

    /** Inserts {@code uri} as the topmost Route value (TS 24.229 §5.3.2.1 step 1). */
    public static String pushRoute(String raw, String uri) {
        if (raw == null || uri == null || uri.isBlank()) {
            return raw;
        }
        return pushHeader(raw, "Route", "<" + strip(uri) + ">");
    }

    /** Appends {@code uri} as the last Route value (§16.6 item 6 strict-router form). */
    public static String appendRoute(String raw, String uri) {
        if (raw == null || uri == null || uri.isBlank()) {
            return raw;
        }
        Msg m = parse(raw);
        int at = m.fields.size();
        for (int i = 0; i < m.fields.size(); i++) {
            if (m.fields.get(i).name.equalsIgnoreCase("Route")) {
                at = i + 1;
            }
        }
        m.fields.add(at, Field.of("Route", "<" + strip(uri) + ">"));
        return m.render();
    }

    /** True when the topmost Route addresses {@code ownUri} (same host and port). */
    public static boolean topRouteIsOwn(String raw, String ownUri) {
        String top = topRoute(raw);
        String authority = authorityOf(top);
        return authority != null && authority.equalsIgnoreCase(authorityOf(ownUri));
    }

    /** True when the topmost Route carries the URI parameter {@code param}. */
    public static boolean topRouteHasParam(String raw, String param) {
        String top = topRoute(raw);
        if (top == null || param == null) {
            return false;
        }
        for (String p : top.split(";")) {
            if (p.trim().equalsIgnoreCase(param)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Formats the request for a strict router: the original Request-URI becomes the last Route
     * value (RFC 3261 §16.6 item 6, rfc3261.txt:5775-5778 "The proxy MUST place the Request-URI
     * into the Route header field as the last value").
     *
     * <p>Needed because {@code SendProxyRequest} puts its {@code targetUri} into the Request-URI
     * (§16.6 item 2) and has no separate next-hop parameter: without this, a loose-routing hop
     * would lose the Request-URI it must keep (§16.5, rfc3261.txt:6671-6677). The receiving
     * proxy restores it with {@link #restoreStrictRoute(String, String)}.</p>
     */
    public static String pushOriginalRequestUri(String raw) {
        String uri = requestUri(raw);
        if (uri == null) {
            return raw;
        }
        List<String> routes = routeValues(raw);
        if (!routes.isEmpty() && hasParam(routes.getLast(), ORIGINAL_REQUEST_URI_PARAM)) {
            return raw;
        }
        return appendRoute(raw, uri + ";" + ORIGINAL_REQUEST_URI_PARAM);
    }

    /**
     * Receive side of the strict-router form (RFC 3261 §16.4, rfc3261.txt:5343-5349): when the
     * Request-URI is one of our own URIs and the last Route value carries
     * {@link #ORIGINAL_REQUEST_URI_PARAM}, the Request-URI is replaced with that value and the
     * Route value is removed.
     */
    public static String restoreStrictRoute(String raw, String ownUri) {
        if (raw == null) {
            return null;
        }
        String authority = authorityOf(requestUri(raw));
        if (authority == null || !authority.equalsIgnoreCase(authorityOf(ownUri))) {
            return raw;
        }
        List<String> routes = routeValues(raw);
        if (routes.isEmpty()) {
            return raw;
        }
        String last = routes.getLast();
        if (!hasParam(last, ORIGINAL_REQUEST_URI_PARAM)) {
            return raw;
        }
        String original = stripParam(last, ORIGINAL_REQUEST_URI_PARAM);
        String restored = setRequestUri(raw, original);
        return removeLastRoute(restored);
    }

    /** Replaces the Request-URI in the start line (RFC 3261 §7.1). */
    public static String setRequestUri(String raw, String uri) {
        if (raw == null || uri == null || uri.isBlank()) {
            return raw;
        }
        int eol = raw.indexOf('\n');
        String line = eol < 0 ? raw : raw.substring(0, eol);
        String rest = eol < 0 ? "" : raw.substring(eol);
        String ending = line.endsWith("\r") ? "\r" : "";
        if (ending.length() == 1) {
            line = line.substring(0, line.length() - 1);
        }
        int first = line.indexOf(' ');
        int second = first < 0 ? -1 : line.indexOf(' ', first + 1);
        if (first < 0) {
            return raw;
        }
        String rebuilt = line.substring(0, first + 1) + uri
                + (second < 0 ? "" : line.substring(second));
        return rebuilt + ending + rest;
    }

    // ── parameter helpers ──────────────────────────────────────────────

    public static boolean hasParam(String uri, String param) {
        if (uri == null || param == null) {
            return false;
        }
        for (String p : strip(uri).split(";")) {
            if (p.trim().equalsIgnoreCase(param)) {
                return true;
            }
        }
        return false;
    }

    /** Removes {@code ;param} from {@code uri}. */
    public static String stripParam(String uri, String param) {
        if (uri == null || param == null) {
            return uri;
        }
        StringBuilder out = new StringBuilder();
        String[] parts = strip(uri).split(";", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0 && parts[i].trim().equalsIgnoreCase(param)) {
                continue;
            }
            if (i > 0) {
                out.append(';');
            }
            out.append(parts[i]);
        }
        return out.toString();
    }

    /** Strips {@code <...>} and surrounding whitespace. */
    public static String strip(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        if (s.startsWith("<")) {
            int end = s.indexOf('>');
            s = end > 0 ? s.substring(1, end) : s.substring(1);
        }
        return s.trim();
    }

    /** host:port (default 5060) of a SIP URI, lowercase, or {@code null}. */
    static String authorityOf(String uri) {
        String s = strip(uri);
        if (s == null || s.isBlank()) {
            return null;
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            String scheme = s.substring(0, colon);
            if (scheme.equalsIgnoreCase("sip") || scheme.equalsIgnoreCase("sips")) {
                s = s.substring(colon + 1);
            }
        }
        int at = s.indexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        int semi = s.indexOf(';');
        if (semi >= 0) {
            s = s.substring(0, semi);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int question = s.indexOf('?');
        if (question >= 0) {
            s = s.substring(0, question);
        }
        String host;
        String port = DEFAULT_PORT;
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end < 0) {
                return null;
            }
            host = s.substring(1, end);
            if (end + 1 < s.length() && s.charAt(end + 1) == ':') {
                port = s.substring(end + 2);
            }
        } else {
            int c = s.lastIndexOf(':');
            if (c > 0) {
                host = s.substring(0, c);
                port = s.substring(c + 1);
            } else {
                host = s;
            }
        }
        if (host.isBlank()) {
            return null;
        }
        return host.toLowerCase(Locale.ROOT) + ":" + (port.isBlank() ? DEFAULT_PORT : port);
    }

    // ── Route value handling ───────────────────────────────────────────

    private static List<String> routeValues(String raw) {
        List<String> out = new ArrayList<>();
        for (String value : headers(raw, "Route")) {
            for (String part : splitValues(value)) {
                out.add(strip(part));
            }
        }
        return out;
    }

    private static String removeRouteAt(String raw, int index) {
        if (raw == null || index < 0) {
            return raw;
        }
        Msg m = parse(raw);
        int seen = 0;
        for (int i = 0; i < m.fields.size(); i++) {
            Field f = m.fields.get(i);
            if (!f.name.equalsIgnoreCase("Route")) {
                continue;
            }
            List<String> values = splitValues(f.value);
            if (index < seen + values.size()) {
                int inField = index - seen;
                if (values.size() == 1) {
                    m.fields.remove(i);
                } else {
                    values.remove(inField);
                    m.fields.set(i, Field.of(f.name, String.join(", ", values)));
                }
                return m.render();
            }
            seen += values.size();
        }
        return raw;
    }

    /** Splits a header value on commas outside {@code <...>} and quoted strings. */
    static List<String> splitValues(String value) {
        List<String> out = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return out;
        }
        StringBuilder current = new StringBuilder();
        boolean inAngle = false;
        boolean inQuote = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '<' && !inQuote) {
                inAngle = true;
            } else if (c == '>' && !inQuote) {
                inAngle = false;
            } else if (c == '"') {
                inQuote = !inQuote;
            }
            if (c == ',' && !inAngle && !inQuote) {
                addValue(out, current);
                continue;
            }
            current.append(c);
        }
        addValue(out, current);
        return out;
    }

    private static void addValue(List<String> out, StringBuilder current) {
        String v = current.toString().trim();
        if (!v.isEmpty()) {
            out.add(v);
        }
        current.setLength(0);
    }

    // ── parse / render ────────────────────────────────────────────────

    private static Msg parse(String raw) {
        if (raw == null) {
            return new Msg("", new ArrayList<>(), new ArrayList<>(), "\r\n");
        }
        String sep = raw.contains("\r\n") ? "\r\n" : "\n";
        String[] parts = raw.split("\r?\n", -1);
        int end = parts.length;
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].isEmpty()) {
                end = i;
                break;
            }
        }
        String startLine = parts.length == 0 ? "" : parts[0];
        List<Field> fields = new ArrayList<>();
        for (int i = 1; i < end; i++) {
            String line = parts[i];
            if ((line.startsWith(" ") || line.startsWith("\t")) && !fields.isEmpty()) {
                Field f = fields.getLast();
                f.lines.add(line);
                f.value = f.value + " " + line.trim();
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                Field malformed = Field.of("", line);
                malformed.lines = new ArrayList<>(List.of(line));
                fields.add(malformed);
                continue;
            }
            Field f = Field.of(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            f.lines = new ArrayList<>(List.of(line));
            fields.add(f);
        }
        List<String> tail = new ArrayList<>(Arrays.asList(parts).subList(end, parts.length));
        return new Msg(startLine, fields, tail, sep);
    }

    private static final class Msg {
        final String startLine;
        final List<Field> fields;
        final List<String> tail;
        final String sep;

        Msg(String startLine, List<Field> fields, List<String> tail, String sep) {
            this.startLine = startLine;
            this.fields = fields;
            this.tail = tail;
            this.sep = sep;
        }

        String render() {
            List<String> lines = new ArrayList<>();
            lines.add(startLine);
            for (Field f : fields) {
                if (f.lines == null) {
                    lines.add(f.name.isEmpty() ? f.value : f.name + ": " + f.value);
                } else {
                    lines.addAll(f.lines);
                }
            }
            lines.addAll(tail);
            return String.join(sep, lines);
        }
    }

    private static final class Field {
        final String name;
        String value;
        /** Original lines (with folded continuations) or {@code null} for a synthesized field. */
        List<String> lines;

        private Field(String name, String value) {
            this.name = name;
            this.value = value;
        }

        static Field of(String name, String value) {
            return new Field(name, value);
        }
    }
}
