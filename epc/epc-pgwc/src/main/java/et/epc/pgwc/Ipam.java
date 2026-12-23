package et.epc.pgwc;

import et.epc.api.Imsi;
import et.epc.api.PdnType;
import et.epc.api.UeAddresses;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * IPv4/IPv6 pool, one address per PDN connection: the slot is keyed by the IMSI
 * and the EBI of the connection's default bearer (TS 29.274 §7.2.1), so a UE
 * with an {@code internet} and an {@code ims} connection gets two addresses.
 * Allocation is durable-checkpointed by the caller, not on GTP-U.
 */
public final class Ipam {

    private final AtomicInteger nextHost = new AtomicInteger(2);
    private final ConcurrentHashMap<String, UeAddresses> byConnection = new ConcurrentHashMap<>();
    private final byte[] prefix = {(byte) 10, 64, 0, 0};

    public UeAddresses allocate(Imsi imsi, int ebi, PdnType type) {
        Objects.requireNonNull(imsi);
        return byConnection.computeIfAbsent(key(imsi, ebi), k -> {
            try {
                int host = nextHost.getAndIncrement();
                Inet4Address v4 = null;
                Inet6Address v6 = null;
                if (type == PdnType.IPV4 || type == PdnType.IPV4V6) {
                    v4 = (Inet4Address) Inet4Address.getByAddress(new byte[] {
                            prefix[0], prefix[1], (byte) ((host >> 8) & 0xff), (byte) (host & 0xff)});
                }
                if (type == PdnType.IPV6 || type == PdnType.IPV4V6) {
                    byte[] a = new byte[16];
                    a[0] = 0x20;
                    a[1] = 0x01;
                    a[2] = 0x0d;
                    a[3] = (byte) 0xb8;
                    a[15] = (byte) (host & 0xff);
                    v6 = (Inet6Address) Inet6Address.getByAddress(a);
                }
                return new UeAddresses(v4, v6);
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** Free the address of one PDN connection (the other connections of the UE keep theirs). */
    public void release(Imsi imsi, int ebi) {
        byConnection.remove(key(imsi, ebi));
    }

    public int size() {
        return byConnection.size();
    }

    private static String key(Imsi imsi, int ebi) {
        return imsi.digits() + "/" + ebi;
    }
}
