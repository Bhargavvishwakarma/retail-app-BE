package com.retail.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class FlywayMigrationSafetyTest {
    @Test void tenantMigrationCopiesPreserveHistoricalBytes() throws IOException {
        for(String name: java.util.List.of("V1__initial_schema.sql","V2__add_workspace_theme_to_app_users.sql","V3__add_dashboard_summary_indexes.sql","V4__add_google_identity_and_account_access.sql","V5__add_refresh_token_sessions.sql","V6__add_customer_directory_index.sql","V7__add_dashboard_product_sales_index.sql","V8__add_notification_system.sql")) {
            try(var original=getClass().getResourceAsStream("/db/migration/"+name);var copy=getClass().getResourceAsStream("/db/tenant/"+name)) {
                assertNotNull(original);assertNotNull(copy);assertArrayEquals(original.readAllBytes(),copy.readAllBytes(),name);
            }
        }
    }
    @Test
    void platformAndTenantMigrationLayoutsAreSeparated() throws IOException {
        assertNotNull(getClass().getResourceAsStream("/db/migration/platform/V1__create_platform_schema.sql"));
        assertNotNull(getClass().getResourceAsStream("/db/migration/platform/V2__create_master_users.sql"));
        assertNotNull(getClass().getResourceAsStream("/db/migration/platform/V3__create_tenants.sql"));
        assertNotNull(getClass().getResourceAsStream("/db/migration/platform/V4__create_tenant_memberships.sql"));
        assertNotNull(getClass().getResourceAsStream("/db/migration/platform/V5__create_refresh_tokens.sql"));
        assertNotNull(getClass().getResourceAsStream("/db/migration/platform/V6__create_audit_logs.sql"));
        assertNotNull(getClass().getResourceAsStream("/db/migration/V1__initial_schema.sql"));
    }

    @Test
    void googleIdentityMigrationPreservesRowsAndAddsAccessColumnsWithSafeDefaults() throws IOException {
        String path = "/db/migration/V4__add_google_identity_and_account_access.sql";
        try (InputStream input = getClass().getResourceAsStream(path)) {
            assertNotNull(input, "V4 migration must be available to Flyway");
            String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8).toUpperCase();

            assertTrue(sql.contains("ADD COLUMN GOOGLE_SUB"));
            assertTrue(sql.contains("ADD COLUMN ACTIVE BOOLEAN NOT NULL DEFAULT TRUE"));
            assertTrue(sql.contains("ADD COLUMN TOKEN_VERSION INTEGER NOT NULL DEFAULT 0"));
            assertTrue(sql.contains("ALTER COLUMN PASSWORD_HASH DROP NOT NULL"));
            assertTrue(sql.contains("CREATE UNIQUE INDEX UQ_APP_USERS_GOOGLE_SUB"));
            assertFalse(sql.matches("(?s).*\\b(DROP TABLE|DROP COLUMN|TRUNCATE|DELETE FROM)\\b.*"));
        }
    }
}
