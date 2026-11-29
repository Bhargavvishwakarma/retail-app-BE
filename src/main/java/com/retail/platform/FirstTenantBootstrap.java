package com.retail.platform;

import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;
import com.retail.tenancy.TenantMigrationReadiness;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.List;

@Component
@DependsOn("platformFlyway")
@org.springframework.core.annotation.Order(0)
public class FirstTenantBootstrap implements ApplicationRunner {
    private final JdbcTemplate platformJdbc;
    private final DataSource tenantDataSource;
    private final TenantMigrationReadiness migrationReadiness;

    public FirstTenantBootstrap(@Qualifier("platformDataSource") DataSource platformDataSource,
                                @Qualifier("tenantDataSource") DataSource tenantDataSource) {
        this(platformDataSource, tenantDataSource, new TenantMigrationReadiness());
    }

    @Autowired
    public FirstTenantBootstrap(@Qualifier("platformDataSource") DataSource platformDataSource,
                                @Qualifier("tenantDataSource") DataSource tenantDataSource,
                                TenantMigrationReadiness migrationReadiness) {
        this.platformJdbc = new JdbcTemplate(platformDataSource);
        this.tenantDataSource = tenantDataSource;
        this.migrationReadiness = migrationReadiness;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<UUID> tenantIds = platformJdbc.query(
                "SELECT id FROM platform.tenants WHERE store_id=?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                1625L);
        UUID tenantId = tenantIds.isEmpty() ? null : tenantIds.get(0);
        if (tenantId == null) {
            tenantId = UUID.randomUUID();
            platformJdbc.update(
                    "INSERT INTO platform.tenants " +
                            "(id,store_id,store_name,schema_name,status,timezone,currency,provisioning_state,created_at,updated_at) " +
                            "VALUES (?,?,?,?, 'ACTIVE','UTC','USD','READY',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (store_id) DO NOTHING",
                    tenantId, 1625L, "Main Store", "s1625");
        }

        tenantId = platformJdbc.queryForObject("SELECT id FROM platform.tenants WHERE store_id=1625", UUID.class);
        TenantContext.set(new TenantInfo(tenantId, 1625L, "s1625", UUID.fromString("00000000-0000-0000-0000-000000000000"),
                "OWNER", 0, 0));
        try {
            Flyway.configure()
                    .dataSource(tenantDataSource)
                    .locations("classpath:db/tenant")
                    .schemas("s1625")
                    .defaultSchema("s1625")
                    .table("flyway_tenant_history")
                    .baselineOnMigrate(false)
                    .load()
                    .migrate();
            copyPublicData();
            platformJdbc.update("UPDATE platform.tenants SET provisioning_state='READY',updated_at=CURRENT_TIMESTAMP WHERE store_id=1625");
            var provisioning = new TenantProvisioningService(new PlatformAccessService(platformJdbc.getDataSource()), tenantDataSource);
            for (UUID id : platformJdbc.query(
                    "SELECT id FROM platform.tenants "+
                    "WHERE store_id<>1625 AND provisioning_state IN ('PENDING','MIGRATING')",
                    (r,n)->r.getObject(1,UUID.class))) provisioning.migrate(id);
            migrationReadiness.markReady();
        } finally {
            TenantContext.clear();
        }
    }

    private void copyPublicData() {
        new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(platformJdbc.getDataSource())).executeWithoutResult(status -> {
        platformJdbc.execute("SELECT pg_advisory_xact_lock(624118730216)");
        if (Boolean.TRUE.equals(platformJdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM platform.bootstrap_history WHERE name='public-to-s1625')", Boolean.class))) return;
        for (String table : List.of("app_users","categories","customers","products","sales","sale_items","auth_refresh_tokens","notification_preferences","notifications","notification_outbox")) {
            if (tableExists("public." + table)) platformJdbc.execute("LOCK TABLE public." + table + " IN SHARE MODE");
        }
        copyPlatformUsersAndMemberships();
        copyTenantTable("app_users");
        copyTenantTable("categories");
        copyTenantTable("customers");
        copyTenantTable("products");
        copyTenantTable("sales");
        copyTenantTable("sale_items");
        copyTenantTable("auth_refresh_tokens");
        copyTenantTable("notification_preferences");
        copyTenantTable("notifications");
        copyTenantTable("notification_outbox");
        platformJdbc.update("INSERT INTO platform.bootstrap_history(name) VALUES ('public-to-s1625')");
        });
    }

    private void copyPlatformUsersAndMemberships() {
        if (!tableExists("public.app_users")) return;

        platformJdbc.update(
                "INSERT INTO platform.users " +
                        "(id,email,password_hash,name,status,google_sub,token_version,workspace_theme,created_at,updated_at) " +
                        "SELECT id,lower(btrim(email)),password_hash,name,CASE WHEN active THEN 'ACTIVE' ELSE 'INACTIVE' END," +
                        "google_sub,token_version,coalesce(workspace_theme,'forest'),created_at,CURRENT_TIMESTAMP " +
                        "FROM public.app_users " +
                        "ON CONFLICT (id) DO NOTHING");

        UUID tenantId = platformJdbc.queryForObject(
                "SELECT id FROM platform.tenants WHERE store_id=?", UUID.class, 1625L);
        platformJdbc.update(
                "INSERT INTO platform.tenant_memberships " +
                        "(id,user_id,tenant_id,role,status,membership_version,created_at,updated_at) " +
                        "SELECT gen_random_uuid(),id,?,role,'ACTIVE',0,created_at,CURRENT_TIMESTAMP " +
                        "FROM public.app_users " +
                        "ON CONFLICT (user_id,tenant_id) DO NOTHING",
                tenantId);
    }

    private void copyTenantTable(String tableName) {
        if (!tableExists("public." + tableName)) return;
        if (!tableExists("s1625." + tableName)) return;

        if ("app_users".equals(tableName)) {
            JdbcTemplate tenantJdbc = platformJdbc;
            tenantJdbc.update(
                    "INSERT INTO s1625.app_users " +
                            "(id,name,email,password_hash,google_sub,active,token_version,role,workspace_theme,created_at) " +
                            "SELECT id,name,lower(btrim(email)),password_hash,google_sub,active,token_version,role, " +
                            "coalesce(workspace_theme,'forest'),created_at " +
                            "FROM public.app_users " +
                            "ON CONFLICT (id) DO NOTHING");
            return;
        }

        String columns = switch (tableName) {
            case "categories" -> "id,name,description";
            case "customers" -> "id,name,phone,email,address,created_at";
            case "products" -> "id,name,sku,description,size,color,category_id,price,cost,stock_quantity,active,created_at";
            case "sales" -> "id,sale_number,customer_id,sale_date,payment_method,total_amount";
            case "sale_items" -> "id,sale_id,product_id,quantity,unit_price,subtotal";
            case "auth_refresh_tokens" -> "id,session_id,user_id,token_hash,token_version,expires_at,created_at,revoked_at";
            case "notification_preferences" -> "id,user_id,notification_type,enabled,created_at,updated_at";
            case "notifications" -> "id,event_id,recipient_user_id,type,category,title,message,severity,entity_type,entity_id,metadata,deduplication_key,is_read,read_at,deleted_at,created_at";
            case "notification_outbox" -> "id,event_type,aggregate_type,aggregate_id,payload,status,attempts,next_attempt_at,created_at,processing_started_at,processed_at,last_error";
            default -> throw new IllegalArgumentException("Unsupported tenant table: " + tableName);
        };
        JdbcTemplate tenantJdbc = platformJdbc;
        tenantJdbc.update(
                "INSERT INTO s1625." + tableName + " (" + columns + ") " +
                        "SELECT " + columns + " FROM public." + tableName +
                        " ON CONFLICT (id) DO NOTHING");
    }

    private JdbcTemplate tenantJdbc() {
        return new JdbcTemplate(tenantDataSource);
    }

    private boolean tableExists(String qualifiedName) {
        String[] parts = qualifiedName.split("\\.", 2);
        Boolean exists = platformJdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_tables WHERE schemaname=? AND tablename=?)",
                Boolean.class, parts[0], parts[1]);
        return Boolean.TRUE.equals(exists);
    }
}


