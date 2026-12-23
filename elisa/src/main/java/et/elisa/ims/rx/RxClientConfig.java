package et.elisa.ims.rx;

import java.time.Duration;
import java.util.Objects;

/** Immutable Rx client settings. Enabling and supplying this record are deliberately wiring concerns. */
public record RxClientConfig(
        boolean enabled,
        String originHost,
        String pcrfDestinationHost,
        String pcrfDestinationRealm,
        Duration requestTimeout,
        RxNoAnswerPolicy noAnswerPolicy,
        int maxPending) {

    public RxClientConfig {
        originHost = Objects.requireNonNull(originHost, "originHost").trim();
        if (originHost.isEmpty()) {
            throw new IllegalArgumentException("originHost must not be blank");
        }
        pcrfDestinationHost = pcrfDestinationHost == null || pcrfDestinationHost.isBlank()
                ? null : pcrfDestinationHost.trim();
        pcrfDestinationRealm = Objects.requireNonNull(pcrfDestinationRealm, "pcrfDestinationRealm").trim();
        if (pcrfDestinationRealm.isEmpty()) {
            throw new IllegalArgumentException("pcrfDestinationRealm must not be blank");
        }
        requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        if (requestTimeout.isZero() || requestTimeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        noAnswerPolicy = Objects.requireNonNull(noAnswerPolicy, "noAnswerPolicy");
        if (maxPending <= 0) {
            throw new IllegalArgumentException("maxPending must be positive");
        }
    }
}
