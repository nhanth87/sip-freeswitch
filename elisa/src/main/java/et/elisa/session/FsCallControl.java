package et.elisa.session;

import et.elisa.cmp.SipCallIds;
import et.elisa.ims.scscf.AsDialogRecord;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.persist.SfDialplanRule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Call control decided by the core for a parked FreeSWITCH channel (TS 24.229 §5.7.5.1,
 * §5.7.5.2.1): FreeSWITCH does nothing on its own, the S-CSCF's record of the SIP
 * Call-ID decides.
 *
 * <p>Every value put into an ESL command comes from a SIP message of a user, so it is
 * validated against a strict allowlist before it is concatenated: a space, comma,
 * quote, brace, {@code $}, control character or newline in a URI ends the call.</p>
 */
@ApplicationScoped
public class FsCallControl {

    private static final Logger LOG = LogManager.getLogger(FsCallControl.class);

    /** Lab MRF service number (same as {@code ScscfInviteSbb.isMrfDestination}). */
    public static final String MRF_NUMBER = "1000";
    /** Tone the MRF played from the static dialplan before the core controlled FS. */
    public static final String MRF_TONE = "tone_stream://%(1000,0,350,440);loops=-1";

    private static final String REQUEST_PREFIX = "w8.";

    /** FreeSWITCH channel UUID: 8-4-4-4-12 hex. */
    private static final Pattern UUID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /**
     * Allowlist for a URI or bridge target: RFC 3261 §25.1 unreserved/sub-delims minus the
     * characters that would break out of an ESL command argument (space, comma, quotes,
     * braces, {@code $}, controls, newline).
     */
    private static final Pattern SAFE_URI =
            Pattern.compile("[A-Za-z0-9_.:;@=+\\-\\[\\]/~!*?&]+");

    /**
     * FreeSWITCH mod_sofia outbound-header channel variable: setting it on the originated
     * (B-leg) channel adds the named SIP header to the INVITE the bridge originates. The
     * {@code sip_h_}<header-name> prefix is the mechanism this tree already evidences
     * (received {@code sip_h_P-Charging-Vector} / {@code sip_h_X-Elisa-Sip-Call-Id} in
     * {@code CdrIngestService} and {@code docs/agents/user-profile.md}).
     */
    private static final String P_ASSERTED_IDENTITY_VAR = "sip_h_P-Asserted-Identity";

    @Inject AsDialogRegistry asDialogs;

    private Supplier<List<SfDialplanRule>> rulesSupplier = () -> SfDialplanRule.listAll();

    private volatile List<SfDialplanRule> cachedRules = List.of();
    private volatile long rulesExpireAtNanos;
    private final Map<String, Pattern> patterns = new ConcurrentHashMap<>();

    public FsCallControl() {
    }

    /** Unit-test constructor (no CDI). */
    public FsCallControl(AsDialogRegistry asDialogs, Supplier<List<SfDialplanRule>> rulesSupplier) {
        this.asDialogs = asDialogs;
        if (rulesSupplier != null) {
            this.rulesSupplier = rulesSupplier;
        }
    }

    /** What to run on the parked channel; {@code error} non-null means the call is ended. */
    public record Plan(String uuid, List<String> commands, String error) {
        public Plan {
            commands = commands == null ? List.of() : List.copyOf(commands);
        }
    }

    /**
     * Decide the ESL commands for one {@code CHANNEL_PARK}.
     *
     * @param uuid        FreeSWITCH channel UUID
     * @param sipCallId   SIP Call-ID of the channel
     * @param destination destination number (dialplan destination_number)
     * @param headers     channel headers (used for logging/selection only)
     */
    @Transactional
    public Plan plan(String uuid, String sipCallId, String destination, Map<String, String> headers) {
        if (!isSafeUuid(uuid)) {
            LOG.error("[FS] CHANNEL_PARK without a valid channel uuid");
            return new Plan(null, List.of(), "invalid channel uuid");
        }
        String callId = SipCallIds.canonical(sipCallId);
        if (isMrfNumber(destination)) {
            // One inline transfer, not two background jobs: uuid_answer and
            // uuid_broadcast are separate bgapi jobs whose order is not guaranteed.
            return new Plan(uuid, List.of(
                    "uuid_transfer " + uuid + " m:^:answer^playback:" + MRF_TONE + " inline"), null);
        }
        AsDialogRecord record = asDialogs == null ? null : asDialogs.byCallId(callId).orElse(null);
        if (record == null) {
            LOG.error("[FS] CHANNEL_PARK for unknown call uuid={} sipCallId={} destination={}",
                    uuid, callId, destination);
            return new Plan(uuid, List.of("uuid_kill " + uuid + " NO_ROUTE_DESTINATION"),
                    "no S-CSCF record for call " + callId);
        }
        String route = looseRoute(record.scscfRouteUri());
        String identity = callerIdentityUri(record.callerIdentity());
        if (!AsDialogRegistry.isToken(record.token())
                || !isSafeUri(record.savedRequestUri())
                || !isSafeUri(route)
                || !isSafeUri(identity)) {
            LOG.error("[FS] CHANNEL_PARK with unusable S-CSCF record uuid={} token={}",
                    uuid, record.token());
            return new Plan(uuid, List.of("uuid_kill " + uuid + " CALL_REJECTED"),
                    "unusable S-CSCF record");
        }
        String rule = ruleTarget(destination, record.savedRequestUri());
        String target = rule != null ? rule : "sofia/external/" + record.savedRequestUri();
        if (!isSafeUri(target)) {
            LOG.error("[FS] CHANNEL_PARK rejected unsafe bridge target uuid={}", uuid);
            return new Plan(uuid, List.of("uuid_kill " + uuid + " CALL_REJECTED"),
                    "unsafe bridge target");
        }
        // One inline transfer: the bridge originates a new INVITE back to the S-CSCF.
        // Route is set with the originate-string brace form {sip_invite_route_uri=<...;lr>}
        // (RFC 3261 §20.34 loose route; TS 24.229 §5.4.3.4 ODi token in the user part).
        // The `set:sip_invite_route_uri=` form — both bare and angle-bracketed — produced
        // no Route header on the wire in the 2026-12-19 stack run. A brace group with TWO
        // variables also failed on the wire (coordinator run 2026-12-19, verdict
        // verdict-20261219-095501): FreeSWITCH logged "Invalid Application
        // sip_h_P-Asserted-Identity=sip" and an originate Parse Error — the comma inside
        // the brace group splits the uuid_transfer application list. So the brace group
        // carries the route alone (no comma), and the P-Asserted-Identity of the first leg
        // (TS 24.229 §5.7.5.2.1 step 5) is set as a `set:` application before the bridge,
        // for the B-leg to inherit (hangup_after_bridge and bridge_early_media already
        // ride the same mechanism). From is not controlled here: §5.7.5.2.1 says nothing
        // about the From of the new request, so the B2BUA keeps its own From (see
        // REPORT.md). The MRF leg is unchanged.
        boolean sofia = isSofiaDialString(target);
        String bridgeTarget = sofia
                ? "{sip_invite_route_uri=<" + route + ">}" + target
                : target;
        String transfer = "uuid_transfer " + uuid
                + " set:hangup_after_bridge=true"
                + ",set:bridge_early_media=true"
                + (sofia ? ",set:" + P_ASSERTED_IDENTITY_VAR + "=" + identity : "")
                + ",bridge:" + bridgeTarget
                + ",hangup inline";
        return new Plan(uuid, List.of(transfer), null);
    }

    /** Remove the ODi record when the call ends ({@code CHANNEL_HANGUP}). */
    public void onHangup(String sipCallId) {
        String callId = SipCallIds.canonical(sipCallId);
        if (asDialogs == null || callId == null || callId.isBlank()) {
            return;
        }
        asDialogs.removeByCallId(callId);
    }

    /**
     * Admin dialplan rules are routing rules now, evaluated here instead of by the
     * FreeSWITCH bridge action. First enabled match by priority wins; its action is the
     * bridge target (a leading {@code bridge:} is dropped).
     */
    private String ruleTarget(String destination, String requestUri) {
        List<SfDialplanRule> rules = rules();
        if (rules.isEmpty()) {
            return null;
        }
        List<SfDialplanRule> ordered = new ArrayList<>(rules);
        ordered.sort(Comparator.comparingInt(r -> r.priority));
        for (SfDialplanRule r : ordered) {
            if (r == null || !r.enabled || r.destination == null || r.destination.isBlank()) {
                continue;
            }
            if (!matches(r.destination, destination) && !matches(r.destination, requestUri)) {
                continue;
            }
            String action = r.action == null ? "" : r.action.trim();
            if (action.regionMatches(true, 0, "bridge:", 0, 7)) {
                action = action.substring(7).trim();
            }
            if (!action.isEmpty()) {
                LOG.debug("[FS] dialplan rule {} matched destination={} action={}",
                        r.name, destination, action);
                return action;
            }
        }
        return null;
    }

    private boolean matches(String regex, String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            Pattern p = patterns.computeIfAbsent(regex, Pattern::compile);
            return p.matcher(value).find();
        } catch (PatternSyntaxException bad) {
            LOG.warn("[FS] invalid dialplan rule pattern {}: {}", regex, bad.getDescription());
            return false;
        }
    }

    private List<SfDialplanRule> rules() {
        long now = System.nanoTime();
        if (rulesExpireAtNanos != 0 && now - rulesExpireAtNanos < 0) {
            return cachedRules;
        }
        try {
            List<SfDialplanRule> loaded = rulesSupplier.get();
            cachedRules = loaded == null ? List.of() : List.copyOf(loaded);
        } catch (RuntimeException ex) {
            LOG.warn("[FS] dialplan rules unavailable: {}", ex.toString());
            cachedRules = List.of();
        }
        rulesExpireAtNanos = now + 2_000_000_000L;
        return cachedRules;
    }

    public static boolean isMrfNumber(String destination) {
        return MRF_NUMBER.equals(destination == null ? null : destination.trim());
    }

    /**
     * The ODi route as a loose route: RFC 3261 §16.6 requires the {@code lr} parameter for
     * the loose-routing mechanism the S-CSCF URI is used with. The token stays in the
     * user part (TS 24.229 §5.4.3.4).
     */
    public static String looseRoute(String uri) {
        if (uri == null || uri.isBlank()) {
            return uri;
        }
        String s = uri.trim();
        for (String param : s.split(";")) {
            if ("lr".equalsIgnoreCase(param.trim())) {
                return s;
            }
        }
        return s + ";lr";
    }

    /**
     * A target is a sofia dial string (a {@code sofia/<profile>/...} endpoint) when it
     * starts with {@code sofia/}. Only a sofia dial string is originated by mod_sofia, so
     * the originate-variable brace group is prefixed to sofia targets only. A non-sofia
     * admin-rule target (e.g. {@code user/...}) is dialled as supplied, without the brace
     * group, because mod_sofia does not originate it and the Route / P-Asserted-Identity
     * variables would not apply to that leg.
     */
    static boolean isSofiaDialString(String target) {
        return target != null && target.startsWith("sofia/");
    }

    /**
     * Reduce a caller identity to its single SIP URI. TS 24.229 §5.7.5.2.1 step 5: the AS
     * copies the P-Asserted-Identity received on the first leg into the outgoing request. A
     * name-addr ({@code "display" <sip:uri>} or {@code <sip:uri>}) is reduced to the
     * addr-spec inside the angle brackets; a bare URI is kept. Returns {@code null} when the
     * value is missing or not reducible to one URI, so the caller ends the call instead of
     * falling back to FreeSWITCH's rebuilt identity.
     */
    static String callerIdentityUri(String identity) {
        if (identity == null) {
            return null;
        }
        String s = identity.trim();
        if (s.isEmpty()) {
            return null;
        }
        int lt = s.indexOf('<');
        if (lt >= 0) {
            int gt = s.indexOf('>', lt + 1);
            if (gt <= lt + 1) {
                return null;
            }
            return s.substring(lt + 1, gt).trim();
        }
        return s;
    }

    static boolean isSafeUuid(String uuid) {
        return uuid != null && UUID.matcher(uuid).matches();
    }

    /** Strict allowlist; rejects injection of ESL arguments and SIP header breaks. */
    public static boolean isSafeUri(String uri) {
        return uri != null && !uri.isBlank() && SAFE_URI.matcher(uri).matches();
    }

    public static String requestId(String uuid, long seq) {
        return REQUEST_PREFIX + uuid + "." + seq;
    }

    /** Channel UUID carried by one of our request IDs, or {@code null}. */
    public static String channelOfRequest(String requestId) {
        if (requestId == null || !requestId.startsWith(REQUEST_PREFIX)) {
            return null;
        }
        int last = requestId.lastIndexOf('.');
        if (last <= REQUEST_PREFIX.length()) {
            return null;
        }
        String uuid = requestId.substring(REQUEST_PREFIX.length(), last);
        return isSafeUuid(uuid) ? uuid : null;
    }

    /** Short command name for logs (no full SIP bodies). */
    public static String commandName(String command) {
        if (command == null) {
            return "?";
        }
        int space = command.indexOf(' ');
        return (space > 0 ? command.substring(0, space) : command).toLowerCase(Locale.ROOT);
    }
}
