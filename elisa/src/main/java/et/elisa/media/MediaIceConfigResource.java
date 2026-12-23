package et.elisa.media;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Client-facing ICE/TURN config (UA must use these for media).
 *
 * <p>S17: the TURN credential is short-lived and per client
 * ({@link TurnCredentials}, the coturn {@code use-auth-secret} scheme) instead of
 * the shared long-lived password. When no shared secret is configured the answer
 * carries no credential at all and says why, rather than a public default.</p>
 */
@Path("/media")
public class MediaIceConfigResource {

    @Inject
    MediaIceTurnPolicy policy;

    @GET
    @Path("/ice-config")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> iceConfig(@HeaderParam("X-Real-IP") String realIp,
                                         @HeaderParam("X-Forwarded-For") String forwardedFor) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("iceRequired", policy.iceRequired() || policy.rtpRedirect());
        m.put("requireTurn", policy.requireTurn());
        m.put("rtpRedirect", policy.rtpRedirect());
        String secret = policy.turnSharedSecret();
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("urls", policy.turnUri());
        if (secret.isBlank()) {
            turn.put("username", policy.turnUsername());
            m.put("turnError", "TURN credential is not configured on this node; relay is unavailable");
        } else {
            TurnCredentials.Issued issued = TurnCredentials.issue(secret,
                    clientId(realIp, forwardedFor), policy.turnTtl(),
                    Instant.now().getEpochSecond());
            turn.put("username", issued.username());
            turn.put("credential", issued.credential());
            turn.put("expiresAt", issued.expiresAtEpochSeconds());
        }
        m.put("iceServers", List.of(
                Map.of("urls", policy.stunUri() == null ? "" : policy.stunUri()),
                turn
        ));
        m.put("policy", policy.rtpRedirect()
                ? "rtp_redirect: media must use TURN relay so RTP can cross the firewall (Elisa does not relay RTP)"
                : "Media must traverse ICE; TURN relay required in SDP when requireTurn=true");
        return m;
    }

    /** Best-effort client id: the ingress-set address, else the first forwarded hop. */
    static String clientId(String realIp, String forwardedFor) {
        if (realIp != null && !realIp.isBlank()) {
            return realIp;
        }
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0];
        }
        return "client";
    }
}
