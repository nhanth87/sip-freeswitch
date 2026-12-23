-- EPC admin audit log (postgres-epc / epc database). Never Elisa.
-- Every admin write (subscriber, PCC rule, config) appends one row here.
-- If the audit row cannot be written, the action is refused.
CREATE TABLE epc_admin_audit (
    id              BIGSERIAL PRIMARY KEY,
    time            TIMESTAMPTZ NOT NULL DEFAULT now(),
    actor           TEXT,
    action          TEXT NOT NULL,
    target          TEXT NOT NULL,
    result          TEXT NOT NULL,
    changed_fields  TEXT,   -- JSON, secrets redacted; never Ki/OPc/AMF
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX epc_admin_audit_time ON epc_admin_audit (time DESC);
CREATE INDEX epc_admin_audit_actor ON epc_admin_audit (actor) WHERE actor IS NOT NULL;
CREATE INDEX epc_admin_audit_action ON epc_admin_audit (action);

COMMENT ON TABLE epc_admin_audit IS 'Append-only audit of EPC admin API writes (actor, action, target, result, redacted changed fields)';
COMMENT ON COLUMN epc_admin_audit.changed_fields IS 'JSON of changed column names to redacted values; secrets (Ki/OPc/AMF) are never present';
