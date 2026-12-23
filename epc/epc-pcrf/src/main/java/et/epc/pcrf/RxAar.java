package et.epc.pcrf;

import java.util.List;

/** Typed AA-Request service information used by W12 (TS 29.214 §5.6.1). */
public record RxAar(
        String sessionId,
        String ueIpv4,
        String ueIpv6Prefix,
        String originHost,
        String originRealm,
        List<Long> specificActions,
        List<Component> components,
        Long requestType) {

    public RxAar(String sessionId, String ueIpv4, String originHost, String originRealm,
                 List<Long> specificActions, List<Component> components) {
        this(sessionId, ueIpv4, null, originHost, originRealm, specificActions, components, null);
    }

    public RxAar(String sessionId, String ueIpv4, String originHost, String originRealm,
                 List<Long> specificActions, List<Component> components, Long requestType) {
        this(sessionId, ueIpv4, null, originHost, originRealm, specificActions, components, requestType);
    }

    public RxAar {
        specificActions = specificActions == null ? List.of() : List.copyOf(specificActions);
        components = components == null ? List.of() : List.copyOf(components);
    }

    public record Component(
            long number,
            long mediaType,
            long flowStatus,
            Long maxRequestedUl,
            Long maxRequestedDl,
            Long rrBandwidth,
            Long rsBandwidth,
            List<SubComponent> subComponents,
            Long contentVersion) {
        public Component(long number, long mediaType, long flowStatus,
                         Long maxRequestedUl, Long maxRequestedDl, Long rrBandwidth,
                         Long rsBandwidth, List<SubComponent> subComponents) {
            this(number, mediaType, flowStatus, maxRequestedUl, maxRequestedDl,
                    rrBandwidth, rsBandwidth, subComponents, null);
        }

        public Component {
            subComponents = subComponents == null ? List.of() : List.copyOf(subComponents);
        }
    }

    public record SubComponent(
            long flowNumber,
            long flowUsage,
            Long flowStatus,
            Long maxRequestedUl,
            Long maxRequestedDl,
            List<String> flowDescriptions) {
        public SubComponent {
            flowDescriptions = flowDescriptions == null ? List.of() : List.copyOf(flowDescriptions);
        }
    }
}
