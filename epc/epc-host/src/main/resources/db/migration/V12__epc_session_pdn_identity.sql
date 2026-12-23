-- W9: a session checkpoint is one PDN connection, identified by [IMSI, EBI] (TS 29.274 §7.2.1).
--
-- arp: Allocation/Retention Priority octet of the default bearer (TS 29.274 §8.86,
-- carried in the Bearer QoS, §8.15).
-- A Downlink Data Notification (§7.2.11, Table 7.2.11.1-1) after a failover needs it on
-- the node that did not see the Create Session. Rows written before this migration read
-- 0 = not known: the DDN leaves the conditional ARP IE out (and logs it) instead of failing.
ALTER TABLE epc_session_checkpoint ADD COLUMN IF NOT EXISTS arp integer NOT NULL DEFAULT 0;

-- The S11 tunnel is per UE: one TEID can carry several PDN connections of the same IMSI.
CREATE INDEX IF NOT EXISTS idx_epc_session_imsi ON epc_session_checkpoint (role, imsi);
-- Inbound PFCP reports after a failover are correlated by the CP SEID.
CREATE INDEX IF NOT EXISTS idx_epc_session_pfcp_seid ON epc_session_checkpoint (pfcp_seid);

-- session_id used to be role|imsi/apn/ebi. The key is now role|imsi/ebi, so an old row
-- cannot be addressed any more. Checkpoints are transient state (a node rebuilds them
-- from the next request of the UE), so the unreachable rows are dropped here.
DELETE FROM epc_session_checkpoint
 WHERE session_id ~ '^(sgw|pgw)\|[0-9]+/[^/]+/[0-9]+$';
