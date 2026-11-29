package com.retail.tenancy;

import com.retail.dto.OwnerOnboardingRequest;
import com.retail.dto.ProvisionTenantRequest;
import com.retail.platform.TenantOwnerOnboardingService;
import com.retail.platform.TenantProvisioningService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={
        "app.bootstrap-owner.email=",
        "app.jwt.secret=dGVzdC1qd3Qtc2lnbmluZy1rZXktZm9yLWludGVncmF0aW9uLXRlc3RzLTAxMjM0NTY="
})
class ControlledTenantProvisioningTest {
    public static PostgreSQLContainer<?> postgres;

    @BeforeAll
    static void startPostgres() {
        postgres=new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres!=null) postgres.stop();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",postgres::getJdbcUrl);
        registry.add("spring.datasource.username",postgres::getUsername);
        registry.add("spring.datasource.password",postgres::getPassword);
    }

    @Autowired @Qualifier("platformDataSource") DataSource platformSource;
    @Autowired @Qualifier("tenantDataSource") DataSource tenantSource;
    @Autowired TenantProvisioningService provisioning;
    @Autowired TenantOwnerOnboardingService onboarding;
    @Autowired PasswordEncoder passwordEncoder;

    JdbcTemplate platform;
    UUID adminId;

    @BeforeEach
    void setup() {
        platform=new JdbcTemplate(platformSource);
        platform.update("DELETE FROM platform.provisioning_operations");
        platform.update("DELETE FROM platform.audit_logs");
        platform.update("DELETE FROM platform.refresh_tokens");
        platform.update("DELETE FROM platform.users");
        platform.update("UPDATE platform.tenants SET status='ACTIVE'");
        adminId=UUID.randomUUID();
        platform.update("INSERT INTO platform.users(id,email,name,is_platform_admin,status) VALUES (?,'admin@test.com','Platform Admin',TRUE,'ACTIVE')",
                adminId);
    }

    @Test
    void createsTenantAndRejectsDuplicateStoreAndConcurrentProvisioning() {
        var created=provisioning.provision("Store 9703",9703L,"UTC","USD",adminId);
        assertEquals("PENDING",created.state());
        assertEquals("s9703",created.schemaName());
        assertEquals(1,platform.queryForObject("SELECT count(*) FROM platform.tenants WHERE store_id=9703",Integer.class));
        assertTrue(platform.queryForObject("SELECT count(*) FROM s9703.flyway_tenant_history WHERE success=true",Integer.class)>=10);
        assertThrows(DuplicateKeyException.class,
                ()->provisioning.provision("Duplicate",9703L,"UTC","USD",adminId));

        try (ExecutorService executor=Executors.newFixedThreadPool(2)) {
            Future<?> first=executor.submit(()->provisioning.provision("Concurrent A",9801L,"UTC","USD",adminId));
            Future<?> second=executor.submit(()->provisioning.provision("Concurrent B",9801L,"UTC","USD",adminId));
            int successes=0;
            for (Future<?> future:new Future[]{first,second}) {
                try { future.get(); successes++; }
                catch (Exception expected) {}
            }
            assertEquals(1,successes);
        }
    }

    @Test
    void independentlyOnboardsOwnerWithMembershipAndProjection() {
        var created=provisioning.provision("Independent Store",9704L,"UTC","USD",adminId);
        var result=onboarding.onboard(adminId,new OwnerOnboardingRequest(
                created.tenantId(),"Owner 9704","owner-9704@test.com","a-strong-password",""));
        assertEquals("READY",result.state());
        assertEquals("OWNER",
                platform.queryForObject("SELECT role FROM platform.tenant_memberships WHERE tenant_id=? AND user_id=?",
                        String.class,created.tenantId(),result.userId()));
        assertNotNull(platform.queryForObject("SELECT password_hash FROM platform.users WHERE id=?",
                String.class,result.userId()));
        assertFalse(passwordEncoder.matches("plaintext-that-is-never-saved",
                platform.queryForObject("SELECT password_hash FROM platform.users WHERE id=?",
                        String.class,result.userId())));
        JdbcTemplate tenant=new JdbcTemplate(tenantSource);
        TenantContext.set(new TenantInfo(created.tenantId(),9704L,"s9704",result.userId(),"OWNER",0,0));
        try {
            assertEquals("owner-9704@test.com",tenant.queryForObject(
                    "SELECT email FROM app_users WHERE id=?",String.class,result.userId()));
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void failedOwnerProjectionCanBeRecoveredAndCrossTenantAccessIsSeparated() {
        var created=provisioning.provision("Recovery Store",9705L,"UTC","USD",adminId);
        JdbcTemplate tenant=new JdbcTemplate(tenantSource);
        TenantContext.set(new TenantInfo(created.tenantId(),9705L,"s9705",UUID.randomUUID(),"OWNER",0,0));
        try {
            tenant.execute("ALTER TABLE app_users RENAME TO app_users_unavailable");
        } finally {
            TenantContext.clear();
        }
        assertThrows(IllegalStateException.class,
                ()->onboarding.onboard(adminId,new OwnerOnboardingRequest(
                        created.tenantId(),"Recovery Owner","recovery@test.com","a-strong-password","")));
        assertEquals("FAILED",platform.queryForObject(
                "SELECT provisioning_state FROM platform.tenants WHERE id=?",String.class,created.tenantId()));

        TenantContext.set(new TenantInfo(created.tenantId(),9705L,"s9705",UUID.randomUUID(),"OWNER",0,0));
        try {
            tenant.execute("ALTER TABLE app_users_unavailable RENAME TO app_users");
        } finally {
            TenantContext.clear();
        }
        var recovered=onboarding.onboard(adminId,new OwnerOnboardingRequest(
                created.tenantId(),"Recovery Owner","recovery@test.com","a-strong-password",""));
        assertEquals("READY",recovered.state());
        assertEquals("READY",platform.queryForObject(
                "SELECT provisioning_state FROM platform.tenants WHERE id=?",String.class,created.tenantId()));
    }
}
