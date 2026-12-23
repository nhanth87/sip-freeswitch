package et.epc.pcrf;

import java.util.Objects;

/** One unidirectional Gx Flow-Information filter (TS 29.212 §5.3.53/§5.3.65). */
public record RxFlow(String description, int direction) {

    public RxFlow {
        Objects.requireNonNull(description);
        if (direction != 1 && direction != 2) {
            throw new IllegalArgumentException("dynamic Rx filters are explicitly UL or DL");
        }
    }
}
