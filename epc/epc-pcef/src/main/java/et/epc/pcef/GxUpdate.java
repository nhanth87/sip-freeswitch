package et.epc.pcef;

import et.epc.api.Imsi;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * One PCEF-initiated Gx IP-CAN Session Modification (CCR-U) at the PGW-C: the IP-CAN session it
 * belongs to, the CC-Request-Number (§5.6.2) and the event data the PCRF subscribed to.
 *
 * <p>The byte fields are the access-network IEs received in the Delete Bearer Command, unchanged:
 * User Location Information (TS 29.274 §8.21), UE Time Zone (§8.44) and the RAN/NAS Cause
 * (§8.103). The Gx side re-uses the TS 29.274 encoding: the RAN-NAS-Release-Cause AVP is defined
 * "as per the RAN/NAS Cause in clause 8.103 of TS 29.274, starting with Octet 5"
 * (TS 29.212 §5.3.106).</p>
 */
public record GxUpdate(
        Imsi imsi,
        String apn,
        String ueIpv4,
        long chargingId,
        long requestNumber,
        List<Long> reportedEventTriggers,
        byte[] userLocationInfo,
        byte[] ueTimeZone,
        List<byte[]> ranNasReleaseCauses,
        List<String> affectedRuleNames) {

    public GxUpdate {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        reportedEventTriggers = reportedEventTriggers == null ? List.of()
                : List.copyOf(reportedEventTriggers);
        userLocationInfo = copy(userLocationInfo);
        ueTimeZone = copy(ueTimeZone);
        ranNasReleaseCauses = ranNasReleaseCauses == null ? List.of()
                : ranNasReleaseCauses.stream().map(GxUpdate::copy).toList();
        affectedRuleNames = affectedRuleNames == null ? List.of() : List.copyOf(affectedRuleNames);
    }

    @Override
    public byte[] userLocationInfo() {
        return copy(userLocationInfo);
    }

    @Override
    public byte[] ueTimeZone() {
        return copy(ueTimeZone);
    }

    @Override
    public List<byte[]> ranNasReleaseCauses() {
        return ranNasReleaseCauses.stream().map(GxUpdate::copy).toList();
    }

    private static byte[] copy(byte[] value) {
        return value == null ? null : Arrays.copyOf(value, value.length);
    }
}
