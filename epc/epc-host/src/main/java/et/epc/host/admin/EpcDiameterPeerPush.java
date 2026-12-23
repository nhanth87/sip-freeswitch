package et.epc.host.admin;

import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.hss.CxService;
import et.epc.hss.HssRepository;
import et.epc.hss.HssService;
import et.epc.hss.MmeAllowlist;
import et.epc.hss.SecretStore;
import et.epc.hss.SubscriberRecord;
import et.epc.host.DiameterPeerPort;
import java.util.List;

/**
 * Real {@link DiameterPushPort}: builds the S6a / Cx server-initiated requests
 * with the existing {@link HssService} / {@link CxService} builders and sends
 * them through the vendor {@code diameter-ra} peer seam.
 *
 * <p>A request is only sent when it can reach the node that holds the state:
 * CLR/IDR need a serving MME (Destination-Host is mandatory there, TS 29.272
 * §7.2.7 / §7.2.9). RTR (TS 29.229 §6.1.9) carries Destination-Realm and PPR
 * (§6.1.11) carries Destination-Host; both are only sent when an S-CSCF is
 * bound to the IMPU, so the request reaches the server holding the
 * registration. Otherwise the outcome says why it was not sent.</p>
 */
final class EpcDiameterPeerPush implements DiameterPushPort {

    private final HssRepository repo;
    private final SecretStore secrets;
    private final DiameterPeerPort diameter;
    private final String scscfUri;

    EpcDiameterPeerPush(HssRepository repo, SecretStore secrets,
                        DiameterPeerPort diameter, String scscfUri) {
        this.repo = repo;
        this.secrets = secrets;
        this.diameter = diameter;
        this.scscfUri = scscfUri;
    }

    private HssService hss() {
        return new HssService(repo, secrets, new PlmnId("001", "01"),
                MmeAllowlist.disabled(), "mme.epc.lab")
                .withSender(diameter::send);
    }

    private CxService cx() {
        return new CxService(repo, secrets, CxService.servingOr(scscfUri))
                .withSender(diameter::send);
    }

    @Override
    public PushOutcome clr(Imsi imsi) {
        if (diameter == null) {
            return PushOutcome.notSent("CLR", "Diameter not wired");
        }
        SendDiameterRequest req = hss().clrRequest(imsi);
        if (isBlank(req.destinationHost())) {
            return PushOutcome.notSent("CLR", "no serving MME registered");
        }
        return send("CLR", req);
    }

    @Override
    public PushOutcome rtr(SubscriberRecord rec, int reasonCode) {
        if (diameter == null) {
            return PushOutcome.notSent("RTR", "Diameter not wired");
        }
        if (rec == null) {
            return PushOutcome.notSent("RTR", "unknown subscriber");
        }
        if (isBlank(rec.impi())) {
            // User-Name is mandatory in RTR (TS 29.229 §6.1.9).
            return PushOutcome.notSent("RTR", "no IMPI provisioned");
        }
        String impu = firstImpu(rec);
        CxService cx = cx();
        SendDiameterRequest req;
        try {
            req = cx.rtrRequest(rec.impi(), impu, reasonCode);
        } catch (IllegalStateException | IllegalArgumentException e) {
            // No stored Cx Origin-Host/Realm (or bad Reason-Code): report honestly
            // instead of letting the builder's fail-visible contract escape as a 500.
            return PushOutcome.notSent("RTR", e.getMessage());
        }
        if (isBlank(req.destinationHost())) {
            return PushOutcome.notSent("RTR", "no S-CSCF bound");
        }
        try {
            // pushRtr flips the IMPU to NOT_REGISTERED and clears the stored server,
            // then emits the request it built before the transition.
            cx.pushRtr(rec.impi(), impu, reasonCode);
            return PushOutcome.sent("RTR");
        } catch (RuntimeException e) {
            return PushOutcome.notSent("RTR", "send failed: " + e.getMessage());
        }
    }

    @Override
    public PushOutcome idr(Imsi imsi) {
        if (diameter == null) {
            return PushOutcome.notSent("IDR", "Diameter not wired");
        }
        if (repo.find(imsi).isEmpty()) {
            return PushOutcome.notSent("IDR", "unknown subscriber");
        }
        SendDiameterRequest req = hss().idrRequest(imsi);
        if (isBlank(req.destinationHost())) {
            return PushOutcome.notSent("IDR", "no serving MME registered");
        }
        return send("IDR", req);
    }

    @Override
    public PushOutcome ppr(SubscriberRecord rec) {
        if (diameter == null) {
            return PushOutcome.notSent("PPR", "Diameter not wired");
        }
        if (rec == null) {
            return PushOutcome.notSent("PPR", "unknown subscriber");
        }
        if (isBlank(rec.impi())) {
            // User-Name is mandatory in PPR (TS 29.229 §6.1.11).
            return PushOutcome.notSent("PPR", "no IMPI provisioned");
        }
        String userData = rec.serviceProfileJson();
        if (userData == null || userData.isBlank()) {
            return PushOutcome.notSent("PPR", "no IMS service profile (iFC) stored");
        }
        String impu = firstImpu(rec);
        SendDiameterRequest req;
        try {
            req = cx().pprRequest(rec.impi(), impu, userData);
        } catch (IllegalStateException | IllegalArgumentException e) {
            return PushOutcome.notSent("PPR", e.getMessage());
        }
        if (isBlank(req.destinationHost())) {
            return PushOutcome.notSent("PPR", "no S-CSCF bound");
        }
        return send("PPR", req);
    }

    private PushOutcome send(String command, SendDiameterRequest req) {
        try {
            diameter.send(req);
            return PushOutcome.sent(command);
        } catch (RuntimeException e) {
            return PushOutcome.notSent(command, "send failed: " + e.getMessage());
        }
    }

    @Override
    public boolean linkUp() {
        return diameter != null && diameter.live();
    }

    private static String firstImpu(SubscriberRecord rec) {
        List<String> impus = rec.impus();
        return impus == null || impus.isEmpty() ? null : impus.get(0);
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
