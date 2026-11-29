CREATE TABLE platform.bootstrap_history (
    name TEXT PRIMARY KEY,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- Reject ambiguous normalized identities rather than silently merging accounts.
CREATE UNIQUE INDEX uq_platform_users_normalized_email ON platform.users(lower(btrim(email)));
UPDATE platform.users SET email=lower(btrim(email));
ALTER TABLE platform.users ADD CONSTRAINT chk_users_normalized_email CHECK (email=lower(btrim(email)) AND email <> '');
ALTER TABLE platform.users ADD CONSTRAINT chk_users_version CHECK (token_version >= 0);
ALTER TABLE platform.tenant_memberships ADD CONSTRAINT chk_membership_version CHECK (membership_version >= 0);
ALTER TABLE platform.tenants ADD CONSTRAINT chk_store_schema CHECK (store_id > 0 AND schema_name='s' || store_id::text);
CREATE INDEX ix_memberships_tenant_status ON platform.tenant_memberships(tenant_id,status);
ALTER TABLE platform.refresh_tokens ADD CONSTRAINT fk_refresh_membership FOREIGN KEY (user_id,tenant_id)
    REFERENCES platform.tenant_memberships(user_id,tenant_id) ON DELETE CASCADE;
ALTER TABLE platform.refresh_tokens ADD CONSTRAINT chk_refresh_versions CHECK (token_version >= 0 AND membership_version >= 0);
ALTER TABLE platform.refresh_tokens ADD CONSTRAINT chk_refresh_hash CHECK (token_hash ~ '^[0-9a-f]{64}$');
ALTER TABLE platform.users ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE platform.tenants ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE platform.tenant_memberships ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE platform.refresh_tokens ALTER COLUMN id SET DEFAULT gen_random_uuid();
ALTER TABLE platform.audit_logs ALTER COLUMN id SET DEFAULT gen_random_uuid();
