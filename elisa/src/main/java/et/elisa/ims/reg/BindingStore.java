package et.elisa.ims.reg;

import et.elisa.cluster.RegistrationHomeStore;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.persist.ImsBinding;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class BindingStore {

    @Inject RegistrationHomeStore regHome;

    @ConfigProperty(name = "sf.cluster.node-id", defaultValue = "elisa-1")
    String nodeId;

    /** The P-CSCF's own flow per Contact: what the UE is reachable on, owned by the edge proxy. */
    private final ConcurrentHashMap<String, ReceivedFlow> pendingFlows = new ConcurrentHashMap<>();

    /** RFC 5626 §3.4: one flow-unique identifier per Contact, and the reverse index token→Contact. */
    private final ConcurrentHashMap<String, String> flowIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> flowByToken = new ConcurrentHashMap<>();

    /**
     * Registered public identities per Contact, TS 24.229 §5.2.2.1 step 4: the P-CSCF stores
     * the URIs of the P-Associated-URI header field of the 200 (OK) to REGISTER, bound to the
     * contact address and security association. Filled only from a successful REGISTER
     * (never from an unauthenticated request), read to assert the originator of a request
     * from that UE (§5.2.6.3.1).
     */
    private final ConcurrentHashMap<String, List<String>> registeredIdentities = new ConcurrentHashMap<>();

    /** REGISTER transactions in flight: Call-ID → what the 200 (OK) will register. */
    private final ConcurrentHashMap<String, PendingRegister> pendingRegisters = new ConcurrentHashMap<>();

    private static final int PENDING_REGISTER_MAX = 100_000;

    /** A REGISTER the P-CSCF forwarded and whose answer it has not seen yet. */
    public record PendingRegister(String contact, String impu, int expiresSec) {}

    private static final SecureRandom RANDOM = new SecureRandom();

    public record ReceivedFlow(String host, Integer port, String transport) {}

    @Transactional
    public void upsert(String impu, String contact, String path, String callId, int expiresSec) {
        upsert(impu, contact, path, callId, expiresSec, null, null, null);
    }

    @Transactional
    public void upsert(String impu, String contact, String path, String callId, int expiresSec,
                       String receivedHost, Integer receivedPort, String receivedTransport) {
        Instant exp = Instant.now().plusSeconds(Math.max(0, expiresSec));
        if (expiresSec == 0) {
            ImsBinding b = ImsBinding.find("impu = ?1 and contact = ?2", impu, contact).firstResult();
            if (b != null) {
                b.delete();
            }
            pendingFlows.remove(contact);
            clearFlowToken(contact);
            forgetRegisteredIdentities(contact);
            List<ImsBinding> remain = ImsBinding.list("impu", impu);
            if (remain.isEmpty()) {
                regHome.remove(impu);
            }
            return;
        }
        // The REGISTER source is the flow of the edge proxy that received it, not of
        // the CSCF that happened to process the binding: an S-CSCF reached through an
        // I-CSCF must never store its previous hop as the UE flow (RFC 5626; TS 24.229
        // §5.4.3.3 step 10 d keeps the Path-owned flow). A blank value leaves the
        // flow already stored by the P-CSCF untouched.
        // Lab: one live Contact per IMPU (Linphone / dashboard A-B). Drop stale devices.
        List<ImsBinding> existing = ImsBinding.list("impu", impu);
        ImsBinding b = null;
        for (ImsBinding row : existing) {
            if (contact.equals(row.contact)) {
                b = row;
            } else {
                row.delete();
            }
        }
        if (b == null) {
            b = new ImsBinding();
            b.impu = impu;
            b.contact = contact;
        }
        b.pathHeader = path;
        b.homeScscfNode = nodeId;
        b.expiresAt = exp;
        b.callId = callId;
        b.updatedAt = Instant.now();
        if (receivedHost != null && !receivedHost.isBlank()) {
            b.receivedHost = receivedHost;
            b.receivedPort = receivedPort;
            b.receivedTransport = receivedTransport;
        }
        b.persist();
        regHome.put(impu, nodeId);
    }

    /**
     * P-CSCF: remember REGISTER UDP/TCP source for this Contact (PG + same-JVM merge).
     * Does not create an unauthenticated binding row. The flow is the edge proxy's
     * own state: it is kept under its own key so a binding written by another CSCF
     * cannot replace it (RFC 5626; TS 24.229 §5.4.3.3 step 10 d).
     */
    @Transactional
    public String rememberFlow(String contact, String receivedHost, Integer receivedPort,
                               String receivedTransport) {
        // RFC 5626 §3.4: a subsequent flow for the same Contact (a new connection, even with
        // the same addresses) is a distinct flow and gets a distinct identifier; a refresh of
        // the same live flow reuses the identifier so the registrar keeps a stable Path.
        ReceivedFlow previous = contact == null ? null : pendingFlows.get(contact);
        ReceivedFlow flow = rememberOwnFlow(contact, receivedHost, receivedPort, receivedTransport);
        if (flow == null) {
            return null;
        }
        if (previous != null && !previous.equals(flow)) {
            clearFlowToken(contact);
        }
        applyFlowToBindings(contact, flow);
        return flowToken(contact);
    }

    /** Store the flow under the edge proxy's own key. @return the stored flow, or null */
    ReceivedFlow rememberOwnFlow(String contact, String receivedHost, Integer receivedPort,
                                 String receivedTransport) {
        if (contact == null || contact.isBlank() || receivedHost == null || receivedHost.isBlank()) {
            return null;
        }
        ReceivedFlow flow = new ReceivedFlow(receivedHost, receivedPort, receivedTransport);
        pendingFlows.put(contact, flow);
        return flow;
    }

    /** Mirror the edge proxy's flow onto an existing shared binding row (cross-node MT). */
    protected void applyFlowToBindings(String contact, ReceivedFlow flow) {
        List<ImsBinding> rows = ImsBinding.list("contact", contact);
        for (ImsBinding row : rows) {
            row.receivedHost = flow.host();
            row.receivedPort = flow.port();
            row.receivedTransport = flow.transport();
            row.updatedAt = Instant.now();
            row.persist();
        }
    }

    /**
     * Next hop of the flow this edge proxy has for {@code contact}, or {@code null}.
     * Unlike the binding row this value cannot be overwritten by an S-CSCF.
     */
    public String ownFlowNextHop(String contact, String impu) {
        ReceivedFlow flow = contact == null ? null : pendingFlows.get(contact);
        if (flow == null || flow.host() == null || flow.host().isBlank()) {
            return null;
        }
        // Reuse the binding formatting (transport parameter, IPv6 brackets) on a
        // transient row: nothing is persisted.
        ImsBinding flowRow = new ImsBinding();
        flowRow.impu = impu;
        flowRow.contact = contact;
        flowRow.receivedHost = flow.host();
        flowRow.receivedPort = flow.port();
        flowRow.receivedTransport = flow.transport();
        return flowRow.flowNextHopUri();
    }

    /** True when this edge proxy already holds a flow for {@code contact} (a previous REGISTER). */
    public boolean knownFlow(String contact) {
        return contact != null && pendingFlows.containsKey(contact);
    }

    /** Remember a REGISTER whose answer has not been seen yet (bounded; a new one replaces). */
    public void rememberRegister(String callId, String contact, String impu, int expiresSec) {
        if (callId == null || callId.isBlank() || contact == null || contact.isBlank()) {
            return;
        }
        if (pendingRegisters.size() >= PENDING_REGISTER_MAX) {
            pendingRegisters.clear();
        }
        pendingRegisters.put(callId, new PendingRegister(contact, impu, expiresSec));
    }

    /** Take the REGISTER of {@code callId} (the answer arrived), or {@code null}. */
    public PendingRegister takeRegister(String callId) {
        return callId == null ? null : pendingRegisters.remove(callId);
    }

    /**
     * Store the registered public identities of a contact: the P-Associated-URI list of the
     * 200 (OK) when the answer carried one, else the public identity that was registered
     * (the S-CSCF only answers 200 for an identity the HSS authorized).
     */
    public void rememberRegisteredIdentities(String contact, List<String> impus) {
        if (contact == null || contact.isBlank() || impus == null || impus.isEmpty()) {
            return;
        }
        List<String> cleaned = impus.stream()
                .map(ImsIdentityKeys::publicIdentity)
                .filter(s -> s != null && !s.isBlank())
                .distinct()
                .toList();
        if (!cleaned.isEmpty()) {
            registeredIdentities.put(contact, cleaned);
        }
    }

    /** Drop the identity list of a contact (deregistration). */
    public void forgetRegisteredIdentities(String contact) {
        if (contact != null) {
            registeredIdentities.remove(contact);
        }
    }

    /** Registered public identities of a contact, default identity first; empty when unknown. */
    public List<String> registeredIdentities(String contact) {
        if (contact == null || contact.isBlank()) {
            return List.of();
        }
        List<String> known = registeredIdentities.get(contact);
        if (known != null) {
            return known;
        }
        // The Contact may be formatted differently from the REGISTER (brackets, parameters).
        String bare = SipProxyText.strip(contact);
        for (Map.Entry<String, List<String>> row : registeredIdentities.entrySet()) {
            if (SipProxyText.strip(row.getKey()).equalsIgnoreCase(bare)) {
                return row.getValue();
            }
        }
        return List.of();
    }

    /**
     * RFC 5626 §3.4 (rfc5626.txt:571-584): the edge proxy creates an identifier value unique
     * to this flow and puts it in the user portion of the Path URI, then maps future requests
     * routed to that identifier back to the flow. The identifier is stable across a refresh
     * of the same live flow (see {@link #rememberFlow}) and is 128 random bits.
     */
    private String flowToken(String contact) {
        String existing = flowIds.get(contact);
        if (existing != null) {
            return existing;
        }
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        String token = HexFormat.of().formatHex(bytes);
        String raced = flowIds.putIfAbsent(contact, token);
        if (raced != null) {
            return raced;
        }
        flowByToken.put(token, contact);
        return token;
    }

    private void clearFlowToken(String contact) {
        String old = flowIds.remove(contact);
        if (old != null) {
            flowByToken.remove(old);
        }
    }

    /**
     * RFC 5626 §3.4: resolve a future request routed to the flow-unique Path identifier back
     * to its flow, or {@code null} when the identifier is unknown.
     */
    public String flowByIdentifier(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String contact = flowByToken.get(token);
        if (contact == null) {
            return null;
        }
        return ownFlowNextHop(contact, null);
    }

    @Transactional
    public Optional<ImsBinding> findLive(String impu) {
        if (impu == null || impu.isBlank()) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        for (String key : ImsIdentityKeys.bindingKeys(impu)) {
            List<ImsBinding> all = ImsBinding.list("impu", key);
            Optional<ImsBinding> hit = all.stream()
                    .filter(b -> b.expiresAt != null && b.expiresAt.isAfter(now))
                    .max(java.util.Comparator.comparing(b -> b.expiresAt));
            if (hit.isPresent()) {
                return hit;
            }
        }
        return Optional.empty();
    }

    /** Remove expired bindings (re-REGISTER timer / Chronos-lite). */
    @Transactional
    public int purgeExpired() {
        return takeExpired().size();
    }

    /**
     * Delete and return every expired binding. The Cx expiry path sends a
     * timeout SAR deregistration for each returned row.
     */
    @Transactional
    public List<ImsBinding> takeExpired() {
        Instant now = Instant.now();
        List<ImsBinding> expired = ImsBinding.list("expiresAt < ?1", now);
        List<ImsBinding> out = new java.util.ArrayList<>(expired);
        for (ImsBinding b : expired) {
            String impu = b.impu;
            b.delete();
            // Drop home sticky when no live binding remains for IMPU.
            List<ImsBinding> remain = ImsBinding.list("impu", impu);
            boolean anyLive = remain.stream().anyMatch(x -> x.expiresAt.isAfter(now));
            if (!anyLive) {
                regHome.remove(impu);
            }
        }
        return out;
    }

    /** Drop every binding of an IMPU (Cx RTR / deregistration). @return rows deleted */
    @Transactional
    public int remove(String impu) {
        if (impu == null || impu.isBlank()) {
            return 0;
        }
        int deleted = 0;
        for (String key : ImsIdentityKeys.bindingKeys(impu)) {
            deleted += ImsBinding.delete("impu", key);
            regHome.remove(key);
        }
        return deleted;
    }

    /**
     * Remove one contact binding of an IMPU (TS 24.229 §5.4.1.4.1 step 6 a) i): the named
     * contact only, plus the flow / identity / reg-home cleanup of a deregistered row.
     *
     * @return true when a binding for {@code contact} was removed
     */
    @Transactional
    public boolean deregisterContact(String impu, String contact) {
        if (impu == null || impu.isBlank() || contact == null || contact.isBlank()) {
            return false;
        }
        ImsBinding b = ImsBinding.find("impu = ?1 and contact = ?2", impu, contact).firstResult();
        if (b == null) {
            return false;
        }
        b.delete();
        forgetFlow(b.contact);
        if (ImsBinding.list("impu", impu).isEmpty()) {
            regHome.remove(impu);
        }
        return true;
    }

    /**
     * Remove every contact binding of an IMPU (TS 24.229 §5.4.1.4.1 step 7: Contact "*").
     *
     * @return the contacts that were removed, in row order
     */
    @Transactional
    public List<String> deregisterAll(String impu) {
        if (impu == null || impu.isBlank()) {
            return List.of();
        }
        List<ImsBinding> rows = ImsBinding.list("impu", impu);
        List<String> out = new ArrayList<>();
        for (ImsBinding b : rows) {
            out.add(b.contact);
            b.delete();
            forgetFlow(b.contact);
        }
        if (!rows.isEmpty()) {
            regHome.remove(impu);
        }
        return out;
    }

    /** Flow / identity cleanup shared by the deregistration paths. */
    private void forgetFlow(String contact) {
        if (contact == null) {
            return;
        }
        pendingFlows.remove(contact);
        clearFlowToken(contact);
        forgetRegisteredIdentities(contact);
    }

    @Transactional
    public List<ImsBinding> listAll() {
        return ImsBinding.listAll();
    }

    public Optional<String> homeNode(String impu) {
        return regHome.get(impu).or(() -> findLive(impu).map(b -> b.homeScscfNode));
    }

    /**
     * Path header values saved at registration (RFC 3327), in order, angle brackets
     * kept: the S-CSCF puts them into the Route header of a terminating INVITE
     * (TS 24.229 §5.4.3.3 step 10 d). A comma inside {@code <...>} does not split.
     */
    public static List<String> pathValues(String pathHeader) {
        if (pathHeader == null || pathHeader.isBlank()) {
            return List.of();
        }
        // RFC 3261 §7.3.1: a header field value may be folded over several lines
        // (CRLF followed by space/tab). Unfold before splitting, or a folded Path
        // keeps the line break inside the URI of the next value.
        pathHeader = pathHeader.replaceAll("\\r?\\n[ \\t]+", " ").trim();
        List<String> out = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < pathHeader.length(); i++) {
            char c = pathHeader.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == '<') {
                depth++;
            } else if (!quoted && c == '>' && depth > 0) {
                depth--;
            }
            if (c == ',' && depth == 0 && !quoted) {
                addPathValue(out, current);
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        addPathValue(out, current);
        return List.copyOf(out);
    }

    private static void addPathValue(List<String> out, StringBuilder value) {
        String s = value.toString().trim();
        if (!s.isEmpty()) {
            out.add(s);
        }
    }

    /**
     * Next hop of one Path value: the URI inside {@code <...>} with its parameters kept.
     * A {@code ;transport=tcp} parameter selects the transport of the terminating
     * request (RFC 3261 §19.1.1); {@code lr} is harmless for the next hop.
     */
    public static String pathHop(String pathValue) {
        if (pathValue == null || pathValue.isBlank()) {
            return null;
        }
        String s = pathValue.trim();
        if (s.startsWith("<")) {
            int end = s.indexOf('>');
            s = end > 0 ? s.substring(1, end) : s.substring(1);
        }
        return s.isBlank() ? null : s.trim();
    }

    public String nodeId() {
        return nodeId;
    }
}
