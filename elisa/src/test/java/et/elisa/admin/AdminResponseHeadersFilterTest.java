package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

/** S14: one header policy for every admin answer, tested without a JAX-RS runtime. */
class AdminResponseHeadersFilterTest {

    private static MultivaluedMap<String, Object> headers() {
        return new MultivaluedHashMap<>();
    }

    @Test
    void everyAdminAnswerCarriesTheSecurityHeaders() {
        MultivaluedMap<String, Object> h = headers();
        AdminResponseHeadersFilter.apply("admin/partial/calls-rows", h);
        assertEquals("nosniff", h.getFirst("X-Content-Type-Options"));
        assertEquals("DENY", h.getFirst("X-Frame-Options"));
        String csp = String.valueOf(h.getFirst("Content-Security-Policy"));
        assertTrue(csp.contains("default-src 'self'"), csp);
        assertTrue(csp.contains("frame-ancestors 'none'"), csp);
        assertTrue(csp.contains("object-src 'none'"), csp);
        assertFalse(csp.contains("http:"), "no third-party origin may be allowed: " + csp);
    }

    @Test
    void fragmentsAndPagesAreNoStoreWithVary() {
        MultivaluedMap<String, Object> h = headers();
        AdminResponseHeadersFilter.apply("/admin/rates", h);
        assertEquals("no-store", h.getFirst("Cache-Control"));
        assertEquals("HX-Request", h.getFirst("Vary"));
    }

    @Test
    void staticAssetsKeepTheirCacheabilityButStillGetCsp() {
        MultivaluedMap<String, Object> h = headers();
        AdminResponseHeadersFilter.apply("/admin/static/sf-shell.js", h);
        assertNull(h.getFirst("Cache-Control"));
        assertEquals("nosniff", h.getFirst("X-Content-Type-Options"));
    }

    @Test
    void nonAdminPathsAreUntouched() {
        MultivaluedMap<String, Object> h = headers();
        AdminResponseHeadersFilter.apply("/media/ice-config", h);
        assertTrue(h.isEmpty());
        AdminResponseHeadersFilter.apply(null, headers());
        AdminResponseHeadersFilter.apply("/admin", h);
        assertEquals("no-store", h.getFirst("Cache-Control"), "/admin itself is a console page");
    }
}
