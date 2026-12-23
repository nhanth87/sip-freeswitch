package et.elisa.ims.gm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * TS 33.203 Annex I key expansion. Every expected value is derived in the test from the
 * Annex I text (TS_33.203.md:2514-2548), with the KDF input string written out by hand
 * ({@code FC ‖ P0 ‖ L0}) and HMAC-SHA-256 computed independently of {@link GmKeys}:
 *
 * <pre>
 * CKIM = 000102...0e0f (128 bits), IKIM = 101112...1e1f (128 bits)
 * HMAC-SHA-1-96:  IKESP = IKIM ‖ 32 zero bits            (2514-2515)
 * AES-CBC:        CKESP = CKIM                           (2535)
 * AES-GCM:        CKESP = CKIM, salt = lsb32(KDF)        (2537-2548)
 *                 S = 0x59 ‖ "AES_GCM_SALT" ‖ 0x00 0x0C
 * AES-GMAC:       IKESP = IKIM, salt = lsb32(KDF)        (2517, 2519-2529)
 *                 S = 0x58 ‖ "AES_GMAC_SALT" ‖ 0x00 0x0D
 * KDF = HMAC-SHA-256(CKIM ‖ IKIM, S)                     (TS 33.220 Annex B)
 * </pre>
 */
class GmKeysTest {

    private static final byte[] CK = hex("000102030405060708090a0b0c0d0e0f");
    private static final byte[] IK = hex("101112131415161718191a1b1c1d1e1f");

    @Test
    void hmacSha1IntegrityKeyIsIkimFollowedBy32ZeroBits() {
        byte[] out = GmKeys.espIk("hmac-sha-1-96", IK, CK);
        assertEquals(20, out.length, "160-bit IKESP: 128-bit IKIM + 32 zero bits");
        assertArrayEquals(hex("101112131415161718191a1b1c1d1e1f00000000"), out);
    }

    @Test
    void aesCbcEncryptionKeyIsCkim() {
        assertArrayEquals(CK, GmKeys.espCk("aes-cbc", CK, IK));
    }

    @Test
    void aesGcmEncryptionKeyIsCkimPlusTheKdfSalt() {
        byte[] s = concat(hex("59"), "AES_GCM_SALT".getBytes(StandardCharsets.US_ASCII), hex("000c"));
        // Shown so the construction itself is pinned, not only its output.
        assertEquals("594145535f47434d5f53414c54000c", HexFormat.of().formatHex(s));
        byte[] expectedSalt = last4(hmacSha256(concat(CK, IK), s));

        byte[] out = GmKeys.espCk("aes-gcm", CK, IK);

        assertEquals(20, out.length, "128-bit key + 32-bit salt (gm-ipsecd contract)");
        assertArrayEquals(CK, Arrays.copyOf(out, 16));
        assertArrayEquals(expectedSalt, Arrays.copyOfRange(out, 16, 20));
    }

    @Test
    void aesGmacIntegrityKeyIsIkimPlusTheKdfSalt() {
        byte[] s = concat(hex("58"), "AES_GMAC_SALT".getBytes(StandardCharsets.US_ASCII), hex("000d"));
        assertEquals("584145535f474d41435f53414c54000d", HexFormat.of().formatHex(s));
        byte[] expectedSalt = last4(hmacSha256(concat(CK, IK), s));

        byte[] out = GmKeys.espIk("aes-gmac", IK, CK);

        assertEquals(20, out.length, "128-bit key + 32-bit salt (gm-ipsecd contract)");
        assertArrayEquals(IK, Arrays.copyOf(out, 16));
        assertArrayEquals(expectedSalt, Arrays.copyOfRange(out, 16, 20));
    }

    @Test
    void nullAlgorithmsProduceNoKey() {
        assertNull(GmKeys.espCk("null", CK, IK));
        assertNull(GmKeys.espIk("null", IK, CK));
    }

    @Test
    void keyMaterialMustBe128BitsAndTheAlgorithmSupported() {
        assertThrows(IllegalArgumentException.class, () -> GmKeys.espCk("aes-cbc", new byte[8], IK));
        assertThrows(IllegalArgumentException.class, () -> GmKeys.espIk("aes-gmac", new byte[17], CK));
        assertThrows(IllegalArgumentException.class, () -> GmKeys.espCk("aes-cbc", null, IK));
        assertThrows(IllegalArgumentException.class, () -> GmKeys.espCk("des", CK, IK));
        assertThrows(IllegalArgumentException.class, () -> GmKeys.espIk("md5", IK, CK));
    }

    /** The derivation must not modify the caller's AKA keying material. */
    @Test
    void derivationLeavesTheInputKeysUntouched() {
        byte[] ck = CK.clone();
        byte[] ik = IK.clone();
        GmKeys.espCk("aes-gcm", ck, ik);
        GmKeys.espIk("aes-gmac", ik, ck);
        assertArrayEquals(CK, ck);
        assertArrayEquals(IK, ik);
    }

    /** No exception message may carry key bytes (the class never logs either). */
    @Test
    void errorMessagesCarryNoKeyBytes() {
        String ckHex = HexFormat.of().formatHex(CK);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> GmKeys.espCk("aes-cbc", CK, new byte[1]));
        assertTrue(!e.getMessage().contains(ckHex), e.getMessage());
    }

    private static byte[] hmacSha256(byte[] key, byte[] input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(input);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] last4(byte[] b) {
        return Arrays.copyOfRange(b, b.length - 4, b.length);
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] out = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, at, p.length);
            at += p.length;
        }
        return out;
    }

    private static byte[] hex(String s) {
        return HexFormat.of().parseHex(s);
    }
}
