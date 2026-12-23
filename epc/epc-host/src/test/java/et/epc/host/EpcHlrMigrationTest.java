package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The HLR schema migration is shipped twice: {@code db/migration} (epc-host's
 * Flyway set) and {@code db/migration-hss} (what {@code HssMain} runs). Both
 * must have the same version and the same bytes, or the two processes would
 * apply different checksums to the shared {@code epc} database.
 *
 * <p>No database is opened: the SQL text is checked as a resource.</p>
 */
class EpcHlrMigrationTest {

    static final String HOST = "/db/migration/V13__epc_hlr_location.sql";
    static final String HSS = "/db/migration-hss/V13__epc_hlr_location.sql";

    static String resource(String path) throws IOException {
        try (InputStream in = EpcHlrMigrationTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "missing resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void bothFlywaySetsShipTheSameV13Migration() throws IOException {
        String host = resource(HOST);
        String hss = resource(HSS);
        assertTrue(host.equals(hss), "db/migration and db/migration-hss V13 must be byte-identical");
    }

    @Test
    void migrationAddsTheHlrLocationAndMapColumns() throws IOException {
        String sql = resource(HOST);
        for (String column : new String[] {
                "vlr_number", "msc_number", "sgsn_number", "sgsn_address", "roaming_allowed",
                "bearer_services_csv", "teleservices_csv",
                "map_pdp_type_hex", "map_qos_subscribed_hex"}) {
            assertTrue(sql.contains(column), "missing column " + column);
        }
        assertTrue(sql.contains("ADD COLUMN IF NOT EXISTS"),
                "re-runnable: both Flyway sets may reach the same database");
        assertTrue(sql.contains("ALTER TABLE epc_subscriber"), "HLR data hangs off the HSS subscriber");
        assertTrue(sql.contains("ALTER TABLE epc_apn_profile"), "GPRS data comes from the APN profile");
    }

    @Test
    void migrationAddsExactlyTheNewColumns() throws IOException {
        String sql = resource(HOST);
        int added = sql.split("ADD COLUMN IF NOT EXISTS", -1).length - 1;
        org.junit.jupiter.api.Assertions.assertEquals(9, added,
                "only the HLR location / MAP columns are added, nothing is rewritten");
    }
}
