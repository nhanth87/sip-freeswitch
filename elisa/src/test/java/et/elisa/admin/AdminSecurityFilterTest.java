package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * S7: the console must not accept an API key from the query string (it leaks into
 * logs, history and referrers). The filter answers 400 before any route runs.
 */
class AdminSecurityFilterTest {

    private record Call(ContainerRequestContext context, AtomicReference<Response> aborted) {
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        return null;
    }

    private static Call request(String path, String queryKey) {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        if (queryKey != null) {
            query.add("key", queryKey);
        }
        UriInfo uri = (UriInfo) Proxy.newProxyInstance(UriInfo.class.getClassLoader(),
                new Class<?>[] {UriInfo.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getPath" -> path;
                    case "getQueryParameters" -> query;
                    default -> defaultValue(method.getReturnType());
                });
        AtomicReference<Response> aborted = new AtomicReference<>();
        ContainerRequestContext ctx = (ContainerRequestContext) Proxy.newProxyInstance(
                ContainerRequestContext.class.getClassLoader(),
                new Class<?>[] {ContainerRequestContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUriInfo" -> uri;
                    case "abortWith" -> {
                        aborted.set((Response) args[0]);
                        yield null;
                    }
                    default -> defaultValue(method.getReturnType());
                });
        return new Call(ctx, aborted);
    }

    @Test
    void queryStringKeyIsRejectedWith400() {
        Call call = request("admin/apply", "the-key");
        new AdminSecurityFilter().filter(call.context());
        assertNotNull(call.aborted().get());
        assertEquals(400, call.aborted().get().getStatus());
    }

    @Test
    void headerAndCookieCallersPass() {
        Call noKey = request("admin/apply", null);
        new AdminSecurityFilter().filter(noKey.context());
        assertNull(noKey.aborted().get());

        Call emptyKey = request("admin/apply", "");
        new AdminSecurityFilter().filter(emptyKey.context());
        assertNull(emptyKey.aborted().get(), "an empty query value is not a credential; keyOk rejects it");
        assertFalse(AdminCredentials.keyOk("configured", "configured", ""));
    }

    @Test
    void publicAssetsAndNonAdminPathsAreExempt() {
        Call asset = request("admin/static/app.js", "whatever");
        new AdminSecurityFilter().filter(asset.context());
        assertNull(asset.aborted().get());

        Call media = request("media/ice-config", "whatever");
        new AdminSecurityFilter().filter(media.context());
        assertNull(media.aborted().get());
    }

    @Test
    void blankConfiguredKeyNeverAuthenticates() {
        assertTrue(AdminCredentials.keyOk("k", "k", null));
        assertFalse(AdminCredentials.keyOk("", "", null), "S3: empty configured key is disabled");
        assertFalse(AdminCredentials.keyOk(null, "anything", null));
        assertFalse(AdminCredentials.keyOk("k", "", null));
        assertFalse(AdminCredentials.keyOk("k", "k", "k"), "S7: query-string key is refused");
    }
}
