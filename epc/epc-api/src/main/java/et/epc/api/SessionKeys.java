package et.epc.api;

import java.util.Objects;

/**
 * Identity of one PDN connection's session context: the IMSI and the EBI of its
 * default bearer (TS 29.274 §7.2.1: the SGW's collision tuple is [IMSI, EPS
 * Bearer ID]). The APN is data of the PDN connection, not part of its identity:
 * a UE may hold two PDN connections to the same APN (TS 23.401 §5.10.2).
 */
public record SessionKeys(Imsi imsi, BearerId defaultBearer) {
    public SessionKeys {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(defaultBearer);
    }

    public String id() {
        return imsi.digits() + "/" + defaultBearer.ebi();
    }
}
