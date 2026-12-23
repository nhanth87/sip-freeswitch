package et.elisa.bootstrap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * W15 start gate: every protected setting must arrive from the environment — a missing
 * or known-public value stops the node with a message that names the setting; the
 * explicit lab switch ({@code sf.lab}) is the only allowance. No secret value may appear
 * in any refusal message.
 */
class StartupSecretsTest {

    /** A full operator-supplied set: no lab value anywhere. */
    private StartupSecrets.Values operatorValues() {
        return new StartupSecrets.Values(
                "db-" + HexFormat.of().formatHex(new byte[7]),
                "key-" + HexFormat.of().formatHex(new byte[7]),
                "hmac-" + HexFormat.of().formatHex(new byte[7]),
                "boot-" + HexFormat.of().formatHex(new byte[7]),
                HexFormat.of().formatHex(new byte[16]),
                "esl-" + HexFormat.of().formatHex(new byte[7]),
                "turn-" + HexFormat.of().formatHex(new byte[7]));
    }

    /** Copy with one field replaced (records cannot be written reflectively). */
    private static StartupSecrets.Values with(StartupSecrets.Values v, String db, String key,
            String hmac, String boot, String kek, String esl) {
        return new StartupSecrets.Values(db, key, hmac, boot, kek, esl, v.turnCredential());
    }

    private static String refusing(StartupSecrets.Values v, boolean scscf) {
        try {
            StartupSecrets.requireSecrets(false, scscf, v);
            return null;
        } catch (IllegalStateException e) {
            return e.getMessage();
        }
    }

    private static void assertStopsNaming(StartupSecrets.Values v, String setting) {
        String msg = refusing(v, true);
        assertNotNull(msg, setting + " must stop the node");
        assertTrue(msg.contains(setting), "message must name the setting: " + msg);
    }

    @Test
    void operatorSuppliedValuesStartTheNode() {
        assertDoesNotThrow(() -> StartupSecrets.requireSecrets(false, true, operatorValues()));
        assertDoesNotThrow(() -> StartupSecrets.requireSecrets(false, false, operatorValues()));
    }

    @Test
    void everyMissingSecretStopsTheNodeNamingItsSetting() {
        StartupSecrets.Values v = operatorValues();
        assertStopsNaming(with(v, "", v.apiKey(), v.hmacSecret(), v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "quarkus.datasource.password (SF_DB_PASSWORD)");
        assertStopsNaming(with(v, v.dbPassword(), "", v.hmacSecret(), v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "sf.admin.api-key (SF_ADMIN_API_KEY)");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), "", v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "sf.admin.session-hmac-secret (SF_ADMIN_SESSION_HMAC_SECRET)");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(), "", v.kekHex(), v.eslPassword()),
                "sf.admin.bootstrap-password (SF_ADMIN_BOOTSTRAP_PASSWORD)");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(), v.bootstrapPassword(), "", v.eslPassword()),
                "sf.ims.secret.kek-hex (SF_IMS_SECRET_KEK_HEX)");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(), v.bootstrapPassword(), v.kekHex(), ""),
                "sf.esl.password (SF_ESL_PASSWORD)");
        // whitespace-only is missing too
        assertStopsNaming(with(v, v.dbPassword(), " ", v.hmacSecret(), v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "sf.admin.api-key (SF_ADMIN_API_KEY)");
    }

    @Test
    void knownPublicDefaultsAreRefused() {
        StartupSecrets.Values v = operatorValues();
        assertStopsNaming(with(v, StartupSecrets.LAB_DB_PASSWORD, v.apiKey(), v.hmacSecret(),
                        v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "quarkus.datasource.password");
        assertStopsNaming(with(v, v.dbPassword(), StartupSecrets.LAB_ADMIN_API_KEY, v.hmacSecret(),
                        v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "sf.admin.api-key");
        // both the old and the lab-profile HMAC default are public
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), StartupSecrets.LAB_HMAC_SECRET,
                        v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "sf.admin.session-hmac-secret");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), StartupSecrets.LEGACY_HMAC_SECRET,
                        v.bootstrapPassword(), v.kekHex(), v.eslPassword()),
                "sf.admin.session-hmac-secret");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(),
                        StartupSecrets.LAB_BOOTSTRAP_PASSWORD, v.kekHex(), v.eslPassword()),
                "sf.admin.bootstrap-password");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(), v.bootstrapPassword(),
                        StartupSecrets.LAB_KEK_HEX.toUpperCase(), v.eslPassword()),
                "sf.ims.secret.kek-hex");
        assertStopsNaming(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(), v.bootstrapPassword(),
                        v.kekHex(), StartupSecrets.LAB_ESL_PASSWORD),
                "sf.esl.password");
    }

    @Test
    void labSwitchAllowsThePublicValuesWithoutStopping() {
        StartupSecrets.Values lab = new StartupSecrets.Values(StartupSecrets.LAB_DB_PASSWORD,
                StartupSecrets.LAB_ADMIN_API_KEY, StartupSecrets.LAB_HMAC_SECRET,
                StartupSecrets.LAB_BOOTSTRAP_PASSWORD, StartupSecrets.LAB_KEK_HEX,
                StartupSecrets.LAB_ESL_PASSWORD, StartupSecrets.LAB_TURN_CREDENTIAL);
        assertDoesNotThrow(() -> StartupSecrets.requireSecrets(true, true, lab));
        // a missing value under the lab switch is still refused — the switch allows
        // values, it does not invent them
        assertThrows(IllegalStateException.class,
                () -> StartupSecrets.requireSecrets(true, true, with(lab, lab.dbPassword(), "",
                        lab.hmacSecret(), lab.bootstrapPassword(), lab.kekHex(), lab.eslPassword())));
    }

    @Test
    void eslPasswordIsOnlyRequiredOnScscfNodes() {
        StartupSecrets.Values v = operatorValues();
        StartupSecrets.Values noEsl = with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(),
                v.bootstrapPassword(), v.kekHex(), "");
        assertDoesNotThrow(() -> StartupSecrets.requireSecrets(false, false, noEsl));
        assertStopsNaming(noEsl, "sf.esl.password");
    }

    @Test
    void turnCredentialIsOptionalButItsPublicDefaultIsRefused() {
        StartupSecrets.Values v = operatorValues();
        StartupSecrets.Values blankTurn = new StartupSecrets.Values(v.dbPassword(), v.apiKey(),
                v.hmacSecret(), v.bootstrapPassword(), v.kekHex(), v.eslPassword(), "");
        assertDoesNotThrow(() -> StartupSecrets.requireSecrets(false, true, blankTurn));
        StartupSecrets.Values publicTurn = new StartupSecrets.Values(v.dbPassword(), v.apiKey(),
                v.hmacSecret(), v.bootstrapPassword(), v.kekHex(), v.eslPassword(),
                StartupSecrets.LAB_TURN_CREDENTIAL);
        assertStopsNaming(publicTurn, "sf.media.turn.credential");
        assertDoesNotThrow(() -> StartupSecrets.requireSecrets(true, true, publicTurn));
    }

    @Test
    void noneSentinelCountsAsUnset() {
        // Properties use ${VAR:none} (empty ${VAR:} String defaults do not load);
        // the sentinel must behave exactly like a missing value at the gate.
        StartupSecrets.Values v = with(operatorValues(), "none", "none", "none", "none", "none", "none");
        assertStopsNaming(v, "quarkus.datasource.password");
        // ...and clean() maps it away for consumers:
        assertEquals("", StartupSecrets.clean("none"));
        assertEquals("", StartupSecrets.clean(" NONE "));
        assertEquals("x", StartupSecrets.clean("x"));
    }

    @Test
    void refusalMessagesNeverCarryTheValue() {
        StartupSecrets.Values v = operatorValues();
        String msg = refusing(with(v, v.dbPassword(), v.apiKey(), v.hmacSecret(), v.bootstrapPassword(),
                StartupSecrets.LAB_KEK_HEX, StartupSecrets.LAB_ESL_PASSWORD), true);
        assertNotNull(msg);
        assertFalse(msg.contains(StartupSecrets.LAB_ESL_PASSWORD), "ESL value must not be echoed: " + msg);
        assertFalse(msg.contains(StartupSecrets.LAB_KEK_HEX), "KEK value must not be echoed: " + msg);
        assertFalse(msg.contains(StartupSecrets.LAB_KEK_HEX.toUpperCase()), "KEK value must not be echoed: " + msg);
    }
}
