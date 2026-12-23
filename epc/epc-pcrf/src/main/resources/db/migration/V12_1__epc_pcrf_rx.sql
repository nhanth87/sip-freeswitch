-- PCRF Rx state in the same Postgres store as the Gx IP-CAN session (TS 29.214).
-- Lives in epc-pcrf so the epc-host deployment picks it up from the classpath.
-- Version 12.1 leaves room for another module's V12.

ALTER TABLE epc_ipcan_session ADD COLUMN IF NOT EXISTS origin_host VARCHAR(255);
ALTER TABLE epc_ipcan_session ADD COLUMN IF NOT EXISTS origin_realm VARCHAR(255);
ALTER TABLE epc_ipcan_session ADD COLUMN IF NOT EXISTS ipcan_type BIGINT;
ALTER TABLE epc_ipcan_session ADD COLUMN IF NOT EXISTS rat_type BIGINT;

-- One row per AF (Rx) session, including the deferred AAA correlation.
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS ue_ipv4 VARCHAR(45);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS af_origin_host VARCHAR(255);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS af_origin_realm VARCHAR(255);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS pcef_origin_host VARCHAR(255);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS pcef_origin_realm VARCHAR(255);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS ipcan_type BIGINT;
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS rat_type BIGINT;
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS specific_actions TEXT;
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS remove_rule_names TEXT;
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS operation_id VARCHAR(64);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS pending_hop_by_hop BIGINT;
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS pending_end_to_end BIGINT;
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS aaa_result BIGINT;
ALTER TABLE epc_pcrf_af_session ALTER COLUMN rule_name DROP NOT NULL;

CREATE INDEX IF NOT EXISTS epc_pcrf_af_session_ipcan ON epc_pcrf_af_session (ipcan_session_id);

-- Dynamic PCC rules of an AF session (Charging-Rule-Definition content).
CREATE TABLE IF NOT EXISTS epc_pcrf_af_rule (
    af_session_id   VARCHAR(255) NOT NULL,
    ordinal         INT NOT NULL,
    media_component BIGINT NOT NULL,
    flow_number     BIGINT NOT NULL,
    rtcp            BOOLEAN NOT NULL,
    name            VARCHAR(128) NOT NULL,
    qci             INT NOT NULL,
    arp_priority    INT NOT NULL,
    preempt_cap     BOOLEAN NOT NULL,
    preempt_vuln    BOOLEAN NOT NULL,
    mbr_ul_bps      BIGINT NOT NULL,
    mbr_dl_bps      BIGINT NOT NULL,
    gbr_ul_bps      BIGINT NOT NULL,
    gbr_dl_bps      BIGINT NOT NULL,
    flow_status     BIGINT NOT NULL,
    flows           TEXT NOT NULL,
    PRIMARY KEY (af_session_id, ordinal)
);

-- The single outstanding Gx RAR per IP-CAN session (TS 29.212 §5.6.4).
CREATE TABLE IF NOT EXISTS epc_pcrf_gx_rar (
    ipcan_session_id VARCHAR(255) PRIMARY KEY,
    af_session_id    VARCHAR(255) NOT NULL,
    operation_id     VARCHAR(64) NOT NULL,
    purpose          VARCHAR(16) NOT NULL,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
