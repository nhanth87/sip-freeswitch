package et.elisa.ims.cx;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InitialEventSelect;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
import com.microjainslee.core.ies.InitialEventSelectCondition;
import com.microjainslee.core.ies.InitialEventSelectResult;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import et.elisa.sbbs.SbbConvergence;
import et.elisa.sbbs.SbbEntityLifecycle;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cx application SBB. Connection/CER/CEA stays on {@code diameter-ra}.
 * CMP holds the live Session-Id so a restored entity can continue MAR/UAR.
 */
@SbbAnnotation(name = "DiameterCxSbb", vendor = "et.elisa", version = "1.0")
public abstract class DiameterCxSbb extends CmpBackedSbb implements SleeEventHandler {

    private final CxServer server;
    private final CxClient client;

    /** Frees the per-transaction entity after the Diameter event (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    @InjectRa(name = "diameter-ra")
    private volatile RaCommandPort diameterRa;

    public DiameterCxSbb() {
        this(null, null);
    }

    public DiameterCxSbb(CxServer server, CxClient client) {
        this.server = server;
        this.client = client;
    }

    @CmpField("sessionId")
    public abstract String getSessionId();

    @CmpField("sessionId")
    public abstract void setSessionId(String sessionId);

    @CmpField("applicationId")
    public abstract Long getApplicationId();

    @CmpField("applicationId")
    public abstract void setApplicationId(Long applicationId);

    @Override public void sbbCreate() {
        bindRa();
    }

    @Override
    public void setSbbContext(SbbContext ctx) {
        lifecycle.bind(ctx);
    }

    @Override
    public void unsetSbbContext() {
        lifecycle.unbind();
    }

    /**
     * One entity per Diameter session id. Both a request and its answer are initial: the
     * answer may be the first event this SBB sees (the request was sent by another SBB
     * through the Cx client), and an answer that cannot find its session would leave the
     * client callback unexecuted. The entity is removed after the event that completes
     * the transaction (the answer, or the RA's timeout), not after the request: the answer
     * still has to converge on the entity.
     */
    @InitialEventSelect(name = "diameter-cx")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        if (c.getEvent() instanceof DiameterEvent e) {
            return SbbConvergence.initial(
                    SbbConvergence.key("DiameterCxSbb", SbbConvergence.DIAMETER, e.sessionId()));
        }
        return SbbConvergence.drop();
    }

    @Override public void sbbActivate() {
        bindRa();
    }

    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        bindRa();
        switch (event) {
            case DiameterRequestEvent e -> {
                setSessionId(e.sessionId());
                setApplicationId(e.applicationId());
                if (server != null) {
                    server.onRequest(e);
                }
            }
            case DiameterAnswerEvent e -> {
                setSessionId(e.sessionId());
                setApplicationId(e.applicationId());
                if (client != null) {
                    // Result-Code (or the 3GPP Experimental-Result-Code the RA folds into
                    // resultCode()) — answers from a remote HSS carry it outside the AVP map.
                    java.util.Map<Integer, String> avps = new java.util.LinkedHashMap<>(e.avps());
                    avps.putIfAbsent(CxCodec.RESULT_CODE, Long.toString(e.resultCode()));
                    CxCodec.authOctets(e.avpsStructured(), avps);
                    client.onAnswer(e.sessionId(), avps);
                }
            }
            default -> {}
        }
        if (isTerminal(event)) {
            lifecycle.remove();
        }
    }

    /**
     * Events after which this entity has nothing left to serve. The answer completes the transaction: RFC 6733 §3
     * matches an answer to its request by the Hop-by-Hop Identifier, one answer per request. A request is not
     * terminal, its answer is still to come. {@link DiameterTimeoutEvent} is the RA's own event for a request left
     * without an answer (not a Diameter message): nothing more will arrive for it.
     */
    static boolean isTerminal(SleeEvent event) {
        return switch (event) {
            case DiameterAnswerEvent e -> true;
            case DiameterTimeoutEvent e -> true;
            default -> false;
        };
    }

    private void bindRa() {
        if (diameterRa != null) {
            if (server != null) {
                server.bindDiameter(diameterRa);
            }
            if (client != null) {
                client.bindDiameter(diameterRa);
            }
        }
    }

    /**
     * The concrete SBB class of this SBB component: the role the SLEE-generated class plays in JAIN SLEE, here
     * written by hand. It implements the CMP accessors and is the type ElisaBootstrap registers, so the container
     * instantiates it for real entities and for the temporary instance of the initial event selector. The abstract
     * class above stays out of reach of the container's auto-deploy (it cannot be instantiated).
     */
    public static final class $Concrete extends DiameterCxSbb {

        /** Local mirror of the CMP fields for an unbound entity (tests, IES temporary instance). */
        private final Map<String, Object> local = new ConcurrentHashMap<>();

        private String str(String key) {
            Object v = local.get(key);
            if (v instanceof String s) {
                return s;
            }
            try {
                Object fromStore = cmpRead(method("get" + cap(key)));
                return fromStore instanceof String s ? s : null;
            } catch (IllegalStateException unbound) {
                return null;
            }
        }

        private Long lng(String key) {
            Object v = local.get(key);
            if (v instanceof Long l) {
                return l;
            }
            try {
                Object fromStore = cmpRead(method("get" + cap(key)));
                return fromStore instanceof Long l ? l : null;
            } catch (IllegalStateException unbound) {
                return null;
            }
        }

        private void put(String key, Object value) {
            if (value == null) {
                local.remove(key);
            } else {
                local.put(key, value);
            }
        }

        private void write(String setter, Class<?> type, Object value) {
            try {
                cmpWrite(method(setter, type), value);
            } catch (IllegalStateException unbound) {
                // local map when the container store is unbound
            }
        }

        private static String cap(String field) {
            return Character.toUpperCase(field.charAt(0)) + field.substring(1);
        }

        private static Method method(String name, Class<?>... params) {
            try {
                return DiameterCxSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }


        public $Concrete() {
            super();
        }

        public $Concrete(CxServer server, CxClient client) {
            super(server, client);
        }

        /** Declared here: the IES dispatcher looks only at the declared methods of the registered type. */
        @Override
        @InitialEventSelect(name = "diameter-cx")
        public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
            return super.selectInitialEvent(c);
        }

        @Override public String getSessionId() { return str("sessionId"); }
        @Override public void setSessionId(String sessionId) { put("sessionId", sessionId); write("setSessionId", String.class, sessionId); }
        @Override public Long getApplicationId() { return lng("applicationId"); }
        @Override public void setApplicationId(Long applicationId) { put("applicationId", applicationId); write("setApplicationId", Long.class, applicationId); }
    }
}
