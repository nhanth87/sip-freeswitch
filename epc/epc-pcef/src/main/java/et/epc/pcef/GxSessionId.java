package et.epc.pcef;

import java.util.OptionalLong;

/**
 * The Gx Session-Id of one IP-CAN session (RFC 6733 §8.8: Origin-Host, ';', a high part, ';' and a
 * low part). The PGW-C derives it from the 3GPP-Charging-Id of the PDN connection
 * (TS 29.212 §5.6.2), so the node that handles a later Gx procedure for the same IP-CAN session
 * can address it without keeping the Diameter session on the heap.
 */
public final class GxSessionId {

    static final String MARKER = ";gx;";

    private GxSessionId() {}

    public static String of(String originHost, long chargingId) {
        if (originHost == null || originHost.isBlank()) {
            throw new IllegalArgumentException("origin host is required");
        }
        return originHost.trim() + MARKER + Long.toHexString(chargingId);
    }

    /** The charging id encoded in a Session-Id, or empty when it is not one of our Gx ids. */
    public static OptionalLong chargingId(String sessionId) {
        if (sessionId == null) {
            return OptionalLong.empty();
        }
        int at = sessionId.lastIndexOf(MARKER);
        if (at < 0) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseUnsignedLong(sessionId.substring(at + MARKER.length()).trim(), 16));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }
}
