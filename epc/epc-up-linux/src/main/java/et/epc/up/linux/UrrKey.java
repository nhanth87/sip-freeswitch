package et.epc.up.linux;

/**
 * Identity of one URR counter: the owning PFCP session SEID plus the URR-ID
 * (TS 29.244 §7.5.2.4 Create URR). A URR-ID is only unique inside its session (every session may use
 * URR 1), so the SEID is part of the key.
 */
public record UrrKey(long seid, int urrId) {

    /**
     * Stable text form used by the baseline datastore ({@code <seid>:<urrId>}, both unsigned
     * decimal). The store keeps one row per direction under {@code <id>:ul} / {@code <id>:dl}.
     */
    public String id() {
        return Long.toUnsignedString(seid) + ":" + Integer.toUnsignedString(urrId);
    }

    @Override
    public String toString() {
        return id();
    }
}
