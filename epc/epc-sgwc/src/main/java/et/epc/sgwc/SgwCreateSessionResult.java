package et.epc.sgwc;

import et.epc.api.Fteid;
import et.epc.api.UeAddresses;
import et.epc.pgwc.CreateSessionResult;
import java.util.Objects;

public record SgwCreateSessionResult(
        UeAddresses ue,
        Fteid sgwS11c,
        Fteid sgwS1u,
        Fteid sgwS5u,
        CreateSessionResult pgw,
        byte[] modifiedBearerQos
) {
    public SgwCreateSessionResult {
        Objects.requireNonNull(ue);
        Objects.requireNonNull(sgwS11c);
        Objects.requireNonNull(sgwS1u);
        Objects.requireNonNull(sgwS5u);
        Objects.requireNonNull(pgw);
    }

    /**
     * Compat ctor — no PGW-modified Bearer QoS to relay (TS 29.274 Table 7.2.2-2:
     * Bearer Level QoS is only sent when the PGW modified the received QoS).
     */
    public SgwCreateSessionResult(UeAddresses ue, Fteid sgwS11c, Fteid sgwS1u, Fteid sgwS5u,
                                  CreateSessionResult pgw) {
        this(ue, sgwS11c, sgwS1u, sgwS5u, pgw, null);
    }
}
