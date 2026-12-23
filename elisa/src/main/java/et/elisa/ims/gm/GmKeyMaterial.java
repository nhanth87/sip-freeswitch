package et.elisa.ims.gm;

/**
 * CKIM/IKIM of one authentication, as delivered to the P-CSCF. The arrays are owned by
 * the caller (the AKA material is not this object's to wipe) and are never printed:
 * {@link #toString()} is redacted, and no exception carries the bytes.
 */
public record GmKeyMaterial(byte[] ckIm, byte[] ikIm) {

    @Override
    public String toString() {
        return "GmKeyMaterial[redacted]";
    }
}
