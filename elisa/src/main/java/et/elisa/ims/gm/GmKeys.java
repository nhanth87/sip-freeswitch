package et.elisa.ims.gm;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * TS 33.203 Annex I (normative) — key expansion from the IMS AKA keying material
 * (CKIM/IKIM) to the ESP keys the {@code gm-ipsecd} daemon programs.
 *
 * <p>Text opened (docs/3gpp/md/TS_33.203.md):
 * <ul>
 *   <li>2514-2515: HMAC-SHA-1-96 → IKESP = IKIM ‖ 32 zero bits (160 bits).</li>
 *   <li>2517: AES-GMAC (RFC 4543, 128-bit key) → IKESP = IKIM.</li>
 *   <li>2519-2529: AES-GMAC salt = 32 least significant bits of KDF(CKIM ‖ IKIM, S),
 *       S = FC 0x58 ‖ "AES_GMAC_SALT" ‖ L0 (0x000D).</li>
 *   <li>2535: AES-CBC (RFC 3602, 128-bit key) → CKESP = CKIM.</li>
 *   <li>2537-2548: AES-GCM (RFC 4106, 128-bit key) → CKESP = CKIM and its salt =
 *       32 least significant bits of KDF(CKIM ‖ IKIM, S),
 *       S = FC 0x59 ‖ "AES_GCM_SALT" ‖ L0 (0x000C).</li>
 * </ul>
 *
 * <p>The KDF itself is defined in TS 33.220 Annex B (HMAC-SHA-256 over
 * {@code FC ‖ P0 ‖ L0}); that text is not in this sandbox (MISSING, see REPORT). The
 * input-string construction is quoted from TS 33.401 Annex A.1.1 (in
 * {@code .agent/specs/ts_133401v160400p.txt:4958-4991}): {@code Li} is the length of
 * {@code Pi} in octets, two octets big-endian.
 *
 * <p>Key hygiene (the daemon's bar, {@code gm-ipsecd/README.md} §Key hygiene): every
 * intermediate buffer is wiped after use, no method logs, and no exception message or
 * {@code toString} carries key bytes. The caller owns (and wipes) the returned arrays.
 */
public final class GmKeys {

    /** CKIM and IKIM are 128 bits in IMS AKA (TS 33.203 Annex I 2514, 2517, 2535). */
    private static final int KEY_128 = 16;
    /** HMAC-SHA-1-96 IKESP is 160 bits after appending 32 zero bits (2514-2515). */
    private static final int IK_HMAC_SHA1_96 = 20;
    /** The salt is 32 bits (2529, 2548). */
    private static final int SALT_LEN = 4;

    /** AES-GMAC salt KDF input (TS 33.203 Annex I 2523-2527). */
    private static final int FC_AES_GMAC_SALT = 0x58;
    private static final String P0_AES_GMAC_SALT = "AES_GMAC_SALT";
    /** AES-GCM salt KDF input (TS 33.203 Annex I 2542-2546). */
    private static final int FC_AES_GCM_SALT = 0x59;
    private static final String P0_AES_GCM_SALT = "AES_GCM_SALT";

    private GmKeys() {}

    /**
     * The encryption key field of the daemon ({@code ck}) for the selected encryption
     * algorithm: AES-CBC → CKESP = CKIM (16 octets); AES-GCM → CKESP = CKIM followed by
     * the 32-bit salt the daemon's {@code rfc4106(gcm(aes))} contract expects (20 octets,
     * {@code gm-ipsecd/README.md}). {@code null} for {@code ealg=null}.
     *
     * @return a newly allocated array the caller must wipe, or {@code null}
     */
    public static byte[] espCk(String ealg, byte[] ckIm, byte[] ikIm) {
        if (ealg == null || "null".equalsIgnoreCase(ealg)) {
            return null;
        }
        checkKey(ckIm, "CKIM");
        checkKey(ikIm, "IKIM");
        if ("aes-cbc".equalsIgnoreCase(ealg)) {
            // 2535: CKESP = CKIM.
            return Arrays.copyOf(ckIm, KEY_128);
        }
        if ("aes-gcm".equalsIgnoreCase(ealg)) {
            // 2537-2548: CKESP = CKIM plus the salt from the KDF.
            byte[] out = new byte[KEY_128 + SALT_LEN];
            System.arraycopy(ckIm, 0, out, 0, KEY_128);
            byte[] salt = salt(FC_AES_GCM_SALT, P0_AES_GCM_SALT, ckIm, ikIm);
            try {
                System.arraycopy(salt, 0, out, KEY_128, SALT_LEN);
            } finally {
                Arrays.fill(salt, (byte) 0);
            }
            return out;
        }
        throw new IllegalArgumentException("unsupported encryption algorithm: " + ealg);
    }

    /**
     * The integrity key field of the daemon ({@code ik}) for the selected integrity
     * algorithm: HMAC-SHA-1-96 → IKIM ‖ 32 zero bits (20 octets); AES-GMAC → IKIM
     * followed by the 32-bit salt (20 octets). {@code null} for {@code ialg=null}.
     *
     * @return a newly allocated array the caller must wipe, or {@code null}
     */
    public static byte[] espIk(String ialg, byte[] ikIm, byte[] ckIm) {
        if (ialg == null || "null".equalsIgnoreCase(ialg)) {
            return null;
        }
        checkKey(ikIm, "IKIM");
        checkKey(ckIm, "CKIM");
        if ("hmac-sha-1-96".equalsIgnoreCase(ialg)) {
            // 2514-2515: IKESP = IKIM ‖ 32 zero bits.
            byte[] out = new byte[IK_HMAC_SHA1_96];
            System.arraycopy(ikIm, 0, out, 0, KEY_128);
            return out;
        }
        if ("aes-gmac".equalsIgnoreCase(ialg)) {
            // 2517 + 2519-2529: IKESP = IKIM plus the salt from the KDF.
            byte[] out = new byte[KEY_128 + SALT_LEN];
            System.arraycopy(ikIm, 0, out, 0, KEY_128);
            byte[] salt = salt(FC_AES_GMAC_SALT, P0_AES_GMAC_SALT, ckIm, ikIm);
            try {
                System.arraycopy(salt, 0, out, KEY_128, SALT_LEN);
            } finally {
                Arrays.fill(salt, (byte) 0);
            }
            return out;
        }
        throw new IllegalArgumentException("unsupported integrity algorithm: " + ialg);
    }

    /**
     * The 32 least significant bits of {@code KDF(CKIM ‖ IKIM, FC ‖ P0 ‖ L0)}
     * (TS 33.203 Annex I 2519-2529, 2537-2548). The KDF is TS 33.220 Annex B
     * (HMAC-SHA-256, not in this sandbox); {@code L0} is the length of {@code P0} in
     * octets as two octets big-endian (TS 33.401 Annex A.1.1 in
     * {@code .agent/specs/ts_133401v160400p.txt:4958-4991}).
     */
    static byte[] salt(int fc, String p0, byte[] ckIm, byte[] ikIm) {
        byte[] key = new byte[KEY_128 * 2];
        System.arraycopy(ckIm, 0, key, 0, KEY_128);
        System.arraycopy(ikIm, 0, key, KEY_128, KEY_128);
        byte[] input = null;
        byte[] kdf = null;
        try {
            byte[] p0Bytes = p0.getBytes(StandardCharsets.US_ASCII);
            input = ByteBuffer.allocate(1 + p0Bytes.length + 2)
                    .put((byte) fc)
                    .put(p0Bytes)
                    .putShort((short) p0Bytes.length)
                    .array();
            kdf = hmacSha256(key, input);
            return Arrays.copyOfRange(kdf, kdf.length - SALT_LEN, kdf.length);
        } finally {
            Arrays.fill(key, (byte) 0);
            if (input != null) {
                Arrays.fill(input, (byte) 0);
            }
            if (kdf != null) {
                Arrays.fill(kdf, (byte) 0);
            }
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(input);
        } catch (java.security.GeneralSecurityException e) {
            // No key material in the message: the algorithm is a JCE constant.
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static void checkKey(byte[] key, String name) {
        if (key == null || key.length != KEY_128) {
            throw new IllegalArgumentException(name + " must be 128 bits (" + KEY_128 + " octets)");
        }
    }
}
