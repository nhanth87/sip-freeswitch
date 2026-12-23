package et.elisa.ims.reg;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.sipservlet.command.SendNotify;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipSubscribeEvent;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.persist.ImsBinding;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * S-CSCF reg event package (RFC 3680 / RFC 6665, TS 24.229 §5.4.2.1.1): SUBSCRIBE for the
 * {@code reg} package is answered (480 / 403 / 200) and a subscription feeds a NOTIFY carrying
 * an {@code application/reginfo+xml} document. Network-initiated deregistration (Cx RTR,
 * binding expiry) terminates the subscription with a final NOTIFY (TS 24.229 §5.4.1.5).
 *
 * <p>Subscriptions are JVM-local: a lab single node keeps them here; cross-node reg-event state
 * is an Infinispan follow-up, not this package.</p>
 */
@ApplicationScoped
public class RegEventService {

    private static final Logger LOG = LogManager.getLogger(RegEventService.class);

    /** reginfo MIME type (RFC 3680 §8.2). */
    public static final String REGINFO_CONTENT_TYPE = "application/reginfo+xml";
    public static final String REGINFO_NS = "urn:ietf:params:xml:ns:reginfo";
    public static final String EVENT_REG = "reg";

    @Inject ImsRoleFlags roles;
    @Inject BindingStore bindings;
    @Inject CxUserDataStore userData;

    /** One reg-event subscription: Call-ID of the SUBSCRIBE dialog, From, and the served user. */
    public record Subscription(String callId, String fromUri, String toUri) {}

    private volatile RaCommandPort sipRa;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>> subscriptions =
            new ConcurrentHashMap<>();

    /** Wire the SIP RA command port (the RA is not a CDI bean; the bootstrap binds it). */
    public void bindSip(RaCommandPort port) {
        this.sipRa = port;
    }

    /** Subscribers of {@code servedImpu} (for tests / introspection). */
    public List<Subscription> subscribers(String servedImpu) {
        CopyOnWriteArrayList<Subscription> list = subscriptions.get(key(servedImpu));
        return list == null ? List.of() : List.copyOf(list);
    }

    /**
     * TS 24.229 §5.4.2.1.1: an incoming SUBSCRIBE for the reg package. Step 0 → 480 (no binding),
     * step 1 → 403 (unauthorised), step 3 → 200 + the subscription is stored and the initial
     * full-state NOTIFY is sent.
     */
    public void handleSubscribe(SipSubscribeEvent e) {
        RaCommandPort p = sipRa;
        if (p == null || e == null || !EVENT_REG.equalsIgnoreCase(e.eventType())) {
            return;
        }
        String served = ImsIdentityKeys.publicIdentity(e.toUri());
        // step 0: the Request-URI must name a currently bound public user identity.
        if (served == null || bindings == null || bindings.findLive(served).isEmpty()) {
            p.sendCommand(SendResponse.of(e.callId(), 480, "Temporarily Unavailable"));
            return;
        }
        // step 1: the subscriber must be authorised. The RA delivers no P-Asserted-Identity on
        // SUBSCRIBE (NOTE 1), so the From identity is used; the served user itself and any
        // identity of the same implicit set are authorised, everything else is 403.
        String subscriber = ImsIdentityKeys.publicIdentity(e.fromUri());
        if (!authorized(served, subscriber)) {
            LOG.debug("[S-CSCF] reg SUBSCRIBE {} from unauthorised {} — 403", served, subscriber);
            p.sendCommand(SendResponse.of(e.callId(), 403, "Forbidden"));
            return;
        }
        // step 3: 200 (RFC 6665 §4.1.2), then the subscription and the initial NOTIFY.
        p.sendCommand(SendResponse.of(e.callId(), 200, "OK"));
        record(served, new Subscription(e.callId(), e.fromUri(), e.toUri()));
        ImsBinding live = bindings.findLive(served).orElse(null);
        if (live != null) {
            notifySubscriber(new Subscription(e.callId(), e.fromUri(), e.toUri()), served,
                    live.contact, "active", "active", "registered");
        }
    }

    /**
     * TS 24.229 §5.4.1.5: after a network-initiated deregistration the S-CSCF sends a NOTIFY to
     * every subscriber of the reg event package, terminating the subscription when no binding
     * remains (the contact element is "terminated", event "unregistered").
     */
    public void notifyDeregistered(String impu, String contact) {
        RaCommandPort p = sipRa;
        if (p == null) {
            return;
        }
        CopyOnWriteArrayList<Subscription> list = subscriptions.remove(key(impu));
        if (list == null) {
            return;
        }
        for (Subscription s : list) {
            notifySubscriber(s, impu, contact, "terminated", "terminated", "unregistered");
        }
    }

    private void notifySubscriber(Subscription s, String aor, String contact, String regState,
                                  String contactState, String event) {
        RaCommandPort p = sipRa;
        if (p == null) {
            return;
        }
        String body = reginfoXml(aor, contact, regState, contactState, event);
        // SendNotify(callId, eventType, subscriptionState, contentType, body) — the RA keeps
        // the subscription dialog and fills the remaining header fields (RFC 6665 §4.2).
        p.sendCommand(new SendNotify(s.callId(), EVENT_REG, regState, REGINFO_CONTENT_TYPE, body));
    }

    /** Whether {@code subscriber} may subscribe to {@code served}'s reg state (step 1). */
    private boolean authorized(String served, String subscriber) {
        if (subscriber == null) {
            return false;
        }
        if (sameIdentity(served, subscriber)) {
            return true;
        }
        CxUserDataStore store = userData;
        if (store != null) {
            CxUserData profile = store.find(served).orElse(null);
            if (profile != null) {
                for (String id : profile.implicitSet(served)) {
                    if (sameIdentity(id, subscriber)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean sameIdentity(String a, String b) {
        String x = CxUserData.normalize(a);
        String y = CxUserData.normalize(b);
        return x != null && x.equals(y);
    }

    private void record(String servedImpu, Subscription s) {
        subscriptions.computeIfAbsent(key(servedImpu), k -> new CopyOnWriteArrayList<>()).add(s);
    }

    private static String key(String impu) {
        String n = CxUserData.normalize(impu);
        return n == null ? "" : n;
    }

    /**
     * A full-state {@code application/reginfo+xml} document (RFC 3680 §4) with one registration
     * and one contact.
     */
    static String reginfoXml(String aor, String contact, String regState, String contactState,
                             String event) {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<reginfo xmlns=\"").append(REGINFO_NS).append("\" version=\"0\" state=\"full\">\n");
        sb.append("  <registration aor=\"").append(esc(aor)).append("\" id=\"a1\" state=\"")
                .append(regState).append("\">\n");
        sb.append("    <contact id=\"c1\" state=\"").append(contactState)
                .append("\" event=\"").append(event).append("\">\n");
        sb.append("      <uri>").append(esc(contact)).append("</uri>\n");
        sb.append("    </contact>\n");
        sb.append("  </registration>\n");
        sb.append("</reginfo>");
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    @Override
    public String toString() {
        return "RegEventService{subscribers=" + subscriptions.size() + ", sipBound=" + (sipRa != null)
                + "}";
    }
}
