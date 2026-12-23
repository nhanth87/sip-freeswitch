package et.elisa.media;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Locale;

/**
 * Media path policy for firewall traversal ({@code rtp_redirect}).
 *
 * <p>Elisa is SIP-only — it does not relay RTP. {@code rtp_redirect} means
 * media must use a path that can cross the firewall: ICE + TURN {@code typ relay}
 * (and FreeSWITCH must not {@code bypass_media}). Peer-to-peer host/srflx-only
 * paths are rejected when redirect is on.
 */
@ApplicationScoped
public class MediaIceTurnPolicy {

    @ConfigProperty(name = "sf.media.ice-required", defaultValue = "true")
    boolean iceRequired;

    /**
     * Explicit TURN requirement. When {@link #rtpRedirect} is true, TURN is
     * forced even if this flag is false.
     */
    @ConfigProperty(name = "sf.media.require-turn", defaultValue = "true")
    boolean requireTurn;

    /**
     * Media must traverse firewall via TURN relay (rtp_redirect). Default on.
     */
    @ConfigProperty(name = "sf.media.rtp-redirect", defaultValue = "true")
    boolean rtpRedirect;

    @ConfigProperty(name = "sf.media.turn.uri", defaultValue = "turn:127.0.0.1:3478")
    String turnUri;

    @ConfigProperty(name = "sf.media.turn.username", defaultValue = "elisa")
    String turnUsername;

    /**
     * W15: no credential default in the tree. Unset/empty = UAs get no TURN relay
     * (StartupSecrets WARNs; a known-public value is refused there).
     */
    @ConfigProperty(name = "sf.media.turn.credential", defaultValue = "")
    String turnCredential;

    @ConfigProperty(name = "sf.media.stun.uri", defaultValue = "stun:stun.l.google.com:3478")
    String stunUri;

    /**
     * S17: shared secret for short-lived TURN credentials. When blank the static
     * credential is the secret, so the endpoint still never hands out a value that
     * outlives a request.
     */
    @ConfigProperty(name = "sf.media.turn.auth-secret", defaultValue = "")
    String turnAuthSecret;

    @ConfigProperty(name = "sf.media.turn.ttl-seconds", defaultValue = "300")
    long turnTtlSeconds;

    /** Shared secret for {@link TurnCredentials}; blank when neither value is set. */
    public String turnSharedSecret() {
        String dedicated = et.elisa.bootstrap.StartupSecrets.clean(turnAuthSecret);
        return dedicated.isEmpty() ? turnCredential() : dedicated;
    }

    public long turnTtl() {
        return turnTtlSeconds <= 0 ? 300L : turnTtlSeconds;
    }

    public boolean iceRequired() {
        return iceRequired;
    }

    public boolean requireTurn() {
        return requireTurn || rtpRedirect;
    }

    public boolean rtpRedirect() {
        return rtpRedirect;
    }

    public String turnUri() {
        return turnUri;
    }

    public String turnUsername() {
        return turnUsername;
    }

    public String turnCredential() {
        return et.elisa.bootstrap.StartupSecrets.clean(turnCredential);
    }

    public String stunUri() {
        return stunUri;
    }

    /**
     * @return null if OK, else SIP reason phrase for 488
     */
    public String rejectReason(String sdpBody) {
        boolean needIce = iceRequired || rtpRedirect;
        boolean needRelay = requireTurn();
        if (!needIce && !needRelay) {
            return null;
        }
        String sdp = sdpBody == null ? "" : sdpBody.toLowerCase(Locale.ROOT);
        boolean hasIce = sdp.contains("a=ice-ufrag") || sdp.contains("a=candidate:");
        if (needIce && !hasIce) {
            return "ICE required";
        }
        boolean hasRelay = sdp.contains("typ relay");
        if (needRelay && !hasRelay) {
            return rtpRedirect ? "RTP redirect (TURN relay) required" : "TURN relay candidate required";
        }
        return null;
    }
}
