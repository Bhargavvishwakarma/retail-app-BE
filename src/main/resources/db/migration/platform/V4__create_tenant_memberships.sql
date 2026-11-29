CREATE TABLE IF NOT EXISTS platform.tenant_memberships (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES platform.users(id) ON DELETE CASCADE,
    tenant_id UUID NOT NULL REFERENCES platform.tenants(id) ON DELETE CASCADE,
    role VARCHAR(30) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    membership_version INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_platform_membership_user_tenant UNIQUE (user_id, tenant_id),
    CONSTRAINT chk_platform_membership_role CHECK (role IN ('OWNER', 'RECEPTIONIST')),
    CONSTRAINT chk_platform_membership_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'REVOKED'))
);

CREATE INDEX IF NOT EXISTS ix_platform_memberships_user_status
    ON platform.tenant_memberships(user_id, status);
