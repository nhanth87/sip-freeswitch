package et.epc.pcef;

/**
 * Bearer-plane seam for a Gx policy answer: the PCEF core ({@code epc-pcef}) knows the Gx session
 * and its PCC rules, the PGW-C ({@code epc-pgwc}) knows its S5/Sxb bearers. A CCA-U or RAR is
 * applied to the rules here and announced there, so a removed PCC rule can terminate its bearer
 * (TS 29.212 §4.5.8) and a Session-Release-Cause can end the IP-CAN session (§4.5.9).
 *
 * <p>Called on the thread that handled the Diameter event: an implementation must not block
 * (JSR 240) - it only sends outbound commands and records state.</p>
 */
@FunctionalInterface
public interface GxPolicyListener {

    /**
     * @param session the Gx session the decision belongs to (already updated with the rules)
     * @param policy  the answer/RAR contents, including a possibly failed Result-Code
     */
    void onGxPolicy(GxSession session, GxPolicy policy);
}
