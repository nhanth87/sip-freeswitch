package et.elisa.ims.gm;

/**
 * {@code sf.ims.gm.security} — the P-CSCF's policy for Gm IPsec security-mode set-up
 * (TS 33.203 clause 7, RFC 3329).
 *
 * <ul>
 *   <li>{@link #REQUIRED} — the product default: a REGISTER that cannot establish the Gm
 *       SAs is refused visibly, never silently downgraded.</li>
 *   <li>{@link #OPTIONAL} — proceed unprotected only where the text allows it, with a
 *       WARN log (no keys, ever).</li>
 *   <li>{@link #OFF} — legacy behaviour (today's P-CSCF, no sec-agree).</li>
 * </ul>
 */
public enum GmSecurityMode {
    REQUIRED, OPTIONAL, OFF;

    /**
     * Parses the setting. An invalid value is refused with a clear message — the caller
     * stops the node at start, never defaults silently (RULES §6 fail-closed).
     */
    public static GmSecurityMode parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "sf.ims.gm.security is unset — allowed values: required|optional|off");
        }
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "required" -> REQUIRED;
            case "optional" -> OPTIONAL;
            case "off" -> OFF;
            default -> throw new IllegalArgumentException(
                    "sf.ims.gm.security=" + value + " is not required|optional|off");
        };
    }
}
