package et.elisa.ims.rx;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Non-blocking Rx AF client for a P-CSCF (TS 29.214 §§4.4.1–4.4.4, 4.4.6).
 *
 * <p>The caller supplies only immutable session identifiers/data and continuations; this class has
 * no SBB reference and never waits for Diameter I/O. AAR updates are queued per AF session until the
 * previous AAA arrives (§4.4.2). End-before-initial-AAA is held until that AAA: STR follows a
 * successful initial AAA and is not sent after refusal/timeout (§4.4.4). Every operation callback
 * runs at most once, including when the local deadline and RA timeout/late answer race.</p>
 *
 * <p>Listeners and callbacks must return promptly and route by the supplied identifiers rather than
 * capturing an SBB entity object.</p>
 */
public final class RxClient implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(RxClient.class);

    /** Terminal result category delivered to an operation continuation. */
    public enum RxOutcome {
        SUCCESS,
        REFUSED,
        TIMEOUT,
        LINK_DOWN,
        SEND_FAILURE,
        OVERLOAD,
        DISABLED,
        PROTOCOL_ERROR,
        SESSION_CLOSED,
        NOT_FOUND,
        ALREADY_TERMINATING,
        ABORTED,
        CLOSED
    }

    /** One immutable operation result. */
    public record RxResult(
            String afSessionId,
            String diameterSessionId,
            RxRequestType requestType,
            RxOutcome outcome,
            long resultCode,
            RxNoAnswerPolicy noAnswerPolicy) {

        public boolean successful() {
            return outcome == RxOutcome.SUCCESS;
        }

        /** Operator action for no-answer outcomes, and mandatory release for protocol refusal/abort. */
        public boolean shouldRelease() {
            if (outcome == RxOutcome.REFUSED || outcome == RxOutcome.PROTOCOL_ERROR
                    || outcome == RxOutcome.ABORTED) {
                return true;
            }
            return noAnswerOutcome() && noAnswerPolicy == RxNoAnswerPolicy.RELEASE;
        }

        public boolean noAnswerOutcome() {
            return outcome == RxOutcome.TIMEOUT || outcome == RxOutcome.LINK_DOWN
                    || outcome == RxOutcome.SEND_FAILURE || outcome == RxOutcome.OVERLOAD
                    || outcome == RxOutcome.DISABLED;
        }
    }

    @FunctionalInterface
    public interface RxCallback {
        void onResult(RxResult result);
    }

    /** PCRF abort notification. asaSent=false makes an answer send failure visible to the caller. */
    public record RxRelease(String diameterSessionId, int abortCause, boolean asaSent) {}

    /** PCRF RAR notification, including all Specific-Action values in wire order. */
    public record RxNotification(
            String diameterSessionId,
            List<Integer> specificActions,
            Integer abortCause,
            boolean raaSent) {
        public RxNotification {
            specificActions = List.copyOf(specificActions);
        }
    }

    private record PendingKey(String sessionId, int commandCode) {}

    private static final class Pending {
        private final PendingKey key;
        private final AfSession session;
        private final RxRequestType requestType;
        private final RxCallback callback;
        private final SendDiameterRequest request;
        private ScheduledFuture<?> deadline;

        private Pending(AfSession session, RxRequestType requestType,
                        RxCallback callback, SendDiameterRequest request) {
            this.key = new PendingKey(request.sessionId(), request.commandCode());
            this.session = session;
            this.requestType = requestType;
            this.callback = callback;
            this.request = request;
        }
    }

    private record QueuedUpdate(List<DiameterAvp> mediaComponents, RxCallback callback) {}

    private static final class AfSession {
        private final String afSessionId;
        private final String diameterSessionId;
        private final InetAddress ueAddress;
        private final ArrayDeque<QueuedUpdate> updates = new ArrayDeque<>();
        private PendingKey inFlightAar;
        private boolean initialFinished;
        private boolean initialSucceeded;
        private boolean broken;
        private boolean endRequested;
        private boolean strStarted;
        private RxCallback terminationCallback;

        private AfSession(String afSessionId, String diameterSessionId, InetAddress ueAddress) {
            this.afSessionId = afSessionId;
            this.diameterSessionId = diameterSessionId;
            this.ueAddress = ueAddress;
        }
    }

    private final RaCommandPort diameterRa;
    private final RxClientConfig config;
    private final BooleanSupplier linkReady;
    private final Consumer<RxRelease> releaseListener;
    private final Consumer<RxNotification> notificationListener;
    private final ScheduledExecutorService deadlines;
    private final Object lock = new Object();
    private final Map<String, AfSession> sessions = new HashMap<>();
    private final Map<PendingKey, Pending> pending = new HashMap<>();
    private final Map<PendingKey, Long> completedAnswerIds = new HashMap<>();
    private int queuedCount;
    private boolean closed;

    public RxClient(
            RaCommandPort diameterRa,
            RxClientConfig config,
            BooleanSupplier linkReady,
            Consumer<RxRelease> releaseListener,
            Consumer<RxNotification> notificationListener) {
        this.diameterRa = Objects.requireNonNull(diameterRa, "diameterRa");
        this.config = Objects.requireNonNull(config, "config");
        this.linkReady = Objects.requireNonNull(linkReady, "linkReady");
        this.releaseListener = Objects.requireNonNull(releaseListener, "releaseListener");
        this.notificationListener = Objects.requireNonNull(notificationListener, "notificationListener");
        this.deadlines = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rx-deadline");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Send an initial AAR, or report a local/link failure through {@code callback}. */
    public void initial(
            String afSessionId,
            InetAddress ueAddress,
            List<DiameterAvp> mediaComponents,
            RxCallback callback) {
        Objects.requireNonNull(afSessionId, "afSessionId");
        Objects.requireNonNull(ueAddress, "ueAddress");
        Objects.requireNonNull(mediaComponents, "mediaComponents");
        Objects.requireNonNull(callback, "callback");
        String diameterSessionId = config.originHost() + ";rx;" + UUID.randomUUID();
        if (!config.enabled()) {
            notifyCallback(callback, result(afSessionId, diameterSessionId, RxRequestType.INITIAL,
                    RxOutcome.DISABLED, 0));
            return;
        }
        SendDiameterRequest request;
        try {
            request = RxCodec.aar(diameterSessionId, ueAddress, RxRequestType.INITIAL, mediaComponents,
                    config.pcrfDestinationHost(), config.pcrfDestinationRealm());
        } catch (RxProtocolException | RuntimeException ex) {
            LOG.warn("Rx initial AAR encoding failed afSession={}: {}", afSessionId, ex.toString());
            notifyCallback(callback, result(afSessionId, diameterSessionId, RxRequestType.INITIAL,
                    RxOutcome.PROTOCOL_ERROR, 0));
            return;
        }
        AfSession session = new AfSession(afSessionId, diameterSessionId, ueAddress);
        Pending operation = new Pending(session, RxRequestType.INITIAL, callback, request);
        List<Runnable> actions = new ArrayList<>();
        synchronized (lock) {
            if (closed) {
                actions.add(callbackAction(callback, result(session, RxRequestType.INITIAL, RxOutcome.CLOSED, 0)));
            } else if (sessions.containsKey(afSessionId)) {
                actions.add(callbackAction(callback, result(session, RxRequestType.INITIAL,
                        RxOutcome.SESSION_CLOSED, 0)));
            } else if (capacityLocked()) {
                actions.add(callbackAction(callback, result(session, RxRequestType.INITIAL,
                        RxOutcome.OVERLOAD, 0)));
            } else {
                sessions.put(afSessionId, session);
                pending.put(operation.key, operation);
                session.inFlightAar = operation.key;
                actions.add(() -> dispatch(operation));
            }
        }
        run(actions);
    }

    /** Queue/send an UPDATE AAR; no update is sent before the preceding AAA (TS 29.214 §4.4.2). */
    public void update(String afSessionId, List<DiameterAvp> mediaComponents, RxCallback callback) {
        Objects.requireNonNull(afSessionId, "afSessionId");
        Objects.requireNonNull(mediaComponents, "mediaComponents");
        Objects.requireNonNull(callback, "callback");
        List<Runnable> actions = new ArrayList<>();
        synchronized (lock) {
            AfSession session = sessions.get(afSessionId);
            if (closed) {
                actions.add(callbackAction(callback, result(afSessionId, null, RxRequestType.UPDATE,
                        RxOutcome.CLOSED, 0)));
            } else if (!config.enabled()) {
                actions.add(callbackAction(callback, result(session, afSessionId, RxRequestType.UPDATE,
                        RxOutcome.DISABLED, 0)));
            } else if (session == null) {
                actions.add(callbackAction(callback, result(afSessionId, null, RxRequestType.UPDATE,
                        RxOutcome.NOT_FOUND, 0)));
            } else if (session.broken || session.endRequested || !session.initialFinished) {
                if (session.inFlightAar != null && !session.broken && !session.endRequested) {
                    enqueueUpdateLocked(session, mediaComponents, callback, actions);
                } else {
                    actions.add(callbackAction(callback, result(session, RxRequestType.UPDATE,
                            RxOutcome.SESSION_CLOSED, 0)));
                }
            } else if (session.inFlightAar != null) {
                enqueueUpdateLocked(session, mediaComponents, callback, actions);
            } else {
                registerUpdateLocked(session, mediaComponents, callback, actions);
            }
        }
        run(actions);
    }

    /**
     * Terminate an AF session. STR is sent at most once and only after a successful initial AAA
     * (TS 29.214 §4.4.4). The callback reports STA or why STR could not be sent.
     */
    public void terminate(String afSessionId, RxCallback callback) {
        Objects.requireNonNull(afSessionId, "afSessionId");
        Objects.requireNonNull(callback, "callback");
        List<Runnable> actions = new ArrayList<>();
        synchronized (lock) {
            AfSession session = sessions.get(afSessionId);
            if (closed) {
                actions.add(callbackAction(callback, result(afSessionId, null, null, RxOutcome.CLOSED, 0)));
            } else if (session == null) {
                actions.add(callbackAction(callback, result(afSessionId, null, null, RxOutcome.NOT_FOUND, 0)));
            } else if (!config.enabled()) {
                actions.add(callbackAction(callback, result(session, null, RxOutcome.DISABLED, 0)));
            } else if (session.endRequested) {
                actions.add(callbackAction(callback, result(session, null,
                        RxOutcome.ALREADY_TERMINATING, 0)));
            } else {
                session.endRequested = true;
                session.terminationCallback = callback;
                drainUpdatesLocked(session, RxOutcome.SESSION_CLOSED, 0, actions);
                if (session.initialSucceeded) {
                    startStrLocked(session, actions);
                }
                // Otherwise finishPending handles the initial-AAA/end race.
            }
        }
        run(actions);
    }

    /** Current Diameter Session-Id for immutable listener/call-coordinator correlation. */
    public Optional<String> diameterSessionId(String afSessionId) {
        synchronized (lock) {
            AfSession session = sessions.get(afSessionId);
            return session == null ? Optional.empty() : Optional.of(session.diameterSessionId);
        }
    }

    /** Number of in-flight Diameter requests (queued, not-yet-sent updates are excluded). */
    public int pendingCount() {
        synchronized (lock) {
            return pending.size();
        }
    }

    /** Consume an RA answer; duplicate/late answers are ignored safely. */
    public void onAnswer(DiameterAnswerEvent event) {
        if (event == null || event.applicationId() != RxCodec.RX_APPLICATION_ID) {
            return;
        }
        PendingKey key = new PendingKey(event.sessionId(), event.commandCode());
        synchronized (lock) {
            if (!pending.containsKey(key) || duplicateAnswerLocked(key, event.endToEndId())) {
                return;
            }
        }
        try {
            RxCodec.RxAnswer answer = switch (event.commandCode()) {
                case RxCodec.AAA -> RxCodec.parseAaa(event);
                case RxCodec.STA -> RxCodec.parseSta(event);
                default -> null;
            };
            if (answer == null) {
                return;
            }
            finishAnswer(key, answer.successful() ? RxOutcome.SUCCESS : RxOutcome.REFUSED,
                    answer.resultCode(), event.endToEndId());
        } catch (RxProtocolException | RuntimeException ex) {
            LOG.warn("Rx answer validation failed session={} command={}: {}",
                    event.sessionId(), event.commandCode(), ex.toString());
            finishTransport(key, RxOutcome.PROTOCOL_ERROR, 0);
        }
    }

    /** Consume the RA timeout event. The local deadline uses the same idempotent completion path. */
    public void onTimeout(DiameterTimeoutEvent event) {
        if (event == null || event.applicationId() != RxCodec.RX_APPLICATION_ID) {
            return;
        }
        finishTransport(new PendingKey(event.sessionId(), event.commandCode()), RxOutcome.TIMEOUT, 0);
    }

    /** Handle PCRF ASR/RAR. ASA/RAA is attempted before the corresponding listener is invoked. */
    public void onRequest(DiameterRequestEvent event) {
        if (event == null || event.applicationId() != RxCodec.RX_APPLICATION_ID) {
            return;
        }
        if (event.commandCode() == RxCodec.ASR) {
            handleAsr(event);
        } else if (event.commandCode() == RxCodec.RAR) {
            handleRar(event);
        }
    }

    private void handleAsr(DiameterRequestEvent event) {
        RxCodec.RxAsr request;
        try {
            request = RxCodec.parseAsr(event);
        } catch (RxProtocolException | RuntimeException ex) {
            LOG.warn("Rx ASR refused session={}: {}", event.sessionId(), ex.toString());
            long result = ex instanceof RxProtocolException rx ? rx.diameterResultCode() : 5004L;
            sendAnswer(RxCodec.answer(RxCodec.ASA, event.sessionId(),
                    event.hopByHopId(), event.endToEndId(), result));
            return;
        }
        List<Runnable> aborted = abortSession(request.sessionId());
        boolean sent = sendAnswer(RxCodec.asa(request, RxCodec.DIAMETER_SUCCESS));
        run(aborted);
        notifyListener(releaseListener, new RxRelease(request.sessionId(), request.abortCause(), sent));
    }

    private void handleRar(DiameterRequestEvent event) {
        RxCodec.RxRar request;
        try {
            request = RxCodec.parseRar(event);
        } catch (RxProtocolException | RuntimeException ex) {
            LOG.warn("Rx RAR refused session={}: {}", event.sessionId(), ex.toString());
            long result = ex instanceof RxProtocolException rx ? rx.diameterResultCode() : 5004L;
            sendAnswer(RxCodec.answer(RxCodec.RAA, event.sessionId(),
                    event.hopByHopId(), event.endToEndId(), result));
            return;
        }
        boolean sent = sendAnswer(RxCodec.raa(request, RxCodec.DIAMETER_SUCCESS));
        notifyListener(notificationListener, new RxNotification(request.sessionId(),
                request.specificActions(), request.abortCause(), sent));
    }

    private boolean sendAnswer(SendDiameterAnswer answer) {
        try {
            diameterRa.sendCommand(answer);
            return true;
        } catch (RuntimeException ex) {
            LOG.error("Rx answer send failed session={} command={}: {}",
                    answer.sessionId(), answer.commandCode(), ex.toString(), ex);
            return false;
        }
    }

    private void dispatch(Pending operation) {
        if (!config.enabled()) {
            finishTransport(operation.key, RxOutcome.DISABLED, 0);
            return;
        }
        synchronized (lock) {
            if (closed) {
                // close() has already completed the continuation.
                return;
            }
        }
        if (!linkUp()) {
            finishTransport(operation.key, RxOutcome.LINK_DOWN, 0);
            return;
        }
        try {
            diameterRa.sendCommand(operation.request);
        } catch (RuntimeException ex) {
            LOG.error("Rx request send failed session={} command={}: {}",
                    operation.request.sessionId(), operation.request.commandCode(), ex.toString(), ex);
            finishTransport(operation.key, RxOutcome.SEND_FAILURE, 0);
            return;
        }
        boolean schedulingFailed = false;
        synchronized (lock) {
            if (pending.get(operation.key) == operation && !closed) {
                try {
                    operation.deadline = deadlines.schedule(
                            () -> finishTransport(operation.key, RxOutcome.TIMEOUT, 0),
                            config.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
                } catch (RuntimeException ex) {
                    schedulingFailed = true;
                    LOG.error("Rx deadline scheduling failed session={}: {}",
                            operation.request.sessionId(), ex.toString(), ex);
                }
            }
        }
        if (schedulingFailed) {
            finishTransport(operation.key, RxOutcome.SEND_FAILURE, 0);
        }
    }

    private boolean linkUp() {
        try {
            return linkReady.getAsBoolean();
        } catch (RuntimeException ex) {
            LOG.error("Rx link readiness check failed: {}", ex.toString(), ex);
            return false;
        }
    }

    private void finishAnswer(PendingKey key, RxOutcome outcome, long resultCode, long endToEndId) {
        finish(key, outcome, resultCode, true, endToEndId);
    }

    private void finishTransport(PendingKey key, RxOutcome outcome, long resultCode) {
        finish(key, outcome, resultCode, false, 0);
    }

    private void finish(PendingKey key, RxOutcome outcome, long resultCode,
                        boolean answered, long endToEndId) {
        List<Runnable> actions = new ArrayList<>();
        synchronized (lock) {
            Pending operation = pending.remove(key);
            if (operation == null || answered && duplicateAnswerLocked(key, endToEndId)) {
                if (operation != null) {
                    pending.put(key, operation);
                }
                return;
            }
            if (answered) {
                completedAnswerIds.put(key, endToEndId);
            }
            cancelDeadline(operation);
            AfSession session = operation.session;
            if (operation.request.commandCode() == RxCodec.STR) {
                finishStrLocked(session, operation, outcome, resultCode, actions);
            } else {
                finishAarLocked(session, operation, outcome, resultCode, actions);
            }
        }
        run(actions);
    }

    private void finishAarLocked(AfSession session, Pending operation, RxOutcome outcome,
                                 long resultCode, List<Runnable> actions) {
        if (session.inFlightAar != null && session.inFlightAar.equals(operation.key)) {
            session.inFlightAar = null;
        }
        boolean acknowledged = outcome == RxOutcome.SUCCESS || outcome == RxOutcome.REFUSED;
        boolean initial = operation.requestType == RxRequestType.INITIAL;
        if (initial) {
            session.initialFinished = true;
            session.initialSucceeded = outcome == RxOutcome.SUCCESS;
            if (!session.initialSucceeded) {
                session.broken = true;
            }
        } else if (!acknowledged) {
            // Timeout/malformed answer is not the acknowledgement required by §4.4.2.
            session.broken = true;
        }
        actions.add(callbackAction(operation.callback,
                result(session, operation.requestType, outcome, resultCode)));

        if (initial && !session.initialSucceeded) {
            drainUpdatesLocked(session, RxOutcome.SESSION_CLOSED, resultCode, actions);
            RxCallback termination = session.terminationCallback;
            if (termination != null) {
                session.terminationCallback = null;
                actions.add(callbackAction(termination, result(session, null, outcome, resultCode)));
            }
            removeSessionLocked(session);
            return;
        }
        if (!initial && session.broken) {
            drainUpdatesLocked(session, RxOutcome.SESSION_CLOSED, resultCode, actions);
        }
        if (session.endRequested) {
            if (session.initialSucceeded) {
                startStrLocked(session, actions);
            }
        } else if (!session.broken && acknowledged) {
            sendNextUpdateLocked(session, actions);
        }
    }

    private void finishStrLocked(AfSession session, Pending operation, RxOutcome outcome,
                                 long resultCode, List<Runnable> actions) {
        PendingKey aarKey = session.inFlightAar;
        if (aarKey != null) {
            Pending aar = pending.remove(aarKey);
            if (aar != null) {
                cancelDeadline(aar);
                actions.add(callbackAction(aar.callback,
                        result(session, aar.requestType, RxOutcome.SESSION_CLOSED, resultCode)));
            }
            session.inFlightAar = null;
        }
        drainUpdatesLocked(session, RxOutcome.SESSION_CLOSED, resultCode, actions);
        RxCallback termination = session.terminationCallback;
        session.terminationCallback = null;
        if (termination != null) {
            actions.add(callbackAction(termination, result(session, null, outcome, resultCode)));
        } else {
            actions.add(callbackAction(operation.callback, result(session, null, outcome, resultCode)));
        }
        removeSessionLocked(session);
    }

    private void registerUpdateLocked(AfSession session, List<DiameterAvp> components,
                                      RxCallback callback, List<Runnable> actions) {
        SendDiameterRequest request;
        try {
            request = RxCodec.aar(session.diameterSessionId, session.ueAddress, RxRequestType.UPDATE,
                    components, config.pcrfDestinationHost(), config.pcrfDestinationRealm());
        } catch (RxProtocolException | RuntimeException ex) {
            LOG.warn("Rx update AAR encoding failed afSession={}: {}", session.afSessionId, ex.toString());
            actions.add(callbackAction(callback, result(session, RxRequestType.UPDATE,
                    RxOutcome.PROTOCOL_ERROR, 0)));
            return;
        }
        if (capacityLocked()) {
            actions.add(callbackAction(callback, result(session, RxRequestType.UPDATE,
                    RxOutcome.OVERLOAD, 0)));
            return;
        }
        Pending operation = new Pending(session, RxRequestType.UPDATE, callback, request);
        pending.put(operation.key, operation);
        session.inFlightAar = operation.key;
        actions.add(() -> dispatch(operation));
    }

    private void enqueueUpdateLocked(AfSession session, List<DiameterAvp> components,
                                     RxCallback callback, List<Runnable> actions) {
        if (capacityLocked()) {
            actions.add(callbackAction(callback, result(session, RxRequestType.UPDATE,
                    RxOutcome.OVERLOAD, 0)));
            return;
        }
        session.updates.addLast(new QueuedUpdate(List.copyOf(components), callback));
        queuedCount++;
    }

    private void sendNextUpdateLocked(AfSession session, List<Runnable> actions) {
        while (!session.updates.isEmpty() && !session.broken && !session.endRequested
                && session.inFlightAar == null) {
            QueuedUpdate next = session.updates.removeFirst();
            queuedCount--;
            registerUpdateLocked(session, next.mediaComponents, next.callback, actions);
            // A malformed local update completes its own callback; continue with the next queued one.
        }
    }

    private void drainUpdatesLocked(AfSession session, RxOutcome outcome, long resultCode,
                                    List<Runnable> actions) {
        QueuedUpdate update;
        while ((update = session.updates.pollFirst()) != null) {
            queuedCount--;
            actions.add(callbackAction(update.callback,
                    result(session, RxRequestType.UPDATE, outcome, resultCode)));
        }
    }

    private void startStrLocked(AfSession session, List<Runnable> actions) {
        if (session.strStarted) {
            return;
        }
        if (capacityLocked()) {
            session.strStarted = true;
            session.broken = true;
            RxCallback callback = session.terminationCallback;
            session.terminationCallback = null;
            if (callback != null) {
                actions.add(callbackAction(callback, result(session, null, RxOutcome.OVERLOAD, 0)));
            }
            if (session.inFlightAar == null) {
                removeSessionLocked(session);
            }
            return;
        }
        try {
            SendDiameterRequest request = RxCodec.str(session.diameterSessionId,
                    config.pcrfDestinationHost(), config.pcrfDestinationRealm());
            Pending operation = new Pending(session, null, session.terminationCallback, request);
            session.strStarted = true;
            pending.put(operation.key, operation);
            actions.add(() -> dispatch(operation));
        } catch (RxProtocolException | RuntimeException ex) {
            session.strStarted = true;
            session.broken = true;
            LOG.warn("Rx STR encoding failed session={}: {}", session.diameterSessionId, ex.toString());
            RxCallback callback = session.terminationCallback;
            session.terminationCallback = null;
            if (callback != null) {
                actions.add(callbackAction(callback, result(session, null, RxOutcome.PROTOCOL_ERROR, 0)));
            }
            if (session.inFlightAar == null) {
                removeSessionLocked(session);
            }
        }
    }

    private List<Runnable> abortSession(String diameterSessionId) {
        List<Runnable> actions = new ArrayList<>();
        synchronized (lock) {
            AfSession found = null;
            for (AfSession session : sessions.values()) {
                if (session.diameterSessionId.equals(diameterSessionId)) {
                    found = session;
                    break;
                }
            }
            if (found == null) {
                return actions;
            }
            if (found.inFlightAar != null) {
                Pending operation = pending.remove(found.inFlightAar);
                if (operation != null) {
                    cancelDeadline(operation);
                    actions.add(callbackAction(operation.callback,
                            result(found, operation.requestType, RxOutcome.ABORTED, 0)));
                }
                found.inFlightAar = null;
            }
            PendingKey strKey = new PendingKey(diameterSessionId, RxCodec.STR);
            Pending str = pending.remove(strKey);
            if (str != null) {
                cancelDeadline(str);
            }
            drainUpdatesLocked(found, RxOutcome.ABORTED, 0, actions);
            if (found.terminationCallback != null) {
                actions.add(callbackAction(found.terminationCallback,
                        result(found, null, RxOutcome.ABORTED, 0)));
                found.terminationCallback = null;
            }
            found.broken = true;
            found.endRequested = true;
            removeSessionLocked(found);
        }
        return actions;
    }

    private boolean duplicateAnswerLocked(PendingKey key, long endToEndId) {
        Long previous = completedAnswerIds.get(key);
        return previous != null && previous == endToEndId;
    }

    private void removeSessionLocked(AfSession session) {
        sessions.remove(session.afSessionId, session);
        completedAnswerIds.remove(new PendingKey(session.diameterSessionId, RxCodec.AAR));
        completedAnswerIds.remove(new PendingKey(session.diameterSessionId, RxCodec.STR));
    }

    private boolean capacityLocked() {
        return pending.size() + queuedCount >= config.maxPending();
    }

    private static void cancelDeadline(Pending operation) {
        ScheduledFuture<?> deadline = operation.deadline;
        if (deadline != null) {
            deadline.cancel(false);
        }
    }

    private Runnable callbackAction(RxCallback callback, RxResult result) {
        return () -> notifyCallback(callback, result);
    }

    private static void notifyCallback(RxCallback callback, RxResult result) {
        if (callback == null) {
            return;
        }
        try {
            callback.onResult(result);
        } catch (RuntimeException ex) {
            LOG.error("Rx continuation failed afSession={} session={}: {}",
                    result.afSessionId(), result.diameterSessionId(), ex.toString(), ex);
        }
    }

    private static <T> void notifyListener(Consumer<T> listener, T value) {
        try {
            listener.accept(value);
        } catch (RuntimeException ex) {
            LOG.error("Rx event listener failed: {}", ex.toString(), ex);
        }
    }

    private RxResult result(AfSession session, RxRequestType type, RxOutcome outcome, long code) {
        return result(session.afSessionId, session.diameterSessionId, type, outcome, code);
    }

    private RxResult result(AfSession session, String afSessionId,
                            RxRequestType type, RxOutcome outcome, long code) {
        return result(afSessionId, session == null ? null : session.diameterSessionId, type, outcome, code);
    }

    private RxResult result(String afSessionId, String diameterSessionId,
                            RxRequestType type, RxOutcome outcome, long code) {
        return new RxResult(afSessionId, diameterSessionId, type, outcome, code, config.noAnswerPolicy());
    }

    private static void run(List<Runnable> actions) {
        for (Runnable action : actions) {
            action.run();
        }
    }

    /** Fail all continuations visibly and stop the daemon deadline executor without awaiting it. */
    @Override
    public void close() {
        List<Runnable> actions = new ArrayList<>();
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            for (Pending operation : pending.values()) {
                cancelDeadline(operation);
                actions.add(callbackAction(operation.callback,
                        result(operation.session, operation.requestType, RxOutcome.CLOSED, 0)));
                if (operation.request.commandCode() == RxCodec.STR) {
                    operation.session.terminationCallback = null;
                }
            }
            pending.clear();
            for (AfSession session : sessions.values()) {
                drainUpdatesLocked(session, RxOutcome.CLOSED, 0, actions);
                if (session.terminationCallback != null) {
                    actions.add(callbackAction(session.terminationCallback,
                            result(session, null, RxOutcome.CLOSED, 0)));
                    session.terminationCallback = null;
                }
            }
            sessions.clear();
            completedAnswerIds.clear();
        }
        deadlines.shutdownNow();
        run(actions);
    }
}
