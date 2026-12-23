package et.elisa.epc;

import java.util.Locale;

/**
 * One EPC management endpoint: a logical node name and its HTTP base URL.
 *
 * <p>The admin key is <b>not</b> part of the node: it travels only in the
 * {@code X-EPC-Admin-Key} header (see {@link EpcAdminClient}).</p>
 */
public record EpcNode(String name, String baseUrl) {

    public EpcNode {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("node name is required");
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("node base URL is required");
        }
        name = name.trim().toLowerCase(Locale.ROOT);
        baseUrl = baseUrl.trim();
    }

    public boolean named(String other) {
        return other != null && name.equals(other.trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        return name + "=" + baseUrl;
    }
}
