package et.elisa.ims.hss;

/**
 * The S-CSCF assigned to an IMS subscription and the Diameter route to reach it.
 *
 * <p>{@code scscfName} is the Server-Name received in a Cx request (TS 29.228
 * §6.3.1 step 5: the HSS stores the S-CSCF name). {@code originHost} /
 * {@code originRealm} are the Origin-Host/Origin-Realm of the same Diameter
 * dialogue: Origin-Host is the "Diameter client address" compared in
 * TS 29.228 §8.1.1 and the Destination-Host of a server-initiated RTR/PPR
 * (RFC 6733 §6.1.3), which is not necessarily the host inside Server-Name.</p>
 */
public record ScscfRoute(String scscfName, String originHost, String originRealm) {

    public ScscfRoute {
        scscfName = blankToNull(scscfName);
        originHost = blankToNull(originHost);
        originRealm = blankToNull(originRealm);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    /** Destination-Host of RTR/PPR: the Origin-Host used on the Cx dialogue. */
    public String destinationHost() {
        return originHost;
    }

    /** Destination-Realm of RTR/PPR: the Origin-Realm used on the Cx dialogue. */
    public String destinationRealm() {
        return originRealm;
    }
}
