package et.elisa.ims.rx;

/** Rx-Request-Type values used by AAR (3GPP TS 29.214 §5.3.31). */
public enum RxRequestType {
    INITIAL(0),
    UPDATE(1);

    private final int wireValue;

    RxRequestType(int wireValue) {
        this.wireValue = wireValue;
    }

    public int wireValue() {
        return wireValue;
    }
}
