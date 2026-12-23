package et.epc.pcrf;

import java.util.Objects;

/**
 * Durable Gx IP-CAN session binding and peer route (TS 29.212 §5.6.2).
 *
 * <p>{@code chargingId} is the 3GPP-Charging-Id (AVP 2) of the PDN connection;
 * {@code anChargingIdentifier} is the encoded Access-Network-Charging-Identifier-Gx
 * (AVP 1022, TS 29.212 §5.3.22) that the Rx AAA forwards to the AF (TS 29.214 §4.4.1,
 * §5.3.3). They are different AVPs and are never substituted for each other.</p>
 */
public record IpCanSession(
        String sessionId,
        String imsi,
        String apn,
        String ueIpv4,
        String ueIpv6Prefix,
        long chargingId,
        String decisionJson,
        String originHost,
        String originRealm,
        Long ipCanType,
        Long ratType,
        String anChargingIdentifier) {

    public IpCanSession(String sessionId, String imsi, String apn, String ueIpv4, long chargingId,
                        String decisionJson, String originHost, String originRealm,
                        Long ipCanType, Long ratType) {
        this(sessionId, imsi, apn, ueIpv4, null, chargingId, decisionJson,
                originHost, originRealm, ipCanType, ratType, null);
    }

    public IpCanSession(String sessionId, String imsi, String apn, String ueIpv4,
                        String ueIpv6Prefix, long chargingId, String decisionJson,
                        String originHost, String originRealm, Long ipCanType, Long ratType) {
        this(sessionId, imsi, apn, ueIpv4, ueIpv6Prefix, chargingId, decisionJson,
                originHost, originRealm, ipCanType, ratType, null);
    }

    public IpCanSession {
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        Objects.requireNonNull(decisionJson);
    }
}
