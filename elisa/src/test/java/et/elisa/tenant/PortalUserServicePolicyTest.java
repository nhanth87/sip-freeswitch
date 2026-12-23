package et.elisa.tenant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;

/** S13: one password policy for every console user (the users page used to accept 1 char). */
class PortalUserServicePolicyTest {

    @Test
    void shortPasswordsAreRefused() {
        WebApplicationException ex = assertThrows(WebApplicationException.class,
                () -> PortalUserService.requirePolicy("1234567"));
        assertEquals(400, ex.getResponse().getStatus());
        assertTrue(String.valueOf(ex.getMessage()).contains("8"), ex.getMessage());
    }

    @Test
    void blankAndNullAreRefused() {
        assertEquals(400, assertThrows(WebApplicationException.class,
                () -> PortalUserService.requirePolicy("")).getResponse().getStatus());
        assertEquals(400, assertThrows(WebApplicationException.class,
                () -> PortalUserService.requirePolicy("        ")).getResponse().getStatus());
        assertEquals(400, assertThrows(WebApplicationException.class,
                () -> PortalUserService.requirePolicy(null)).getResponse().getStatus());
    }

    @Test
    void eightCharactersAreAccepted() {
        assertDoesNotThrow(() -> PortalUserService.requirePolicy("12345678"));
        assertDoesNotThrow(() -> PortalUserService.requirePolicy("correct horse battery"));
    }
}
