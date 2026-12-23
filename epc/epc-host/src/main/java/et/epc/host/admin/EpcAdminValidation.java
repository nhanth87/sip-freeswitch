package et.epc.host.admin;

import et.epc.api.Imsi;
import java.util.Locale;

/**
 * Input validation for the EPC admin API. Every check cites the clause it
 * follows; the ranges the task fixes (IMSI 14-15 digits, E.164 MSISDN, 32-hex
 * keys) sit on top of the 3GPP definitions.
 */
final class EpcAdminValidation {

    private EpcAdminValidation() {
    }

    /**
     * IMSI, 14-15 digits (TASK W6). The S6a User-Name carries it "formatted
     * according to TS 23.003 clause 2.2" (TS 29.272 §7.3.2 User-Name AVP).
     * TS 23.003 is not part of the local spec set, so the exact digit count is
     * the task contract, not a quoted clause.
     */
    static Imsi imsi(String field, String digits) {
        if (digits == null || digits.isBlank()) {
            throw EpcAdminErrors.badRequest(field, "must not be blank");
        }
        String d = digits.trim();
        if (d.length() < 14 || d.length() > 15 || !d.chars().allMatch(Character::isDigit)) {
            throw EpcAdminErrors.badRequest(field, "must be 14-15 digits");
        }
        return new Imsi(d);
    }

    /**
     * MSISDN in international E.164 form (TASK W6): optional leading '+', then
     * 1-15 digits, first digit non-zero (ITU-T Rec. E.164, referenced by
     * TS 29.272 for the MSISDN / A-MSISDN AVPs).
     */
    static String msisdn(String field, String value) {
        if (value == null || value.isBlank()) {
            throw EpcAdminErrors.badRequest(field, "must not be blank");
        }
        String v = value.trim();
        String digits = v.startsWith("+") ? v.substring(1) : v;
        if (digits.isEmpty() || digits.length() > 15 || !digits.chars().allMatch(Character::isDigit)) {
            throw EpcAdminErrors.badRequest(field, "must be E.164 (optional '+', 1-15 digits)");
        }
        if (digits.charAt(0) == '0') {
            throw EpcAdminErrors.badRequest(field, "must be E.164 (country code does not start with 0)");
        }
        return v;
    }

    /** Ki / OPc: exactly 32 hex characters = 16 octets (TASK W6; TS 33.102 Annex B). */
    static String hexKey(String field, String hex) {
        if (hex == null || hex.isBlank()) {
            throw EpcAdminErrors.badRequest(field, "must not be blank");
        }
        String h = hex.trim();
        if (h.length() != 32 || !h.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            throw EpcAdminErrors.badRequest(field, "must be 32 hex characters (16 bytes)");
        }
        return h.toLowerCase(Locale.ROOT);
    }

    /**
     * QCI: 1-255 as carried by the QoS-Class-Identifier AVP (TS 29.212 §5.3.17;
     * the standard values are defined in TS 23.203 table 6.1.7).
     */
    static int qci(String field, long value) {
        if (value < 1 || value > 255) {
            throw EpcAdminErrors.badRequest(field, "must be 1-255");
        }
        return (int) value;
    }

    /**
     * ARP priority level: "Values 1 to 15 are defined, with value 1 as the
     * highest level of priority" (TS 29.212 §5.3.45 Priority-Level AVP).
     */
    static int arp(String field, long value) {
        if (value < 1 || value > 15) {
            throw EpcAdminErrors.badRequest(field, "must be 1-15 (got " + value + ")");
        }
        return (int) value;
    }

    /** Bit rate in bits/s, non-negative. */
    static long bitRate(String field, long value) {
        if (value < 0) {
            throw EpcAdminErrors.badRequest(field, "must be >= 0");
        }
        return value;
    }

    /**
     * APN name: labels of letters/digits/hyphen separated by dots, max 100
     * octets. The wildcard APN is not a valid default APN (TS 29.272 §5.2.2
     * cites TS 23.003 clause 9.2 for APN syntax).
     */
    static String apn(String value) {
        if (value == null || value.isBlank()) {
            throw EpcAdminErrors.badRequest("apn", "must not be blank");
        }
        String a = value.trim();
        if (a.length() > 100) {
            throw EpcAdminErrors.badRequest("apn", "must be at most 100 characters");
        }
        if (a.equals("*")) {
            throw EpcAdminErrors.badRequest("apn", "wildcard APN is not a default APN");
        }
        if (!a.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '-' || c == '.')) {
            throw EpcAdminErrors.badRequest("apn", "allowed characters are letters, digits, '-' and '.'");
        }
        return a;
    }

    /** MCC 3 digits, MNC 2-3 digits (TS 29.272 §7.3.x Visited-PLMN-Id → TS 23.003). */
    static String mcc(String value) {
        if (value == null || value.length() != 3 || !value.chars().allMatch(Character::isDigit)) {
            throw EpcAdminErrors.badRequest("mcc", "must be 3 digits");
        }
        return value;
    }

    static String mnc(String value) {
        if (value == null || (value.length() != 2 && value.length() != 3)
                || !value.chars().allMatch(Character::isDigit)) {
            throw EpcAdminErrors.badRequest("mnc", "must be 2 or 3 digits");
        }
        return value;
    }

    /** IMPI / IMPU: a SIP URI or a bare name@realm; never blank when given. */
    static String imsIdentity(String field, String value) {
        if (value == null || value.isBlank()) {
            throw EpcAdminErrors.badRequest(field, "must not be blank");
        }
        String v = value.trim();
        if (v.length() > 255) {
            throw EpcAdminErrors.badRequest(field, "too long");
        }
        return v;
    }
}
