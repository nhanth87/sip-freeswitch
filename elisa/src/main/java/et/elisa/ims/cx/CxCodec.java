package et.elisa.ims.cx;

import java.util.LinkedHashMap;
import java.util.Map;

/** Cx command codes / AVP codes (TS 29.229) — string AVP map for ra-diameter. */
public final class CxCodec {

    public static final long CX_APP_ID = 16777216L; // 3GPP Cx/Dx
    public static final int UAR = 300;
    public static final int UAA = 300;
    public static final int SAR = 301;
    public static final int SAA = 301;
    public static final int LIR = 302;
    public static final int LIA = 302;
    public static final int MAR = 303;
    public static final int MAA = 303;
    /** Server-initiated Registration-Termination (HSS → S-CSCF), TS 29.229 §6.1.10. */
    public static final int RTR = 304;
    public static final int RTA = 304;
    /** Server-initiated Push-Profile (HSS → S-CSCF), TS 29.229 §6.1.11. */
    public static final int PPR = 305;
    public static final int PPA = 305;

    public static final int USER_NAME = 1; // IMPI
    public static final int PUBLIC_IDENTITY = 601;
    public static final int SERVER_NAME = 602;
    public static final int USER_DATA = 606; // IMSSubscription XML (TS 29.228 Annex B)
    public static final int SIP_AUTH_DATA_ITEM = 612;
    public static final int SIP_NUMBER_AUTH_ITEMS = 607;
    public static final int SIP_AUTHENTICATION_SCHEME = 608;
    public static final int SIP_AUTHENTICATE = 609; // RAND||AUTN hex
    public static final int SIP_AUTHORIZATION = 610; // XRES hex
    public static final int SERVER_ASSIGNMENT_TYPE = 614;
    public static final int DEREGISTRATION_REASON = 615;
    public static final int REASON_CODE = 616;
    public static final int CONFIDENTIALITY_KEY = 625;
    public static final int INTEGRITY_KEY = 626;
    public static final int USER_DATA_ALREADY_AVAILABLE = 624;
    public static final int RESULT_CODE = 268;
    public static final int EXPERIMENTAL_RESULT = 297;
    public static final long SUCCESS = 2001;
    /** TS 29.229 DIAMETER_ERROR_USER_UNKNOWN (RTA / SAA / MAA). */
    public static final long ERROR_USER_UNKNOWN = 5001;
    /** TS 29.229 DIAMETER_ERROR_IDENTITIES_DONT_MATCH. */
    public static final long ERROR_IDENTITIES_DONT_MATCH = 5002;

    /** TS 29.228 Server-Assignment-Type values used here. */
    public static final int SAT_REGISTRATION = 1;
    public static final int SAT_RE_REGISTRATION = 2;
    public static final int SAT_UNREGISTERED_USER = 3;
    public static final int SAT_TIMEOUT_DEREGISTRATION = 4;
    public static final int SAT_USER_DEREGISTRATION = 5;
    public static final int SAT_TIMEOUT_DEREGISTRATION_STORE_SERVER_NAME = 6;
    public static final int SAT_USER_DEREGISTRATION_STORE_SERVER_NAME = 7;
    public static final int SAT_ADMINISTRATIVE_DEREGISTRATION = 8;
    public static final int SAT_AUTHENTICATION_FAILURE = 9;
    public static final int SAT_AUTHENTICATION_TIMEOUT = 10;
    public static final int SAT_DEREGISTRATION_TOO_MUCH_DATA = 11;
    /** TS 29.229 DIAMETER_ERROR_NOT_SUPPORTED_USER_DATA (PPR). */
    public static final long NOT_SUPPORTED_USER_DATA = 5009;

    /**
     * UAA success (TS 29.229 §6.1.2): DIAMETER_SUCCESS or the 3GPP Experimental-Result
     * DIAMETER_FIRST_REGISTRATION (2001) / SUBSEQUENT_REGISTRATION (2002) /
     * UNREGISTERED_SERVICE (2003) — an HSS sends the latter without Result-Code.
     */
    public static boolean uaaSuccess(Map<Integer, String> uaa) {
        String rc = uaa.get(RESULT_CODE);
        return "2001".equals(rc) || "2002".equals(rc) || "2003".equals(rc);
    }

    /** LIA success (TS 29.229 §6.1.4): DIAMETER_SUCCESS or DIAMETER_UNREGISTERED_SERVICE (2003). */
    public static boolean liaSuccess(Map<Integer, String> lia) {
        String rc = lia.get(RESULT_CODE);
        return "2001".equals(rc) || "2003".equals(rc);
    }

    /** SAA success (TS 29.229 §6.1.6): DIAMETER_SUCCESS. */
    public static boolean saaSuccess(Map<Integer, String> saa) {
        return "2001".equals(saa.get(RESULT_CODE));
    }

    private CxCodec() {}

    /**
     * MAR for re-synchronisation (TS 29.229 §6.3.13 / TS 33.203): the SIP-Auth-Data-Item
     * carries SIP-Authorization = RAND ‖ AUTS (hex here) from the UE's {@code auts}.
     */
    public static Map<Integer, String> marResyncAvps(String impi, String impu, String serverName,
                                                     String randAutsHex) {
        Map<Integer, String> m = new java.util.LinkedHashMap<>(marAvps(impi, impu, serverName));
        m.put(SIP_AUTHORIZATION, randAutsHex);
        return m;
    }

    public static Map<Integer, String> marAvps(String impi, String impu, String serverName) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(USER_NAME, impi);
        m.put(PUBLIC_IDENTITY, impu);
        m.put(SERVER_NAME, serverName);
        m.put(SIP_NUMBER_AUTH_ITEMS, "1");
        m.put(SIP_AUTHENTICATION_SCHEME, "Digest-AKAv1-MD5");
        return m;
    }

    public static Map<Integer, String> maaAvps(String impi, String randAutnHex, String xresHex,
                                               String ckHex, String ikHex) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(RESULT_CODE, Long.toString(SUCCESS));
        m.put(USER_NAME, impi);
        m.put(SIP_NUMBER_AUTH_ITEMS, "1");
        m.put(SIP_AUTHENTICATION_SCHEME, "Digest-AKAv1-MD5");
        m.put(SIP_AUTHENTICATE, randAutnHex);
        m.put(SIP_AUTHORIZATION, xresHex);
        m.put(CONFIDENTIALITY_KEY, ckHex);
        m.put(INTEGRITY_KEY, ikHex);
        return m;
    }

    public static Map<Integer, String> uarAvps(String impi, String impu) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(USER_NAME, impi);
        m.put(PUBLIC_IDENTITY, impu);
        return m;
    }

    public static Map<Integer, String> uaaAvps(String scscfSipUri) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(RESULT_CODE, Long.toString(SUCCESS));
        m.put(SERVER_NAME, scscfSipUri);
        return m;
    }

    public static Map<Integer, String> lirAvps(String impu) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(PUBLIC_IDENTITY, impu);
        return m;
    }

    public static Map<Integer, String> liaAvps(String scscfSipUri) {
        return uaaAvps(scscfSipUri);
    }

    public static Map<Integer, String> sarAvps(String impi, String impu, String serverName) {
        return sarAvps(impi, impu, serverName, SAT_REGISTRATION);
    }

    /** SAR request AVPs for a TS 29.228 §6.1.6 Server-Assignment-Type. */
    public static Map<Integer, String> sarAvps(String impi, String impu, String serverName,
                                               int assignmentType) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(USER_NAME, impi);
        m.put(PUBLIC_IDENTITY, impu);
        m.put(SERVER_NAME, serverName);
        m.put(SERVER_ASSIGNMENT_TYPE, Integer.toString(assignmentType));
        m.put(USER_DATA_ALREADY_AVAILABLE, "0");    // USER_DATA_NOT_AVAILABLE
        return m;
    }

    static final long VENDOR_3GPP = 10_415L;

    /**
     * A Cx answer as typed AVPs (TS 29.229 §6.2). Result-Code is carried by the
     * {@code SendDiameterAnswer} result code, so it is skipped here; the payload AVPs are
     * 3GPP-vendor with the M-bit, User-Data is an OctetString and the authentication
     * material is grouped in SIP-Auth-Data-Item (octet leaves, so the peer gets hex back).
     */
    public static java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> toAnswerWire(
            Map<Integer, String> m) {
        java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> out = new java.util.ArrayList<>();
        out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(260, 0L, true, java.util.List.of(
                com.microjainslee.ra.diameter.avp.DiameterAvp.u32(266, 0L, VENDOR_3GPP, true),
                com.microjainslee.ra.diameter.avp.DiameterAvp.u32(258, 0L, CX_APP_ID, true))));
        out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.enum32(277, 0L, 1L, true));
        java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> authItem = new java.util.ArrayList<>();
        if (m != null) {
            for (Map.Entry<Integer, String> e : m.entrySet()) {
                String v = e.getValue();
                if (v == null) {
                    continue;
                }
                int code = e.getKey();
                switch (code) {
                    case RESULT_CODE -> { /* carried by SendDiameterAnswer.resultCode */ }
                    case USER_NAME -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp
                            .utf8(USER_NAME, 0L, v, true));
                    case PUBLIC_IDENTITY, SERVER_NAME -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp
                            .utf8(code, VENDOR_3GPP, v, true));
                    case USER_DATA -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.octets(
                            USER_DATA, VENDOR_3GPP,
                            v.getBytes(java.nio.charset.StandardCharsets.UTF_8), true));
                    case SIP_NUMBER_AUTH_ITEMS, SERVER_ASSIGNMENT_TYPE, USER_DATA_ALREADY_AVAILABLE ->
                            out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.u32(
                                    code, VENDOR_3GPP, Long.parseLong(v), true));
                    case SIP_AUTHENTICATION_SCHEME -> authItem.add(
                            com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(code, VENDOR_3GPP, v, true));
                    case SIP_AUTHENTICATE, SIP_AUTHORIZATION, CONFIDENTIALITY_KEY, INTEGRITY_KEY ->
                            authItem.add(com.microjainslee.ra.diameter.avp.DiameterAvp.octets(
                                    code, VENDOR_3GPP,
                                    java.util.HexFormat.of().parseHex(v), true));
                    default -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp
                            .utf8(code, VENDOR_3GPP, v, true));
                }
            }
        }
        if (!authItem.isEmpty()) {
            out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(
                    SIP_AUTH_DATA_ITEM, VENDOR_3GPP, true, authItem));
        }
        return out;
    }

    /**
     * A Cx request as typed AVPs (TS 29.229 §6.1): User-Name is a base AVP, the Cx AVPs are
     * 3GPP-vendor with the M-bit, the authentication scheme / SIP-Authorization sit inside
     * SIP-Auth-Data-Item, plus Vendor-Specific-Application-Id and Auth-Session-State. Sent
     * as the flat map, every value went out as an untyped vendor-less UTF-8 AVP that a
     * conforming HSS drops — a LIR then carried no Public-Identity at all.
     */
    public static java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> toWire(Map<Integer, String> m) {
        java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> out = new java.util.ArrayList<>();
        out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(260, 0L, true, java.util.List.of(
                com.microjainslee.ra.diameter.avp.DiameterAvp.u32(266, 0L, VENDOR_3GPP, true),
                com.microjainslee.ra.diameter.avp.DiameterAvp.u32(258, 0L, CX_APP_ID, true))));
        out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.enum32(277, 0L, 1L, true)); // NO_STATE_MAINTAINED
        java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> authItem = new java.util.ArrayList<>();
        for (Map.Entry<Integer, String> e : m.entrySet()) {
            String v = e.getValue();
            if (v == null) {
                continue;
            }
            int code = e.getKey();
            switch (code) {
                case USER_NAME -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(USER_NAME, 0L, v, true));
                case PUBLIC_IDENTITY, SERVER_NAME ->
                        out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(code, VENDOR_3GPP, v, true));
                case SIP_NUMBER_AUTH_ITEMS, SERVER_ASSIGNMENT_TYPE, USER_DATA_ALREADY_AVAILABLE ->
                        out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.u32(code, VENDOR_3GPP, Long.parseLong(v), true));
                case SIP_AUTHENTICATION_SCHEME ->
                        authItem.add(com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(code, VENDOR_3GPP, v, true));
                case SIP_AUTHORIZATION -> // RAND ‖ AUTS, binary (TS 29.229 §6.3.11)
                        authItem.add(com.microjainslee.ra.diameter.avp.DiameterAvp.octets(
                                code, VENDOR_3GPP, java.util.HexFormat.of().parseHex(v), true));
                case USER_DATA -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.octets(
                        USER_DATA, VENDOR_3GPP,
                        v.getBytes(java.nio.charset.StandardCharsets.UTF_8), true));
                default -> out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(code, VENDOR_3GPP, v, false));
            }
        }
        if (!authItem.isEmpty()) {
            out.add(com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(SIP_AUTH_DATA_ITEM, VENDOR_3GPP, true, authItem));
        }
        return out;
    }

    /**
     * The authentication octets of an answer as hex, from the received octets. The flat map of the RA shows a
     * value as text when it happens to be printable, so an XRES or a key read from there is sometimes wrong.
     */
    public static void authOctets(java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> received,
                                  Map<Integer, String> into) {
        for (com.microjainslee.ra.diameter.avp.DiameterAvp item : received == null
                ? java.util.List.<com.microjainslee.ra.diameter.avp.DiameterAvp>of() : received) {
            if (item.code() != SIP_AUTH_DATA_ITEM) {
                continue;
            }
            for (com.microjainslee.ra.diameter.avp.DiameterAvp leaf : item.children()) {
                byte[] octets = leaf.asOctets();
                switch (leaf.code()) {
                    case SIP_AUTHENTICATE, SIP_AUTHORIZATION, CONFIDENTIALITY_KEY, INTEGRITY_KEY -> {
                        if (octets != null) {
                            into.put(leaf.code(), java.util.HexFormat.of().formatHex(octets));
                        }
                    }
                    default -> { /* not octets */ }
                }
            }
            return; // one vector is requested
        }
    }

    /** Outcomes that TS 29.229 §6.2 carries in Experimental-Result. */
    static boolean experimental(int command, long result) {
        return command == UAR && result >= 2001 && result <= 2003
                || command == SAR && result == 2004
                || command == LIR && result == 2003
                // 5010 is Void in TS 29.229 §6.2.2.10 and RFC 6733 §7.1 makes it base.
                // 5012 is defined in TS 29.229 §6.2.2.12 ("defined here") so §6.2 requires
                // Experimental-Result (Result-Code absent), even though RFC 6733 also names
                // 5012 as base DIAMETER_UNABLE_TO_COMPLY.
                || result >= 5001 && result <= 5009 || result == 5011 || result == 5012;
    }

    public static Map<Integer, String> saaOk() {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(RESULT_CODE, Long.toString(SUCCESS));
        return m;
    }

    /** Identity for comparison: trimmed, {@code sip:}/{@code sips:} removed, lower case. */
    public static String normalizeIdentity(String identity) {
        if (identity == null) {
            return null;
        }
        String s = identity.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.regionMatches(true, 0, "sip:", 0, 4) || s.regionMatches(true, 0, "sips:", 0, 5)) {
            s = s.substring(s.indexOf(':') + 1);
        }
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    /** User part of a normalized identity (before {@code @}), or the whole value. */
    public static String identityUserPart(String normalized) {
        if (normalized == null) {
            return "";
        }
        int at = normalized.indexOf('@');
        return at > 0 ? normalized.substring(0, at) : normalized;
    }

    /**
     * S-CSCF name equality (TS 29.228 §1: the SIP URI comparison rules of RFC 3261 §19.1.4
     * apply): scheme and host case-insensitive, userinfo case-sensitive, a missing port
     * equal to the scheme default (5060/5061), parameters compared as a set.
     */
    public static boolean sameSipUri(String a, String b) {
        SipUri x = SipUri.parse(a);
        SipUri y = SipUri.parse(b);
        return x != null && x.equals(y);
    }

    /** SIP/SIPS URI of RFC 3261 §19.1.4, enough for S-CSCF name comparison. */
    record SipUri(String scheme, String user, String host, int port, Map<String, String> params) {

        static SipUri parse(String raw) {
            if (raw == null) {
                return null;
            }
            String s = raw.trim();
            int colon = s.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            String scheme = s.substring(0, colon).toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("sip") && !scheme.equals("sips")) {
                return null;
            }
            String rest = s.substring(colon + 1);
            int question = rest.indexOf('?');
            if (question >= 0) {
                rest = rest.substring(0, question);
            }
            String[] parts = rest.split(";", -1);
            Map<String, String> params = new LinkedHashMap<>();
            for (int i = 1; i < parts.length; i++) {
                if (parts[i].isEmpty()) {
                    continue;
                }
                int eq = parts[i].indexOf('=');
                String name = (eq < 0 ? parts[i] : parts[i].substring(0, eq))
                        .toLowerCase(java.util.Locale.ROOT);
                String value = eq < 0 ? "" : parts[i].substring(eq + 1);
                if (name.equals("transport")) {
                    value = value.toLowerCase(java.util.Locale.ROOT);
                }
                params.put(name, value);
            }
            String authority = parts[0];
            String user = null;
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                user = authority.substring(0, at);
                authority = authority.substring(at + 1);
            }
            String host;
            int port = -1;
            if (authority.startsWith("[")) {
                int end = authority.indexOf(']');
                if (end < 0) {
                    return null;
                }
                host = authority.substring(0, end + 1);
                if (end + 1 < authority.length() && authority.charAt(end + 1) == ':') {
                    port = port(authority.substring(end + 2));
                }
            } else {
                int c = authority.indexOf(':');
                host = c < 0 ? authority : authority.substring(0, c);
                if (c >= 0) {
                    port = port(authority.substring(c + 1));
                }
            }
            if (host.isEmpty()) {
                return null;
            }
            if (port < 0) {
                port = scheme.equals("sips") ? 5061 : 5060;
            }
            return new SipUri(scheme, user, host.toLowerCase(java.util.Locale.ROOT), port, params);
        }

        private static int port(String raw) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }
    }
}
