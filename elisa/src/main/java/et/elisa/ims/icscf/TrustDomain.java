package et.elisa.ims.icscf;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Trust-domain decision of the I-CSCF (TS 24.229 §5.3.1.2, §5.3.2.1A, §5.3.5).
 *
 * <p>The specification says the I-CSCF verifies that a request "arrived from a trusted domain"
 * and points to TS 33.210 for how to find that out (docs/3gpp/md/TS_24.229.md:15086-15092,
 * 15498-15503, 15676-15678). TS 33.210 is not part of this tree, so the mechanism it defines
 * (network-domain security, IPsec or TLS between the IM CN subsystem entities) cannot be
 * implemented here. What is implemented is the decision over a configured peer list
 * ({@code sf.ims.trusted-peers}): a peer address belongs to the trust domain when it is one of
 * the configured host names, is inside one of the configured domain suffixes, or is contained
 * in one of the configured IP prefixes.</p>
 */
final class TrustDomain {

    /** Outcome of the peer check. */
    enum Decision {
        /** The peer is inside the trust domain. */
        TRUSTED,
        /** The peer is known and outside the trust domain. */
        UNTRUSTED,
        /** No peer address was available, so nothing can be decided. */
        UNKNOWN
    }

    private record Entry(String host, int prefixBits, byte[] network) {}

    private final List<Entry> entries;

    TrustDomain(String configured) {
        List<Entry> parsed = new ArrayList<>();
        if (configured != null) {
            for (String raw : configured.split(",")) {
                String s = raw.trim();
                if (s.isEmpty()) {
                    continue;
                }
                int slash = s.indexOf('/');
                byte[] addr = slash < 0 ? null : ipv4(s.substring(0, slash));
                if (addr != null) {
                    int bits = parseBits(s.substring(slash + 1), 32);
                    parsed.add(new Entry(null, bits, addr));
                } else {
                    parsed.add(new Entry(s.toLowerCase(Locale.ROOT).replaceAll("^\\[*|\\]*$", ""), -1, null));
                }
            }
        }
        this.entries = List.copyOf(parsed);
    }

    /**
     * @param peerHost host name or IP address of the peer, may carry a port and brackets
     */
    Decision of(String peerHost) {
        String host = hostOnly(peerHost);
        if (host == null) {
            return Decision.UNKNOWN;
        }
        if (entries.isEmpty()) {
            return Decision.UNKNOWN;
        }
        byte[] ip = ipv4(host);
        for (Entry entry : entries) {
            if (entry.network() != null && ip != null && inPrefix(ip, entry)) {
                return Decision.TRUSTED;
            }
            if (entry.host() != null
                    && (host.equals(entry.host()) || host.endsWith("." + entry.host()))) {
                return Decision.TRUSTED;
            }
        }
        return Decision.UNTRUSTED;
    }

    /** Host of a peer value: port, brackets and surrounding whitespace removed, lower case. */
    static String hostOnly(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            return end > 0 ? s.substring(1, end) : null;
        }
        int colon = s.indexOf(':');
        if (colon > 0) {
            s = s.substring(0, colon);
        }
        return s.isBlank() ? null : s;
    }

    private static boolean inPrefix(byte[] ip, Entry entry) {
        int bits = entry.prefixBits();
        for (int i = 0; i < 4; i++) {
            int mask = bits - 8 * i;
            int m = mask >= 8 ? 0xFF : mask <= 0 ? 0 : (0xFF << (8 - mask)) & 0xFF;
            if ((ip[i] & m) != (entry.network()[i] & m)) {
                return false;
            }
        }
        return true;
    }

    private static int parseBits(String raw, int max) {
        try {
            int n = Integer.parseInt(raw.trim());
            return Math.max(0, Math.min(max, n));
        } catch (NumberFormatException e) {
            return max;
        }
    }

    /** Dotted-quad IPv4 address, or {@code null} when {@code raw} is not one. */
    static byte[] ipv4(String raw) {
        if (raw == null) {
            return null;
        }
        String[] parts = raw.trim().split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) {
                    return null;
                }
                out[i] = (byte) v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }
}
