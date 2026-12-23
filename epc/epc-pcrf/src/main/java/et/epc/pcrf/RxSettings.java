package et.epc.pcrf;

/**
 * Operator settings for the QoS mapping whose normative home is TS 29.213.
 * The service information comes from §6.2. Audio QCI defaults to 1; a video
 * QCI override is optional because §6.3 Table 6.3.1 derives 2 (conversational)
 * or 4 (streaming). Null RTCP defaults mean the RTCP rate is refused as 5061
 * when the requested bandwidth is also absent.
 */
public record RxSettings(
        int audioQci,
        int audioArpPriority,
        boolean audioPreemptionCapable,
        boolean audioPreemptionVulnerable,
        Long rtcpDefaultUlBps,
        Long rtcpDefaultDlBps,
        Integer videoQci) {

    public RxSettings(int audioQci, int audioArpPriority,
                      boolean audioPreemptionCapable, boolean audioPreemptionVulnerable,
                      Long rtcpDefaultUlBps, Long rtcpDefaultDlBps) {
        this(audioQci, audioArpPriority, audioPreemptionCapable, audioPreemptionVulnerable,
                rtcpDefaultUlBps, rtcpDefaultDlBps, null);
    }

    public RxSettings {
        if (audioQci < 1 || audioQci > 255) {
            throw new IllegalArgumentException("audio QCI out of range");
        }
        if (audioArpPriority < 1 || audioArpPriority > 15) {
            throw new IllegalArgumentException("audio ARP priority out of range");
        }
        if (videoQci != null && (videoQci < 1 || videoQci > 255)) {
            throw new IllegalArgumentException("video QCI out of range");
        }
        if (rtcpDefaultUlBps != null && rtcpDefaultUlBps <= 0
                || rtcpDefaultDlBps != null && rtcpDefaultDlBps <= 0) {
            throw new IllegalArgumentException("RTCP defaults must be positive when configured");
        }
    }

    public static RxSettings taskDefaults() {
        return new RxSettings(1, 1, true, false, null, null);
    }

    public static RxSettings fromSystem() {
        return new RxSettings(
                Integer.getInteger("epc.pcrf.rx.ts29213.audio-qci", 1),
                Integer.getInteger("epc.pcrf.rx.ts29213.audio-arp-priority", 1),
                Boolean.parseBoolean(System.getProperty(
                        "epc.pcrf.rx.ts29213.audio-preemption-capable", "true")),
                Boolean.parseBoolean(System.getProperty(
                        "epc.pcrf.rx.ts29213.audio-preemption-vulnerable", "false")),
                Long.getLong("epc.pcrf.rx.ts29213.rtcp-default-ul-bps"),
                Long.getLong("epc.pcrf.rx.ts29213.rtcp-default-dl-bps"),
                optionalInteger("epc.pcrf.rx.ts29213.video-qci"));
    }

    private static Integer optionalInteger(String name) {
        String value = System.getProperty(name);
        return value == null || value.isBlank() ? null : Integer.valueOf(value.trim());
    }
}
