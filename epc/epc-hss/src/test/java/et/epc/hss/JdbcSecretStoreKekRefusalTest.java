package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.hss.app.HssBootstrap;
import java.util.HexFormat;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * W15 KEK gate: the repo is public, so the HSS key-encryption-key may never be missing
 * or the public test default — either stops the node at construction with a message
 * that names the setting, unless the explicit lab switch is on. The KEK value is never
 * part of a message.
 */
class JdbcSecretStoreKekRefusalTest {

    private static final DataSource DS = new org.postgresql.ds.PGSimpleDataSource();

    private static final String PUBLIC = HssBootstrap.DEFAULT_KEK_HEX;
    private static final String PRIVATE = "112233445566778899aabbccddeeff00";

    @Test
    void missingKekStopsTheNodeNamingTheSetting() {
        for (String blank : new String[] {null, "", "   "}) {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> new JdbcSecretStore(DS, blank));
            assertTrue(e.getMessage().contains("hss.secret.kek-hex"), e.getMessage());
            assertTrue(e.getMessage().contains("EPC_KEK_HEX"), e.getMessage());
        }
    }

    @Test
    void publicDefaultKekIsRefusedAndNeverEchoed() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new JdbcSecretStore(DS, PUBLIC));
        assertTrue(e.getMessage().contains("public default KEK"), e.getMessage());
        assertFalse(e.getMessage().contains(PUBLIC), "the KEK value must never be echoed");

        e = assertThrows(IllegalStateException.class,
                () -> new JdbcSecretStore(DS, PUBLIC.toUpperCase()));
        assertFalse(e.getMessage().contains(PUBLIC.toUpperCase()));

        // the raw-bytes constructor is refused too
        e = assertThrows(IllegalStateException.class,
                () -> new JdbcSecretStore(DS, HexFormat.of().parseHex(PUBLIC)));
        assertTrue(e.getMessage().contains("public default KEK"), e.getMessage());
    }

    @Test
    void labSwitchAcceptsThePublicDefaultWithTheDocumentedSemantics() {
        assertDoesNotThrow(() -> new JdbcSecretStore(DS, PUBLIC, true));
        assertDoesNotThrow(() -> new JdbcSecretStore(DS, PUBLIC.toUpperCase(), true));
    }

    @Test
    void blankKekIsRefusedEvenUnderTheLabSwitch() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new JdbcSecretStore(DS, " ", true));
        assertTrue(e.getMessage().contains("unset"), e.getMessage());
    }

    @Test
    void privateKekConstructs() {
        assertDoesNotThrow(() -> new JdbcSecretStore(DS, PRIVATE, false));
        assertDoesNotThrow(() -> new JdbcSecretStore(DS, PRIVATE));
    }
}
