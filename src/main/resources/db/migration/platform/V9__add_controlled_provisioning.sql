ALTER TABLE platform.users
    ADD COLUMN IF NOT EXISTS is_platform_admin BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE platform.tenants
    ADD COLUMN IF NOT EXISTS provisioning_state VARCHAR(20) NOT NULL DEFAULT 'PENDING';

ALTER TABLE platform.tenants
    ADD CONSTRAINT chk_platform_tenant_provisioning_state
    CHECK (provisioning_state IN ('PENDING', 'MIGRATING', 'READY', 'FAILED', 'SUSPENDED'));

UPDATE platform.tenants
SET provisioning_state='READY'
WHERE store_id=1625;

CREATE TABLE IF NOT EXISTS platform.provisioning_operations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id UUID REFERENCES platform.tenants(id) ON DELETE CASCADE,
    operation VARCHAR(40) NOT NULL,
    state VARCHAR(20) NOT NULL,
    detail TEXT,
    actor_user_id UUID REFERENCES platform.users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    CONSTRAINT chk_platform_provisioning_operation_state
        CHECK (state IN ('PENDING', 'MIGRATING', 'READY', 'FAILED', 'SUSPENDED'))
);

CREATE INDEX IF NOT EXISTS ix_platform_provisioning_operations_tenant
    ON platform.provisioning_operations(tenant_id, created_at DESC);
