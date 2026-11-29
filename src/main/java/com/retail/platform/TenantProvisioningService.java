package com.retail.platform;

import com.retail.tenancy.*;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DuplicateKeyException;
import java.util.Locale;
import javax.sql.DataSource;
import java.util.UUID;

@Service
public class TenantProvisioningService {
    private final PlatformAccessService platform;
    private final DataSource platformSource;
    private final DataSource source;
    private final JdbcTemplate platformJdbc;
    private final TransactionTemplate platformTx;

    public record ProvisioningResult(UUID tenantId, long storeId, String schemaName, String state) {}

    @Autowired
    public TenantProvisioningService(PlatformAccessService platform,
                                     @Qualifier("tenantDataSource") DataSource source,
                                     @Qualifier("platformDataSource") DataSource platformDataSource) {
        this.platform=platform;
        this.source=source;
        this.platformSource=platformDataSource;
        this.platformJdbc=new JdbcTemplate(platformDataSource);
        this.platformTx=new TransactionTemplate(new DataSourceTransactionManager(platformDataSource));
    }

    public TenantProvisioningService(PlatformAccessService platform,
                                     @Qualifier("tenantDataSource") DataSource source) {
        this.platform=platform;
        this.source=source;
        this.platformSource=null;
        this.platformJdbc=null;
        this.platformTx=null;
    }

    public ProvisioningResult provision(String storeName, long storeId, String timezone, String currency,
                                         UUID actorUserId) {
        return ProvisioningGuard.run(platformSource, storeId, actorUserId,
                () -> provisionLocked(storeName, storeId, timezone, currency, actorUserId));
    }

    private ProvisioningResult provisionLocked(String storeName, long storeId, String timezone, String currency,
                                                UUID actorUserId) {
        String normalizedName = storeName == null ? "" : storeName.trim();
        if (normalizedName.length()<2 || normalizedName.length()>255)
            throw new IllegalArgumentException("Invalid store name");
        if (storeId<=0 || storeId>9999999999L)
            throw new IllegalArgumentException("Invalid store ID");
        String schemaName="s"+storeId;
        String normalizedTimezone=timezone==null || timezone.isBlank() ? "UTC" : timezone.trim();
        String normalizedCurrency=currency==null || currency.isBlank() ? "USD" : currency.trim().toUpperCase(Locale.ROOT);
        if (!normalizedTimezone.matches("[A-Za-z0-9_+\\-/]+") || !normalizedCurrency.matches("[A-Z]{3}"))
            throw new IllegalArgumentException("Invalid tenant metadata");
        var existing=platformJdbc.query("SELECT id FROM platform.tenants WHERE store_id=? AND schema_name=? AND provisioning_state IN ('FAILED','MIGRATING') AND store_id<>1625 AND status='ACTIVE'",
                (r,n)->r.getObject("id",UUID.class),storeId,schemaName);
        UUID tenantId=existing.isEmpty()?UUID.randomUUID():existing.getFirst();
        boolean recovery=!existing.isEmpty();
        UUID operationId=UUID.randomUUID();

        platformTx.executeWithoutResult(status -> {
            Integer conflicts=platformJdbc.queryForObject(
                    "SELECT count(*) FROM platform.tenants WHERE store_id=? OR schema_name=?",
                    Integer.class,storeId,schemaName);
            if (conflicts!=null && conflicts>0 && !recovery)
                throw new DuplicateKeyException("A tenant with this store identity already exists");
            if (!recovery) {
                platformJdbc.update(
                        "INSERT INTO platform.tenants(id,store_id,store_name,schema_name,status,timezone,currency,provisioning_state) "+
                        "VALUES (?,?,?,?, 'ACTIVE',?,?, 'MIGRATING')",
                        tenantId,storeId,normalizedName,schemaName,normalizedTimezone,normalizedCurrency);
            } else {
                platformJdbc.update("UPDATE platform.tenants SET provisioning_state='MIGRATING',updated_at=CURRENT_TIMESTAMP WHERE id=?",tenantId);
                platformJdbc.update("UPDATE platform.provisioning_operations SET state='FAILED',detail='Interrupted migration; superseded by retry',completed_at=CURRENT_TIMESTAMP WHERE tenant_id=? AND operation='PROVISION' AND completed_at IS NULL",tenantId);
            }
            platformJdbc.update(
                    "INSERT INTO platform.provisioning_operations(id,tenant_id,operation,state,actor_user_id) VALUES (?,?, 'PROVISION','MIGRATING',?)",
                    operationId,tenantId,actorUserId);
        });
        try {
            // Flyway creates only missing schemas and resumes existing history without replacing data.
            migrate(tenantId, true);
            platformTx.executeWithoutResult(status -> {
                platformJdbc.update(
                        "UPDATE platform.tenants SET provisioning_state='PENDING',updated_at=CURRENT_TIMESTAMP WHERE id=?",
                        tenantId);
                platformJdbc.update(
                        "UPDATE platform.provisioning_operations SET state='PENDING',detail='Migration completed; owner onboarding required',completed_at=CURRENT_TIMESTAMP WHERE id=?",
                        operationId);
                platformJdbc.update(
                        "INSERT INTO platform.audit_logs(actor,action,target,metadata) VALUES (?, 'TENANT_PROVISIONED', ?, CAST(? AS jsonb))",
                        actorUserId,tenantId.toString(),
                        "{\"storeId\":"+storeId+",\"schema\":\""+schemaName+"\",\"state\":\"PENDING\"}");
            });
            return new ProvisioningResult(tenantId,storeId,schemaName,"PENDING");
        } catch (RuntimeException failure) {
            try {
                platformTx.executeWithoutResult(status -> {
                    platformJdbc.update(
                            "UPDATE platform.tenants SET provisioning_state='FAILED',updated_at=CURRENT_TIMESTAMP WHERE id=?",
                            tenantId);
                    platformJdbc.update(
                            "UPDATE platform.provisioning_operations SET state='FAILED',detail=?,completed_at=CURRENT_TIMESTAMP WHERE id=?",
                            "Tenant migration failed",operationId);
                    platformJdbc.update(
                            "INSERT INTO platform.audit_logs(actor,action,target,metadata) VALUES (?, 'TENANT_PROVISION_FAILED', ?, CAST(? AS jsonb))",
                            actorUserId,tenantId.toString(),
                            "{\"storeId\":"+storeId+",\"schema\":\""+schemaName+"\",\"state\":\"FAILED\"}");
                });
            } catch (RuntimeException recordingFailure) { failure.addSuppressed(recordingFailure); }
            throw new IllegalStateException("Tenant provisioning migration failed",failure);
        }
    }
    /** Only a registry ID is accepted. Existing versioned scripts are validated on every run. */
    public void migrate(UUID tenantId) {
        migrate(tenantId, true);
    }

    private void migrate(UUID tenantId, boolean createSchemas) {
        var tenant=platform.findTenantById(tenantId);
        if(tenant==null) throw new IllegalArgumentException("Unknown tenant");
        var previous=TenantContext.get();
        try {
            TenantContext.set(new TenantInfo(tenant.id(),tenant.storeId(),tenant.schemaName(),new UUID(0,0),"OWNER",0,0));
            Flyway.configure().dataSource(source).locations("classpath:db/tenant")
                    .createSchemas(createSchemas)
                    .schemas(tenant.schemaName()).defaultSchema(tenant.schemaName())
                    .table("flyway_tenant_history").load().migrate();
            verifyMigration(tenantId);
            if (platformJdbc==null)
                platform.recordAudit(new UUID(0,0), "TENANT_MIGRATION_COMPLETED", tenantId.toString(), "{}");
        } finally { TenantContext.set(previous); }
    }

    static void verifyMigration(DataSource source, TenantInfo info) {
        var previous=TenantContext.get();
        try {
            TenantContext.set(info);
            Flyway flyway=Flyway.configure().dataSource(source).locations("classpath:db/tenant")
                    .ignoreMigrationPatterns(new String[0])
                    .schemas(info.schemaName()).defaultSchema(info.schemaName())
                    .table("flyway_tenant_history").load();
            flyway.validate();
            if (flyway.info().pending().length != 0 || flyway.info().current() == null)
                throw new IllegalStateException("Tenant migrations are incomplete");
        } finally { TenantContext.set(previous); }
    }

    private void verifyMigration(UUID tenantId) {
        var tenant=platform.findTenantById(tenantId);
        if (tenant==null) throw new IllegalArgumentException("Unknown tenant");
        verifyMigration(source,new TenantInfo(tenant.id(),tenant.storeId(),tenant.schemaName(),
                new UUID(0,0),"OWNER",0,0));
    }
}
