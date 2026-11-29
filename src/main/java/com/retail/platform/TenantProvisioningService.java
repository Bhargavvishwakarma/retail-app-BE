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
        this.platformJdbc=new JdbcTemplate(platformDataSource);
        this.platformTx=new TransactionTemplate(new DataSourceTransactionManager(platformDataSource));
    }

    public TenantProvisioningService(PlatformAccessService platform,
                                     @Qualifier("tenantDataSource") DataSource source) {
        this.platform=platform;
        this.source=source;
        this.platformJdbc=null;
        this.platformTx=null;
    }

    public ProvisioningResult provision(String storeName, long storeId, String timezone, String currency,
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
        UUID tenantId=UUID.randomUUID();
        UUID operationId=UUID.randomUUID();

        try {
            platformTx.executeWithoutResult(status -> {
                platformJdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))", Object.class, "tenant:"+storeId);
                Integer conflicts=platformJdbc.queryForObject(
                        "SELECT count(*) FROM platform.tenants WHERE store_id=? OR schema_name=?",
                        Integer.class,storeId,schemaName);
                if (conflicts!=null && conflicts>0)
                    throw new DuplicateKeyException("A tenant with this store identity already exists");
                platformJdbc.update(
                        "INSERT INTO platform.tenants(id,store_id,store_name,schema_name,status,timezone,currency,provisioning_state) "+
                        "VALUES (?,?,?,?, 'ACTIVE',?,?, 'PENDING')",
                        tenantId,storeId,normalizedName,schemaName,normalizedTimezone,normalizedCurrency);
                platformJdbc.update(
                        "INSERT INTO platform.provisioning_operations(id,tenant_id,operation,state,actor_user_id) "+
                        "VALUES (?,?,?,?,?)",
                        operationId,tenantId,"PROVISION","PENDING",actorUserId);
            });
        } catch (DuplicateKeyException duplicate) {
            throw duplicate;
        }

        platformJdbc.update(
                "UPDATE platform.tenants SET provisioning_state='MIGRATING',updated_at=CURRENT_TIMESTAMP WHERE id=?",
                tenantId);
        platformJdbc.update(
                "UPDATE platform.provisioning_operations SET state='MIGRATING' WHERE id=?",operationId);
        try {
            migrate(tenantId);
            verifyMigration(tenantId);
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
            return new ProvisioningResult(tenantId,storeId,schemaName,"PENDING");
        } catch (RuntimeException failure) {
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
            throw new IllegalStateException("Tenant provisioning migration failed",failure);
        }
    }
    /** Only a registry ID is accepted. Existing versioned scripts are validated on every run. */
    public void migrate(UUID tenantId) {
        var tenant=platform.findTenantById(tenantId);
        if(tenant==null) throw new IllegalArgumentException("Unknown tenant");
        var previous=TenantContext.get();
        try {
            TenantContext.set(new TenantInfo(tenant.id(),tenant.storeId(),tenant.schemaName(),new UUID(0,0),"OWNER",0,0));
            Flyway.configure().dataSource(source).locations("classpath:db/tenant")
                    .schemas(tenant.schemaName()).defaultSchema(tenant.schemaName())
                    .table("flyway_tenant_history").load().migrate();
            verifyMigration(tenantId);
            platformJdbcUpdateStateAfterMigration(tenantId);
        } finally { TenantContext.set(previous); }
    }

    private void platformJdbcUpdateStateAfterMigration(UUID tenantId) {
        if (platformJdbc==null) {
            platform.recordAudit(new UUID(0,0), "TENANT_MIGRATION_COMPLETED", tenantId.toString(), "{}");
            return;
        }
        Integer ownerCount=platformJdbc.queryForObject(
                "SELECT count(*) FROM platform.tenant_memberships "+
                "WHERE tenant_id=? AND role='OWNER' AND status='ACTIVE'",
                Integer.class,tenantId);
        String state=ownerCount!=null && ownerCount>0?"READY":"PENDING";
        platformJdbc.update(
                "UPDATE platform.tenants SET provisioning_state=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                state,tenantId);
    }

    private void verifyMigration(UUID tenantId) {
        var tenant=platform.findTenantById(tenantId);
        if (tenant==null) throw new IllegalArgumentException("Unknown tenant");
        var previous=TenantContext.get();
        try {
            TenantContext.set(new TenantInfo(tenant.id(),tenant.storeId(),tenant.schemaName(),
                    new UUID(0,0),"OWNER",0,0));
            JdbcTemplate tenantJdbc=new JdbcTemplate(source);
            Boolean historyExists=tenantJdbc.queryForObject(
                    "SELECT to_regclass(? ) IS NOT NULL",
                    Boolean.class,tenant.schemaName()+".flyway_tenant_history");
            if (!Boolean.TRUE.equals(historyExists))
                throw new IllegalStateException("Tenant migration history is missing");
            Integer failed=tenantJdbc.queryForObject(
                    "SELECT count(*) FROM flyway_tenant_history WHERE success=false",
                    Integer.class);
            Integer successful=tenantJdbc.queryForObject(
                    "SELECT count(*) FROM flyway_tenant_history WHERE success=true",
                    Integer.class);
            Integer latest=tenantJdbc.queryForObject(
                    "SELECT coalesce(max(CAST(version AS INTEGER)),0) FROM flyway_tenant_history WHERE success=true",
                    Integer.class);
            if ((failed!=null && failed>0) || (successful!=null && successful<10) || (latest!=null && latest<10))
                throw new IllegalStateException("Tenant migration is incomplete or failed");
        } finally { TenantContext.set(previous); }
    }
}
