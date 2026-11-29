# Store 9703 production provisioning runbook

## Status and execution boundary

**Preparation only. NOT EXECUTED.** This document was prepared from repository source. No production connection was made, no SQL was run, no schema, tenant, user, membership, or configuration was changed, and no commit or push was made.

**Controlled provisioning and owner onboarding are now implemented in the application, but this runbook remains NOT EXECUTED.** No production connection or write has been performed. Store 9703 must not be created unless the unchanged release, preflight, and change approval gates below are completed.

Target:

- Store ID: `9703`
- Schema: `s9703`
- Display name: `Store B`
- Existing protected tenant: Store ID `1625`, schema `s1625`

## Exact source inspected

Application code:

- [`TenantProvisioningService.java`](../src/main/java/com/retail/platform/TenantProvisioningService.java)
- [`FirstTenantBootstrap.java`](../src/main/java/com/retail/platform/FirstTenantBootstrap.java)
- [`PlatformAccessService.java`](../src/main/java/com/retail/platform/PlatformAccessService.java)
- [`PlatformStaffService.java`](../src/main/java/com/retail/platform/PlatformStaffService.java)
- [`TenantContext.java`](../src/main/java/com/retail/tenancy/TenantContext.java)
- [`TenantInfo.java`](../src/main/java/com/retail/tenancy/TenantInfo.java)
- [`TenantMigrationReadiness.java`](../src/main/java/com/retail/tenancy/TenantMigrationReadiness.java)
- [`DataSourceConfiguration.java`](../src/main/java/com/retail/config/DataSourceConfiguration.java)
- [`AuthService.java`](../src/main/java/com/retail/service/AuthService.java)
- [`JwtService.java`](../src/main/java/com/retail/service/JwtService.java)
- [`JwtAuthenticationFilter.java`](../src/main/java/com/retail/config/JwtAuthenticationFilter.java)
- [`AuthController.java`](../src/main/java/com/retail/controller/AuthController.java)
- [`BootstrapOwnerConfig.java`](../src/main/java/com/retail/config/BootstrapOwnerConfig.java)
- [`SecurityConfig.java`](../src/main/java/com/retail/config/SecurityConfig.java)
- [`GoogleLoginService.java`](../src/main/java/com/retail/service/GoogleLoginService.java)

Platform Flyway migrations:

- `src/main/resources/db/migration/platform/V1__create_platform_schema.sql`
- `src/main/resources/db/migration/platform/V2__create_master_users.sql`
- `src/main/resources/db/migration/platform/V3__create_tenants.sql`
- `src/main/resources/db/migration/platform/V4__create_tenant_memberships.sql`
- `src/main/resources/db/migration/platform/V5__create_refresh_tokens.sql`
- `src/main/resources/db/migration/platform/V6__create_audit_logs.sql`
- `src/main/resources/db/migration/platform/V7__harden_platform_and_track_bootstrap.sql`
- `src/main/resources/db/migration/platform/V8__protect_security_versions.sql`

Tenant Flyway migrations:

- `src/main/resources/db/tenant/V1__initial_schema.sql`
- `src/main/resources/db/tenant/V2__add_workspace_theme_to_app_users.sql`
- `src/main/resources/db/tenant/V3__add_dashboard_summary_indexes.sql`
- `src/main/resources/db/tenant/V4__add_google_identity_and_account_access.sql`
- `src/main/resources/db/tenant/V5__add_refresh_token_sessions.sql`
- `src/main/resources/db/tenant/V6__add_customer_directory_index.sql`
- `src/main/resources/db/tenant/V7__add_dashboard_product_sales_index.sql`
- `src/main/resources/db/tenant/V8__add_notification_system.sql`
- `src/main/resources/db/tenant/V9__bind_outbox_to_tenant.sql`
- `src/main/resources/db/tenant/V10__protect_concurrent_inventory.sql`

Tests and existing documentation:

- [`Release1ATenantIntegrationTest.java`](../src/test/java/com/retail/tenancy/Release1ATenantIntegrationTest.java)
- [`FirstStorePreservationIntegrationTest.java`](../src/test/java/com/retail/tenancy/FirstStorePreservationIntegrationTest.java)
- [`tenant-migration-runbook.md`](./tenant-migration-runbook.md)

## Supported provisioning behavior

1. `platformFlyway` runs the platform migrations from `db/migration/platform`, using `platform.flyway_platform_history`.
2. `FirstTenantBootstrap` then migrates Store 1625 first using `db/tenant` and `s1625.flyway_tenant_history`.
3. Before any other tenant is migrated, `FirstTenantBootstrap` runs the guarded legacy `public` to `s1625` copy. It skips that copy only when `platform.bootstrap_history` contains `public-to-s1625`.
4. It then finds **every** registry row with `store_id <> 1625` and calls `TenantProvisioningService.migrate` for each one. It does not filter by tenant status and does not migrate only Store 9703.
5. `TenantProvisioningService` resolves the UUID through `platform.tenants`, constructs validated `TenantInfo`, and runs Flyway at `classpath:db/tenant` with the registry schema as both `schemas` and `defaultSchema`. It does not disable Flyway schema creation; Flyway creates the tenant schema as part of migration. The existing Testcontainers fixture inserts a new Store 9703 registry row and invokes this service; it verifies the separate tenant history and all 10 tenant migrations.
6. Tenant migrations create tables and indexes; they do not copy Store A business records into Store B. V9 binds the outbox to the tenant UUID obtained from the registry.
7. There is no tenant-registration HTTP endpoint or CLI in the inspected code. A registry row is therefore a prerequisite for the existing startup migration path, **not sufficient provisioning by itself**. A controlled application restart/deployment is needed after the registry row exists.

### Store 1625 no-change gate

The startup path always visits Store 1625 and calls the legacy-copy method. Before starting an application instance for this provisioning:

- Confirm the registry has the expected Store 1625 row (`1625`, `s1625`, active).
- Confirm `s1625.flyway_tenant_history` is already at V10 with successful migrations and checksums matching the deployed artifact, so this release has nothing pending to apply there.
- Confirm `platform.bootstrap_history` already contains `public-to-s1625`. If absent, startup may copy legacy `public` records into `s1625`; **stop** rather than provisioning Store 9703 under a no-Store-1625-change constraint.
- Confirm the effective deployed `app.bootstrap-owner.email` property is blank. If it is nonblank and Store 1625 has no OWNER membership, the later owner-bootstrap runner can create a Store 1625 owner. Do not change application configuration as part of this preparation.
- Check every other registered tenant too: startup may migrate each of them. Stop if any tenant is missing its expected schema/history or has drift/failures that would make startup apply or repair work outside the approved scope.

The bootstrap marker only prevents the legacy copy; it does not prevent `s1625` Flyway validation/migration. Do not remove or alter the marker to force a retry.

## Tenant registry requirements

The platform migration definitions enforce:

- Unique `store_id` and unique `schema_name`.
- `store_id > 0` and `schema_name = 's' || store_id`.
- Schema syntax `s` followed by digits.
- Status in `ACTIVE`, `SUSPENDED`, or `ARCHIVED`.
- Immutable tenant UUID, store ID, and schema name after creation.

For Store B, the expected registry identity is `store_id=9703`, `schema_name='s9703'`, `store_name='Store B'`, and status `ACTIVE`. Timezone and currency default to `UTC` and `USD`. Platform migration V7 gives `platform.tenants.id` a database-generated UUID default; the proposed insert relies on platform migration state being current and does not invent a tenant UUID.

## Read-only preflight SQL

Run only using the approved production read-only connection after explicit operational approval. These statements are queries only; do not paste credentials or tokens into this document or an external tool.

### Confirm database identity and version

```sql
SELECT current_database() AS database_name,
       current_user AS database_role,
       current_setting('server_version') AS postgres_version,
       current_schema() AS current_schema;
```

### Verify platform migrations

Current source contains platform migrations V1-V8. Verify they are successful, in order, and their checksums match the exact release artifact. If the history table is missing, any migration failed, or platform migration work is pending, stop and handle that as a separate approved deployment step.

```sql
SELECT installed_rank, version, description, success, checksum, installed_on
FROM platform.flyway_platform_history
ORDER BY installed_rank;
```

### Verify Store A, Store B conflicts, and all registered tenants

```sql
SELECT id, store_id, store_name, schema_name, status, timezone, currency
FROM platform.tenants
WHERE store_id IN (1625, 9703)
   OR schema_name IN ('s1625', 's9703')
ORDER BY store_id, schema_name;
```

```sql
SELECT t.id, t.store_id, t.store_name, t.schema_name, t.status,
       (n.oid IS NOT NULL) AS schema_exists,
       (to_regclass(format('%I.%I', t.schema_name, 'flyway_tenant_history')) IS NOT NULL)
           AS tenant_history_exists
FROM platform.tenants t
LEFT JOIN pg_namespace n ON n.nspname = t.schema_name
ORDER BY t.store_id;
```

There must be exactly one correct Store 1625 identity, and no unexpected registry row or pre-existing schema for Store 9703. If Store B or `s9703` already exists, do not overwrite, rename, delete, or adopt it without a separate investigation and approval.

### Verify the Store 1625 bootstrap copy is already complete

```sql
SELECT name, completed_at
FROM platform.bootstrap_history
WHERE name = 'public-to-s1625';
```

An empty result is a hard stop under the requirement not to modify Store 1625.

### Verify existing tenant histories

For Store 1625, and for each other tenant listed by the all-tenants query, substitute its registry schema only after confirming that the schema name is the expected `s<store_id>` value. Current tenant source contains V1-V10. Verify successful versions/checksums match the release artifact and that no migration is pending.

```sql
SELECT installed_rank, version, description, success, checksum, installed_on
FROM s1625.flyway_tenant_history
WHERE version IS NOT NULL
ORDER BY installed_rank;
```

Record these Store 1625 business-table counts before startup and compare them afterward. A difference is a stop-and-investigate condition; counts are a sanity check and do not replace the bootstrap-marker and migration-history gates above.

```sql
SELECT 'categories' AS table_name, count(*) AS row_count FROM s1625.categories
UNION ALL SELECT 'customers', count(*) FROM s1625.customers
UNION ALL SELECT 'products', count(*) FROM s1625.products
UNION ALL SELECT 'sales', count(*) FROM s1625.sales
UNION ALL SELECT 'sale_items', count(*) FROM s1625.sale_items
ORDER BY table_name;
```

### Check whether Store B schema artifacts already exist

First check for a schema without assuming it is safe to use:

```sql
SELECT nspname
FROM pg_namespace
WHERE nspname = 's9703';
```

If a schema exists, inventory its objects read-only and stop if it is not an already reviewed, intentionally provisioned tenant:

```sql
SELECT table_name
FROM information_schema.tables
WHERE table_schema = 's9703'
ORDER BY table_name;
```

After migration and before any Store B business activity, these tables should be empty. Repeat after owner onboarding to confirm no Store A data was copied.

```sql
SELECT 'categories' AS table_name, count(*) AS row_count FROM s9703.categories
UNION ALL SELECT 'customers', count(*) FROM s9703.customers
UNION ALL SELECT 'products', count(*) FROM s9703.products
UNION ALL SELECT 'sales', count(*) FROM s9703.sales
UNION ALL SELECT 'sale_items', count(*) FROM s9703.sale_items
ORDER BY table_name;
```

## Proposed registry SQL - NOT EXECUTED

This is the only proposed provisioning write currently justified by the implementation: the application has no tenant-registration endpoint, while startup migration enumerates `platform.tenants`. It registers identity only. It does **not** create an owner, membership, projection, or business data, and it does not by itself complete provisioning.

Run only after the preflight is clean, platform migration V8 is current, the Store 1625 no-change gate passes, all other registered tenants are reviewed, and the change is separately approved. The block is idempotent for an already-correct active Store B row; any conflicting identity/status or concurrent uniqueness conflict fails safely. It does not silently reactivate a suspended tenant.

```sql
BEGIN;

DO $$
DECLARE
    conflict_count integer;
    existing_tenant platform.tenants%ROWTYPE;
BEGIN
    SELECT count(*)
      INTO conflict_count
      FROM platform.tenants
     WHERE store_id = 9703 OR schema_name = 's9703';

    IF conflict_count = 0 THEN
        INSERT INTO platform.tenants (store_id, store_name, schema_name, status)
        VALUES (9703, 'Store B', 's9703', 'ACTIVE');
    ELSIF conflict_count = 1 THEN
        SELECT *
          INTO existing_tenant
          FROM platform.tenants
         WHERE store_id = 9703 OR schema_name = 's9703'
         FOR UPDATE;

        IF existing_tenant.store_id <> 9703
           OR existing_tenant.schema_name <> 's9703'
           OR existing_tenant.store_name <> 'Store B'
           OR existing_tenant.status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Conflicting Store 9703 registry state; investigate without modifying it';
        END IF;
        RAISE NOTICE 'Expected active Store 9703 registry row already exists; no change made';
    ELSE
        RAISE EXCEPTION 'Multiple registry rows conflict with Store 9703 identity; investigate without modifying them';
    END IF;
END
$$;

COMMIT;
```

If this transaction errors, stop and inspect the registry state; do not retry by changing the store ID, schema, or existing tenant row.

## Application-side migration and verification

After the approved registry insert:

1. Deploy/start the exact reviewed application artifact in a controlled maintenance window, initially with one migration instance and no Store B traffic. The startup path runs platform Flyway, revisits Store 1625, then migrates every non-1625 registry entry. Monitor startup logs and readiness; startup failure is a stop condition, not permission to run Flyway `clean`, manually edit history, or drop schemas.
2. Verify Store B now has schema `s9703`, `s9703.flyway_tenant_history`, and all tenant migrations V1-V10 successful. Verify required tenant tables exist: `app_users`, `categories`, `customers`, `products`, `sales`, `sale_items`, `auth_refresh_tokens`, `notifications`, `notification_preferences`, and `notification_outbox`.
3. Verify Store 1625 still has the same registry identity, bootstrap marker, and V10 migration state/checksums. Verify business-record counts and investigate any difference before traffic is enabled.
4. Do not direct Store B traffic to the application until owner onboarding is resolved and verified.

### Owner, membership, and projection gap

No supported Store B OWNER-creation flow was found:

- `AuthService.bootstrapInitialOwner` delegates to `PlatformStaffService.bootstrap`, which explicitly selects Store ID 1625 and inserts an OWNER projection into `s1625`.
- `/api/auth/receptionists` creates a `RECEPTIONIST`, not an OWNER.
- `PlatformAccessService.ensureFirstTenantAndMembership` also selects Store ID 1625. The user-creation helper does not create a Store B membership or tenant projection and is not exposed as an owner-onboarding endpoint.
- Password login reads `platform.users` and requires an active membership. Google login also requires an already existing platform identity; it does not enroll a new user.

Therefore do not call the first-store bootstrap for Store B, repurpose receptionist invitation, or manually insert a guessed owner record. A supported owner-onboarding service/endpoint (or an explicitly approved, separately reviewed administrative procedure) must atomically create/confirm the platform identity, active OWNER membership for Store B, and `s9703.app_users` projection. Password credentials must be hashed through the application's configured BCrypt `PasswordEncoder`; plaintext passwords must never be stored or sent in SQL. Tenant-local projections are not the authentication authority, but the application's tenant-side user data and notification references require a correct projection.

The gap is now implemented behind authorized platform administration endpoints:

- `POST /api/platform/tenants` accepts only a store name and positive numeric store ID. The application generates the tenant UUID and derives `s<storeId>`; arbitrary schema names are rejected.
- `POST /api/platform/tenants/{tenantId}/owner` accepts the explicit tenant UUID and owner identity. It creates or validates the platform identity, writes an active `OWNER` membership, hashes passwords with the configured `PasswordEncoder`, and creates or validates the tenant-local `app_users` projection.
- Both endpoints require `PLATFORM_ADMIN`. A tenant OWNER or RECEPTIONIST is not automatically promoted to a platform administrator. Platform-admin status is an explicit platform user attribute, never inferred from a tenant role.
- Platform provisioning state is `PENDING`, `MIGRATING`, `READY`, `FAILED`, or `SUSPENDED`. Migration success alone leaves the tenant awaiting owner onboarding; the owner operation is required before normal traffic.

These endpoints do not replace the approved production preflight. Their use in production still requires explicit operational approval, least-privilege database access, and the Store 1625 no-change checks in this runbook.

Once an approved flow exists, post-provisioning checks should confirm:

```sql
-- Replace the email only with the separately approved owner identity.
SELECT u.id, u.email, u.status,
       (u.password_hash IS NOT NULL) AS has_password_hash,
       (u.google_sub IS NOT NULL) AS has_google_identity,
       t.id AS tenant_id, t.store_id, t.schema_name,
       m.role, m.status AS membership_status
FROM platform.users u
JOIN platform.tenant_memberships m ON m.user_id = u.id
JOIN platform.tenants t ON t.id = m.tenant_id
WHERE lower(btrim(u.email)) = lower(btrim('<approved-owner-email>'))
  AND t.store_id = 9703;
```

```sql
SELECT id, email, role, active
FROM s9703.app_users
WHERE lower(btrim(email)) = lower(btrim('<approved-owner-email>'));
```

The platform identity and local projection IDs must match. The platform membership must be active with role `OWNER`; the tenant must be active. Do not query or print password hashes.

After that, authenticate only through the supported endpoint (`POST /api/auth/login` for password auth or `POST /api/auth/google` for verified Google auth). Confirm a valid access token is returned and, for refresh-capable sessions, a refresh token is issued. Verify JWT `sub`, `tenant_id`, `store_id=9703`, `role=OWNER`, token version, and membership version using approved local tooling; never send a production token to an online decoder. Use that token to request Store B's protected APIs and confirm the new tenant starts with no copied Store A products/customers/sales. A valid Store B token must not be accepted as Store A authorization.

## Verification queries after migration

```sql
SELECT store_id, store_name, schema_name, status
FROM platform.tenants
WHERE store_id IN (1625, 9703)
ORDER BY store_id;
```

```sql
SELECT version, description, success, checksum
FROM s9703.flyway_tenant_history
WHERE version IS NOT NULL
ORDER BY installed_rank;
```

```sql
SELECT table_name
FROM information_schema.tables
WHERE table_schema = 's9703'
  AND table_name IN (
      'app_users', 'categories', 'customers', 'products', 'sales', 'sale_items',
      'auth_refresh_tokens', 'notifications', 'notification_preferences',
      'notification_outbox', 'flyway_tenant_history'
  )
ORDER BY table_name;
```

After the owner flow is approved, verify platform membership and projection using the previous queries. Business tables should contain no Store A copies; after owner onboarding, `app_users` should contain only the intended tenant-local projection(s).

## Rollback and recovery

- **Before registry insertion:** no database rollback is needed.
- **After registry insertion but before app startup:** keep the conflicting/partial state intact and stop. Do not drop or reuse `s9703`; if containment is needed, use the suspension procedure below after confirming the registry UUID.
- **After migration but before traffic:** preserve the registry, schema, and Flyway history. The startup runner will still attempt Flyway for suspended tenants, but authentication is denied for a suspended tenant. Fix the migration/startup cause and recover forward with the same reviewed application artifact.
- **After traffic or business writes:** stop Store B traffic, preserve and reconcile/export Store B writes, and follow the verified database backup recovery plan. Do not restore a pre-provisioning backup blindly; that can lose Store A and Store B writes. Never automatically drop `s9703` or erase Flyway history.
- **Migration failure:** capture the application/Flyway error and schema history. Do not run `flyway clean`, manually mark migrations successful, or use `repair` without a separately approved diagnosis and recovery plan.

### Emergency suspension SQL - NOT EXECUTED

This denies Store B authentication because the JWT filter checks the registry tenant status. It preserves the tenant schema/data. Use the exact UUID obtained from the approved preflight/registration output; require exactly one affected row and verify afterward.

```sql
UPDATE platform.tenants
SET status = 'SUSPENDED'
WHERE id = '<verified-store-9703-tenant-uuid>'::uuid
  AND store_id = 9703
  AND schema_name = 's9703'
  AND status = 'ACTIVE';
```

Do not delete the tenant row as a rollback: platform membership and refresh-token foreign keys can cascade on tenant deletion. Reactivation is a separate approved change and must wait until migration, owner identity, projection, and API verification all pass.

## Risks and unresolved decisions

1. **Owner provisioning is unsupported for Store 9703.** A designated owner identity, authentication method, and an approved onboarding mechanism must be selected before production traffic.
2. **Startup has broader effects than Store B.** It always runs Store 1625 migration/bootstrap logic and migrates every non-1625 tenant. The bootstrap marker and all existing tenant migration states are mandatory no-change gates.
3. **Registry insertion is not complete provisioning.** A registered tenant with no completed schema migrations has no usable tenant tables; a migrated tenant with no OWNER membership still cannot authenticate.
4. **No production facts were verified.** Store 9703 existence/conflicts, platform/tenant migration states, bootstrap marker, backup restoreability, and current owner identity remain to be checked by an authorized operator using the read-only preflight.
5. **Application-side provisioning is startup-triggered.** There is no selective tenant-provisioning API or command in the inspected code; startup processes all registered non-1625 tenants.
