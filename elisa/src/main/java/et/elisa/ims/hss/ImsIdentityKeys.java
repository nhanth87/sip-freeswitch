package et.elisa.ims.hss;

import et.elisa.ims.digest.SipDigestAuth;

/**
 * O(1) identity candidates (IMPU/IMPI/MSISDN/user-part) — no table scan.
 * Scale-independent: never scan {@code ims_subscriber}; always exact-key candidates.
 */
public final class ImsIdentityKeys {

    private ImsIdentityKeys() {}

    /**
     * Private user identity of a REGISTER, TS 24.229 §5.4.1.2.1 step 1: the "username"
     * Authorization header field parameter when the request carries an Authorization header
     * field, otherwise derived from the public user identity in the To header field as
     * §5.3.1.2 says (URI scheme, port number, URI parameters and To header field parameters
     * removed).
     */
    public static String privateIdentity(String authorization, String toUri) {
        String username = SipDigestAuth.param(authorization, "username");
        return normalizePrivateIdentity(username == null || username.isBlank() ? toUri : username);
    }

    /** Scheme, port number, URI parameters and header field parameters removed (TS 24.229 §5.3.1.2). */
    public static String normalizePrivateIdentity(String raw) {
        String uri = uriOnly(raw, false);
        if (uri == null) {
            return null;
        }
        String s = stripPort(stripUriParameters(uri));
        return s.isBlank() ? null : s;
    }

    /**
     * Public user identity of a received header field: the URI inside angle brackets with
     * port number, URI parameters and header field parameters removed (TS 24.229 §5.3.1.2
     * prescribes that removal for the To header field). The scheme is kept: this is the
     * Cx Public-Identity.
     */
    public static String publicIdentity(String raw) {
        String uri = uriOnly(raw, true);
        if (uri == null) {
            return null;
        }
        String s = stripPort(stripUriParameters(uri));
        return s.isBlank() ? null : s;
    }

    /**
     * The URI of a header field value: display name taken off; header field parameters that
     * follow the URI go with the URI parameters (both start at ';').
     *
     * @param keepScheme keep {@code sip:}/{@code sips:}/{@code tel:} (public identity) or remove it
     *                   (private identity, TS 24.229 §5.3.1.2 "removing URI scheme")
     */
    private static String uriOnly(String raw, boolean keepScheme) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        int lt = s.indexOf('<');
        int gt = lt < 0 ? -1 : s.indexOf('>', lt);
        if (lt >= 0 && gt > lt) {
            s = s.substring(lt + 1, gt);
        }
        s = s.trim();
        boolean hasScheme = s.regionMatches(true, 0, "sip:", 0, 4)
                || s.regionMatches(true, 0, "sips:", 0, 5)
                || s.regionMatches(true, 0, "tel:", 0, 4);
        if (hasScheme && !keepScheme) {
            s = s.substring(s.indexOf(':') + 1);
        }
        return s.trim();
    }

    /** Everything from the first ';' on is a URI parameter (TS 24.229 §5.3.1.2). */
    private static String stripUriParameters(String s) {
        int semi = s.indexOf(';');
        return (semi < 0 ? s : s.substring(0, semi)).trim();
    }

    /** Port of the host part removed; IPv6 literals keep their brackets. */
    private static String stripPort(String s) {
        int at = s.lastIndexOf('@');
        String user = at < 0 ? null : s.substring(0, at);
        String host = at < 0 ? s : s.substring(at + 1);
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end > 0) {
                host = host.substring(0, end + 1);
            }
        } else {
            int colon = host.indexOf(':');
            if (colon > 0) {
                host = host.substring(0, colon);
            }
        }
        return user == null ? host : user + "@" + host;
    }

    public static String realmOrDefault(String realm) {
        if (realm == null || realm.isBlank()) {
            return "ims.lab";
        }
        return realm.trim();
    }

    /** Bare user-part: {@code alice} from {@code sip:alice@ims.lab} or {@code alice}. */
    public static String userPart(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        if (s.regionMatches(true, 0, "sip:", 0, 4)) {
            s = s.substring(4);
        }
        int at = s.indexOf('@');
        return at > 0 ? s.substring(0, at) : s;
    }

    public static String impu(String userPart, String realm) {
        if (userPart == null || userPart.isBlank()) {
            return null;
        }
        return "sip:" + userPart.trim() + "@" + realmOrDefault(realm);
    }

    public static String impi(String userPart, String realm) {
        if (userPart == null || userPart.isBlank()) {
            return null;
        }
        return userPart.trim() + "@" + realmOrDefault(realm);
    }

    /**
     * Exact IMPU keys to try for binding / LIR (no table scan).
     * {@code sip:bob@10.0.0.1} and {@code bob} both map to {@code sip:bob@ims.lab}.
     */
    public static java.util.List<String> bindingKeys(String raw) {
        return bindingKeys(raw, null);
    }

    public static java.util.List<String> bindingKeys(String raw, String realm) {
        if (raw == null || raw.isBlank()) {
            return java.util.List.of();
        }
        String r = realmOrDefault(realm);
        String s = raw.trim();
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        keys.add(s);
        String user = userPart(s);
        if (user != null && !user.isBlank()) {
            keys.add(impu(user, r));
            if (!s.regionMatches(true, 0, "sip:", 0, 4)) {
                if (s.indexOf('@') > 0) {
                    keys.add("sip:" + s);
                } else {
                    keys.add(impu(s, r));
                }
            }
        }
        return java.util.List.copyOf(keys);
    }
}
