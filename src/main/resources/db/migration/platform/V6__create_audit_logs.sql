CREATE TABLE IF NOT EXISTS platform.audit_logs (
    id UUID PRIMARY KEY,
    actor UUID,
    action VARCHAR(100) NOT NULL,
    target VARCHAR(255),
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    timestamp TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS ix_platform_audit_timestamp
    ON platform.audit_logs(timestamp DESC);
