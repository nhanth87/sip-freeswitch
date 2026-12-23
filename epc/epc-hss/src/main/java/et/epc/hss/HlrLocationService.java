package et.epc.hss;

import et.epc.api.Imsi;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * HLR location management (TS 29.002 §8.1.2 MAP_UPDATE_LOCATION, §8.1.7
 * MAP_UPDATE_GPRS_LOCATION, §8.1.6 MAP_PURGE_MS, §8.1.3 MAP_CANCEL_LOCATION),
 * on the subscriber data of {@code epc-hss} (one database with the HSS).
 *
 * <p>Transport-free: it decides, in the order of TS 29.002 §19.1.1/§19.1.2,
 * what the HLR does; {@code HlrSbb} executes the plan on the MAP dialogue.</p>
 *
 * <p>Location is stored per domain ({@code vlr_number}/{@code msc_number} or
 * {@code sgsn_number}/{@code sgsn_address}) and is separate from the S6a
 * {@code serving_mme_host}.</p>
 */
public final class HlrLocationService {

    /** MAP error codes of TS 29.002 §17.6.1 (MAP-Errors); 0 = no error. */
    public static final long ERR_UNKNOWN_SUBSCRIBER = 1;
    public static final long ERR_UNIDENTIFIED_SUBSCRIBER = 5;
    public static final long ERR_ROAMING_NOT_ALLOWED = 8;
    public static final long ERR_SYSTEM_FAILURE = 34;
    public static final long ERR_DATA_MISSING = 35;
    public static final long ERR_UNEXPECTED_DATA_VALUE = 36;

    /** Maximum entries of one InsertSubscriberData argument (TS 29.002 Annex C.3.1 segmentation). */
    public static final int MAX_ITEMS_PER_ISD = 8;

    private static final Logger LOG = LogManager.getLogger(HlrLocationService.class);

    public enum Domain { CS, PS }

    /** TS 29.002 {@code CancellationType} (§17.1): updateProcedure, subscriptionWithdraw, initialAttachProcedure. */
    public enum CancelType {
        UPDATE_PROCEDURE, SUBSCRIPTION_WITHDRAW, INITIAL_ATTACH_PROCEDURE
    }

    /**
     * One location update request as received by the HLR (TS 29.002 §8.1.2/§8.1.7).
     * Service addresses are E.164 digits; {@code sgsnAddress} is the GSN address text.
     */
    public record UpdateRequest(Domain domain, Imsi imsi, String vlrNumber, String mscNumber,
                                String sgsnNumber, String sgsnAddress,
                                boolean skipSubscriberDataUpdate, long mapVersion) {

        public UpdateRequest {
            Objects.requireNonNull(domain, "domain");
            Objects.requireNonNull(imsi, "imsi");
        }
    }

    /** A CancelLocation the HLR must start towards the previous serving node. */
    public record Cancel(String peer, Domain domain) {}

    /** What the HLR does for one update: an error, or cancels then ISD segments. */
    public record UpdatePlan(long mapError, List<Cancel> cancels,
                             List<HlrSubscriberData> isdSegments) {

        static UpdatePlan error(long code) {
            return new UpdatePlan(code, List.of(), List.of());
        }

        public boolean failed() {
            return mapError != 0;
        }
    }

    /** PurgeMS answer: an error, or the Freeze TMSI / Freeze P-TMSI parameters (TS 29.002 §8.1.6). */
    public record PurgePlan(long mapError, boolean freezeTmsi, boolean freezePTmsi) {

        static PurgePlan error(long code) {
            return new PurgePlan(code, false, false);
        }

        public boolean failed() {
            return mapError != 0;
        }
    }

    /** Outcome of a HLR-initiated push: sent, or not sent with the reason. */
    public record PushResult(boolean sent, String reason) {

        public static PushResult sent(String what) {
            return new PushResult(true, what);
        }

        public static PushResult notSent(String reason) {
            return new PushResult(false, reason);
        }
    }

    /**
     * Transport seam for HLR-initiated MAP operations. Implemented by the SBB on
     * the ra-jss7 MAP dialogue; tests record the commands.
     */
    @FunctionalInterface
    public interface MapSender {
        PushResult cancelLocation(Imsi imsi, String peer, Domain domain, CancelType type, long mapVersion);
    }

    /**
     * In-flight UpdateLocation/UpdateGprsLocation waiting for InsertSubscriberData
     * responses (the dialog is identified by ra-jss7's dialog id; ISD responses
     * arrive as separate SLEE events).
     */
    public record PendingUpdate(Domain domain, Imsi imsi, String vlrNumber, String mscNumber,
                                String sgsnNumber, String sgsnAddress, long updateInvokeId,
                                Set<Long> isdInvokeIds) {

        public PendingUpdate {
            isdInvokeIds = Set.copyOf(isdInvokeIds);
        }

        public UpdateRequest request() {
            return new UpdateRequest(domain, imsi, vlrNumber, mscNumber, sgsnNumber, sgsnAddress,
                    false, 0);
        }

        public PendingUpdate answered(long invokeId) {
            Set<Long> left = new LinkedHashSet<>(isdInvokeIds);
            left.remove(invokeId);
            return new PendingUpdate(domain, imsi, vlrNumber, mscNumber, sgsnNumber, sgsnAddress,
                    updateInvokeId, left);
        }

        public boolean complete() {
            return isdInvokeIds.isEmpty();
        }
    }

    private final HssRepository repo;
    private final HlrRepository hlr;
    private final String hlrNumber;
    private final Map<String, PendingUpdate> pending = new ConcurrentHashMap<>();

    public HlrLocationService(HssRepository repo, HlrRepository hlr, String hlrNumber) {
        this.repo = Objects.requireNonNull(repo, "repo");
        this.hlr = Objects.requireNonNull(hlr, "hlr");
        this.hlrNumber = hlrNumber == null ? "" : hlrNumber.trim();
    }

    /** This HLR's own E.164 number, sent in UpdateLocationRes (TS 29.002 §8.1.2.3: mandatory on success). */
    public String hlrNumber() {
        return hlrNumber;
    }

    /**
     * TS 29.002 §19.1.1.5 (figure 19.1.1/13) and §19.1.1.4: check the subscriber,
     * decide the cancellation of the previous serving node (§19.1.2), and build
     * the InsertSubscriberData segments.
     */
    public UpdatePlan update(UpdateRequest req) {
        SubscriberRecord rec = repo.find(req.imsi()).orElse(null);
        if (rec == null || !rec.profile().enabled()) {
            return UpdatePlan.error(ERR_UNKNOWN_SUBSCRIBER);
        }
        HlrRepository.Subscription sub = hlr.subscription(req.imsi());
        if (!sub.roamingAllowed()) {
            return UpdatePlan.error(ERR_ROAMING_NOT_ALLOWED);
        }
        HlrRepository.Location loc = hlr.location(req.imsi());
        List<Cancel> cancels = new ArrayList<>(1);
        if (req.domain() == Domain.CS) {
            addCancel(cancels, loc.vlrNumber(), req.vlrNumber(), Domain.CS);
        } else {
            addCancel(cancels, loc.sgsnNumber(), req.sgsnNumber(), Domain.PS);
        }
        List<HlrSubscriberData> segments = List.of();
        if (!req.skipSubscriberDataUpdate()) {
            HlrSubscriberData data;
            if (req.domain() == Domain.PS) {
                List<HlrRepository.ApnMapData> apns = hlr.apnMapData(req.imsi());
                for (HlrRepository.ApnMapData a : apns) {
                    // No silent skip: an absent encoding is a warning, an invalid one an error.
                    for (HlrSubscriberData.MapEncodingProblem p : HlrSubscriberData.mapEncodingProblems(a)) {
                        if (p.invalid()) {
                            LOG.error("[HLR] APN {} {} is invalid; not sent in ISD", p.apn(), p.reason());
                        } else {
                            LOG.warn("[HLR] APN {} {} is absent; not sent in ISD", p.apn(), p.reason());
                        }
                    }
                }
                data = HlrSubscriberData.from(rec, sub, apns, true);
            } else {
                data = HlrSubscriberData.from(rec, sub, List.of(), false);
            }
            segments = data.segments(MAX_ITEMS_PER_ISD);
        }
        return new UpdatePlan(0, List.copyOf(cancels), segments);
    }

    private static void addCancel(List<Cancel> cancels, String stored, String received, Domain domain) {
        if (stored != null && !stored.isBlank() && !stored.equals(received)) {
            cancels.add(new Cancel(stored, domain));
        }
    }

    /** Persist the new serving node after the VLR/SGSN accepted the subscriber data. */
    public void commit(UpdateRequest req) {
        if (req.domain() == Domain.CS) {
            hlr.setVlrLocation(req.imsi(), req.vlrNumber(), req.mscNumber());
        } else {
            hlr.setSgsnLocation(req.imsi(), req.sgsnNumber(), req.sgsnAddress());
        }
    }

    /**
     * TS 29.002 §8.1.6: the Freeze TMSI / Freeze P-TMSI parameters are present
     * only when the received number matches the stored one.
     */
    public PurgePlan purge(Imsi imsi, String vlrNumber, String sgsnNumber) {
        SubscriberRecord rec = repo.find(imsi).orElse(null);
        if (rec == null || !rec.profile().enabled()) {
            return PurgePlan.error(ERR_UNKNOWN_SUBSCRIBER);
        }
        if ((vlrNumber == null || vlrNumber.isBlank()) && (sgsnNumber == null || sgsnNumber.isBlank())) {
            return PurgePlan.error(ERR_UNEXPECTED_DATA_VALUE);
        }
        HlrRepository.Location loc = hlr.location(imsi);
        boolean freezeTmsi = vlrNumber != null && vlrNumber.equals(loc.vlrNumber());
        boolean freezePTmsi = sgsnNumber != null && sgsnNumber.equals(loc.sgsnNumber());
        repo.setPurged(imsi, true);
        return new PurgePlan(0, freezeTmsi, freezePTmsi);
    }

    /**
     * CancelLocation to one specific previous serving node (TS 29.002 §19.1.2:
     * the previous VLR on a CS update, the previous SGSN on a PS update — never
     * both domains). Coordinator fix turn 9: the update flow used to call
     * {@link #pushCancelLocation}, which would also have cancelled the other
     * domain's serving node.
     */
    public PushResult pushCancelTo(Imsi imsi, String peer, Domain domain, CancelType type,
                                   long mapVersion, MapSender sender) {
        if (peer == null || peer.isBlank()) {
            return PushResult.notSent("no peer address");
        }
        if (sender == null) {
            return PushResult.notSent("no MAP sender");
        }
        PushResult result = sender.cancelLocation(imsi, peer, domain, type, mapVersion);
        if (result != null && result.sent()) {
            return PushResult.sent("sent " + domain + " " + peer);
        }
        return PushResult.notSent(domain + " " + peer
                + (result == null || result.reason() == null ? "" : " (" + result.reason() + ")"));
    }

    /**
     * HLR-initiated CancelLocation (TS 29.002 §8.1.3) when the subscriber is
     * suspended, deleted, or gets another SIM. Sends to the stored VLR and/or
     * SGSN and reports whether anything was sent, with the reason.
     *
     * @param sender MAP transport seam; {@code null} = nothing sent
     */
    public PushResult pushCancelLocation(Imsi imsi, CancelType type, long mapVersion, MapSender sender) {
        if (repo.find(imsi).isEmpty()) {
            return PushResult.notSent("unknown subscriber");
        }
        HlrRepository.Location loc = hlr.location(imsi);
        boolean hasCs = loc.vlrNumber() != null && !loc.vlrNumber().isBlank();
        boolean hasPs = loc.sgsnNumber() != null && !loc.sgsnNumber().isBlank();
        if (!hasCs && !hasPs) {
            return PushResult.notSent("no stored VLR or SGSN");
        }
        if (sender == null) {
            return PushResult.notSent("no MAP sender");
        }
        List<String> sent = new ArrayList<>(2);
        List<String> failed = new ArrayList<>(2);
        if (hasCs) {
            collect(sent, failed, sender.cancelLocation(imsi, loc.vlrNumber(), Domain.CS, type, mapVersion),
                    "VLR " + loc.vlrNumber());
        }
        if (hasPs) {
            collect(sent, failed, sender.cancelLocation(imsi, loc.sgsnNumber(), Domain.PS, type, mapVersion),
                    "SGSN " + loc.sgsnNumber());
        }
        if (sent.isEmpty()) {
            return PushResult.notSent(failed.isEmpty() ? "not sent" : "not sent: " + String.join("; ", failed));
        }
        String reason = "sent " + String.join(", ", sent)
                + (failed.isEmpty() ? "" : "; not sent: " + String.join("; ", failed));
        return PushResult.sent(reason);
    }

    private static void collect(List<String> sent, List<String> failed, PushResult result, String what) {
        if (result != null && result.sent()) {
            sent.add(what);
        } else {
            failed.add(what + (result == null || result.reason() == null ? "" : " (" + result.reason() + ")"));
        }
    }

    // ------------------------------------------------------------ pending ISD state

    public void pending(String dialogId, PendingUpdate update) {
        pending.put(dialogId, update);
    }

    public PendingUpdate pending(String dialogId) {
        return pending.get(dialogId);
    }

    public PendingUpdate removePending(String dialogId) {
        return pending.remove(dialogId);
    }

    public int pendingCount() {
        return pending.size();
    }
}
