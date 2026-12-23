package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S10.5: redirect codes become visible, escaped notices. */
class AdminNoticesTest {

    @Test
    void knownCodesBecomeSentences() {
        assertTrue(AdminNotices.errorMessage("keys").contains("Ki"));
        assertTrue(AdminNotices.errorMessage("throttled").contains("failed logins"));
        assertEquals("Request failed: weird", AdminNotices.errorMessage("weird"));
        assertEquals("", AdminNotices.errorMessage(null));
        assertEquals("", AdminNotices.errorMessage("  "));
    }

    @Test
    void noticesAreEscapedNotRawHtml() {
        String html = AdminNotices.errorNotice("<script>alert(1)</script>");
        assertFalse(html.contains("<script>"));
        assertTrue(html.contains("&lt;script&gt;"));
        assertTrue(html.contains("notice-error"));
    }

    @Test
    void successAndEmptyCodes() {
        assertTrue(AdminNotices.successNotice("acme-1").contains("Saved: acme-1"));
        assertTrue(AdminNotices.successNotice("1").contains("Saved."));
        assertEquals("", AdminNotices.successNotice(null));
        assertEquals("", AdminNotices.errorNotice(null));
    }

    @Test
    void fillSetsBothTokens() {
        Map<String, String> vars = new HashMap<>();
        AdminNotices.fill(vars, "cidr", "acme-1");
        assertTrue(vars.get("{{NOTICE}}").contains("CIDR"));
        assertTrue(vars.get("{{SUCCESS_BANNER}}").contains("acme-1"));
        AdminNotices.fill(vars, null, null);
        assertEquals("", vars.get("{{NOTICE}}"));
        assertEquals("", vars.get("{{SUCCESS_BANNER}}"));
    }
}
