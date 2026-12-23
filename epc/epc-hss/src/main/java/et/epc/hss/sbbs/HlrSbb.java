package et.epc.hss.sbbs;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.ra.jss7.command.Ss7Command;
import com.microjainslee.ra.jss7.event.Ss7MapEvent;
import et.epc.api.Imsi;
import et.epc.hss.HlrAuthService;
import et.epc.hss.HlrLocationService;
import et.epc.hss.HlrLocationService.Domain;
import et.epc.hss.HlrLocationService.PendingUpdate;
import et.epc.hss.HlrLocationService.PurgePlan;
import et.epc.hss.HlrLocationService.UpdatePlan;
import et.epc.hss.HlrLocationService.UpdateRequest;
import et.epc.hss.HlrSubscriberData;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.restcomm.protocols.ss7.map.api.MAPMessage;
import org.restcomm.protocols.ss7.map.api.primitives.IMSI;
import org.restcomm.protocols.ss7.map.api.primitives.ISDNAddressString;
import org.restcomm.protocols.ss7.map.api.service.mobility.authentication.ReSynchronisationInfo;
import org.restcomm.protocols.ss7.map.api.service.mobility.authentication.SendAuthenticationInfoRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.CancelLocationResponse;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.PurgeMSRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.UpdateGprsLocationRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.UpdateLocationRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.InsertSubscriberDataResponse;

/**
 * HLR/AuC MAP face: answers SendAuthenticationInfo from VLR/SGSN (TS 29.002 §8.5.2) and
 * performs location management — UpdateLocation (§8.1.2), UpdateGprsLocation (§8.1.7),
 * PurgeMS (§8.1.6) and the HLR-initiated CancelLocation (§8.1.3) — on the same Postgres
 * subscriber database as the HSS. Vector generation lives in {@link HlrAuthService};
 * location decisions live in {@link HlrLocationService}.
 */
@SbbAnnotation(name = HlrSbb.SBB_NAME, vendor = "et.epc", version = "1.0")
public class HlrSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(HlrSbb.class);

    /** Annotation name; the {@code mapEventToSbb} target in {@code HssApp}. */
    public static final String SBB_NAME = "HlrSbb";
    /** {@code Ss7RaEndpoint.getRaName()} default. */
    public static final String SS7_RA = "ra-jss7";

    private final HlrAuthService auc;
    private final HlrLocationService location;

    @InjectRa(name = SS7_RA)
    private volatile RaCommandPort ss7Ra;

    /**
     * No no-arg constructor on purpose: the container auto-deploys every APT-indexed SBB it can
     * instantiate under its annotation name, and {@code ensureMappedSbbAttached} looks that
     * entity up <em>before</em> the {@code registerSbbType} factory. An auto-deployed instance
     * with no services would then answer every request with a MAP error. Pinned by
     * {@code HssAppTest}.
     */
    public HlrSbb(HlrAuthService auc, HlrLocationService location) {
        this.auc = auc;
        this.location = location;
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (event instanceof Ss7MapEvent.Service svc) {
            MAPMessage message = svc.message();
            if (message instanceof SendAuthenticationInfoRequest sai) {
                // H-R2: every request path answers. A repository/JDBC failure inside the AuC must
                // still return a MAP error (TS 29.002 §8.5.2 systemFailure) and close the TCAP
                // dialog (MapReturnError does), never leave the VLR waiting for its own timer.
                try {
                    onSendAuthenticationInfo(svc.dialogId(), sai);
                } catch (RuntimeException | LinkageError failed) {
                    LOG.warn("[HLR] SAI dialog={} imsi=***{} failed: {}", svc.dialogId(),
                            imsiSuffix(sai.getImsi()), failed.getClass().getName());
                    sendErrorQuietly(svc.dialogId(), sai.getInvokeId(), HlrAuthService.ERR_SYSTEM_FAILURE);
                }
                return;
            }
            if (message instanceof UpdateLocationRequest req) {
                onUpdateLocation(svc.dialogId(), req);
                return;
            }
            if (message instanceof UpdateGprsLocationRequest req) {
                onUpdateGprsLocation(svc.dialogId(), req);
                return;
            }
            if (message instanceof PurgeMSRequest req) {
                onPurgeMs(svc.dialogId(), req);
                return;
            }
            if (message instanceof InsertSubscriberDataResponse rsp) {
                onInsertSubscriberDataResponse(svc.dialogId(), rsp);
                return;
            }
            if (message instanceof CancelLocationResponse rsp) {
                closeCancelLocationDialog(rsp);
                return;
            }
            return;
        }
        if (event instanceof Ss7MapEvent.Error error) {
            onMapError(error);
            return;
        }
        if (event instanceof Ss7MapEvent.Dialog dialog) {
            onDialogEvent(dialog);
        }
    }

    // ---------------------------------------------------------------- SAI (existing)

    /** Last 4 IMSI digits for logs; never Ki/OPc/vectors. */
    private static String imsiSuffix(IMSI imsi) {
        try {
            if (imsi == null || imsi.getData() == null) {
                return "unknown";
            }
            return suffix(imsi.getData().trim());
        } catch (RuntimeException unreadable) {
            return "unknown";
        }
    }

    /** Last 4 IMSI digits for logs; never Ki/OPc/vectors. */
    private static String suffix(String digits) {
        if (digits == null) {
            return "unknown";
        }
        return digits.length() <= 4 ? "****" : digits.substring(digits.length() - 4);
    }

    void onSendAuthenticationInfo(String dialogId, SendAuthenticationInfoRequest req) {
        if (auc == null || req.getImsi() == null) {
            send(new Ss7Command.MapReturnError(dialogId, req.getInvokeId(), HlrAuthService.ERR_UNEXPECTED_DATA_VALUE));
            return;
        }
        ReSynchronisationInfo resync = req.getReSynchronisationInfo();
        HlrAuthService.Answer answer = auc.sendAuthenticationInfo(
                new Imsi(req.getImsi().getData()),
                req.getNumberOfRequestedVectors(),
                (int) req.getMapProtocolVersion(),
                resync == null ? null : resync.getRand(),
                resync == null ? null : resync.getAuts());
        if (answer.mapError() != null) {
            send(new Ss7Command.MapReturnError(dialogId, req.getInvokeId(), answer.mapError()));
            return;
        }
        List<Ss7Command.AuthQuintuplet> q = answer.quintuplets().stream()
                .map(v -> new Ss7Command.AuthQuintuplet(v.rand(), v.xres(), v.ck(), v.ik(), v.autn()))
                .toList();
        List<Ss7Command.AuthTriplet> t = answer.triplets().stream()
                .map(v -> new Ss7Command.AuthTriplet(v.rand(), v.sres(), v.kc()))
                .toList();
        send(new Ss7Command.MapSendAuthenticationInfoResponse(dialogId, req.getInvokeId(), q, t));
        LOG.debug("[HLR] SAI dialog={} vectors={}", dialogId, q.isEmpty() ? t.size() : q.size());
    }

    // ---------------------------------------------------------------- location management

    /**
     * TS 29.002 §19.1.1.5 (Update_Location_HLR): check subscriber → cancel previous VLR
     * (§19.1.2) → InsertSubscriberData → UpdateLocation response with the HLR number.
     */
    void onUpdateLocation(String dialogId, UpdateLocationRequest req) {
        UpdateRequest update = new UpdateRequest(Domain.CS, imsi(req.getImsi()),
                address(req.getVlrNumber()), address(req.getMscNumber()), null, null,
                req.getSkipSubscriberDataUpdate(), req.getMapProtocolVersion());
        handleUpdate(dialogId, req.getInvokeId(), update, req);
    }

    /** TS 29.002 §19.1.1.5 (Update_GPRS_Location_HLR) for an SGSN. */
    void onUpdateGprsLocation(String dialogId, UpdateGprsLocationRequest req) {
        UpdateRequest update = new UpdateRequest(Domain.PS, imsi(req.getImsi()),
                null, null, address(req.getSgsnNumber()), gsnAddress(req.getSgsnAddress()),
                req.getSkipSubscriberDataUpdate(), mapVersion(req));
        handleUpdate(dialogId, req.getInvokeId(), update, req);
    }

    /** MAP version of the dialogue (1..3); MAP v3 when the application context is not readable. */
    static long mapVersion(MAPMessage message) {
        try {
            var dialog = message.getMAPDialog();
            var ac = dialog == null ? null : dialog.getApplicationContext();
            if (ac != null && ac.getApplicationContextVersion() != null) {
                return ac.getApplicationContextVersion().getVersion();
            }
        } catch (RuntimeException unreadable) {
            LOG.debug("[HLR] MAP version not readable: {}", unreadable.toString());
        }
        return 3;
    }

    private void handleUpdate(String dialogId, long invokeId, UpdateRequest update, MAPMessage request) {
        try {
            if (update.imsi() == null || (update.domain() == Domain.CS
                    ? update.vlrNumber() == null : update.sgsnNumber() == null)) {
                sendError(dialogId, invokeId, HlrLocationService.ERR_UNEXPECTED_DATA_VALUE);
                return;
            }
            UpdatePlan plan = location.update(update);
            if (plan.failed()) {
                sendError(dialogId, invokeId, plan.mapError());
                return;
            }
            if (location.hlrNumber().isBlank()) {
                LOG.error("[HLR] hss.ss7.hlr-number is not configured; UpdateLocation answered systemFailure");
                sendError(dialogId, invokeId, HlrLocationService.ERR_SYSTEM_FAILURE);
                return;
            }
            HlrMapDialog map = HlrMapDialog.of(request);
            for (HlrLocationService.Cancel cancel : plan.cancels()) {
                HlrLocationService.PushResult pushed = location.pushCancelTo(
                        update.imsi(), cancel.peer(), cancel.domain(),
                        HlrLocationService.CancelType.UPDATE_PROCEDURE, update.mapVersion(),
                        map::cancelLocation);
                if (!pushed.sent()) {
                    LOG.warn("[HLR] CancelLocation to {} not sent: {}", cancel.peer(), pushed.reason());
                }
            }
            if (plan.isdSegments().isEmpty()) {
                location.commit(update);
                answerUpdate(map, update.domain(), invokeId);
                return;
            }
            List<Long> isdInvokeIds = new ArrayList<>(plan.isdSegments().size());
            boolean firstSegment = true;
            for (HlrSubscriberData segment : plan.isdSegments()) {
                isdInvokeIds.add(map.insertSubscriberData(segment, update.domain(), firstSegment));
                firstSegment = false;
            }
            location.pending(dialogId, new PendingUpdate(update.domain(), update.imsi(),
                    update.vlrNumber(), update.mscNumber(), update.sgsnNumber(), update.sgsnAddress(),
                    invokeId, new LinkedHashSet<>(isdInvokeIds)));
        } catch (RuntimeException | LinkageError failed) {
            LOG.error("[HLR] update dialog={} imsi=***{} failed", dialogId,
                    suffix(update.imsi() == null ? null : update.imsi().digits()), failed);
            location.removePending(dialogId);
            sendErrorQuietly(dialogId, invokeId, HlrLocationService.ERR_SYSTEM_FAILURE);
        }
    }

    private void answerUpdate(HlrMapDialog map, Domain domain, long invokeId) {
        if (domain == Domain.PS) {
            map.updateGprsLocationResponse(invokeId, location.hlrNumber());
        } else {
            map.updateLocationResponse(invokeId, location.hlrNumber());
        }
    }

    /** All InsertSubscriberData invokes acknowledged → UpdateLocation response (§19.1.1.5). */
    void onInsertSubscriberDataResponse(String dialogId, InsertSubscriberDataResponse rsp) {
        PendingUpdate pending = location.pending(dialogId);
        if (pending == null || !pending.isdInvokeIds().contains(rsp.getInvokeId())) {
            return;
        }
        PendingUpdate next = pending.answered(rsp.getInvokeId());
        if (!next.complete()) {
            location.pending(dialogId, next);
            return;
        }
        if ((rsp.getTeleserviceList() != null && !rsp.getTeleserviceList().isEmpty())
                || (rsp.getBearerServiceList() != null && !rsp.getBearerServiceList().isEmpty())) {
            // TS 29.002 §19.5.1 Replace_Service: the peer does not support some services.
            // No replacement service data exists in the HSS model; the subscription is kept.
            LOG.info("[HLR] peer does not support teleservices={} bearerServices={}",
                    rsp.getTeleserviceList(), rsp.getBearerServiceList());
        }
        location.removePending(dialogId);
        try {
            location.commit(next.request());
            answerUpdate(HlrMapDialog.of(rsp), next.domain(), next.updateInvokeId());
        } catch (RuntimeException | LinkageError failed) {
            LOG.warn("[HLR] ISD ack handling dialog={} failed: {}", dialogId, failed.getClass().getName());
            sendErrorQuietly(dialogId, next.updateInvokeId(), HlrLocationService.ERR_SYSTEM_FAILURE);
        }
    }

    /**
     * MAP error on the update dialogue: a negative InsertSubscriberData answer makes the
     * UpdateLocation fail too (TS 29.002 figure 19.1.1/13 sheet 3). User errors the update
     * operation allows are relayed; everything else becomes systemFailure.
     */
    void onMapError(Ss7MapEvent.Error error) {
        PendingUpdate pending = location.pending(error.dialogId());
        if (pending == null) {
            return;
        }
        if (error.invokeId() != null && !pending.isdInvokeIds().contains(error.invokeId())) {
            return;
        }
        location.removePending(error.dialogId());
        long code = isdErrorCode(pending.domain(), error.errorName());
        LOG.warn("[HLR] InsertSubscriberData failed dialog={} error={} -> update error {}",
                error.dialogId(), error.errorName(), code);
        sendErrorQuietly(error.dialogId(), pending.updateInvokeId(), code);
    }

    static long isdErrorCode(Domain domain, String errorName) {
        if (errorName == null) {
            return HlrLocationService.ERR_SYSTEM_FAILURE;
        }
        String name = errorName.trim();
        long code;
        if (name.startsWith("errorCode")) {
            try {
                code = Long.parseLong(name.substring("errorCode".length()));
            } catch (NumberFormatException e) {
                return HlrLocationService.ERR_SYSTEM_FAILURE;
            }
        } else {
            code = switch (name) {
                case "unexpectedDataValue" -> HlrLocationService.ERR_UNEXPECTED_DATA_VALUE;
                case "dataMissing" -> HlrLocationService.ERR_DATA_MISSING;
                default -> HlrLocationService.ERR_SYSTEM_FAILURE;
            };
        }
        // updateLocation allows dataMissing; updateGprsLocation does not (TS 29.002 §17.1).
        if (code == HlrLocationService.ERR_DATA_MISSING && domain == Domain.PS) {
            return HlrLocationService.ERR_SYSTEM_FAILURE;
        }
        if (code != HlrLocationService.ERR_UNEXPECTED_DATA_VALUE
                && code != HlrLocationService.ERR_DATA_MISSING) {
            return HlrLocationService.ERR_SYSTEM_FAILURE;
        }
        return code;
    }

    /** TS 29.002 §8.1.6: Freeze TMSI / Freeze P-TMSI only for the stored serving node. */
    void onPurgeMs(String dialogId, PurgeMSRequest req) {
        long invokeId = req.getInvokeId();
        try {
            Imsi imsi = imsi(req.getImsi());
            if (imsi == null) {
                sendError(dialogId, invokeId, HlrLocationService.ERR_UNEXPECTED_DATA_VALUE);
                return;
            }
            PurgePlan plan = location.purge(imsi, address(req.getVlrNumber()), address(req.getSgsnNumber()));
            if (plan.failed()) {
                sendError(dialogId, invokeId, plan.mapError());
                return;
            }
            HlrMapDialog.of(req).purgeMsResponse(invokeId, plan.freezeTmsi(), plan.freezePTmsi());
        } catch (RuntimeException | LinkageError failed) {
            LOG.warn("[HLR] PurgeMS dialog={} failed: {}", dialogId, failed.getClass().getName());
            sendErrorQuietly(dialogId, invokeId, HlrLocationService.ERR_SYSTEM_FAILURE);
        }
    }

    /** The CancelLocation dialogue started by the HLR is done once the peer answered. */
    private void closeCancelLocationDialog(CancelLocationResponse rsp) {
        try {
            HlrMapDialog.of(rsp).closeDialog();
        } catch (RuntimeException | LinkageError failed) {
            LOG.debug("[HLR] CancelLocation response dialog={} not closed: {}", rsp.getMAPDialog() == null
                    ? "?" : rsp.getMAPDialog().getLocalDialogId(), failed.toString());
        }
    }

    /** Dialogue closed/aborted/timed out: no InsertSubscriberData will follow. */
    void onDialogEvent(Ss7MapEvent.Dialog dialog) {
        switch (dialog.kind()) {
            case CLOSE, PROVIDER_ABORT, USER_ABORT, TIMEOUT -> {
                if (location.removePending(dialog.dialogId()) != null) {
                    LOG.debug("[HLR] dialog={} ended before ISD completed ({})", dialog.dialogId(), dialog.kind());
                }
            }
            default -> { }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Imsi imsi(IMSI imsi) {
        return imsi == null || imsi.getData() == null ? null : new Imsi(imsi.getData());
    }

    private static String address(ISDNAddressString address) {
        return address == null ? null : address.getAddress();
    }

    private static String gsnAddress(org.restcomm.protocols.ss7.map.api.primitives.GSNAddress address) {
        if (address == null || address.getGSNAddressData() == null) {
            return null;
        }
        return java.util.HexFormat.of().formatHex(address.getGSNAddressData());
    }

    private void sendError(String dialogId, long invokeId, long code) {
        if (dialogId == null) {
            LOG.warn("[HLR] no dialog id; MAP error {} for invoke {} not sent", code, invokeId);
            return;
        }
        send(new Ss7Command.MapReturnError(dialogId, invokeId, code));
    }

    private void sendErrorQuietly(String dialogId, long invokeId, long code) {
        try {
            sendError(dialogId, invokeId, code);
        } catch (RuntimeException failed) {
            LOG.warn("[HLR] MAP error {} not sent for invoke {}: {}", code, invokeId,
                    failed.getClass().getName());
        }
    }

    private void send(Ss7Command cmd) {
        RaCommandPort port = ss7Ra;
        if (port == null) {
            LOG.warn("[HLR] ra-jss7 not injected — dropped {}", cmd.getClass().getSimpleName());
            return;
        }
        port.sendCommand(cmd);
    }
}
