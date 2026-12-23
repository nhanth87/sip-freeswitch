package et.elisa.epc;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Parser for {@code sf.epc.nodes}, e.g.
 * {@code hss=http://epc-hss:8099,sgwc=http://epc-sgwc:8099}.
 *
 * <p>Entries that cannot be used are returned as human-readable errors and are
 * never echoed back: a malformed URL could contain a secret, so only the node
 * name is named. The console shows these errors next to the topology.</p>
 */
public final class EpcNodes {

    /** Parsed result: usable nodes in configuration order plus ignored-entry errors. */
    public record Parsed(List<EpcNode> nodes, List<String> errors) {
        public boolean configured() {
            return !nodes.isEmpty();
        }
    }

    private EpcNodes() {
    }

    public static Parsed parse(String raw) {
        List<EpcNode> nodes = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (raw == null || raw.isBlank() || "none".equalsIgnoreCase(raw.trim())) {
            return new Parsed(List.copyOf(nodes), List.copyOf(errors));
        }
        Set<String> seen = new HashSet<>();
        for (String part : raw.split(",")) {
            String entry = part.trim();
            if (entry.isEmpty()) {
                continue;
            }
            int eq = entry.indexOf('=');
            if (eq <= 0 || eq == entry.length() - 1) {
                errors.add("ignored entry without name=url");
                continue;
            }
            String name = entry.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String url = entry.substring(eq + 1).trim();
            if (!name.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
                errors.add("ignored entry with an invalid node name");
                continue;
            }
            String normalized;
            try {
                normalized = normalizeUrl(url);
            } catch (IllegalArgumentException e) {
                errors.add("node '" + name + "': " + e.getMessage());
                continue;
            }
            if (!seen.add(name)) {
                errors.add("node '" + name + "' is configured twice; the first entry is used");
                continue;
            }
            nodes.add(new EpcNode(name, normalized));
        }
        return new Parsed(List.copyOf(nodes), List.copyOf(errors));
    }

    /**
     * Accept only an http(s) origin with an optional path prefix. User info,
     * query and fragment are refused so a key can never ride inside a node URL.
     */
    static String normalizeUrl(String raw) {
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("base URL is not a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("base URL must start with http:// or https://");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("base URL has no host");
        }
        if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("base URL must not carry user info, a query or a fragment");
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        StringBuilder out = new StringBuilder(scheme).append("://").append(uri.getHost());
        if (uri.getPort() >= 0) {
            out.append(':').append(uri.getPort());
        }
        if (!path.isEmpty()) {
            out.append(path);
        }
        return out.toString();
    }
}
