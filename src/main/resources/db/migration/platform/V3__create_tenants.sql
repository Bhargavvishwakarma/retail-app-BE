CREATE TABLE IF NOT EXISTS platform.tenants (
    id UUID PRIMARY KEY,
    store_id BIGINT NOT NULL,
    store_name VARCHAR(255) NOT NULL,
    schema_name VARCHAR(63) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    timezone VARCHAR(100) NOT NULL DEFAULT 'UTC',
    currency VARCHAR(10) NOT NULL DEFAULT 'USD',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_platform_tenants_store_id UNIQUE (store_id),
    CONSTRAINT uq_platform_tenants_schema_name UNIQUE (schema_name),
    CONSTRAINT chk_platform_tenants_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'ARCHIVED')),
    CONSTRAINT chk_platform_tenants_schema_name CHECK (schema_name ~ '^s[0-9]+$')
);

CREATE INDEX IF NOT EXISTS ix_platform_tenants_status ON platform.tenants(status);
