package et.elisa.ims.scscf;

import et.elisa.cluster.DialogCheckpoint;
import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.cluster.SipDialogHa;
import et.elisa.cmp.SipCallIds;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Original dialog identifier records for the S-CSCF (TS 24.229 §5.4.3.4).
 *
 * <p>The token is encoded in the user part of the S-CSCF URI and is the only thing the
 * AS has to echo: it opens the door to the terminating side, so it is 128 bits from
 * {@link SecureRandom}. Records live in the same {@link DialogCheckpointStore}
 * (Infinispan {@code elisa-dialog-checkpoints}) as the SIP dialog checkpoints, with a
 * lifetime and removed at the end of the call. Two keys are written per record:
 * {@code elisa-odi-token:<token>} for the returning Route and
 * {@code elisa-odi-call:<callId>} so the ESL side can find the record from the
 * FreeSWITCH channel's SIP Call-ID. When Infinispan is disabled the same records are
 * kept in a bounded per-JVM map (logged, single node only).</p>
 */
@ApplicationScoped
public class AsDialogRegistry {

    private static final Logger LOG = LogManager.getLogger(AsDialogRegistry.class);

    /** Prefix of the token-keyed entry. */
    static final String TOKEN_KEY = "elisa-odi-token:";
    /** Prefix of the Call-ID index entry. */
    static final String CALL_KEY = "elisa-odi-call:";
    static final String STATE_RECORD = "AS_ORIG";
    static final String STATE_RECORD_TERM = "AS_TERM";
    static final String STATE_INDEX = "AS_ORIG_INDEX";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MEMORY_MAX = 100_000;

    @Inject DialogCheckpointStore store;

    /** Records are short-lived: they only cover the AS round trip of one call. */
    @ConfigProperty(name = "sf.ims.as-dialog.ttl-seconds", defaultValue = "300")
    long ttlSeconds = 300L;

    private LongSupplier clock = System::currentTimeMillis;

    /** Same role as {@code DialogCmpPersistence.memoryFallback} when Infinispan is off. */
    private final ConcurrentHashMap<String, AsDialogRecord> memory = new ConcurrentHashMap<>();
    private volatile boolean memoryWarned;

    public AsDialogRegistry() {
    }

    /** Unit-test constructor (no CDI). */
    public AsDialogRegistry(DialogCheckpointStore store, long ttlSeconds, LongSupplier clock) {
        this.store = store;
        this.ttlSeconds = ttlSeconds;
        if (clock != null) {
            this.clock = clock;
        }
    }

    /** 128-bit token, 32 lowercase hex characters. */
    public String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public static boolean isToken(String value) {
        if (value == null || value.length() != 32) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    public void put(AsDialogRecord record) {
        if (record == null || !isToken(record.token()) || record.firstLegCallId() == null
                || record.firstLegCallId().isBlank()) {
            return;
        }
        // FreeSWITCH URL-encodes '@' in channel variables; one key for the record.
        String callId = SipCallIds.canonical(record.firstLegCallId());
        AsDialogRecord r = callId.equals(record.firstLegCallId()) ? record
                : new AsDialogRecord(record.token(), callId, record.savedRequestUri(),
                        record.servedUser(), record.callerIdentity(), record.icid(),
                        record.scscfRouteUri(), record.createdAtEpochMs(), record.terminating());
        if (hot()) {
            store.put(toCheckpoint(r));
            store.put(indexOf(r));
            return;
        }
        if (!memoryWarned) {
            memoryWarned = true;
            LOG.warn("AsDialogRegistry: dialog checkpoint store disabled — ODi records are JVM-local");
        }
        if (memory.size() >= MEMORY_MAX) {
            // Drop expired records first; never clear live calls to make room.
            memory.entrySet().removeIf(en -> expired(en.getValue().createdAtEpochMs()));
            if (memory.size() >= MEMORY_MAX) {
                LOG.error("AsDialogRegistry: memory store full ({} entries), ODi record dropped "
                        + "for call {}", MEMORY_MAX, r.firstLegCallId());
                return;
            }
        }
        memory.put(TOKEN_KEY + r.token(), r);
        memory.put(CALL_KEY + r.firstLegCallId(), r);
    }

    public Optional<AsDialogRecord> byToken(String token) {
        if (!isToken(token)) {
            return Optional.empty();
        }
        if (!hot()) {
            return fromMemory(TOKEN_KEY + token);
        }
        Optional<DialogCheckpoint> cp = store.get(TOKEN_KEY + token);
        if (cp.isEmpty()) {
            return Optional.empty();
        }
        if (expired(cp.get())) {
            remove(toRecord(cp.get()));
            return Optional.empty();
        }
        return Optional.of(toRecord(cp.get()));
    }

    public Optional<AsDialogRecord> byCallId(String callId) {
        if (callId == null || callId.isBlank()) {
            return Optional.empty();
        }
        String key = SipCallIds.canonical(callId);
        if (!hot()) {
            return fromMemory(CALL_KEY + key).flatMap(r -> byToken(r.token()));
        }
        Optional<DialogCheckpoint> index = store.get(CALL_KEY + key);
        if (index.isEmpty()) {
            return Optional.empty();
        }
        if (expired(index.get())) {
            store.remove(index.get().callId());
            return Optional.empty();
        }
        return byToken(index.get().peer());
    }

    public void removeToken(String token) {
        if (!isToken(token)) {
            return;
        }
        AsDialogRecord mem = memory.remove(TOKEN_KEY + token);
        if (mem != null) {
            memory.remove(CALL_KEY + mem.firstLegCallId());
        }
        if (hot()) {
            store.get(TOKEN_KEY + token).ifPresent(cp -> {
                store.remove(cp.callId());
                if (cp.peer() != null) {
                    store.remove(CALL_KEY + cp.peer());
                }
            });
        }
    }

    public void removeByCallId(String callId) {
        if (callId == null || callId.isBlank()) {
            return;
        }
        String key = SipCallIds.canonical(callId);
        byCallId(key).ifPresentOrElse(this::remove, () -> {
            memory.remove(CALL_KEY + key);
            if (hot()) {
                store.remove(CALL_KEY + key);
            }
        });
    }

    private void remove(AsDialogRecord record) {
        memory.remove(TOKEN_KEY + record.token());
        memory.remove(CALL_KEY + record.firstLegCallId());
        if (hot()) {
            store.remove(TOKEN_KEY + record.token());
            store.remove(CALL_KEY + record.firstLegCallId());
        }
    }

    private Optional<AsDialogRecord> fromMemory(String key) {
        AsDialogRecord r = memory.get(key);
        if (r == null) {
            return Optional.empty();
        }
        if (expired(r.createdAtEpochMs())) {
            memory.remove(TOKEN_KEY + r.token());
            memory.remove(CALL_KEY + r.firstLegCallId());
            return Optional.empty();
        }
        return Optional.of(r);
    }

    private boolean hot() {
        return store != null && store.enabled();
    }

    private boolean expired(DialogCheckpoint cp) {
        Instant started = cp.startedAt() != null ? cp.startedAt() : cp.updatedAt();
        return started == null || expired(started.toEpochMilli());
    }

    private boolean expired(long createdAtEpochMs) {
        return clock.getAsLong() - createdAtEpochMs > Math.max(1L, ttlSeconds) * 1000L;
    }

    private static DialogCheckpoint toCheckpoint(AsDialogRecord r) {
        Instant created = Instant.ofEpochMilli(r.createdAtEpochMs());
        return new DialogCheckpoint(TOKEN_KEY + r.token(), r.firstLegCallId(), r.callerIdentity(),
                r.savedRequestUri(), r.scscfRouteUri(), null, null, Instant.now(),
                r.icid(), r.servedUser(),
                r.terminating() ? STATE_RECORD_TERM : STATE_RECORD, created, SipDialogHa.EMPTY);
    }

    private static DialogCheckpoint indexOf(AsDialogRecord r) {
        Instant created = Instant.ofEpochMilli(r.createdAtEpochMs());
        return new DialogCheckpoint(CALL_KEY + r.firstLegCallId(), r.token(), null, null, null,
                null, null, Instant.now(), null, null, STATE_INDEX, created, SipDialogHa.EMPTY);
    }

    private static AsDialogRecord toRecord(DialogCheckpoint cp) {
        String token = cp.callId() != null && cp.callId().startsWith(TOKEN_KEY)
                ? cp.callId().substring(TOKEN_KEY.length()) : cp.callId();
        return new AsDialogRecord(token, cp.peer(), cp.toUri(), cp.msisdn(), cp.fromUri(),
                cp.fsUuid(), cp.trunkUri(),
                cp.startedAt() == null ? 0L : cp.startedAt().toEpochMilli(),
                STATE_RECORD_TERM.equals(cp.dialogState()));
    }

    /**
     * The topmost Route entry of a request, without the angle brackets.
     */
    public static String topRoute(List<String> routes) {
        if (routes == null || routes.isEmpty()) {
            return null;
        }
        return strip(routes.getFirst());
    }

    /** Remove the topmost Route entry, keeping the rest in order. */
    public static List<String> dropTopRoute(List<String> routes) {
        if (routes == null || routes.isEmpty()) {
            return List.of();
        }
        return List.copyOf(routes.subList(1, routes.size()));
    }

    /**
     * True when {@code route} addresses {@code ownUri} (same host and port, ignoring the
     * user part and URI parameters).
     */
    public static boolean isOwnRoute(String route, String ownUri) {
        if (route == null || route.isBlank() || ownUri == null || ownUri.isBlank()) {
            return false;
        }
        String routeAuthority = authorityOf(route);
        String ownAuthority = authorityOf(ownUri);
        return routeAuthority != null && routeAuthority.equalsIgnoreCase(ownAuthority);
    }

    /** User part of a Route entry, or {@code null}. */
    public static String userOf(String route) {
        String s = strip(route);
        if (s == null) {
            return null;
        }
        int colon = s.indexOf(':');
        String rest = colon >= 0 ? s.substring(colon + 1) : s;
        int at = rest.indexOf('@');
        return at > 0 ? rest.substring(0, at) : null;
    }

    /** host:port (default 5060) of a SIP URI or Route entry, lowercase. */
    static String authorityOf(String uri) {
        String s = strip(uri);
        if (s == null) {
            return null;
        }
        int colon = s.indexOf(':');
        if (colon >= 0 && s.substring(0, colon).equalsIgnoreCase("sip")) {
            s = s.substring(colon + 1);
        }
        int at = s.indexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        int semi = s.indexOf(';');
        if (semi >= 0) {
            s = s.substring(0, semi);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        String host;
        int port = 5060;
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end < 0) {
                return null;
            }
            host = s.substring(1, end);
            if (end + 1 < s.length() && s.charAt(end + 1) == ':') {
                port = parseIntOr(s.substring(end + 2), 5060);
            }
        } else {
            int c = s.lastIndexOf(':');
            if (c > 0) {
                host = s.substring(0, c);
                port = parseIntOr(s.substring(c + 1), 5060);
            } else {
                host = s;
            }
        }
        if (host.isBlank()) {
            return null;
        }
        return host.toLowerCase(Locale.ROOT) + ":" + port;
    }

    private static int parseIntOr(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** Strip {@code <...>} and surrounding whitespace. */
    static String strip(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        if (s.startsWith("<")) {
            int end = s.indexOf('>');
            s = end > 0 ? s.substring(1, end) : s.substring(1);
        }
        return s.trim();
    }

    /** Replace the user part of a SIP URI (the S-CSCF URI gets the ODi token). */
    public static String withUserPart(String sipUri, String user) {
        if (sipUri == null || sipUri.isBlank() || user == null || user.isBlank()) {
            return sipUri;
        }
        String s = sipUri.trim();
        String scheme = s.regionMatches(true, 0, "sips:", 0, 5) ? s.substring(0, 5) : "sip:";
        String rest = s.substring(scheme.length());
        int at = rest.indexOf('@');
        String host = at >= 0 ? rest.substring(at + 1) : rest;
        return scheme + user + "@" + host;
    }
}
