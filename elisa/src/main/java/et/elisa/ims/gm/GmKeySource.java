package et.elisa.ims.gm;

/**
 * Where the P-CSCF gets CKIM/IKIM for an authenticated registration (TS 33.203 §6.2
 * TS_33.203.md:1479-1481 "The encryption key expansion on the network side is done in the
 * P-CSCF", §7.2 TS_33.203.md:1827-1830 "Upon receipt of SM4, the P-CSCF adds the keys
 * IKIM and CKIM received from the S-CSCF").
 *
 * <p>{@link #UNAVAILABLE_FROM_RA} is the production value of this tree: the installed
 * {@code ra-sip-servlet} delivers no CK/IK to {@code SipRegisterEvent} (no accessor) and
 * the S-CSCF does not hand the MAA keys to the P-CSCF, so no SA can be established and
 * {@code sf.ims.gm.security=required} refuses the registration visibly. It is an exact
 * statement of the missing input, not a stand-in for a working key delivery.
 */
@FunctionalInterface
public interface GmKeySource {

    /** CKIM/IKIM of this REGISTER, or {@code null} when they were not delivered. */
    GmKeyMaterial forCallId(String callId);

    GmKeySource UNAVAILABLE_FROM_RA = callId -> null;
}
