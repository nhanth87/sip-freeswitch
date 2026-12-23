-- Access-Network-Charging-Identifier correlation: the Gx identifier (TS 29.212
-- §5.3.22) the PCRF forwards to the AF in the Rx AAA (TS 29.214 §4.4.1, §5.3.3).
-- Version 14.1 sorts after the highest migration of epc-host (V14), so it is not
-- applied out of order on an existing database.

ALTER TABLE epc_ipcan_session ADD COLUMN IF NOT EXISTS an_charging_identifier TEXT;

-- IPv6 UE prefix binding (RFC 3162 §2.3 layout, TS 29.214 §4.4.1).
ALTER TABLE epc_ipcan_session ADD COLUMN IF NOT EXISTS ue_ipv6_prefix VARCHAR(64);
ALTER TABLE epc_pcrf_af_session ADD COLUMN IF NOT EXISTS ue_ipv6_prefix VARCHAR(64);

-- Content-Version of an AF rule (TS 29.214 §5.3.10).
ALTER TABLE epc_pcrf_af_rule ADD COLUMN IF NOT EXISTS content_version BIGINT;

-- One server-initiated Rx failure RAR per AF session, correlated through its RAA/timeout.
CREATE TABLE IF NOT EXISTS epc_pcrf_rx_rar (
    af_session_id VARCHAR(255) PRIMARY KEY,
    operation_id  VARCHAR(64) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
