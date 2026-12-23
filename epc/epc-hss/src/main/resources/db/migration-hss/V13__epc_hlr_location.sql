-- HLR location management over MAP (TS 29.002 §8.1.2 UpdateLocation,
-- §8.1.7 UpdateGprsLocation, §8.1.3 CancelLocation, §8.1.6 PurgeMS,
-- §8.8.1 InsertSubscriberData). Runs against postgres-epc / epc only.
-- The VLR/MSC and SGSN location is per domain and separate from the S6a
-- serving MME (serving_mme_host). No secret material here (Ki/OPc stay in
-- epc_secret via key_ref).
-- Same-content copy: epc-hss/src/main/resources/db/migration-hss/V13__epc_hlr_location.sql

ALTER TABLE epc_subscriber
    ADD COLUMN IF NOT EXISTS vlr_number            TEXT,
    ADD COLUMN IF NOT EXISTS msc_number            TEXT,
    ADD COLUMN IF NOT EXISTS sgsn_number           TEXT,
    ADD COLUMN IF NOT EXISTS sgsn_address          TEXT,
    ADD COLUMN IF NOT EXISTS roaming_allowed       BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS bearer_services_csv   TEXT,
    ADD COLUMN IF NOT EXISTS teleservices_csv      TEXT;

ALTER TABLE epc_apn_profile
    ADD COLUMN IF NOT EXISTS map_pdp_type_hex        TEXT,
    ADD COLUMN IF NOT EXISTS map_qos_subscribed_hex  TEXT;

COMMENT ON COLUMN epc_subscriber.vlr_number IS
    'Serving VLR number from MAP UpdateLocation (TS 29.002 §8.1.2), separate from serving_mme_host (S6a)';
COMMENT ON COLUMN epc_subscriber.msc_number IS
    'Serving MSC number from MAP UpdateLocation (TS 29.002 §8.1.2)';
COMMENT ON COLUMN epc_subscriber.sgsn_number IS
    'Serving SGSN number from MAP UpdateGprsLocation (TS 29.002 §8.1.7)';
COMMENT ON COLUMN epc_subscriber.sgsn_address IS
    'Serving SGSN GSN address from MAP UpdateGprsLocation (TS 29.002 §8.1.7)';
COMMENT ON COLUMN epc_subscriber.roaming_allowed IS
    'HLR roaming permission: false answers UpdateLocation/UpdateGprsLocation with roamingNotAllowed (TS 29.002 §8.1.2.3)';
COMMENT ON COLUMN epc_subscriber.bearer_services_csv IS
    'MAP ExtBearerServiceCode values (jSS7 BearerServiceCodeValue names) sent in InsertSubscriberData';
COMMENT ON COLUMN epc_subscriber.teleservices_csv IS
    'MAP ExtTeleserviceCode values (jSS7 TeleserviceCodeValue names) sent in InsertSubscriberData';
COMMENT ON COLUMN epc_apn_profile.map_pdp_type_hex IS
    'MAP PDP-Type octet for this APN (TS 29.002 §8.8.1); NULL = APN is not sent as GPRS subscription data';
COMMENT ON COLUMN epc_apn_profile.map_qos_subscribed_hex IS
    'MAP QoS-Subscribed (TS 29.002 §7.6.3.47, TS 24.008 QoS octets 3-5) hex; NULL = not sent';
