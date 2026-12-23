package et.epc.up.linux;

/**
 * {@code COUNTERS} reply of the epc-upd control protocol: datapath packet counters. All values
 * are unsigned decimal counters since the daemon started.
 */
public record UpdCounters(long rxGtpu, long txGtpu, long rxSgi, long txSgi,
                          long dropUnknownTeid, long dropSpoof, long dropGate, long dropMbr,
                          long dropBuffer, long dropMalformed) {
}
