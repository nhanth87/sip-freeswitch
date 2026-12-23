package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;

/**
 * W15 subscriber-key policy: a node may never invent AKA material — explicit
 * ki/opc are required outside the lab switch; inside it the public TS 35.208 test
 * pair is used and the fallback is marked.
 */
class AdminKeyPolicyTest {

    private static final String KI = "11112222333344445555666677778888";
    private static final String OPC = "9999aaaabbbbccccddddeeeeffff0000";

    @Test
    void theLabPairIsTheTs35208TestSet1() {
        // TS 35.208 §4.3.1 test set 1: K and OPC exactly as printed in the spec text.
        assertEquals("465b5ce8b199b49faa5f0a2ee238a6bc", ImsAdminRoutes.LAB_KI);
        assertEquals("cd63cb71954a9f4e48a5994e37a02baf", ImsAdminRoutes.LAB_OPC);
        assertEquals(ImsAdminRoutes.LAB_KI, ProfileAdminRoutes.LAB_KI);
        assertEquals(ImsAdminRoutes.LAB_OPC, ProfileAdminRoutes.LAB_OPC);
    }

    @Test
    void explicitKeyMaterialPassesThroughOutsideTheLab() {
        ImsAdminRoutes.Keys keys = ImsAdminRoutes.resolveKeyMaterial(KI, OPC, false);
        assertEquals(KI, keys.kiHex());
        assertEquals(OPC, keys.opcHex());
        assertFalse(keys.labFallback());

        ProfileAdminRoutes.Keys profile = ProfileAdminRoutes.resolveKeyMaterial(KI, OPC, false);
        assertNotNull(profile);
        assertEquals(KI, profile.kiHex());
        assertFalse(profile.labFallback());
    }

    @Test
    void missingKeyMaterialIsRejectedOutsideTheLab() {
        WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> ImsAdminRoutes.resolveKeyMaterial(null, OPC, false));
        assertEquals(400, e.getResponse().getStatus());
        assertTrue(e.getMessage().contains("no default keys"), e.getMessage());

        assertNull(ProfileAdminRoutes.resolveKeyMaterial(null, OPC, false));
        assertNull(ProfileAdminRoutes.resolveKeyMaterial(KI, "  ", false));
    }

    @Test
    void labSwitchFallsBackToThePublicTestPair() {
        ImsAdminRoutes.Keys keys = ImsAdminRoutes.resolveKeyMaterial(null, null, true);
        assertEquals(ImsAdminRoutes.LAB_KI, keys.kiHex());
        assertEquals(ImsAdminRoutes.LAB_OPC, keys.opcHex());
        assertTrue(keys.labFallback());

        ProfileAdminRoutes.Keys profile = ProfileAdminRoutes.resolveKeyMaterial(null, null, true);
        assertNotNull(profile);
        assertEquals(ProfileAdminRoutes.LAB_KI, profile.kiHex());
        assertTrue(profile.labFallback());
    }

    @Test
    void labSwitchNeverOverridesExplicitMaterial() {
        ImsAdminRoutes.Keys keys = ImsAdminRoutes.resolveKeyMaterial(KI, OPC, true);
        assertEquals(KI, keys.kiHex());
        assertFalse(keys.labFallback());
    }
}
