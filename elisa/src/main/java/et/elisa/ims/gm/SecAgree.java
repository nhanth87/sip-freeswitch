package et.elisa.ims.gm;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * RFC 3329 security-mechanism agreement as profiled by TS 33.203 Annex H for the
 * {@code ipsec-3gpp} mechanism: parse the {@code Security-Client} /
 * {@code Security-Verify} lists, select the algorithm combination the P-CSCF wants, and
 * build the {@code Security-Server} value it answers with.
 *
 * <p>Text opened (line numbers from the copies in this tree):
 * <ul>
 *   <li>RFC 3329 §2.2 (rfc3329.txt:217-243) syntax, §2.3.1 (329-439) client-initiated
 *       operation and list comparison, §2.3.2 (441-477) server-initiated.</li>
 *   <li>TS 33.203 Annex H (TS_33.203.md:2400-2435 BNF, 2448-2497 parameter semantics:
 *       alg mandatory, prot default esp, mod default trans, ealg default null,
 *       spi/port meanings).</li>
 *   <li>TS 33.203 §7.2 (TS_33.203.md:1837-1841): the P-CSCF selects the first
 *       algorithm combination on its own priority list that the UE also supports.</li>
 *   <li>RFC 4303 §2.1 (rfc4303.txt:606-610): SPI 0 is never sent, 1-255 are reserved.</li>
 * </ul>
 */
public final class SecAgree {

    /** RFC 4303 §2.1 (rfc4303.txt:606-610): 1..255 reserved, 0 must not be sent. */
    static final long SPI_MIN = 0x100L;
    static final long SPI_MAX = 0xFFFFFFFFL;
    /** TS 33.203 §7.1 (TS_33.203.md:1646-1648): protected ports differ from 5060/5061. */
    private static final long PORT_SIP = 5060;
    private static final long PORT_SIPS = 5061;

    /**
     * The P-CSCF's algorithm combinations, ordered by priority (TS 33.203 §7.2
     * TS_33.203.md:1837-1841, repeated in Annex M.7.2 TS_33.203.md:3263-3265: "Release 6
     * algorithms shall have higher priority than Release 5 algorithms").
     */
    private static final String[][] SERVER_PRIORITY = {
            {"aes-cbc", "hmac-sha-1-96"},
            {"aes-gcm", "null"},
            {"null", "hmac-sha-1-96"},
            {"null", "aes-gmac"},
    };

    private SecAgree() {}

    /**
     * The P-CSCF's static signalling-plane capability list for a refusal, as one
     * comma-separated {@code Security-Server} value (RFC 3329 §2.3.1 rfc3329.txt:359-366:
     * the server MUST add its list even when there is no common mechanism). SPI/port
     * parameters are per-negotiation and appear only once a mechanism is selected
     * (TS 33.203 §7.2 TS_33.203.md:1850-1853).
     */
    public static String capabilitiesValue() {
        StringBuilder sb = new StringBuilder();
        for (String[] combo : SERVER_PRIORITY) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("ipsec-3gpp;alg=").append(combo[1]).append(";ealg=").append(combo[0])
                    .append(";prot=esp;mod=trans");
        }
        return sb.toString();
    }

    /** One parsed {@code sec-mechanism} (RFC 3329 §2.2 rfc3329.txt:231). */
    public record Mechanism(
            String name,
            double q,
            String alg,
            String ealg,
            String prot,
            String mod,
            Long spiC,
            Long spiS,
            Long portC,
            Long portS) {

        /** The {@code ipsec-3gpp} mechanism-name of TS 33.203 Annex H (TS_33.203.md:2408). */
        boolean isIpsec3gpp() {
            return "ipsec-3gpp".equalsIgnoreCase(name);
        }

        /** Annex H defaults: prot=esp, mod=trans, ealg=null (TS_33.203.md:2476-2489). */
        String protOrDefault() {
            return prot == null ? "esp" : prot;
        }

        String modOrDefault() {
            return mod == null ? "trans" : mod;
        }

        String ealgOrDefault() {
            return ealg == null ? "null" : ealg;
        }

        /**
         * The parameters that identify the mechanism for the RFC 3329 §2.3.1 list
         * comparison (rfc3329.txt:410-418: same mechanisms, same order, same parameter
         * values); extension parameters and {@code q} are not part of it.
         */
        String canonical() {
            return (name == null ? "" : name.toLowerCase(Locale.ROOT))
                    + ";alg=" + lower(alg)
                    + ";ealg=" + lower(ealgOrDefault())
                    + ";prot=" + lower(protOrDefault())
                    + ";mod=" + lower(modOrDefault())
                    + ";spi-c=" + spiC
                    + ";spi-s=" + spiS
                    + ";port-c=" + portC
                    + ";port-s=" + portS;
        }
    }

    /**
     * Parses the raw header values (one list entry per header line; each line may carry
     * several comma-separated mechanisms, RFC 3329 §2.2 rfc3329.txt:217-222). A blank
     * entry is skipped, never thrown, so one bad value cannot take down registration.
     */
    public static List<Mechanism> parse(List<String> headers) {
        List<Mechanism> out = new ArrayList<>();
        if (headers == null) {
            return out;
        }
        for (String raw : headers) {
            if (raw == null) {
                continue;
            }
            for (String one : raw.split(",")) {
                Mechanism m = parseOne(one);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return List.copyOf(out);
    }

    /** Parses a single {@code sec-mechanism}, or {@code null} when there is no name. */
    public static Mechanism parseOne(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String[] parts = s.split(";");
        String name = parts[0].trim();
        if (name.isEmpty()) {
            return null;
        }
        double q = 0;
        String alg = null, ealg = null, prot = null, mod = null;
        Long spiC = null, spiS = null, portC = null, portS = null;
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim();
            int eq = p.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = p.substring(0, eq).trim();
            String v = p.substring(eq + 1).trim();
            switch (k.toLowerCase(Locale.ROOT)) {
                case "q" -> q = parseQ(v);
                case "alg" -> alg = v;
                case "ealg" -> ealg = v;
                case "prot" -> prot = v;
                case "mod" -> mod = v;
                case "spi-c" -> spiC = parseLong(v);
                case "spi-s" -> spiS = parseLong(v);
                case "port-c" -> portC = parseLong(v);
                case "port-s" -> portS = parseLong(v);
                default -> { /* extension parameter, RFC 3329 §2.2 */ }
            }
        }
        return new Mechanism(name, q, alg, ealg, prot, mod, spiC, spiS, portC, portS);
    }

    private static double parseQ(String v) {
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Selects the mechanism the P-CSCF will use: the first algorithm combination on the
     * P-CSCF's priority list that the UE also offered (TS 33.203 §7.2
     * TS_33.203.md:1837-1841). Only {@code prot=esp} (the only protocol of clause 6,
     * TS_33.203.md:2479) and {@code mod=trans} are selectable in this implementation.
     *
     * @return the selected {@code ipsec-3gpp} mechanism carrying the UE's
     *         {@code spi-c/spi-s/port-c/port-s}, or {@code null} when there is no common
     *         mechanism
     */
    public static Mechanism negotiate(List<Mechanism> client) {
        if (client == null || client.isEmpty()) {
            return null;
        }
        for (String[] combo : SERVER_PRIORITY) {
            String ealg = combo[0];
            String alg = combo[1];
            for (Mechanism m : client) {
                if (!m.isIpsec3gpp() || !selectable(m)) {
                    continue;
                }
                if (!eq(alg, m.alg()) || !eq(ealg, m.ealgOrDefault())) {
                    continue;
                }
                return m;
            }
        }
        return null;
    }

    /** The parameters of one client mechanism that make it usable as an SA selector. */
    private static boolean selectable(Mechanism m) {
        if (m.alg() == null) {
            return false; // Annex H TS_33.203.md:2472: the algorithm parameter is mandatory
        }
        if (!"esp".equalsIgnoreCase(m.protOrDefault())
                || !"trans".equalsIgnoreCase(m.modOrDefault())) {
            return false; // clause 6 TS_33.203.md:2479-2482
        }
        Long spiC = m.spiC();
        Long spiS = m.spiS();
        Long portC = m.portC();
        Long portS = m.portS();
        if (spiC == null || spiS == null || portC == null || portS == null) {
            return false; // §7.2: SPI_U/Port_U are part of the Security-setup line
        }
        if (spiC < SPI_MIN || spiC > SPI_MAX || spiS < SPI_MIN || spiS > SPI_MAX) {
            return false;
        }
        return validPort(portC) && validPort(portS);
    }

    private static boolean validPort(long port) {
        return port >= 1 && port <= 65535 && port != PORT_SIP && port != PORT_SIPS;
    }

    /**
     * The {@code Security-Server} value of the 401 challenge (TS 33.203 §7.2 SM6,
     * TS_33.203.md:1850-1870; TS 24.229 §5.2.2.2 401 path step 3): the selected
     * algorithms plus the P-CSCF's SPIs ({@code spi-c}/{@code spi-s}) and protected ports
     * ({@code port-c}/{@code port-s}). {@code spi-c}/{@code port-c} belong to the
     * P-CSCF's protected client port, {@code spi-s}/{@code port-s} to its protected
     * server port (Annex H TS_33.203.md:2491-2497).
     */
    public static String serverValue(String alg, String ealg, long spiPc, long spiPs,
                                     long portPc, long portPs) {
        return "ipsec-3gpp;alg=" + alg + ";ealg=" + ealg
                + ";prot=esp;mod=trans"
                + ";spi-c=" + spiPc + ";spi-s=" + spiPs
                + ";port-c=" + portPc + ";port-s=" + portPs;
    }

    /**
     * RFC 3329 §2.3.1 (rfc3329.txt:410-418): the mechanisms in the client's
     * {@code Security-Verify} must be the server's list, same mechanisms in the same
     * order with the same parameter values. The P-CSCF sent exactly one
     * {@code ipsec-3gpp} mechanism in the 401, so the verify must be that one.
     */
    public static boolean verifyMirrors(List<Mechanism> verify, String alg, String ealg,
                                        long spiPc, long spiPs, long portPc, long portPs) {
        if (verify == null || verify.size() != 1) {
            return false;
        }
        String expected = parseOne(serverValue(alg, ealg, spiPc, spiPs, portPc, portPs))
                .canonical();
        return expected.equals(verify.get(0).canonical());
    }

    /**
     * Annex H point 3 (TS_33.203.md:2464-2465): the server checks that the
     * {@code Security-Client} received in the first protected request is the same as the
     * one received before. TS 24.229 §5.2.2.2 step 3a says the same for the temporary SA.
     */
    public static boolean sameClient(List<Mechanism> a, List<Mechanism> b) {
        if (a == null || b == null || a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).canonical().equals(b.get(i).canonical())) {
                return false;
            }
        }
        return true;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equalsIgnoreCase(b);
    }
}
