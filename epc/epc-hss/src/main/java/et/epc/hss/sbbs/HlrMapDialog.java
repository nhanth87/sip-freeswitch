package et.epc.hss.sbbs;

import et.epc.api.Imsi;
import et.epc.hss.HlrLocationService;
import et.epc.hss.HlrLocationService.CancelType;
import et.epc.hss.HlrLocationService.Domain;
import et.epc.hss.HlrSubscriberData;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.restcomm.protocols.ss7.indicator.NatureOfAddress;
import org.restcomm.protocols.ss7.indicator.NumberingPlan;
import org.restcomm.protocols.ss7.indicator.RoutingIndicator;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContext;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContextName;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContextVersion;
import org.restcomm.protocols.ss7.map.api.MAPDialog;
import org.restcomm.protocols.ss7.map.api.MAPException;
import org.restcomm.protocols.ss7.map.api.MAPMessage;
import org.restcomm.protocols.ss7.map.api.MAPParameterFactory;
import org.restcomm.protocols.ss7.map.api.primitives.AddressNature;
import org.restcomm.protocols.ss7.map.api.primitives.IMSI;
import org.restcomm.protocols.ss7.map.api.primitives.ISDNAddressString;
import org.restcomm.protocols.ss7.map.api.service.mobility.MAPDialogMobility;
import org.restcomm.protocols.ss7.map.api.service.mobility.MAPServiceMobility;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.CancellationType;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.TypeOfUpdate;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.BearerServiceCodeValue;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.ExtBearerServiceCode;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.ExtTeleserviceCode;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.GPRSSubscriptionData;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.NetworkAccessMode;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberInformation.PDPContext;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.SubscriberStatus;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.TeleserviceCodeValue;
import org.restcomm.protocols.ss7.sccp.impl.parameter.BCDEvenEncodingScheme;
import org.restcomm.protocols.ss7.sccp.impl.parameter.BCDOddEncodingScheme;
import org.restcomm.protocols.ss7.sccp.impl.parameter.GlobalTitle0100Impl;
import org.restcomm.protocols.ss7.sccp.impl.parameter.SccpAddressImpl;
import org.restcomm.protocols.ss7.sccp.parameter.EncodingScheme;
import org.restcomm.protocols.ss7.sccp.parameter.SccpAddress;

/**
 * MAP binding of the HLR SBB: turns the transport-free plans of
 * {@link HlrLocationService} into jSS7 MAP operations on the dialogue of the
 * inbound request (TS 29.002 §8.1.2, §8.1.3, §8.1.6, §8.1.7, §8.8.1).
 *
 * <p>ra-jss7 1.2.2 only exposes SendAuthenticationInfo response and MAP error as
 * outbound commands; the remaining HLR responses and the HLR-originated
 * CancelLocation use the jSS7 MAP dialogue API that comes with ra-jss7.</p>
 */
final class HlrMapDialog {

    private static final Logger LOG = LogManager.getLogger(HlrMapDialog.class);

    /** TS 23.003 §8.1 / Q.713 Annex B: SSN 6 = HLR, 7 = VLR, 149 = SGSN. */
    static final int SSN_VLR = 7;
    static final int SSN_SGSN = 149;

    private final MAPDialogMobility dialog;
    private final MAPParameterFactory params;

    HlrMapDialog(MAPDialogMobility dialog) {
        this.dialog = dialog;
        this.params = dialog.getService().getMAPProvider().getMAPParameterFactory();
    }

    static HlrMapDialog of(MAPMessage message) {
        MAPDialog d = message.getMAPDialog();
        if (!(d instanceof MAPDialogMobility mobility)) {
            throw new IllegalStateException("MAP message without a mobility dialogue: "
                    + message.getMessageType());
        }
        return new HlrMapDialog(mobility);
    }

    MAPDialogMobility dialog() {
        return dialog;
    }

    MAPParameterFactory parameters() {
        return params;
    }

    // ------------------------------------------------------------ responses (HLR side)

    /** UpdateLocationRes with the mandatory hlr-Number (TS 29.002 §8.1.2.3). */
    void updateLocationResponse(long invokeId, String hlrNumber) {
        try {
            dialog.addUpdateLocationResponse(invokeId, isdn(hlrNumber), null, false, false);
            dialog.close(false);
        } catch (MAPException e) {
            throw new IllegalStateException("UpdateLocation response failed: " + e.getMessage(), e);
        }
    }

    /** UpdateGprsLocationRes with the mandatory hlr-Number (TS 29.002 §8.1.7.3). */
    void updateGprsLocationResponse(long invokeId, String hlrNumber) {
        try {
            dialog.addUpdateGprsLocationResponse(invokeId, isdn(hlrNumber), null, false, false, false);
            dialog.close(false);
        } catch (MAPException e) {
            throw new IllegalStateException("UpdateGprsLocation response failed: " + e.getMessage(), e);
        }
    }

    /** PurgeMS-Res: Freeze TMSI / Freeze P-TMSI (TS 29.002 §8.1.6.2). */
    void purgeMsResponse(long invokeId, boolean freezeTmsi, boolean freezePTmsi) {
        try {
            dialog.addPurgeMSResponse(invokeId, freezeTmsi, freezePTmsi, null, false);
            dialog.close(false);
        } catch (MAPException e) {
            throw new IllegalStateException("PurgeMS response failed: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ InsertSubscriberData

    /**
     * One InsertSubscriberData invoke in the ongoing update dialogue
     * (TS 29.002 §8.8.1; IMSI omitted in an ongoing transaction, §8.8.1.3).
     *
     * @return the invoke id the VLR answers
     */
    long insertSubscriberData(HlrSubscriberData data, Domain domain, boolean firstSegment) {
        try {
            Long invokeId = domain == Domain.PS ? insertGprs(data, firstSegment) : insertCs(data);
            if (invokeId == null) {
                throw new IllegalStateException("InsertSubscriberData was not sent");
            }
            dialog.send();
            return invokeId;
        } catch (MAPException e) {
            throw new IllegalStateException("InsertSubscriberData failed: " + e.getMessage(), e);
        }
    }

    private Long insertCs(HlrSubscriberData data) throws MAPException {
        return dialog.addInsertSubscriberDataRequest(
                null, // imsi: ongoing transaction (§8.8.1.3)
                msisdn(data.msisdn()),
                null, // category
                SubscriberStatus.serviceGranted,
                bearerList(data.bearerServices()),
                teleserviceList(data.teleservices()),
                null, // ext-SS-Info
                null, // odb-Data
                false, // roamingRestrictedDueToUnsupportedFeature
                null, // zoneCodeList
                null, // voiceBroadcastList
                null, // voiceGroupCallList
                null); // vlr-CAMEL-SubscriptionInfo
    }

    private Long insertGprs(HlrSubscriberData data, boolean firstSegment) throws MAPException {
        return dialog.addInsertSubscriberDataRequest(
                null, // imsi: ongoing transaction (§8.8.1.3)
                msisdn(data.msisdn()),
                null, // category
                SubscriberStatus.serviceGranted,
                null, // bearerServiceList: CS only
                null, // teleserviceList: CS only
                null, // ext-SS-Info
                null, // odb-Data
                false, // roamingRestrictedDueToUnsupportedFeature
                null, // zoneCodeList
                null, // voiceBroadcastList
                null, // voiceGroupCallList
                null, // vlr-CAMEL-SubscriptionInfo
                null, // extensionContainer
                null, // naea-PreferredCI
                gprsData(data.gprsContexts(), firstSegment),
                false, // roamingRestrictedInSgsnDueToUnsupportedFeature
                networkAccessMode(data.networkAccessMode()),
                null, // lsaInformation
                false, // lmu-Indicator
                null, // lcsInformation
                null, // istAlertTimer
                null, // ageIndicator
                null, // mcssInfo
                null, // cs-AllocationRetentionPriority
                null, // sgsn-CAMEL-SubscriptionInfo
                chargingCharacteristics(data.chargingCharacteristics()),
                null, // accessRestrictionData
                null, // ics-Indicator
                null, // eps-SubscriptionData
                null, // csg-SubscriptionDataList
                false, // ue-ReachabilityRequestIndicator
                null, // sgsn-Number
                null, // mme-Name
                null, // subscribedPeriodicRAUTAUtimer
                false, // vplmnLIPAAllowed
                null, // mdtUserConsent
                null, // subscribedPeriodicLAUtimer
                null, // vplmn-Csg-SubscriptionDataList
                null, // additionalMSISDN
                false, // psAndSMS-OnlyServiceProvision
                false, // smsInSGSNAllowed
                false, // cs-to-ps-SRVCC-Allowed-Indicator
                false, // pcscf-Restoration-Request
                null, // adjacentAccessRestrictionDataList
                null, // imsi-Group-Id-List
                null, // ueUsageType
                false, // userPlaneIntegrityProtectionIndicator
                null, // dl-Buffering-Suggested-Packet-Count
                null, // reset-Id-List
                null, // eDRX-Cycle-Length-List
                null, // ext-AccessRestrictionData
                false); // iab-Operation-Allowed-Indicator
    }

    private ISDNAddressString msisdn(String digits) {
        return digits == null || digits.isBlank() ? null : isdn(digits);
    }

    private ISDNAddressString isdn(String digits) {
        return params.createISDNAddressString(AddressNature.international_number,
                org.restcomm.protocols.ss7.map.api.primitives.NumberingPlan.ISDN, digits);
    }

    private ArrayList<ExtBearerServiceCode> bearerList(List<String> names) {
        ArrayList<ExtBearerServiceCode> out = new ArrayList<>(names.size());
        for (String name : names) {
            out.add(params.createExtBearerServiceCode(BearerServiceCodeValue.valueOf(name)));
        }
        return out.isEmpty() ? null : out;
    }

    private ArrayList<ExtTeleserviceCode> teleserviceList(List<String> names) {
        ArrayList<ExtTeleserviceCode> out = new ArrayList<>(names.size());
        for (String name : names) {
            out.add(params.createExtTeleserviceCode(TeleserviceCodeValue.valueOf(name)));
        }
        return out.isEmpty() ? null : out;
    }

    private GPRSSubscriptionData gprsData(List<HlrSubscriberData.PdpContext> contexts,
                                          boolean completeDataList) throws MAPException {
        if (contexts.isEmpty()) {
            return null;
        }
        ArrayList<PDPContext> pdps = new ArrayList<>(contexts.size());
        for (HlrSubscriberData.PdpContext c : contexts) {
            pdps.add(params.createPDPContext(c.contextId(), params.createPDPType(hex(c.pdpTypeHex())),
                    null, params.createQoSSubscribed(hex(c.qosSubscribedHex())), false,
                    params.createAPN(c.apn()), null, null,
                    params.createChargingCharacteristics(charging(c.chargingCharacteristics())),
                    null, null, null, null, null, null, null, null));
        }
        return params.createGPRSSubscriptionData(completeDataList, pdps, null, null);
    }

    private NetworkAccessMode networkAccessMode(String name) {
        return name == null ? null : NetworkAccessMode.valueOf(name);
    }

    private org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.ChargingCharacteristics
            chargingCharacteristics(Integer value) {
        return value == null ? null : params.createChargingCharacteristics(charging(value));
    }

    private static byte[] charging(int value) {
        return new byte[] {(byte) ((value >> 8) & 0xff), (byte) (value & 0xff)};
    }

    static byte[] hex(String value) {
        String v = value.trim().replace(" ", "");
        if (v.length() % 2 != 0 || !v.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            throw new IllegalArgumentException("not a hex octet string: " + value);
        }
        byte[] out = new byte[v.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(v.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    // ------------------------------------------------------------ HLR-initiated CancelLocation

    /**
     * Start a MAP_CANCEL_LOCATION dialogue towards the previous VLR/SGSN
     * (TS 29.002 §8.1.3, §19.1.2). Not waited for by the caller.
     */
    HlrLocationService.PushResult cancelLocation(Imsi imsi, String peer, Domain domain,
                                                 CancelType type, long mapVersion) {
        if (peer == null || peer.isBlank()) {
            return HlrLocationService.PushResult.notSent("no peer address");
        }
        if (!(dialog.getService() instanceof MAPServiceMobility service)) {
            return HlrLocationService.PushResult.notSent("no MAP mobility service on dialogue");
        }
        try {
            MAPApplicationContext ac = MAPApplicationContext.getInstance(
                    MAPApplicationContextName.locationCancellationContext, acVersion(mapVersion));
            SccpAddress remote = sccp(peer, domain == Domain.PS ? SSN_SGSN : SSN_VLR);
            MAPDialog clr = service.createNewDialog(ac, dialog.getLocalAddress(), null, remote,
                    null, (long) dialog.getNetworkId());
            if (!(clr instanceof MAPDialogMobility mobility)) {
                return HlrLocationService.PushResult.notSent("CancelLocation dialogue is not mobility");
            }
            IMSI mapImsi = params.createIMSI(imsi.digits());
            CancellationType cancellationType = cancellationType(type);
            TypeOfUpdate typeOfUpdate = type == CancelType.UPDATE_PROCEDURE && domain == Domain.PS
                    ? TypeOfUpdate.sgsnChange : null;
            mobility.addCancelLocationRequest(mapImsi, null, cancellationType, null, typeOfUpdate,
                    false, false, null, null, null, false);
            mobility.send();
            LOG.info("[HLR] CancelLocation started peer={} domain={} type={}", peer, domain, type);
            return HlrLocationService.PushResult.sent("sent " + domain + " " + peer);
        } catch (MAPException | RuntimeException e) {
            LOG.warn("[HLR] CancelLocation to {} ({}) not sent: {}", peer, domain, e.toString());
            return HlrLocationService.PushResult.notSent(e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()));
        }
    }

    /** Close a CancelLocation dialogue once its response arrived. */
    void closeDialog() {
        try {
            dialog.close(false);
        } catch (MAPException e) {
            LOG.debug("[HLR] close after CancelLocation response failed: {}", e.toString());
        }
    }

    private static CancellationType cancellationType(CancelType type) {
        return switch (type) {
            case UPDATE_PROCEDURE -> CancellationType.updateProcedure;
            case SUBSCRIPTION_WITHDRAW -> CancellationType.subscriptionWithdraw;
            case INITIAL_ATTACH_PROCEDURE -> CancellationType.initialAttachProcedure;
        };
    }

    /** MAP application-context version to use for a new dialogue: 1..3 from the peer's MAP version. */
    static MAPApplicationContextVersion acVersion(long mapVersion) {
        int v = (int) Math.max(1, Math.min(3, mapVersion));
        return MAPApplicationContextVersion.getInstance(v);
    }

    private static SccpAddress sccp(String gt, int ssn) {
        EncodingScheme scheme = gt.length() % 2 == 0
                ? BCDEvenEncodingScheme.INSTANCE : BCDOddEncodingScheme.INSTANCE;
        GlobalTitle0100Impl globalTitle = new GlobalTitle0100Impl(gt, 0, scheme,
                NumberingPlan.ISDN_TELEPHONY, NatureOfAddress.INTERNATIONAL);
        return new SccpAddressImpl(RoutingIndicator.ROUTING_BASED_ON_GLOBAL_TITLE, globalTitle, 0, ssn);
    }
}
