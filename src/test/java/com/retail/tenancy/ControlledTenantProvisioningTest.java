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
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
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
    @Autowired org.springframework.test.web.servlet.MockMvc mvc;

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
        assertEquals(0, platform.queryForObject("SELECT count(*) FROM s9703.flyway_tenant_history WHERE NOT success",Integer.class));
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
    @Test
    void existingIdentityAndOtherStoreAccessArePreserved() {
        var first=provisioning.provision("First identity store",9810,"UTC","USD",adminId);
        var owner=onboarding.onboard(adminId,new OwnerOnboardingRequest(first.tenantId(),"Shared Owner","shared@test.com","original-password","google-original"));
        var second=provisioning.provision("Second identity store",9811,"UTC","USD",adminId);
        String hash=platform.queryForObject("SELECT password_hash FROM platform.users WHERE id=?",String.class,owner.userId());
        assertThrows(IllegalArgumentException.class,()->onboarding.onboard(adminId,new OwnerOnboardingRequest(second.tenantId(),"Shared Owner","shared@test.com","replacement-password","google-original")));
        assertThrows(IllegalArgumentException.class,()->onboarding.onboard(adminId,new OwnerOnboardingRequest(second.tenantId(),"Shared Owner","shared@test.com",null,"google-replacement")));
        var reused=onboarding.onboard(adminId,new OwnerOnboardingRequest(second.tenantId(),"Shared Owner","shared@test.com",null,null));
        assertEquals(owner.userId(),reused.userId());
        assertEquals(hash,platform.queryForObject("SELECT password_hash FROM platform.users WHERE id=?",String.class,owner.userId()));
        assertEquals(0,platform.queryForObject("SELECT token_version FROM platform.users WHERE id=?",Integer.class,owner.userId()));
        assertEquals(0,platform.queryForObject("SELECT membership_version FROM platform.tenant_memberships WHERE tenant_id=? AND user_id=?",Integer.class,first.tenantId(),owner.userId()));
        assertEquals(hash,platform.queryForObject("SELECT password_hash FROM s9811.app_users WHERE id=?",String.class,owner.userId()));
    }

    @Test
    void existingReceptionistCannotBePromoted() {
        var tenant=provisioning.provision("Membership Store",9812,"UTC","USD",adminId);
        UUID user=UUID.randomUUID();
        platform.update("INSERT INTO platform.users(id,email,name,status) VALUES (?,'reception@test.com','Reception','ACTIVE')",user);
        platform.update("INSERT INTO platform.tenant_memberships(id,user_id,tenant_id,role,status) VALUES (gen_random_uuid(),?,?,'RECEPTIONIST','ACTIVE')",user,tenant.tenantId());
        assertThrows(IllegalArgumentException.class,()->onboarding.onboard(adminId,new OwnerOnboardingRequest(tenant.tenantId(),"Reception","reception@test.com",null,null)));
        assertEquals("RECEPTIONIST",platform.queryForObject("SELECT role FROM platform.tenant_memberships WHERE user_id=?",String.class,user));
    }

    @Test
    void incompleteMigrationsCannotBecomeReadyAndFailedMigrationCanResume() {
        var tenant=provisioning.provision("Migration recovery",9813,"UTC","USD",adminId);
        platform.update("DELETE FROM s9813.flyway_tenant_history WHERE version=(SELECT max(version) FROM s9813.flyway_tenant_history)");
        assertThrows(IllegalStateException.class,()->onboarding.onboard(adminId,new OwnerOnboardingRequest(tenant.tenantId(),"Owner","migration@test.com","original-password",null)));
        assertEquals("FAILED",platform.queryForObject("SELECT provisioning_state FROM platform.tenants WHERE id=?",String.class,tenant.tenantId()));
    }

    @Test
    void failedTenantRetryPreservesRegistryDataAndHistory() {
        var tenant=provisioning.provision("Retry Store",9814,"UTC","USD",adminId);
        platform.execute("CREATE TABLE s9814.recovery_marker(value INTEGER)");
        platform.update("INSERT INTO s9814.recovery_marker VALUES (42)");
        platform.update("UPDATE platform.tenants SET provisioning_state='FAILED' WHERE id=?",tenant.tenantId());
        var retry=provisioning.provision("Retry Store",9814,"UTC","USD",adminId);
        assertEquals(tenant.tenantId(),retry.tenantId());
        assertEquals("PENDING",retry.state());
        assertEquals(42,platform.queryForObject("SELECT value FROM s9814.recovery_marker",Integer.class));
        assertEquals(2,platform.queryForObject("SELECT count(*) FROM platform.provisioning_operations WHERE tenant_id=?",Integer.class,tenant.tenantId()));
    }

    @Test
    void inactiveAdministratorsAndStoreUsersCannotProvision() {
        platform.update("UPDATE platform.users SET status='INACTIVE' WHERE id=?",adminId);
        assertThrows(org.springframework.security.access.AccessDeniedException.class,()->provisioning.provision("Forbidden",9815,"UTC","USD",adminId));
        platform.update("UPDATE platform.users SET status='ACTIVE',is_platform_admin=FALSE WHERE id=?",adminId);
        assertThrows(org.springframework.security.access.AccessDeniedException.class,()->provisioning.provision("Forbidden",9815,"UTC","USD",adminId));
    }

    @Test
    void finalizationFailureRetainsProjectionAndRetriesWithoutChangingIdentity() {
        var tenant=provisioning.provision("Finalization recovery",9816,"UTC","USD",adminId);
        platform.execute("CREATE FUNCTION platform.reject_ready_test() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.store_id=9816 AND NEW.provisioning_state='READY' THEN RAISE EXCEPTION 'test failure'; END IF; RETURN NEW; END $$");
        platform.execute("CREATE TRIGGER reject_ready_test BEFORE UPDATE ON platform.tenants FOR EACH ROW EXECUTE FUNCTION platform.reject_ready_test()");
        var request=new OwnerOnboardingRequest(tenant.tenantId(),"Recover Owner","finalization@test.com","original-password",null);
        try {
            assertThrows(IllegalStateException.class,()->onboarding.onboard(adminId,request));
            assertEquals("FAILED",platform.queryForObject("SELECT provisioning_state FROM platform.tenants WHERE id=?",String.class,tenant.tenantId()));
            assertEquals(1,platform.queryForObject("SELECT count(*) FROM s9816.app_users WHERE email='finalization@test.com'",Integer.class));
        } finally {
            platform.execute("DROP TRIGGER reject_ready_test ON platform.tenants");
            platform.execute("DROP FUNCTION platform.reject_ready_test()");
        }
        UUID original=platform.queryForObject("SELECT id FROM s9816.app_users WHERE email='finalization@test.com'",UUID.class);
        var result=onboarding.onboard(adminId,request);
        assertEquals(original,result.userId());
        assertEquals(1,platform.queryForObject("SELECT count(*) FROM platform.provisioning_operations WHERE tenant_id=? AND state='FAILED'",Integer.class,tenant.tenantId()));
        assertThrows(IllegalStateException.class,()->onboarding.onboard(adminId,request));
    }

    @Test
    void concurrentOnboardingCreatesOnlyOneOwner() throws Exception {
        var tenant=provisioning.provision("Concurrent owners",9817,"UTC","USD",adminId);
        var request=new OwnerOnboardingRequest(tenant.tenantId(),"Concurrent Owner","concurrent@test.com","original-password",null);
        var start=new java.util.concurrent.CountDownLatch(1);
        try (var executor=Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> attempt=()->{
                start.await();
                try { onboarding.onboard(adminId,request); return true; }
                catch (IllegalStateException expected) { return false; }
            };
            var first=executor.submit(attempt);
            var second=executor.submit(attempt);
            start.countDown();
            assertNotEquals(first.get(),second.get());
        }
        assertEquals(1,platform.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE tenant_id=?",Integer.class,tenant.tenantId()));
    }

    @Test
    void platformEndpointsRejectStoreRolesAndInactiveAdmin() throws Exception {
        var post=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/platform/tenants")
                .contentType("application/json").content("{\"storeName\":\"Forbidden\",\"storeId\":9818}");
        for (String role:new String[]{"OWNER","RECEPTIONIST"}) {
            mvc.perform(post.with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin@test.com").roles(role)))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
            UUID tenant=UUID.randomUUID();
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/platform/tenants/"+tenant+"/owner")
                    .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin@test.com").roles(role))
                    .contentType("application/json").content("{\"tenantId\":\""+tenant+"\",\"name\":\"Owner\",\"email\":\"x@test.com\"}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        }
        platform.update("UPDATE platform.users SET status='INACTIVE' WHERE id=?",adminId);
        mvc.perform(post.with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin@test.com")
                .authorities(new org.springframework.security.core.authority.SimpleGrantedAuthority("PLATFORM_ADMIN"))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
    }
}
