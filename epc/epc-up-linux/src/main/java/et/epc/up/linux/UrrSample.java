package et.epc.up.linux;

/**
 * One cumulative counter sample of a URR, per direction (TS 29.244 §8.2.44 Volume Measurement):
 * inner IP bytes counted by the user-plane daemon since it started counting that URR.
 */
public record UrrSample(long uplinkBytes, long downlinkBytes) {

    public UrrSample {
        if (uplinkBytes < 0 || downlinkBytes < 0) {
            throw new IllegalArgumentException("byte counts must be non-negative");
        }
    }

    public long totalBytes() {
        return uplinkBytes + downlinkBytes;
    }
}
