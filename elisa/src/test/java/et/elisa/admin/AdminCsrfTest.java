package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AdminCsrfTest {

    @Test
    void tokenIsStableForTheSameMaterial() {
        String a = AdminCsrf.token("session:abc");
        assertEquals(a, AdminCsrf.token("session:abc"));
        assertFalse(a.isBlank());
    }

    @Test
    void differentMaterialMeansDifferentToken() {
        assertFalse(AdminCsrf.token("session:abc").equals(AdminCsrf.token("session:abd")));
        assertFalse(AdminCsrf.token("session:abc").equals(AdminCsrf.token("key:abc")));
    }

    @Test
    void validatesOnlyTheOwnToken() {
        String material = AdminCsrf.material("abc", "key");
        assertTrue(AdminCsrf.valid(material, AdminCsrf.token(material)));
        assertFalse(AdminCsrf.valid(material, AdminCsrf.token(AdminCsrf.material("other", "key"))));
        assertFalse(AdminCsrf.valid(material, ""));
        assertFalse(AdminCsrf.valid(material, null));
    }

    @Test
    void noCredentialsMeansNoToken() {
        assertEquals("", AdminCsrf.material(null, null));
        assertEquals("", AdminCsrf.material("", ""));
        assertEquals("", AdminCsrf.token(""));
        assertFalse(AdminCsrf.valid("", "anything"));
    }

    @Test
    void sessionWinsOverKey() {
        assertEquals("session:s", AdminCsrf.material("s", "k"));
        assertEquals("key:k", AdminCsrf.material(null, "k"));
    }
}
