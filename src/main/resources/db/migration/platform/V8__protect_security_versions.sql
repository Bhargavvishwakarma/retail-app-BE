-- Database-side changes cannot accidentally revive a previously valid JWT.
CREATE FUNCTION platform.bump_security_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'users' THEN
        IF (NEW.status,NEW.password_hash,NEW.google_sub) IS DISTINCT FROM (OLD.status,OLD.password_hash,OLD.google_sub)
           AND NEW.token_version = OLD.token_version THEN
            NEW.token_version := OLD.token_version + 1;
        END IF;
    ELSE
        IF (NEW.status,NEW.role) IS DISTINCT FROM (OLD.status,OLD.role)
           AND NEW.membership_version = OLD.membership_version THEN
            NEW.membership_version := OLD.membership_version + 1;
        END IF;
    END IF;
    NEW.updated_at := CURRENT_TIMESTAMP;
    RETURN NEW;
END $$;
CREATE TRIGGER users_security_version BEFORE UPDATE ON platform.users FOR EACH ROW EXECUTE FUNCTION platform.bump_security_version();
CREATE TRIGGER membership_security_version BEFORE UPDATE ON platform.tenant_memberships FOR EACH ROW EXECUTE FUNCTION platform.bump_security_version();
CREATE FUNCTION platform.protect_tenant_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id,NEW.store_id,NEW.schema_name) IS DISTINCT FROM (OLD.id,OLD.store_id,OLD.schema_name) THEN
        RAISE EXCEPTION 'Tenant identity is immutable';
    END IF;
    NEW.updated_at := CURRENT_TIMESTAMP;
    RETURN NEW;
END $$;
CREATE TRIGGER tenant_identity BEFORE UPDATE ON platform.tenants FOR EACH ROW EXECUTE FUNCTION platform.protect_tenant_identity();
