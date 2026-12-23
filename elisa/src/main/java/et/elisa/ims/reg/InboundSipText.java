package et.elisa.ims.reg;

/**
 * Text of an inbound SIP request of one call, as the SIP RA kept it.
 *
 * <p>A proxy forwards the request it received (RFC 3261 §16.6 item 1: the copy keeps all
 * header fields and the body), so the CSCFs need the received request itself, not a request
 * rebuilt from the parsed event fields. The RA events carry the parsed fields only; the text
 * is the RA's stored request for the call ({@code DialogRegistry.Dialog.lastRequest()} /
 * {@code requestToAnswer(method)}), wired in the bootstrap. Implementations return
 * {@code null} when the RA no longer holds the request, and callers must then answer with a
 * visible error instead of inventing a request.</p>
 */
@FunctionalInterface
public interface InboundSipText {

    /**
     * @param callId Call-ID of the request (RFC 3261 §20.8)
     * @param method request method, e.g. {@code INVITE} (RFC 3261 §7.1)
     * @return the text of that request, or {@code null} when it is not available
     */
    String of(String callId, String method);
}
