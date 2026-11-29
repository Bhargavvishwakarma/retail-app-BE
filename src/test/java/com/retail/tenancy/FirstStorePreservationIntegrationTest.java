package com.retail.tenancy;

import com.retail.config.DataSourceConfiguration;
import com.retail.platform.FirstTenantBootstrap;
import com.zaxxer.hikari.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker=true)
class FirstStorePreservationIntegrationTest {
    @Container static PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>("postgres:16-alpine");
    HikariDataSource pool(String schema){HikariConfig c=new HikariConfig();c.setJdbcUrl(postgres.getJdbcUrl());c.setUsername(postgres.getUsername());c.setPassword(postgres.getPassword());c.setSchema(schema);return new HikariDataSource(c);}
    @Test void preservesEveryLegacyTableIdRelationshipAndDoesNotResurrectRevocation() {
        try(var master=pool("platform");var tenantPool=pool("pg_catalog")) {
            Flyway.configure().dataSource(master).locations("classpath:db/tenant").schemas("public").defaultSchema("public").target("8").load().migrate();
            var jdbc=new JdbcTemplate(master);
            UUID u=UUID.randomUUID(),c=UUID.randomUUID(),p=UUID.randomUUID(),s=UUID.randomUUID(),item=UUID.randomUUID(),event=UUID.randomUUID();
            jdbc.update("INSERT INTO public.app_users(id,name,email,role,created_at) VALUES (?,'Owner','OWNER@Test.com','OWNER',CURRENT_TIMESTAMP)",u);
            jdbc.update("INSERT INTO public.categories(id,name) VALUES (?,'Category')",c);
            jdbc.update("INSERT INTO public.products(id,name,category_id,price,stock_quantity) VALUES (?,'Product',?,25,9)",p,c);
            jdbc.update("INSERT INTO public.customers(id,name) VALUES (?,'Customer')",c);
            jdbc.update("INSERT INTO public.sales(id,sale_number,customer_id,total_amount) VALUES (?,'S1',?,25)",s,c);
            jdbc.update("INSERT INTO public.sale_items(id,sale_id,product_id,quantity,unit_price,subtotal) VALUES (?,?,?,1,25,25)",item,s,p);
            jdbc.update("INSERT INTO public.notification_preferences(user_id,notification_type) VALUES (?,'LOW_STOCK')",u);
            jdbc.update("INSERT INTO public.notifications(event_id,recipient_user_id,type,category,title,message,severity) VALUES (?,?,'LOW_STOCK','INVENTORY','Title','Message','WARNING')",event,u);
            jdbc.update("INSERT INTO public.notification_outbox(id,event_type,aggregate_type,aggregate_id,payload) VALUES (?,'TEST','PRODUCT',?,'{}')",event,p);
            jdbc.update("INSERT INTO public.auth_refresh_tokens(id,session_id,user_id,token_hash,token_version,expires_at,created_at) VALUES (?,?,?, ?,0,CURRENT_TIMESTAMP+interval '1 day',CURRENT_TIMESTAMP)",UUID.randomUUID(),UUID.randomUUID(),u,"a".repeat(64));
            Flyway.configure().dataSource(master).locations("classpath:db/migration/platform").schemas("platform").defaultSchema("platform").table("flyway_platform_history").load().migrate();
            var bootstrap=new FirstTenantBootstrap(master,new DataSourceConfiguration.TenantSchemaDataSource(tenantPool));
            bootstrap.run(null);
            for(String table:List.of("app_users","categories","customers","products","sales","sale_items","auth_refresh_tokens","notification_preferences","notifications","notification_outbox")) {
                assertEquals(jdbc.queryForList("SELECT id FROM public."+table),jdbc.queryForList("SELECT id FROM s1625."+table),table);
            }
            assertEquals(p,jdbc.queryForObject("SELECT product_id FROM s1625.sale_items WHERE id=?",UUID.class,item));
            assertEquals(c,jdbc.queryForObject("SELECT customer_id FROM s1625.sales WHERE id=?",UUID.class,s));
            assertEquals("owner@test.com",jdbc.queryForObject("SELECT email FROM platform.users WHERE id=?",String.class,u));
            jdbc.update("UPDATE platform.users SET token_version=9 WHERE id=?",u);
            jdbc.update("UPDATE platform.tenant_memberships SET status='REVOKED',membership_version=3 WHERE user_id=?",u);
            bootstrap.run(null);
            assertEquals(9,jdbc.queryForObject("SELECT token_version FROM platform.users WHERE id=?",Integer.class,u));
            assertEquals("REVOKED",jdbc.queryForObject("SELECT status FROM platform.tenant_memberships WHERE user_id=?",String.class,u));
            assertNull(TenantContext.get());
        }
    }
}
