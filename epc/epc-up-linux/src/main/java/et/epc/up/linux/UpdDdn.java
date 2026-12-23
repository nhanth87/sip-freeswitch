package et.epc.up.linux;

/**
 * Downlink Data Notification pushed by the daemon on a {@code WATCH} connection: the first
 * downlink packet of a session was buffered for the given PDR (TS 29.244 §7.5.8).
 */
public record UpdDdn(long seid, int pdrId) {
}
