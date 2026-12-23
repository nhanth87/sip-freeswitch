package et.epc.pcrf;

import java.util.Objects;

/** Durable ownership of the single outstanding Gx RAR on an IP-CAN session. */
public record GxRarOperation(
        String ipCanSessionId,
        String afSessionId,
        String operationId,
        Purpose purpose) {

    public enum Purpose { INSTALL, REMOVE }

    public GxRarOperation {
        Objects.requireNonNull(ipCanSessionId);
        Objects.requireNonNull(afSessionId);
        Objects.requireNonNull(operationId);
        Objects.requireNonNull(purpose);
    }
}
