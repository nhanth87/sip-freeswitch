package et.epc.api.cluster;

import et.epc.api.Fteid;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * TEID scoped by receiver IP. High 8 bits = node index so N SGW-C/PGW-C slices
 * do not collide; the low 24 bits come from {@link SecureRandom}, never from a
 * counter: the PGW S5/S8 TEIDs must be assigned in a non-predictable manner
 * (TS 29.281 §5.1, TS 33.250). A generated value that is zero or already
 * issued/quarantined is drawn again. Released TEIDs enter quarantine before
 * reuse.
 */
public final class TeidAllocator {

    private final int nodeShifted;
    private final Random random;
    /** Every TEID handed out and not released: collision check. */
    private final Set<Integer> issued = new HashSet<>();
    private final ConcurrentLinkedQueue<Integer> quarantine = new ConcurrentLinkedQueue<>();
    private final int quarantineDepth;

    public TeidAllocator(int nodeIndex) {
        this(nodeIndex, 64);
    }

    public TeidAllocator(int nodeIndex, int quarantineDepth) {
        this(nodeIndex, quarantineDepth, new SecureRandom());
    }

    /** @param random source of the low 24 bits; a plain {@link Random} is for tests only */
    TeidAllocator(int nodeIndex, int quarantineDepth, Random random) {
        if (nodeIndex < 0 || nodeIndex > 255) {
            throw new IllegalArgumentException("nodeIndex 0–255");
        }
        if (quarantineDepth < 0) {
            throw new IllegalArgumentException("quarantineDepth must be >= 0");
        }
        this.nodeShifted = nodeIndex << 24;
        this.random = Objects.requireNonNull(random);
        this.quarantineDepth = quarantineDepth;
    }

    public synchronized Fteid allocate(InetAddress receiver, int interfaceType) {
        Objects.requireNonNull(receiver);
        for (;;) {
            int local = random.nextInt() & 0x00ff_ffff;
            if (local == 0) {
                continue;
            }
            int teid = nodeShifted | local;
            if (issued.contains(teid) || quarantine.contains(teid)) {
                continue;
            }
            issued.add(teid);
            return new Fteid(teid, receiver, interfaceType);
        }
    }

    public synchronized void release(int teid) {
        issued.remove(teid);
        quarantine.add(teid);
        while (quarantine.size() > quarantineDepth) {
            quarantine.poll();
        }
    }

    public boolean quarantined(int teid) {
        return quarantine.contains(teid);
    }
}
