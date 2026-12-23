-- Cx S-CSCF name + Diameter route stored at MAR (TS 29.228 §6.3.1 step 5: the HSS
-- stores the S-CSCF name received in the request; §8.1.1: the HSS compares the
-- Diameter client address of the newly assigned S-CSCF with the stored one).
-- Origin-Host is that Diameter client address and is the Destination-Host of the
-- server-initiated RTR/PPR (RFC 6733 §6.1.3), not the configured Server-Name host.
-- Runs against postgres-epc / epc only.
-- Same bytes in both migration sets (epc-host db/migration and epc-hss db/migration-hss), so the
-- Flyway version and checksum are identical whichever process applies it first.

ALTER TABLE epc_subscriber
    ADD COLUMN IF NOT EXISTS scscf_origin_host  TEXT,
    ADD COLUMN IF NOT EXISTS scscf_origin_realm TEXT;

COMMENT ON COLUMN epc_subscriber.scscf_origin_host IS
    'Origin-Host of the S-CSCF that sent the Cx request (TS 29.228 §8.1.1 Diameter client address); RTR/PPR Destination-Host';
COMMENT ON COLUMN epc_subscriber.scscf_origin_realm IS
    'Origin-Realm of that S-CSCF; RTR/PPR Destination-Realm (RFC 6733 §6.1.3)';
