package et.epc.hss;

import et.epc.api.Imsi;
import et.epc.crypto.AesEcb;
import et.epc.crypto.Bytes;
import et.epc.hss.app.HssBootstrap;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import javax.sql.DataSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Postgres HSS secret store. Ki/OPc/AMF are AES-wrapped at rest with a 16-byte
 * key-encryption-key (KEK) supplied at boot — never stored in cleartext. The
 * subscriber row references material only by {@code key_ref} = {@code IMSI}.
 * Production supersedes the KEK with an HSM; the interface stays {@link SecretStore}.
 *
 * <p>W15: this repo is public, so the KEK may never be missing or the public test
 * default {@link HssBootstrap#DEFAULT_KEK_HEX} — either stops the node at construction
 * with a message that names the setting, unless the explicit lab switch is on
 * ({@code hss.lab}/{@code HSS_LAB} here, {@code epc.lab}/{@code EPC_LAB} in the
 * epc-host image): then it is accepted with a WARN. The KEK value is never logged.</p>
 */
public final class JdbcSecretStore implements SecretStore {

    private static final Logger LOG = LogManager.getLogger(JdbcSecretStore.class);

    private final DataSource ds;
    private final byte[] kek;

    public JdbcSecretStore(DataSource ds, byte[] kek16) {
        this(ds, kek16, labSwitchOn());
    }

    /** Convenience constructor: parse a 32-hex-char KEK. */
    public JdbcSecretStore(DataSource ds, String kekHex) {
        this(ds, kekHex, labSwitchOn());
    }

    /**
     * Test/explicit-lab constructor. {@code lab=false} refuses a blank or public-default
     * KEK; {@code lab=true} accepts it with a WARN (the standalone HSS lab switch).
     */
    public JdbcSecretStore(DataSource ds, String kekHex, boolean lab) {
        this(ds, kekBytes(ds, kekHex, lab), lab);
    }

    private JdbcSecretStore(DataSource ds, byte[] kek16, boolean lab) {
        this.ds = Objects.requireNonNull(ds);
        if (kek16 == null || kek16.length != 16) {
            throw new IllegalArgumentException("KEK must be 16 bytes");
        }
        if (isPublicDefault(kek16) && !lab) {
            throw new IllegalStateException(refusal("the public default KEK"));
        }
        if (isPublicDefault(kek16)) {
            LOG.warn("epc-hss LAB MODE (hss.lab/epc.lab=true): using the public default KEK — never on"
                    + " a host with real subscriber secrets");
        }
        this.kek = kek16.clone();
    }

    private static byte[] kekBytes(DataSource ds, String kekHex, boolean lab) {
        Objects.requireNonNull(ds, "JdbcSecretStore requires a DataSource");
        String hex = kekHex == null ? "" : kekHex.trim().replace(" ", "");
        if (hex.isBlank()) {
            throw new IllegalStateException(refusal("unset"));
        }
        if (hex.equalsIgnoreCase(HssBootstrap.DEFAULT_KEK_HEX) && !lab) {
            throw new IllegalStateException(refusal("the public default KEK"));
        }
        byte[] kek = HexFormat.of().parseHex(hex);
        if (kek.length != 16) {
            throw new IllegalArgumentException("KEK must be 16 bytes (32 hex chars)");
        }
        return kek;
    }

    private static String refusal(String what) {
        return "refusing to start: the HSS key-encryption-key is " + what
                + " — Ki/OPc would be wrapped with a key published in the source tree."
                + " Set hss.secret.kek-hex (env HSS_SECRET_KEK_HEX) or, in the epc-host image,"
                + " epc.hss.secret.kek-hex (env EPC_KEK_HEX), or set the lab switch"
                + " (hss.lab / EPC_LAB) with a WARN.";
    }

    private static boolean isPublicDefault(byte[] kek16) {
        byte[] pub = HexFormat.of().parseHex(HssBootstrap.DEFAULT_KEK_HEX);
        if (kek16.length != pub.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < pub.length; i++) {
            diff |= kek16[i] ^ pub[i];
        }
        return diff == 0;
    }

    /**
     * The lab switch, from the same sources {@code HssLinks} reads: {@code -D} system
     * property {@code hss.lab} first, then the environment ({@code HSS_LAB}); the
     * epc-host image maps the same idea through {@code epc.lab}/{@code EPC_LAB}.
     */
    static boolean labSwitchOn() {
        return bool(System.getProperty("hss.lab"), "HSS_LAB")
                || bool(System.getProperty("epc.lab"), "EPC_LAB");
    }

    private static boolean bool(String property, String env) {
        String v = property != null ? property : System.getenv(env);
        return Boolean.parseBoolean(v == null ? "" : v.trim());
    }

    public void put(Imsi imsi, byte[] ki, byte[] opc, byte[] amf) {
        try (Connection c = ds.getConnection()) {
            put(c, imsi, ki, opc, amf);
        } catch (SQLException e) {
            throw new IllegalStateException("hss secret put", e);
        }
    }

    /**
     * Same upsert on the caller's connection, so an admin action can write the
     * subscriber row, its secret and the audit row in one transaction.
     */
    public void put(Connection c, Imsi imsi, byte[] ki, byte[] opc, byte[] amf) throws SQLException {
        Objects.requireNonNull(imsi);
        require16(ki, "ki");
        require16(opc, "opc");
        if (amf != null && amf.length == 2) {
            amf = java.util.Arrays.copyOf(amf, 16); // one AES block, zero-padded
        }
        require16(amf, "amf");
        String sql = """
                INSERT INTO epc_secret (imsi, ki_enc, opc_enc, amf_enc, kek_version)
                VALUES (?,?,?,?,1)
                ON CONFLICT (imsi) DO UPDATE SET
                  ki_enc = EXCLUDED.ki_enc,
                  opc_enc = EXCLUDED.opc_enc,
                  amf_enc = EXCLUDED.amf_enc,
                  updated_at = now()
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, imsi.digits());
            ps.setString(2, wrap(ki));
            ps.setString(3, wrap(opc));
            ps.setString(4, wrap(amf));
            ps.executeUpdate();
        }
    }

    @Override
    public byte[] ki(Imsi imsi) {
        return unwrap(imsi, "ki_enc");
    }

    @Override
    public byte[] opc(Imsi imsi) {
        return unwrap(imsi, "opc_enc");
    }

    /**
     * AMF is 16 bits (TS 33.102 §6.3.7); it is stored as one AES block (zero-padded) like
     * Ki/OPc. Returning the whole block put 16 octets of "AMF" into every AUTN — the MAC-A
     * fell off the end of RAND‖AUTN and no USIM could verify a Postgres-backed vector.
     */
    @Override
    public byte[] amf(Imsi imsi) {
        return java.util.Arrays.copyOf(unwrap(imsi, "amf_enc"), 2);
    }

    private byte[] unwrap(Imsi imsi, String column) {
        String sql = "SELECT " + column + " FROM epc_secret WHERE imsi = ?";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, imsi.digits());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("no secret for IMSI " + imsi.digits());
                }
                return AesEcb.decrypt(kek, Bytes.parseHex(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("hss secret read", e);
        }
    }

    private String wrap(byte[] block16) {
        return Bytes.toHex(AesEcb.encrypt(kek, block16));
    }

    private static void require16(byte[] v, String name) {
        if (v == null || v.length != 16) {
            throw new IllegalArgumentException(name + " must be 16 bytes");
        }
    }
}