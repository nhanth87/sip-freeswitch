package et.elisa.epc;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One answer (or transport failure) of the EPC admin API.
 *
 * <p>{@code status} is the HTTP status, or {@code 0} when no HTTP answer was
 * received ({@code error} then carries the reason: refused, timeout, ...).
 * {@code json} is the parsed body when it was valid JSON, otherwise
 * {@code null}; the raw body is kept for display, always escaped and already
 * redacted of the admin key by {@link EpcAdminClient}.</p>
 */
public record EpcResponse(
        String node,
        String method,
        String path,
        int status,
        String body,
        Object json,
        String error,
        long elapsedMs,
        Instant at) {

    public boolean hasHttpAnswer() {
        return status > 0;
    }

    public boolean ok() {
        return error == null && status >= 200 && status < 300;
    }

    public boolean unauthorized() {
        return status == 401;
    }

    public boolean unavailable() {
        return status == 503;
    }

    public boolean notFound() {
        return status == 404;
    }

    public boolean conflict() {
        return status == 409;
    }

    public boolean badRequest() {
        return status == 400;
    }

    /** Parsed body as an object, empty when it was not a JSON object. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> object() {
        return json instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** A list field of the parsed body, empty when absent or not a list. */
    public List<Object> list(String field) {
        Object v = object().get(field);
        return v instanceof List<?> l ? List.copyOf(l) : List.of();
    }

    /** Field of the parsed body as text, empty when absent. */
    public String text(String field) {
        Object v = object().get(field);
        return v == null ? "" : String.valueOf(v);
    }

    /** Short one-line state used by the console. */
    public String state() {
        if (error != null && status == 0) {
            return error.startsWith("timeout") ? "TIMEOUT" : "UNREACHABLE";
        }
        return switch (status) {
            case 200, 201, 202, 204 -> "OK";
            case 400 -> "BAD REQUEST";
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT FOUND";
            case 409 -> "CONFLICT";
            case 503 -> "UNAVAILABLE";
            default -> status > 0 ? "HTTP " + status : "UNREACHABLE";
        };
    }
}
