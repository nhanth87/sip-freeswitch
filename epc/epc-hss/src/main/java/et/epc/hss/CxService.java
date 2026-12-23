package et.epc.hss;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.epc.api.Imsi;
import et.epc.crypto.Auts;
import et.epc.crypto.Bytes;
import et.epc.crypto.Milenage;
import et.epc.crypto.Sqn;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Production Cx face of the same subscriber repository. IMS S-CSCF registration
 * is stored separately from the EPS serving-MME field. SQN is reserved atomically
 * on the subscriber row, so a Cx MAR and an S6a AIR can never share a vector.
 *
 * <p>AKA vectors are generated with {@link Milenage} only — no dependency on the
 * legacy {@code elisa} AkaMd5 fallback path. The AKAv1-MD5 challenge nonce is
 * {@code RAND || AUTN}; XRES/CK/IK are returned as hex in the flat AVP map.</p>
 */
public final class CxService {

    /** Single-node lab default; a {@link ScscfPicker} replaces this by capabilities. */
    public static final String DEFAULT_SCSCF = "sip:scscf.ims.lab:5060";

    /** TS 29.228 SIP-Number-Auth-Items: at most 5 vectors per MAR. */
    public static final int MAX_AUTH_ITEMS = 5;

    /** Lab charging-collection-function names echoed in SAR→SAA Charging-Information(618). */
    public static final String PRIMARY_CCF = "pcrf.ims.lab";
    public static final String SECONDARY_CCF = "pcrf-reserve.ims.lab";

    /** IMPU registration states persisted on {@code epc_subscriber.impu_reg_state} (TS 23.002). */
    public static final String STATE_NOT_REGISTERED = "NOT_REGISTERED";
    public static final String STATE_REGISTERED = "REGISTERED";
    public static final String STATE_UNREGISTERED = "UNREGISTERED";

    private static final SecureRandom RNG = new SecureRandom();

    private static final ScscfPicker DEFAULT_PICKER = servingOr(DEFAULT_SCSCF);

    /** The S-CSCF already serving the subscriber, else {@code defaultUri} (single-pool deployment). */
    public static ScscfPicker servingOr(String defaultUri) {
        String fallback = defaultUri == null || defaultUri.isBlank() ? DEFAULT_SCSCF : defaultUri.trim();
        return (rec, impu, capabilities) ->
                (rec.imsScscfUri() != null && !rec.imsScscfUri().isBlank())
                        ? rec.imsScscfUri()
                        : fallback;
    }

    private final HssRepository repo;
    private final SecretStore secrets;
    private final ScscfPicker scscf;
    /** Server-initiated emission seam (RTR/PPR → S-CSCF); null keeps it inert. */
    private volatile DiameterSenderPort sender;

    public CxService(HssRepository repo) {
        this(repo, null, null);
    }

    public CxService(HssRepository repo, SecretStore secrets) {
        this(repo, secrets, null);
    }

    public CxService(HssRepository repo, SecretStore secrets, ScscfPicker scscf) {
        this.repo = Objects.requireNonNull(repo);
        this.secrets = secrets;
        this.scscf = scscf != null ? scscf : DEFAULT_PICKER;
    }

    /** Attach the RA command-port bridge for server-initiated pushes. */
    public CxService withSender(DiameterSenderPort port) {
        this.sender = port;
        return this;
    }

    public String assignScscf(Imsi imsi, String scscfUri) {
        repo.setImsScscf(imsi, scscfUri);
        return repo.find(imsi).map(SubscriberRecord::imsScscfUri).orElse(scscfUri);
    }

    public String locatedScscf(Imsi imsi) {
        return repo.find(imsi).map(SubscriberRecord::imsScscfUri).orElse(null);
    }

    /** UAR → UAA. Picks an S-CSCF via the configured {@link ScscfPicker}. */
    public CxResult uar(String impi, String impu) {
        return uar(impi, impu, Map.of());
    }

    public CxResult uar(String impi, String impu, Map<Integer, String> serverCapabilities) {
        Resolved resolved = resolveForCx(impi, impu);
        if (resolved.error() != 0) {
            return CxResult.error(resolved.error());
        }
        SubscriberRecord rec = resolved.record();
        if (!rec.profile().enabled()) {
            return CxResult.error(CxAvp.ERROR_USER_UNKNOWN);
        }
        String server = scscf.pick(rec, impu, serverCapabilities);
        if (server == null || server.isBlank()) {
            return CxResult.error(CxAvp.UNABLE_TO_COMPLY);
        }
        LinkedHashMap<Integer, String> avps = new LinkedHashMap<>();
        put(avps, CxAvp.USER_NAME, username(impi, rec));
        avps.put(CxAvp.SERVER_NAME, server);
        // Open5GS S-CSCF parity: UAA uses the 3GPP experimental app codes, not
        // DIAMETER_SUCCESS — FIRST_REGISTRATION once no S-CSCF is yet bound,
        // SUBSEQUENT_REGISTRATION on re-registration.
        long result = rec.imsScscfUri() == null || rec.imsScscfUri().isBlank()
                ? CxAvp.FIRST_REGISTRATION
                : CxAvp.SUBSEQUENT_REGISTRATION;
        List<DiameterAvp> structured = List.of(
                DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 1L));
        return CxResult.of(result, avps, structured);
    }

    private static final DiameterAvp VENDOR_SPECIFIC_APPLICATION_ID = DiameterAvp.grouped(260, 0L, true, List.of(
            DiameterAvp.u32(CxAvp.VENDOR_ID, 0L, CxAvp.VENDOR_ID_3GPP, true),
            DiameterAvp.u32(258, 0L, CxAvp.APPLICATION_ID, true)));

    /**
     * RAND and AUTS of a MAR (TS 29.229 §6.3.11: SIP-Authorization is RAND‖AUTS, binary, 30 octets).
     *
     * @return {@code {rand, auts}}; {@code {null, null}} without SIP-Authorization; {@code {null, value}} for a
     *         value of another length, which {@link #mar} refuses
     */
    public static byte[][] resync(List<DiameterAvp> request) {
        byte[] value = null;
        for (DiameterAvp item : request == null ? List.<DiameterAvp>of() : request) {
            if (item.code() == CxAvp.SIP_AUTH_DATA_ITEM) {
                for (DiameterAvp leaf : item.children()) {
                    if (leaf.code() == CxAvp.SIP_AUTHORIZATION) {
                        value = leaf.asOctets() == null ? new byte[0] : leaf.asOctets();
                    }
                }
            }
        }
        if (value == null || value.length != 30) {
            return new byte[][] {null, value};
        }
        return new byte[][] {java.util.Arrays.copyOf(value, 16), java.util.Arrays.copyOfRange(value, 16, 30)};
    }

    /**
     * MAR → MAA. Returns IMS AKA (not EPS) vectors: Milenage RES/CK/IK with the
     * AKAv1-MD5 digest scheme (TS 33.203 §6.1.2, RFC 3310 name
     * {@value CxAvp#SCHEME_AKA_V1_MD5}) in SIP-Authentication-Scheme(608) — both in
     * the flat AVP map and inside the grouped SIP-Auth-Data-Item(612). Challenge
     * SIP-Authenticate(609) = RAND‖AUTN. Never reuses EPS vectors (no KASME path).
     */
    public CxResult mar(String impi, String impu) {
        return mar(impi, impu, 1, null, null);
    }

    /**
     * MAR → MAA with resync and multi-vector support.
     *
     * <ul>
     *   <li>Identity association (TS 29.228 §6.3.1 steps 1-3): both identities must exist and the
     *       Public Identity must belong to the Private Identity's subscription, else
     *       DIAMETER_ERROR_USER_UNKNOWN / DIAMETER_ERROR_IDENTITIES_DONT_MATCH.</li>
     *   <li>Resync (TS 29.228 §6.3.1 step 4, TS 33.203 §6.1.3): the S-CSCF name in the request is
     *       compared (SIP URI equality, RFC 3261 §19.1.4) with the name stored at the last MAR. A
     *       mismatch is the clause's error case: DIAMETER_UNABLE_TO_COMPLY, no vector. When equal,
     *       AUTS is processed as TS 33.102 §6.3.5 says (range check first, then verify, then reset).
     *       A present-but-invalid AUTS yields DIAMETER_UNABLE_TO_COMPLY (TS 29.228 §6.3.1 last
     *       paragraph) with no SQN consumed.</li>
     *   <li>S-CSCF name (TS 29.228 §6.3.1 step 5, §8.1.1): the name and the Origin-Host/Realm of
     *       the S-CSCF on this dialogue are stored durably for RTR/PPR addressing.</li>
     *   <li>Multi-vector: {@code requestedItems} (SIP-Number-Auth-Items, TS 29.228 §6.1.7) is
     *       honored 1..MAX_AUTH_ITEMS; each vector reserves its own SQN.</li>
     * </ul>
     */
    public CxResult mar(String impi, String impu, int requestedItems, byte[] resyncRand, byte[] resyncAuts) {
        return mar(impi, impu, null, null, null, requestedItems, resyncRand, resyncAuts);
    }

    /**
     * MAR with the S-CSCF name (Server-Name) and the Diameter route of the S-CSCF that sent it
     * (Origin-Host / Origin-Realm of the request, TS 29.228 §6.3.1 step 5 and §8.1.1).
     */
    public CxResult mar(String impi, String impu, String serverName, String originHost, String originRealm,
                        int requestedItems, byte[] resyncRand, byte[] resyncAuts) {
        Resolved resolved = resolveForCx(impi, impu);
        if (resolved.error() != 0) {
            return CxResult.error(resolved.error());
        }
        SubscriberRecord rec = resolved.record();
        if (!rec.profile().enabled()) {
            return CxResult.error(CxAvp.ERROR_USER_UNKNOWN);
        }
        if (secrets == null) {
            return CxResult.error(CxAvp.ERROR_AUTHORIZATION_REJECTED);
        }
        byte[] ki = secrets.ki(rec.imsi());
        byte[] opc = secrets.opc(rec.imsi());
        byte[] amf = secrets.amf(rec.imsi());
        boolean resync = resyncRand != null || resyncAuts != null;
        if (resync) {
            // TS 29.228 §6.3.1 step 4: compare the received S-CSCF name with the stored one.
            HssRepository.ScscfRoute stored = repo.scscfRoute(rec.imsi()).orElse(null);
            if (serverName == null || serverName.isBlank() || stored == null
                    || stored.name() == null || !sameScscfName(serverName, stored.name())) {
                return CxResult.error(CxAvp.UNABLE_TO_COMPLY);
            }
            // Only the crypto check is caught here; a repository failure is not "bad AUTS" and goes
            // to the SBB catch-all (5012).
            if (resyncRand == null || resyncRand.length != 16
                    || resyncAuts == null || resyncAuts.length != 14) {
                return CxResult.error(CxAvp.UNABLE_TO_COMPLY);
            }
            long sqnMs;
            try {
                sqnMs = concealedSqnMs(ki, opc, resyncRand, resyncAuts);
            } catch (RuntimeException badAuts) {
                return CxResult.error(CxAvp.UNABLE_TO_COMPLY);
            }
            // TS 33.102 §6.3.5 step 2/3: when the next SQN_HE would be accepted by the USIM
            // (Annex C.2), the HE continues at step 6 without verifying AUTS or resetting SQN.
            if (!usimWouldAccept(Sqn.next(rec.sqn()), sqnMs)) {
                long verified;
                try {
                    verified = Auts.recoverSqnMs(ki, opc, resyncRand, resyncAuts);
                } catch (RuntimeException badAuts) {
                    return CxResult.error(CxAvp.UNABLE_TO_COMPLY);
                }
                // Step 5: SQN_HE := SQN_MS (assignment, not a maximum).
                repo.resetSqn(rec.imsi(), verified);
                rec.resetSqn(verified);
            }
        }
        // TS 29.228 §6.3.1 step 5: store the S-CSCF name, and the Diameter client address
        // (§8.1.1) that RTR/PPR must be addressed to.
        if (serverName != null && !serverName.isBlank()) {
            HssRepository.ScscfRoute route =
                    new HssRepository.ScscfRoute(serverName, originHost, originRealm);
            repo.setScscfRoute(rec.imsi(), route);
            rec.setImsScscfUri(route.name());
            rec.setScscfOriginHost(route.originHost());
            rec.setScscfOriginRealm(route.originRealm());
        }
        int n = Math.max(1, Math.min(MAX_AUTH_ITEMS, requestedItems));
        record ImsVector(byte[] rand, byte[] autn, byte[] res, byte[] ck, byte[] ik) {}
        List<ImsVector> vectors = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long usedSqn = repo.reserveSqn(rec.imsi());
            byte[] rand = random16();
            byte[] sqn6 = Bytes.sqnToBytes(usedSqn);
            Milenage.Result m = Milenage.compute(ki, opc, rand, sqn6, amf);
            byte[] autn = Bytes.concat(Bytes.xor(sqn6, m.ak()), amf, m.macA());
            vectors.add(new ImsVector(rand, autn, m.res(), m.ck(), m.ik()));
        }
        ImsVector first = vectors.get(0);

        LinkedHashMap<Integer, String> avps = new LinkedHashMap<>();
        put(avps, CxAvp.USER_NAME, username(impi, rec));
        avps.put(CxAvp.SIP_NUMBER_AUTH_ITEMS, Integer.toString(n));
        avps.put(CxAvp.SIP_AUTHENTICATION_SCHEME, CxAvp.SCHEME_AKA_V1_MD5);
        avps.put(CxAvp.SIP_AUTHENTICATE, Bytes.toHex(Bytes.concat(first.rand(), first.autn())));
        avps.put(CxAvp.SIP_AUTHORIZATION, Bytes.toHex(first.res()));
        avps.put(CxAvp.CONFIDENTIALITY_KEY, Bytes.toHex(first.ck()));
        avps.put(CxAvp.INTEGRITY_KEY, Bytes.toHex(first.ik()));

        // TS 29.229 §6.1.8: the vectors travel in SIP-Auth-Data-Item, one per vector.
        List<DiameterAvp> structured = new ArrayList<>();
        for (int i = 0; i < vectors.size(); i++) {
            ImsVector v = vectors.get(i);
            List<DiameterAvp> item = new ArrayList<>();
            if (n > 1) {
                item.add(DiameterAvp.u32(CxAvp.SIP_ITEM_NUMBER, DiameterAvp.VENDOR_3GPP, i, true));
            }
            item.add(DiameterAvp.utf8(CxAvp.SIP_AUTHENTICATION_SCHEME, DiameterAvp.VENDOR_3GPP,
                    CxAvp.SCHEME_AKA_V1_MD5, true));
            item.add(DiameterAvp.octets(CxAvp.SIP_AUTHENTICATE, DiameterAvp.VENDOR_3GPP,
                    Bytes.concat(v.rand(), v.autn()), true)); // binary, TS 29.229 §6.3.10
            item.add(DiameterAvp.octets(CxAvp.SIP_AUTHORIZATION, DiameterAvp.VENDOR_3GPP,
                    v.res(), true)); // binary XRES, §6.3.11
            item.add(DiameterAvp.octets(CxAvp.CONFIDENTIALITY_KEY, DiameterAvp.VENDOR_3GPP, v.ck(), true));
            item.add(DiameterAvp.octets(CxAvp.INTEGRITY_KEY, DiameterAvp.VENDOR_3GPP, v.ik(), true));
            structured.add(DiameterAvp.grouped3gpp(CxAvp.SIP_AUTH_DATA_ITEM, item));
        }
        if (impu != null && !impu.isBlank()) {
            structured.add(DiameterAvp.utf8(CxAvp.PUBLIC_IDENTITY, DiameterAvp.VENDOR_3GPP, impu, true));
        }
        // TS 29.229 §6.1.8: an MAA has no Server-Name — sent with the M-bit, a conforming
        // peer must reject the whole answer (Corsac did: every re-registration then failed).
        structured.add(DiameterAvp.u32(CxAvp.SIP_NUMBER_AUTH_ITEMS, DiameterAvp.VENDOR_3GPP, n, true));
        structured.add(DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 1L));
        return CxResult.ok(avps, structured);
    }

    /** SAR → SAA. Assigns (or clears) S-CSCF and returns service-profile/iFC as User-Data. */
    public CxResult sar(String impi) {
        return sar(impi, null, null, CxAvp.SAT_REGISTRATION);
    }

    public CxResult sar(String impi, String impu, String serverName, int assignmentType) {
        Resolved resolved = resolveForCx(impi, impu);
        if (resolved.error() != 0) {
            return CxResult.error(resolved.error());
        }
        SubscriberRecord rec = resolved.record();
        if (!rec.profile().enabled()) {
            return CxResult.error(CxAvp.ERROR_USER_UNKNOWN);
        }
        applyAssignment(rec, serverName, assignmentType);
        LinkedHashMap<Integer, String> avps = new LinkedHashMap<>();
        put(avps, CxAvp.USER_NAME, username(impi, rec));
        put(avps, CxAvp.SERVER_NAME, rec.imsScscfUri());
        String userData = userDataXml(rec, impu);
        put(avps, CxAvp.USER_DATA, userData);

        DiameterAvp charging = DiameterAvp.grouped3gpp(CxAvp.CHARGING_INFORMATION, List.of(
                DiameterAvp.utf8(CxAvp.PRIMARY_CHARGING_COLLECTION_FUNCTION_NAME,
                        DiameterAvp.VENDOR_3GPP, PRIMARY_CCF, true),
                DiameterAvp.utf8(CxAvp.SECONDARY_CHARGING_COLLECTION_FUNCTION_NAME,
                        DiameterAvp.VENDOR_3GPP, SECONDARY_CCF, true)));
        // TS 29.229 §6.1.4: an SAA has no Public-Identity. Sent with the M-bit it makes a conforming S-CSCF
        // drop the answer, and every registration ended in a timeout.
        List<DiameterAvp> structured = List.of(
                DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 1L),
                charging,
                DiameterAvp.octets(CxAvp.USER_DATA, DiameterAvp.VENDOR_3GPP,
                        userData.getBytes(java.nio.charset.StandardCharsets.UTF_8), true));
        return CxResult.ok(avps, structured);
    }

    /**
     * SAA User-Data (TS 29.228 Annex B): one {@code IMSSubscription} with the PrivateID,
     * every IMPU of the subscription in one ServiceProfile (implicit registration set),
     * the iFC of the provisioned service profile and the MSISDN extension.
     *
     * <p>A provisioned {@code serviceProfileJson} that already is XML is passed through
     * unchanged. TS 29.228 has no MSISDN element, so it goes in the Extension point.</p>
     */
    String userDataXml(SubscriberRecord rec, String requestImpu) {
        String provisioned = rec.serviceProfileJson();
        if (provisioned != null && provisioned.trim().startsWith("<")) {
            return provisioned.trim();
        }
        List<String> impus = rec.impus();
        if (impus.isEmpty() && requestImpu != null && !requestImpu.isBlank()) {
            impus = List.of(requestImpu);
        }
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<IMSSubscription>");
        String impi = rec.impi();
        if (impi != null && !impi.isBlank()) {
            sb.append("<PrivateID>").append(xmlEscape(impi)).append("</PrivateID>");
        }
        sb.append("<ServiceProfile>");
        for (String impu : impus) {
            sb.append("<PublicIdentity><Identity>").append(xmlEscape(impu))
                    .append("</Identity></PublicIdentity>");
        }
        int priority = 0;
        for (String as : asUris(provisioned)) {
            sb.append("<InitialFilterCriteria><Priority>").append(priority++)
                    .append("</Priority><ApplicationServer><ServerName>")
                    .append(xmlEscape(as))
                    .append("</ServerName></ApplicationServer></InitialFilterCriteria>");
        }
        sb.append("</ServiceProfile>");
        String msisdn = rec.profile().msisdn();
        if (msisdn != null && !msisdn.isBlank()) {
            sb.append("<Extension><MSISDN>").append(xmlEscape(msisdn))
                    .append("</MSISDN></Extension>");
        }
        return sb.append("</IMSSubscription>").toString();
    }

    /** SIP URIs of an iFC JSON ({@code {"as":[...]}}), in document order. */
    static List<String> asUris(String ifcJson) {
        if (ifcJson == null || ifcJson.isBlank()) {
            return List.of();
        }
        String lower = ifcJson.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("\"skip\"") && lower.contains("true")) {
            return List.of();
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"(sip:[^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(ifcJson);
        while (m.find()) {
            out.add(m.group(1));
        }
        return List.copyOf(out);
    }

    private static String xmlEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    /** LIR → LIA. Returns the located S-CSCF for an IMPU. */
    public CxResult lir(String impu) {
        SubscriberRecord rec = impu != null && !impu.isBlank()
                ? repo.findByImpu(impu).orElse(null)
                : null;
        if (rec == null || !rec.profile().enabled()) {
            return CxResult.error(CxAvp.ERROR_USER_UNKNOWN);
        }
        // Registration-state aware location: the S-CSCF stored by SAR (REGISTERED or
        // UNREGISTERED with retained server-name); null once deregistered/RTR.
        String server = repo.locateScscf(rec.imsi());
        if (server == null || server.isBlank()) {
            server = scscf.pick(rec, impu, Map.of());
        }
        if (server == null || server.isBlank()) {
            return CxResult.error(CxAvp.ERROR_USER_UNKNOWN);
        }
        LinkedHashMap<Integer, String> avps = new LinkedHashMap<>();
        avps.put(CxAvp.SERVER_NAME, server);
        return CxResult.ok(avps, List.of(
                DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 1L)));
    }

    /**
     * RTR (Registration-Termination-Request) request AVPs (HSS → S-CSCF). Terminating
     * the registration also flips the IMPU back to {@code NOT_REGISTERED} and clears
     * the stored S-CSCF (mirrors the SAR deregistration transitions).
     */
    public CxResult rtr(String impi, String impu, int deregistrationReason) {
        SubscriberRecord rec = resolve(impi, impu);
        if (rec != null) {
            deregister(rec);
        }
        LinkedHashMap<Integer, String> avps = new LinkedHashMap<>();
        put(avps, CxAvp.USER_NAME, impi);
        put(avps, CxAvp.PUBLIC_IDENTITY, impu);
        return CxResult.ok(avps, List.of(deregistrationReason(deregistrationReason)));
    }

    /** RTA (Registration-Termination-Answer) ack. */
    public CxResult rta() {
        return CxResult.ok(Map.of(), List.of(
                DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 1L)));
    }

    /** PPR (Push-Profile-Request) request AVPs (User-Data push / iFC update). */
    public CxResult ppr(String impi, String userData) {
        LinkedHashMap<Integer, String> avps = new LinkedHashMap<>();
        put(avps, CxAvp.USER_NAME, impi);
        put(avps, CxAvp.USER_DATA, userData);
        return CxResult.ok(avps);
    }

    /** PPA (Push-Profile-Answer) ack. */
    public CxResult ppa() {
        return CxResult.ok(Map.of(), List.of(
                DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 1L)));
    }

    /* ------------------------------------------------------------------ *
     * Server-initiated Cx (HSS → S-CSCF): RTR / PPR, emitted as
     * SendDiameterRequest through the seam. Destination = bound S-CSCF.
     * ------------------------------------------------------------------ */

    /** Registration-Termination-Request to the bound S-CSCF of the subscriber. */
    public SendDiameterRequest rtrRequest(String impi, String impu, int deregReason) {
        SubscriberRecord rec = resolve(impi, impu);
        requireDestination(rec, "RTR");
        List<DiameterAvp> wire = requestHead(impi);
        if (impu != null && !impu.isBlank()) {
            wire.add(DiameterAvp.utf8(CxAvp.PUBLIC_IDENTITY, DiameterAvp.VENDOR_3GPP, impu, true));
        }
        wire.add(deregistrationReason(deregReason));
        return new SendDiameterRequest(sessionId(), CxAvp.APPLICATION_ID, CxAvp.RTR,
                scscfHost(rec), scscfRealm(rec), Map.of(), wire);
    }

    /** TS 29.229 §6.3.16 lines 1666-1677: Deregistration-Reason is Grouped, not flat scalars. */
    private static DiameterAvp deregistrationReason(int code) {
        if (code < 0 || code > 3) {
            throw new IllegalArgumentException("unsupported Cx Reason-Code " + code);
        }
        return DiameterAvp.grouped3gpp(CxAvp.DEREGISTRATION_REASON, List.of(
                DiameterAvp.enum32(CxAvp.REASON_CODE, DiameterAvp.VENDOR_3GPP, code, true)));
    }

    /** What RTR and PPR (TS 29.229 §6.1.9, §6.1.11) have in common after Session-Id, Origin and Destination. */
    private static List<DiameterAvp> requestHead(String impi) {
        List<DiameterAvp> wire = new ArrayList<>();
        wire.add(VENDOR_SPECIFIC_APPLICATION_ID);
        wire.add(DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 0L, 1L, true));
        wire.add(DiameterAvp.utf8(CxAvp.USER_NAME, 0L, impi == null ? "" : impi, true));
        return wire;
    }

    public void pushRtr(String impi, String impu, int deregReason) {
        DiameterSenderPort p = requireSender("RTR");
        // Build and send before clearing the binding; a missing route or RA send failure
        // must not silently erase the only S-CSCF destination (TS 29.228 §6.1.3.1 lines 1707-1728).
        SendDiameterRequest request = rtrRequest(impi, impu, deregReason);
        p.send(request);
        SubscriberRecord rec = resolve(impi, impu);
        if (rec != null) {
            deregister(rec);
        }
    }

    /** Push-Profile-Request to the bound S-CSCF, carrying the new User-Data (iFC). */
    public SendDiameterRequest pprRequest(String impi, String impu, String userData) {
        SubscriberRecord rec = resolve(impi, impu);
        requireDestination(rec, "PPR");
        if (userData == null || userData.isBlank()) {
            throw new IllegalArgumentException("PPR User-Data is required for a profile update");
        }
        List<DiameterAvp> wire = requestHead(impi); // no Public-Identity in a PPR
        wire.add(DiameterAvp.octets(CxAvp.USER_DATA, DiameterAvp.VENDOR_3GPP,
                userData.getBytes(java.nio.charset.StandardCharsets.UTF_8), true));
        return new SendDiameterRequest(sessionId(), CxAvp.APPLICATION_ID, CxAvp.PPR,
                scscfHost(rec), scscfRealm(rec), Map.of(), wire);
    }

    public void pushPpr(String impi, String impu, String userData) {
        requireSender("PPR").send(pprRequest(impi, impu, userData));
    }

    /**
     * Destination-Host of RTR/PPR: the Origin-Host the S-CSCF used on its Cx dialogue
     * (TS 29.228 §8.1.1 lines 3086-3097; RFC 6733 §6.1.3). Server-Name is a SIP URI, not
     * a substitute for the stored Diameter client address.
     */
    private static String scscfHost(SubscriberRecord rec) {
        if (rec == null) {
            return null;
        }
        return rec.scscfOriginHost();
    }

    /** Destination-Realm of RTR/PPR is the stored Origin-Realm (RFC 6733 §6.1.3). */
    private static String scscfRealm(SubscriberRecord rec) {
        return rec == null ? null : rec.scscfOriginRealm();
    }

    private static void requireDestination(SubscriberRecord rec, String command) {
        String host = scscfHost(rec);
        String realm = scscfRealm(rec);
        if (host == null || host.isBlank() || realm == null || realm.isBlank()) {
            throw new IllegalStateException(command + " cannot be emitted without the stored Cx Origin-Host/Realm");
        }
    }

    private DiameterSenderPort requireSender(String command) {
        DiameterSenderPort p = sender;
        if (p == null) {
            throw new IllegalStateException(command + " cannot be emitted before diameter-ra is bound");
        }
        return p;
    }

    private static String sessionId() {
        return "cx-init;" + UUID.randomUUID();
    }

    /**
     * Structured Cx answer the lead's DiameterGatewaySbb maps to
     * {@code SendDiameterAnswer}: resultCode stays consistent with Result-Code (268),
     * and {@code structuredAvps} carries the grouped SIP-Auth-Data-Item /
     * Charging-Information AVPs consumed by an Open5GS S-CSCF.
     */
    public record CxResult(long resultCode, Map<Integer, String> avps,
                           List<DiameterAvp> structuredAvps) {
        public CxResult {
            avps = Map.copyOf(avps == null ? Map.of() : avps);
            structuredAvps = structuredAvps == null
                    ? List.of() : List.copyOf(structuredAvps);
        }

        public CxResult(long resultCode, Map<Integer, String> avps) {
            this(resultCode, avps, List.of());
        }

        public static CxResult of(long resultCode, Map<Integer, String> avps) {
            LinkedHashMap<Integer, String> m = new LinkedHashMap<>();
            if (avps != null) {
                m.putAll(avps);
            }
            m.put(CxAvp.RESULT_CODE, Long.toString(resultCode));
            return new CxResult(resultCode, m);
        }

        public static CxResult of(long resultCode, Map<Integer, String> avps,
                                  List<DiameterAvp> structuredAvps) {
            LinkedHashMap<Integer, String> m = new LinkedHashMap<>();
            if (avps != null) {
                m.putAll(avps);
            }
            m.put(CxAvp.RESULT_CODE, Long.toString(resultCode));
            return new CxResult(resultCode, m, structuredAvps);
        }

        public static CxResult ok(Map<Integer, String> avps) {
            return of(CxAvp.SUCCESS, avps);
        }

        public static CxResult ok(Map<Integer, String> avps, List<DiameterAvp> structuredAvps) {
            return of(CxAvp.SUCCESS, avps, structuredAvps);
        }

        public static CxResult error(long resultCode) {
            return of(resultCode, Map.of());
        }

        /**
         * The answer as it goes on the wire (TS 29.229): 3GPP outcomes — UAA registration
         * states, LIA UNREGISTERED_SERVICE, Cx errors 5001/5002 — as Experimental-Result
         * (Vendor-Id 10415) with no Result-Code; base outcomes as Result-Code. The payload
         * leaves as typed AVPs only: the flat map is the in-process contract, and putting it
         * on the wire sent every value (Result-Code included) as an untyped UTF-8 AVP.
         */
        public com.microjainslee.ra.diameter.command.SendDiameterAnswer toAnswer(
                String sessionId, int commandCode, long hopByHop, long endToEnd) {
            List<DiameterAvp> wire = new ArrayList<>();
            wire.add(VENDOR_SPECIFIC_APPLICATION_ID); // mandatory in every Cx answer (TS 29.229 §6.1)
            if (structuredAvps.stream().noneMatch(a -> a.code() == CxAvp.AUTH_SESSION_STATE)) {
                wire.add(DiameterAvp.enum32(CxAvp.AUTH_SESSION_STATE, 0L, 1L, true));
            }
            wire.addAll(structuredAvps);
            java.util.Set<Integer> present = new java.util.HashSet<>();
            for (DiameterAvp a : structuredAvps) {
                present.add(a.code());
            }
            String userName = avps.get(CxAvp.USER_NAME);
            if (userName != null && !present.contains(CxAvp.USER_NAME)) {
                wire.add(DiameterAvp.utf8(CxAvp.USER_NAME, userName));
            }
            String serverName = avps.get(CxAvp.SERVER_NAME);
            if (serverName != null && !present.contains(CxAvp.SERVER_NAME)) {
                wire.add(DiameterAvp.utf8(CxAvp.SERVER_NAME, CxAvp.VENDOR_ID_3GPP, serverName, true));
            }
            String userData = avps.get(CxAvp.USER_DATA);
            if (userData != null && !present.contains(CxAvp.USER_DATA)) {
                wire.add(DiameterAvp.octets(CxAvp.USER_DATA, CxAvp.VENDOR_ID_3GPP,
                        userData.getBytes(java.nio.charset.StandardCharsets.UTF_8), true));
            }
            long rc = resultCode;
            if (experimental(commandCode, resultCode)) {
                wire.add(DiameterAvp.grouped(CxAvp.EXPERIMENTAL_RESULT, 0L, true, List.of(
                        DiameterAvp.u32(CxAvp.VENDOR_ID, 0L, CxAvp.VENDOR_ID_3GPP, true),
                        DiameterAvp.u32(CxAvp.EXPERIMENTAL_RESULT_CODE, 0L, resultCode, true))));
                rc = 0L; // no Result-Code AVP
            }
            return new com.microjainslee.ra.diameter.command.SendDiameterAnswer(sessionId,
                    CxAvp.APPLICATION_ID, commandCode, rc, hopByHop, endToEnd, Map.of(), wire);
        }

        /** Outcomes TS 29.229 reports as Experimental-Result for this command. */
        static boolean experimental(int commandCode, long resultCode) {
            if (resultCode == CxAvp.ERROR_USER_UNKNOWN || resultCode == CxAvp.ERROR_IDENTITIES_DONT_MATCH) {
                return true;
            }
            if (commandCode == 300) { // UAA: FIRST / SUBSEQUENT_REGISTRATION / UNREGISTERED_SERVICE
                return resultCode >= CxAvp.FIRST_REGISTRATION && resultCode <= CxAvp.UNREGISTERED_SERVICE;
            }
            if (commandCode == 301 && resultCode == 2004L) {
                // TS 29.228 §6.1.2.1 lines 1581-1582: SAR can return SUCCESS_SERVER_NAME_NOT_STORED.
                return true;
            }
            if (commandCode == 302 && resultCode == CxAvp.UNREGISTERED_SERVICE) {
                return true;
            }
            // Cx-assigned permanent errors (TS 29.229 §6.2.2): 5001-5009,5011-5012 are defined
            // there and §6.2 requires Experimental-Result (Result-Code absent). 5010 is Void in
            // §6.2.2.10 and RFC 6733 §7.1 assigns it to DIAMETER_NO_COMMON_APPLICATION (base).
            // 5012 is Cx-scoped here (command 300-305) to avoid changing S6a base-code behavior.
            return resultCode >= 5001L && resultCode <= 5009L || resultCode == 5011L
                    || (commandCode >= 300 && commandCode <= 305 && resultCode == 5012L);
        }
    }

    /**
     * S-CSCF selection seam. A production deployment matches Server-Capabilities
     * (604/605) against an S-CSCF pool; the default is single-node (stored or
     * {@link #DEFAULT_SCSCF}).
     */
    @FunctionalInterface
    public interface ScscfPicker {
        String pick(SubscriberRecord rec, String impu, Map<Integer, String> capabilities);
    }

    private SubscriberRecord resolve(String impi, String impu) {
        if (impi != null && !impi.isBlank()) {
            SubscriberRecord rec = repo.findByImpi(impi).orElse(null);
            if (rec != null) {
                return rec;
            }
        }
        if (impu != null && !impu.isBlank()) {
            return repo.findByImpu(impu).orElse(null);
        }
        return null;
    }

    /** One subscriber with the outcome of the TS 29.228 identity checks ({@code error} 0 = associated). */
    private record Resolved(SubscriberRecord record, long error) {}

    /**
     * TS 29.228 §6.3.1 steps 1-3 (also §6.1.1.1 steps 1-3 for UAR and §6.1.2.1 steps 1-2 for SAR):
     * both identities must exist in the HSS, the Public Identity must be a distinct one, and the
     * two must be associated. Never "resolve by IMPI or IMPU, first hit wins": an unknown private
     * identity with a known public one is DIAMETER_ERROR_USER_UNKNOWN, and a private identity of
     * one subscription with the public identity of another is DIAMETER_ERROR_IDENTITIES_DONT_MATCH.
     *
     * <p>A request without Public-Identity keeps the historical private-only lookup (the SBB
     * passes what the peer sent; missing mandatory AVPs are a separate protocol check).</p>
     */
    private Resolved resolveForCx(String impi, String impu) {
        SubscriberRecord byImpi = impi == null || impi.isBlank()
                ? null : repo.findByImpi(impi).orElse(null);
        if (impu == null || impu.isBlank()) {
            return byImpi == null ? new Resolved(null, CxAvp.ERROR_USER_UNKNOWN) : new Resolved(byImpi, 0);
        }
        SubscriberRecord byImpu = repo.findByImpu(impu).orElse(null);
        if (byImpi == null || byImpu == null) {
            return new Resolved(null, CxAvp.ERROR_USER_UNKNOWN);
        }
        // §6.3.1 step 2 / §6.1.1.1 step 2 / §6.1.2.1 step 4: the received Public User Identity
        // must be a distinct Public User Identity of the subscription, not an alias of the
        // query (an IMPI, IMSI or MSISDN that findByImpu may also match). A subscription with
        // no stored IMPU list keeps the legacy single-identity model.
        if (!byImpu.impus().isEmpty() && !isStoredPublicIdentity(byImpu, impu)) {
            return new Resolved(null, CxAvp.ERROR_USER_UNKNOWN);
        }
        if (!byImpi.imsi().digits().equals(byImpu.imsi().digits())) {
            return new Resolved(null, CxAvp.ERROR_IDENTITIES_DONT_MATCH);
        }
        if (!associated(byImpi, impu)) {
            return new Resolved(null, CxAvp.ERROR_IDENTITIES_DONT_MATCH);
        }
        return new Resolved(byImpi, 0);
    }

    /** True when {@code impu} is one of the stored Public User Identities (the implicit set). */
    static boolean isStoredPublicIdentity(SubscriberRecord rec, String impu) {
        String target = normalizeIdentity(impu);
        if (target == null) {
            return false;
        }
        for (String v : rec.impus()) {
            if (target.equals(normalizeIdentity(v))) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when {@code impu} belongs to the IMS subscription of {@code rec}: it is one of the
     * stored Public User Identities (implicit registration set, TS 29.228 §6.5) or is derived
     * from the subscription's own private identity / IMSI / MSISDN.
     */
    static boolean associated(SubscriberRecord rec, String impu) {
        String target = normalizeIdentity(impu);
        if (target == null) {
            return true;
        }
        for (String v : rec.impus()) {
            if (target.equals(normalizeIdentity(v))) {
                return true;
            }
        }
        if (target.equals(normalizeIdentity(rec.impi()))) {
            return true;
        }
        String user = userPart(target);
        return user.equals(rec.imsi().digits())
                || (rec.profile().msisdn() != null && user.equals(rec.profile().msisdn().trim()));
    }

    // ------------------------------------------------------------ TS 33.102 §6.3.5 resync rule

    /**
     * Δ of TS 33.102 Annex C.2.1 (protection against wrap-around): the USIM accepts a received
     * SEQ only when {@code SEQ - SEQ_MS <= Δ}. The profile values of Annex C.3 all choose
     * {@code Δ = 2^28}.
     */
    static final long DELTA = 1L << 28;

    /**
     * TS 33.102 §6.3.5 step 1: SQN_MS from Conc(SQN_MS) = AUTS[0..5] XOR f5*(RAND). This is the
     * concealed value only; MAC-S is verified later (step 4) and only when step 2 asks for it.
     */
    public static long concealedSqnMs(byte[] ki, byte[] opc, byte[] rand, byte[] auts) {
        if (auts == null || auts.length != 14 || rand == null || rand.length != 16) {
            throw new IllegalArgumentException("AUTS must be 14 octets over a 16-octet RAND");
        }
        Milenage.Result f5 = Milenage.compute(ki, opc, rand, new byte[6], new byte[] {0x00, 0x00});
        return Bytes.bytesToSqn(Bytes.xor(Bytes.copy(auts, 0, 6), f5.aks()));
    }

    /**
     * TS 33.102 §6.3.5 step 2 with the USIM rules of Annex C.2: would the USIM accept {@code sqn}
     * (the next SQN_HE) given that its highest accepted sequence number is {@code sqnMs}?
     * Annex C.2.2 (a) requires {@code SEQ > SEQ_MS(i)} and Annex C.2.1 requires
     * {@code SEQ - SEQ_MS <= Δ}; the per-IND array entry is unknown to the HE, so the highest
     * accepted value is used as the bound.
     */
    static boolean usimWouldAccept(long sqn, long sqnMs) {
        long seq = Sqn.seq(sqn);
        long seqMs = Sqn.seq(sqnMs);
        return seq > seqMs && seq - seqMs <= DELTA;
    }

    /**
     * S-CSCF name equality: TS 29.228 §1 (line "When a procedure is required to determine whether
     * two S-CSCF names are equal") says the SIP URI comparison rules of RFC 3261 §19.1.4 apply.
     * This compares scheme and host case-insensitively, userinfo case-sensitively, a missing port
     * as the scheme default, and parameters name-by-name (transport case-insensitively).
     */
    public static boolean sameScscfName(String a, String b) {
        SipUri x = SipUri.parse(a);
        SipUri y = SipUri.parse(b);
        if (x == null || y == null) {
            return x == null && y == null;
        }
        return x.equals(y);
    }

    private static String normalizeIdentity(String v) {
        if (v == null) {
            return null;
        }
        String s = v.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.regionMatches(true, 0, "sip:", 0, 4) || s.regionMatches(true, 0, "sips:", 0, 5)) {
            s = s.substring(s.indexOf(':') + 1);
        }
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    private static String userPart(String normalized) {
        if (normalized == null) {
            return "";
        }
        int at = normalized.indexOf('@');
        return at > 0 ? normalized.substring(0, at) : normalized;
    }

    /**
     * SIP/SIPS URI of RFC 3261 §19.1.4, enough for S-CSCF name comparison: scheme and host
     * case-insensitive, userinfo case-sensitive, a missing port equal to the scheme default
     * (5060/5061), parameters compared as a set. Header fields after {@code ?} are not part of
     * an S-CSCF name and are ignored.
     */
    private record SipUri(String scheme, String user, String host, int port, Map<String, String> params) {

        static SipUri parse(String raw) {
            if (raw == null) {
                return null;
            }
            String s = raw.trim();
            int colon = s.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            String scheme = s.substring(0, colon).toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("sip") && !scheme.equals("sips")) {
                return null;
            }
            String rest = s.substring(colon + 1);
            int question = rest.indexOf('?');
            if (question >= 0) {
                rest = rest.substring(0, question);
            }
            String[] parts = rest.split(";", -1);
            Map<String, String> params = new java.util.LinkedHashMap<>();
            for (int i = 1; i < parts.length; i++) {
                if (parts[i].isEmpty()) {
                    continue;
                }
                int eq = parts[i].indexOf('=');
                String name = (eq < 0 ? parts[i] : parts[i].substring(0, eq))
                        .toLowerCase(java.util.Locale.ROOT);
                String value = eq < 0 ? "" : parts[i].substring(eq + 1);
                if (name.equals("transport")) {
                    value = value.toLowerCase(java.util.Locale.ROOT);
                }
                params.put(name, value);
            }
            String authority = parts[0];
            String user = null;
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                user = authority.substring(0, at);
                authority = authority.substring(at + 1);
            }
            String host;
            int port = -1;
            if (authority.startsWith("[")) {
                int end = authority.indexOf(']');
                if (end < 0) {
                    return null;
                }
                host = authority.substring(0, end + 1);
                if (end + 1 < authority.length() && authority.charAt(end + 1) == ':') {
                    port = port(authority.substring(end + 2));
                }
            } else {
                int c = authority.indexOf(':');
                host = c < 0 ? authority : authority.substring(0, c);
                if (c >= 0) {
                    port = port(authority.substring(c + 1));
                }
            }
            if (host.isEmpty()) {
                return null;
            }
            if (port < 0) {
                port = scheme.equals("sips") ? 5061 : 5060;
            }
            return new SipUri(scheme, user, host.toLowerCase(java.util.Locale.ROOT), port, params);
        }

        private static int port(String raw) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }
    }

    private static String username(String impi, SubscriberRecord rec) {
        if (impi != null && !impi.isBlank()) {
            return impi;
        }
        return rec.impi() != null ? rec.impi() : rec.imsi().digits();
    }

    private static boolean deregistersWithoutStore(int assignmentType) {
        return assignmentType == CxAvp.SAT_TIMEOUT_DEREGISTRATION
                || assignmentType == CxAvp.SAT_USER_DEREGISTRATION
                || assignmentType == CxAvp.SAT_ADMINISTRATIVE_DEREGISTRATION
                || assignmentType == CxAvp.SAT_AUTHENTICATION_FAILURE
                || assignmentType == CxAvp.SAT_AUTHENTICATION_TIMEOUT
                || assignmentType == 11; // DEREGISTRATION_TOO_MUCH_DATA, TS 29.229 §6.3.15
    }

    private static boolean storesServerNameWhileUnregistered(int assignmentType) {
        return assignmentType == CxAvp.SAT_TIMEOUT_DEREGISTRATION_STORE_SERVER_NAME
                || assignmentType == CxAvp.SAT_USER_DEREGISTRATION_STORE_SERVER_NAME;
    }

    /**
     * TS 29.228 IMPU registration state machine, persisted via
     * {@link HssRepository#setImpuRegState} (durable row, never heap-only):
     * <ul>
     *   <li>{@code REGISTRATION}/{@code RE_REGISTRATION} → {@code REGISTERED}, S-CSCF stored.</li>
     *   <li>{@code UNREGISTERED_USER} → server-name stored per TS 29.228 §6.3.4 while the
     *       user stays {@code UNREGISTERED} (services for unregistered users).</li>
     *   <li>{@code *_STORE_SERVER_NAME} deregistrations → {@code UNREGISTERED}, server retained.</li>
     *   <li>plain deregistrations / auth failure → {@code NOT_REGISTERED}, server cleared.</li>
     *   <li>{@code NO_ASSIGNMENT} → query only, no state change.</li>
     * </ul>
     */
    private void applyAssignment(SubscriberRecord rec, String serverName, int assignmentType) {
        boolean hasServer = serverName != null && !serverName.isBlank();
        if (assignmentType == CxAvp.SAT_REGISTRATION || assignmentType == CxAvp.SAT_RE_REGISTRATION) {
            String server = hasServer ? serverName : rec.imsScscfUri();
            if (hasServer) {
                repo.setImsScscf(rec.imsi(), serverName);
                rec.setImsScscfUri(serverName);
            }
            repo.setImpuRegState(rec.imsi(), STATE_REGISTERED, server);
            rec.setImpuRegState(STATE_REGISTERED);
            rec.setScscfUri(server);
        } else if (assignmentType == CxAvp.SAT_UNREGISTERED_USER) {
            // TS 29.228: the HSS stores the received Server-Name; the IMPU remains
            // UNREGISTERED (network-originated services for an unregistered user).
            String server = hasServer ? serverName : rec.imsScscfUri();
            if (hasServer) {
                repo.setImsScscf(rec.imsi(), serverName);
                rec.setImsScscfUri(serverName);
            }
            repo.setImpuRegState(rec.imsi(), STATE_UNREGISTERED, server);
            rec.setImpuRegState(STATE_UNREGISTERED);
            rec.setScscfUri(server);
        } else if (storesServerNameWhileUnregistered(assignmentType)) {
            // Deregistered, but the S-CSCF name is retained (store-server-name types).
            repo.setImpuRegState(rec.imsi(), STATE_UNREGISTERED, rec.imsScscfUri());
            rec.setImpuRegState(STATE_UNREGISTERED);
            rec.setScscfUri(rec.imsScscfUri());
        } else if (deregistersWithoutStore(assignmentType)) {
            deregister(rec);
        }
        // SAT_NO_ASSIGNMENT (and unknown values): no state change.
    }

    /** Deregistration (SAR dereg types and RTR) → NOT_REGISTERED, stored S-CSCF and route cleared. */
    private void deregister(SubscriberRecord rec) {
        repo.setImsScscf(rec.imsi(), null);
        repo.setScscfRoute(rec.imsi(), new HssRepository.ScscfRoute(null, null, null));
        repo.setImpuRegState(rec.imsi(), STATE_NOT_REGISTERED, null);
        rec.setImsScscfUri(null);
        rec.setScscfOriginHost(null);
        rec.setScscfOriginRealm(null);
        rec.setImpuRegState(STATE_NOT_REGISTERED);
        rec.setScscfUri(null);
    }

    private static void put(Map<Integer, String> avps, int code, String value) {
        if (value != null && !value.isBlank()) {
            avps.put(code, value);
        }
    }

    private static byte[] random16() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        return b;
    }
}
