package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.crypto.Bytes;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies the grouped Cx answers CxService now produces for an Open5GS S-CSCF:
 * MAR→MAA SIP-Auth-Data-Item(612) with 3GPP leaves, SAR→SAA
 * Charging-Information(618), and UAA FIRST/SUBSEQUENT registration codes.
 * No Postgres.
 */
class CxStructuredAvpTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    private static SubscriberProfile profile() {
        return new SubscriberProfile(IMSI, "1234567890", true, new PlmnId("001", "01"),
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0);
    }

    private static CxService cx(HeapHssRepository repo) {
        HeapSecretStore secrets = new HeapSecretStore();
        secrets.put(IMSI, Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc"),
                Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1"), Bytes.parseHex("8000"));
        return new CxService(repo, secrets);
    }

    private static DiameterAvp find(List<DiameterAvp> avps, int code) {
        return avps.stream().filter(a -> a.code() == code).findFirst().orElse(null);
    }

    private static DiameterAvp child(DiameterAvp group, int code) {
        return group.children().stream()
                .filter(a -> a.code() == code).findFirst().orElse(null);
    }

    private static long experimentalResult(com.microjainslee.ra.diameter.command.SendDiameterAnswer answer) {
        assertEquals(0L, answer.resultCode(), "Cx-assigned result is not a base Result-Code");
        DiameterAvp group = answer.avpsStructured().stream()
                .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT).findFirst().orElseThrow();
        assertEquals(DiameterAvp.Type.GROUPED, group.type());
        assertEquals(CxAvp.VENDOR_ID_3GPP, child(group, CxAvp.VENDOR_ID).asUnsigned32());
        return child(group, CxAvp.EXPERIMENTAL_RESULT_CODE).asUnsigned32();
    }

    @Test
    void marGroupsSipAuthDataItemWith3gppLeaves() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(), 0));
        CxService.CxResult r = cx(repo).mar(IMSI.digits(), null);
        assertEquals(CxAvp.SUCCESS, r.resultCode());

        DiameterAvp sadi = find(r.structuredAvps(), CxAvp.SIP_AUTH_DATA_ITEM);
        assertNotNull(sadi, "SIP-Auth-Data-Item(612) must be present");
        assertEquals(CxAvp.SIP_AUTH_DATA_ITEM, sadi.code());
        assertEquals(DiameterAvp.VENDOR_3GPP, sadi.vendorId());
        assertEquals(DiameterAvp.Type.GROUPED, sadi.type());

        DiameterAvp scheme = child(sadi, CxAvp.SIP_AUTHENTICATION_SCHEME);
        assertEquals(CxAvp.SCHEME_AKA_V1_MD5, scheme.asUtf8());
        DiameterAvp authenticate = child(sadi, CxAvp.SIP_AUTHENTICATE);
        assertEquals(32, authenticate.asOctets().length, "RAND||AUTN, binary (TS 29.229 §6.3.10)");
        DiameterAvp authorization = child(sadi, CxAvp.SIP_AUTHORIZATION);
        assertEquals(8, authorization.asOctets().length, "XRES, binary (§6.3.11)");
        assertEquals(child(sadi, CxAvp.CONFIDENTIALITY_KEY).asOctets().length, 16);
        assertEquals(child(sadi, CxAvp.INTEGRITY_KEY).asOctets().length, 16);
        // Vendor/M bits on the octet leaves.
        assertEquals(DiameterAvp.VENDOR_3GPP,
                child(sadi, CxAvp.CONFIDENTIALITY_KEY).vendorId());

        DiameterAvp publicId = find(r.structuredAvps(), CxAvp.PUBLIC_IDENTITY);
        assertEquals(null, publicId, "the MAR named no Public-Identity, and a private identity is not one");
        DiameterAvp sessionState = find(r.structuredAvps(), CxAvp.AUTH_SESSION_STATE);
        assertNotNull(sessionState, "Auth-Session-State(277)");
        assertEquals(1L, sessionState.asUnsigned32());
    }

    @Test
    void sarGroupsChargingInformation() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(), 0));
        repo.saveImsIdentity(IMSI, "user@ims.lab", List.of("sip:user@ims.lab"), "{}");
        CxService.CxResult r = cx(repo).sar(IMSI.digits(), "sip:user@ims.lab",
                "sip:scscf.ims.lab:5060", CxAvp.SAT_REGISTRATION);
        assertEquals(CxAvp.SUCCESS, r.resultCode());

        DiameterAvp charging = find(r.structuredAvps(), CxAvp.CHARGING_INFORMATION);
        assertNotNull(charging, "Charging-Information(618) must be present");
        assertEquals(CxAvp.CHARGING_INFORMATION, charging.code());
        assertEquals(DiameterAvp.VENDOR_3GPP, charging.vendorId());
        assertEquals(DiameterAvp.Type.GROUPED, charging.type());

        DiameterAvp saaState = find(r.structuredAvps(), CxAvp.AUTH_SESSION_STATE);
        assertNotNull(saaState, "SAA must carry Auth-Session-State(277)");
        assertEquals(1L, saaState.asUnsigned32());

        assertEquals(CxService.PRIMARY_CCF,
                child(charging, CxAvp.PRIMARY_CHARGING_COLLECTION_FUNCTION_NAME).asUtf8());
        assertEquals(CxService.SECONDARY_CCF,
                child(charging, CxAvp.SECONDARY_CHARGING_COLLECTION_FUNCTION_NAME).asUtf8());

        DiameterAvp publicId = find(r.structuredAvps(), CxAvp.PUBLIC_IDENTITY);
        assertEquals(null, publicId, "TS 29.229 §6.1.4: no Public-Identity in an SAA");
        DiameterAvp first = r.toAnswer("s", 301, 1, 2).avpsStructured().get(0);
        assertEquals(260, first.code(), "Vendor-Specific-Application-Id is mandatory");
        assertEquals(List.of(10_415L, CxAvp.APPLICATION_ID), first.children().stream().map(DiameterAvp::asUnsigned32).toList());
        assertTrue(r.toAnswer("s", 301, 1, 2).avpsStructured().stream().noneMatch(a -> a.code() == CxAvp.PUBLIC_IDENTITY));
    }

    @Test
    void uarFirstRegistrationThenSubsequent() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(), 0));
        CxService service = cx(repo);

        // No S-CSCF bound yet -> FIRST_REGISTRATION (Experimental-Result 2001).
        CxService.CxResult first = service.uar(IMSI.digits(), null);
        assertEquals(CxAvp.FIRST_REGISTRATION, first.resultCode());
        DiameterAvp uaaState = find(first.structuredAvps(), CxAvp.AUTH_SESSION_STATE);
        assertNotNull(uaaState, "UAA must carry Auth-Session-State(277)");
        assertEquals(1L, uaaState.asUnsigned32());
        assertEquals("sip:scscf.ims.lab:5060", first.avps().get(CxAvp.SERVER_NAME));

        // Bind an S-CSCF -> next UAR is a re-registration -> SUBSEQUENT (Experimental-Result 2002).
        service.assignScscf(IMSI, "sip:scscf.ims.lab:5060");
        CxService.CxResult subsequent = service.uar(IMSI.digits(), null);
        assertEquals(CxAvp.SUBSEQUENT_REGISTRATION, subsequent.resultCode());
        assertEquals("sip:scscf.ims.lab:5060", subsequent.avps().get(CxAvp.SERVER_NAME));
    }

    @Test
    void uarUnknownUserIsUserUnknown() {
        CxService.CxResult r = cx(new HeapHssRepository()).uar(IMSI.digits(), null);
        assertEquals(CxAvp.ERROR_USER_UNKNOWN, r.resultCode());
    }

    @Test
    void lirCarriesAuthSessionState() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(), 0));
        repo.saveImsIdentity(IMSI, "impi@001.01", List.of("sip:user@001.01"), "{}");
        repo.setImsScscf(IMSI, "sip:scscf.ims.lab:5060");
        CxService.CxResult r = cx(repo).lir("sip:user@001.01");
        assertEquals(CxAvp.SUCCESS, r.resultCode());
        DiameterAvp state = find(r.structuredAvps(), CxAvp.AUTH_SESSION_STATE);
        assertNotNull(state, "LIA must carry Auth-Session-State(277)");
        assertEquals(1L, state.asUnsigned32());
    }

    @Test
    void uarHandsOutTheConfiguredScscfUntilOneIsAssigned() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(), 0));
        CxService service = new CxService(repo, null, CxService.servingOr("sip:scscf:5060"));
        assertEquals("sip:scscf:5060", service.uar(IMSI.digits(), null).avps().get(CxAvp.SERVER_NAME));
        service.assignScscf(IMSI, "sip:scscf-2:5060");
        assertEquals("sip:scscf-2:5060", service.uar(IMSI.digits(), null).avps().get(CxAvp.SERVER_NAME),
                "the serving S-CSCF wins");
    }

    @Test
    void maaOfAnAssignedSubscriberCarriesNoServerName() {
        HeapHssRepository repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(), 0));
        CxService service = cx(repo);
        service.assignScscf(IMSI, "sip:scscf.ims.lab:5060");

        CxService.CxResult maa = service.mar(IMSI.digits(), null);
        assertEquals(CxAvp.SUCCESS, maa.resultCode());
        // TS 29.229 §6.1.8 — Server-Name is not an MAA AVP; with the M-bit a peer rejects the answer.
        assertTrue(maa.structuredAvps().stream().noneMatch(a -> a.code() == CxAvp.SERVER_NAME));
        DiameterAvp items = find(maa.structuredAvps(), CxAvp.SIP_NUMBER_AUTH_ITEMS);
        assertNotNull(items);
        assertEquals(1L, items.asUnsigned32());
    }

    /** TS 29.229 §6.2 lines 1167-1170, §6.4.2 line 2301; RFC 6733 §7.1 lines 5239-5242. */
    @Test
    void answersUseExperimentalResultForCxCodesAndBaseResultCodeFor5010() {
        CxService.CxResult firstRegistration = CxService.CxResult.of(
                CxAvp.FIRST_REGISTRATION, java.util.Map.of(), List.of());
        var uaa = firstRegistration.toAnswer("u", 300, 1, 2);
        assertEquals(CxAvp.FIRST_REGISTRATION, experimentalResult(uaa));
        assertEquals(2004L, experimentalResult(CxService.CxResult.of(2004L, java.util.Map.of())
                .toAnswer("sa4", 301, 11, 12)),
                "TS 29.228 §6.1.2.1: SAR server-name-not-stored is a Cx Experimental-Result");

        var maaSuccess = CxService.CxResult.ok(java.util.Map.of())
                .toAnswer("maa", 303, 15, 16);
        assertEquals(CxAvp.SUCCESS, maaSuccess.resultCode(), "MAA success is base DIAMETER_SUCCESS");
        assertTrue(maaSuccess.avpsStructured().stream()
                .noneMatch(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT));

        var identitiesMismatch = CxService.CxResult.error(CxAvp.ERROR_IDENTITIES_DONT_MATCH)
                .toAnswer("m", 303, 3, 4);
        assertEquals(CxAvp.ERROR_IDENTITIES_DONT_MATCH, experimentalResult(identitiesMismatch));

        var unsupportedData = CxService.CxResult.error(5009L).toAnswer("p", 305, 5, 6);
        assertEquals(5009L, experimentalResult(unsupportedData));
        assertEquals(5011L, experimentalResult(CxService.CxResult.error(5011L)
                .toAnswer("f", 305, 17, 18)));

        // 5012 is defined in TS 29.229 §6.2.2.12, so §6.2 requires Experimental-Result.
        // (RFC 6733 §7.1 names 5012 as base DIAMETER_UNABLE_TO_COMPLY, but Cx §6.2 governs.)
        assertEquals(5012L, experimentalResult(CxService.CxResult.error(CxAvp.UNABLE_TO_COMPLY)
                .toAnswer("e", 303, 7, 8)),
                "TS 29.229 §6.2.2.12/§6.2: 5012 is Cx-defined => Experimental-Result");

        // 5010 is Void in TS 29.229 §6.2.2.10 and RFC 6733 DIAMETER_NO_COMMON_APPLICATION;
        // it is not a 3GPP Experimental-Result-Code, despite lying between 5001 and 5011.
        var noCommonApplication = CxService.CxResult.error(5010L).toAnswer("b", 303, 9, 10);
        assertEquals(5010L, noCommonApplication.resultCode());
        assertTrue(noCommonApplication.avpsStructured().stream()
                .noneMatch(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT));
    }

    /** TS 29.229 §6.3.16 lines 1666-1677: Reason-Code is a child of grouped Deregistration-Reason. */
    @Test
    void rtrModelKeepsDeregistrationReasonGrouped() {
        CxService.CxResult rtr = new CxService(new HeapHssRepository())
                .rtr("impi@ims.lab", "sip:user@ims.lab", 0);
        assertTrue(!rtr.avps().containsKey(CxAvp.DEREGISTRATION_REASON),
                "the flat map must not encode Reason-Code as a scalar");
        DiameterAvp group = find(rtr.structuredAvps(), CxAvp.DEREGISTRATION_REASON);
        assertNotNull(group);
        assertEquals(DiameterAvp.Type.GROUPED, group.type());
        assertEquals(CxAvp.REASON_CODE, child(group, CxAvp.REASON_CODE).code());
        assertEquals(0L, child(group, CxAvp.REASON_CODE).asUnsigned32());
    }
}
