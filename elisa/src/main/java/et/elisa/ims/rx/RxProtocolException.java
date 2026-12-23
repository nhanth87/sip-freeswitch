package et.elisa.ims.rx;

/** Checked Rx/SDP validation failure; no unsupported input is silently remapped. */
public class RxProtocolException extends Exception {

    private final long diameterResultCode;

    public RxProtocolException(String message) {
        this(message, 5004L); // RFC 6733 DIAMETER_INVALID_AVP_VALUE
    }

    public RxProtocolException(String message, long diameterResultCode) {
        super(message);
        this.diameterResultCode = diameterResultCode;
    }

    public RxProtocolException(String message, Throwable cause) {
        super(message, cause);
        this.diameterResultCode = 5004L;
    }

    /** Suitable error answer when the failure concerns an incoming Diameter AVP. */
    public long diameterResultCode() {
        return diameterResultCode;
    }

    static RxProtocolException missing(String what) {
        return new RxProtocolException("Missing " + what, 5005L); // RFC 6733 DIAMETER_MISSING_AVP
    }
}
