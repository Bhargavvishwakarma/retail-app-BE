# Tenant migration and rollback runbook

## Deployment

1. Back up PostgreSQL and rehearse restoration on an isolated database. Use Java 21.
2. Stop legacy writers before cutover. Bootstrap takes SHARE locks on source tables while copying; keeping a legacy writer running after the copy would diverge the two stores.
3. Supply DB_URL, DB_USER, DB_PASSWORD, JWT_SECRET and GOOGLE_CLIENT_ID through the deployment secret store. Configure AI_PROCESSOR_SHARED_SECRET consistently in both services. No credentials are stored in this runbook.
4. Start a single migration instance first. Platform migrations V1-V8 use platform.flyway_platform_history. Tenant migrations V1-V10 use each schema's flyway_tenant_history.
5. Tenant Flyway uses the reviewed scripts under db/tenant to avoid recursively discovering platform versions. Never point tenant Flyway at the parent db/migration location, and never enable automatic baselining of an unknown populated schema.
6. The first-store bootstrap provisions s1625 and atomically copies all ten legacy tables without deleting public data. A platform.bootstrap_history marker prevents subsequent starts from copying stale data or reactivating memberships. Unique-identity conflicts abort the transaction; resolve them explicitly, never merge accounts silently.
7. All registered schemas are migrated through their server-side registry mappings. TenantProvisioningService accepts a tenant UUID, never a client-supplied schema. FirstTenantBootstrap migrates s1625 first, runs the guarded public-to-s1625 copy, then attempts migration for every registered tenant whose store ID is not 1625. Verify the copy marker and every tenant's migration state before using startup as the provisioning trigger; provision before directing traffic to a newly registered tenant.
   Startup migration is restricted to tenants in `PENDING` or `MIGRATING` provisioning state and still does not mark a tenant READY until an active OWNER membership is onboarded. Arbitrary registry rows in `READY`, `FAILED`, or `SUSPENDED` state are not migrated by the startup loop.
8. Verify product/customer/sale counts, every preserved ID and FK relationship, notifications/outbox state, owner access and both tenant APIs before restoring traffic. Existing single-store JWTs are invalid; users sign in again. Legacy refresh rows are preserved as data, but the new platform refresh endpoint does not accept legacy sessions.
9. The owner bootstrap property is `app.bootstrap-owner.email` and defaults to empty. It is for the Store 1625 first-owner bootstrap only, not for creating owners in other tenants. Set it deliberately only for an empty installation. Never leave a personal default bootstrap identity configured.

## Runtime boundaries

- Platform and tenant Hikari pools are separate. Platform defaults to platform; tenant pool defaults to pg_catalog.
- Tenant JDBC acquisition requires validated context. JDBC setSchema is tracked by Hikari, which rolls back and restores its neutral schema before reuse.
- Hibernate validates the session tenant identifier; switching tenants in an active transaction is rejected. Open Session in View is disabled.
- Cache keys and bulk eviction include tenant identity. SSE connections revalidate master status, membership and versions at delivery and heartbeat. Issuing a session for another store closes the user's earlier streams across browser tabs.
- Outbox rows carry an immutable tenant UUID and consumers establish/clear context for each registry tenant.
- AI actor assertions include tenant, store and security versions. Chat ownership is derived on the server: legacy first-store user IDs are preserved, while other stores use deterministic tenant/user UUIDs. The processor must continue enforcing conversation ownership for the supplied user ID and forwarding actor tokens to the backend.
- Multiple-store login returns a short-lived selectionToken accepted only by select-store. Clients should submit it with tenantId; password-based selection remains supported. Google-only users use selectionToken.
- Use least-privilege application roles and restrict database/network access. Migration privileges are required during provisioning; provision deliberately and avoid exposing database access outside the backend.

## Verification

Run mvn clean package and mvn test with Java 21 and Docker running. Testcontainers starts disposable PostgreSQL 16 instances; tests never use DB_URL from production. The acceptance fixtures contain s1625: 100 products / 20 customers / 50 sales and s9703: 30 / 10 / 15.

## Rollback

Stop traffic. If writes have occurred after cutover, reconcile/export them before restoring a pre-cutover backup; a blind restore loses new retail transactions. Restore the verified backup and prior application together, then validate legacy IDs, relationships and authentication before reopening traffic. Never delete tenant schemas as an automatic rollback step.
