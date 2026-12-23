package et.elisa.ims.rx;

/** Direction in which the P-CSCF received an SDP description (TS 29.214 §5.3.7). */
public enum RxSdpSource {
    /** Received from the UE and sent towards the network. */
    UPLINK,
    /** Received from the network and sent towards the UE. */
    DOWNLINK
}
