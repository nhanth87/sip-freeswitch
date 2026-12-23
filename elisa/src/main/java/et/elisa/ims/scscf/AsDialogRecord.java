package et.elisa.ims.scscf;

/**
 * Original dialog identifier record kept by the S-CSCF while a request is at an AS
 * (TS 24.229 §5.4.3.4: the token identifies the original dialog when the AS, acting as a
 * B2BUA, returns the request with a new dialog).
 *
 * @param token         128-bit unguessable token put in the user part of the S-CSCF URI
 * @param firstLegCallId Call-ID of the first leg (the request sent to the AS)
 * @param savedRequestUri Request-URI saved before the request left the S-CSCF
 * @param servedUser     served user identity saved at the first visit
 * @param callerIdentity caller identity, kept for the returning leg
 * @param icid           ICID of the P-Charging-Vector of the first leg
 * @param scscfRouteUri  the S-CSCF URI carrying the token (the ODi itself)
 * @param createdAtEpochMs creation time, basis of the record lifetime
 * @param terminating    true when this ODi marks the return from the terminating iFC AS
 *                       (so the S-CSCF routes to the contact and does not re-evaluate iFC)
 */
public record AsDialogRecord(
        String token,
        String firstLegCallId,
        String savedRequestUri,
        String servedUser,
        String callerIdentity,
        String icid,
        String scscfRouteUri,
        long createdAtEpochMs,
        boolean terminating) {

    /** Compatibility constructor: an originating-AS ODi (terminating = false). */
    public AsDialogRecord(String token, String firstLegCallId, String savedRequestUri,
                          String servedUser, String callerIdentity, String icid,
                          String scscfRouteUri, long createdAtEpochMs) {
        this(token, firstLegCallId, savedRequestUri, servedUser, callerIdentity, icid,
                scscfRouteUri, createdAtEpochMs, false);
    }
}
