-- The immutable tenant registry determines event ownership, never request input.
DO $$
DECLARE owner_id uuid;
BEGIN
  SELECT id INTO STRICT owner_id FROM platform.tenants WHERE schema_name=current_schema();
  EXECUTE format('ALTER TABLE notification_outbox ADD COLUMN tenant_id uuid NOT NULL DEFAULT %L::uuid',owner_id);
  EXECUTE format('ALTER TABLE notification_outbox ADD CONSTRAINT chk_outbox_tenant CHECK (tenant_id=%L::uuid)',owner_id);
END $$;
