CREATE TABLE IF NOT EXISTS platform.refresh_tokens (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES platform.users(id) ON DELETE CASCADE,
    tenant_id UUID NOT NULL REFERENCES platform.tenants(id) ON DELETE CASCADE,
    session_id UUID NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    token_version INTEGER NOT NULL,
    membership_version INTEGER NOT NULL,
    expiry TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_platform_refresh_tokens_hash UNIQUE (token_hash)
);

CREATE INDEX IF NOT EXISTS ix_platform_refresh_tokens_user_tenant
    ON platform.refresh_tokens(user_id, tenant_id);
CREATE INDEX IF NOT EXISTS ix_platform_refresh_tokens_expiry
    ON platform.refresh_tokens(expiry);
