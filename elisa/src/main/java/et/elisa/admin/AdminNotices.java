package et.elisa.admin;

import java.util.Map;

/**
 * Renders the {@code ?error=}/{@code ?created=}/{@code ?saved=} query values that the
 * admin POST handlers already redirect with (S10.5). Every value is escaped: a notice
 * may carry an exception message, but never raw HTML from the request.
 */
public final class AdminNotices {

    private AdminNotices() {
    }

    public static void fill(Map<String, String> vars, String error, String success) {
        if (vars == null) {
            return;
        }
        vars.put("{{NOTICE}}", errorNotice(error));
        vars.put("{{SUCCESS_BANNER}}", successNotice(success));
    }

    public static String errorNotice(String code) {
        String message = errorMessage(code);
        return message.isEmpty() ? "" : "<p class=\"notice notice-error\">" + esc(message) + "</p>";
    }

    public static String successNotice(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        String c = code.trim();
        String message = switch (c) {
            case "1", "true" -> "Saved.";
            default -> "Saved: " + c;
        };
        return "<p class=\"notice notice-ok\">" + esc(message) + "</p>";
    }

    /** Known redirect codes get a sentence; anything else is shown escaped. */
    public static String errorMessage(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        return switch (code.trim()) {
            case "invalid" -> "Login failed: unknown user, wrong password or a disabled account.";
            case "throttled" -> "Too many failed logins. Wait for the retry window, then try again.";
            case "fields" -> "Required fields are missing.";
            case "tenant" -> "Unknown tenant id.";
            case "keys" -> "Ki and OPc are required outside the lab switch.";
            case "password" -> "A SIP password of at least 8 characters is required.";
            case "name" -> "Rule name is required (max 64 characters).";
            case "destination" -> "Destination must be a valid regular expression (max 255 characters).";
            case "rule-action" -> "Action is required (max 255 characters, no line breaks).";
            case "cidr", "cidr-invalid" -> "CIDR is not a valid IPv4/IPv6 address with prefix.";
            case "action" -> "Action must be allow or deny.";
            case "port" -> "Peer port must be a number between 1 and 65535.";
            case "priority" -> "Priority must be a number between 1 and 1000.";
            case "kind" -> "Kind must be ISC, MRF or PSTN.";
            case "transport" -> "Transport must be UDP, TCP or TLS.";
            case "1", "400" -> "Request rejected (400).";
            case "401" -> "Authentication required (401).";
            case "403" -> "Forbidden for this role or tenant (403).";
            case "404" -> "Not found (404).";
            case "409" -> "Conflict with an existing record (409).";
            default -> "Request failed: " + code.trim();
        };
    }

    private static String esc(String s) {
        return AdminPageRenderer.esc(s);
    }
}
