package et.epc.up.linux;

/**
 * One {@code URR} line of the {@code STATS} reply: cumulative inner IP bytes and packets per
 * direction for a URR of a session (TS 29.244 §8.2.44 Volume Measurement).
 */
public record UpdStatsEntry(long seid, int urrId, long uplinkBytes, long downlinkBytes,
                            long uplinkPackets, long downlinkPackets) {

    public UrrKey key() {
        return new UrrKey(seid, urrId);
    }
}
