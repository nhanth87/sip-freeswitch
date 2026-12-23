package et.elisa.ims.scscf;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import et.elisa.ims.config.ImsRoleFlags;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Third-party REGISTER toward the AS(es) of the initial Filter Criteria after the S-CSCF
 * answered the REGISTER (TS 24.229 §5.4.1.7).
 *
 * <p>For each AS in the ordered iFC chain the S-CSCF sends a REGISTER whose Request-URI is the
 * AS's SIP URI (a), From is the S-CSCF's SIP URI (b), To is a non-barred public user identity
 * of the processed service profile (c), Contact is the S-CSCF's SIP URI (d) and Expires carries
 * the value the S-CSCF returned in the 200 (OK) (e), or zero for a deregistration (f). A
 * REGISTER command is a fast, non-blocking hand-off to the RA, so it runs on the SBB thread
 * after the UE already has its 200 OK — there is no ESL cache flush and no delay in front of
 * the registration answer.</p>
 */
@ApplicationScoped
public class IscThirdPartyRegister {

    private static final Logger LOG = LogManager.getLogger(IscThirdPartyRegister.class);

    @Inject ImsRoleFlags roles;
    @Inject IscAsRouter isc;

    private volatile RaCommandPort sipRa;

    /** Wire the SIP RA command port (the RA is not a CDI bean; the bootstrap binds it). */
    public void bindSip(RaCommandPort port) {
        this.sipRa = port;
    }

    /**
     * Send a third-party REGISTER to every AS of {@code ifcJson} (TS 24.229 §5.4.1.7).
     *
     * @param impu    the public user identity in the To header field
     * @param ifcJson the iFC JSON of the processed service profile (may be {@code null}/blank
     *                for the lab default AS)
     * @param expires the value returned in the 200 (OK) (e), or 0 for a deregistration (f)
     */
    public void notifyAs(String impu, String ifcJson, int expires) {
        if (roles == null || !roles.scscf()) {
            return;
        }
        RaCommandPort p = sipRa;
        if (p == null) {
            LOG.warn("[S-CSCF] sip RA not bound — third-party REGISTER dropped impu={}", impu);
            return;
        }
        List<String> ases = isc == null ? List.of() : isc.asChain(ifcJson);
        for (String as : ases) {
            if (as == null || as.isBlank()) {
                continue;
            }
            // §5.4.1.7 a) Request-URI = AS URI, b) From = S-CSCF URI, c) To = non-barred IMPU,
            // d) Contact = S-CSCF URI, e)/f) Expires = the registration value (or 0).
            String callId = "3pr-" + UUID.randomUUID();
            p.sendCommand(new SendRegister(callId, as, roles.scscfUri(), impu, roles.scscfUri(),
                    expires, java.util.Map.of()));
            LOG.debug("[S-CSCF] third-party REGISTER impu={} as={} expires={}", impu, as, expires);
        }
    }
}
