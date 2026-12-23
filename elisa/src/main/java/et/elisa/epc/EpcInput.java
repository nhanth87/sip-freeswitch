package et.elisa.epc;

import java.util.Locale;

/**
 * Server-side validation of console input, mirroring the rules published in
 * {@code docs/epc/admin-api.md} so a bad value is refused before a node is
 * called. Each rule cites the reference that was actually read: TS 29.212
 * §5.3.17 (QCI) and §5.3.45 (ARP), TS 23.003 §2.2 (IMSI) and §9.1/§9.1.1 (APN)
 * are in the local spec set; TS 33.102 Annex B is not, and is listed as
 * unchecked in the work package report.
 * The field name is the one the API's 400 answer uses, so the page can show the
 * message next to that field.
 */
public final class EpcInput {

    private EpcInput() {
    }

    /**
     * IMSI: at most 15 digits (TS 23.003 §2.2, figure 1: MCC = 3 digits, MNC = 2 or 3
     * digits, the rest is the MSIN), so the shortest structurally complete value is
     * 6 digits. Digits only.
     */
    public static String imsi(String value) {
        String v = required("imsi", value).trim();
        if (v.length() < 6 || v.length() > 15 || !digits(v)) {
            throw new EpcValidationException("imsi", "must be 6-15 digits (TS 23.003 §2.2)");
        }
        return v;
    }

    /** MSISDN: E.164, optional '+', 1-15 digits, no leading 0 (docs/epc/admin-api.md, ITU-T E.164). */
    public static String msisdn(String value) {
        String v = required("msisdn", value).trim();
        String d = v.startsWith("+") ? v.substring(1) : v;
        if (d.isEmpty() || d.length() > 15 || !digits(d)) {
            throw new EpcValidationException("msisdn", "must be E.164 (optional '+', 1-15 digits)");
        }
        if (d.charAt(0) == '0') {
            throw new EpcValidationException("msisdn", "must be E.164 (country code does not start with 0)");
        }
        return v;
    }

    /** Ki / OPc: 32 hex characters = 16 octets (docs/epc/admin-api.md; TS 33.102 Annex B is not in the local spec set). */
    public static String hexKey(String field, String value) {
        String v = required(field, value).trim();
        if (v.length() != 32 || !v.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            throw new EpcValidationException(field, "must be 32 hex characters (16 bytes)");
        }
        return v.toLowerCase(Locale.ROOT);
    }

    /** AMF: 4 hex characters (2 octets). */
    public static String amf(String value) {
        String v = required("amf", value).trim();
        if (v.length() != 4 || !v.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            throw new EpcValidationException("amf", "must be 4 hex characters (2 bytes)");
        }
        return v.toLowerCase(Locale.ROOT);
    }

    /** QCI 1-255 (API contract); the AVP is TS 29.212 §5.3.17, standard values TS 23.203 Table 6.1.7. */
    public static int qci(String value, int fallback) {
        long v = number("qci", value, fallback);
        if (v < 1 || v > 255) {
            throw new EpcValidationException("qci", "must be 1-255");
        }
        return (int) v;
    }

    /** ARP priority level 1-15 (TS 29.212 §5.3.45). */
    public static int arp(String value, int fallback) {
        long v = number("arpPriority", value, fallback);
        if (v < 1 || v > 15) {
            throw new EpcValidationException("arpPriority", "must be 1-15");
        }
        return (int) v;
    }

    /** Bit rate in bits/s, non-negative (API contract); APN-AMBR DL/UL are TS 29.212 §5.3.39/§5.3.40. */
    public static long bitRate(String field, String value, long fallback) {
        long v = number(field, value, fallback);
        if (v < 0) {
            throw new EpcValidationException(field, "must be >= 0");
        }
        return v;
    }

    /**
     * APN, TS 23.003 §9.1: one or more dot-separated labels, each 1-63 octets of
     * letters/digits/hyphen that begins and ends with a letter or digit (RFC 1035,
     * RFC 1123), 100 octets at most for an APN with operator identifier. The APN
     * Network Identifier (§9.1.1) is at most 63 octets, must not start with "rac",
     * "lac", "sgsn" or "rnc", must not end in ".gprs", and is never "*".
     */
    public static String apn(String value) {
        String v = required("apn", value).trim();
        if (v.equals("*")) {
            throw new EpcValidationException("apn", "wildcard APN is not a default APN (TS 23.003 §9.1.1)");
        }
        String[] labels = v.split("\\.", -1);
        for (String label : labels) {
            if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) {
                throw new EpcValidationException("apn",
                        "each label must be 1-63 letters, digits or '-', starting and ending with a letter or digit (TS 23.003 §9.1)");
            }
        }
        int niLabels = labels.length;
        if (labels.length >= 4 && "gprs".equalsIgnoreCase(labels[labels.length - 1])) {
            // Operator Identifier present: mnc<MNC>.mcc<MCC>.gprs (TS 23.003 §9.1.2).
            niLabels = labels.length - 3;
        }
        // The limits are on the ENCODED form: one length octet per label plus its octets
        // (TS 23.003 §9.1 "after encoding ... 100 octets", §9.1.1 "63 octets").
        int encodedNi = 0;
        for (int i = 0; i < niLabels; i++) {
            encodedNi += 1 + labels[i].length();
        }
        if (encodedNi > 63) {
            throw new EpcValidationException("apn",
                    "network identifier must be at most 63 octets after encoding (TS 23.003 §9.1.1)");
        }
        int encodedApn = encodedNi;
        for (int i = niLabels; i < labels.length; i++) {
            encodedApn += 1 + labels[i].length();
        }
        if (encodedApn > 100) {
            throw new EpcValidationException("apn",
                    "must be at most 100 octets after encoding (TS 23.003 §9.1)");
        }
        String first = labels[0].toLowerCase(Locale.ROOT);
        if (first.startsWith("rac") || first.startsWith("lac")
                || first.startsWith("sgsn") || first.startsWith("rnc")) {
            throw new EpcValidationException("apn",
                    "network identifier must not start with rac/lac/sgsn/rnc (TS 23.003 §9.1.1)");
        }
        if ("gprs".equalsIgnoreCase(labels[niLabels - 1])) {
            throw new EpcValidationException("apn",
                    "network identifier must not end in .gprs (TS 23.003 §9.1.1)");
        }
        return v;
    }

    /** MCC: 3 digits (docs/epc/admin-api.md; Visited-PLMN-Id, TS 23.003). */
    public static String mcc(String value) {
        String v = required("mcc", value).trim();
        if (v.length() != 3 || !digits(v)) {
            throw new EpcValidationException("mcc", "must be 3 digits");
        }
        return v;
    }

    /** MNC: 2-3 digits (docs/epc/admin-api.md; Visited-PLMN-Id, TS 23.003). */
    public static String mnc(String value) {
        String v = required("mnc", value).trim();
        if ((v.length() != 2 && v.length() != 3) || !digits(v)) {
            throw new EpcValidationException("mnc", "must be 2 or 3 digits");
        }
        return v;
    }

    /** IMPI / IMPU: non-blank, at most 255 characters. */
    public static String imsIdentity(String field, String value) {
        String v = required(field, value).trim();
        if (v.length() > 255) {
            throw new EpcValidationException(field, "too long");
        }
        return v;
    }

    /** PDN type of an APN profile. */
    public static String pdnType(String value, String fallback) {
        String v = value == null || value.isBlank() ? fallback : value.trim().toUpperCase(Locale.ROOT);
        if (!"IPV4".equals(v) && !"IPV6".equals(v) && !"IPV4V6".equals(v)) {
            throw new EpcValidationException("pdnType", "must be IPV4, IPV6 or IPV4V6");
        }
        return v;
    }

    /** Config key/value for a runtime PUT: the node decides which keys are mutable. */
    public static String configValue(String value) {
        if (value == null) {
            return "";
        }
        String v = value.trim();
        if (v.length() > 512) {
            throw new EpcValidationException("value", "must be at most 512 characters");
        }
        return v;
    }

    /**
     * A session id as the EPC session store keys it: {@code <role>|<IMSI>/<default EBI>}
     * ({@code SessionCheckpoint.sgwId/pgwId} over {@code SessionKeys.id}). Validated before the
     * node is called so a hand-made value never reaches a procedure.
     */
    public static String sessionId(String value) {
        String v = required("sessionId", value).trim();
        if (v.length() > 64 || !v.matches("(sgw|pgw)\\|[0-9]{6,15}/[0-9]{1,2}")) {
            throw new EpcValidationException("sessionId", "must be <sgw|pgw>|<IMSI 6-15 digits>/<EBI>");
        }
        return v;
    }

    private static long number(String field, String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new EpcValidationException(field, "must be a number");
        }
    }

    private static String required(String field, String value) {
        if (value == null || value.isBlank()) {
            throw new EpcValidationException(field, "must not be blank");
        }
        return value;
    }

    private static boolean digits(String v) {
        return !v.isEmpty() && v.chars().allMatch(Character::isDigit);
    }
}
