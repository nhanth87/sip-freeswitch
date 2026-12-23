package et.epc.host.admin;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Error responses of the EPC admin API: {@code 400} bad input (with the field
 * name), {@code 404} unknown target, {@code 409} duplicate, {@code 503} when the
 * EPC datastore or admin surface is not available.
 */
final class EpcAdminErrors {

    private EpcAdminErrors() {
    }

    static WebApplicationException badRequest(String field, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "bad input: " + field + " " + reason);
        body.put("field", field);
        body.put("status", 400);
        return of(Response.Status.BAD_REQUEST, body);
    }

    static WebApplicationException notFound(String type, String id) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", type + " not found: " + id);
        body.put("status", 404);
        return of(Response.Status.NOT_FOUND, body);
    }

    static WebApplicationException conflict(String type, String id, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", type + " already exists: " + id + (reason == null ? "" : " (" + reason + ")"));
        body.put("status", 409);
        return of(Response.Status.CONFLICT, body);
    }

    static WebApplicationException unavailable(String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", reason);
        body.put("status", 503);
        return of(Response.Status.SERVICE_UNAVAILABLE, body);
    }

    static WebApplicationException of(Response.Status status, Map<String, Object> body) {
        return new WebApplicationException(Response.status(status)
                .entity(body)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .build());
    }
}
