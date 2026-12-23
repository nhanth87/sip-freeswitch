package et.epc.host.admin;

/**
 * SQL of the admin write paths. One transaction per admin action covers the
 * subscriber row, its secret, its APN/IMS rows and the audit row
 * ({@code epc_admin_audit}) so a failed audit insert rolls the whole action back.
 *
 * <p>Column names follow the Flyway schema of {@code postgres-epc / epc}
 * (V1-V11). No secret material is ever put on the subscriber row: Ki/OPc/AMF
 * live in {@code epc_secret} behind {@code key_ref}.</p>
 */
final class EpcAdminSql {

    private EpcAdminSql() {
    }

    static final String INSERT_SUBSCRIBER = """
            INSERT INTO epc_subscriber (
              imsi, msisdn, enabled, mcc, mnc, default_apn, apns_csv,
              qos_qci, charging_char, sqn, serving_mme_host, purged,
              ims_scscf_uri, impi, impu_csv, service_profile_json,
              ue_ambr_ul_bps, ue_ambr_dl_bps, key_ref)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;

    static final String UPDATE_SUBSCRIBER_PROFILE = """
            UPDATE epc_subscriber SET
              msisdn = ?, enabled = ?, mcc = ?, mnc = ?, default_apn = ?, apns_csv = ?,
              qos_qci = ?, charging_char = ?, ue_ambr_ul_bps = ?, ue_ambr_dl_bps = ?,
              updated_at = now()
            WHERE imsi = ?
            """;

    static final String SUSPEND_SUBSCRIBER = """
            UPDATE epc_subscriber SET enabled = false, purged = true, updated_at = now()
            WHERE imsi = ?
            """;

    static final String RESUME_SUBSCRIBER = """
            UPDATE epc_subscriber SET enabled = true, purged = false, updated_at = now()
            WHERE imsi = ?
            """;

    static final String RESET_SQN = """
            UPDATE epc_subscriber SET sqn = 0, updated_at = now() WHERE imsi = ?
            """;

    static final String DELETE_SUBSCRIBER = "DELETE FROM epc_subscriber WHERE imsi = ?";

    static final String DELETE_SECRET = "DELETE FROM epc_secret WHERE imsi = ?";

    static final String DELETE_APN_PROFILES = "DELETE FROM epc_apn_profile WHERE imsi = ?";

    static final String DELETE_IMS_IFC = "DELETE FROM epc_ims_ifc WHERE impi = ?";

    static final String UPDATE_IMS_IDENTITY = """
            UPDATE epc_subscriber SET
              impi = ?, impu_csv = ?, service_profile_json = ?, updated_at = now()
            WHERE imsi = ?
            """;

    static final String UPSERT_IMS_IFC = """
            INSERT INTO epc_ims_ifc (impi, ifc_json) VALUES (?,?)
            ON CONFLICT (impi) DO UPDATE SET
              ifc_json = EXCLUDED.ifc_json, updated_at = now()
            """;

    static final String UPSERT_APN_PROFILE = """
            INSERT INTO epc_apn_profile (
              imsi, apn, pdn_type, qci, arp_priority,
              preemption_capability, preemption_vulnerability,
              apn_ambr_ul_bps, apn_ambr_dl_bps, charging_characteristics, default_apn)
            VALUES (?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (imsi, apn) DO UPDATE SET
              pdn_type = EXCLUDED.pdn_type,
              qci = EXCLUDED.qci,
              arp_priority = EXCLUDED.arp_priority,
              preemption_capability = EXCLUDED.preemption_capability,
              preemption_vulnerability = EXCLUDED.preemption_vulnerability,
              apn_ambr_ul_bps = EXCLUDED.apn_ambr_ul_bps,
              apn_ambr_dl_bps = EXCLUDED.apn_ambr_dl_bps,
              charging_characteristics = EXCLUDED.charging_characteristics,
              default_apn = EXCLUDED.default_apn,
              updated_at = now()
            """;

    static final String DELETE_APN_PROFILE =
            "DELETE FROM epc_apn_profile WHERE imsi = ? AND apn = ?";

    static final String RENAME_SUBSCRIBER = """
            UPDATE epc_subscriber SET imsi = ?, updated_at = now() WHERE imsi = ?
            """;

    static final String RENAME_APN_PROFILES = "UPDATE epc_apn_profile SET imsi = ? WHERE imsi = ?";

    static final String RENAME_SECRET = "UPDATE epc_secret SET imsi = ? WHERE imsi = ?";
}
