package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** S6: CSRF token injection into console pages, and output escaping. */
class AdminPageRendererTest {

    @Test
    void postFormsGetTheMetaTagAndAHiddenField() {
        String html = "<html><head></head><body>"
                + "<form method=\"post\" action=\"/a\"></form>"
                + "<form class=\"x\" action=\"/b\" method=\"POST\"></form>"
                + "<form method=\"get\" action=\"/c\"></form>"
                + "</body></html>";
        String out = AdminPageRenderer.injectCsrf(html, Map.of("{{CSRF_TOKEN}}", "tok"));
        assertTrue(out.contains("<meta name=\"sf-csrf\" content=\"tok\"/>"));
        assertEquals(2, count(out, "<input type=\"hidden\" name=\"csrf\" value=\"tok\"/>"));
        int getForm = out.indexOf("method=\"get\"");
        assertFalse(out.substring(getForm).contains("name=\"csrf\""),
                "GET forms must not carry the token");
    }

    @Test
    void formsThatAlreadyCarryACsrfFieldAreNotDuplicated() {
        String html = "<form method=\"post\" action=\"/a\">"
                + "<input type=\"hidden\" name=\"csrf\" value=\"explicit\"/>"
                + "</form>";
        String out = AdminPageRenderer.injectCsrf(html, Map.of("{{CSRF_TOKEN}}", "tok"));
        assertEquals(1, count(out, "name=\"csrf\""));
        assertTrue(out.contains("value=\"explicit\""));
    }

    @Test
    void noTokenMeansNoInjection() {
        String html = "<form method=\"post\"></form>";
        assertEquals(html, AdminPageRenderer.injectCsrf(html, Map.of()));
        assertEquals(html, AdminPageRenderer.injectCsrf(html, Map.of("{{CSRF_TOKEN}}", "")));
        assertEquals(html, AdminPageRenderer.injectCsrf(html, null));
    }

    @Test
    void escapingCoversBothQuoteChars() {
        assertEquals("&lt;a b=&quot;x&quot; c=&#39;y&#39;&gt; &amp;",
                AdminPageRenderer.esc("<a b=\"x\" c='y'> &"));
        assertEquals("", AdminPageRenderer.esc(null));
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        int i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}
